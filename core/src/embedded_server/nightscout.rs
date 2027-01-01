//! Rutas de Nightscout del servidor embebido, solo para leer: las apps que ya hablan con Nightscout pueden usar el
//! teléfono como fuente. Cubre las que servía el motor de Juggluco (`net/watchserver/`) y usan relojes y seguidores.
//!
//! No es un Nightscout completo: no recibe datos, no avisa por websocket y no guarda perfiles.

use std::cmp::Ordering;
use std::collections::{HashMap, HashSet};

use chrono::{DateTime, NaiveDate, NaiveDateTime, SecondsFormat, Utc};
use serde_json::{json, Map, Value};
use sha1::{Digest, Sha1};

use super::{check_read_auth, global_server, percent_decode, reading_minutes_before, reading_to_api_json, shown_readings, Guard, SharedServerData};
use crate::model::{mgdl_to_mmol, GlucoseReading};

const MAX_TREATMENTS: usize = 5_000;
/// Borrados que se recuerdan para contárselos a quien sincroniza por cambios.
const MAX_DELETED: usize = 500;
const MAX_COUNT: usize = 5_000;
const V3_MAX_LIMIT: usize = 1_000;
const TOKEN_SECS: i64 = 8 * 3_600;
/// Campos que dicen cuándo ocurrió algo. Para filtrar todos valen lo mismo: la hora del registro.
const TIME_FIELDS: [&str; 6] = ["date", "mills", "dateString", "created_at", "timestamp", "sysTime"];
/// Campos que dicen cuándo cambió en este servidor.
const MODIFIED_FIELDS: [&str; 2] = ["srvModified", "srvCreated"];

/// Algo que la persona registró en el diario, ya con los nombres de Nightscout.
#[derive(Debug, Clone, PartialEq, uniffi::Record)]
pub struct DiaryTreatment {
    pub id: String,
    pub timestamp_ms: i64,
    pub event_type: String,
    pub carbs: Option<f64>,
    pub insulin: Option<f64>,
    pub duration_mins: Option<i32>,
    pub glucose_mgdl: Option<f64>,
    pub notes: Option<String>,
}

struct Stored {
    treatment: DiaryTreatment,
    modified_ms: i64,
    valid: bool,
}

/// El diario completo, por hora, y lo que se borró hace poco.
#[derive(Default)]
pub(super) struct TreatmentLog {
    current: Vec<Stored>,
    deleted: Vec<Stored>,
    last_modified_ms: i64,
}

impl TreatmentLog {
    /// Cada cambio tiene su propia hora: quien pide «lo posterior a X» por partes no se salta ninguno.
    fn next_modified(&mut self, now_ms: i64) -> i64 {
        self.last_modified_ms = now_ms.max(self.last_modified_ms + 1);
        self.last_modified_ms
    }

    fn replace(&mut self, mut incoming: Vec<DiaryTreatment>, now_ms: i64) {
        incoming.sort_by_key(|t| t.timestamp_ms);
        incoming.drain(..incoming.len().saturating_sub(MAX_TREATMENTS));
        let mut before: HashMap<_, _> = self.current.drain(..).map(|s| (s.treatment.id.clone(), s)).collect();
        for treatment in incoming {
            let modified_ms = match before.remove(&treatment.id) {
                Some(s) if s.treatment == treatment => s.modified_ms,
                _ => self.next_modified(now_ms),
            };
            self.current.push(Stored { treatment, modified_ms, valid: true });
        }
        let present: HashSet<_> = self.current.iter().map(|s| s.treatment.id.as_str()).collect();
        self.deleted.retain(|s| !present.contains(s.treatment.id.as_str()));
        for gone in before.into_values() {
            let modified_ms = self.next_modified(now_ms);
            self.deleted.push(Stored { modified_ms, valid: false, ..gone });
        }
        self.deleted.drain(..self.deleted.len().saturating_sub(MAX_DELETED));
    }
}

/// Sustituye el diario que comparte el servidor embebido. Se manda entero: así también se entera de lo borrado.
#[uniffi::export]
pub fn embedded_server_set_treatments(treatments: Vec<DiaryTreatment>) {
    global_server().data.treatments.guard().replace(treatments, Utc::now().timestamp_millis());
}

