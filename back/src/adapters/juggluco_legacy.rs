use std::time::Duration;

use axum::extract::{Query, State};
use axum::http::{HeaderMap, StatusCode};
use axum::response::{IntoResponse, Response};
use axum::routing::get;
use axum::{Json, Router};
use chrono::{DateTime, FixedOffset, Utc};
use serde::Deserialize;
use serde_json::json;
use tokio::sync::broadcast;
use tracing::{info, warn};

use crate::api::{authorize_read, AppState};
use crate::db::Db;
use crate::model::{direction_from_rate, GlucoseEntry};

/// Temporary, fully decoupled Juggluco compatibility adapter:
/// - Serves `/juggluco/*` and `/x/stream` directly from SQLite for zero-change drop-in with web v1.
/// - Optionally runs a LAN poller ONLY if `JUGGLUCO_URL` is explicitly configured.
///
/// Delete this file or set `ENABLE_JUGGLUCO_COMPAT=false` once the phone pushes directly
/// and `web/` consumes `/api/nivela/*`.
pub fn routes() -> Router<AppState> {
    Router::new()
        .route("/x/stream", get(handle_stream_tsv))
        .route("/juggluco/x/stream", get(handle_stream_tsv))
        .route("/juggluco/sgv.json", get(handle_sgv_alias))
        .route("/juggluco/api/v1/treatments", get(handle_treatments_alias))
        .route("/juggluco/status.json", get(handle_status_alias))
}

#[derive(Deserialize, Default)]
struct CompatQuery {
    token: Option<String>,
    secret: Option<String>,
    count: Option<usize>,
    duration: Option<i64>,
}

async fn handle_status_alias(State(state): State<AppState>) -> Json<serde_json::Value> {
    Json(json!({
        "settings": {
            "units": "mg/dL",
            "thresholds": {
                "bgLow": state.low_limit,
                "bgHigh": state.high_limit
            }
        }
    }))
}

