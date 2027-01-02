use std::convert::Infallible;
use std::time::Duration;

use axum::extract::{Path, Query, State};
use axum::http::{header, HeaderMap, StatusCode};
use axum::response::sse::{Event, KeepAlive, Sse};
use axum::response::{IntoResponse, Response};
use axum::routing::{delete, get, patch, post, put};
use axum::{Json, Router};
use chrono::{DateTime, NaiveDate, Utc};
use nivela_glucose::{Alarm, SensorCalibration, SettingsChange};
use serde::Deserialize;
use serde_json::{json, Value};
use tokio_stream::wrappers::BroadcastStream;
use tokio_stream::StreamExt;

use crate::api::{
    authorize_read, authenticate_mesh_node, check_device_secret, check_master_admin, check_person_secret, AppState,
};
use crate::db::random_hex;
use crate::mesh::{
    node_can_update,
    build_topology, directives_for_node, evaluate_lease_request, node_has_gatt,
    MeshSightingInput, MeshTaskReport, LEASE_TTL_MS, SIGHTING_FRESH_MS,
};
use crate::model::{
    compute_agp, compute_daily_summaries, compute_stats, entries_to_csv, GlucoseEntry,
    OverviewResponse, ReportResponse, Treatment,
};
use crate::push::{
    alarm_title, default_high, default_high_repeat, default_low, format_mgdl, is_urgent, sample, zone_id, PushPayload, PushSubscription,
    PushSubscriptionSummary, SendOutcome,
};

/// Native Nivela API routes — sensor-agnostic, push-first, zero coupling to Juggluco.
pub fn routes() -> Router<AppState> {
    Router::new()
        .route("/health", get(handle_health))
        .route("/api/nivela/overview", get(handle_overview))
        .route("/api/nivela/entries", get(handle_get_entries).post(handle_push_entries))
        .route("/api/nivela/settings", get(handle_get_settings).put(handle_put_settings))
        .route("/api/nivela/calibrations", put(handle_put_calibrations))
        .route("/api/nivela/sensors", get(handle_list_sensors))
        .route("/api/nivela/report", get(handle_report))
        .route("/api/nivela/export.csv", get(handle_export_csv))
        .route("/api/nivela/export.json", get(handle_export_json))
        .route("/api/nivela/admin/backup", get(handle_admin_backup))
        .route("/api/nivela/treatments", get(handle_get_treatments).post(handle_post_treatments))
        .route("/api/nivela/treatments/changes", get(handle_treatment_changes))
        .route("/api/nivela/treatments/{id}", delete(handle_delete_treatment))
        .route("/api/nivela/stream", get(handle_sse))
        .route("/api/nivela/shares", get(handle_list_shares).post(handle_create_share))
        .route("/api/nivela/shares/{token}", delete(handle_revoke_share))
        .route("/api/nivela/devices/pair-code", post(handle_create_pair_code))
        .route("/api/nivela/devices/redeem", post(handle_redeem_pair_code))
        .route("/api/nivela/devices", get(handle_list_devices))
        .route("/api/nivela/devices/{device_id}", delete(handle_revoke_device))
        .route("/api/nivela/push/vapid-key", get(handle_push_vapid_key))
        .route("/api/nivela/push/subscribe", post(handle_push_subscribe).delete(handle_push_unsubscribe))
        .route("/api/nivela/push/unsubscribe", post(handle_push_unsubscribe))
        .route("/api/nivela/push/snooze", post(handle_push_snooze))
        .route("/api/nivela/push/test", post(handle_push_test))
        .route("/api/nivela/push/subscriptions", get(handle_push_list_subscriptions))
        .route("/api/nivela/mesh/ingest", post(handle_mesh_ingest))
        .route("/api/nivela/mesh/heartbeat", post(handle_mesh_heartbeat))
        .route("/api/nivela/mesh/nodes", get(handle_list_mesh_nodes))
        .route(
            "/api/nivela/mesh/nodes/{node_id}",
            patch(handle_rename_mesh_node).delete(handle_delete_mesh_node),
        )
        .route("/api/nivela/mesh/nodes/{node_id}/tasks", post(handle_create_node_task))
        .route("/api/nivela/mesh/topology", get(handle_mesh_topology))
        .route("/api/nivela/mesh/lease/acquire", post(handle_mesh_lease_acquire))
        .route("/api/nivela/mesh/lease/release", post(handle_mesh_lease_release))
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

    let entries = state.db.get_entries_window(since_ms, 100_000).unwrap_or_default();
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
    let personal_forecast = state.db.settings().personal_forecast;
    // Aprender de 30 días tarda: no en un hilo que atiende peticiones
    let forecast = tokio::task::spawn_blocking(move || {
        state.forecasts.current(&state.db, now_ms, personal_forecast, state.tz_offset_secs)
    })
    .await
    .unwrap_or_default();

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
        forecast,
        personal_forecast,
    })
    .into_response()
}

async fn handle_get_settings(
    State(state): State<AppState>,
    headers: HeaderMap,
    Query(q): Query<QueryParams>,
) -> Response {
    match authorize_read(&state, &headers, q.token.as_deref(), q.secret.as_deref()) {
        Ok(_) => Json(state.db.settings()).into_response(),
        Err(code) => (code, Json(json!({"error": "unauthorized"}))).into_response(),
    }
}