/// Responde a una ruta de Nightscout. `None` si no es una de las suyas.
pub(super) fn handle(data: &SharedServerData, path: &str, query: &str, credential: &str) -> Option<(u16, Value)> {
    let path = path.trim_end_matches('/');
    let route = path.strip_suffix(".json").unwrap_or(path);

    // Cambia una clave por un permiso temporal. Aquí el permiso es la propia clave, que ya se acepta como `Bearer`
    if let Some(asked) = route.strip_prefix("/api/v2/authorization/request/") {
        let asked = percent_decode(asked);
        let asked = asked.strip_prefix("token=").unwrap_or(&asked);
        return Some(if can_read(data, asked) { (200, authorization(asked)) } else { unauthorized() });
    }
    let known = matches!(
        route,
        "/status" | "/sgv" | "/pebble" | "/api/v1/status" | "/api/v1/entries" | "/api/v1/entries/sgv" | "/api/v1/entries/current"
            | "/api/v1/treatments" | "/api/v1/devicestatus" | "/api/v2/properties" | "/api/v3/version" | "/api/v3/status"
            | "/api/v3/lastModified" | "/api/v3/entries" | "/api/v3/treatments" | "/api/v3/devicestatus"
    ) || ["/api/v2/properties/", "/api/v3/treatments/history/", "/api/v3/devicestatus/history/"].iter().any(|p| route.starts_with(p));
    if !known {
        return None;
    }
    if !can_read(data, credential) {
        return Some(unauthorized());
    }
    let params = Params::parse(query);
    Some(respond(data, route, &params).unwrap_or_else(|error| (400, json!({ "status": 400, "message": error }))))
}

fn respond(data: &SharedServerData, route: &str, params: &Params) -> Result<(u16, Value), String> {
    let v3 = |result: Value| (200, json!({ "status": 200, "result": result }));
    if let Some(since) = route.strip_prefix("/api/v3/treatments/history/") {
        let since = since.parse::<i64>().map_err(|_| "lastModified must be a number".to_string())?;
        return Ok(v3(treatment_changes(data, as_millis(since), params.limit("limit", V3_MAX_LIMIT, V3_MAX_LIMIT)?)));
    }
    if let Some(names) = route.strip_prefix("/api/v2/properties") {
        return Ok((200, properties(data, names.trim_start_matches('/'))));
    }
    Ok(match route {
        "/status" | "/api/v1/status" => (200, status(data)),
        "/sgv" | "/api/v1/entries" | "/api/v1/entries/sgv" => {
            let search = Search::v1(params, 288)?;
            let mut items = entries(data, &search);
            if let (true, Some(first)) = (route == "/sgv", items.first_mut()) {
                first["units_hint"] = json!("mgdl");
            }
            (200, Value::Array(items))
        }
        "/api/v1/entries/current" => (200, Value::Array(entries(data, &Search::latest()))),
        "/api/v1/treatments" => (200, Value::Array(treatments(data, &Search::v1(params, 200)?))),
        "/api/v1/devicestatus" => (200, json!([])),
        "/pebble" => (200, pebble(data, params)?),
        "/api/v3/version" | "/api/v3/status" => v3(status_v3(route.ends_with("/status"))),
        "/api/v3/lastModified" => v3(last_modified(data)),
        "/api/v3/entries" => {
            let search = Search::v3(params)?;
            v3(Value::Array(search.project(entries(data, &search))))
        }
        "/api/v3/treatments" => {
            let search = Search::v3(params)?;
            v3(Value::Array(search.project(treatments(data, &search))))
        }
        _ => v3(json!([])), // devicestatus: este servidor no lo tiene
    })
}

// --- Permisos -------------------------------------------------------------------------------------------------------

/// Los clientes de Nightscout no mandan la clave, sino su SHA-1. Solo abre la lectura: administrar pide la clave.
fn can_read(data: &SharedServerData, credential: &str) -> bool {
    check_read_auth(data, credential) || {
        let secret = data.api_secret.guard().clone();
        credential.len() == 40 && credential.eq_ignore_ascii_case(&sha1_hex(&secret))
    }
}

fn sha1_hex(text: &str) -> String {
    Sha1::digest(text.as_bytes()).iter().map(|b| format!("{b:02x}")).collect()
}

fn unauthorized() -> (u16, Value) {
    (401, json!({ "status": 401, "message": "Unauthorized", "error": "unauthorized" }))
}

fn authorization(credential: &str) -> Value {
    let now = Utc::now().timestamp();
    json!({
        "token": credential,
        "sub": "nivela",
        "permissionGroups": [["*:*:read"]],
        "iat": now,
        "exp": now + TOKEN_SECS
    })
}

// --- Consultas ------------------------------------------------------------------------------------------------------

struct Params(Vec<(String, String)>);

impl Params {
    fn parse(query: &str) -> Self {
        let decode = |s: &str| percent_decode(&s.replace('+', " "));
        Self(query.split('&').filter_map(|p| p.split_once('=')).map(|(k, v)| (decode(k), decode(v))).collect())
    }

