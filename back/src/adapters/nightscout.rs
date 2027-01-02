use axum::extract::{Query, State};
use axum::http::{HeaderMap, StatusCode, Uri};
use axum::response::{IntoResponse, Response};
use axum::routing::get;
use axum::{Json, Router};
use chrono::Utc;
use nivela_glucose::nightscout::{self as format, parse_time, Ask, Entry, Source};
use serde::Deserialize;
use serde_json::{json, Map, Value};

use crate::api::{authorize_read, check_device_secret, extract_secret, AppState};
use crate::model::{GlucoseEntry, Treatment};

/// Un mmol/L en mg/dL.
const MMOL: f64 = 18.0182;
/// Días de diario si la app no pide unas fechas ni `hours`.
const TREATMENT_HOURS: i64 = 168;

/// Decoupled Nightscout adapter. The answers come from `core/glucose/src/nightscout.rs`, the same ones the phone gives
/// when it is the server; this file adds who can read and what other apps may send.
/// Disable anytime with `ENABLE_NIGHTSCOUT_ADAPTER=false`.
pub fn routes() -> Router<AppState> {
    let entries = || get(handle_read).post(handle_post_entries);
    let treatments = || get(handle_read).post(handle_post_treatments);
    Router::new()
        .route("/status.json", get(handle_status))
        .route("/api/v1/status", get(handle_status))
        .route("/api/v1/status.json", get(handle_status))
        .route("/sgv.json", get(handle_read))
        .route("/pebble", get(handle_read))
        .route("/api/v1/entries", entries())
        .route("/api/v1/entries.json", entries())
        .route("/api/v1/entries/{kind}", get(handle_read))
        .route("/api/v1/treatments", treatments())
        .route("/api/v1/treatments.json", treatments())
        .route("/api/v1/devicestatus", get(handle_read))
        .route("/api/v1/devicestatus.json", get(handle_read))
        .route("/api/v2/{*rest}", get(handle_read))
        .route("/api/v3/{*rest}", get(handle_read))
}

#[derive(Deserialize, Default)]
struct NsQuery {
    token: Option<String>,
    secret: Option<String>,
    hours: Option<i64>,
}

// --- Leer -----------------------------------------------------------------------------------------------------------

fn can_read(state: &AppState, headers: &HeaderMap, q: &NsQuery) -> bool {
    let token = q.token.as_deref().filter(|t| !t.is_empty());
    // Las apps de Nightscout mandan un token de la misma forma sea de un enlace compartido o de un dispositivo
    authorize_read(state, headers, token, q.secret.as_deref()).is_ok()
        || accepts(state, token.unwrap_or_else(|| extract_secret(headers, q.secret.as_deref())))
}

fn accepts(state: &AppState, credential: &str) -> bool {
    let nobody = HeaderMap::new();
    !credential.is_empty()
        && (authorize_read(state, &nobody, None, Some(credential)).is_ok() || authorize_read(state, &nobody, Some(credential), None).is_ok())
}

/// El estado se puede leer sin clave: así se comprueba que la dirección es buena antes de ponerla.
async fn handle_status(State(state): State<AppState>, uri: Uri) -> Response {
    let (code, mut status) = format::respond(&state, uri.path(), "", Utc::now().timestamp_millis());
    let since_24h = Utc::now().timestamp_millis() - 24 * 3600 * 1000;
    status["hasLatest"] = json!(state.db.latest_entry().ok().flatten().is_some());
    status["activeSensors"] = json!(state.db.active_sensors(since_24h).unwrap_or_default());
    answer((code, status))
}

async fn handle_read(State(state): State<AppState>, headers: HeaderMap, Query(q): Query<NsQuery>, uri: Uri) -> Response {
    let (path, now_ms) = (uri.path(), Utc::now().timestamp_millis());
    if let Some(asked) = format::authorization_request(path) {
        return answer(if accepts(&state, &asked) { (200, format::authorization(&asked, now_ms)) } else { format::unauthorized() });
    }
    if !format::is_route(path) {
        return answer((404, json!({ "status": 404, "message": "not found", "error": "not found" })));
    }
    if !can_read(&state, &headers, &q) {
        return answer(format::unauthorized());
    }
    let mut query = uri.query().unwrap_or_default().to_string();
    if path.starts_with("/api/v1/treatments") && !format::has_dates(&query) {
        let hours = q.hours.unwrap_or(TREATMENT_HOURS).clamp(1, 720);
        query.push_str(&format!("&find[date][$gte]={}", now_ms - hours * 3_600_000));
    }
    answer(format::respond(&state, path, &query, now_ms))
}

