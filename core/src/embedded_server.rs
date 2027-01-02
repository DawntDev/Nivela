//! Pure-Rust embedded HTTP/1.1 LAN server inside `nivela-core` (exposed to Android/Kotlin
//! and iOS/Swift via UniFFI) so Nivela works standalone on any phone when no homelab is present.
//!
//! Includes a lightweight Mesh Coordinator with strict role separation:
//! - Admin endpoints (`pair-code`, `devices`, node rename/delete) require the phone's `api_secret`.
//! - Mesh node endpoints (`heartbeat`, `ingest`, `lease/*`) STRICTLY require an active
//!   `niv_dev_*` token with `role == "mesh-node"` (master `api_secret` is rejected with 401).
//!
//! Zero external HTTP crate dependencies (uses `std::net::TcpListener` + `serde_json` + `sha2`),
//! keeping the native mobile `.so` / `.a` binary tiny and rock-solid.

use std::collections::BTreeMap;
use std::fs::{File, OpenOptions};
use std::io::{BufRead, BufReader, Read, Write};
use std::net::{IpAddr, Ipv4Addr, SocketAddr, TcpListener, TcpStream};
use std::ops::Range;
use std::path::PathBuf;
use std::sync::atomic::{AtomicBool, AtomicU64, AtomicUsize, Ordering};
use std::sync::{Arc, Mutex, MutexGuard, OnceLock, PoisonError};
use std::thread::{self, JoinHandle};
use std::time::{Duration, Instant, SystemTime, UNIX_EPOCH};

use chrono::{DateTime, Utc};
use nivela_glucose::forecast::{arrow_rates, current, one_person, ForecastPoint, ForecastReading};
use nivela_glucose::{Calibrations, SensorCalibration, SettingsChange, SharedSettings};
use serde::{Deserialize, Serialize};
use serde_json::{json, Value};
use sha2::{Digest, Sha256};

use crate::forecast::PersonalForecaster;
use crate::model::{
    compute_agp_24h, compute_clinical_stats, direction_from_rate, mgdl_to_mmol, GlucoseReading,
};

mod nightscout;

pub use nightscout::DiaryTreatment;

const MAX_READINGS: usize = 25_000;
/// Dos lecturas del mismo sensor más cerca que esto son la misma medición.
const SAME_READING_MS: i64 = 30_000;
const NODE_ONLINE_MS: i64 = 90_000;
const SIGHTING_FRESH_MS: i64 = 120_000;
const DEFAULT_LEASE_TTL_MS: i64 = 45_000;
/// Lecturas de nodos que se guardan. Es lo más que deja pedir `hours`.
const KEEP_READINGS_MS: i64 = 14 * 86_400_000;
/// Adelanto que se perdona al reloj de un nodo. Más allá, la lectura taparía a las de verdad.
const CLOCK_SLACK_MS: i64 = 2 * 60_000;
/// Cada cuánto se guarda lo que cambia con cada pulso (última vez visto, contadores).
const SAVE_EVERY_MS: i64 = 10 * 60_000;
const MAX_BODY_BYTES: usize = 2 * 1024 * 1024;
const MAX_HEAD_BYTES: u64 = 16 * 1024;
const MAX_CLIENTS: usize = 24;
/// Tiempo total para recibir una petición: un equipo colgado no puede ocupar su hilo para siempre.
const REQUEST_TIME: Duration = Duration::from_secs(15);
const CODE_ALPHABET: &[u8] = b"ABCDEFGHJKLMNPQRSTUVWXYZ23456789";

/// Si una petición falla a medias, las demás siguen: los datos que protege cada candado siempre están completos.
trait Guard<T> {
    fn guard(&self) -> MutexGuard<'_, T>;
}

impl<T> Guard<T> for Mutex<T> {
    fn guard(&self) -> MutexGuard<'_, T> {
        self.lock().unwrap_or_else(PoisonError::into_inner)
    }
}

/// Live status of the embedded Rust HTTP server.
#[derive(Debug, Clone, PartialEq, Eq, uniffi::Record)]
pub struct EmbeddedServerStatus {
    pub running: bool,
    pub bind_addr: String,
    pub port: u16,
    pub stored_readings: u32,
    pub requests_served: u64,
    pub last_error: Option<String>,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
struct StoredDevice {
    device_id: String,
    token_hash: String,
    label: String,
    role: String,
    room: String,
    created_at: String,
    last_used_at: Option<String>,
    active: bool,
}

#[derive(Debug, Clone)]
struct PairCodeEntry {
    code: String,
    role: String,
    label: String,
    room: String,
    expires_at_ms: i64,
    used: bool,
}

/// Tiempo que se espera a que un nodo vuelva con otra versión antes de dar la actualización por fallida.
const TASK_TIMEOUT_MS: i64 = 10 * 60_000;
/// Cuánto se sigue mostrando el resultado de una tarea terminada.
const TASK_RESULT_SHOWN_MS: i64 = 60 * 60_000;

/// Tarea que un administrador deja a un nodo. Solo existe `update`, y no lleva parámetros a propósito:
/// el nodo decide de dónde descarga, así que un servidor comprometido no puede hacerle ejecutar nada.
#[derive(Debug, Clone, PartialEq, Serialize, Deserialize)]
struct MeshTask {
    id: String,
    #[serde(rename = "type")]
    kind: String,
    /// `pending` (sin entregar), `running`, `done` o `failed`.
    status: String,
    #[serde(default, skip_serializing_if = "String::is_empty")]
    detail: String,
    #[serde(rename = "requestedAtMs")]
    requested_at_ms: i64,
    /// Momento del último cambio de estado.
    #[serde(rename = "updatedAtMs")]
    updated_at_ms: i64,
    #[serde(rename = "fromVersion", default)]
    from_version: String,
}

/// Lo que el nodo cuenta en su heartbeat sobre la tarea que recibió.
#[derive(Debug, Clone, Deserialize)]
struct MeshTaskReport {
    id: String,
    status: String,
    #[serde(default)]
    detail: String,
}

impl MeshTask {
    fn update(id: String, from_version: &str, now_ms: i64) -> Self {
        Self {
            id,
            kind: "update".into(),
            status: "pending".into(),
            detail: String::new(),
            requested_at_ms: now_ms,
            updated_at_ms: now_ms,
            from_version: from_version.to_string(),
        }
    }

    fn set(&mut self, status: &str, detail: &str, now_ms: i64) {
        self.status = status.into();
        self.detail = detail.chars().take(80).collect();
        self.updated_at_ms = now_ms;
    }

    /// Cómo se ve la tarea ahora: caduca si el nodo no volvió y desaparece un rato después de terminar.
    fn visible(&self, now_ms: i64) -> Option<Self> {
        let age = now_ms - self.updated_at_ms;
        let mut t = self.clone();
        match self.status.as_str() {
            "running" if age > TASK_TIMEOUT_MS + TASK_RESULT_SHOWN_MS => None,
            "running" if age > TASK_TIMEOUT_MS => {
                t.status = "failed".into();
                t.detail = "timeout".into();
                Some(t)
            }
            "done" | "failed" if age > TASK_RESULT_SHOWN_MS => None,
            _ => Some(t),
        }
    }

    fn is_active(&self, now_ms: i64) -> bool {
        self.visible(now_ms).is_some_and(|t| t.status == "pending" || t.status == "running")
    }

    /// Avanza la tarea con un heartbeat. Devuelve `true` si hay que entregársela al nodo (solo una vez).
    fn on_heartbeat(&mut self, version: &str, report: Option<&MeshTaskReport>, now_ms: i64) -> bool {
        let updated = !version.is_empty() && version != self.from_version;
        match self.status.as_str() {
            "pending" if updated => self.set("done", "", now_ms),
            "pending" => {
                self.set("running", "", now_ms);
                return true;
            }
            // También si falló y alguien lo actualizó a mano: el aviso ya no aplica
            "running" | "failed" if updated => self.set("done", "", now_ms),
            "running" => {
                if let Some(r) = report.filter(|r| r.id == self.id && (r.status == "done" || r.status == "failed")) {
                    self.set(&r.status, &r.detail, now_ms);
                }
            }
            _ => {}
        }
        false
    }
}

#[derive(Debug, Clone, Serialize, Deserialize)]
struct MeshNodeRecord {
    node_id: String,
    name: String,
    room: String,
    user_locked: bool,
    platform: String,
    capabilities: String,
    last_seen_ms: i64,
    last_sensor_id: Option<String>,
    last_rssi: Option<i32>,
    #[serde(default)]
    last_heard_ms: Option<i64>,
    /// Última vez que oyó cualquier aparato Bluetooth, si el nodo lo dice.
    #[serde(default)]
    bluetooth_heard_ms: Option<i64>,
    entries_relayed: i64,
    sightings_count: i64,
    uptime_secs: i64,
    version: String,
    #[serde(default)]
    task: Option<MeshTask>,
}

#[derive(Debug, Clone)]
struct MeshSightingRecord {
    node_id: String,
    sensor_id: String,
    sensor_type: String,
    mac: String,
    name: String,
    rssi: i32,
    rssi_avg: f64,
    seen_at_ms: i64,
}

#[derive(Debug, Clone)]
struct MeshLeaseRecord {
    sensor_id: String,
    leader_node_id: String,
    leader_name: String,
    rssi: Option<i32>,
    acquired_at_ms: i64,
    expires_at_ms: i64,
    handoff_count: i64,
}

#[derive(Debug, Default, Serialize, Deserialize)]
struct PersistedMeshState {
    devices: Vec<StoredDevice>,
    nodes: Vec<MeshNodeRecord>,
    #[serde(default)]
    settings: SharedSettings,
    #[serde(default)]
    calibrations: Calibrations,
}

struct MeshState {
    state_path: Option<PathBuf>,
    saved_at_ms: i64,
    devices: Vec<StoredDevice>,
    pair_codes: Vec<PairCodeEntry>,
    nodes: BTreeMap<String, MeshNodeRecord>,
    sightings: BTreeMap<(String, String), MeshSightingRecord>,
    leases: BTreeMap<String, MeshLeaseRecord>,
    /// Lo que el teléfono y sus otros equipos comparten, igual que en `back/src/db.rs`.
    settings: SharedSettings,
    calibrations: Calibrations,
}

impl MeshState {
    fn new() -> Self {
        Self {
            state_path: None,
            saved_at_ms: 0,
            devices: Vec::new(),
            pair_codes: Vec::new(),
            nodes: BTreeMap::new(),
            sightings: BTreeMap::new(),
            leases: BTreeMap::new(),
            settings: SharedSettings::default(),
            calibrations: Calibrations::default(),
        }
    }

    fn load_from_disk(&mut self, path: PathBuf) {
        self.state_path = Some(path.clone());
        let Ok(raw) = std::fs::read_to_string(&path) else {
            return;
        };
        if let Ok(parsed) = serde_json::from_str::<PersistedMeshState>(&raw) {
            self.devices = parsed.devices;
            self.settings = parsed.settings;
            self.calibrations = parsed.calibrations;
            self.nodes = parsed
                .nodes
                .into_iter()
                .map(|n| (n.node_id.clone(), n))
                .collect();
        } else {
            // Se aparta en vez de pisarlo: ahí están los nodos vinculados
            let _ = std::fs::rename(&path, path.with_extension("corrupt"));
        }
    }

    /// Guarda tras un pulso solo si cambió algo que importe al reiniciar. Hay uno cada pocos segundos por nodo.
    fn save_after_beat(&mut self, node_id: &str, before: Option<&MeshNodeRecord>, now_ms: i64) {
        let lasting = |n: &MeshNodeRecord| {
            (n.name.clone(), n.room.clone(), n.platform.clone(), n.capabilities.clone(), n.version.clone(), n.task.clone())
        };
        let changed = self.nodes.get(node_id).map(lasting) != before.map(lasting);
        if changed || now_ms - self.saved_at_ms >= SAVE_EVERY_MS {
            self.save_to_disk();
        }
    }

    fn save_to_disk(&mut self) {
        self.saved_at_ms = Utc::now().timestamp_millis();
        let Some(ref path) = self.state_path else {
            return;
        };
        let snapshot = PersistedMeshState {
            devices: self.devices.clone(),
            nodes: self.nodes.values().cloned().collect(),
            settings: self.settings,
            calibrations: self.calibrations.clone(),
        };
        if let Some(parent) = path.parent() {
            let _ = std::fs::create_dir_all(parent);
        }
        if let Ok(bytes) = serde_json::to_vec(&snapshot) {
            let tmp = path.with_extension("tmp");
            if std::fs::write(&tmp, &bytes).is_ok() {
                let _ = std::fs::rename(&tmp, path);
            }
        }
    }
}

/// Lecturas de los nodos en disco, una por línea. Las del teléfono no hacen falta: las guarda su propio motor.
struct ReadingLog {
    path: PathBuf,
    lines: usize,
}

impl ReadingLog {
    fn open(path: PathBuf, now_ms: i64) -> (Self, Vec<GlucoseReading>) {
        let mut log = Self { path, lines: 0 };
        let mut kept = Vec::new();
        if let Ok(file) = File::open(&log.path) {
            for line in BufReader::new(file).lines().map_while(Result::ok) {
                log.lines += 1;
                // Una línea a medias, por un apagón, solo se pierde a sí misma
                kept.extend(serde_json::from_str::<GlucoseReading>(&line).ok().filter(|r| is_plausible(r, now_ms)));
            }
        }
        if kept.len() != log.lines {
            log.rewrite(&kept);
        }
        (log, kept)
    }

    fn append(&mut self, readings: &[GlucoseReading]) -> std::io::Result<()> {
        let mut text = String::new();
        for r in readings {
            text.push_str(&serde_json::to_string(r)?);
            text.push('\n');
        }
        let mut file = OpenOptions::new().create(true).append(true).open(&self.path)?;
        file.write_all(text.as_bytes())?;
        file.sync_data()?;
        self.lines += readings.len();
        Ok(())
    }

    fn rewrite(&mut self, readings: &[GlucoseReading]) {
        let text: String = readings.iter().filter_map(|r| serde_json::to_string(r).ok()).map(|l| l + "\n").collect();
        let tmp = self.path.with_extension("tmp");
        if std::fs::write(&tmp, text).and_then(|_| std::fs::rename(&tmp, &self.path)).is_ok() {
            self.lines = readings.len();
        }
    }
}

struct SharedServerData {
    readings: Mutex<Vec<GlucoseReading>>,
    /// Se toma siempre después de `readings`.
    reading_log: Mutex<Option<ReadingLog>>,
    api_secret: Mutex<String>,
    low_limit: Mutex<i32>,
    high_limit: Mutex<i32>,
    tz_offset_secs: Mutex<i32>,
    requests_served: AtomicU64,
    treatments: Mutex<nightscout::TreatmentLog>,
    mesh: Mutex<MeshState>,
    /// Lo que la app aprendió del historial: este servidor no guarda tantos días.
    forecaster: Mutex<Option<Arc<PersonalForecaster>>>,
}

impl SharedServerData {
    fn new() -> Self {
        Self {
            readings: Mutex::new(Vec::new()),
            reading_log: Mutex::new(None),
            api_secret: Mutex::new(String::new()),
            low_limit: Mutex::new(70),
            high_limit: Mutex::new(180),
            tz_offset_secs: Mutex::new(-6 * 3600),
            requests_served: AtomicU64::new(0),
            treatments: Mutex::default(),
            mesh: Mutex::new(MeshState::new()),
            forecaster: Mutex::default(),
        }
    }
}

struct ServerHandle {
    stop_flag: Arc<AtomicBool>,
    addr: SocketAddr,
    thread: Option<JoinHandle<()>>,
}

struct GlobalServer {
    data: Arc<SharedServerData>,
    handle: Mutex<Option<ServerHandle>>,
    last_error: Mutex<Option<String>>,
}

fn global_server() -> &'static GlobalServer {
    static INSTANCE: OnceLock<GlobalServer> = OnceLock::new();
    INSTANCE.get_or_init(|| GlobalServer {
        data: Arc::new(SharedServerData::new()),
        handle: Mutex::new(None),
        last_error: Mutex::new(None),
    })
}