    fn get(&self, key: &str) -> Option<&str> {
        self.0.iter().find(|(k, _)| k == key).map(|(_, v)| v.as_str())
    }

    fn limit(&self, key: &str, default: usize, max: usize) -> Result<usize, String> {
        match self.get(key).filter(|v| !v.is_empty()) {
            None => Ok(default),
            Some(v) => v.parse::<usize>().map(|n| n.clamp(1, max)).map_err(|_| format!("{key} must be a positive number")),
        }
    }
}

#[derive(Clone, Copy, PartialEq)]
enum Op {
    Eq,
    Ne,
    Gt,
    Gte,
    Lt,
    Lte,
}

impl Op {
    fn parse(name: &str) -> Option<Self> {
        Some(match name {
            "" | "eq" => Self::Eq,
            "ne" => Self::Ne,
            "gt" => Self::Gt,
            "gte" => Self::Gte,
            "lt" => Self::Lt,
            "lte" => Self::Lte,
            _ => return None,
        })
    }

    fn accepts(self, order: Ordering) -> bool {
        match self {
            Self::Eq => order.is_eq(),
            Self::Ne => order.is_ne(),
            Self::Gt => order.is_gt(),
            Self::Gte => order.is_ge(),
            Self::Lt => order.is_lt(),
            Self::Lte => order.is_le(),
        }
    }
}

struct Search {
    time: Vec<(Op, i64)>,
    modified: Vec<(Op, i64)>,
    fields: Vec<(String, Op, String)>,
    oldest_first: bool,
    skip: usize,
    limit: usize,
    /// Campos pedidos; vacío si se quieren todos.
    only: Vec<String>,
}

impl Search {
    fn with_limit(limit: usize) -> Self {
        Self { time: vec![], modified: vec![], fields: vec![], oldest_first: false, skip: 0, limit, only: vec![] }
    }

    fn latest() -> Self {
        Self::with_limit(1)
    }

    /// `count`, `find[campo]=valor` y `find[campo][$gte]=valor`.
    fn v1(params: &Params, default_count: usize) -> Result<Self, String> {
        let mut search = Self::with_limit(params.limit("count", default_count, MAX_COUNT)?);
        for (key, value) in &params.0 {
            let Some(rest) = key.strip_prefix("find[") else {
                continue;
            };
            let (field, op) = rest.split_once(']').ok_or_else(|| format!("bad filter {key}"))?;
            let op = op.strip_prefix("[$").map_or(Some(op), |o| o.strip_suffix(']')).and_then(Op::parse);
            search.add(field, op.ok_or_else(|| format!("unsupported filter {key}"))?, value)?;
        }
        Ok(search)
    }

    /// `limit`, `skip`, `fields`, `sort=campo`, `sort$desc=campo` y `campo$gte=valor`.
    fn v3(params: &Params) -> Result<Self, String> {
        let mut search = Self::with_limit(params.limit("limit", V3_MAX_LIMIT, V3_MAX_LIMIT)?);
        for (key, value) in &params.0 {
            match key.as_str() {
                "sort" | "sort$desc" if !TIME_FIELDS.contains(&value.as_str()) && !MODIFIED_FIELDS.contains(&value.as_str()) => {
                    return Err(format!("cannot sort by {value}"));
                }
                "sort" => search.oldest_first = true,
                "sort$desc" => search.oldest_first = false,
                "skip" => search.skip = value.parse().map_err(|_| "skip must be a number".to_string())?,
                "fields" if value != "_all" => search.only = value.split(',').map(|f| f.trim().to_string()).collect(),
                _ => {
                    if let Some((field, op)) = key.split_once('$') {
                        let op = Op::parse(op).ok_or_else(|| format!("unsupported filter {key}"))?;
                        search.add(field, op, value)?;
                    }
                }
            }
        }
        Ok(search)
    }

    fn add(&mut self, field: &str, op: Op, value: &str) -> Result<(), String> {
        let time = || parse_time(value).ok_or_else(|| format!("bad date in {field}"));
        if TIME_FIELDS.contains(&field) {
            self.time.push((op, time()?));
        } else if MODIFIED_FIELDS.contains(&field) {
            self.modified.push((op, time()?));
        } else {
            self.fields.push((field.to_string(), op, value.to_string()));
        }
        Ok(())
    }

    fn accepts_times(&self, time_ms: i64, modified_ms: i64) -> bool {
        self.time.iter().all(|(op, v)| op.accepts(time_ms.cmp(v))) && self.modified.iter().all(|(op, v)| op.accepts(modified_ms.cmp(v)))
    }