fn answer((code, body): (u16, Value)) -> Response {
    (StatusCode::from_u16(code).unwrap_or(StatusCode::INTERNAL_SERVER_ERROR), Json(body)).into_response()
}

fn entry(e: GlucoseEntry) -> Entry {
    let extra = match serde_json::to_value(&e) {
        Ok(Value::Object(all)) => all,
        _ => Map::new(),
    };
    Entry { id: e.id, time_ms: e.date, mgdl: e.sgv, direction: e.direction, sensor: e.sensor_id, extra }
}

fn treatment(t: Treatment, modified_ms: i64) -> format::Treatment {
    format::Treatment {
        id: t.id,
        time_ms: t.timestamp,
        event_type: t.event_type,
        carbs: t.carbs,
        insulin: t.insulin,
        duration_mins: t.duration,
        glucose_mgdl: t.glucose,
        notes: t.notes,
        entered_by: t.entered_by,
        modified_ms,
        valid: true,
    }
}

fn deleted(id: String, modified_ms: i64) -> format::Treatment {
    format::Treatment {
        id,
        time_ms: modified_ms,
        event_type: "Note".into(),
        carbs: None,
        insulin: None,
        duration_mins: None,
        glucose_mgdl: None,
        notes: None,
        entered_by: "Nivela".into(),
        modified_ms,
        valid: false,
    }
}

impl Source for AppState {
    fn entries(&self, ask: Ask) -> Result<Vec<Entry>, String> {
        Ok(self.db.entries_between(ask).map_err(|e| e.to_string())?.into_iter().map(entry).collect())
    }

    fn treatments(&self, ask: Ask) -> Result<Vec<format::Treatment>, String> {
        Ok(self.db.treatments_between(ask).map_err(|e| e.to_string())?.into_iter().map(|(t, at)| treatment(t, at)).collect())
    }

    fn treatment_changes(&self, since_ms: i64, most: usize) -> Result<Vec<format::Treatment>, String> {
        let mut all = self.db.treatments_changed_after(since_ms).map_err(|e| e.to_string())?;
        // Los que llegaron juntos tienen la misma hora: si se cortan por la mitad, quien sigue desde ahí pierde el resto
        if let Some(last) = all.get(most.saturating_sub(1)).map(|c| c.modified_ms) {
            all.truncate(all.partition_point(|c| c.modified_ms <= last));
        }
        Ok(all.into_iter().map(|c| c.treatment.map_or_else(|| deleted(c.id, c.modified_ms), |t| treatment(t, c.modified_ms))).collect())
    }

    fn treatments_modified_ms(&self) -> Result<i64, String> {
        self.db.treatments_modified_ms().map_err(|e| e.to_string())
    }

    fn limits(&self) -> (i32, i32) {
        (self.low_limit, self.high_limit)
    }

    fn about(&self) -> (&str, &str) {
        ("Nivela", env!("CARGO_PKG_VERSION"))
    }
}

// --- Recibir --------------------------------------------------------------------------------------------------------

