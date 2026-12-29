pub mod nivela;

use axum::http::{HeaderMap, StatusCode};
use axum::Router;
use sha1::{Digest, Sha1};
use tokio::sync::broadcast;
use tower_http::cors::{Any, CorsLayer};
use tower_http::services::{ServeDir, ServeFile};

use crate::adapters;
use crate::db::Db;

#[derive(Clone)]
pub struct AppState {
    pub db: Db,
    pub tx: broadcast::Sender<String>,
    pub api_secret: String,
    pub public_read: bool,
    pub low_limit: i32,
    pub high_limit: i32,
    pub tz_offset_secs: i32,
}

#[derive(Clone, Debug)]
pub struct AdapterFlags {
    pub enable_nightscout: bool,
    pub enable_juggluco_compat: bool,
}

pub fn build_router(
    state: AppState,
    flags: AdapterFlags,
    web_dist: Option<String>,
) -> Router {
    let cors = CorsLayer::new()
        .allow_origin(Any)
        .allow_methods(Any)
        .allow_headers(Any);

    // 1) Pure Nivela core routes (zero dependency on Juggluco or Nightscout)
    let mut router = nivela::routes();

    // 2) Optional decoupled compatibility adapters
    if flags.enable_nightscout {
        router = router.merge(adapters::nightscout::routes());
    }
    if flags.enable_juggluco_compat {
        router = router.merge(adapters::juggluco_legacy::routes());
    }

    let mut router = router.layer(cors).with_state(state);

    if let Some(dir) = web_dist.filter(|d| !d.trim().is_empty()) {
        let index = format!("{}/index.html", dir.trim_end_matches('/'));
        router = router.fallback_service(ServeDir::new(dir).not_found_service(ServeFile::new(index)));
    }

    router
}

pub fn check_admin_secret(state: &AppState, headers: &HeaderMap, query_secret: Option<&str>) -> bool {
    if state.api_secret.is_empty() {
        return true;
    }
    let candidate = headers
        .get("api-secret")
        .or_else(|| headers.get("x-api-secret"))
        .and_then(|v| v.to_str().ok())
        .or_else(|| {
            headers
                .get("authorization")
                .and_then(|v| v.to_str().ok())
                .map(|s| s.strip_prefix("Bearer ").unwrap_or(s))
        })
        .or(query_secret)
        .unwrap_or("");

    if candidate == state.api_secret {
        return true;
    }
    // Supports SHA-1 hex digest too (used by Nightscout/Juggluco uploaders)
    let mut hasher = Sha1::new();
    hasher.update(state.api_secret.as_bytes());
    let expected_sha1 = hex::encode(hasher.finalize());
    candidate.eq_ignore_ascii_case(&expected_sha1)
}

pub fn authorize_read(
    state: &AppState,
    headers: &HeaderMap,
    token: Option<&str>,
    secret: Option<&str>,
) -> Result<(bool, Option<String>), StatusCode> {
    if let Some(t) = token.filter(|s| !s.is_empty()) {
        return match state.db.validate_share(t) {
            Ok(Some(sh)) => Ok((true, Some(sh.label))),
            Ok(None) => Err(StatusCode::UNAUTHORIZED),
            Err(_) => Err(StatusCode::INTERNAL_SERVER_ERROR),
        };
    }
    if check_admin_secret(state, headers, secret) {
        return Ok((false, None));
    }
    if state.public_read {
        return Ok((true, Some("Vista local".into())));
    }
    Err(StatusCode::UNAUTHORIZED)
}
