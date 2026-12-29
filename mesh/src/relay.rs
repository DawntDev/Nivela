use std::collections::BTreeMap;
use std::net::SocketAddr;
use std::sync::Arc;
use std::time::Duration;

use axum::extract::State;
use axum::http::{HeaderMap, StatusCode};
use axum::response::{IntoResponse, Response};
use axum::routing::{get, post};
use axum::{Json, Router};
use chrono::Utc;
use reqwest::Client;
use serde::{Deserialize, Serialize};
use serde_json::{json, Value};
use sha1::{Digest, Sha1};
use tokio::net::TcpListener;
use tokio::sync::{watch, Mutex};
use tracing::{info, warn};

use crate::handoff::{HandoffManager, LeaseDecision};
use crate::sensors::MatchedSensor;
use crate::spool::{EntrySpool, GlucoseEntry};
use crate::traffic::Traffic;
use crate::update::{MeshTask, TaskReport};

#[derive(Debug, Clone, Deserialize, Serialize)]
pub struct MeshDirective {
    #[serde(rename = "sensorId")]
    pub sensor_id: String,
    pub role: String,
    #[serde(rename = "recommendedNodeId")]
    pub recommended_node_id: Option<String>,
    #[serde(rename = "activeLeaderNodeId")]
    pub active_leader_node_id: Option<String>,
    #[serde(rename = "leaseExpiresAtMs")]
    pub lease_expires_at_ms: Option<i64>,
    pub reason: String,
}

#[derive(Debug, Clone, Deserialize)]
pub struct HeartbeatResponse {
    pub ok: bool,
    #[serde(rename = "sightingsUpdated", default)]
    pub sightings_updated: usize,
    #[serde(default)]
    pub directives: Vec<MeshDirective>,
    #[serde(default)]
    pub tasks: Vec<MeshTask>,
}

/// Por qué no se pudo entregar un lote de lecturas.
#[derive(Debug)]
pub enum IngestError {
    /// El servidor contestó que este contenido no le vale: insistir con lo mismo no sirve.
    Rejected(String),
    /// Sin conexión, sin permiso o servidor ocupado: el lote está bien y hay que esperar.
    Unavailable(String),
}

#[derive(Debug, Clone, Deserialize)]
pub struct IngestResponse {
    #[allow(dead_code)]
    pub ok: bool,
    #[serde(default)]
    pub stored: usize,
    #[serde(default)]
    pub directives: Vec<MeshDirective>,
}

/// HTTP client talking to `nivela-back` Mesh Coordinator endpoints.
#[derive(Clone)]
pub struct CoordinatorClient {
    http: Client,
    base_url: String,
    api_secret: String,
    pub node_id: String,
    pub node_name: String,
    pub room: String,
    pub platform: String,
    pub capabilities: String,
    pub version: String,
    pub traffic: Arc<Traffic>,
}

impl CoordinatorClient {
    pub fn new(
        base_url: String,
        api_secret: String,
        node_id: String,
        node_name: String,
        room: String,
        platform: String,
        capabilities: String,
    ) -> Self {
        let http = Client::builder()
            .timeout(Duration::from_secs(12))
            .user_agent(format!("nivela-mesh/{}", env!("CARGO_PKG_VERSION")))
            .build()
            .expect("failed to build reqwest HTTP client");

        Self {
            http,
            base_url: base_url.trim_end_matches('/').to_string(),
            api_secret,
            node_id,
            node_name,
            room,
            platform,
            capabilities,
            version: env!("CARGO_PKG_VERSION").to_string(),
            traffic: Arc::default(),
        }
    }

