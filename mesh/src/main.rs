mod aidex_passive;
mod ble;
mod handoff;
#[cfg(target_os = "linux")]
mod hci_monitor;
mod relay;
mod sensors;
mod spool;
mod traffic;
mod update;

use std::collections::BTreeMap;
use std::net::SocketAddr;
use std::path::PathBuf;
use std::sync::Arc;
use std::time::{Duration, Instant};

use chrono::Utc;
use clap::Parser;
use tokio::sync::{mpsc, watch, Mutex, Notify};
use tracing::{debug, info, warn};

use crate::aidex_passive::{AidexPassiveTracker, AIDEX_MFG_COMPANY_ID};
use crate::ble::{platform_tag, run_passive_scanner};
use crate::handoff::HandoffManager;
use crate::relay::{run_local_relay_server, CoordinatorClient, IngestError, LocalRelayState};
use crate::sensors::{classify_advertisement, BleAdvertisement, MatchedSensor};
use crate::spool::{EntrySpool, GlucoseEntry};
use crate::traffic::TrafficLog;
use crate::update::TaskReport;

#[derive(Parser, Debug)]
#[command(
    name = "nivela-mesh",
    version,
    about = "Nivela lightweight multi-sensor BLE passive scanner, Wi-Fi/LAN relay, and GATT leader-handoff node"
)]
struct Cli {
    /// Central Nivela backend URL (e.g. https://nivela.example.com)
    #[arg(long, env = "NIVELA_SERVER", default_value = "http://localhost:8088")]
    server: String,

    /// This node's own token (`niv_dev_...`), obtained by redeeming a Mesh code
    #[arg(long, env = "NIVELA_API_SECRET", default_value = "", hide_env_values = true)]
    secret: String,

    /// Unique node identifier (defaults to sanitized hostname)
    #[arg(long, env = "NIVELA_NODE_ID")]
    node_id: Option<String>,

    /// Human-friendly display name for this node
    #[arg(long, env = "NIVELA_NODE_NAME")]
    name: Option<String>,

    /// Room / location label (e.g. "Sala", "Recámara", "Oficina")
    #[arg(long, env = "NIVELA_ROOM", default_value = "")]
    room: String,

    /// BlueZ adapter name (e.g. hci0)
    #[arg(long, env = "NIVELA_BLE_ADAPTER", default_value = "hci0")]
    adapter: String,

    /// Extra sensor serials or MAC addresses to watch (repeatable or comma-separated)
    #[arg(long = "watch-sensor", env = "NIVELA_WATCH_SENSORS", value_delimiter = ',')]
    watch_sensors: Vec<String>,

    /// Heartbeat interval in seconds (reports live BLE RSSI sightings & receives coordinator directives)
    #[arg(long, env = "NIVELA_HEARTBEAT_SECS", default_value_t = 12)]
    heartbeat_secs: u64,

    /// Optional local LAN HTTP relay address (e.g. 0.0.0.0:17585) for ESP32s / nearby devices
    #[arg(long, env = "NIVELA_RELAY_ADDR")]
    relay_addr: Option<String>,

    /// Key that LAN devices must send to the relay (`api-secret` header). Required with --relay-addr
    #[arg(long, env = "NIVELA_RELAY_KEY", default_value = "", hide_env_values = true)]
    relay_key: String,

    /// Optional JSONL spool file path for offline-resilient buffering of relayed entries
    #[arg(long, env = "NIVELA_SPOOL_PATH")]
    spool_path: Option<PathBuf>,

    /// File where the node keeps its network usage for `nivela status`
    #[arg(long, env = "NIVELA_STATS_PATH")]
    stats_path: Option<PathBuf>,

    /// Advertise GATT capability so the coordinator may elect this node as exclusive GATT leader
    #[arg(long, env = "NIVELA_GATT_CAPABLE", default_value_t = false)]
    gatt_capable: bool,

    /// Disable BlueZ BLE scanning (run purely as a Wi-Fi/LAN relay hub)
    #[arg(long, env = "NIVELA_NO_BLE", default_value_t = false)]
    no_ble: bool,

    /// Scan-only / dry-run mode: print detected CGM BLE beacons locally without pushing to server
    #[arg(long, default_value_t = false)]
    scan_only: bool,

    /// Log ALL nearby BLE advertisements (diagnostic mode to identify new CGM signatures)
    #[arg(long, default_value_t = false)]
    log_all_ble: bool,
}

const MIN_RELAY_KEY_LEN: usize = 12;

fn default_hostname() -> String {
    std::env::var("COMPUTERNAME")
        .ok()
        .or_else(|| std::env::var("HOSTNAME").ok())
        .map(|s| s.trim().to_string())
        .filter(|s| !s.is_empty())
        .or_else(|| {
            std::fs::read_to_string("/etc/hostname")
                .ok()
                .map(|s| s.trim().to_string())
                .filter(|s| !s.is_empty())
        })
        .unwrap_or_else(|| "nivela-node".to_string())
}