    fn accepts_fields(&self, item: &Value) -> bool {
        self.fields.iter().all(|(field, op, wanted)| match &item[field.as_str()] {
            Value::Null => *op == Op::Ne,
            Value::String(have) => op.accepts(have.as_str().cmp(wanted)),
            have => match (have.as_f64(), wanted.parse::<f64>()) {
                (Some(have), Ok(wanted)) => have.partial_cmp(&wanted).is_some_and(|o| op.accepts(o)),
                _ => op.accepts(have.to_string().as_str().cmp(wanted)),
            },
        })
    }

    /// `items` va de antiguo a reciente.
    fn take<T>(&self, items: &[T], times: impl Fn(&T) -> (i64, i64), to_json: impl Fn(&T) -> Value) -> Vec<Value> {
        let wanted = |x: &&T| {
            let (time_ms, modified_ms) = times(x);
            self.accepts_times(time_ms, modified_ms)
        };
        let pick = |found: &mut dyn Iterator<Item = &T>| {
            found.map(&to_json).filter(|v| self.accepts_fields(v)).skip(self.skip).take(self.limit).collect()
        };
        if self.oldest_first {
            pick(&mut items.iter().filter(wanted))
        } else {
            pick(&mut items.iter().rev().filter(wanted))
        }
    }

    fn project(&self, items: Vec<Value>) -> Vec<Value> {
        if self.only.is_empty() {
            return items;
        }
        let keep = |item: Value| {
            let Value::Object(all) = item else {
                return item;
            };
            Value::Object(all.into_iter().filter(|(k, _)| self.only.contains(k)).collect::<Map<_, _>>())
        };
        items.into_iter().map(keep).collect()
    }
}

/// Segundos o milisegundos: unos clientes mandan lo uno y otros lo otro.
fn as_millis(n: i64) -> i64 {
    if n.abs() < 100_000_000_000 {
        n.saturating_mul(1_000)
    } else {
        n
    }
}

fn parse_time(text: &str) -> Option<i64> {
    let text = text.trim();
    if let Ok(n) = text.parse::<f64>() {
        return Some(as_millis(n as i64));
    }
    // Un «+00:00» sin codificar llega como espacio
    let iso = text.replace(' ', "+");
    DateTime::parse_from_rfc3339(&iso)
        .map(|d| d.timestamp_millis())
        .ok()
        .or_else(|| DateTime::parse_from_str(&iso, "%Y-%m-%dT%H:%M:%S%.f%z").ok().map(|d| d.timestamp_millis()))
        .or_else(|| ["%Y-%m-%dT%H:%M:%S%.f", "%Y-%m-%dT%H:%M"].iter().find_map(|f| NaiveDateTime::parse_from_str(text, f).ok()).map(|d| d.and_utc().timestamp_millis()))
        .or_else(|| NaiveDate::parse_from_str(text, "%Y-%m-%d").ok()?.and_hms_opt(0, 0, 0).map(|d| d.and_utc().timestamp_millis()))
}

fn iso(ms: i64) -> String {
    DateTime::from_timestamp_millis(ms).map(|d| d.to_rfc3339_opts(SecondsFormat::Millis, true)).unwrap_or_default()
}

// --- Datos ----------------------------------------------------------------------------------------------------------

fn entries(data: &SharedServerData, search: &Search) -> Vec<Value> {
    search.take(&shown_readings(data), |r| (r.timestamp_ms, r.timestamp_ms), entry)
}

fn entry(r: &GlucoseReading) -> Value {
    let mut item = reading_to_api_json(r);
    let when = iso(r.timestamp_ms);
    item["identifier"] = json!(r.id);
    item["app"] = json!("Nivela");
    item["mills"] = json!(r.timestamp_ms);
    item["sysTime"] = json!(when);
    item["dateString"] = json!(when);
    item["utcOffset"] = json!(0);
    item["noise"] = json!(1);
    item["srvCreated"] = json!(r.timestamp_ms);
    item["srvModified"] = json!(r.timestamp_ms);
    item["isValid"] = json!(true);
    item
}

fn treatments(data: &SharedServerData, search: &Search) -> Vec<Value> {
    search.take(&data.treatments.guard().current, |s| (s.treatment.timestamp_ms, s.modified_ms), treatment)
}