/// Configure persistent JSON state file path for paired devices and mesh node metadata.
/// Call before `embedded_server_start` so paired Mesh node tokens survive restarts and Wi-Fi toggles.
#[uniffi::export]
pub fn embedded_server_set_state_path(path: String) {
    set_state_path_inner(&global_server().data, path.trim());
}

fn set_state_path_inner(data: &SharedServerData, path: &str) {
    if path.is_empty() {
        data.mesh.guard().state_path = None;
        *data.reading_log.guard() = None;
        return;
    }
    let path = PathBuf::from(path);
    if let Some(parent) = path.parent() {
        let _ = std::fs::create_dir_all(parent);
    }
    let calibrations = {
        let mut mesh = data.mesh.guard();
        mesh.load_from_disk(path.clone());
        mesh.calibrations.clone()
    };
    let mut store = data.readings.guard();
    let (log, kept) = ReadingLog::open(path.with_extension("readings.jsonl"), Utc::now().timestamp_millis());
    for r in kept {
        upsert_reading(&mut store, r, &calibrations);
    }
    *data.reading_log.guard() = Some(log);
}

/// Start the embedded Rust HTTP server (e.g. `bind_addr = "0.0.0.0:17580"` or `"127.0.0.1:0"`).
#[uniffi::export]
pub fn embedded_server_start(
    bind_addr: String,
    api_secret: String,
    low_limit: i32,
    high_limit: i32,
    tz_offset_secs: i32,
) -> EmbeddedServerStatus {
    let gs = global_server();
    embedded_server_stop();

    *gs.data.api_secret.guard() = api_secret.trim().to_string();
    *gs.data.low_limit.guard() = if low_limit > 0 { low_limit } else { 70 };
    *gs.data.high_limit.guard() = if high_limit > low_limit { high_limit } else { 180 };
    *gs.data.tz_offset_secs.guard() = tz_offset_secs;

    let addr_to_bind = if bind_addr.trim().is_empty() {
        "0.0.0.0:17580".to_string()
    } else {
        bind_addr.trim().to_string()
    };

    let listener = match TcpListener::bind(&addr_to_bind) {
        Ok(l) => l,
        Err(e) => {
            let msg = format!("failed to bind {addr_to_bind}: {e}");
            *gs.last_error.guard() = Some(msg);
            return embedded_server_status();
        }
    };
    let local_addr: SocketAddr = match listener.local_addr() {
        Ok(a) => a,
        Err(e) => {
            *gs.last_error.guard() = Some(format!("local_addr error: {e}"));
            return embedded_server_status();
        }
    };
    let stop_flag = Arc::new(AtomicBool::new(false));
    let stop_clone = stop_flag.clone();
    let data_clone = gs.data.clone();

    let join = thread::Builder::new()
        .name("nivela-embedded-http".into())
        .spawn(move || {
            serve_loop(listener, stop_clone, data_clone);
        });

    match join {
        Ok(th) => {
            *gs.last_error.guard() = None;
            *gs.handle.guard() = Some(ServerHandle {
                stop_flag,
                addr: local_addr,
                thread: Some(th),
            });
        }
        Err(e) => {
            *gs.last_error.guard() = Some(format!("thread spawn failed: {e}"));
        }
    }

    embedded_server_status()
}

/// Stop the embedded Rust HTTP server cleanly.
#[uniffi::export]
pub fn embedded_server_stop() -> EmbeddedServerStatus {
    let gs = global_server();
    let taken = gs.handle.guard().take();
    if let Some(mut h) = taken {
        h.stop_flag.store(true, Ordering::SeqCst);
        // El hilo duerme esperando una conexión: se le abre una para que vea que debe parar
        let ip = if h.addr.ip().is_unspecified() { IpAddr::V4(Ipv4Addr::LOCALHOST) } else { h.addr.ip() };
        let woken = (0..5).any(|_| TcpStream::connect_timeout(&SocketAddr::new(ip, h.addr.port()), Duration::from_secs(1)).is_ok());
        if let Some(th) = h.thread.take().filter(|t| woken || t.is_finished()) {
            let _ = th.join();
        }
        gs.data.mesh.guard().save_to_disk();
    }
    embedded_server_status()
}

/// Query current status of the embedded Rust HTTP server.
#[uniffi::export]
pub fn embedded_server_status() -> EmbeddedServerStatus {
    let gs = global_server();
    let guard = gs.handle.guard();
    let (running, bind_addr, port) = match guard.as_ref() {
        Some(h) if h.thread.as_ref().is_some_and(|t| !t.is_finished()) => (true, h.addr.to_string(), h.addr.port()),
        _ => (false, String::new(), 0),
    };
    let stored = gs.data.readings.guard().len() as u32;
    let served = gs.data.requests_served.load(Ordering::Relaxed);
    let last_error = gs.last_error.guard().clone();

    EmbeddedServerStatus {
        running,
        bind_addr,
        port,
        stored_readings: stored,
        requests_served: served,
        last_error,
    }
}

/// Upsert new glucose readings into the embedded server's deduplicated in-memory ring buffer.
#[uniffi::export]
pub fn embedded_server_upsert_readings(incoming: Vec<GlucoseReading>) -> u32 {
    upsert_readings_inner(&global_server().data, incoming)
}

/// Las lecturas del propio teléfono llevan `phone` (o `direct`); las demás las trajo un nodo.
fn is_from_mesh(r: &GlucoseReading) -> bool {
    !matches!(r.node_id.as_str(), "phone" | "direct" | "")
}

/// El id con que se guardan las lecturas de un nodo. Un equipo que se llame `phone` no puede pasar por el teléfono.
fn reading_node_id(node_id: &str) -> String {
    match node_id {
        "phone" | "direct" => format!("mesh-{node_id}"),
        _ => node_id.to_string(),
    }
}

fn is_plausible(r: &GlucoseReading, now_ms: i64) -> bool {
    (18..=800).contains(&r.sgv_mgdl) && (now_ms - KEEP_READINGS_MS..=now_ms + CLOCK_SLACK_MS).contains(&r.timestamp_ms)
}

/// Posiciones de las lecturas a menos de [`SAME_READING_MS`]. `store` está siempre ordenado por hora.
fn around(store: &[GlucoseReading], ts: i64) -> Range<usize> {
    store.partition_point(|x| x.timestamp_ms <= ts - SAME_READING_MS)..store.partition_point(|x| x.timestamp_ms < ts + SAME_READING_MS)
}

fn insert_in_order(store: &mut Vec<GlucoseReading>, r: GlucoseReading) {
    let at = store.partition_point(|x| x.timestamp_ms <= r.timestamp_ms);
    store.insert(at, r);
}

/// La lectura del mismo sensor más cercana a 5 minutos antes de `r` (entre 3 y 15).
fn reading_minutes_before<'a>(store: &'a [GlucoseReading], r: &GlucoseReading) -> Option<&'a GlucoseReading> {
    let minutes = |x: &GlucoseReading| (r.timestamp_ms - x.timestamp_ms) as f64 / 60_000.0;
    let end = store.partition_point(|x| x.timestamp_ms <= r.timestamp_ms - 3 * 60_000);
    store[..end]
        .iter()
        .rev()
        .take_while(|x| minutes(x) <= 15.0)
        .filter(|x| x.sensor_id == r.sensor_id)
        .min_by(|a, b| (minutes(a) - 5.0).abs().total_cmp(&(minutes(b) - 5.0).abs()))
}

/// El valor con la calibración del teléfono. Las lecturas de los nodos se guardan como las dio el sensor; las del
/// propio teléfono ya vienen calibradas.
fn calibrated(r: &GlucoseReading, calibrations: &Calibrations) -> i32 {
    is_from_mesh(r).then(|| calibrations.apply(&r.sensor_id, r.timestamp_ms, r.sgv_mgdl)).flatten().unwrap_or(r.sgv_mgdl)
}

/// Las lecturas como se enseñan. Todo lo que sale de este servidor pasa por aquí.
fn shown_readings(data: &SharedServerData) -> Vec<GlucoseReading> {
    let calibrations = data.mesh.guard().calibrations.clone();
    let mut all = data.readings.guard().clone();
    for r in &mut all {
        r.sgv_mgdl = calibrated(r, &calibrations);
    }
    all
}

/// Lo que la app aprendió del historial, para predecir también desde este servidor. Nada: la predicción de siempre.
#[uniffi::export]
pub fn embedded_server_set_forecaster(forecaster: Option<Arc<PersonalForecaster>>) {
    *global_server().data.forecaster.guard() = forecaster;
}

fn forecast_now(data: &SharedServerData, all: &[GlucoseReading], now_ms: i64) -> Vec<ForecastPoint> {
    // Un poco más de un día, que es lo que mira la predicción
    let recent = &all[all.partition_point(|r| r.timestamp_ms < now_ms - 25 * 3_600_000)..];
    let line = one_person(recent.iter().map(|r| {
        (r.sensor_id.as_str(), ForecastReading { time_ms: r.timestamp_ms, mgdl: r.sgv_mgdl.into() })
    }));
    // Un nodo oye también los sensores de otras personas, y lo aprendido es de quien lleva el teléfono
    let owner = recent.iter().rev().find(|r| !is_from_mesh(r)).map(|r| &r.sensor_id);
    let mine = recent.last().is_some_and(|last| owner.is_none_or(|o| o.eq_ignore_ascii_case(&last.sensor_id)));
    let personal = data.mesh.guard().settings.personal_forecast && mine;
    let forecaster = data.forecaster.guard().clone().filter(|_| personal);
    let offset_ms = i64::from(*data.tz_offset_secs.guard()) * 1000;
    current(&line, now_ms, forecaster.as_ref().map(|f| f.learned()), offset_ms)
}

/// Completa la flecha y el cambio que el nodo no sabe. La flecha resume la última media hora y el cambio, unos 5
/// minutos. Igual que `back/src/db.rs`.
fn fill_trend(store: &[GlucoseReading], r: &mut GlucoseReading, calibrations: &Calibrations) {
    let unknown = r.direction.is_empty() || r.direction == "NONE";
    if !unknown && r.delta_mgdl != 0.0 {
        return;
    }
    let Some(before) = reading_minutes_before(store, r) else {
        return;
    };
    let delta = f64::from(calibrated(r, calibrations) - calibrated(before, calibrations));
    let elapsed = (r.timestamp_ms - before.timestamp_ms) as f64 / 60_000.0;
    if unknown {
        let from = store.partition_point(|x| x.timestamp_ms < r.timestamp_ms - 30 * 60_000);
        let line: Vec<_> = store[from..]
            .iter()
            .take_while(|x| x.timestamp_ms < r.timestamp_ms)
            .filter(|x| x.sensor_id == r.sensor_id)
            .chain(std::iter::once(&*r))
            .map(|x| ForecastReading { time_ms: x.timestamp_ms, mgdl: calibrated(x, calibrations).into() })
            .collect();
        r.direction = direction_from_rate(arrow_rates(&line).pop().flatten().unwrap_or(delta / elapsed));
    }
    if r.delta_mgdl == 0.0 {
        r.delta_mgdl = delta;
    }
}

/// Guarda una lectura sin duplicarla. El teléfono manda sobre la mesh (su valor está calibrado) y entre nodos se
/// queda la primera, con el nodo y el RSSI de mejor señal. Igual que `back/src/db.rs`.
fn upsert_reading(store: &mut Vec<GlucoseReading>, mut r: GlucoseReading, calibrations: &Calibrations) {
    let near = around(store, r.timestamp_ms);
    if is_from_mesh(&r) {
        let Some(kept) = store[near].iter_mut().find(|x| x.sensor_id == r.sensor_id) else {
            fill_trend(store, &mut r, calibrations);
            return insert_in_order(store, r);
        };
        if is_from_mesh(kept) && r.rssi.is_some_and(|new| kept.rssi.is_none_or(|old| new > old)) {
            kept.rssi = r.rssi;
            kept.node_id = r.node_id;
        }
        return;
    }
    for i in near.rev() {
        if store[i].sensor_id == r.sensor_id && is_from_mesh(&store[i]) {
            store.remove(i);
        }
    }
    let nearest = around(store, r.timestamp_ms)
        .filter(|&i| store[i].sensor_id == r.sensor_id)
        .min_by_key(|&i| (store[i].timestamp_ms - r.timestamp_ms).abs());
    match nearest {
        Some(i) if store[i].timestamp_ms == r.timestamp_ms => store[i] = r,
        Some(i) => {
            store.remove(i);
            insert_in_order(store, r);
        }
        None => insert_in_order(store, r),
    }
}

fn upsert_readings_inner(data: &SharedServerData, incoming: Vec<GlucoseReading>) -> u32 {
    let calibrations = data.mesh.guard().calibrations.clone();
    let mut store = data.readings.guard();
    for r in incoming {
        if (18..=800).contains(&r.sgv_mgdl) {
            upsert_reading(&mut store, r, &calibrations);
        }
    }
    trim(&mut store);
    store.len() as u32
}

fn trim(store: &mut Vec<GlucoseReading>) {
    if store.len() > MAX_READINGS {
        let extra = store.len() - MAX_READINGS;
        store.drain(..extra);
    }
}

/// Guarda lo que trae un nodo. Primero en disco: al recibir la respuesta, el nodo lo borra de su cola.
fn store_mesh_readings(data: &SharedServerData, incoming: Vec<GlucoseReading>) -> std::io::Result<()> {
    let calibrations = data.mesh.guard().calibrations.clone();
    let mut store = data.readings.guard();
    let mut log = data.reading_log.guard();
    if let Some(log) = log.as_mut() {
        let new: Vec<_> = incoming
            .iter()
            .filter(|r| !store[around(&store, r.timestamp_ms)].iter().any(|x| x.sensor_id == r.sensor_id))
            .cloned()
            .collect();
        if !new.is_empty() {
            log.append(&new)?;
        }
    }
    for r in incoming {
        upsert_reading(&mut store, r, &calibrations);
    }
    trim(&mut store);
    if let Some(log) = log.as_mut().filter(|l| l.lines > 2 * MAX_READINGS) {
        let from = Utc::now().timestamp_millis() - KEEP_READINGS_MS;
        let kept: Vec<_> = store.iter().filter(|r| is_from_mesh(r) && r.timestamp_ms >= from).cloned().collect();
        log.rewrite(&kept);
    }
    Ok(())
}