    /// Manda `body` y devuelve el código y el contenido de la respuesta, anotando cuánto se envió y recibió.
    async fn post_json(&self, path: &str, body: &Value) -> Result<(StatusCode, Vec<u8>), reqwest::Error> {
        let mut req = self.http.post(format!("{}{}", self.base_url, path)).json(body);
        if !self.api_secret.is_empty() {
            req = req.header("api-secret", &self.api_secret);
        }
        let req = req.build()?;
        let sent = req.url().as_str().len()
            + headers_len(req.headers())
            + req.body().and_then(|b| b.as_bytes()).map_or(0, <[u8]>::len);
        let resp = self.http.execute(req).await?;
        let status = resp.status();
        let received = headers_len(resp.headers());
        self.traffic.add(sent, received);
        let bytes = resp.bytes().await?;
        self.traffic.add(0, bytes.len());
        Ok((status, bytes.to_vec()))
    }

    pub async fn send_heartbeat(
        &self,
        uptime_secs: i64,
        sightings: &[MatchedSensor],
        task: Option<&TaskReport>,
    ) -> Result<HeartbeatResponse, String> {
        let mut body = json!({
            "nodeId": self.node_id,
            "name": self.node_name,
            "room": self.room,
            "platform": self.platform,
            "capabilities": self.capabilities,
            "uptimeSecs": uptime_secs,
            "version": self.version,
            "sightings": sightings,
        });
        if let Some(report) = task {
            body["task"] = json!(report);
        }
        let (status, reply) = self
            .post_json("/api/nivela/mesh/heartbeat", &body)
            .await
            .map_err(|e| format!("heartbeat HTTP error: {e}"))?;

        if !status.is_success() {
            let text = String::from_utf8_lossy(&reply);
            return Err(format!("heartbeat HTTP {status}: {text}"));
        }
        serde_json::from_slice::<HeartbeatResponse>(&reply)
            .map_err(|e| format!("heartbeat JSON decode error: {e}"))
    }

    pub async fn send_ingest(
        &self,
        uptime_secs: i64,
        sightings: &[MatchedSensor],
        entries: &[GlucoseEntry],
    ) -> Result<IngestResponse, IngestError> {
        let body = json!({
            "nodeId": self.node_id,
            "name": self.node_name,
            "room": self.room,
            "platform": self.platform,
            "capabilities": self.capabilities,
            "uptimeSecs": uptime_secs,
            "version": self.version,
            "sightings": sightings,
            "entries": entries,
        });
        let (status, reply) = self
            .post_json("/api/nivela/mesh/ingest", &body)
            .await
            .map_err(|e| IngestError::Unavailable(format!("ingest HTTP error: {e}")))?;

        if !status.is_success() {
            let text = String::from_utf8_lossy(&reply);
            let detail = format!("ingest HTTP {status}: {text}");
            return Err(match status.as_u16() {
                400 | 413 | 422 | 500 => IngestError::Rejected(detail),
                _ => IngestError::Unavailable(detail),
            });
        }
        serde_json::from_slice::<IngestResponse>(&reply)
            .map_err(|e| IngestError::Unavailable(format!("ingest JSON decode error: {e}")))
    }

    pub async fn acquire_lease(
        &self,
        sensor_id: &str,
        rssi: Option<i32>,
        ttl_secs: i64,
    ) -> Result<LeaseDecision, String> {
        let body = json!({
            "nodeId": self.node_id,
            "name": self.node_name,
            "sensorId": sensor_id,
            "rssi": rssi,
            "ttlSeconds": ttl_secs,
        });
        let (status, reply) = self
            .post_json("/api/nivela/mesh/lease/acquire", &body)
            .await
            .map_err(|e| format!("lease acquire HTTP error: {e}"))?;

        if !status.is_success() {
            let text = String::from_utf8_lossy(&reply);
            return Err(format!("lease acquire HTTP {status}: {text}"));
        }
        serde_json::from_slice::<LeaseDecision>(&reply)
            .map_err(|e| format!("lease acquire JSON decode error: {e}"))
    }