async fn handle_post_entries(
    State(state): State<AppState>,
    headers: HeaderMap,
    Query(q): Query<NsQuery>,
    Json(payload): Json<Value>,
) -> Response {
    if !check_device_secret(&state, &headers, q.secret.as_deref()) {
        return (StatusCode::UNAUTHORIZED, Json(json!({"error": "invalid api-secret"}))).into_response();
    }
    let items = listed(payload);
    let received = items.len();
    let (mut readings, mut fingersticks) = (Vec::new(), Vec::new());
    for item in &items {
        match item["type"].as_str().unwrap_or("sgv") {
            "sgv" => readings.extend(received_entry(item)),
            "mbg" => fingersticks.extend(fingerstick(item)),
            _ => {} // «cal» y otros: cuentas internas de la app que los manda
        }
    }
    let understood = readings.len() + fingersticks.len();
    if understood == 0 && items.iter().any(|i| matches!(i["type"].as_str().unwrap_or("sgv"), "sgv" | "mbg")) {
        return (StatusCode::BAD_REQUEST, Json(json!({"error": "no valid entries"}))).into_response();
    }
    let stored = state.db.upsert_entries(readings).and_then(|entries| Ok((entries, state.db.add_treatments(fingersticks)?)));
    match stored {
        Ok((entries, diary)) => {
            if entries > 0 {
                let _ = state.tx.send("entries".into());
            }
            if diary > 0 {
                let _ = state.tx.send("treatments".into());
            }
            Json(json!({"ok": true, "received": received, "stored": entries + diary, "ignored": received - understood})).into_response()
        }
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
    let items = listed(payload);
    let received = items.len();
    let found: Vec<_> = items.iter().filter_map(received_treatment).collect();
    let understood = found.len();
    if understood == 0 && received > 0 {
        return (StatusCode::BAD_REQUEST, Json(json!({"error": "no valid treatments"}))).into_response();
    }
    match state.db.add_treatments(found) {
        Ok(stored) => {
            if stored > 0 {
                let _ = state.tx.send("treatments".into());
            }
            Json(json!({"ok": true, "received": received, "stored": stored, "ignored": received - understood})).into_response()
        }
        Err(e) => (StatusCode::INTERNAL_SERVER_ERROR, Json(json!({"error": e.to_string()}))).into_response(),
    }
}

fn listed(payload: Value) -> Vec<Value> {
    match payload {
        Value::Array(all) => all,
        one => vec![one],
    }
}

/// Un número, aunque venga escrito como texto.
fn number(v: &Value) -> Option<f64> {
    v.as_f64().or_else(|| v.as_str()?.trim().parse().ok()).filter(|n| n.is_finite())
}

/// Cuándo ocurrió: la primera de `fields` que traiga una fecha, como número o como texto.
fn time(item: &Value, fields: &[&str]) -> Option<i64> {
    fields.iter().find_map(|f| match &item[*f] {
        Value::String(text) => parse_time(text),
        v => v.as_f64().and_then(|n| parse_time(&n.to_string())),
    })
    .filter(|ms| *ms > 0)
}

fn id(item: &Value) -> Option<&str> {
    ["_id", "identifier"].iter().find_map(|f| item[*f].as_str()).filter(|id| !id.is_empty())
}

/// Las apps mandan los números a su manera: `120`, `120.0` o `"120"`. Se dejan como los espera el servidor.
fn received_entry(item: &Value) -> Option<GlucoseEntry> {
    let mut item = item.clone();
    item["sgv"] = json!(number(&item["sgv"])?.round() as i32);
    item["date"] = json!(time(&item, &["date", "mills", "dateString", "sysTime"]).unwrap_or(0));
    item["_id"] = json!(id(&item).unwrap_or_default());
    item["delta"] = json!(number(&item["delta"]).unwrap_or(0.0));
    if let Value::Object(all) = &mut item {
        // Un campo a null es como si no viniera
        all.retain(|_, v| !v.is_null());
    }
    serde_json::from_value(item).ok()
}

/// Un pinchazo que llega con las lecturas va al diario. El mismo vuelve a caer en el mismo registro.
fn fingerstick(item: &Value) -> Option<Treatment> {
    let mgdl = number(&item["mbg"]).filter(|v| (10.0..=800.0).contains(v))?;
    let at = time(item, &["date", "mills", "dateString", "sysTime"])?;
    let mut found = received_treatment(&json!({ "eventType": "BG Check", "date": at, "glucose": mgdl, "enteredBy": item["device"] }))?;
    found.id = id(item).map_or_else(|| format!("mbg_{at}"), str::to_string);
    Some(found)
}

fn received_treatment(item: &Value) -> Option<Treatment> {
    item.as_object()?;
    let text = |field: &str| item[field].as_str().filter(|t| !t.trim().is_empty()).map(str::to_string);
    let amount = |field: &str| number(&item[field]).filter(|n| *n >= 0.0);
    let mmol = item["units"].as_str().is_some_and(|u| u.to_ascii_lowercase().starts_with("mmol"));
    Some(Treatment {
        id: id(item).unwrap_or_default().to_string(),
        event_type: text("eventType").unwrap_or_default(),
        created_at: text("created_at").unwrap_or_default(),
        timestamp: time(item, &["timestamp", "date", "mills", "created_at", "sysTime"]).unwrap_or(0),
        carbs: amount("carbs"),
        insulin: amount("insulin"),
        duration: amount("duration").map(|m| m.round() as i32),
        glucose: amount("glucose").map(|g| if mmol { (g * MMOL).round() } else { g }),
        notes: text("notes"),
        entered_by: text("enteredBy").unwrap_or_default(),
        source: text("source").unwrap_or_default(),
    })
}