/// Responde con lo que queda: si otro equipo lo cambió después, lo suyo.
async fn handle_put_settings(
    State(state): State<AppState>,
    headers: HeaderMap,
    Query(q): Query<QueryParams>,
    Json(change): Json<SettingsChange>,
) -> Response {
    if !check_person_secret(&state, &headers, q.secret.as_deref()) {
        return (StatusCode::UNAUTHORIZED, Json(json!({"error": "invalid api-secret"}))).into_response();
    }
    match state.db.change_settings(change) {
        Ok((settings, changed)) => {
            if changed {
                let _ = state.tx.send("settings".into());
            }
            Json(settings).into_response()
        }
        Err(e) => (StatusCode::INTERNAL_SERVER_ERROR, Json(json!({"error": e.to_string()}))).into_response(),
    }
}

async fn handle_put_calibrations(
    State(state): State<AppState>,
    headers: HeaderMap,
    Query(q): Query<QueryParams>,
    Json(sensors): Json<Vec<SensorCalibration>>,
) -> Response {
    if !check_person_secret(&state, &headers, q.secret.as_deref()) {
        return (StatusCode::UNAUTHORIZED, Json(json!({"error": "invalid api-secret"}))).into_response();
    }
    match state.db.set_calibrations(sensors) {
        Ok(changed) => {
            if changed {
                state.forecasts.forget();
                let _ = state.tx.send("calibrations".into());
            }
            Json(json!({"ok": true, "changed": changed})).into_response()
        }
        Err(e) => (StatusCode::BAD_REQUEST, Json(json!({"error": e}))).into_response(),
    }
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
    if !check_master_admin(&state, &headers, q.secret.as_deref()) {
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
    // Con fechas, para el reporte de un periodo; sin ellas, las últimas horas
    let found = if q.from.is_some() {
        let (from_ms, to_ms, _) = resolve_range(&q, 7, 365);
        state.db.get_treatments_range(from_ms, to_ms, q.count.unwrap_or(1_000).clamp(1, 10_000))
    } else {
        let hours = q.hours.unwrap_or(168).clamp(1, 720);
        let since_ms = Utc::now().timestamp_millis() - hours * 3600 * 1000;
        state.db.get_treatments_window(since_ms, q.count.unwrap_or(200).clamp(1, 1000))
    };
    match found {
        Ok(list) => Json(list).into_response(),
        Err(e) => (StatusCode::INTERNAL_SERVER_ERROR, Json(json!({"error": e.to_string()}))).into_response(),
    }
}

#[derive(Deserialize)]
struct ChangesParams {
    token: Option<String>,
    secret: Option<String>,
    since: Option<i64>,
}

/// La primera vez, sin `since`, solo dice la hora del servidor: desde ahí se pregunta después.
async fn handle_treatment_changes(
    State(state): State<AppState>,
    headers: HeaderMap,
    Query(q): Query<ChangesParams>,
) -> Response {
    if let Err(code) = authorize_read(&state, &headers, q.token.as_deref(), q.secret.as_deref()) {
        return (code, Json(json!({"error": "unauthorized"}))).into_response();
    }
    // Antes de leer: lo que se guarde mientras tanto sale otra vez, y no se pierde
    let now = Utc::now().timestamp_millis();
    match q.since.map_or(Ok(Default::default()), |since| state.db.treatment_changes(since)) {
        Ok((changed, deleted)) => Json(json!({"now": now, "changed": changed, "deleted": deleted})).into_response(),
        Err(e) => (StatusCode::INTERNAL_SERVER_ERROR, Json(json!({"error": e.to_string()}))).into_response(),
    }
}

async fn handle_post_treatments(
    State(state): State<AppState>,
    headers: HeaderMap,
    Query(q): Query<QueryParams>,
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

async fn handle_delete_treatment(
    State(state): State<AppState>,
    headers: HeaderMap,
    Query(q): Query<QueryParams>,
    Path(id): Path<String>,
) -> Response {
    if !check_device_secret(&state, &headers, q.secret.as_deref()) {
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
    if !check_master_admin(&state, &headers, q.secret.as_deref()) {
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
    if !check_master_admin(&state, &headers, q.secret.as_deref()) {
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
    if !check_master_admin(&state, &headers, q.secret.as_deref()) {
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
    #[serde(default)]
    room: String,
    #[serde(default)]
    platform: String,
    #[serde(default)]
    capabilities: String,
    #[serde(rename = "uptimeSecs", default)]
    uptime_secs: i64,
    #[serde(default)]
    version: String,
    #[serde(rename = "sensorId")]
    sensor_id: Option<String>,
    rssi: Option<i32>,
    #[serde(default)]
    sightings: Vec<MeshSightingInput>,
    #[serde(default)]
    entries: Vec<GlucoseEntry>,
}

fn current_mesh_topology(state: &AppState, now_ms: i64) -> crate::mesh::MeshTopologyResponse {
    let nodes = state.db.list_mesh_nodes().unwrap_or_default();
    let sightings = state
        .db
        .list_mesh_sightings(now_ms - SIGHTING_FRESH_MS * 4, now_ms)
        .unwrap_or_default();
    let leases = state.db.list_mesh_leases().unwrap_or_default();
    build_topology(nodes, sightings, leases, now_ms)
}

async fn handle_mesh_ingest(
    State(state): State<AppState>,
    headers: HeaderMap,
    Query(q): Query<QueryParams>,
    Json(mut req): Json<MeshIngestReq>,
) -> Response {
    let Some(mesh_dev) = authenticate_mesh_node(&state, &headers, q.secret.as_deref()) else {
        return (
            StatusCode::UNAUTHORIZED,
            Json(json!({"error": "mesh node token (niv_dev_*) required; master api-secret is not accepted"})),
        )
            .into_response();
    };
    let node_id = req.node_id.trim().to_string();
    if node_id.is_empty() {
        return (StatusCode::BAD_REQUEST, Json(json!({"error": "nodeId is required"}))).into_response();
    }

    let now_ms = Utc::now().timestamp_millis();
    let node_name = if !mesh_dev.label.trim().is_empty() {
        mesh_dev.label.trim().to_string()
    } else if !req.name.trim().is_empty() {
        req.name.trim().to_string()
    } else {
        node_id.clone()
    };
    let effective_room = if !mesh_dev.room.trim().is_empty() {
        mesh_dev.room.trim().to_string()
    } else {
        req.room.trim().to_string()
    };

    // If caller passed top-level sensorId + rssi without sightings[], synthesize a sighting
    if req.sightings.is_empty() {
        if let (Some(sid), Some(rssi)) = (req.sensor_id.as_deref(), req.rssi) {
            if !sid.trim().is_empty() {
                req.sightings.push(MeshSightingInput {
                    sensor_id: sid.trim().to_string(),
                    sensor_type: String::new(),
                    mac: String::new(),
                    name: String::new(),
                    rssi,
                    connected: false,
                    seen_at_ms: Some(now_ms),
                });
            }
        }
    }

    let strongest = req.sightings.iter().max_by_key(|s| s.rssi);
    let top_sensor = req
        .sensor_id
        .as_deref()
        .filter(|s| !s.trim().is_empty())
        .or_else(|| strongest.map(|s| s.sensor_id.as_str()));
    let top_rssi = req.rssi.or_else(|| strongest.map(|s| s.rssi));

    for e in &mut req.entries {
        if e.node_id.is_empty() {
            e.node_id = node_id.clone();
        }
        if e.rssi.is_none() {
            e.rssi = top_rssi;
        }
        e.source = "mesh".into();
    }

    let sightings_saved = state
        .db
        .upsert_mesh_sightings(&node_id, &req.sightings, now_ms)
        .unwrap_or(0);

    match state.db.upsert_entries(req.entries) {
        Ok(stored) => {
            let _ = state.db.upsert_mesh_node_full(
                &node_id,
                &node_name,
                &effective_room,
                &req.platform,
                &req.capabilities,
                top_sensor,
                top_rssi,
                req.uptime_secs,
                &req.version,
                stored as i64,
                sightings_saved as i64,
            );
            if stored > 0 {
                let _ = state.tx.send("entries".into());
            } else if sightings_saved > 0 {
                let _ = state.tx.send("mesh".into());
            }
            let topology = current_mesh_topology(&state, now_ms);
            let node_gatt = state
                .db
                .get_mesh_node(&node_id)
                .ok()
                .flatten()
                .map(|n| node_has_gatt(&n.capabilities))
                .unwrap_or_else(|| node_has_gatt(&req.capabilities));
            let directives = directives_for_node(&node_id, node_gatt, &topology);

            Json(json!({
                "ok": true,
                "serverTime": now_ms,
                "nodeId": node_id,
                "stored": stored,
                "sightingsUpdated": sightings_saved,
                "directives": directives
            }))
            .into_response()
        }
        Err(e) => (StatusCode::INTERNAL_SERVER_ERROR, Json(json!({"error": e.to_string()}))).into_response(),
    }
}

#[derive(Deserialize)]
struct MeshHeartbeatReq {
    #[serde(rename = "nodeId")]
    node_id: String,
    #[serde(default)]
    name: String,
    #[serde(default)]
    room: String,
    #[serde(default)]
    platform: String,
    #[serde(default)]
    capabilities: String,
    #[serde(rename = "uptimeSecs", default)]
    uptime_secs: i64,
    /// Segundos sin oír por Bluetooth ningún aparato.
    #[serde(rename = "bluetoothSilentSecs")]
    bluetooth_silent_secs: Option<u32>,
    #[serde(default)]
    version: String,
    #[serde(default)]
    sightings: Vec<MeshSightingInput>,
    task: Option<MeshTaskReport>,
}

async fn handle_mesh_heartbeat(
    State(state): State<AppState>,
    headers: HeaderMap,
    Query(q): Query<QueryParams>,
    Json(req): Json<MeshHeartbeatReq>,
) -> Response {
    let Some(mesh_dev) = authenticate_mesh_node(&state, &headers, q.secret.as_deref()) else {
        return (
            StatusCode::UNAUTHORIZED,
            Json(json!({"error": "mesh node token (niv_dev_*) required; master api-secret is not accepted"})),
        )
            .into_response();
    };
    let node_id = req.node_id.trim().to_string();
    if node_id.is_empty() {
        return (StatusCode::BAD_REQUEST, Json(json!({"error": "nodeId is required"}))).into_response();
    }
    let now_ms = Utc::now().timestamp_millis();
    let node_name = if !mesh_dev.label.trim().is_empty() {
        mesh_dev.label.trim().to_string()
    } else if !req.name.trim().is_empty() {
        req.name.trim().to_string()
    } else {
        node_id.clone()
    };
    let effective_room = if !mesh_dev.room.trim().is_empty() {
        mesh_dev.room.trim().to_string()
    } else {
        req.room.trim().to_string()
    };

    let strongest = req.sightings.iter().max_by_key(|s| s.rssi);
    let sightings_saved = match state.db.upsert_mesh_sightings(&node_id, &req.sightings, now_ms) {
        Ok(n) => n,
        Err(e) => return (StatusCode::INTERNAL_SERVER_ERROR, Json(json!({"error": e.to_string()}))).into_response(),
    };

    if let Err(e) = state.db.upsert_mesh_node_full(
        &node_id,
        &node_name,
        &effective_room,
        &req.platform,
        &req.capabilities,
        strongest.map(|s| s.sensor_id.as_str()),
        strongest.map(|s| s.rssi),
        req.uptime_secs,
        &req.version,
        0,
        sightings_saved as i64,
    ) {
        return (StatusCode::INTERNAL_SERVER_ERROR, Json(json!({"error": e.to_string()}))).into_response();
    }

    let bluetooth_heard_ms = req.bluetooth_silent_secs.map(|s| now_ms - i64::from(s) * 1000);
    if let Err(e) = state.db.set_node_bluetooth(&node_id, bluetooth_heard_ms) {
        return (StatusCode::INTERNAL_SERVER_ERROR, Json(json!({"error": e.to_string()}))).into_response();
    }

    let task = state
        .db
        .advance_node_task(&node_id, req.version.trim(), req.task.as_ref(), now_ms)
        .unwrap_or_default();
    let tasks: Vec<_> = task.iter().map(|t| json!({"id": t.id, "type": t.kind})).collect();

    let topology = current_mesh_topology(&state, now_ms);
    let node_gatt = state
        .db
        .get_mesh_node(&node_id)
        .ok()
        .flatten()
        .map(|n| node_has_gatt(&n.capabilities))
        .unwrap_or_else(|| node_has_gatt(&req.capabilities));
    let directives = directives_for_node(&node_id, node_gatt, &topology);

    Json(json!({
        "ok": true,
        "serverTime": now_ms,
        "nodeId": node_id,
        "sightingsUpdated": sightings_saved,
        "directives": directives,
        "tasks": tasks
    }))
    .into_response()
}

#[derive(Deserialize)]
struct MeshLeaseAcquireReq {
    #[serde(rename = "nodeId")]
    node_id: String,
    #[serde(rename = "sensorId")]
    sensor_id: String,
    #[serde(default)]
    name: String,
    rssi: Option<i32>,
    #[serde(rename = "ttlSeconds")]
    ttl_seconds: Option<i64>,
}

async fn handle_mesh_lease_acquire(
    State(state): State<AppState>,
    headers: HeaderMap,
    Query(q): Query<QueryParams>,
    Json(req): Json<MeshLeaseAcquireReq>,
) -> Response {
    if authenticate_mesh_node(&state, &headers, q.secret.as_deref()).is_none() {
        return (
            StatusCode::UNAUTHORIZED,
            Json(json!({"error": "mesh node token (niv_dev_*) required; master api-secret is not accepted"})),
        )
            .into_response();
    }
    let node_id = req.node_id.trim();
    let sensor_id = req.sensor_id.trim();
    if node_id.is_empty() || sensor_id.is_empty() {
        return (StatusCode::BAD_REQUEST, Json(json!({"error": "nodeId and sensorId are required"}))).into_response();
    }
    let now_ms = Utc::now().timestamp_millis();

    let node = state.db.get_mesh_node(node_id).ok().flatten();
    let requester_name = if !req.name.trim().is_empty() {
        req.name.trim().to_string()
    } else if let Some(ref n) = node {
        n.name.clone()
    } else {
        node_id.to_string()
    };
    let requester_gatt = node
        .as_ref()
        .map(|n| node_has_gatt(&n.capabilities))
        .unwrap_or(true);

    let ttl_ms = req
        .ttl_seconds
        .map(|s| s * 1000)
        .unwrap_or(LEASE_TTL_MS);

    let all_sightings = state
        .db
        .list_mesh_sightings(now_ms - SIGHTING_FRESH_MS * 2, now_ms)
        .unwrap_or_default();
    let candidates: Vec<_> = all_sightings
        .into_iter()
        .filter(|s| s.sensor_id == sensor_id)
        .collect();
    let existing = state.db.get_mesh_lease(sensor_id).ok().flatten();

    let (decision, new_lease) = evaluate_lease_request(
        sensor_id,
        node_id,
        &requester_name,
        req.rssi,
        requester_gatt,
        ttl_ms,
        &candidates,
        existing.as_ref(),
        now_ms,
    );

    if let Some(lease) = new_lease {
        if let Err(e) = state.db.upsert_mesh_lease(&lease) {
            return (StatusCode::INTERNAL_SERVER_ERROR, Json(json!({"error": e.to_string()}))).into_response();
        }
        let _ = state.tx.send("mesh".into());
    }

    Json(decision).into_response()
}

#[derive(Deserialize)]
struct MeshLeaseReleaseReq {
    #[serde(rename = "nodeId")]
    node_id: String,
    #[serde(rename = "sensorId")]
    sensor_id: String,
}

async fn handle_mesh_lease_release(
    State(state): State<AppState>,
    headers: HeaderMap,
    Query(q): Query<QueryParams>,
    Json(req): Json<MeshLeaseReleaseReq>,
) -> Response {
    if authenticate_mesh_node(&state, &headers, q.secret.as_deref()).is_none() {
        return (
            StatusCode::UNAUTHORIZED,
            Json(json!({"error": "mesh node token (niv_dev_*) required; master api-secret is not accepted"})),
        )
            .into_response();
    }
    match state
        .db
        .release_mesh_lease(req.sensor_id.trim(), req.node_id.trim())
    {
        Ok(released) => {
            if released {
                let _ = state.tx.send("mesh".into());
            }
            Json(json!({"ok": true, "released": released})).into_response()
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
    let nodes = state.db.list_mesh_nodes().and_then(|mut list| {
        if check_master_admin(&state, &headers, q.secret.as_deref()) {
            state.db.add_task_logs(&mut list)?;
        }
        Ok(list)
    });
    match nodes {
        Ok(list) => Json(list).into_response(),
        Err(e) => (StatusCode::INTERNAL_SERVER_ERROR, Json(json!({"error": e.to_string()}))).into_response(),
    }
}

#[derive(Deserialize)]
struct CreatePairCodeReq {
    #[serde(default)]
    role: String,
    #[serde(default)]
    room: String,
    #[serde(default)]
    label: String,
    #[serde(rename = "ttlMinutes")]
    ttl_minutes: Option<i64>,
}

async fn handle_create_pair_code(
    State(state): State<AppState>,
    headers: HeaderMap,
    Query(q): Query<QueryParams>,
    Json(req): Json<CreatePairCodeReq>,
) -> Response {
    if !check_master_admin(&state, &headers, q.secret.as_deref()) {
        return (StatusCode::UNAUTHORIZED, Json(json!({"error": "unauthorized"}))).into_response();
    }
    let ttl = req.ttl_minutes.unwrap_or(5);
    match state
        .db
        .create_pair_code(&req.role, &req.room, &req.label, ttl)
    {
        Ok(info) => {
            let host = headers
                .get("x-forwarded-host")
                .or_else(|| headers.get(header::HOST))
                .and_then(|v| v.to_str().ok())
                .unwrap_or("localhost:8080");
            let proto = headers
                .get("x-forwarded-proto")
                .and_then(|v| v.to_str().ok())
                .unwrap_or("https");
            let server_url = format!("{proto}://{host}");
            let qr_uri = format!(
                "nivela://pair?server={}&code={}&role={}",
                url::form_urlencoded::byte_serialize(server_url.as_bytes()).collect::<String>(),
                info.code,
                info.role
            );
            (
                StatusCode::CREATED,
                Json(json!({
                    "code": info.code,
                    "role": info.role,
                    "room": info.room,
                    "label": info.label,
                    "createdAt": info.created_at,
                    "expiresAt": info.expires_at,
                    "serverUrl": server_url,
                    "qrUri": qr_uri
                })),
            )
                .into_response()
        }
        Err(e) => (StatusCode::INTERNAL_SERVER_ERROR, Json(json!({"error": e.to_string()}))).into_response(),
    }
}

#[derive(Deserialize)]
struct RedeemPairCodeReq {
    code: String,
    label: Option<String>,
    room: Option<String>,
}

async fn handle_redeem_pair_code(
    State(state): State<AppState>,
    Json(req): Json<RedeemPairCodeReq>,
) -> Response {
    match state
        .db
        .redeem_pair_code(&req.code, req.label.as_deref(), req.room.as_deref())
    {
        Ok(Some((device, raw_token))) => Json(json!({
            "ok": true,
            "deviceId": device.device_id,
            "deviceToken": raw_token,
            "label": device.label,
            "role": device.role,
            "room": device.room,
            "createdAt": device.created_at
        }))
        .into_response(),
        Ok(None) => (
            StatusCode::UNAUTHORIZED,
            Json(json!({"error": "invalid, used, or expired pair code"})),
        )
            .into_response(),
        Err(e) => (StatusCode::INTERNAL_SERVER_ERROR, Json(json!({"error": e.to_string()}))).into_response(),
    }
}

async fn handle_list_devices(
    State(state): State<AppState>,
    headers: HeaderMap,
    Query(q): Query<QueryParams>,
) -> Response {
    if !check_master_admin(&state, &headers, q.secret.as_deref()) {
        return (StatusCode::UNAUTHORIZED, Json(json!({"error": "unauthorized"}))).into_response();
    }
    match state.db.list_devices() {
        Ok(list) => Json(list).into_response(),
        Err(e) => (StatusCode::INTERNAL_SERVER_ERROR, Json(json!({"error": e.to_string()}))).into_response(),
    }
}

async fn handle_revoke_device(
    State(state): State<AppState>,
    headers: HeaderMap,
    Query(q): Query<QueryParams>,
    Path(device_id): Path<String>,
) -> Response {
    if !check_master_admin(&state, &headers, q.secret.as_deref()) {
        return (StatusCode::UNAUTHORIZED, Json(json!({"error": "unauthorized"}))).into_response();
    }
    match state.db.revoke_device(&device_id) {
        Ok(true) => Json(json!({"ok": true})).into_response(),
        Ok(false) => (StatusCode::NOT_FOUND, Json(json!({"error": "device not found"}))).into_response(),
        Err(e) => (StatusCode::INTERNAL_SERVER_ERROR, Json(json!({"error": e.to_string()}))).into_response(),
    }
}

#[derive(Deserialize)]
struct RenameMeshNodeReq {
    name: Option<String>,
    room: Option<String>,
}

async fn handle_rename_mesh_node(
    State(state): State<AppState>,
    headers: HeaderMap,
    Query(q): Query<QueryParams>,
    Path(node_id): Path<String>,
    Json(req): Json<RenameMeshNodeReq>,
) -> Response {
    if !check_master_admin(&state, &headers, q.secret.as_deref()) {
        return (StatusCode::UNAUTHORIZED, Json(json!({"error": "unauthorized"}))).into_response();
    }
    match state
        .db
        .rename_mesh_node(&node_id, req.name.as_deref(), req.room.as_deref())
    {
        Ok(Some(updated)) => {
            let _ = state.tx.send("mesh".into());
            Json(updated).into_response()
        }
        Ok(None) => (StatusCode::NOT_FOUND, Json(json!({"error": "node not found"}))).into_response(),
        Err(e) => (StatusCode::INTERNAL_SERVER_ERROR, Json(json!({"error": e.to_string()}))).into_response(),
    }
}

#[derive(Deserialize)]
struct NodeTaskReq {
    #[serde(rename = "type")]
    kind: String,
}

async fn handle_create_node_task(
    State(state): State<AppState>,
    headers: HeaderMap,
    Query(q): Query<QueryParams>,
    Path(node_id): Path<String>,
    Json(req): Json<NodeTaskReq>,
) -> Response {
    if !check_master_admin(&state, &headers, q.secret.as_deref()) {
        return (StatusCode::UNAUTHORIZED, Json(json!({"error": "unauthorized"}))).into_response();
    }
    if req.kind != "update" {
        return (StatusCode::BAD_REQUEST, Json(json!({"error": "unknown task type"}))).into_response();
    }
    let node = match state.db.get_mesh_node(&node_id) {
        Ok(Some(n)) => n,
        Ok(None) => return (StatusCode::NOT_FOUND, Json(json!({"error": "node not found"}))).into_response(),
        Err(e) => return (StatusCode::INTERNAL_SERVER_ERROR, Json(json!({"error": e.to_string()}))).into_response(),
    };
    if !node_can_update(&node.capabilities) {
        return (StatusCode::CONFLICT, Json(json!({"error": "node cannot update itself"}))).into_response();
    }
    let done = state
        .db
        .request_node_update(&node_id, Utc::now().timestamp_millis())
        .and_then(|_| state.db.get_mesh_node(&node_id));
    match done {
        Ok(updated) => {
            let _ = state.tx.send("mesh".into());
            (StatusCode::ACCEPTED, Json(updated)).into_response()
        }
        Err(e) => (StatusCode::INTERNAL_SERVER_ERROR, Json(json!({"error": e.to_string()}))).into_response(),
    }
}

async fn handle_delete_mesh_node(
    State(state): State<AppState>,
    headers: HeaderMap,
    Query(q): Query<QueryParams>,
    Path(node_id): Path<String>,
) -> Response {
    if !check_master_admin(&state, &headers, q.secret.as_deref()) {
        return (StatusCode::UNAUTHORIZED, Json(json!({"error": "unauthorized"}))).into_response();
    }
    match state.db.delete_mesh_node(&node_id) {
        Ok(true) => {
            let _ = state.tx.send("mesh".into());
            Json(json!({"ok": true})).into_response()
        }
        Ok(false) => (StatusCode::NOT_FOUND, Json(json!({"error": "node not found"}))).into_response(),
        Err(e) => (StatusCode::INTERNAL_SERVER_ERROR, Json(json!({"error": e.to_string()}))).into_response(),
    }
}

async fn handle_mesh_topology(
    State(state): State<AppState>,
    headers: HeaderMap,
    Query(q): Query<QueryParams>,
) -> Response {
    if let Err(code) = authorize_read(&state, &headers, q.token.as_deref(), q.secret.as_deref()) {
        return (code, Json(json!({"error": "unauthorized"}))).into_response();
    }
    let now_ms = Utc::now().timestamp_millis();
    let mut topology = current_mesh_topology(&state, now_ms);
    if check_master_admin(&state, &headers, q.secret.as_deref()) {
        if let Err(e) = state.db.add_task_logs(&mut topology.nodes) {
            return (StatusCode::INTERNAL_SERVER_ERROR, Json(json!({"error": e.to_string()}))).into_response();
        }
    }
    Json(topology).into_response()
}

async fn handle_push_vapid_key(
    State(state): State<AppState>,
    headers: HeaderMap,
    Query(q): Query<QueryParams>,
) -> Response {
    if let Err(code) = authorize_read(&state, &headers, q.token.as_deref(), q.secret.as_deref()) {
        return (code, Json(json!({"error": "unauthorized"}))).into_response();
    }
    Json(json!({
        "enabled": true,
        "publicKey": state.push.public_key_b64()
    }))
    .into_response()
}

#[derive(Deserialize)]
struct PushKeysPayload {
    p256dh: String,
    auth: String,
}

#[derive(Deserialize)]
struct BrowserSubscriptionPayload {
    endpoint: String,
    keys: PushKeysPayload,
}

#[derive(Deserialize)]
struct ZoneSettingPayload {
    #[serde(default = "default_true_val")]
    on: bool,
    limit: Option<i32>,
    /// Minutes between repeats; only for `high`
    repeat: Option<i32>,
}

#[derive(Deserialize)]
struct ZonesMapPayload {
    #[serde(rename = "very-low")]
    very_low: Option<ZoneSettingPayload>,
    #[serde(rename = "very-high")]
    very_high: Option<ZoneSettingPayload>,
    high: Option<ZoneSettingPayload>,
    low: Option<ZoneSettingPayload>,
    forecast: Option<ZoneSettingPayload>,
    rate: Option<ZoneSettingPayload>,
}

#[derive(Deserialize)]
struct FrontendAlertSettingsPayload {
    on: Option<bool>,
    zones: Option<ZonesMapPayload>,
}

#[derive(Deserialize)]
struct SubscribePushReq {
    /// Browser `PushSubscription.toJSON()` shape
    subscription: Option<BrowserSubscriptionPayload>,
    /// Or flat shape
    endpoint: Option<String>,
    p256dh: Option<String>,
    auth: Option<String>,
    #[serde(default)]
    label: String,
    unit: Option<String>,
    enabled: Option<bool>,
    #[serde(rename = "veryLowOn")]
    very_low_on: Option<bool>,
    #[serde(rename = "veryLowLimit")]
    very_low_limit: Option<i32>,
    #[serde(rename = "veryHighOn")]
    very_high_on: Option<bool>,
    #[serde(rename = "veryHighLimit")]
    very_high_limit: Option<i32>,
    #[serde(rename = "highOn")]
    high_on: Option<bool>,
    #[serde(rename = "highLimit")]
    high_limit: Option<i32>,
    #[serde(rename = "highRepeatMinutes")]
    high_repeat_minutes: Option<i32>,
    #[serde(rename = "staleMinutes")]
    stale_minutes: Option<i32>,
    /// Optional direct mirror of `AlertSettings` from `web/src/lib/alerts.ts`
    settings: Option<FrontendAlertSettingsPayload>,
}

fn default_true_val() -> bool {
    true
}

async fn handle_push_subscribe(
    State(state): State<AppState>,
    headers: HeaderMap,
    Query(q): Query<QueryParams>,
    Json(req): Json<SubscribePushReq>,
) -> Response {
    if let Err(code) = authorize_read(&state, &headers, q.token.as_deref(), q.secret.as_deref()) {
        return (code, Json(json!({"error": "unauthorized"}))).into_response();
    }

    let (endpoint, p256dh, auth) = if let Some(s) = req.subscription {
        (s.endpoint, s.keys.p256dh, s.keys.auth)
    } else {
        match (req.endpoint, req.p256dh, req.auth) {
            (Some(ep), Some(k), Some(a)) => (ep, k, a),
            _ => {
                return (
                    StatusCode::BAD_REQUEST,
                    Json(json!({"error": "missing push subscription endpoint/keys"})),
                )
                    .into_response()
            }
        }
    };

    if !endpoint.starts_with("https://") && !endpoint.starts_with("http://") {
        return (
            StatusCode::BAD_REQUEST,
            Json(json!({"error": "invalid push endpoint URL"})),
        )
            .into_response();
    }

    let enabled = req
        .enabled
        .or_else(|| req.settings.as_ref().and_then(|s| s.on))
        .unwrap_or(true);
    let very_low_on = req
        .very_low_on
        .or_else(|| {
            req.settings
                .as_ref()
                .and_then(|s| s.zones.as_ref())
                .and_then(|z| z.very_low.as_ref())
                .map(|z| z.on)
        })
        .unwrap_or(true);
    let very_low_limit = req
        .very_low_limit
        .or_else(|| {
            req.settings
                .as_ref()
                .and_then(|s| s.zones.as_ref())
                .and_then(|z| z.very_low.as_ref())
                .and_then(|z| z.limit)
        })
        .unwrap_or(60);
    let very_high_on = req
        .very_high_on
        .or_else(|| {
            req.settings
                .as_ref()
                .and_then(|s| s.zones.as_ref())
                .and_then(|z| z.very_high.as_ref())
                .map(|z| z.on)
        })
        .unwrap_or(true);
    let very_high_limit = req
        .very_high_limit
        .or_else(|| {
            req.settings
                .as_ref()
                .and_then(|s| s.zones.as_ref())
                .and_then(|z| z.very_high.as_ref())
                .and_then(|z| z.limit)
        })
        .unwrap_or(270);
    // Browsers that loaded the page before these alarms existed do not send them: they stay off
    let zones = req.settings.as_ref().and_then(|s| s.zones.as_ref());
    let high = zones.and_then(|z| z.high.as_ref());
    let low = zones.and_then(|z| z.low.as_ref());
    let is_on = |zone: Option<&ZoneSettingPayload>| zone.is_some_and(|z| z.on);
    let (low_on, forecast_on, rate_on) = (is_on(low), is_on(zones.and_then(|z| z.forecast.as_ref())), is_on(zones.and_then(|z| z.rate.as_ref())));
    let low_limit = low.and_then(|z| z.limit).unwrap_or_else(default_low);
    let high_on = req.high_on.or(high.map(|z| z.on)).unwrap_or(false);
    let high_limit = req.high_limit.or(high.and_then(|z| z.limit)).unwrap_or_else(default_high);
    let high_repeat_minutes = req.high_repeat_minutes.or(high.and_then(|z| z.repeat)).unwrap_or_else(default_high_repeat);

    let sub = PushSubscription {
        endpoint,
        p256dh,
        auth,
        label: req.label,
        unit: req.unit.unwrap_or_else(|| "mg/dL".into()),
        enabled,
        very_low_on,
        very_low_limit,
        very_high_on,
        very_high_limit,
        high_on,
        high_limit,
        high_repeat_minutes,
        stale_minutes: req.stale_minutes.unwrap_or(0),
        low_on,
        low_limit,
        forecast_on,
        rate_on,
        alarm_state: String::new(),
        last_stale_ms: 0,
        created_at: String::new(),
        updated_at: String::new(),
    };

    match state.db.upsert_push_subscription(&sub) {
        Ok(saved) => Json(PushSubscriptionSummary::from(saved))
            .into_response(),
        Err(e) => (StatusCode::INTERNAL_SERVER_ERROR, Json(json!({"error": e.to_string()}))).into_response(),
    }
}

#[derive(Deserialize)]
struct EndpointReq {
    endpoint: String,
}

async fn handle_push_unsubscribe(
    State(state): State<AppState>,
    headers: HeaderMap,
    Query(q): Query<QueryParams>,
    Json(req): Json<EndpointReq>,
) -> Response {
    if let Err(code) = authorize_read(&state, &headers, q.token.as_deref(), q.secret.as_deref()) {
        return (code, Json(json!({"error": "unauthorized"}))).into_response();
    }
    match state.db.delete_push_subscription(&req.endpoint) {
        Ok(removed) => Json(json!({"ok": true, "removed": removed})).into_response(),
        Err(e) => (StatusCode::INTERNAL_SERVER_ERROR, Json(json!({"error": e.to_string()}))).into_response(),
    }
}

#[derive(Deserialize)]
struct SnoozePushReq {
    endpoint: String,
    /// Pages loaded before every alarm had its own rest send how long; the others leave it out
    minutes: Option<i64>,
    /// The alarm that rang on the page; without it, the last one notified
    zone: Option<Alarm>,
}

async fn handle_push_snooze(
    State(state): State<AppState>,
    headers: HeaderMap,
    Query(q): Query<QueryParams>,
    Json(req): Json<SnoozePushReq>,
) -> Response {
    if let Err(code) = authorize_read(&state, &headers, q.token.as_deref(), q.secret.as_deref()) {
        return (code, Json(json!({"error": "unauthorized"}))).into_response();
    }
    match state.db.silence_push_alarm(&req.endpoint, req.zone, req.minutes, Utc::now().timestamp_millis()) {
        Ok(true) => Json(json!({"ok": true})).into_response(),
        Ok(false) => (StatusCode::NOT_FOUND, Json(json!({"error": "subscription not found"}))).into_response(),
        Err(e) => (StatusCode::INTERNAL_SERVER_ERROR, Json(json!({"error": e.to_string()}))).into_response(),
    }
}

#[derive(Deserialize)]
struct TestPushReq {
    endpoint: String,
    zone: Option<Alarm>,
}

async fn handle_push_test(
    State(state): State<AppState>,
    headers: HeaderMap,
    Query(q): Query<QueryParams>,
    Json(req): Json<TestPushReq>,
) -> Response {
    if let Err(code) = authorize_read(&state, &headers, q.token.as_deref(), q.secret.as_deref()) {
        return (code, Json(json!({"error": "unauthorized"}))).into_response();
    }
    let sub = match state.db.get_push_subscription(&req.endpoint) {
        Ok(Some(s)) => s,
        Ok(None) => return (StatusCode::NOT_FOUND, Json(json!({"error": "subscription not found"}))).into_response(),
        Err(e) => return (StatusCode::INTERNAL_SERVER_ERROR, Json(json!({"error": e.to_string()}))).into_response(),
    };

    let alarm = req.zone.unwrap_or(Alarm::VeryLow);
    let sample_sgv = sample(alarm, &sub.rules());

    let payload = PushPayload {
        title: format!("Prueba Nivela · {}: {}", alarm_title(alarm), format_mgdl(f64::from(sample_sgv), &sub.unit)),
        body: "Las alarmas en segundo plano desde el servidor están funcionando.".into(),
        zone: zone_id(alarm),
        tag: "nivela-glucosa".into(),
        urgent: is_urgent(alarm),
        url: "/".into(),
        sgv: Some(sample_sgv),
        unit: sub.unit.clone(),
        timestamp: Utc::now().timestamp_millis(),
    };

    match state.push.send(&sub, &payload, 120, "high").await {
        Ok(SendOutcome::Delivered) => Json(json!({"ok": true, "delivered": true})).into_response(),
        Ok(SendOutcome::Gone) => {
            let _ = state.db.delete_push_subscription(&sub.endpoint);
            (StatusCode::GONE, Json(json!({"ok": false, "error": "subscription expired and removed"}))).into_response()
        }
        Err(e) => (StatusCode::BAD_GATEWAY, Json(json!({"ok": false, "error": e}))).into_response(),
    }
}

async fn handle_push_list_subscriptions(
    State(state): State<AppState>,
    headers: HeaderMap,
    Query(q): Query<QueryParams>,
) -> Response {
    if !check_master_admin(&state, &headers, q.secret.as_deref()) {
        return (StatusCode::UNAUTHORIZED, Json(json!({"error": "unauthorized"}))).into_response();
    }
    match state.db.list_push_subscriptions() {
        Ok(list) => {
            let summaries: Vec<PushSubscriptionSummary> = list
                .into_iter()
                .map(PushSubscriptionSummary::from)
                .collect();
            Json(summaries).into_response()
        }
        Err(e) => (StatusCode::INTERNAL_SERVER_ERROR, Json(json!({"error": e.to_string()}))).into_response(),
    }
}