fn treatment(s: &Stored) -> Value {
    let t = &s.treatment;
    let when = iso(t.timestamp_ms);
    let mut item = json!({
        "_id": t.id,
        "identifier": t.id,
        "app": "Nivela",
        "enteredBy": "Nivela",
        "eventType": t.event_type,
        "created_at": when,
        "sysTime": when,
        "date": t.timestamp_ms,
        "mills": t.timestamp_ms,
        "timestamp": t.timestamp_ms,
        "utcOffset": 0,
        // Nightscout pone null cuando no hay, y hay clientes que cuentan con la clave
        "carbs": t.carbs,
        "insulin": t.insulin,
        "srvCreated": s.modified_ms,
        "srvModified": s.modified_ms,
        "isValid": s.valid
    });
    if let Some(minutes) = t.duration_mins {
        item["duration"] = json!(minutes);
    }
    if let Some(mgdl) = t.glucose_mgdl {
        item["glucose"] = json!(mgdl);
        item["glucoseType"] = json!("Finger");
        item["units"] = json!("mg/dl");
    }
    if let Some(notes) = t.notes.as_deref().filter(|n| !n.trim().is_empty()) {
        item["notes"] = json!(notes);
    }
    item
}

/// Lo nuevo, lo corregido y lo borrado (`isValid: false`) después de `since_ms`, en el orden en que cambió.
fn treatment_changes(data: &SharedServerData, since_ms: i64, limit: usize) -> Value {
    let log = data.treatments.guard();
    let mut changed: Vec<_> = log.current.iter().chain(&log.deleted).filter(|s| s.modified_ms > since_ms).collect();
    changed.sort_by_key(|s| s.modified_ms);
    changed.into_iter().take(limit).map(treatment).collect()
}

fn last_modified(data: &SharedServerData) -> Value {
    let entries = data.readings.guard().last().map_or(0, |r| r.timestamp_ms);
    let treatments = data.treatments.guard().last_modified_ms;
    json!({ "srvDate": Utc::now().timestamp_millis(), "collections": { "devicestatus": 0, "entries": entries, "treatments": treatments } })
}

fn status(data: &SharedServerData) -> Value {
    let (low, high) = (*data.low_limit.guard(), *data.high_limit.guard());
    let now = Utc::now();
    json!({
        "status": "ok",
        "name": "Nivela Embedded",
        "version": env!("CARGO_PKG_VERSION"),
        "serverTime": now.to_rfc3339_opts(SecondsFormat::Millis, true),
        "serverTimeEpoch": now.timestamp_millis(),
        "apiEnabled": true,
        "careportalEnabled": false,
        "settings": {
            "units": "mg/dl",
            "thresholds": { "bgHigh": high, "bgTargetTop": high, "bgTargetBottom": low, "bgLow": low }
        }
    })
}

fn status_v3(with_permissions: bool) -> Value {
    // La versión de Nightscout cuyo formato sigue (la misma que anunciaba Juggluco): hay clientes que la comprueban
    let mut out = json!({ "version": "14.2.6", "apiVersion": "3.0.3-alpha", "srvDate": Utc::now().timestamp_millis() });
    if with_permissions {
        out["apiPermissions"] = json!({ "devicestatus": "r", "entries": "r", "treatments": "r" });
    }
    out
}

fn trend_number(direction: &str) -> u8 {
    match direction {
        "DoubleUp" => 1,
        "SingleUp" => 2,
        "FortyFiveUp" => 3,
        "Flat" => 4,
        "FortyFiveDown" => 5,
        "SingleDown" => 6,
        "DoubleDown" => 7,
        _ => 0,
    }
}

fn trend_arrow(direction: &str) -> &'static str {
    ["-", "⇈", "↑", "↗", "→", "↘", "↓", "⇊"][usize::from(trend_number(direction))]
}

/// Cambio en unos 5 minutos. Si la anterior está más lejos, se reparte como hace Nightscout.
fn change(latest: &GlucoseReading, before: &GlucoseReading) -> (i32, i32, bool) {
    let absolute = latest.sgv_mgdl - before.sgv_mgdl;
    let minutes = (latest.timestamp_ms - before.timestamp_ms) as f64 / 60_000.0;
    let interpolated = minutes > 9.0;
    let mgdl = if interpolated { (f64::from(absolute) / minutes * 5.0).round() as i32 } else { absolute };
    (absolute, mgdl, interpolated)
}

/// Lo que leen las esferas de reloj hechas para Pebble, Garmin o Fitbit.
fn pebble(data: &SharedServerData, params: &Params) -> Result<Value, String> {
    let mmol = params.get("units") == Some("mmol");
    let count = params.limit("count", 1, MAX_COUNT)?;
    let store = shown_readings(data);
    let bgs: Vec<_> = store
        .iter()
        .rev()
        .take(count)
        .enumerate()
        .map(|(i, r)| {
            let sgv = if mmol { format!("{:.1}", mgdl_to_mmol(r.sgv_mgdl)) } else { r.sgv_mgdl.to_string() };
            let mut item = json!({ "sgv": sgv, "trend": trend_number(&r.direction), "direction": r.direction, "datetime": r.timestamp_ms });
            if i == 0 {
                let delta = reading_minutes_before(&store, r).map_or(0, |b| change(r, b).1);
                item["bgdelta"] = if mmol { json!(format!("{:.1}", mgdl_to_mmol(delta))) } else { json!(delta) };
            }
            item
        })
        .collect();
    Ok(json!({ "status": [{ "now": Utc::now().timestamp_millis() }], "bgs": bgs, "cals": [] }))
}

