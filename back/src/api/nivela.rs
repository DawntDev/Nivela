use std::convert::Infallible;
use std::time::Duration;

use axum::extract::{Path, Query, State};
use axum::http::{header, HeaderMap, StatusCode};
use axum::response::sse::{Event, KeepAlive, Sse};
use axum::response::{IntoResponse, Response};
use axum::routing::{delete, get, post};
use axum::{Json, Router};
use chrono::{DateTime, NaiveDate, Utc};
use serde::Deserialize;
use serde_json::{json, Value};
use tokio_stream::wrappers::BroadcastStream;
use tokio_stream::StreamExt;

use crate::api::{authorize_read, check_admin_secret, AppState};
use crate::db::random_hex;
use crate::model::{
    compute_agp, compute_daily_summaries, compute_stats, entries_to_csv, GlucoseEntry,
    OverviewResponse, ReportResponse, Treatment,
};

/// Native Nivela API routes — sensor-agnostic, push-first, zero coupling to Juggluco.
pub fn routes() -> Router<AppState> {
    Router::new()
        .route("/health", get(handle_health))
        .route("/api/nivela/overview", get(handle_overview))
        .route("/api/nivela/entries", get(handle_get_entries).post(handle_push_entries))
        .route("/api/nivela/sensors", get(handle_list_sensors))
        .route("/api/nivela/report", get(handle_report))
        .route("/api/nivela/export.csv", get(handle_export_csv))
        .route("/api/nivela/export.json", get(handle_export_json))
        .route("/api/nivela/admin/backup", get(handle_admin_backup))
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
    pub days: Option<i64>,
    #[serde(rename = "agpDays")]
    pub agp_days: Option<i64>,
    pub from: Option<String>,
    pub to: Option<String>,
    pub sensor: Option<String>,
    pub count: Option<usize>,
    pub limit: Option<usize>,
    pub low: Option<i32>,
    pub high: Option<i32>,
}

fn parse_time_param(raw: &str, end_of_day: bool) -> Option<i64> {
    let trimmed = raw.trim();
    if trimmed.is_empty() {
        return None;
    }
    if let Ok(ms) = trimmed.parse::<i64>() {
        // Support both epoch seconds (10 digits) and epoch milliseconds (13 digits)
        return Some(if ms.abs() < 10_000_000_000 { ms * 1000 } else { ms });
    }
    if let Ok(dt) = DateTime::parse_from_rfc3339(trimmed) {
        return Some(dt.timestamp_millis());
    }
    if let Ok(date) = NaiveDate::parse_from_str(trimmed, "%Y-%m-%d") {
        let naive = if end_of_day {
            date.and_hms_milli_opt(23, 59, 59, 999)?
        } else {
            date.and_hms_opt(0, 0, 0)?
        };
        return Some(naive.and_utc().timestamp_millis());
    }
    None
}