fn sanitize_id(raw: &str) -> String {
    raw.trim()
        .to_ascii_lowercase()
        .chars()
        .map(|c| if c.is_ascii_alphanumeric() || c == '-' || c == '_' { c } else { '-' })
        .collect()
}

#[tokio::main]
async fn main() {
    tracing_subscriber::fmt()
        .with_env_filter(
            tracing_subscriber::EnvFilter::try_from_default_env()
                .unwrap_or_else(|_| "nivela_mesh=info".into()),
        )
        .init();

    let cli = Cli::parse();
    let host = default_hostname();
    let node_id = cli
        .node_id
        .as_deref()
        .map(sanitize_id)
        .filter(|s| !s.is_empty())
        .unwrap_or_else(|| sanitize_id(&host));
    let node_name = cli
        .name
        .clone()
        .filter(|s| !s.trim().is_empty())
        .unwrap_or_else(|| host.clone());

    let relay_addr = cli.relay_addr.clone().filter(|_| {
        let ok = cli.relay_key.trim().len() >= MIN_RELAY_KEY_LEN;
        if !ok {
            warn!("LAN relay disabled: set --relay-key (NIVELA_RELAY_KEY) with at least {MIN_RELAY_KEY_LEN} characters");
        }
        ok
    });

    let mut caps = vec!["passive"];
    if !cli.no_ble {
        caps.push("passive-cgm");
    }
    if relay_addr.is_some() {
        caps.push("relay");
    }
    if cli.gatt_capable {
        caps.push("gatt");
    }
    if update::installed_cli().is_some() {
        caps.push("update");
    }
    let capabilities = caps.join(",");

    let platform = platform_tag().to_string();
    let started_at = Instant::now();

    info!(
        node_id = %node_id,
        name = %node_name,
        room = %cli.room,
        server = %cli.server,
        adapter = %cli.adapter,
        capabilities = %capabilities,
        scan_only = cli.scan_only,
        watch_sensors = ?cli.watch_sensors,
        "starting Nivela Mesh node"
    );

    let (shutdown_tx, shutdown_rx) = watch::channel(false);
    let sightings: Arc<Mutex<BTreeMap<String, MatchedSensor>>> =
        Arc::new(Mutex::new(BTreeMap::new()));
    let spool = Arc::new(Mutex::new(EntrySpool::open(cli.spool_path.clone(), 10_000)));
    let handoff = Arc::new(Mutex::new(HandoffManager::new(cli.gatt_capable, 45)));
    let flush_notify = Arc::new(Notify::new());

    // 1) Start passive BLE scanner task (BlueZ on Linux, WinRT on Windows, CoreBluetooth on macOS)
    let (ad_tx, mut ad_rx) = mpsc::channel::<BleAdvertisement>(256);
    if !cli.no_ble {
        let adapter = cli.adapter.clone();
        let rx_stop = shutdown_rx.clone();
        tokio::spawn(async move {
            loop {
                match run_passive_scanner(adapter.clone(), ad_tx.clone(), rx_stop.clone()).await {
                    Ok(()) => break,
                    Err(e) => {
                        if *rx_stop.borrow() {
                            break;
                        }
                        warn!(error = %e, "BLE passive scanner error; retrying in 10s");
                        tokio::time::sleep(Duration::from_secs(10)).await;
                    }
                }
            }
        });
    }

    // 2) Process incoming passive BLE advertisements, classify CGM families, & decode passive readings
    {
        let sightings_ref = sightings.clone();
        let spool_ref = spool.clone();
        let flush_ref = flush_notify.clone();
        let watch_list = cli.watch_sensors.clone();
        let log_all = cli.log_all_ble;
        let scan_only = cli.scan_only;
        let local_node_id = node_id.clone();
        let local_node_name = node_name.clone();
        tokio::spawn(async move {
            let mut aidex_tracker = AidexPassiveTracker::new();
            while let Some(ad) = ad_rx.recv().await {
                if log_all {
                    let mfg_keys: Vec<String> = ad
                        .manufacturer_data
                        .iter()
                        .map(|(k, v)| format!("0x{k:04X}({}B)", v.len()))
                        .collect();
                    info!(
                        mac = %ad.mac,
                        name = %ad.name,
                        rssi = ad.rssi,
                        uuids = ?ad.service_uuids,
                        mfg = ?mfg_keys,
                        "BLE beacon"
                    );
                }
                if let Some(sensor) = classify_advertisement(&ad, &watch_list) {
                    let is_new = {
                        let mut map = sightings_ref.lock().await;
                        let new_flag = !map.contains_key(&sensor.sensor_id);
                        map.insert(sensor.sensor_id.clone(), sensor.clone());
                        new_flag
                    };
                    if is_new || scan_only {
                        info!(
                            sensor_id = %sensor.sensor_id,
                            sensor_type = %sensor.sensor_type,
                            mac = %sensor.mac,
                            name = %sensor.name,
                            rssi = sensor.rssi,
                            "CGM sensor detected (passive)"
                        );
                    } else {
                        debug!(
                            sensor_id = %sensor.sensor_id,
                            rssi = sensor.rssi,
                            "CGM passive RSSI updated"
                        );
                    }

                    // Decode passive AiDEX X / LinX glucose frames (Nordic 0x0059) without GATT
                    let can_decode_aidex =
                        (sensor.sensor_type == "aidex-x" || sensor.sensor_type == "watched-cgm")
                            && !sensor.sensor_id.eq_ignore_ascii_case(&sensor.mac);
                    if can_decode_aidex {
                        if let Some(mfg_bytes) = ad.manufacturer_data.get(&AIDEX_MFG_COMPANY_ID) {
                            let decoded = aidex_tracker.ingest_payload(
                                &sensor.sensor_id,
                                mfg_bytes,
                                ad.seen_at_ms,
                                sensor.rssi,
                                &local_node_id,
                                &local_node_name,
                            );
                            if !decoded.is_empty() {
                                for entry in &decoded {
                                    info!(
                                        sensor_id = %entry.sensor_id,
                                        sgv = entry.sgv,
                                        direction = %entry.direction,
                                        rssi = sensor.rssi,
                                        "decoded passive AiDEX X glucose reading"
                                    );
                                }
                                if !scan_only {
                                    let queued = spool_ref.lock().await.push_entries(decoded);
                                    if queued > 0 {
                                        flush_ref.notify_one();
                                    }
                                }
                            }
                        }
                    }
                }
            }
        });
    }

    // 3) Optional local LAN HTTP relay hub
    if let Some(ref addr_str) = relay_addr {
        match addr_str.parse::<SocketAddr>() {
            Ok(addr) => {
                let relay_state = LocalRelayState {
                    key: cli.relay_key.trim().to_string(),
                    node_id: node_id.clone(),
                    node_name: node_name.clone(),
                    room: cli.room.clone(),
                    spool: spool.clone(),
                    sightings: sightings.clone(),
                    handoff: handoff.clone(),
                    flush_notify: flush_notify.clone(),
                };
                tokio::spawn(run_local_relay_server(
                    addr,
                    relay_state,
                    shutdown_rx.clone(),
                ));
            }
            Err(e) => warn!(addr = %addr_str, error = %e, "invalid --relay-addr"),
        }
    }

    // 4) Coordinator heartbeat, spool flush, and leader handoff loop
    let client = CoordinatorClient::new(
        cli.server.clone(),
        cli.secret.clone(),
        node_id.clone(),
        node_name.clone(),
        cli.room.clone(),
        platform,
        capabilities,
    );

    let mut traffic_log = TrafficLog::new(cli.stats_path.clone(), Instant::now());

    let heartbeat_interval = Duration::from_secs(cli.heartbeat_secs.clamp(5, 120));
    let mut ticker = tokio::time::interval(heartbeat_interval);
    ticker.set_missed_tick_behavior(tokio::time::MissedTickBehavior::Delay);

    let task_report: Arc<Mutex<Option<TaskReport>>> = Arc::new(Mutex::new(None));

    let shutdown_fut = shutdown_signal();
    tokio::pin!(shutdown_fut);

    loop {
        tokio::select! {
            _ = &mut shutdown_fut => {
                info!("shutting down Nivela Mesh node...");
                let _ = shutdown_tx.send(true);
                if !cli.scan_only {
                    handoff.lock().await.release_all(&client).await;
                }
                break;
            }
            _ = flush_notify.notified(), if !cli.scan_only => {
                flush_spool(&client, &spool, &sightings, &handoff, started_at.elapsed().as_secs() as i64).await;
            }
            _ = ticker.tick() => {
                let now_ms = Utc::now().timestamp_millis();
                // Prune sightings older than 2 minutes from active cache
                let fresh_sightings: Vec<MatchedSensor> = {
                    let mut map = sightings.lock().await;
                    map.retain(|_, s| now_ms - s.seen_at_ms <= 120_000);
                    map.values().cloned().collect()
                };

                if cli.scan_only {
                    if !fresh_sightings.is_empty() {
                        info!(count = fresh_sightings.len(), "scan-only active CGM sightings summary");
                    }
                    continue;
                }

                // El pulso sale siempre, haya o no lecturas atascadas: así se ve que el nodo sigue vivo
                let uptime = started_at.elapsed().as_secs() as i64;
                let report = task_report.lock().await.clone();
                match client.send_heartbeat(uptime, &fresh_sightings, report.as_ref()).await {
                    Ok(resp) => {
                        if report.is_some() {
                            task_report.lock().await.take_if(|r| Some(&*r) == report.as_ref());
                        }
                        for task in resp.tasks {
                            info!(kind = %task.kind, "task received from server");
                            let slot = task_report.clone();
                            tokio::spawn(async move {
                                let result = update::run_task(task).await;
                                *slot.lock().await = Some(result);
                            });
                        }
                        let rssi_map: BTreeMap<String, i32> = fresh_sightings
                            .iter()
                            .map(|s| (s.sensor_id.clone(), s.rssi))
                            .collect();
                        handoff
                            .lock()
                            .await
                            .apply_directives(&client, &resp.directives, &rssi_map, now_ms)
                            .await;
                        debug!(
                            ok = resp.ok,
                            sightings = resp.sightings_updated,
                            directives = resp.directives.len(),
                            "heartbeat acknowledged"
                        );
                    }
                    Err(e) => {
                        warn!(error = %e, "coordinator heartbeat failed (will retry)");
                    }
                }
                if !spool.lock().await.is_empty() {
                    flush_spool(&client, &spool, &sightings, &handoff, uptime).await;
                }
                traffic_log.save(&client.traffic, Instant::now());
            }
        }
    }
}