/// `bgnow`, `delta`, `direction` y `buckets`; todas o solo las de `names`, separadas por comas.
fn properties(data: &SharedServerData, names: &str) -> Value {
    let names = percent_decode(names);
    let wants = |name: &str| names.is_empty() || names.split(',').any(|n| n.trim() == name);
    let store = shown_readings(data);
    let mut out = json!({});
    let Some(latest) = store.last() else {
        return out;
    };
    let group = |r: &GlucoseReading| json!({ "mean": r.sgv_mgdl, "last": r.sgv_mgdl, "mills": r.timestamp_ms, "sgvs": [sgv(r)] });
    if wants("bgnow") {
        out["bgnow"] = group(latest);
    }
    if wants("direction") {
        out["direction"] = json!({ "display": null, "value": latest.direction, "label": trend_arrow(&latest.direction) });
    }
    if let Some(before) = reading_minutes_before(&store, latest).filter(|_| wants("delta")) {
        let (absolute, mgdl, interpolated) = change(latest, before);
        out["delta"] = json!({
            "absolute": absolute,
            "elapsedMins": (latest.timestamp_ms - before.timestamp_ms) as f64 / 60_000.0,
            "interpolated": interpolated,
            "mean5MinsAgo": latest.sgv_mgdl - mgdl,
            "times": { "recent": latest.timestamp_ms, "previous": before.timestamp_ms },
            "mgdl": mgdl,
            "scaled": mgdl,
            "display": format!("{mgdl:+}"),
            "previous": group(before)
        });
    }
    if wants("buckets") {
        out["buckets"] = (0..4).map(|i| bucket(&store, latest, i)).collect();
    }
    out
}

fn bucket(store: &[GlucoseReading], latest: &GlucoseReading, index: i64) -> Value {
    let to = latest.timestamp_ms - index * 5 * 60_000 + 150_000;
    let from = to - 5 * 60_000;
    let end = store.partition_point(|r| r.timestamp_ms < to);
    let inside: Vec<_> =
        store[..end].iter().rev().take_while(|r| r.timestamp_ms >= from).filter(|r| r.sensor_id == latest.sensor_id).collect();
    let mut out = json!({ "index": index, "fromMills": from, "toMills": to, "sgvs": inside.iter().map(|r| sgv(r)).collect::<Vec<_>>() });
    match inside.first() {
        Some(last) => {
            out["mean"] = json!(inside.iter().map(|r| f64::from(r.sgv_mgdl)).sum::<f64>() / inside.len() as f64);
            out["last"] = json!(last.sgv_mgdl);
            out["mills"] = json!(last.timestamp_ms);
        }
        None => out["isEmpty"] = json!(true),
    }
    out
}

fn sgv(r: &GlucoseReading) -> Value {
    json!({
        "_id": r.id,
        "mgdl": r.sgv_mgdl,
        "mills": r.timestamp_ms,
        "device": if r.sensor_id.is_empty() { "Nivela" } else { &r.sensor_id },
        "direction": r.direction,
        "type": "sgv",
        "scaled": r.sgv_mgdl
    })
}

#[cfg(test)]
mod tests {
    use std::sync::Arc;

    use super::super::tests::{http_req, pair_node, serve};
    use super::super::upsert_readings_inner;
    use super::*;

    const T: i64 = 1_798_700_000_000;

    fn reading(minutes_ago: i64, mgdl: i32, direction: &str) -> GlucoseReading {
        GlucoseReading {
            id: format!("r{minutes_ago}"),
            sgv_mgdl: mgdl,
            timestamp_ms: T - minutes_ago * 60_000,
            direction: direction.into(),
            delta_mgdl: 1.0,
            sensor_id: "DEMO".into(),
            sensor_type: "cgm".into(),
            node_id: "phone".into(),
            rssi: None,
        }
    }

    fn eaten(id: &str, minutes_ago: i64, carbs: f64) -> DiaryTreatment {
        DiaryTreatment {
            id: id.into(),
            timestamp_ms: T - minutes_ago * 60_000,
            event_type: "Meal Bolus".into(),
            carbs: Some(carbs),
            insulin: None,
            duration_mins: None,
            glucose_mgdl: None,
            notes: Some("Pan".into()),
        }
    }

