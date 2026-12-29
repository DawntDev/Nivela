use std::convert::Infallible;
use std::time::Duration;

use axum::extract::{Path, Query, State};
use axum::http::{HeaderMap, StatusCode};
use axum::response::sse::{Event, KeepAlive, Sse};
use axum::response::{IntoResponse, Response};
use axum::routing::{delete, get, post};
use axum::{Json, Router};
use chrono::Utc;
use serde::Deserialize;
use serde_json::{json, Value};
use tokio_stream::wrappers::BroadcastStream;
use tokio_stream::StreamExt;

use crate::api::{authorize_read, check_admin_secret, AppState};
use crate::model::{compute_agp, compute_stats, GlucoseEntry, OverviewResponse, Treatment};

/// Native Nivela API routes — sensor-agnostic, push-first, zero coupling to Juggluco.
pub fn routes() -> Router<AppState> {
    Router::new()
        .route("/health", get(handle_health))
        .route("/api/nivela/overview", get(handle_overview))
        .route("/api/nivela/entries", post(handle_push_entries))
        .route("/api/nivela/treatments", get(handle_get_treatments).post(handle_post_treatments))
        .route("/api/nivela/treatments/{id}", delete(handle_delete_treatment))
        .route("/api/nivela/stream", get(handle_sse))
        .route("/api/nivela/shares", get(handle_list_shares).post(handle_create_share))
        .route("/api/nivela/shares/{token}", delete(handle_revoke_share))
        .route("/api/nivela/mesh/ingest", post(handle_mesh_ingest))
        .route("/api/nivela/mesh/nodes", get(handle_list_mesh_nodes))
}

#[derive(Deserialize, Default)]
pub struct QueryParams {
    pub token: Option<String>,
    pub secret: Option<String>,
    pub hours: Option<i64>,
    pub count: Option<usize>,
    pub low: Option<i32>,
    pub high: Option<i32>,
}

async fn handle_health() -> Json<Value> {
    Json(json!({
        "ok": true,
        "service": "nivela-back",
        "version": env!("CARGO_PKG_VERSION"),
        "time": Utc::now().to_rfc3339()
    }))
}