/// Rechazos (enviada sola) a partir de los cuales una lectura se aparta, si el servidor sí acepta otras.
const REJECTIONS_BEFORE_ASIDE: u32 = 3;

/// Entrega la cola. Si el servidor rechaza un lote, lo parte por la mitad hasta aislar la lectura que falla,
/// para que una sola no retenga a las demás.
async fn flush_spool(
    client: &CoordinatorClient,
    spool: &Arc<Mutex<EntrySpool>>,
    sightings: &Arc<Mutex<BTreeMap<String, MatchedSensor>>>,
    handoff: &Arc<Mutex<HandoffManager>>,
    uptime_secs: i64,
) {
    let batch = spool.lock().await.peek_batch(100);
    if batch.is_empty() {
        return;
    }
    let now_ms = Utc::now().timestamp_millis();
    let fresh_sightings: Vec<MatchedSensor> = sightings
        .lock()
        .await
        .values()
        .filter(|s| now_ms - s.seen_at_ms <= 120_000)
        .cloned()
        .collect();

    let mut accepted_any = false;
    let mut rejected: Vec<(GlucoseEntry, u32)> = Vec::new();
    let mut queue: Vec<Vec<GlucoseEntry>> = vec![batch];
    while let Some(mut chunk) = queue.pop() {
        match client.send_ingest(uptime_secs, &fresh_sightings, &chunk).await {
            Ok(resp) => {
                accepted_any = true;
                spool.lock().await.ack_entries(&chunk);
                let rssi_map: BTreeMap<String, i32> = fresh_sightings
                    .iter()
                    .map(|s| (s.sensor_id.clone(), s.rssi))
                    .collect();
                handoff
                    .lock()
                    .await
                    .apply_directives(client, &resp.directives, &rssi_map, now_ms)
                    .await;
                info!(relayed = chunk.len(), stored = resp.stored, "flushed mesh entry spool to nivela-back");
            }
            Err(IngestError::Unavailable(e)) => {
                warn!(error = %e, "failed to flush spool (keeping offline buffer)");
                break;
            }
            Err(IngestError::Rejected(_)) if chunk.len() > 1 => {
                let newer = chunk.split_off(chunk.len() / 2);
                queue.push(newer);
                queue.push(chunk);
            }
            Err(IngestError::Rejected(e)) => {
                let entry = chunk.remove(0);
                let times = spool.lock().await.note_rejection(&entry);
                warn!(id = %entry.id, times, error = %e, "server rejected a reading");
                rejected.push((entry, times));
                // Si no acepta ninguna, el problema es del servidor: no se insiste ni se descarta nada
                if !accepted_any && rejected.len() >= 3 {
                    break;
                }
            }
        }
    }
    if accepted_any {
        for (entry, _) in rejected.iter().filter(|(_, times)| *times >= REJECTIONS_BEFORE_ASIDE) {
            warn!(id = %entry.id, "setting aside a reading the server keeps rejecting");
            spool.lock().await.set_aside(entry);
        }
    }
}

async fn shutdown_signal() {
    let ctrl_c = async {
        let _ = tokio::signal::ctrl_c().await;
    };

    #[cfg(unix)]
    let terminate = async {
        if let Ok(mut sig) =
            tokio::signal::unix::signal(tokio::signal::unix::SignalKind::terminate())
        {
            sig.recv().await;
        } else {
            std::future::pending::<()>().await;
        }
    };

    #[cfg(not(unix))]
    let terminate = std::future::pending::<()>();

    tokio::select! {
        _ = ctrl_c => {}
        _ = terminate => {}
    }
}
