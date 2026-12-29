use std::collections::BTreeMap;
use std::net::SocketAddr;
use std::sync::Arc;
use std::time::Duration;

use axum::extract::State;
use axum::http::StatusCode;
use axum::response::{IntoResponse, Response};
use axum::routing::{get, post};
use axum::{Json, Router};
use chrono::Utc;
use reqwest::Client;
use serde::{Deserialize, Serialize};
use serde_json::{json, Value};
use tokio::net::TcpListener;
use tokio::sync::{watch, Mutex};
use tracing::{info, warn};

use crate::handoff::{HandoffManager, LeaseDecision};
use crate::sensors::MatchedSensor;
use crate::spool::{EntrySpool, GlucoseEntry};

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
        }
    }

    fn post_json(&self, path: &str) -> reqwest::RequestBuilder {
        let url = format!("{}{}", self.base_url, path);
        let req = self.http.post(url);
        if self.api_secret.is_empty() {
            req
        } else {
            req.header("api-secret", &self.api_secret)
        }
    }

    pub async fn send_heartbeat(
        &self,
        uptime_secs: i64,
        sightings: &[MatchedSensor],
    ) -> Result<HeartbeatResponse, String> {
        let body = json!({
            "nodeId": self.node_id,
            "name": self.node_name,
            "room": self.room,
            "platform": self.platform,
            "capabilities": self.capabilities,
            "uptimeSecs": uptime_secs,
            "version": self.version,
            "sightings": sightings,
        });
        let resp = self
            .post_json("/api/nivela/mesh/heartbeat")
            .json(&body)
            .send()
            .await
            .map_err(|e| format!("heartbeat HTTP error: {e}"))?;

        if !resp.status().is_success() {
            let status = resp.status();
            let text = resp.text().await.unwrap_or_default();
            return Err(format!("heartbeat HTTP {status}: {text}"));
        }
        resp.json::<HeartbeatResponse>()
            .await
            .map_err(|e| format!("heartbeat JSON decode error: {e}"))
    }

    pub async fn send_ingest(
        &self,
        uptime_secs: i64,
        sightings: &[MatchedSensor],
        entries: &[GlucoseEntry],
    ) -> Result<IngestResponse, String> {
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
        let resp = self
            .post_json("/api/nivela/mesh/ingest")
            .json(&body)
            .send()
            .await
            .map_err(|e| format!("ingest HTTP error: {e}"))?;

        if !resp.status().is_success() {
            let status = resp.status();
            let text = resp.text().await.unwrap_or_default();
            return Err(format!("ingest HTTP {status}: {text}"));
        }
        resp.json::<IngestResponse>()
            .await
            .map_err(|e| format!("ingest JSON decode error: {e}"))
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
        let resp = self
            .post_json("/api/nivela/mesh/lease/acquire")
            .json(&body)
            .send()
            .await
            .map_err(|e| format!("lease acquire HTTP error: {e}"))?;

        if !resp.status().is_success() {
            let status = resp.status();
            let text = resp.text().await.unwrap_or_default();
            return Err(format!("lease acquire HTTP {status}: {text}"));
        }
        resp.json::<LeaseDecision>()
            .await
            .map_err(|e| format!("lease acquire JSON decode error: {e}"))
    }

    pub async fn release_lease(&self, sensor_id: &str) -> Result<(), String> {
        let body = json!({
            "nodeId": self.node_id,
            "sensorId": sensor_id,
        });
        let resp = self
            .post_json("/api/nivela/mesh/lease/release")
            .json(&body)
            .send()
            .await
            .map_err(|e| format!("lease release HTTP error: {e}"))?;

        if !resp.status().is_success() {
            let status = resp.status();
            let text = resp.text().await.unwrap_or_default();
            return Err(format!("lease release HTTP {status}: {text}"));
        }
        Ok(())
    }
}

/// Shared state exposed to the optional local LAN HTTP relay server (`--relay-port`).
#[derive(Clone)]
pub struct LocalRelayState {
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

async fn handle_relay_health(State(st): State<LocalRelayState>) -> Json<Value> {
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
    Json(payload): Json<Value>,
) -> Response {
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
    Json(mut req): Json<RelayMeshIngest>,
) -> Response {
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
