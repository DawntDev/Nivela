use axum::extract::{Query, State};
use axum::http::{HeaderMap, StatusCode};
use axum::response::{IntoResponse, Response};
use axum::routing::{get, post};
use axum::{Json, Router};
use chrono::Utc;
use serde::Deserialize;
use serde_json::{json, Value};

use crate::api::{authorize_read, check_device_secret, AppState};
use crate::model::{GlucoseEntry, Treatment};

/// Decoupled Nightscout Push/Read adapter (`/api/v1/*`, `/sgv.json`, `/status.json`).
/// Allows Juggluco Uploader (phone push), xDrip+, AAPS, or any Nightscout client
/// to push readings into Nivela without coupling the core API.
/// Disable anytime with `ENABLE_NIGHTSCOUT_ADAPTER=false`.
pub fn routes() -> Router<AppState> {
    Router::new()
        .route("/status.json", get(handle_status))
        .route("/api/v1/status", get(handle_status))
        .route("/api/v1/status.json", get(handle_status))
        .route("/api/v1/entries", post(handle_post_entries).get(handle_get_entries))
        .route("/api/v1/entries.json", post(handle_post_entries).get(handle_get_entries))
        .route("/api/v1/entries/sgv.json", get(handle_get_entries))
        .route("/sgv.json", get(handle_get_entries))
        .route("/api/v1/treatments", post(handle_post_treatments).get(handle_get_treatments))
        .route("/api/v1/treatments.json", post(handle_post_treatments).get(handle_get_treatments))
}

#[derive(Deserialize, Default)]
struct NsQuery {
    token: Option<String>,
    secret: Option<String>,
    count: Option<usize>,
    hours: Option<i64>,
}

async fn handle_status(State(state): State<AppState>) -> Json<Value> {
    let latest = state.db.latest_entry().ok().flatten();
    let since_24h = Utc::now().timestamp_millis() - 24 * 3600 * 1000;
    let sensors = state.db.active_sensors(since_24h).unwrap_or_default();
    Json(json!({
        "status": "ok",
        "name": "Nivela",
        "version": env!("CARGO_PKG_VERSION"),
        "apiEnabled": true,
        "serverTime": Utc::now().to_rfc3339(),
        "serverTimeEpoch": Utc::now().timestamp_millis(),
        "hasLatest": latest.is_some(),
        "activeSensors": sensors,
        "settings": {
            "units": "mg/dL",
            "thresholds": {
                "bgLow": state.low_limit,
                "bgHigh": state.high_limit
            }
        }
    }))
}

async fn handle_post_entries(
    State(state): State<AppState>,
    headers: HeaderMap,
    Query(q): Query<NsQuery>,
    Json(payload): Json<Value>,
) -> Response {
    if !check_device_secret(&state, &headers, q.secret.as_deref()) {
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

async fn handle_get_entries(
    State(state): State<AppState>,
    headers: HeaderMap,
    Query(q): Query<NsQuery>,
) -> Response {
    if let Err(code) = authorize_read(&state, &headers, q.token.as_deref(), q.secret.as_deref()) {
        return (code, Json(json!({"error": "unauthorized"}))).into_response();
    }
    let count = q.count.unwrap_or(288).clamp(1, 5000);
    match state.db.get_recent_entries_desc(count) {
        Ok(list) => Json(list).into_response(),
        Err(e) => (StatusCode::INTERNAL_SERVER_ERROR, Json(json!({"error": e.to_string()}))).into_response(),
    }
}

async fn handle_post_treatments(
    State(state): State<AppState>,
    headers: HeaderMap,
    Query(q): Query<NsQuery>,
    Json(payload): Json<Value>,
) -> Response {
    if !check_device_secret(&state, &headers, q.secret.as_deref()) {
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

async fn handle_get_treatments(
    State(state): State<AppState>,
    headers: HeaderMap,
    Query(q): Query<NsQuery>,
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