/// Clear all readings stored in the embedded server buffer.
#[uniffi::export]
pub fn embedded_server_clear_readings() {
    let data = &global_server().data;
    let mut store = data.readings.guard();
    store.clear();
    if let Some(log) = data.reading_log.guard().as_mut() {
        log.rewrite(&[]);
    }
}

/// Un cliente en curso; al soltarse deja su sitio libre, también si su hilo falla.
struct ClientSlot(Arc<AtomicUsize>);

impl Drop for ClientSlot {
    fn drop(&mut self) {
        self.0.fetch_sub(1, Ordering::SeqCst);
    }
}

fn serve_loop(listener: TcpListener, stop: Arc<AtomicBool>, data: Arc<SharedServerData>) {
    let clients = Arc::new(AtomicUsize::new(0));
    // Espera dormido, sin gastar batería, hasta que alguien se conecta
    for stream in listener.incoming() {
        if stop.load(Ordering::SeqCst) {
            break;
        }
        let Ok(stream) = stream else {
            thread::sleep(Duration::from_millis(100));
            continue;
        };
        clients.fetch_add(1, Ordering::SeqCst);
        let slot = ClientSlot(clients.clone());
        if clients.load(Ordering::SeqCst) > MAX_CLIENTS {
            continue;
        }
        let data = data.clone();
        let _ = thread::Builder::new().name("nivela-embedded-client".into()).spawn(move || {
            let _slot = slot;
            handle_connection(stream, &data);
        });
    }
}

/// Lee de la conexión sin pasar de una hora límite, aunque los datos lleguen gota a gota.
struct TimedStream<'a> {
    stream: &'a TcpStream,
    until: Instant,
}

impl Read for TimedStream<'_> {
    fn read(&mut self, buf: &mut [u8]) -> std::io::Result<usize> {
        let left = self.until.saturating_duration_since(Instant::now());
        if left.is_zero() {
            return Err(std::io::ErrorKind::TimedOut.into());
        }
        self.stream.set_read_timeout(Some(left.min(Duration::from_secs(5))))?;
        self.stream.read(buf)
    }
}