    fn server() -> (Arc<SharedServerData>, u16) {
        let data = Arc::new(SharedServerData::new());
        upsert_readings_inner(&data, (0..30).map(|m| reading(m, 150 - m as i32, "FortyFiveUp")).collect());
        let port = serve(&data);
        (data, port)
    }

    fn get(port: u16, path: &str) -> Value {
        let (code, body) = http_req(port, "GET", path, Some("clave"), None);
        assert_eq!(code, 200, "{path}: {body}");
        serde_json::from_str(&body).unwrap()
    }

    #[test]
    fn nightscout_clients_can_sign_in_with_the_hashed_key_but_not_manage_the_server() {
        let (_, port) = server();
        let hashed = sha1_hex("clave");
        assert_eq!(hashed, "8927bd748f26a7258a01e318a7e1e7585458a228");
        assert_eq!(http_req(port, "GET", "/api/v1/entries.json", Some(&hashed), None).0, 200);
        assert_eq!(http_req(port, "GET", "/api/v1/entries.json", Some(&sha1_hex("otra")), None).0, 401);
        assert_eq!(http_req(port, "GET", "/api/v1/treatments.json", None, None).0, 401);
        assert_eq!(http_req(port, "GET", "/api/nivela/devices", Some(&hashed), None).0, 401);

        // Con el token de un dispositivo, en la dirección o cambiado por un permiso
        let token = pair_node(port);
        assert_eq!(http_req(port, "GET", &format!("/api/v1/entries.json?token={token}"), None, None).0, 200);
        let (code, body) = http_req(port, "GET", &format!("/api/v2/authorization/request/token={token}"), None, None);
        assert_eq!((code, serde_json::from_str::<Value>(&body).unwrap()["token"].as_str()), (200, Some(token.as_str())));
        assert_eq!(http_req(port, "GET", "/api/v2/authorization/request/mala", None, None).0, 401);
    }

    #[test]
    fn entries_follow_count_and_date_filters() {
        let (_, port) = server();
        let all = get(port, "/api/v1/entries?count=3");
        assert_eq!(all.as_array().unwrap().iter().map(|e| e["sgv"].as_i64().unwrap()).collect::<Vec<_>>(), [150, 149, 148]);
        assert_eq!(all[0]["dateString"], json!(iso(T)));
        assert!(all[0]["dateString"].as_str().unwrap().ends_with('Z'));
        assert_eq!(get(port, "/sgv.json?count=1")[0]["units_hint"], "mgdl");
        assert_eq!(get(port, "/api/v1/entries/current.json").as_array().unwrap().len(), 1);

        let since = T - 2 * 60_000;
        for filter in [
            format!("find[date][$gte]={since}"),
            format!("find%5Bdate%5D%5B%24gte%5D={since}"),
            format!("find[date][$gt]={}", since - 1),
            format!("find[dateString][$gte]={}", iso(since)),
            format!("find[dateString][$gte]={}", iso(since).replace('Z', "+00:00")),
            format!("find[sgv][$gte]=148&find[type]=sgv"),
        ] {
            assert_eq!(get(port, &format!("/api/v1/entries.json?{filter}")).as_array().unwrap().len(), 3, "{filter}");
        }
        // Un filtro que no se entiende se rechaza: callarlo daría datos de más sin avisar
        for bad in ["find[date][$gte]=ayer", "find[sgv][$regex]=1", "count=muchas"] {
            assert_eq!(http_req(port, "GET", &format!("/api/v1/entries.json?{bad}"), Some("clave"), None).0, 400, "{bad}");
        }
    }