fn resolve_range(q: &QueryParams, default_days: i64, max_days: i64) -> (i64, i64, i64) {
    let now_ms = Utc::now().timestamp_millis();
    let to_ms = q
        .to
        .as_deref()
        .and_then(|s| parse_time_param(s, true))
        .unwrap_or(now_ms + 5_000);
    let days = q.days.unwrap_or(default_days).clamp(1, max_days);
    let from_ms = q
        .from
        .as_deref()
        .and_then(|s| parse_time_param(s, false))
        .unwrap_or_else(|| now_ms - days * 86_400_000);
    let span_days = if q.from.is_none() && q.to.is_none() {
        days
    } else {
        (((to_ms - from_ms).max(0) as f64) / 86_400_000.0).ceil().max(1.0) as i64
    };
    (from_ms.min(to_ms), to_ms, span_days)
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
    let agp_days = q.agp_days.unwrap_or(7).clamp(1, 90);
    let low = q.low.unwrap_or(state.low_limit).clamp(40, 120);
    let high = q.high.unwrap_or(state.high_limit).clamp(120, 350);

    let now_ms = Utc::now().timestamp_millis();
    let since_ms = now_ms - hours * 3600 * 1000;
    let agp_since = now_ms - agp_days * 24 * 3600 * 1000;

    let entries = state.db.get_entries_window(since_ms, 10_000).unwrap_or_default();
    let agp_entries = state
        .db
        .get_entries_window(agp_since, (agp_days as usize * 2_000).clamp(15_000, 150_000))
        .unwrap_or_default();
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

async fn handle_get_entries(
    State(state): State<AppState>,
    headers: HeaderMap,
    Query(q): Query<QueryParams>,
) -> Response {
    if let Err(code) = authorize_read(&state, &headers, q.token.as_deref(), q.secret.as_deref()) {
        return (code, Json(json!({"error": "unauthorized"}))).into_response();
    }
    let (from_ms, to_ms, _) = resolve_range(&q, 1, 365);
    let limit = q.limit.or(q.count).unwrap_or(5_000).clamp(1, 100_000);
    match state
        .db
        .get_entries_range(from_ms, to_ms, q.sensor.as_deref(), limit)
    {
        Ok(entries) => Json(json!({
            "fromMs": from_ms,
            "toMs": to_ms,
            "count": entries.len(),
            "entries": entries
        }))
        .into_response(),
        Err(e) => (StatusCode::INTERNAL_SERVER_ERROR, Json(json!({"error": e.to_string()}))).into_response(),
    }
}

async fn handle_list_sensors(
    State(state): State<AppState>,
    headers: HeaderMap,
    Query(q): Query<QueryParams>,
) -> Response {
    if let Err(code) = authorize_read(&state, &headers, q.token.as_deref(), q.secret.as_deref()) {
        return (code, Json(json!({"error": "unauthorized"}))).into_response();
    }
    let since_ms = q.days.map(|d| Utc::now().timestamp_millis() - d.clamp(1, 3650) * 86_400_000);
    match state.db.list_sensors(since_ms) {
        Ok(sensors) => Json(sensors).into_response(),
        Err(e) => (StatusCode::INTERNAL_SERVER_ERROR, Json(json!({"error": e.to_string()}))).into_response(),
    }
}

async fn handle_report(
    State(state): State<AppState>,
    headers: HeaderMap,
    Query(q): Query<QueryParams>,
) -> Response {
    if let Err(code) = authorize_read(&state, &headers, q.token.as_deref(), q.secret.as_deref()) {
        return (code, Json(json!({"error": "unauthorized"}))).into_response();
    }
    let (from_ms, to_ms, span_days) = resolve_range(&q, 14, 365);
    let low = q.low.unwrap_or(state.low_limit).clamp(40, 120);
    let high = q.high.unwrap_or(state.high_limit).clamp(120, 350);

    let entries = match state
        .db
        .get_entries_range(from_ms, to_ms, q.sensor.as_deref(), 200_000)
    {
        Ok(v) => v,
        Err(e) => return (StatusCode::INTERNAL_SERVER_ERROR, Json(json!({"error": e.to_string()}))).into_response(),
    };
    let treatments = state
        .db
        .get_treatments_range(from_ms, to_ms, 5_000)
        .unwrap_or_default();
    let sensors = state.db.list_sensors(Some(from_ms)).unwrap_or_default();

    let stats = compute_stats(&entries, low, high);
    let agp = compute_agp(&entries, state.tz_offset_secs);
    let daily = compute_daily_summaries(&entries, low, high, state.tz_offset_secs);

    Json(ReportResponse {
        generated_at: Utc::now().to_rfc3339(),
        days: span_days,
        from_ms,
        to_ms,
        low_limit: low,
        high_limit: high,
        stats,
        agp,
        daily,
        sensors,
        treatments_count: treatments.len(),
    })
    .into_response()
}

async fn handle_export_csv(
    State(state): State<AppState>,
    headers: HeaderMap,
    Query(q): Query<QueryParams>,
) -> Response {
    if let Err(code) = authorize_read(&state, &headers, q.token.as_deref(), q.secret.as_deref()) {
        return (code, Json(json!({"error": "unauthorized"}))).into_response();
    }
    let (from_ms, to_ms, _) = resolve_range(&q, 30, 3650);
    let entries = match state
        .db
        .get_entries_range(from_ms, to_ms, q.sensor.as_deref(), 500_000)
    {
        Ok(v) => v,
        Err(e) => return (StatusCode::INTERNAL_SERVER_ERROR, Json(json!({"error": e.to_string()}))).into_response(),
    };
    let csv = entries_to_csv(&entries);
    let stamp = Utc::now().format("%Y%m%d").to_string();
    let disp = format!("attachment; filename=\"nivela-{stamp}.csv\"");
    (
        StatusCode::OK,
        [
            (header::CONTENT_TYPE, "text/csv; charset=utf-8".to_string()),
            (header::CONTENT_DISPOSITION, disp),
        ],
        csv,
    )
        .into_response()
}

async fn handle_export_json(
    State(state): State<AppState>,
    headers: HeaderMap,
    Query(q): Query<QueryParams>,
) -> Response {
    if let Err(code) = authorize_read(&state, &headers, q.token.as_deref(), q.secret.as_deref()) {
        return (code, Json(json!({"error": "unauthorized"}))).into_response();
    }
    let (from_ms, to_ms, _) = resolve_range(&q, 30, 3650);
    let entries = match state
        .db
        .get_entries_range(from_ms, to_ms, q.sensor.as_deref(), 500_000)
    {
        Ok(v) => v,
        Err(e) => return (StatusCode::INTERNAL_SERVER_ERROR, Json(json!({"error": e.to_string()}))).into_response(),
    };
    let treatments = state
        .db
        .get_treatments_range(from_ms, to_ms, 10_000)
        .unwrap_or_default();
    let sensors = state.db.list_sensors(Some(from_ms)).unwrap_or_default();
    let stamp = Utc::now().format("%Y%m%d").to_string();
    let disp = format!("attachment; filename=\"nivela-{stamp}.json\"");
    let body = serde_json::to_string(&json!({
        "generatedAt": Utc::now().to_rfc3339(),
        "fromMs": from_ms,
        "toMs": to_ms,
        "entriesCount": entries.len(),
        "treatmentsCount": treatments.len(),
        "sensors": sensors,
        "entries": entries,
        "treatments": treatments
    }))
    .unwrap_or_else(|_| "{}".into());

    (
        StatusCode::OK,
        [
            (header::CONTENT_TYPE, "application/json; charset=utf-8".to_string()),
            (header::CONTENT_DISPOSITION, disp),
        ],
        body,
    )
        .into_response()
}

async fn handle_admin_backup(
    State(state): State<AppState>,
    headers: HeaderMap,
    Query(q): Query<QueryParams>,
) -> Response {
    if !check_admin_secret(&state, &headers, q.secret.as_deref()) {
        return (StatusCode::UNAUTHORIZED, Json(json!({"error": "unauthorized"}))).into_response();
    }
    let tmp = std::env::temp_dir().join(format!("nivela_backup_{}.db", random_hex(8)));
    if let Err(e) = state.db.backup_to(&tmp) {
        let _ = std::fs::remove_file(&tmp);
        return (StatusCode::INTERNAL_SERVER_ERROR, Json(json!({"error": e.to_string()}))).into_response();
    }
    let bytes = match std::fs::read(&tmp) {
        Ok(b) => b,
        Err(e) => {
            let _ = std::fs::remove_file(&tmp);
            return (StatusCode::INTERNAL_SERVER_ERROR, Json(json!({"error": e.to_string()}))).into_response();
        }
    };
    let _ = std::fs::remove_file(&tmp);

    let stamp = Utc::now().format("%Y%m%d-%H%M%S").to_string();
    let disp = format!("attachment; filename=\"nivela-backup-{stamp}.db\"");
    (
        StatusCode::OK,
        [
            (header::CONTENT_TYPE, "application/vnd.sqlite3".to_string()),
            (header::CONTENT_DISPOSITION, disp),
        ],
        bytes,
    )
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