    pub async fn release_lease(&self, sensor_id: &str) -> Result<(), String> {
        let body = json!({
            "nodeId": self.node_id,
            "sensorId": sensor_id,
        });
        let (status, reply) = self
            .post_json("/api/nivela/mesh/lease/release", &body)
            .await
            .map_err(|e| format!("lease release HTTP error: {e}"))?;

        if !status.is_success() {
            let text = String::from_utf8_lossy(&reply);
            return Err(format!("lease release HTTP {status}: {text}"));
        }
        Ok(())
    }
}

fn headers_len(headers: &HeaderMap) -> usize {
    // «: » y el salto de línea de cada cabecera
    headers.iter().map(|(name, value)| name.as_str().len() + value.len() + 4).sum()
}

/// Shared state exposed to the optional local LAN HTTP relay server (`--relay-addr`).
#[derive(Clone)]
pub struct LocalRelayState {
    /// Clave que deben mandar los dispositivos de la red local. Nunca está vacía.
    pub key: String,
    pub node_id: String,
    pub node_name: String,
    pub room: String,
    pub spool: Arc<Mutex<EntrySpool>>,
    pub sightings: Arc<Mutex<BTreeMap<String, MatchedSensor>>>,
    pub handoff: Arc<Mutex<HandoffManager>>,
    pub flush_notify: Arc<tokio::sync::Notify>,
}

/// Optional local HTTP relay hub so nearby LAN devices (phones, ESP32s without TLS) can push
/// readings into this mesh node's deduplicating offline spool.
pub async fn run_local_relay_server(
    addr: SocketAddr,
    state: LocalRelayState,
    mut shutdown: watch::Receiver<bool>,
) {
    let app = Router::new()
        .route("/health", get(handle_relay_health))
        .route("/api/v1/entries", post(handle_relay_entries))
        .route("/api/nivela/entries", post(handle_relay_entries))
        .route("/api/nivela/mesh/ingest", post(handle_relay_mesh_ingest))
        .with_state(state);

    let listener = match TcpListener::bind(addr).await {
        Ok(l) => l,
        Err(e) => {
            warn!(%addr, error = %e, "failed to bind local LAN relay server");
            return;
        }
    };

    info!(%addr, "local LAN mesh relay HTTP hub listening");
    let _ = axum::serve(listener, app)
        .with_graceful_shutdown(async move {
            let _ = shutdown.changed().await;
        })
        .await;
}

/// Acepta la clave en `api-secret` (tal cual o en SHA-1, como hacen los clientes de Nightscout) o como `Bearer`.
fn relay_authorized(headers: &HeaderMap, key: &str) -> bool {
    let header = |name: &str| headers.get(name).and_then(|v| v.to_str().ok());
    let Some(given) = header("api-secret")
        .or_else(|| header("x-api-secret"))
        .or_else(|| header("authorization").and_then(|v| v.strip_prefix("Bearer ")))
    else {
        return false;
    };
    // Se comparan resúmenes del mismo largo y sin cortar antes, para no dar pistas por el tiempo de respuesta
    let same = |a: &[u8], b: &[u8]| a.len() == b.len() && a.iter().zip(b).fold(0u8, |acc, (x, y)| acc | (x ^ y)) == 0;
    let expected = Sha1::digest(key.as_bytes());
    let expected_hex: String = expected.iter().map(|b| format!("{b:02x}")).collect();
    same(&Sha1::digest(given.as_bytes()), &expected) | same(given.to_ascii_lowercase().as_bytes(), expected_hex.as_bytes())
}

fn relay_denied() -> Response {
    (StatusCode::UNAUTHORIZED, Json(json!({"error": "relay key required"}))).into_response()
}