async fn handle_sgv_alias(
    State(state): State<AppState>,
    headers: HeaderMap,
    Query(q): Query<CompatQuery>,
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

async fn handle_treatments_alias(
    State(state): State<AppState>,
    headers: HeaderMap,
    Query(q): Query<CompatQuery>,
) -> Response {
    if let Err(code) = authorize_read(&state, &headers, q.token.as_deref(), q.secret.as_deref()) {
        return (code, Json(json!({"error": "unauthorized"}))).into_response();
    }
    let count = q.count.unwrap_or(200).clamp(1, 1000);
    let since_ms = Utc::now().timestamp_millis() - 7 * 24 * 3600 * 1000;
    match state.db.get_treatments_window(since_ms, count) {
        Ok(list) => Json(list).into_response(),
        Err(e) => (StatusCode::INTERNAL_SERVER_ERROR, Json(json!({"error": e.to_string()}))).into_response(),
    }
}

async fn handle_stream_tsv(
    State(state): State<AppState>,
    headers: HeaderMap,
    Query(q): Query<CompatQuery>,
) -> Response {
    if let Err(code) = authorize_read(&state, &headers, q.token.as_deref(), q.secret.as_deref()) {
        return (code, "unauthorized").into_response();
    }
    let duration_secs = q.duration.unwrap_or(24 * 3600).clamp(300, 30 * 24 * 3600);
    let since_ms = Utc::now().timestamp_millis() - duration_secs * 1000;
    let entries = match state.db.get_entries_window(since_ms, 15_000) {
        Ok(v) => v,
        Err(e) => return (StatusCode::INTERNAL_SERVER_ERROR, e.to_string()).into_response(),
    };

    let offset = FixedOffset::east_opt(state.tz_offset_secs)
        .unwrap_or_else(|| FixedOffset::east_opt(0).unwrap());
    let tz_hours = state.tz_offset_secs / 3600;

    let mut out = String::from("Sensorid\tnr\tUnixTime\tYYYY-mm-ddTHH:MM:SS\tTZ\tMin\tmg/dL\tRate\tChangeLabel\n");
    for (idx, e) in entries.iter().enumerate() {
        let unix_s = e.date / 1000;
        let iso = DateTime::from_timestamp(unix_s, 0)
            .map(|dt| dt.with_timezone(&offset).format("%Y-%m-%dT%H:%M:%S").to_string())
            .unwrap_or_default();
        let sensor = if e.sensor_id.is_empty() {
            &e.device
        } else {
            &e.sensor_id
        };
        let rate = match e.direction.as_str() {
            "DoubleUp" => "+3.2",
            "SingleUp" => "+2.2",
            "FortyFiveUp" => "+1.3",
            "FortyFiveDown" => "-1.3",
            "SingleDown" => "-2.2",
            "DoubleDown" => "-3.2",
            _ => "+0",
        };
        out.push_str(&format!(
            "{}\t{}\t{}\t{}\t{}\t{}\t{}\t{}\t{}\n",
            sensor,
            idx + 1,
            unix_s,
            iso,
            tz_hours,
            idx + 1,
            e.sgv,
            rate,
            e.direction
        ));
    }

    (
        StatusCode::OK,
        [("content-type", "text/plain; charset=utf-8")],
        out,
    )
        .into_response()
}

/// Optional temporary bridge poller (only spawned if `JUGGLUCO_URL` is explicitly set).
/// Preferred architecture is phone-push via `/api/nivela/entries` or `/api/v1/entries`.
pub async fn run_optional_poller(
    base_url: String,
    api_secret: String,
    interval_secs: u64,
    db: Db,
    tx: broadcast::Sender<String>,
) {
    let client = reqwest::Client::builder()
        .timeout(Duration::from_secs(8))
        .build()
        .expect("reqwest client");

    let clean_base = base_url.trim_end_matches('/').to_string();
    let period = Duration::from_secs(interval_secs.max(15));
    info!(url = %clean_base, interval_secs = period.as_secs(), "optional legacy Juggluco poller active");

    let mut ticker = tokio::time::interval(period);
    loop {
        ticker.tick().await;
        match poll_once(&client, &clean_base, &api_secret).await {
            Ok(entries) if !entries.is_empty() => match db.upsert_entries(entries) {
                Ok(n) if n > 0 => {
                    let _ = tx.send("entries".into());
                }
                Ok(_) => {}
                Err(err) => warn!(%err, "poller db upsert error"),
            },
            Ok(_) => {}
            Err(err) => warn!(%err, "poller fetch error"),
        }
    }
}

async fn poll_once(
    client: &reqwest::Client,
    base_url: &str,
    api_secret: &str,
) -> Result<Vec<GlucoseEntry>, String> {
    let prefix = if api_secret.trim().is_empty() {
        base_url.to_string()
    } else {
        format!("{}/{}", base_url, api_secret.trim())
    };
    let url = format!("{prefix}/x/stream?mg/dL&header&duration=86400");
    let mut req = client.get(&url);
    if !api_secret.trim().is_empty() {
        req = req.header("api-secret", api_secret.trim());
    }

    let resp = req.send().await.map_err(|e| e.to_string())?;
    if !resp.status().is_success() {
        return Err(format!("HTTP {}", resp.status()));
    }
    let body = resp.text().await.map_err(|e| e.to_string())?;
    Ok(parse_juggluco_stream_tsv(&body))
}

fn parse_juggluco_stream_tsv(tsv: &str) -> Vec<GlucoseEntry> {
    let lines: Vec<&str> = tsv
        .lines()
        .map(str::trim)
        .filter(|l| !l.is_empty())
        .collect();
    if lines.is_empty() {
        return Vec::new();
    }

    let mut start_idx = 0usize;
    let mut sensor_col = 0usize;
    let mut unix_col = 2usize;
    let mut val_col = 6usize;
    let mut rate_col = 7usize;

    let first_cols: Vec<String> = lines[0].split('\t').map(|c| c.to_lowercase()).collect();
    if first_cols
        .iter()
        .any(|c| c.contains("unixtime") || c.contains("mg/dl") || c.contains("sensor"))
    {
        start_idx = 1;
        let find_col = |needles: &[&str], fallback: usize| {
            first_cols
                .iter()
                .position(|c| needles.iter().any(|n| c.contains(n)))
                .unwrap_or(fallback)
        };
        sensor_col = find_col(&["sensorid", "sensor"], 0);
        unix_col = find_col(&["unixtime", "time"], 2);
        val_col = find_col(&["mg/dl", "glucose", "value"], 6);
        rate_col = find_col(&["rate", "change"], 7);
    }

    let mut out = Vec::new();
    for (idx, line) in lines.iter().enumerate().skip(start_idx) {
        let cols: Vec<&str> = line.split('\t').collect();
        if cols.len() <= val_col || cols.len() <= unix_col {
            continue;
        }
        let Ok(raw_ts) = cols[unix_col].parse::<i64>() else {
            continue;
        };
        let Ok(raw_val) = cols[val_col].parse::<f64>() else {
            continue;
        };
        if !(18.0..=800.0).contains(&raw_val) {
            continue;
        }
        let ts_ms = if raw_ts > 1_000_000_000_000 {
            raw_ts
        } else {
            raw_ts * 1000
        };
        let sensor = cols
            .get(sensor_col)
            .map(|s| s.trim().to_string())
            .unwrap_or_default();
        let direction = cols
            .get(rate_col)
            .and_then(|s| s.parse::<f64>().ok())
            .filter(|r| r.is_finite() && *r != 0.0)
            .map(|r| direction_from_rate(r).to_string())
            .unwrap_or_else(|| "NONE".to_string());

        out.push(GlucoseEntry {
            raw_sgv: None,
            id: format!("jg_{}_{}", ts_ms, idx),
            entry_type: "sgv".into(),
            sgv: raw_val.round() as i32,
            date: ts_ms,
            date_string: String::new(),
            direction,
            delta: 0.0,
            device: "Juggluco".into(),
            sensor_id: sensor,
            sensor_type: String::new(),
            node_id: "juggluco-bridge".into(),
            rssi: None,
            source: "juggluco-poll".into(),
        });
    }
    out
}
