mod adapters;
mod api;
mod db;
mod forecast;
mod health;
mod mesh;
mod model;
mod push;

use std::env;
use std::net::SocketAddr;
use std::path::PathBuf;

use tokio::net::TcpListener;
use tokio::sync::broadcast;
use tracing::{info, warn};

use crate::api::{build_router, AdapterFlags, AppState};
use crate::db::Db;
use crate::push::PushService;

fn env_or(key: &str, default: &str) -> String {
    env::var(key)
        .ok()
        .map(|s| s.trim().to_string())
        .filter(|s| !s.is_empty())
        .unwrap_or_else(|| default.to_string())
}

fn env_bool(key: &str, default: bool) -> bool {
    match env::var(key).ok().as_deref().map(str::trim) {
        Some("1" | "true" | "TRUE" | "yes" | "YES") => true,
        Some("0" | "false" | "FALSE" | "no" | "NO") => false,
        _ => default,
    }
}

fn env_i32(key: &str, default: i32) -> i32 {
    env::var(key)
        .ok()
        .and_then(|s| s.trim().parse::<i32>().ok())
        .unwrap_or(default)
}

#[tokio::main]
async fn main() {
    // Docker health check: `nivela-back health`
    if env::args().nth(1).as_deref() == Some("health") {
        std::process::exit(if health::is_healthy() { 0 } else { 1 });
    }

    tracing_subscriber::fmt()
        .with_env_filter(
            tracing_subscriber::EnvFilter::try_from_default_env()
                .unwrap_or_else(|_| "nivela_back=info,tower_http=info".into()),
        )
        .init();

    let db_path = PathBuf::from(env_or("NIVELA_DB_PATH", "./data/nivela.db"));

    // Optional CLI subcommand: `nivela-back backup <dest_path> [source_db_path]`
    let args: Vec<String> = env::args().collect();
    if args.get(1).map(String::as_str) == Some("backup") {
        let dest = args
            .get(2)
            .map(PathBuf::from)
            .expect("usage: nivela-back backup <dest_path> [source_db_path]");
        let src = args.get(3).map(PathBuf::from).unwrap_or(db_path);
        let db = Db::open(&src).expect("failed to open SQLite WAL database for backup");
        db.backup_to(&dest).expect("failed to create WAL-safe SQLite backup");
        info!(source = %src.display(), dest = %dest.display(), "SQLite backup completed");
        return;
    }

    let addr_str = env_or("NIVELA_ADDR", "0.0.0.0:8080");
    let api_secret = env_or("NIVELA_API_SECRET", "");
    // Without a secret everyone is an administrator. The Docker image turns this off, so it refuses to start that way
    if api_secret.is_empty() && !env_bool("NIVELA_ALLOW_OPEN_ADMIN", true) {
        eprintln!("NIVELA_API_SECRET is not set. Generate one with: openssl rand -hex 32");
        std::process::exit(1);
    }
    let public_read = env_bool("NIVELA_PUBLIC_READ", true);
    let low_limit = env_i32("NIVELA_LOW_LIMIT", 70);
    let high_limit = env_i32("NIVELA_HIGH_LIMIT", 180);
    let tz_offset_secs = env_i32("NIVELA_TZ_OFFSET_HOURS", -6) * 3600;
    let web_dist = env::var("NIVELA_WEB_DIST").ok();

    let flags = AdapterFlags {
        enable_nightscout: env_bool("ENABLE_NIGHTSCOUT_ADAPTER", true),
        enable_juggluco_compat: env_bool("ENABLE_JUGGLUCO_COMPAT", true),
    };

    let db = Db::open(&db_path).expect("failed to open SQLite WAL database");
    let vapid_private_key = env::var("NIVELA_VAPID_PRIVATE_KEY").ok();
    let vapid_subject = env_or("NIVELA_VAPID_SUBJECT", "mailto:alerts@nivela.local");
    let push = PushService::init(&db, vapid_private_key.as_deref(), vapid_subject)
        .expect("failed to initialize Web Push VAPID service");
    let (tx, _) = broadcast::channel::<String>(64);

    // Background Web Push alert worker (evaluates on every new reading + 60s repeat/stale tick)
    tokio::spawn(push::run_push_worker(
        db.clone(),
        push.clone(),
        tx.subscribe(),
    ));

    // Optional legacy poller — off by default; push-first is preferred
    let juggluco_url = env_or("JUGGLUCO_URL", "");
    if flags.enable_juggluco_compat && !juggluco_url.is_empty() {
        let juggluco_secret = env_or("JUGGLUCO_SECRET", "");
        let poll_secs = env_i32("JUGGLUCO_POLL_SECONDS", 30).max(15) as u64;
        tokio::spawn(adapters::juggluco_legacy::run_optional_poller(
            juggluco_url,
            juggluco_secret,
            poll_secs,
            db.clone(),
            tx.clone(),
        ));
    }

    let db_for_shutdown = db.clone();
    let state = AppState {
        db,
        push,
        tx,
        api_secret,
        public_read,
        low_limit,
        high_limit,
        tz_offset_secs,
        forecasts: Default::default(),
    };

    let app = build_router(state, flags.clone(), web_dist.clone());
    let addr: SocketAddr = addr_str.parse().expect("invalid NIVELA_ADDR");
    let listener = TcpListener::bind(addr).await.expect("failed to bind TCP port");

    info!(
        %addr,
        db = %db_path.display(),
        public_read,
        nightscout_adapter = flags.enable_nightscout,
        juggluco_compat = flags.enable_juggluco_compat,
        serving_web = web_dist.is_some(),
        "Nivela Rust backend listening"
    );

    axum::serve(listener, app)
        .with_graceful_shutdown(shutdown_signal())
        .await
        .expect("server failed");

    match db_for_shutdown.checkpoint_wal() {
        Ok(()) => info!("SQLite WAL checkpoint complete"),
        Err(e) => warn!(error = %e, "SQLite WAL checkpoint failed during shutdown"),
    }
}

async fn shutdown_signal() {
    let ctrl_c = async {
        let _ = tokio::signal::ctrl_c().await;
    };

    #[cfg(unix)]
    let terminate = async {
        if let Ok(mut sig) = tokio::signal::unix::signal(tokio::signal::unix::SignalKind::terminate()) {
            sig.recv().await;
        } else {
            std::future::pending::<()>().await;
        }
    };

    #[cfg(not(unix))]
    let terminate = std::future::pending::<()>();

    tokio::select! {
        _ = ctrl_c => info!("received SIGINT, shutting down Nivela backend..."),
        _ = terminate => info!("received SIGTERM, shutting down Nivela backend..."),
    }
}