fn handle_connection(mut stream: TcpStream, data: &SharedServerData) {
    let _ = stream.set_write_timeout(Some(Duration::from_secs(5)));
    let Ok(incoming) = stream.try_clone() else {
        return;
    };
    let mut reader = BufReader::new(TimedStream { stream: &incoming, until: Instant::now() + REQUEST_TIME });
    let mut head = reader.by_ref().take(MAX_HEAD_BYTES);

    let mut request_line = String::new();
    if head.read_line(&mut request_line).unwrap_or(0) == 0 {
        return;
    }
    let parts: Vec<&str> = request_line.split_whitespace().collect();
    if parts.len() < 2 {
        write_response(&mut stream, 400, "application/json", r#"{"error":"bad request"}"#);
        return;
    }
    let method = parts[0];
    let target = parts[1];

    // Parse headers
    let mut device_token_hdr = String::new();
    let mut api_secret_hdr = String::new();
    let mut host_hdr = String::new();
    let mut content_len: usize = 0;
    loop {
        let mut line = String::new();
        if head.read_line(&mut line).unwrap_or(0) == 0 {
            // Se cortó o no cabe: nunca se atiende una petición a medias
            let (status, error) = if head.limit() == 0 { (431, "headers too large") } else { (400, "incomplete request") };
            write_response(&mut stream, status, "application/json", &json!({ "error": error }).to_string());
            return;
        }
        let trimmed = line.trim();
        if trimmed.is_empty() {
            break;
        }
        if let Some((k, v)) = trimmed.split_once(':') {
            let key = k.trim().to_ascii_lowercase();
            let val = v.trim();
            if key == "x-device-token" {
                device_token_hdr = val.to_string();
            } else if key == "api-secret" || key == "x-api-secret" {
                api_secret_hdr = val.to_string();
            } else if key == "authorization" && api_secret_hdr.is_empty() {
                api_secret_hdr = val.strip_prefix("Bearer ").unwrap_or(val).to_string();
            } else if key == "host" {
                host_hdr = val.to_string();
            } else if key == "content-length" {
                content_len = val.parse::<usize>().unwrap_or(0);
            }
        }
    }

    if content_len > MAX_BODY_BYTES {
        write_response(&mut stream, 413, "application/json", r#"{"error":"body too large"}"#);
        return;
    }
    let mut req_body = Vec::new();
    if reader.take(content_len as u64).read_to_end(&mut req_body).is_err() || req_body.len() < content_len {
        write_response(&mut stream, 400, "application/json", r#"{"error":"incomplete body"}"#);
        return;
    }

    data.requests_served.fetch_add(1, Ordering::Relaxed);

    if method == "OPTIONS" {
        write_response(&mut stream, 204, "text/plain", "");
        return;
    }

    let (path, query) = target.split_once('?').unwrap_or((target, ""));
    // `token` es como lo mandan en la dirección los clientes de Nightscout
    let q_secret = query_param(query, "secret").or_else(|| query_param(query, "token")).map(|s| percent_decode(&s)).unwrap_or_default();
    let credential = if !device_token_hdr.is_empty() {
        device_token_hdr.as_str()
    } else if !api_secret_hdr.is_empty() {
        api_secret_hdr.as_str()
    } else {
        q_secret.as_str()
    };

    match (method, path) {
        ("GET" | "HEAD", "/health") => {
            let count = data.readings.guard().len();
            let body = json!({
                "ok": true,
                "service": "nivela-embedded",
                "version": env!("CARGO_PKG_VERSION"),
                "readings": count,
                "time": Utc::now().to_rfc3339()
            })
            .to_string();
            write_response(&mut stream, 200, "application/json; charset=utf-8", &body);
        }
        ("GET" | "HEAD", "/") => {
            let needs_key = !data.api_secret.guard().is_empty();
            let html = render_dashboard_html(needs_key);
            write_response(&mut stream, 200, "text/html; charset=utf-8", &html);
        }

        // ---- Pairing & Device Management ----
        ("POST", "/api/nivela/devices/pair-code") => {
            if !check_admin_secret(data, credential) {
                write_response(&mut stream, 401, "application/json", r#"{"error":"admin secret required"}"#);
                return;
            }
            handle_create_pair_code(&mut stream, data, &req_body, &host_hdr);
        }
        ("POST", "/api/nivela/devices/redeem") => {
            handle_redeem_pair_code(&mut stream, data, &req_body);
        }
        ("GET", "/api/nivela/devices") => {
            if !check_admin_secret(data, credential) {
                write_response(&mut stream, 401, "application/json", r#"{"error":"admin secret required"}"#);
                return;
            }
            let list: Vec<Value> = data
                .mesh
                .guard()
                .devices
                .iter()
                .map(device_to_json)
                .collect();
            let body = serde_json::to_string(&list).unwrap_or_else(|_| "[]".into());
            write_response(&mut stream, 200, "application/json; charset=utf-8", &body);
        }
        ("DELETE", p) if p.starts_with("/api/nivela/devices/") => {
            if !check_admin_secret(data, credential) {
                write_response(&mut stream, 401, "application/json", r#"{"error":"admin secret required"}"#);
                return;
            }
            let dev_id = percent_decode(p.trim_start_matches("/api/nivela/devices/"));
            let mut mesh = data.mesh.guard();
            let mut revoked = false;
            for d in &mut mesh.devices {
                if d.device_id == dev_id && d.active {
                    d.active = false;
                    revoked = true;
                }
            }
            if revoked {
                mesh.save_to_disk();
                write_response(&mut stream, 200, "application/json", r#"{"ok":true}"#);
            } else {
                write_response(&mut stream, 404, "application/json", r#"{"error":"not found"}"#);
            }
        }

        // ---- Mesh Node Operational Endpoints (STRICTLY mesh-node token ONLY) ----
        ("POST", "/api/nivela/mesh/heartbeat") => {
            let Some(dev) = authenticate_mesh_node(data, credential) else {
                write_response(
                    &mut stream,
                    401,
                    "application/json",
                    r#"{"error":"mesh node token (niv_dev_*) required; master api-secret is not accepted"}"#,
                );
                return;
            };
            handle_mesh_heartbeat(&mut stream, data, &dev, &req_body);
        }
        ("POST", "/api/nivela/mesh/ingest") => {
            let Some(dev) = authenticate_mesh_node(data, credential) else {
                write_response(
                    &mut stream,
                    401,
                    "application/json",
                    r#"{"error":"mesh node token (niv_dev_*) required; master api-secret is not accepted"}"#,
                );
                return;
            };
            handle_mesh_ingest(&mut stream, data, &dev, &req_body);
        }
        ("POST", "/api/nivela/mesh/lease/acquire") => {
            if authenticate_mesh_node(data, credential).is_none() {
                write_response(
                    &mut stream,
                    401,
                    "application/json",
                    r#"{"error":"mesh node token (niv_dev_*) required; master api-secret is not accepted"}"#,
                );
                return;
            }
            handle_mesh_lease_acquire(&mut stream, data, &req_body);
        }
        ("POST", "/api/nivela/mesh/lease/release") => {
            if authenticate_mesh_node(data, credential).is_none() {
                write_response(
                    &mut stream,
                    401,
                    "application/json",
                    r#"{"error":"mesh node token (niv_dev_*) required; master api-secret is not accepted"}"#,
                );
                return;
            }
            handle_mesh_lease_release(&mut stream, data, &req_body);
        }

        // ---- Mesh Admin Endpoints (admin secret ONLY) ----
        ("POST", p) if p.starts_with("/api/nivela/mesh/nodes/") && p.ends_with("/tasks") => {
            if !check_admin_secret(data, credential) {
                write_response(&mut stream, 401, "application/json", r#"{"error":"admin secret required"}"#);
                return;
            }
            let node_id = percent_decode(p.trim_start_matches("/api/nivela/mesh/nodes/").trim_end_matches("/tasks"));
            handle_create_node_task(&mut stream, data, &node_id, &req_body);
        }
        ("PATCH", p) if p.starts_with("/api/nivela/mesh/nodes/") => {
            if !check_admin_secret(data, credential) {
                write_response(&mut stream, 401, "application/json", r#"{"error":"admin secret required"}"#);
                return;
            }
            let node_id = percent_decode(p.trim_start_matches("/api/nivela/mesh/nodes/"));
            handle_rename_mesh_node(&mut stream, data, &node_id, &req_body);
        }
        ("DELETE", p) if p.starts_with("/api/nivela/mesh/nodes/") => {
            if !check_admin_secret(data, credential) {
                write_response(&mut stream, 401, "application/json", r#"{"error":"admin secret required"}"#);
                return;
            }
            let node_id = percent_decode(p.trim_start_matches("/api/nivela/mesh/nodes/"));
            let mut mesh = data.mesh.guard();
            let removed = mesh.nodes.remove(&node_id).is_some();
            mesh.sightings.retain(|(nid, _), _| nid != &node_id);
            mesh.leases.retain(|_, l| l.leader_node_id != node_id);
            if removed {
                mesh.save_to_disk();
                write_response(&mut stream, 200, "application/json", r#"{"ok":true}"#);
            } else {
                write_response(&mut stream, 404, "application/json", r#"{"error":"not found"}"#);
            }
        }

        // ---- Authenticated Read Endpoints (admin OR any active device token) ----
        ("GET" | "HEAD", "/api/nivela/mesh/nodes") => {
            if !check_read_auth(data, credential) {
                write_response(&mut stream, 401, "application/json", r#"{"error":"unauthorized"}"#);
                return;
            }
            let now_ms = Utc::now().timestamp_millis();
            let mesh = data.mesh.guard();
            let list: Vec<Value> = mesh.nodes.values().map(|n| node_to_json(n, now_ms)).collect();
            let body = serde_json::to_string(&list).unwrap_or_else(|_| "[]".into());
            write_response(&mut stream, 200, "application/json; charset=utf-8", &body);
        }
        ("GET" | "HEAD", "/api/nivela/mesh/topology") => {
            if !check_read_auth(data, credential) {
                write_response(&mut stream, 401, "application/json", r#"{"error":"unauthorized"}"#);
                return;
            }
            let now_ms = Utc::now().timestamp_millis();
            let mesh = data.mesh.guard();
            let topo = build_topology_json(&mesh, now_ms);
            write_response(&mut stream, 200, "application/json; charset=utf-8", &topo.to_string());
        }
        ("GET" | "HEAD", "/api/nivela/overview") => {
            if !check_read_auth(data, credential) {
                write_response(&mut stream, 401, "application/json", r#"{"error":"unauthorized"}"#);
                return;
            }
            let hours = query_param(query, "hours")
                .and_then(|s| s.parse::<i64>().ok())
                .unwrap_or(24)
                .clamp(1, 336);
            let now_ms = Utc::now().timestamp_millis();
            let since_ms = now_ms - hours * 3_600_000;
            let agp_since = now_ms - 7 * 86_400_000;
            let low = *data.low_limit.guard();
            let high = *data.high_limit.guard();
            let tz = *data.tz_offset_secs.guard();

            let all = shown_readings(data);
            let forecast = forecast_now(data, &all, now_ms);
            let personal_forecast = data.mesh.guard().settings.personal_forecast;
            let entries: Vec<GlucoseReading> = all
                .iter()
                .filter(|r| r.timestamp_ms >= since_ms)
                .cloned()
                .collect();
            let agp_entries: Vec<GlucoseReading> = all
                .iter()
                .filter(|r| r.timestamp_ms >= agp_since)
                .cloned()
                .collect();
            let latest = all.last().cloned();
            let age_seconds = latest
                .as_ref()
                .map(|l| ((now_ms - l.timestamp_ms) / 1000).max(0))
                .unwrap_or(0);

            let stats = compute_clinical_stats(entries.clone(), low, high);
            let agp = compute_agp_24h(agp_entries, tz);
            let mesh_nodes: Vec<Value> = data
                .mesh
                .guard()
                .nodes
                .values()
                .map(|n| node_to_json(n, now_ms))
                .collect();

            let entries_json: Vec<_> = entries.iter().map(reading_to_api_json).collect();
            let latest_json = latest.as_ref().map(reading_to_api_json);
            let body = json!({
                "serverTime": now_ms,
                "readOnly": true,
                "shareLabel": "Servidor embebido",
                "latest": latest_json,
                "ageSeconds": age_seconds,
                "windowHours": hours,
                "entries": entries_json,
                "treatments": [],
                "stats": {
                    "count": stats.count,
                    "averageMgdl": stats.average_mgdl,
                    "stdDevMgdl": stats.std_dev_mgdl,
                    "cvPercent": stats.cv_percent,
                    "gmiPercent": stats.gmi_percent,
                    "veryLowPct": stats.very_low_pct,
                    "lowPct": stats.low_pct,
                    "inRangePct": stats.in_range_pct,
                    "highPct": stats.high_pct,
                    "veryHighPct": stats.very_high_pct,
                    "minMgdl": stats.min_mgdl,
                    "maxMgdl": stats.max_mgdl,
                },
                "agp": agp,
                "activeSensors": collect_sensors(&all),
                "meshNodes": mesh_nodes,
                "forecast": forecast,
                "personalForecast": personal_forecast
            })
            .to_string();
            write_response(&mut stream, 200, "application/json; charset=utf-8", &body);
        }
        ("GET" | "HEAD", "/api/nivela/entries") => {
            if !check_read_auth(data, credential) {
                write_response(&mut stream, 401, "application/json", r#"{"error":"unauthorized"}"#);
                return;
            }
            let hours = query_param(query, "hours")
                .and_then(|s| s.parse::<i64>().ok())
                .unwrap_or(24)
                .clamp(1, 336);
            let now_ms = Utc::now().timestamp_millis();
            let since_ms = now_ms - hours * 3_600_000;
            let entries: Vec<_> = shown_readings(data)
                .iter()
                .filter(|r| r.timestamp_ms >= since_ms)
                .map(reading_to_api_json)
                .collect();
            let body = json!({
                "fromMs": since_ms,
                "toMs": now_ms,
                "count": entries.len(),
                "entries": entries
            })
            .to_string();
            write_response(&mut stream, 200, "application/json; charset=utf-8", &body);
        }
        ("GET" | "HEAD", "/api/nivela/settings") => {
            if !check_read_auth(data, credential) {
                write_response(&mut stream, 401, "application/json", r#"{"error":"unauthorized"}"#);
                return;
            }
            let settings = data.mesh.guard().settings;
            write_response(&mut stream, 200, "application/json; charset=utf-8", &json!(settings).to_string());
        }
        ("PUT", "/api/nivela/settings" | "/api/nivela/calibrations") => {
            // Un nodo solo trae lecturas: no decide cómo se ven
            if !check_read_auth(data, credential) || authenticate_mesh_node(data, credential).is_some() {
                write_response(&mut stream, 401, "application/json", r#"{"error":"unauthorized"}"#);
                return;
            }
            let (status, body) = if path.ends_with("/settings") { put_settings(data, &req_body) } else { put_calibrations(data, &req_body) };
            write_response(&mut stream, status, "application/json; charset=utf-8", &body.to_string());
        }
        ("GET" | "HEAD", "/api/nivela/export.csv") => {
            if !check_read_auth(data, credential) {
                write_response(&mut stream, 401, "application/json", r#"{"error":"unauthorized"}"#);
                return;
            }
            let all = shown_readings(data);
            let mut csv = String::from("timestamp_ms,date_iso,sgv_mgdl,sgv_mmol,delta_mgdl,direction,sensor_id,sensor_type\n");
            for r in &all {
                let iso = DateTime::from_timestamp_millis(r.timestamp_ms)
                    .map(|d| d.to_rfc3339())
                    .unwrap_or_default();
                csv.push_str(&format!(
                    "{},{},{},{:.1},{:.1},{},{},{}\n",
                    r.timestamp_ms,
                    iso,
                    r.sgv_mgdl,
                    mgdl_to_mmol(r.sgv_mgdl),
                    r.delta_mgdl,
                    r.direction,
                    r.sensor_id,
                    r.sensor_type
                ));
            }
            write_response(&mut stream, 200, "text/csv; charset=utf-8", &csv);
        }
        ("GET" | "HEAD", _) => {
            let (code, body) = nightscout::handle(data, path, query, credential).unwrap_or_else(|| (404, json!({ "error": "not found" })));
            write_response(&mut stream, code, "application/json; charset=utf-8", &body.to_string());
        }
        _ => {
            write_response(&mut stream, 404, "application/json", r#"{"error":"not found"}"#);
        }
    }
}

/// Responde con lo que queda: si otro equipo lo cambió después, lo suyo. Igual que en `back/src/api/nivela.rs`.
fn put_settings(data: &SharedServerData, body: &[u8]) -> (u16, Value) {
    let Ok(change) = serde_json::from_slice::<SettingsChange>(body) else {
        return (400, json!({ "error": "invalid settings" }));
    };
    let mut mesh = data.mesh.guard();
    if mesh.settings.receive(change, Utc::now().timestamp_millis()) {
        mesh.save_to_disk();
    }
    (200, json!(mesh.settings))
}

fn put_calibrations(data: &SharedServerData, body: &[u8]) -> (u16, Value) {
    let Ok(sensors) = serde_json::from_slice::<Vec<SensorCalibration>>(body) else {
        return (400, json!({ "error": "invalid calibrations" }));
    };
    let mut mesh = data.mesh.guard();
    match mesh.calibrations.set(sensors) {
        Ok(changed) => {
            if changed {
                mesh.save_to_disk();
            }
            (200, json!({ "ok": true, "changed": changed }))
        }
        Err(e) => (400, json!({ "error": e })),
    }
}

fn check_admin_secret(data: &SharedServerData, candidate: &str) -> bool {
    let expected = data.api_secret.guard().clone();
    if expected.is_empty() {
        return true;
    }
    if !candidate.is_empty() && candidate == expected {
        return true;
    }
    if let Some(dev) = validate_device_token(data, candidate) {
        return dev.role == "phone-admin";
    }
    false
}

fn check_read_auth(data: &SharedServerData, candidate: &str) -> bool {
    if check_admin_secret(data, candidate) {
        return true;
    }
    validate_device_token(data, candidate).is_some()
}

/// Strictly authenticates an active `niv_dev_*` token with `role == "mesh-node"`.
/// Master admin `api_secret` and `phone` tokens are NEVER accepted.
fn authenticate_mesh_node(data: &SharedServerData, candidate: &str) -> Option<StoredDevice> {
    let dev = validate_device_token(data, candidate)?;
    if dev.role == "mesh-node" {
        Some(dev)
    } else {
        None
    }
}

fn validate_device_token(data: &SharedServerData, candidate: &str) -> Option<StoredDevice> {
    if !candidate.starts_with("niv_dev_") {
        return None;
    }
    let hash = sha256_hex(candidate.as_bytes());
    let mut mesh = data.mesh.guard();
    let now_iso = Utc::now().to_rfc3339();
    for dev in &mut mesh.devices {
        if dev.active && dev.token_hash == hash {
            dev.last_used_at = Some(now_iso);
            return Some(dev.clone());
        }
    }
    None
}

fn handle_create_pair_code(stream: &mut TcpStream, data: &SharedServerData, body: &[u8], host_hdr: &str) {
    let req: Value = serde_json::from_slice(body).unwrap_or_else(|_| json!({}));
    let raw_role = req.get("role").and_then(|v| v.as_str()).unwrap_or("phone");
    let clean_role = match raw_role.trim().to_ascii_lowercase().as_str() {
        "mesh-node" | "mesh" | "node" => "mesh-node",
        "phone-admin" | "admin" => "phone-admin",
        _ => "phone",
    };
    let label = req.get("label").and_then(|v| v.as_str()).unwrap_or("").trim().to_string();
    let room = req.get("room").and_then(|v| v.as_str()).unwrap_or("").trim().to_string();
    let ttl_mins = req
        .get("ttlMinutes")
        .and_then(|v| v.as_i64())
        .unwrap_or(5)
        .clamp(1, 60);

    let now_ms = Utc::now().timestamp_millis();
    let expires_at_ms = now_ms + ttl_mins * 60_000;
    let code = random_pair_code();

    let server_url = req
        .get("serverUrl")
        .and_then(|v| v.as_str())
        .map(|s| s.trim().trim_end_matches('/').to_string())
        .filter(|s| !s.is_empty())
        .unwrap_or_else(|| {
            if host_hdr.trim().is_empty() {
                "http://127.0.0.1:17580".to_string()
            } else {
                format!("http://{}", host_hdr.trim())
            }
        });
    let qr_uri = format!(
        "nivela://pair?server={}&code={}&role={}",
        percent_encode(&server_url),
        code,
        clean_role
    );
    let expires_iso = DateTime::from_timestamp_millis(expires_at_ms)
        .map(|d| d.to_rfc3339())
        .unwrap_or_default();

    {
        let mut mesh = data.mesh.guard();
        mesh.pair_codes.retain(|c| !c.used && c.expires_at_ms > now_ms);
        mesh.pair_codes.push(PairCodeEntry {
            code: code.clone(),
            role: clean_role.to_string(),
            label: label.clone(),
            room: room.clone(),
            expires_at_ms,
            used: false,
        });
    }

    let resp = json!({
        "code": code,
        "role": clean_role,
        "label": label,
        "room": room,
        "serverUrl": server_url,
        "qrUri": qr_uri,
        "expiresAt": expires_iso
    });
    write_response(stream, 201, "application/json; charset=utf-8", &resp.to_string());
}

fn handle_redeem_pair_code(stream: &mut TcpStream, data: &SharedServerData, body: &[u8]) {
    let Ok(req) = serde_json::from_slice::<Value>(body) else {
        write_response(stream, 400, "application/json", r#"{"error":"invalid JSON"}"#);
        return;
    };
    let code = req
        .get("code")
        .and_then(|v| v.as_str())
        .unwrap_or("")
        .trim()
        .to_ascii_uppercase();
    if code.is_empty() {
        write_response(stream, 401, "application/json", r#"{"error":"invalid pair code"}"#);
        return;
    }
    let override_label = req.get("label").and_then(|v| v.as_str()).map(|s| s.trim()).filter(|s| !s.is_empty());
    let override_room = req.get("room").and_then(|v| v.as_str()).map(|s| s.trim()).filter(|s| !s.is_empty());
    let now_ms = Utc::now().timestamp_millis();

    let mut mesh = data.mesh.guard();
    let Some(entry) = mesh
        .pair_codes
        .iter_mut()
        .find(|c| c.code == code && !c.used && c.expires_at_ms >= now_ms)
    else {
        write_response(stream, 401, "application/json", r#"{"error":"invalid, used, or expired pair code"}"#);
        return;
    };
    entry.used = true;
    let role = entry.role.clone();
    let label = if !entry.label.is_empty() {
        entry.label.clone()
    } else {
        override_label.unwrap_or("").to_string()
    };
    let room = if !entry.room.is_empty() {
        entry.room.clone()
    } else {
        override_room.unwrap_or("").to_string()
    };

    let raw_token = format!("niv_dev_{}", random_hex(24));
    let device_id = format!("dev_{}", random_hex(8));
    let created_at = Utc::now().to_rfc3339();
    let dev = StoredDevice {
        device_id: device_id.clone(),
        token_hash: sha256_hex(raw_token.as_bytes()),
        label: label.clone(),
        role: role.clone(),
        room: room.clone(),
        created_at: created_at.clone(),
        last_used_at: None,
        active: true,
    };
    mesh.devices.push(dev);
    mesh.save_to_disk();

    let resp = json!({
        "ok": true,
        "deviceId": device_id,
        "deviceToken": raw_token,
        "label": label,
        "role": role,
        "room": room,
        "createdAt": created_at
    });
    write_response(stream, 200, "application/json; charset=utf-8", &resp.to_string());
}

fn handle_mesh_heartbeat(stream: &mut TcpStream, data: &SharedServerData, dev: &StoredDevice, body: &[u8]) {
    let Ok(req) = serde_json::from_slice::<Value>(body) else {
        write_response(stream, 400, "application/json", r#"{"error":"invalid JSON"}"#);
        return;
    };
    let node_id = req.get("nodeId").and_then(|v| v.as_str()).unwrap_or("").trim().to_string();
    if node_id.is_empty() {
        write_response(stream, 400, "application/json", r#"{"error":"nodeId is required"}"#);
        return;
    }
    let now_ms = Utc::now().timestamp_millis();
    let req_name = req.get("name").and_then(|v| v.as_str()).unwrap_or("").trim();
    let req_room = req.get("room").and_then(|v| v.as_str()).unwrap_or("").trim();
    let platform = req.get("platform").and_then(|v| v.as_str()).unwrap_or("").trim();
    let capabilities = req.get("capabilities").and_then(|v| v.as_str()).unwrap_or("passive").trim();
    let uptime_secs = req.get("uptimeSecs").and_then(|v| v.as_i64()).unwrap_or(0);
    let version = req.get("version").and_then(|v| v.as_str()).unwrap_or("").trim();

    let effective_name = if !dev.label.trim().is_empty() {
        dev.label.trim().to_string()
    } else if !req_name.is_empty() {
        req_name.to_string()
    } else {
        node_id.clone()
    };
    let effective_room = if !dev.room.trim().is_empty() {
        dev.room.trim().to_string()
    } else {
        req_room.to_string()
    };

    let mut mesh = data.mesh.guard();
    let before = mesh.nodes.get(&node_id).cloned();
    let (sightings_updated, top_sensor, top_rssi) =
        apply_sightings(&mut mesh, &node_id, req.get("sightings"), now_ms);
    upsert_node_record(
        &mut mesh,
        &node_id,
        &effective_name,
        &effective_room,
        platform,
        capabilities,
        top_sensor.as_deref(),
        top_rssi,
        uptime_secs,
        version,
        0,
        sightings_updated as i64,
        now_ms,
    );
    if let Some(node) = mesh.nodes.get_mut(&node_id) {
        let silent = req.get("bluetoothSilentSecs").and_then(|v| v.as_u64()).and_then(|s| u32::try_from(s).ok());
        node.bluetooth_heard_ms = silent.map(|s| now_ms - i64::from(s) * 1000);
    }
    let node_gatt = capabilities.split(',').any(|c| c.trim().eq_ignore_ascii_case("gatt"));
    let directives = directives_for_node(&mesh, &node_id, node_gatt, now_ms);
    let report = req.get("task").and_then(|v| serde_json::from_value::<MeshTaskReport>(v.clone()).ok());
    let mut tasks = Vec::new();
    if let Some(task) = mesh.nodes.get_mut(&node_id).and_then(|n| n.task.as_mut()) {
        if task.on_heartbeat(version, report.as_ref(), now_ms) {
            tasks.push(json!({"id": task.id, "type": task.kind}));
        }
    }
    mesh.save_after_beat(&node_id, before.as_ref(), now_ms);

    let resp = json!({
        "ok": true,
        "serverTime": now_ms,
        "nodeId": node_id,
        "sightingsUpdated": sightings_updated,
        "directives": directives,
        "tasks": tasks
    });
    write_response(stream, 200, "application/json; charset=utf-8", &resp.to_string());
}

fn handle_mesh_ingest(stream: &mut TcpStream, data: &SharedServerData, dev: &StoredDevice, body: &[u8]) {
    let Ok(req) = serde_json::from_slice::<Value>(body) else {
        write_response(stream, 400, "application/json", r#"{"error":"invalid JSON"}"#);
        return;
    };
    let node_id = req.get("nodeId").and_then(|v| v.as_str()).unwrap_or("").trim().to_string();
    if node_id.is_empty() {
        write_response(stream, 400, "application/json", r#"{"error":"nodeId is required"}"#);
        return;
    }
    let now_ms = Utc::now().timestamp_millis();
    let req_name = req.get("name").and_then(|v| v.as_str()).unwrap_or("").trim();
    let req_room = req.get("room").and_then(|v| v.as_str()).unwrap_or("").trim();
    let platform = req.get("platform").and_then(|v| v.as_str()).unwrap_or("").trim();
    let capabilities = req.get("capabilities").and_then(|v| v.as_str()).unwrap_or("passive").trim();
    let uptime_secs = req.get("uptimeSecs").and_then(|v| v.as_i64()).unwrap_or(0);
    let version = req.get("version").and_then(|v| v.as_str()).unwrap_or("").trim();

    let effective_name = if !dev.label.trim().is_empty() {
        dev.label.trim().to_string()
    } else if !req_name.is_empty() {
        req_name.to_string()
    } else {
        node_id.clone()
    };
    let effective_room = if !dev.room.trim().is_empty() {
        dev.room.trim().to_string()
    } else {
        req_room.to_string()
    };

    let sender = reading_node_id(&node_id);
    let incoming: Vec<GlucoseReading> = req
        .get("entries")
        .and_then(|v| v.as_array())
        .map(|arr| {
            arr.iter()
                .filter_map(|e| {
                    let sgv = e.get("sgv").and_then(|v| v.as_i64()).and_then(|v| i32::try_from(v).ok())?;
                    let date = e.get("date").and_then(|v| v.as_i64()).unwrap_or(now_ms);
                    let sensor_id = e
                        .get("sensorId")
                        .and_then(|v| v.as_str())
                        .unwrap_or("mesh-sensor")
                        .to_string();
                    let sensor_type = e
                        .get("sensorType")
                        .and_then(|v| v.as_str())
                        .unwrap_or("cgm")
                        .to_string();
                    let direction = e
                        .get("direction")
                        .and_then(|v| v.as_str())
                        .unwrap_or("NONE")
                        .to_string();
                    let delta = e.get("delta").and_then(|v| v.as_f64()).unwrap_or(0.0);
                    let rssi = e.get("rssi").and_then(|v| v.as_i64()).map(|v| v as i32);
                    Some(GlucoseReading {
                        id: format!("{sensor_id}_{date}"),
                        sgv_mgdl: sgv,
                        timestamp_ms: date,
                        direction,
                        delta_mgdl: delta,
                        sensor_id,
                        sensor_type,
                        node_id: sender.clone(),
                        rssi,
                    })
                })
                .filter(|r| is_plausible(r, now_ms))
                .collect()
        })
        .unwrap_or_default();

    let stored = incoming.len();
    if store_mesh_readings(data, incoming).is_err() {
        // El nodo las conserva y las vuelve a mandar
        write_response(stream, 503, "application/json", r#"{"error":"could not save readings"}"#);
        return;
    }

    let mut mesh = data.mesh.guard();
    let before = mesh.nodes.get(&node_id).cloned();
    let (sightings_updated, top_sensor, top_rssi) =
        apply_sightings(&mut mesh, &node_id, req.get("sightings"), now_ms);
    let fallback_sensor = req.get("sensorId").and_then(|v| v.as_str()).filter(|s| !s.is_empty());
    let fallback_rssi = req.get("rssi").and_then(|v| v.as_i64()).map(|v| v as i32);
    upsert_node_record(
        &mut mesh,
        &node_id,
        &effective_name,
        &effective_room,
        platform,
        capabilities,
        fallback_sensor.or(top_sensor.as_deref()),
        fallback_rssi.or(top_rssi),
        uptime_secs,
        version,
        stored as i64,
        sightings_updated as i64,
        now_ms,
    );
    let node_gatt = capabilities.split(',').any(|c| c.trim().eq_ignore_ascii_case("gatt"));
    let directives = directives_for_node(&mesh, &node_id, node_gatt, now_ms);
    mesh.save_after_beat(&node_id, before.as_ref(), now_ms);

    let resp = json!({
        "ok": true,
        "serverTime": now_ms,
        "nodeId": node_id,
        "stored": stored,
        "sightingsUpdated": sightings_updated,
        "directives": directives
    });
    write_response(stream, 200, "application/json; charset=utf-8", &resp.to_string());
}

fn handle_mesh_lease_acquire(stream: &mut TcpStream, data: &SharedServerData, body: &[u8]) {
    let Ok(req) = serde_json::from_slice::<Value>(body) else {
        write_response(stream, 400, "application/json", r#"{"error":"invalid JSON"}"#);
        return;
    };
    let node_id = req.get("nodeId").and_then(|v| v.as_str()).unwrap_or("").trim().to_string();
    let sensor_id = req.get("sensorId").and_then(|v| v.as_str()).unwrap_or("").trim().to_string();
    if node_id.is_empty() || sensor_id.is_empty() {
        write_response(stream, 400, "application/json", r#"{"error":"nodeId and sensorId are required"}"#);
        return;
    }
    let rssi = req.get("rssi").and_then(|v| v.as_i64()).map(|v| v as i32);
    let ttl_ms = req
        .get("ttlSeconds")
        .and_then(|v| v.as_i64())
        .map(|s| s.clamp(15, 180) * 1000)
        .unwrap_or(DEFAULT_LEASE_TTL_MS);
    let now_ms = Utc::now().timestamp_millis();

    let mut mesh = data.mesh.guard();
    let req_name = req
        .get("name")
        .and_then(|v| v.as_str())
        .map(|s| s.trim().to_string())
        .filter(|s| !s.is_empty())
        .or_else(|| mesh.nodes.get(&node_id).map(|n| n.name.clone()))
        .unwrap_or_else(|| node_id.clone());

    let existing = mesh.leases.get(&sensor_id).cloned();
    let (granted, leader_id, expires_at_ms, handoff_count, reason) = match existing {
        Some(cur) if cur.expires_at_ms > now_ms && cur.leader_node_id != node_id => (
            false,
            cur.leader_node_id,
            cur.expires_at_ms,
            cur.handoff_count,
            "held_by_active_leader",
        ),
        Some(cur) if cur.leader_node_id == node_id => {
            let next = MeshLeaseRecord {
                sensor_id: sensor_id.clone(),
                leader_node_id: node_id.clone(),
                leader_name: req_name,
                rssi: rssi.or(cur.rssi),
                acquired_at_ms: cur.acquired_at_ms,
                expires_at_ms: now_ms + ttl_ms,
                handoff_count: cur.handoff_count,
            };
            mesh.leases.insert(sensor_id.clone(), next.clone());
            (true, next.leader_node_id, next.expires_at_ms, next.handoff_count, "renewed")
        }
        prev => {
            let handoffs = prev.map(|p| p.handoff_count + 1).unwrap_or(1);
            let next = MeshLeaseRecord {
                sensor_id: sensor_id.clone(),
                leader_node_id: node_id.clone(),
                leader_name: req_name,
                rssi,
                acquired_at_ms: now_ms,
                expires_at_ms: now_ms + ttl_ms,
                handoff_count: handoffs,
            };
            mesh.leases.insert(sensor_id.clone(), next.clone());
            (true, next.leader_node_id, next.expires_at_ms, next.handoff_count, "acquired")
        }
    };

    let resp = json!({
        "granted": granted,
        "sensorId": sensor_id,
        "leaderNodeId": leader_id,
        "expiresAtMs": expires_at_ms,
        "handoffCount": handoff_count,
        "reason": reason
    });
    write_response(stream, 200, "application/json; charset=utf-8", &resp.to_string());
}

fn handle_mesh_lease_release(stream: &mut TcpStream, data: &SharedServerData, body: &[u8]) {
    let Ok(req) = serde_json::from_slice::<Value>(body) else {
        write_response(stream, 400, "application/json", r#"{"error":"invalid JSON"}"#);
        return;
    };
    let node_id = req.get("nodeId").and_then(|v| v.as_str()).unwrap_or("").trim();
    let sensor_id = req.get("sensorId").and_then(|v| v.as_str()).unwrap_or("").trim();
    let mut mesh = data.mesh.guard();
    let released = match mesh.leases.get(sensor_id) {
        Some(cur) if cur.leader_node_id == node_id => {
            mesh.leases.remove(sensor_id);
            true
        }
        _ => false,
    };
    let resp = json!({ "ok": true, "released": released });
    write_response(stream, 200, "application/json; charset=utf-8", &resp.to_string());
}

fn handle_rename_mesh_node(stream: &mut TcpStream, data: &SharedServerData, node_id: &str, body: &[u8]) {
    let Ok(req) = serde_json::from_slice::<Value>(body) else {
        write_response(stream, 400, "application/json", r#"{"error":"invalid JSON"}"#);
        return;
    };
    let now_ms = Utc::now().timestamp_millis();
    let mut mesh = data.mesh.guard();
    let Some(node) = mesh.nodes.get_mut(node_id) else {
        write_response(stream, 404, "application/json", r#"{"error":"not found"}"#);
        return;
    };
    if let Some(name) = req.get("name").and_then(|v| v.as_str()).map(|s| s.trim()).filter(|s| !s.is_empty()) {
        node.name = name.to_string();
        node.user_locked = true;
    }
    if let Some(room) = req.get("room").and_then(|v| v.as_str()) {
        node.room = room.trim().to_string();
        node.user_locked = true;
    }
    let out = node_to_json(node, now_ms);
    mesh.save_to_disk();
    write_response(stream, 200, "application/json; charset=utf-8", &out.to_string());
}

fn handle_create_node_task(stream: &mut TcpStream, data: &SharedServerData, node_id: &str, body: &[u8]) {
    let kind = serde_json::from_slice::<Value>(body)
        .ok()
        .and_then(|v| v.get("type").and_then(|t| t.as_str()).map(str::to_string));
    if kind.as_deref() != Some("update") {
        write_response(stream, 400, "application/json", r#"{"error":"unknown task type"}"#);
        return;
    }
    let now_ms = Utc::now().timestamp_millis();
    let mut mesh = data.mesh.guard();
    let Some(node) = mesh.nodes.get_mut(node_id) else {
        write_response(stream, 404, "application/json", r#"{"error":"node not found"}"#);
        return;
    };
    if !node.capabilities.split(',').any(|c| c.trim().eq_ignore_ascii_case("update")) {
        write_response(stream, 409, "application/json", r#"{"error":"node cannot update itself"}"#);
        return;
    }
    if !node.task.as_ref().is_some_and(|t| t.is_active(now_ms)) {
        node.task = Some(MeshTask::update(random_hex(6), &node.version, now_ms));
    }
    let out = node_to_json(node, now_ms);
    mesh.save_to_disk();
    write_response(stream, 202, "application/json; charset=utf-8", &out.to_string());
}

fn apply_sightings(
    mesh: &mut MeshState,
    node_id: &str,
    raw: Option<&Value>,
    now_ms: i64,
) -> (usize, Option<String>, Option<i32>) {
    let mut updated = 0usize;
    let mut top: Option<(String, i32)> = None;
    if let Some(arr) = raw.and_then(|v| v.as_array()) {
        for item in arr {
            let Some(sid) = item.get("sensorId").and_then(|v| v.as_str()).map(|s| s.trim()).filter(|s| !s.is_empty()) else {
                continue;
            };
            let Some(rssi) = item.get("rssi").and_then(|v| v.as_i64()).map(|v| v as i32) else {
                continue;
            };
            let key = (node_id.to_string(), sid.to_string());
            let prev_avg = mesh.sightings.get(&key).map(|s| s.rssi_avg);
            let rssi_avg = match prev_avg {
                Some(p) => 0.35 * f64::from(rssi) + 0.65 * p,
                None => f64::from(rssi),
            };
            mesh.sightings.insert(
                key,
                MeshSightingRecord {
                    node_id: node_id.to_string(),
                    sensor_id: sid.to_string(),
                    sensor_type: item.get("sensorType").and_then(|v| v.as_str()).unwrap_or("").to_string(),
                    mac: item.get("mac").and_then(|v| v.as_str()).unwrap_or("").to_string(),
                    name: item.get("name").and_then(|v| v.as_str()).unwrap_or("").to_string(),
                    rssi,
                    rssi_avg,
                    seen_at_ms: now_ms,
                },
            );
            updated += 1;
            if top.as_ref().map(|(_, r)| rssi > *r).unwrap_or(true) {
                top = Some((sid.to_string(), rssi));
            }
        }
    }
    mesh.sightings.retain(|_, s| now_ms - s.seen_at_ms <= SIGHTING_FRESH_MS * 2);
    match top {
        Some((s, r)) => (updated, Some(s), Some(r)),
        None => (updated, None, None),
    }
}

#[allow(clippy::too_many_arguments)]
fn upsert_node_record(
    mesh: &mut MeshState,
    node_id: &str,
    name: &str,
    room: &str,
    platform: &str,
    capabilities: &str,
    top_sensor: Option<&str>,
    top_rssi: Option<i32>,
    uptime_secs: i64,
    version: &str,
    entries_added: i64,
    sightings_added: i64,
    now_ms: i64,
) {
    let cap = if capabilities.is_empty() { "passive" } else { capabilities };
    match mesh.nodes.get_mut(node_id) {
        Some(existing) => {
            if !existing.user_locked {
                if !name.is_empty() {
                    existing.name = name.to_string();
                }
                if !room.is_empty() {
                    existing.room = room.to_string();
                }
            }
            if !platform.is_empty() {
                existing.platform = platform.to_string();
            }
            existing.capabilities = cap.to_string();
            existing.last_seen_ms = now_ms;
            if let Some(s) = top_sensor {
                existing.last_sensor_id = Some(s.to_string());
            }
            if let Some(r) = top_rssi {
                existing.last_rssi = Some(r);
            }
            if sightings_added > 0 {
                existing.last_heard_ms = Some(now_ms);
            }
            existing.entries_relayed += entries_added.max(0);
            existing.sightings_count += sightings_added.max(0);
            if uptime_secs > 0 {
                existing.uptime_secs = uptime_secs;
            }
            if !version.is_empty() {
                existing.version = version.to_string();
            }
        }
        None => {
            mesh.nodes.insert(
                node_id.to_string(),
                MeshNodeRecord {
                    node_id: node_id.to_string(),
                    name: name.to_string(),
                    room: room.to_string(),
                    user_locked: false,
                    platform: platform.to_string(),
                    capabilities: cap.to_string(),
                    last_seen_ms: now_ms,
                    last_sensor_id: top_sensor.map(|s| s.to_string()),
                    last_rssi: top_rssi,
                    last_heard_ms: (sightings_added > 0).then_some(now_ms),
                    bluetooth_heard_ms: None,
                    entries_relayed: entries_added.max(0),
                    sightings_count: sightings_added.max(0),
                    uptime_secs: uptime_secs.max(0),
                    version: version.to_string(),
                    task: None,
                },
            );
        }
    }
}

fn directives_for_node(mesh: &MeshState, node_id: &str, node_gatt: bool, now_ms: i64) -> Vec<Value> {
    let mut by_sensor: BTreeMap<String, Vec<&MeshSightingRecord>> = BTreeMap::new();
    for s in mesh.sightings.values() {
        if now_ms - s.seen_at_ms <= SIGHTING_FRESH_MS {
            by_sensor.entry(s.sensor_id.clone()).or_default().push(s);
        }
    }
    let mut out = Vec::new();
    for (sensor_id, list) in by_sensor {
        if !list.iter().any(|s| s.node_id == node_id) {
            continue;
        }
        let best = list
            .iter()
            .max_by(|a, b| a.rssi_avg.partial_cmp(&b.rssi_avg).unwrap_or(std::cmp::Ordering::Equal))
            .map(|s| s.node_id.clone());
        let lease = mesh.leases.get(&sensor_id).filter(|l| l.expires_at_ms > now_ms);
        let is_leader = node_gatt && best.as_deref() == Some(node_id);
        out.push(json!({
            "sensorId": sensor_id,
            "role": if is_leader { "leader" } else { "passive" },
            "recommendedNodeId": best,
            "activeLeaderNodeId": lease.map(|l| &l.leader_node_id),
            "leaseExpiresAtMs": lease.map(|l| l.expires_at_ms),
            "reason": if is_leader { "strongest_signal" } else { "passive_observer" }
        }));
    }
    out
}

fn build_topology_json(mesh: &MeshState, now_ms: i64) -> Value {
    let nodes: Vec<Value> = mesh.nodes.values().map(|n| node_to_json(n, now_ms)).collect();
    let online_nodes = mesh
        .nodes
        .values()
        .filter(|n| now_ms - n.last_seen_ms <= NODE_ONLINE_MS)
        .count();

    let mut by_sensor: BTreeMap<String, Vec<&MeshSightingRecord>> = BTreeMap::new();
    for s in mesh.sightings.values() {
        if now_ms - s.seen_at_ms <= SIGHTING_FRESH_MS {
            by_sensor.entry(s.sensor_id.clone()).or_default().push(s);
        }
    }
    let sensors: Vec<Value> = by_sensor
        .into_iter()
        .map(|(sensor_id, mut list)| {
            list.sort_by(|a, b| b.rssi_avg.partial_cmp(&a.rssi_avg).unwrap_or(std::cmp::Ordering::Equal));
            let rec = list.first().map(|s| s.node_id.clone());
            let lease = mesh.leases.get(&sensor_id).filter(|l| l.expires_at_ms > now_ms).map(|l| {
                json!({
                    "sensorId": l.sensor_id,
                    "leaderNodeId": l.leader_node_id,
                    "leaderName": l.leader_name,
                    "rssi": l.rssi,
                    "acquiredAtMs": l.acquired_at_ms,
                    "expiresAtMs": l.expires_at_ms,
                    "handoffCount": l.handoff_count
                })
            });
            let candidates: Vec<Value> = list
                .iter()
                .map(|s| {
                    json!({
                        "nodeId": s.node_id,
                        "sensorId": s.sensor_id,
                        "sensorType": s.sensor_type,
                        "mac": s.mac,
                        "name": s.name,
                        "rssi": s.rssi,
                        "rssiAvg": s.rssi_avg,
                        "seenAtMs": s.seen_at_ms
                    })
                })
                .collect();
            json!({
                "sensorId": sensor_id,
                "recommendedNodeId": rec,
                "activeLease": lease,
                "candidates": candidates
            })
        })
        .collect();

    json!({
        "serverTime": now_ms,
        "onlineNodes": online_nodes,
        "nodes": nodes,
        "sensors": sensors
    })
}

fn node_to_json(n: &MeshNodeRecord, now_ms: i64) -> Value {
    let age_secs = ((now_ms - n.last_seen_ms) / 1000).max(0);
    let online = now_ms - n.last_seen_ms <= NODE_ONLINE_MS;
    let mut out = json!({
        "nodeId": n.node_id,
        "name": n.name,
        "room": n.room,
        "platform": n.platform,
        "capabilities": n.capabilities,
        "lastSeenMs": n.last_seen_ms,
        "ageSeconds": age_secs,
        "online": online,
        "lastSensorId": n.last_sensor_id,
        "lastRssi": n.last_rssi,
        // Hace cuánto oyó un sensor, o `null` si nunca: sin esto, un nodo que ya no oye parece que manda datos
        "sensorAgeSeconds": n.last_heard_ms.map(|t| ((now_ms - t) / 1000).max(0)),
        "entriesRelayed": n.entries_relayed,
        "sightingsCount": n.sightings_count,
        "uptimeSecs": n.uptime_secs,
        "version": n.version
    });
    if let Some(heard) = n.bluetooth_heard_ms {
        out["bluetoothAgeSeconds"] = json!(((now_ms - heard) / 1000).max(0));
    }
    if let Some(task) = n.task.as_ref().and_then(|t| t.visible(now_ms)) {
        out["task"] = json!(task);
    }
    out
}

fn device_to_json(d: &StoredDevice) -> Value {
    json!({
        "deviceId": d.device_id,
        "label": d.label,
        "role": d.role,
        "room": d.room,
        "createdAt": d.created_at,
        "lastUsedAt": d.last_used_at,
        "active": d.active
    })
}

fn sha256_hex(bytes: &[u8]) -> String {
    let digest = Sha256::digest(bytes);
    let mut out = String::with_capacity(64);
    for b in digest {
        out.push_str(&format!("{b:02x}"));
    }
    out
}

fn random_bytes(len: usize) -> Vec<u8> {
    let mut buf = vec![0u8; len];
    if let Ok(mut f) = File::open("/dev/urandom") {
        if f.read_exact(&mut buf).is_ok() {
            return buf;
        }
    }
    // Deterministic fallback mixed with monotonic counter + nanosecond clock
    static COUNTER: AtomicU64 = AtomicU64::new(1);
    let mut out = Vec::with_capacity(len);
    while out.len() < len {
        let nanos = SystemTime::now()
            .duration_since(UNIX_EPOCH)
            .map(|d| d.as_nanos())
            .unwrap_or(0);
        let c = COUNTER.fetch_add(1, Ordering::Relaxed);
        let digest = Sha256::digest(format!("{nanos}:{c}:{:?}", thread::current().id()).as_bytes());
        out.extend_from_slice(&digest);
    }
    out.truncate(len);
    out
}

fn random_hex(num_bytes: usize) -> String {
    let bytes = random_bytes(num_bytes);
    let mut out = String::with_capacity(num_bytes * 2);
    for b in bytes {
        out.push_str(&format!("{b:02x}"));
    }
    out
}

fn random_pair_code() -> String {
    let bytes = random_bytes(6);
    bytes
        .into_iter()
        .map(|b| CODE_ALPHABET[(b as usize) % CODE_ALPHABET.len()] as char)
        .collect()
}

fn percent_encode(input: &str) -> String {
    let mut out = String::with_capacity(input.len() + 16);
    for b in input.bytes() {
        match b {
            b'A'..=b'Z' | b'a'..=b'z' | b'0'..=b'9' | b'-' | b'_' | b'.' | b'~' => out.push(b as char),
            _ => out.push_str(&format!("%{b:02X}")),
        }
    }
    out
}

fn percent_decode(input: &str) -> String {
    let bytes = input.as_bytes();
    let mut out = Vec::with_capacity(bytes.len());
    let mut i = 0;
    while i < bytes.len() {
        if bytes[i] == b'%' && i + 2 < bytes.len() {
            // Por bytes: cortar el &str en medio de un carácter no ASCII haría panic
            let hex = |b: u8| (b as char).to_digit(16);
            if let (Some(hi), Some(lo)) = (hex(bytes[i + 1]), hex(bytes[i + 2])) {
                out.push((hi * 16 + lo) as u8);
                i += 3;
                continue;
            }
        }
        out.push(bytes[i]);
        i += 1;
    }
    String::from_utf8_lossy(&out).to_string()
}

fn query_param(query: &str, key: &str) -> Option<String> {
    query.split('&').find_map(|pair| {
        let (k, v) = pair.split_once('=')?;
        if k == key {
            Some(v.to_string())
        } else {
            None
        }
    })
}

fn reading_to_api_json(r: &GlucoseReading) -> Value {
    let iso = DateTime::from_timestamp_millis(r.timestamp_ms)
        .map(|d| d.to_rfc3339())
        .unwrap_or_default();
    json!({
        "_id": r.id,
        "type": "sgv",
        "sgv": r.sgv_mgdl,
        "date": r.timestamp_ms,
        "dateString": iso,
        "direction": r.direction,
        "delta": r.delta_mgdl,
        "device": if r.sensor_id.is_empty() { "Nivela" } else { &r.sensor_id },
        "sensorId": r.sensor_id,
        "sensorType": r.sensor_type,
        "nodeId": if r.node_id.is_empty() { "embedded" } else { &r.node_id },
        "rssi": r.rssi,
        "source": "embedded"
    })
}

fn collect_sensors(all: &[GlucoseReading]) -> Vec<String> {
    let mut out = Vec::new();
    for r in all {
        if !r.sensor_id.is_empty() && !out.contains(&r.sensor_id) {
            out.push(r.sensor_id.clone());
        }
    }
    out
}

fn render_dashboard_html(needs_key: bool) -> String {
    let needs = if needs_key { "true" } else { "false" };
    format!(
        r##"<!doctype html>
<html lang="es"><head><meta charset="utf-8"><meta name="viewport" content="width=device-width,initial-scale=1">
<title>Nivela</title>
<style>
:root{{color-scheme:dark;--bg:#070d26;--card:#0e1740;--bd:#1f2e6e;--ink:#f4f7ff;--mut:#8fa0d4;--ac:#4c7bff;--ok:#22c55e;--hi:#f59e0b;--lo:#ef4444}}
*{{box-sizing:border-box}}body{{margin:0;min-height:100vh;background:var(--bg);color:var(--ink);font-family:system-ui,-apple-system,sans-serif;display:flex;justify-content:center;padding:20px}}
main{{width:100%;max-width:560px;display:flex;flex-direction:column;gap:14px}}
.card{{background:var(--card);border:1px solid var(--bd);border-radius:22px;padding:20px}}
.top{{display:flex;justify-content:space-between;align-items:center;font-size:13px;color:var(--mut)}}
.dot{{width:9px;height:9px;border-radius:50%;background:var(--ok);display:inline-block;margin-right:7px}}
.dot.stale{{background:var(--hi)}}
.hero{{display:flex;align-items:baseline;gap:14px;margin:10px 0 4px}}
.val{{font-size:68px;font-weight:800;line-height:1;font-variant-numeric:tabular-nums;letter-spacing:-2px}}
.meta{{display:flex;flex-direction:column;gap:4px}}
.dir{{font-size:28px;line-height:1}}
.sub{{color:var(--mut);font-size:14px}}
svg{{width:100%;height:170px;display:block;margin-top:8px}}
.stats{{display:grid;grid-template-columns:repeat(3,1fr);gap:10px;text-align:center}}
.stat b{{display:block;font-size:22px;font-variant-numeric:tabular-nums}}.stat span{{font-size:12px;color:var(--mut)}}
form{{display:flex;gap:8px;margin-top:10px}}
input{{flex:1;background:var(--bg);border:1px solid var(--bd);color:var(--ink);border-radius:12px;padding:11px 14px;font-size:15px}}
button{{background:var(--ac);color:#fff;border:0;border-radius:12px;padding:11px 18px;font-weight:600;font-size:15px;cursor:pointer}}
.err{{color:#fca5a5;font-size:13px;margin-top:8px}}
.hide{{display:none}}
</style></head><body><main>
<section id="auth" class="card hide">
  <h2 style="margin:0 0 6px;font-size:20px">Nivela</h2>
  <p class="sub" style="margin:0">Escribe la clave que muestra tu teléfono para ver las lecturas en vivo.</p>
  <form id="f"><input id="k" type="password" placeholder="Clave" autocomplete="off"><button>Entrar</button></form>
  <div id="e" class="err"></div>
</section>
<section id="app" class="card hide">
  <div class="top"><span><i id="dot" class="dot"></i><span id="age">Conectando…</span></span><span id="sen"></span></div>
  <div class="hero"><div id="val" class="val">--</div><div class="meta"><div id="dir" class="dir"></div><div id="del" class="sub"></div></div></div>
  <svg id="chart" viewBox="0 0 500 170" preserveAspectRatio="none"></svg>
</section>
<section id="sbox" class="card stats hide">
  <div class="stat"><b id="tir">--</b><span>En rango</span></div>
  <div class="stat"><b id="avg">--</b><span>Promedio</span></div>
  <div class="stat"><b id="cnt">--</b><span>Lecturas 6 h</span></div>
</section>
</main><script>
const NEEDS={needs};
const ARROWS={{DoubleUp:'⇈',SingleUp:'↑',FortyFiveUp:'↗',Flat:'→',FortyFiveDown:'↘',SingleDown:'↓',DoubleDown:'⇊'}};
const qs=new URLSearchParams(location.search);
if(qs.get('secret')){{localStorage.setItem('nivela_emb_key',qs.get('secret'));history.replaceState(null,'','/');}}
const $=id=>document.getElementById(id);
let key=localStorage.getItem('nivela_emb_key')||'';
$('f').onsubmit=ev=>{{ev.preventDefault();key=$('k').value.trim();localStorage.setItem('nivela_emb_key',key);$('e').textContent='';load();}};
function showAuth(msg){{$('auth').classList.remove('hide');$('app').classList.add('hide');$('sbox').classList.add('hide');if(msg)$('e').textContent=msg;}}
function draw(entries){{
  const svg=$('chart'); if(!entries||entries.length<2){{svg.innerHTML='';return;}}
  const now=Date.now(),from=now-6*3600e3;
  const pts=entries.filter(p=>p.date>=from);
  if(pts.length<2){{svg.innerHTML='';return;}}
  const ys=pts.map(p=>p.sgv),lo=Math.min(55,...ys),hi=Math.max(210,...ys);
  const X=t=>((t-from)/(now-from))*490+5, Y=v=>160-((v-lo)/(hi-lo||1))*148;
  const y70=Y(70),y180=Y(180);
  const d=pts.map((p,i)=>(i?'L':'M')+X(p.date).toFixed(1)+','+Y(p.sgv).toFixed(1)).join(' ');
  const last=pts[pts.length-1];
  svg.innerHTML=`<rect x="0" y="${{y180.toFixed(1)}}" width="500" height="${{Math.max(0,y70-y180).toFixed(1)}}" fill="#22c55e18"/>`+
    `<line x1="0" y1="${{y70.toFixed(1)}}" x2="500" y2="${{y70.toFixed(1)}}" stroke="#22c55e55" stroke-dasharray="4 4"/>`+
    `<line x1="0" y1="${{y180.toFixed(1)}}" x2="500" y2="${{y180.toFixed(1)}}" stroke="#f59e0b55" stroke-dasharray="4 4"/>`+
    `<path d="${{d}}" fill="none" stroke="#60a5fa" stroke-width="3" stroke-linecap="round" stroke-linejoin="round"/>`+
    `<circle cx="${{X(last.date).toFixed(1)}}" cy="${{Y(last.sgv).toFixed(1)}}" r="5" fill="#fff"/>`;
}}
async function load(){{
  if(NEEDS&&!key){{showAuth('');return;}}
  try{{
    const r=await fetch('/api/nivela/overview?hours=6',{{headers:key?{{'api-secret':key}}:{{}}}});
    if(r.status===401){{localStorage.removeItem('nivela_emb_key');key='';showAuth('Clave incorrecta.');return;}}
    const j=await r.json();
    $('auth').classList.add('hide');$('app').classList.remove('hide');$('sbox').classList.remove('hide');
    const l=j.latest;
    if(l){{
      $('val').textContent=l.sgv;
      $('dir').textContent=ARROWS[l.direction]||'';
      const d=Math.round(l.delta||0);
      $('del').textContent=(d>0?'+':'')+d+' mg/dL';
      const m=Math.floor((j.ageSeconds||0)/60);
      $('age').textContent=m<1?'Ahora mismo':`Hace ${{m}} min`;
      $('dot').className='dot'+(m>=15?' stale':'');
      $('sen').textContent=l.sensorId||'';
    }}else{{$('val').textContent='--';$('age').textContent='Sin lecturas aún';}}
    const st=j.stats||{{}};
    $('tir').textContent=st.count?Math.round(st.inRangePct||0)+'%':'--';
    $('avg').textContent=st.count?Math.round(st.averageMgdl||0):'--';
    $('cnt').textContent=st.count||0;
    draw(j.entries);
  }}catch(_){{$('age').textContent='Sin conexión con el teléfono';}}
}}
load();setInterval(load,15000);
</script></body></html>"##
    )
}

fn write_response(stream: &mut TcpStream, status: u16, content_type: &str, body: &str) {
    let reason = match status {
        200 => "OK",
        201 => "Created",
        202 => "Accepted",
        204 => "No Content",
        400 => "Bad Request",
        401 => "Unauthorized",
        404 => "Not Found",
        405 => "Method Not Allowed",
        409 => "Conflict",
        413 => "Content Too Large",
        431 => "Request Header Fields Too Large",
        503 => "Service Unavailable",
        _ => "OK",
    };
    let resp = format!(
        "HTTP/1.1 {status} {reason}\r\n\
         Content-Type: {content_type}\r\n\
         Content-Length: {}\r\n\
         Access-Control-Allow-Origin: *\r\n\
         Access-Control-Allow-Methods: GET, POST, PUT, PATCH, DELETE, OPTIONS\r\n\
         Access-Control-Allow-Headers: *\r\n\
         Connection: close\r\n\r\n{}",
        body.len(),
        body
    );
    let _ = stream.write_all(resp.as_bytes());
    let _ = stream.flush();
}

#[cfg(test)]
mod tests {
    use super::*;

    pub(super) fn http_req(port: u16, method: &str, path: &str, secret: Option<&str>, body: Option<&str>) -> (u16, String) {
        let mut s = TcpStream::connect(("127.0.0.1", port)).unwrap();
        let auth = secret
            .map(|k| format!("api-secret: {k}\r\n"))
            .unwrap_or_default();
        let payload = body.unwrap_or("");
        let ct = if body.is_some() {
            format!("Content-Type: application/json\r\nContent-Length: {}\r\n", payload.len())
        } else {
            String::new()
        };
        let req = format!(
            "{method} {path} HTTP/1.1\r\nHost: 192.168.1.50:{port}\r\n{auth}{ct}Connection: close\r\n\r\n{payload}"
        );
        s.write_all(req.as_bytes()).unwrap();
        let mut out = String::new();
        s.read_to_string(&mut out).unwrap();
        let status = out
            .lines()
            .next()
            .and_then(|l| l.split_whitespace().nth(1))
            .and_then(|n| n.parse::<u16>().ok())
            .unwrap_or(0);
        let resp_body = out.split_once("\r\n\r\n").map(|(_, b)| b.to_string()).unwrap_or_default();
        (status, resp_body)
    }

    #[test]
    fn percent_decode_survives_malformed_input() {
        assert_eq!(percent_decode("pc%20sala"), "pc sala");
        assert_eq!(percent_decode("%é%4"), "%é%4");
        assert_eq!(percent_decode("a%zz%41"), "a%zzA");
    }

    #[test]
    fn embedded_rust_server_serves_overview_csv_and_enforces_mesh_token_separation() {
        embedded_server_clear_readings();
        let state_file = std::env::temp_dir().join(format!(
            "nivela_emb_mesh_test_{}.json",
            Utc::now().timestamp_nanos_opt().unwrap_or(1)
        ));
        embedded_server_set_state_path(state_file.to_string_lossy().to_string());

        let now = Utc::now().timestamp_millis();
        let stored = embedded_server_upsert_readings(vec![
            GlucoseReading {
                id: "r1".into(),
                sgv_mgdl: 112,
                timestamp_ms: now - 120_000,
                direction: "Flat".into(),
                delta_mgdl: 0.0,
                sensor_id: "x22000DEMO1".into(),
                sensor_type: "aidex-x".into(),
                node_id: "phone".into(),
                rssi: None,
            },
            GlucoseReading {
                id: "r2".into(),
                sgv_mgdl: 118,
                timestamp_ms: now - 60_000,
                direction: "FortyFiveUp".into(),
                delta_mgdl: 6.0,
                sensor_id: "x22000DEMO1".into(),
                sensor_type: "aidex-x".into(),
                node_id: "phone".into(),
                rssi: None,
            },
        ]);
        assert_eq!(stored, 2);

        let st = embedded_server_start("127.0.0.1:0".into(), "mi-clave".into(), 70, 180, -6 * 3600);
        assert!(st.running);
        assert!(st.port > 0);

        // /health is always accessible
        let (code, h) = http_req(st.port, "GET", "/health", None, None);
        assert_eq!(code, 200);
        assert!(h.contains("nivela-embedded"));

        // /api/nivela/overview rejects missing secret and accepts admin secret
        assert_eq!(http_req(st.port, "GET", "/api/nivela/overview", None, None).0, 401);
        let (code, ov) = http_req(st.port, "GET", "/api/nivela/overview?hours=6", Some("mi-clave"), None);
        assert_eq!(code, 200);
        assert!(ov.contains("\"sgv\":118"));

        // Master admin secret MUST be rejected on Mesh endpoints!
        assert_eq!(
            http_req(st.port, "POST", "/api/nivela/mesh/heartbeat", Some("mi-clave"), Some(r#"{"nodeId":"pc"}"#)).0,
            401
        );
        assert_eq!(
            http_req(st.port, "POST", "/api/nivela/mesh/ingest", Some("mi-clave"), Some(r#"{"nodeId":"pc","entries":[]}"#)).0,
            401
        );

        // Admin creates a Mesh node pair code for room "Juegos"
        let (code, pc_raw) = http_req(
            st.port,
            "POST",
            "/api/nivela/devices/pair-code",
            Some("mi-clave"),
            Some(r#"{"role":"mesh-node","label":"PC Juegos","room":"Juegos"}"#),
        );
        assert_eq!(code, 201);
        let pc: Value = serde_json::from_str(&pc_raw).unwrap();
        let pair_code = pc["code"].as_str().unwrap().to_string();

        // Redeem once -> gets niv_dev_* mesh-node token; second redeem fails
        let (code, red_raw) = http_req(
            st.port,
            "POST",
            "/api/nivela/devices/redeem",
            None,
            Some(&json!({"code": pair_code}).to_string()),
        );
        assert_eq!(code, 200);
        let red: Value = serde_json::from_str(&red_raw).unwrap();
        let mesh_token = red["deviceToken"].as_str().unwrap().to_string();
        let dev_id = red["deviceId"].as_str().unwrap().to_string();
        assert!(mesh_token.starts_with("niv_dev_"));
        assert_eq!(red["room"], "Juegos");

        assert_eq!(
            http_req(st.port, "POST", "/api/nivela/devices/redeem", None, Some(&json!({"code": pair_code}).to_string())).0,
            401
        );

        // Mesh token works on heartbeat & enforces web-assigned room "Juegos"
        let hb = json!({
            "nodeId": "pc-win",
            "name": "DESKTOP",
            "room": "Otra",
            "platform": "windows-winrt",
            "capabilities": "passive,gatt",
            "sightings": [{"sensorId": "x22000DEMO1", "rssi": -55}]
        });
        let (code, hb_resp) = http_req(st.port, "POST", "/api/nivela/mesh/heartbeat", Some(&mesh_token), Some(&hb.to_string()));
        assert_eq!(code, 200);
        assert!(hb_resp.contains("\"leader\""));

        // Tarea de actualización: solo admin, solo nodos que saben hacerlo, y se entrega una vez
        let tasks_url = "/api/nivela/mesh/nodes/pc-win/tasks";
        let update = Some(r#"{"type":"update"}"#);
        assert_eq!(http_req(st.port, "POST", tasks_url, Some(&mesh_token), update).0, 401);
        assert_eq!(http_req(st.port, "POST", tasks_url, Some("mi-clave"), update).0, 409);
        let mut hb_up = hb.clone();
        hb_up["capabilities"] = json!("passive,gatt,update");
        hb_up["version"] = json!("0.2.1");
        let beat = |body: &Value| -> Value {
            let (code, raw) = http_req(st.port, "POST", "/api/nivela/mesh/heartbeat", Some(&mesh_token), Some(&body.to_string()));
            assert_eq!(code, 200);
            serde_json::from_str(&raw).unwrap()
        };
        assert_eq!(beat(&hb_up)["tasks"], json!([]));
        assert_eq!(http_req(st.port, "POST", tasks_url, Some("mi-clave"), Some(r#"{"type":"shell"}"#)).0, 400);
        assert_eq!(http_req(st.port, "POST", tasks_url, Some("mi-clave"), update).0, 202);
        assert_eq!(beat(&hb_up)["tasks"][0]["type"], "update");
        assert_eq!(beat(&hb_up)["tasks"], json!([]));
        hb_up["version"] = json!("0.2.2");
        beat(&hb_up);
        let nodes: Value =
            serde_json::from_str(&http_req(st.port, "GET", "/api/nivela/mesh/nodes", Some("mi-clave"), None).1).unwrap();
        assert_eq!(nodes[0]["version"], "0.2.2");
        assert_eq!(nodes[0]["task"]["status"], "done");

        // Mesh token CANNOT create new pair codes (admin only)
        assert_eq!(
            http_req(st.port, "POST", "/api/nivela/devices/pair-code", Some(&mesh_token), Some(r#"{"role":"phone"}"#)).0,
            401
        );

        // Topology reports the node with room "Juegos"
        let (code, topo_raw) = http_req(st.port, "GET", "/api/nivela/mesh/topology", Some("mi-clave"), None);
        assert_eq!(code, 200);
        let topo: Value = serde_json::from_str(&topo_raw).unwrap();
        assert_eq!(topo["onlineNodes"], 1);
        assert_eq!(topo["nodes"][0]["room"], "Juegos");
        assert_eq!(topo["nodes"][0]["name"], "PC Juegos");

        // Restart server & reload persisted state -> mesh token STILL works
        embedded_server_stop();
        embedded_server_set_state_path(state_file.to_string_lossy().to_string());
        let st2 = embedded_server_start("127.0.0.1:0".into(), "mi-clave".into(), 70, 180, -6 * 3600);
        assert_eq!(
            http_req(st2.port, "POST", "/api/nivela/mesh/heartbeat", Some(&mesh_token), Some(&hb.to_string())).0,
            200
        );

        // Revoke mesh device -> token immediately rejected
        assert_eq!(
            http_req(st2.port, "DELETE", &format!("/api/nivela/devices/{dev_id}"), Some("mi-clave"), None).0,
            200
        );
        assert_eq!(
            http_req(st2.port, "POST", "/api/nivela/mesh/heartbeat", Some(&mesh_token), Some(&hb.to_string())).0,
            401
        );

        let stopped = embedded_server_stop();
        assert!(!stopped.running);
        let _ = std::fs::remove_file(&state_file);
    }

    #[test]
    fn same_reading_keeps_phone_value_and_never_duplicates() {
        let data = SharedServerData::new();
        let r = |node: &str, ts: i64, sgv: i32, rssi: Option<i32>| GlucoseReading {
            id: format!("{node}_{ts}"),
            sgv_mgdl: sgv,
            timestamp_ms: ts,
            direction: "Flat".into(),
            delta_mgdl: 0.0,
            sensor_id: "x22000DEMO1".into(),
            sensor_type: "aidex-x".into(),
            node_id: node.into(),
            rssi,
        };
        let t = 1_800_000_000_000_i64;
        // Dos nodos oyen el mismo minuto con 25 s de diferencia
        upsert_readings_inner(&data, vec![r("a", t, 130, Some(-80)), r("b", t + 25_000, 130, Some(-50))]);
        {
            let store = data.readings.lock().unwrap();
            assert_eq!(store.len(), 1);
            assert_eq!((store[0].timestamp_ms, store[0].node_id.as_str()), (t, "b"));
        }
        // El teléfono sustituye ese valor; un nodo que llega después ya no lo cambia; el minuto siguiente es otra lectura
        upsert_readings_inner(&data, vec![r("phone", t + 2_000, 100, None)]);
        upsert_readings_inner(&data, vec![r("b", t + 20_000, 130, Some(-50)), r("b", t + 60_000, 131, Some(-50))]);
        let store = data.readings.lock().unwrap();
        assert_eq!(store.iter().map(|x| x.sgv_mgdl).collect::<Vec<_>>(), [100, 131]);
    }

    #[test]
    fn a_bump_barely_turns_the_arrow_of_a_node() {
        let data = SharedServerData::new();
        // Sube 18 en cinco minutos tras una bajada lenta: con solo dos lecturas saldría DoubleUp
        let values = [258, 258, 258, 258, 257, 257, 255, 252, 246, 244, 246, 256, 262, 264, 264, 264];
        let readings = values.iter().enumerate().map(|(i, &sgv_mgdl)| GlucoseReading {
            id: format!("b_{i}"),
            sgv_mgdl,
            timestamp_ms: 1_800_000_000_000 + i as i64 * 60_000,
            direction: "NONE".into(),
            delta_mgdl: 0.0,
            sensor_id: "x22000DEMO1".into(),
            sensor_type: "cgm".into(),
            node_id: "pi".into(),
            rssi: None,
        });
        upsert_readings_inner(&data, readings.collect());
        let store = data.readings.lock().unwrap();
        assert_eq!((store.len(), store[15].direction.as_str(), store[15].delta_mgdl), (16, "FortyFiveUp", 18.0));
    }

    /// Un servidor propio para cada prueba: el de verdad es único en el proceso.
    pub(super) fn serve(data: &Arc<SharedServerData>) -> u16 {
        *data.api_secret.guard() = "clave".into();
        let listener = TcpListener::bind("127.0.0.1:0").unwrap();
        let port = listener.local_addr().unwrap().port();
        let shared = data.clone();
        thread::spawn(move || serve_loop(listener, Arc::new(AtomicBool::new(false)), shared));
        port
    }

    pub(super) fn pair_node(port: u16) -> String {
        let (_, raw) = http_req(port, "POST", "/api/nivela/devices/pair-code", Some("clave"), Some(r#"{"role":"mesh-node"}"#));
        let code = serde_json::from_str::<Value>(&raw).unwrap()["code"].clone();
        let (_, raw) = http_req(port, "POST", "/api/nivela/devices/redeem", None, Some(&json!({ "code": code }).to_string()));
        serde_json::from_str::<Value>(&raw).unwrap()["deviceToken"].as_str().unwrap().to_string()
    }

    fn ingest(port: u16, token: &str, node: &str, entries: Value) -> u16 {
        let body = json!({ "nodeId": node, "entries": entries }).to_string();
        http_req(port, "POST", "/api/nivela/mesh/ingest", Some(token), Some(&body)).0
    }

    fn latest(port: u16) -> Value {
        let (_, raw) = http_req(port, "GET", "/api/nivela/overview?hours=6", Some("clave"), None);
        serde_json::from_str::<Value>(&raw).unwrap()["latest"].clone()
    }

    fn temp_state(name: &str) -> String {
        let dir = std::env::temp_dir().join(format!("nivela_{name}_{}", random_hex(6)));
        dir.join("mesh.json").to_string_lossy().to_string()
    }

    #[test]
    fn node_readings_survive_a_restart() {
        let path = temp_state("restart");
        let now = Utc::now().timestamp_millis();
        let data = Arc::new(SharedServerData::new());
        set_state_path_inner(&data, &path);
        let port = serve(&data);
        let token = pair_node(port);
        assert_eq!(ingest(port, &token, "pi", json!([{"sgv": 61, "date": now - 60_000, "sensorId": "x1"}])), 200);
        // Repetirla no la escribe dos veces
        assert_eq!(ingest(port, &token, "pi", json!([{"sgv": 61, "date": now - 60_000, "sensorId": "x1"}])), 200);

        // Android cerró Nivela: el nodo ya la borró de su cola
        let after = Arc::new(SharedServerData::new());
        set_state_path_inner(&after, &path);
        assert_eq!(latest(serve(&after))["sgv"], 61);
        assert_eq!(after.reading_log.guard().as_ref().unwrap().lines, 1);
    }

    #[test]
    fn a_node_keeps_its_readings_if_they_cannot_be_saved() {
        let data = Arc::new(SharedServerData::new());
        let port = serve(&data);
        let token = pair_node(port);
        *data.reading_log.guard() = Some(ReadingLog { path: "/no/existe/x.jsonl".into(), lines: 0 });
        let now = Utc::now().timestamp_millis();
        assert_eq!(ingest(port, &token, "pi", json!([{"sgv": 61, "date": now, "sensorId": "x1"}])), 503);
        assert!(data.readings.guard().is_empty());
    }

    #[test]
    fn a_wrong_clock_never_hides_real_readings() {
        let data = Arc::new(SharedServerData::new());
        let port = serve(&data);
        let token = pair_node(port);
        let now = Utc::now().timestamp_millis();
        let odd = json!([
            {"sgv": 100, "date": now + 3_600_000, "sensorId": "x1"},
            {"sgv": 101, "date": i64::MAX, "sensorId": "x1"},
            {"sgv": 102, "date": i64::MIN, "sensorId": "x1"},
            {"sgv": 4_294_967_396_i64, "date": now, "sensorId": "x1"},
            {"sgv": 62, "date": now - 60_000, "sensorId": "x1"}
        ]);
        assert_eq!(ingest(port, &token, "pi", odd), 200);
        assert_eq!(latest(port)["sgv"], 62);
        assert_eq!(data.readings.guard().len(), 1);
    }

    #[test]
    fn a_node_called_phone_does_not_replace_the_phone() {
        let data = Arc::new(SharedServerData::new());
        let port = serve(&data);
        let token = pair_node(port);
        let now = Utc::now().timestamp_millis();
        let mine = GlucoseReading {
            id: "a".into(), sgv_mgdl: 100, timestamp_ms: now, direction: "Flat".into(), delta_mgdl: 0.0,
            sensor_id: "x1".into(), sensor_type: "cgm".into(), node_id: "phone".into(), rssi: None,
        };
        upsert_readings_inner(&data, vec![mine]);
        assert_eq!(ingest(port, &token, "phone", json!([{"sgv": 140, "date": now, "sensorId": "x1"}])), 200);
        assert_eq!(latest(port)["sgv"], 100);
        assert_eq!(ingest(port, &token, "phone", json!([{"sgv": 141, "date": now + 60_000, "sensorId": "x1"}])), 200);
        assert_eq!(latest(port)["nodeId"], "mesh-phone");
    }

    #[test]
    fn a_node_that_sends_no_trend_gets_the_real_one() {
        let data = Arc::new(SharedServerData::new());
        let port = serve(&data);
        let token = pair_node(port);
        let now = Utc::now().timestamp_millis();
        let at = |min: i64, sgv: i32| json!({"sgv": sgv, "date": now - min * 60_000, "sensorId": "x1"});
        assert_eq!(ingest(port, &token, "pi", json!([at(6, 100), at(1, 85)])), 200);
        let last = latest(port);
        assert_eq!((last["delta"].as_f64(), last["direction"].as_str()), (Some(-15.0), Some("DoubleDown")));
        assert_eq!(data.readings.guard()[0].direction, "NONE");
    }

    #[test]
    fn a_stuck_client_does_not_block_the_others() {
        let port = serve(&Arc::new(SharedServerData::new()));
        let mut stuck = TcpStream::connect(("127.0.0.1", port)).unwrap();
        stuck.write_all(b"GET /health HTTP/1.1\r\nHost: x").unwrap();
        let start = Instant::now();
        assert_eq!(http_req(port, "GET", "/health", None, None).0, 200);
        assert!(start.elapsed() < Duration::from_secs(2), "{:?}", start.elapsed());
    }

    #[test]
    fn oversized_requests_are_refused() {
        let port = serve(&Arc::new(SharedServerData::new()));
        let answer = |request: String| {
            let mut s = TcpStream::connect(("127.0.0.1", port)).unwrap();
            s.write_all(request.as_bytes()).unwrap();
            let mut out = String::new();
            let _ = s.read_to_string(&mut out);
            out
        };
        assert!(answer("POST / HTTP/1.1\r\nContent-Length: 9999999999\r\n\r\n".into()).starts_with("HTTP/1.1 413"));
        // El límite cuadra justo con lo enviado, para que cerrar la conexión no descarte la respuesta
        let start = "GET / HTTP/1.1\r\nX: ";
        assert!(answer(format!("{start}{}", "a".repeat(MAX_HEAD_BYTES as usize - start.len()))).starts_with("HTTP/1.1 431"));
    }

    #[test]
    fn a_failure_in_one_request_leaves_the_server_working() {
        let data = Arc::new(SharedServerData::new());
        let port = serve(&data);
        let broken = data.clone();
        let _ = thread::spawn(move || {
            let _held = (broken.readings.lock(), broken.mesh.lock());
            panic!("fallo a propósito");
        })
        .join();
        assert_eq!(http_req(port, "GET", "/api/nivela/overview", Some("clave"), None).0, 200);
    }

    #[test]
    fn heartbeats_do_not_write_to_disk_every_time() {
        let path = temp_state("beats");
        let data = Arc::new(SharedServerData::new());
        set_state_path_inner(&data, &path);
        let port = serve(&data);
        let token = pair_node(port);
        let beat = |version: &str| {
            let body = json!({ "nodeId": "pi", "version": version }).to_string();
            assert_eq!(http_req(port, "POST", "/api/nivela/mesh/heartbeat", Some(&token), Some(&body)).0, 200);
        };
        beat("0.2.1");
        std::fs::remove_file(&path).unwrap();
        beat("0.2.1");
        assert!(!std::path::Path::new(&path).exists());
        beat("0.2.2");
        assert!(std::path::Path::new(&path).exists());
    }

    #[test]
    fn a_damaged_state_file_is_kept_aside() {
        let path = temp_state("damaged");
        std::fs::create_dir_all(std::path::Path::new(&path).parent().unwrap()).unwrap();
        std::fs::write(&path, "{\"devices\": [").unwrap();
        set_state_path_inner(&SharedServerData::new(), &path);
        assert!(std::path::Path::new(&path).with_extension("corrupt").exists());
    }

    #[test]
    fn publishing_a_full_day_again_is_fast() {
        let data = SharedServerData::new();
        let day = |shift: i64| -> Vec<GlucoseReading> {
            (0..1_500)
                .map(|i| GlucoseReading {
                    id: format!("{i}"), sgv_mgdl: 110, timestamp_ms: 1_800_000_000_000 + shift + i * 60_000, direction: "Flat".into(),
                    delta_mgdl: 0.0, sensor_id: "x1".into(), sensor_type: "cgm".into(), node_id: "phone".into(), rssi: None,
                })
                .collect()
        };
        for d in 0..14 {
            upsert_readings_inner(&data, day(d * 90_000_000));
        }
        let start = Instant::now();
        assert_eq!(upsert_readings_inner(&data, day(13 * 90_000_000)), 21_000);
        println!("día repetido: {:?}", start.elapsed());
        assert!(data.readings.guard().windows(2).all(|w| w[0].timestamp_ms <= w[1].timestamp_ms));
    }

    #[test]
    fn a_node_says_when_it_last_heard_any_device() {
        let path = temp_state("bluetooth");
        let data = Arc::new(SharedServerData::new());
        set_state_path_inner(&data, &path);
        let port = serve(&data);
        let token = pair_node(port);
        let mut age = |silent: &str| {
            let body = format!(r#"{{"nodeId":"esp32"{silent}}}"#);
            assert_eq!(http_req(port, "POST", "/api/nivela/mesh/heartbeat", Some(&token), Some(&body)).0, 200);
            node_to_json(&data.mesh.guard().nodes["esp32"], Utc::now().timestamp_millis())["bluetoothAgeSeconds"].as_i64()
        };
        assert_eq!(age(""), None);
        assert!((400..405).contains(&age(r#","bluetoothSilentSecs":400"#).unwrap()));
        assert_eq!(age(""), None);
    }

    #[test]
    fn a_node_that_stops_hearing_says_since_when() {
        let mut mesh = MeshState::new();
        let mut beat = |now_ms: i64, heard: i64| {
            upsert_node_record(&mut mesh, "pc", "PC", "", "", "", None, heard.gt(&0).then_some(-93), 1, "", 0, heard, now_ms);
            node_to_json(&mesh.nodes["pc"], now_ms)["sensorAgeSeconds"].clone()
        };
        assert_eq!(beat(1_000_000, 0), Value::Null);
        assert_eq!(beat(2_000_000, 1), json!(0));
        assert_eq!(beat(5_600_000, 0), json!(3_600));
        // Un archivo guardado por una versión anterior se sigue leyendo
        let mut old = serde_json::to_value(&mesh.nodes["pc"]).unwrap();
        old.as_object_mut().unwrap().remove("last_heard_ms");
        assert_eq!(serde_json::from_value::<MeshNodeRecord>(old).unwrap().last_heard_ms, None);
    }

    #[test]
    fn predicts_and_calibrates_like_the_home_server() {
        let path = temp_state("shared");
        let data = Arc::new(SharedServerData::new());
        set_state_path_inner(&data, &path);
        let port = serve(&data);
        let node = pair_node(port);
        let now = Utc::now().timestamp_millis();
        let put = |route: &str, key: &str, body: Value| {
            let (status, raw) = http_req(port, "PUT", &format!("/api/nivela/{route}"), Some(key), Some(&body.to_string()));
            (status, serde_json::from_str::<Value>(&raw).unwrap())
        };
        let overview = || {
            let (_, raw) = http_req(port, "GET", "/api/nivela/overview?hours=6", Some("clave"), None);
            serde_json::from_str::<Value>(&raw).unwrap()
        };

        // Un día de un nodo, leído sin calibrar
        let day: Value = (0..288).rev().map(|i| json!({"sgv": 100, "date": now - 30_000 - i * 300_000, "sensorId": "x1"})).collect();
        assert_eq!(ingest(port, &node, "pi", day), 200);
        let calibration = json!([{"sensorId": "X1", "past": true, "points": [{"timeMs": now, "a": 1.0, "b": 25.0}]}]);
        assert_eq!(put("calibrations", &node, calibration.clone()).0, 401);
        assert_eq!(put("calibrations", "clave", json!([{"sensorId": "X1", "points": [{"timeMs": now, "a": 0.0, "b": 0.0}]}])).0, 400);
        assert_eq!(put("calibrations", "clave", calibration).1["changed"], true);
        let seen = overview();
        assert_eq!((&seen["latest"]["sgv"], &seen["stats"]["minMgdl"]), (&json!(125), &json!(125)));
        let (_, csv) = http_req(port, "GET", "/api/nivela/export.csv", Some("clave"), None);
        assert!(csv.contains(",125,") && !csv.contains(",100,"));
        let (_, sgv) = http_req(port, "GET", "/api/v1/entries.json?count=1", Some("clave"), None);
        assert_eq!(serde_json::from_str::<Value>(&sgv).unwrap()[0]["sgv"], 125);
        assert!(data.readings.guard().iter().all(|r| r.sgv_mgdl == 100), "se guarda lo que dio el sensor");

        assert_eq!(seen["forecast"].as_array().unwrap().len(), 7);
        assert_eq!(seen["forecast"][6]["mgdl"].as_f64(), Some(125.0));

        // El ajuste vale para todos, y un nodo no lo puede tocar
        assert_eq!(put("settings", &node, json!({"personalForecast": true})).0, 401);
        assert_eq!(put("settings", "clave", json!({"personalForecast": true})).1["personalForecast"], true);
        assert_eq!(overview()["forecast"].as_array().unwrap().len(), 7, "la app aún no ha aprendido");
        let history: Vec<_> = (0..2000).map(|i| crate::forecast::ForecastReading { time_ms: now - (2000 - i) * 300_000, mgdl: 125.0 }).collect();
        *data.forecaster.guard() = crate::forecast::learn_forecast(history, vec![]);
        assert_eq!(overview()["forecast"].as_array().unwrap().len(), 25);

        // Lo aprendido es de quien lleva el teléfono, no de otra persona que oye el nodo
        let mine = GlucoseReading {
            id: "a".into(), sgv_mgdl: 100, timestamp_ms: now - 60_000, direction: "Flat".into(), delta_mgdl: 0.0,
            sensor_id: "mine".into(), sensor_type: "cgm".into(), node_id: "phone".into(), rssi: None,
        };
        upsert_readings_inner(&data, vec![mine]);
        assert_eq!(overview()["forecast"].as_array().unwrap().len(), 7);

        let after = Arc::new(SharedServerData::new());
        set_state_path_inner(&after, &path);
        assert!(after.mesh.guard().settings.personal_forecast);
        assert_eq!(latest(serve(&after))["sgv"], 125, "la calibración sigue al reiniciar");
    }
}