async fn handle_push_entries(
    State(state): State<AppState>,
    headers: HeaderMap,
    Query(q): Query<QueryParams>,
    Json(payload): Json<Value>,
) -> Response {
    if !check_admin_secret(&state, &headers, q.secret.as_deref()) {
        return (StatusCode::UNAUTHORIZED, Json(json!({"error": "invalid api-secret"}))).into_response();
    }
    let entries: Vec<GlucoseEntry> = if payload.is_array() {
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

    let received = entries.len();
    match state.db.upsert_entries(entries) {
        Ok(stored) => {
            if stored > 0 {
                let _ = state.tx.send("entries".into());
            }
            Json(json!({"ok": true, "received": received, "stored": stored})).into_response()
        }
        Err(e) => (StatusCode::INTERNAL_SERVER_ERROR, Json(json!({"error": e.to_string()}))).into_response(),
    }
}

async fn handle_overview(
    State(state): State<AppState>,
    headers: HeaderMap,
    Query(q): Query<QueryParams>,
) -> Response {
    let (read_only, share_label) = match authorize_read(&state, &headers, q.token.as_deref(), q.secret.as_deref()) {
        Ok(v) => v,
        Err(code) => return (code, Json(json!({"error": "unauthorized"}))).into_response(),
    };

    let hours = q.hours.unwrap_or(24).clamp(1, 336);
    let low = q.low.unwrap_or(state.low_limit).clamp(40, 120);
    let high = q.high.unwrap_or(state.high_limit).clamp(120, 350);

    let now_ms = Utc::now().timestamp_millis();
    let since_ms = now_ms - hours * 3600 * 1000;
    let agp_since = now_ms - 7 * 24 * 3600 * 1000;

    let entries = state.db.get_entries_window(since_ms, 10_000).unwrap_or_default();
    let agp_entries = state.db.get_entries_window(agp_since, 15_000).unwrap_or_default();
    let treatments = state.db.get_treatments_window(since_ms, 500).unwrap_or_default();
    let latest = state.db.latest_entry().ok().flatten();
    let age_seconds = latest
        .as_ref()
        .map(|l| ((now_ms - l.date) / 1000).max(0))
        .unwrap_or(0);
    let active_sensors = state.db.active_sensors(agp_since).unwrap_or_default();
    let mesh_nodes = state.db.list_mesh_nodes().unwrap_or_default();

    let stats = compute_stats(&entries, low, high);
    let agp = compute_agp(&agp_entries, state.tz_offset_secs);

    Json(OverviewResponse {
        server_time: now_ms,
        read_only,
        share_label,
        latest,
        age_seconds,
        window_hours: hours,
        entries,
        treatments,
        stats,
        agp,
        active_sensors,
        mesh_nodes,
    })
    .into_response()
}

async fn handle_get_treatments(
    State(state): State<AppState>,
    headers: HeaderMap,
    Query(q): Query<QueryParams>,
) -> Response {
    if let Err(code) = authorize_read(&state, &headers, q.token.as_deref(), q.secret.as_deref()) {
        return (code, Json(json!({"error": "unauthorized"}))).into_response();
    }
    let hours = q.hours.unwrap_or(168).clamp(1, 720);
    let count = q.count.unwrap_or(200).clamp(1, 1000);
    let since_ms = Utc::now().timestamp_millis() - hours * 3600 * 1000;
    match state.db.get_treatments_window(since_ms, count) {
        Ok(list) => Json(list).into_response(),
        Err(e) => (StatusCode::INTERNAL_SERVER_ERROR, Json(json!({"error": e.to_string()}))).into_response(),
    }
}

async fn handle_post_treatments(
    State(state): State<AppState>,
    headers: HeaderMap,
    Query(q): Query<QueryParams>,
    Json(payload): Json<Value>,
) -> Response {
    if !check_admin_secret(&state, &headers, q.secret.as_deref()) {
        return (StatusCode::UNAUTHORIZED, Json(json!({"error": "invalid api-secret"}))).into_response();
    }
    let items: Vec<Treatment> = if payload.is_array() {
        match serde_json::from_value(payload) {
            Ok(v) => v,
            Err(e) => return (StatusCode::BAD_REQUEST, Json(json!({"error": e.to_string()}))).into_response(),
        }
    } else {
        match serde_json::from_value::<Treatment>(payload) {
            Ok(single) => vec![single],
            Err(e) => return (StatusCode::BAD_REQUEST, Json(json!({"error": e.to_string()}))).into_response(),
        }
    };
    let received = items.len();
    match state.db.add_treatments(items) {
        Ok(stored) => {
            if stored > 0 {
                let _ = state.tx.send("treatments".into());
            }
            Json(json!({"ok": true, "received": received, "stored": stored})).into_response()
        }
        Err(e) => (StatusCode::INTERNAL_SERVER_ERROR, Json(json!({"error": e.to_string()}))).into_response(),
    }
}

async fn handle_delete_treatment(
    State(state): State<AppState>,
    headers: HeaderMap,
    Query(q): Query<QueryParams>,
    Path(id): Path<String>,
) -> Response {
    if !check_admin_secret(&state, &headers, q.secret.as_deref()) {
        return (StatusCode::UNAUTHORIZED, Json(json!({"error": "unauthorized"}))).into_response();
    }
    match state.db.delete_treatment(&id) {
        Ok(true) => {
            let _ = state.tx.send("treatments".into());
            Json(json!({"ok": true})).into_response()
        }
        Ok(false) => (StatusCode::NOT_FOUND, Json(json!({"error": "not found"}))).into_response(),
        Err(e) => (StatusCode::INTERNAL_SERVER_ERROR, Json(json!({"error": e.to_string()}))).into_response(),
    }
}

async fn handle_sse(
    State(state): State<AppState>,
    headers: HeaderMap,
    Query(q): Query<QueryParams>,
) -> Response {
    if let Err(code) = authorize_read(&state, &headers, q.token.as_deref(), q.secret.as_deref()) {
        return (code, Json(json!({"error": "unauthorized"}))).into_response();
    }

    let rx = state.tx.subscribe();
    let stream = BroadcastStream::new(rx).filter_map(|msg| match msg {
        Ok(kind) => Some(Ok::<Event, Infallible>(
            Event::default()
                .event("update")
                .data(json!({"type": kind, "time": Utc::now().timestamp_millis()}).to_string()),
        )),
        Err(_) => None,
    });

    Sse::new(stream)
        .keep_alive(KeepAlive::new().interval(Duration::from_secs(20)).text("ping"))
        .into_response()
}

#[derive(Deserialize)]
struct CreateShareReq {
    #[serde(default)]
    label: String,
    #[serde(rename = "expireHours")]
    expire_hours: Option<i64>,
}

async fn handle_list_shares(
    State(state): State<AppState>,
    headers: HeaderMap,
    Query(q): Query<QueryParams>,
) -> Response {
    if !check_admin_secret(&state, &headers, q.secret.as_deref()) {
        return (StatusCode::UNAUTHORIZED, Json(json!({"error": "unauthorized"}))).into_response();
    }
    match state.db.list_shares() {
        Ok(list) => Json(list).into_response(),
        Err(e) => (StatusCode::INTERNAL_SERVER_ERROR, Json(json!({"error": e.to_string()}))).into_response(),
    }
}

async fn handle_create_share(
    State(state): State<AppState>,
    headers: HeaderMap,
    Query(q): Query<QueryParams>,
    Json(req): Json<CreateShareReq>,
) -> Response {
    if !check_admin_secret(&state, &headers, q.secret.as_deref()) {
        return (StatusCode::UNAUTHORIZED, Json(json!({"error": "unauthorized"}))).into_response();
    }
    match state.db.create_share(req.label, req.expire_hours) {
        Ok(sh) => (StatusCode::CREATED, Json(sh)).into_response(),
        Err(e) => (StatusCode::INTERNAL_SERVER_ERROR, Json(json!({"error": e.to_string()}))).into_response(),
    }
}

async fn handle_revoke_share(
    State(state): State<AppState>,
    headers: HeaderMap,
    Query(q): Query<QueryParams>,
    Path(token): Path<String>,
) -> Response {
    if !check_admin_secret(&state, &headers, q.secret.as_deref()) {
        return (StatusCode::UNAUTHORIZED, Json(json!({"error": "unauthorized"}))).into_response();
    }
    match state.db.revoke_share(&token) {
        Ok(true) => Json(json!({"ok": true})).into_response(),
        Ok(false) => (StatusCode::NOT_FOUND, Json(json!({"error": "not found"}))).into_response(),
        Err(e) => (StatusCode::INTERNAL_SERVER_ERROR, Json(json!({"error": e.to_string()}))).into_response(),
    }
}

#[derive(Deserialize)]
struct MeshIngestReq {
    #[serde(rename = "nodeId")]
    node_id: String,
    #[serde(default)]
    name: String,
    #[serde(rename = "sensorId")]
    sensor_id: Option<String>,
    rssi: Option<i32>,
    #[serde(default)]
    entries: Vec<GlucoseEntry>,
}

async fn handle_mesh_ingest(
    State(state): State<AppState>,
    headers: HeaderMap,
    Query(q): Query<QueryParams>,
    Json(mut req): Json<MeshIngestReq>,
) -> Response {
    if !check_admin_secret(&state, &headers, q.secret.as_deref()) {
        return (StatusCode::UNAUTHORIZED, Json(json!({"error": "invalid api-secret"}))).into_response();
    }
    let node_name = if req.name.trim().is_empty() {
        req.node_id.clone()
    } else {
        req.name.clone()
    };
    let _ = state
        .db
        .upsert_mesh_node(&req.node_id, &node_name, req.sensor_id.as_deref(), req.rssi);

    for e in &mut req.entries {
        if e.node_id.is_empty() {
            e.node_id = req.node_id.clone();
        }
        if e.rssi.is_none() {
            e.rssi = req.rssi;
        }
        e.source = "mesh".into();
    }

    match state.db.upsert_entries(req.entries) {
        Ok(stored) => {
            if stored > 0 {
                let _ = state.tx.send("entries".into());
            }
            Json(json!({"ok": true, "nodeId": req.node_id, "stored": stored})).into_response()
        }
        Err(e) => (StatusCode::INTERNAL_SERVER_ERROR, Json(json!({"error": e.to_string()}))).into_response(),
    }
}

async fn handle_list_mesh_nodes(
    State(state): State<AppState>,
    headers: HeaderMap,
    Query(q): Query<QueryParams>,
) -> Response {
    if let Err(code) = authorize_read(&state, &headers, q.token.as_deref(), q.secret.as_deref()) {
        return (code, Json(json!({"error": "unauthorized"}))).into_response();
    }
    match state.db.list_mesh_nodes() {
        Ok(list) => Json(list).into_response(),
        Err(e) => (StatusCode::INTERNAL_SERVER_ERROR, Json(json!({"error": e.to_string()}))).into_response(),
    }
}