async fn handle_relay_health(State(st): State<LocalRelayState>, headers: HeaderMap) -> Json<Value> {
    // Sin clave solo se confirma que el relay responde
    if !relay_authorized(&headers, &st.key) {
        return Json(json!({"ok": true, "service": "nivela-mesh"}));
    }
    let spool_len = st.spool.lock().await.len();
    let sightings: Vec<MatchedSensor> = st.sightings.lock().await.values().cloned().collect();
    let roles = st.handoff.lock().await.snapshot();
    Json(json!({
        "ok": true,
        "service": "nivela-mesh",
        "version": env!("CARGO_PKG_VERSION"),
        "nodeId": st.node_id,
        "name": st.node_name,
        "room": st.room,
        "spoolPending": spool_len,
        "visibleSensors": sightings,
        "roles": roles,
        "time": Utc::now().to_rfc3339()
    }))
}

async fn handle_relay_entries(
    State(st): State<LocalRelayState>,
    headers: HeaderMap,
    Json(payload): Json<Value>,
) -> Response {
    if !relay_authorized(&headers, &st.key) {
        return relay_denied();
    }
    let mut entries: Vec<GlucoseEntry> = if payload.is_array() {
        match serde_json::from_value(payload) {
            Ok(v) => v,
            Err(e) => return (StatusCode::BAD_REQUEST, Json(json!({"error": e.to_string()}))).into_response(),
        }
    } else {
        match serde_json::from_value::<GlucoseEntry>(payload) {
            Ok(single) => vec![single],
            Err(e) => return (StatusCode::BAD_REQUEST, Json(json!({"error": e.to_string()}))).into_response(),
        }
    };

    for e in &mut entries {
        if e.node_id.is_empty() {
            e.node_id = st.node_id.clone();
        }
        if e.date <= 0 {
            e.date = Utc::now().timestamp_millis();
        }
        e.source = "mesh".into();
    }

    let queued = st.spool.lock().await.push_entries(entries);
    if queued > 0 {
        st.flush_notify.notify_one();
    }
    Json(json!({"ok": true, "queued": queued})).into_response()
}

#[derive(Deserialize)]
struct RelayMeshIngest {
    #[serde(rename = "nodeId", default)]
    node_id: String,
    #[serde(default)]
    sightings: Vec<MatchedSensor>,
    #[serde(default)]
    entries: Vec<GlucoseEntry>,
}

async fn handle_relay_mesh_ingest(
    State(st): State<LocalRelayState>,
    headers: HeaderMap,
    Json(mut req): Json<RelayMeshIngest>,
) -> Response {
    if !relay_authorized(&headers, &st.key) {
        return relay_denied();
    }
    if !req.sightings.is_empty() {
        let mut map = st.sightings.lock().await;
        for mut s in req.sightings {
            if s.seen_at_ms <= 0 {
                s.seen_at_ms = Utc::now().timestamp_millis();
            }
            map.insert(s.sensor_id.clone(), s);
        }
    }
    let from_node = if req.node_id.trim().is_empty() {
        st.node_id.clone()
    } else {
        req.node_id
    };
    for e in &mut req.entries {
        if e.node_id.is_empty() {
            e.node_id = from_node.clone();
        }
        if e.date <= 0 {
            e.date = Utc::now().timestamp_millis();
        }
        e.source = "mesh".into();
    }
    let queued = st.spool.lock().await.push_entries(req.entries);
    if queued > 0 {
        st.flush_notify.notify_one();
    }
    Json(json!({"ok": true, "queued": queued})).into_response()
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn relay_key_is_required_in_any_supported_form() {
        let with = |name: &'static str, value: &str| {
            let mut h = HeaderMap::new();
            h.insert(name, value.parse().unwrap());
            relay_authorized(&h, "clave-de-prueba")
        };
        assert!(with("api-secret", "clave-de-prueba"));
        assert!(with("authorization", "Bearer clave-de-prueba"));
        let sha1: String = Sha1::digest(b"clave-de-prueba").iter().map(|b| format!("{b:02x}")).collect();
        assert!(with("api-secret", &sha1.to_uppercase()));
        assert!(!with("api-secret", "otra"));
        assert!(!with("api-secret", ""));
        assert!(!relay_authorized(&HeaderMap::new(), "clave-de-prueba"));
    }
}