    #[test]
    fn treatments_come_from_the_diary_and_report_changes_and_deletions() {
        let (data, port) = server();
        let set = |list: Vec<DiaryTreatment>, now| data.treatments.guard().replace(list, now);
        set(vec![eaten("b", 5, 30.0), eaten("a", 90, 45.0)], T);
        let list = get(port, "/api/v1/treatments.json");
        assert_eq!(list.as_array().unwrap().iter().map(|t| t["_id"].as_str().unwrap()).collect::<Vec<_>>(), ["b", "a"]);
        assert_eq!((&list[0]["carbs"], &list[0]["insulin"], &list[0]["notes"]), (&json!(30.0), &Value::Null, &json!("Pan")));
        assert_eq!(get(port, "/api/v1/treatments?find[eventType]=Meal+Bolus&find[carbs][$gt]=40").as_array().unwrap().len(), 1);

        let changes = |since: i64| get(port, &format!("/api/v3/treatments/history/{since}"))["result"].as_array().unwrap().clone();
        let last = |list: &[Value]| list.last().unwrap()["srvModified"].as_i64().unwrap();
        let first = changes(0);
        assert_eq!(first.len(), 2);
        // Por partes no se pierde ninguno, aunque llegaran juntos
        let one = get(port, "/api/v3/treatments/history/1?limit=1")["result"].as_array().unwrap().clone();
        assert_eq!(changes(last(&one)).len(), 1);
        // Repetir lo mismo no es un cambio; registrar tarde, corregir y borrar sí
        set(vec![eaten("a", 90, 45.0), eaten("b", 5, 30.0)], T + 1_000);
        assert!(changes(last(&first)).is_empty());
        set(vec![eaten("a", 90, 50.0), eaten("c", 600, 10.0)], T + 2_000);
        let after = changes(last(&first));
        let mut seen: Vec<_> = after.iter().map(|t| (t["_id"].as_str().unwrap(), t["isValid"].as_bool().unwrap())).collect();
        seen.sort();
        assert_eq!(seen, [("a", true), ("b", false), ("c", true)]);
        assert_eq!(get(port, "/api/v1/treatments").as_array().unwrap().len(), 2);
        assert_eq!(get(port, "/api/v3/lastModified")["result"]["collections"]["treatments"], json!(last(&after)));
        // Deshacer un borrado lo devuelve una sola vez
        set(vec![eaten("a", 90, 50.0), eaten("b", 5, 30.0), eaten("c", 600, 10.0)], T + 3_000);
        assert_eq!(changes(last(&after)).iter().map(|t| t["isValid"].clone()).collect::<Vec<_>>(), [json!(true)]);
    }

    #[test]
    fn watch_faces_and_api_v3_get_their_formats() {
        let (_, port) = server();
        let face = get(port, "/pebble?count=2");
        assert_eq!((&face["bgs"][0]["sgv"], &face["bgs"][0]["trend"], &face["bgs"][0]["bgdelta"]), (&json!("150"), &json!(3), &json!(5)));
        assert_eq!(face["bgs"].as_array().unwrap().len(), 2);
        assert_eq!(get(port, "/pebble?units=mmol")["bgs"][0]["sgv"], "8.3");

        let now = get(port, "/api/v2/properties");
        assert_eq!((&now["bgnow"]["last"], &now["delta"]["display"]), (&json!(150), &json!("+5")));
        assert_eq!(now["buckets"].as_array().unwrap().len(), 4);
        let some = get(port, "/api/v2/properties/bgnow,delta");
        assert!(some.get("buckets").is_none() && some.get("delta").is_some());

        let v3 = get(port, "/api/v3/entries?sort$desc=date&limit=2&fields=sgv,date");
        assert_eq!(v3["result"], json!([{ "sgv": 150, "date": T }, { "sgv": 149, "date": T - 60_000 }]));
        let oldest = get(port, &format!("/api/v3/entries.json?sort=date&limit=1&date$gte={}", T - 5 * 60_000));
        assert_eq!(oldest["result"][0]["sgv"], 145);
        assert_eq!(get(port, "/api/v3/status")["result"]["apiPermissions"]["entries"], "r");
        assert_eq!(get(port, "/status.json")["settings"]["thresholds"]["bgHigh"], 180);
        assert_eq!(get(port, "/api/v3/devicestatus/history/1"), json!({ "status": 200, "result": [] }));
        // Solo lectura
        assert_eq!(http_req(port, "POST", "/api/v1/entries.json", Some("clave"), Some("[]")).0, 404);
    }

    #[test]
    fn an_empty_server_answers_without_failing() {
        let data = Arc::new(SharedServerData::new());
        let port = serve(&data);
        for path in ["/sgv.json", "/api/v1/entries/current", "/api/v1/treatments", "/api/v1/devicestatus.json"] {
            assert_eq!(get(port, path), json!([]), "{path}");
        }
        assert_eq!(get(port, "/api/v2/properties"), json!({}));
        assert_eq!(get(port, "/pebble")["bgs"], json!([]));
    }

    #[test]
    fn dates_are_read_in_every_form_clients_send() {
        for text in ["1798700000000", "1798700000", "2026-12-31T06:53:20.000Z", "2026-12-31T06:53:20", "2026-12-31T00:53:20-06:00", "2026-12-31T00:53:20-0600"] {
            assert_eq!(parse_time(text), Some(T), "{text}");
        }
        assert_eq!(parse_time("2026-12-31").map(iso).as_deref(), Some("2026-12-31T00:00:00.000Z"));
        assert_eq!(parse_time("ayer"), None);
    }
}
