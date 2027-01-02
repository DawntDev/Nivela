// SPDX-License-Identifier: GPL-3.0-or-later
//! Las respuestas con el formato de Nightscout: las mismas en el servidor de casa y en el del teléfono, y el archivo que
//! exporta la app. Cada servidor pone los datos ([`Source`]) y decide quién puede leer.
//!
//! No es un Nightscout completo: no avisa por websocket, no guarda perfiles y la API v3 es solo para leer.

use std::cmp::Ordering;

use chrono::{DateTime, NaiveDate, NaiveDateTime, SecondsFormat};
use serde_json::{json, Map, Value};

const MAX_COUNT: usize = 5_000;
const V3_MAX_LIMIT: usize = 1_000;
/// Lo más que se lee de una vez para buscar por algo que no sea la fecha.
const MAX_READ: usize = 50_000;
const TOKEN_SECS: i64 = 8 * 3_600;
/// Lo que necesitan el cambio y los grupos de 5 minutos, contado hacia atrás desde la última lectura.
const RECENT_MS: i64 = 30 * 60_000;
/// Campos que dicen cuándo ocurrió algo. Para filtrar todos valen lo mismo: la hora del registro.
const TIME_FIELDS: [&str; 6] = ["date", "mills", "dateString", "created_at", "timestamp", "sysTime"];
/// Campos que dicen cuándo cambió en el servidor.
const MODIFIED_FIELDS: [&str; 2] = ["srvModified", "srvCreated"];

/// Una lectura, con el valor que se enseña.
#[derive(Clone, Debug, Default)]
pub struct Entry {
    pub id: String,
    pub time_ms: i64,
    pub mgdl: i32,
    /// Flecha con el nombre de Nightscout: `Flat`, `SingleUp`…
    pub direction: String,
    pub sensor: String,
    /// Lo demás que el servidor quiera contar de ella. Si repite un campo de Nightscout, manda el de Nightscout.
    pub extra: Map<String, Value>,
}

/// Algo que la persona registró.
#[derive(Clone, Debug, PartialEq)]
pub struct Treatment {
    pub id: String,
    pub time_ms: i64,
    pub event_type: String,
    pub carbs: Option<f64>,
    pub insulin: Option<f64>,
    pub duration_mins: Option<i32>,
    pub glucose_mgdl: Option<f64>,
    pub notes: Option<String>,
    pub entered_by: String,
    pub modified_ms: i64,
    /// `false` si se borró.
    pub valid: bool,
}

/// Qué leer: las `most` primeras entre dos horas, las dos incluidas, empezando por las antiguas o por las recientes.
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub struct Ask {
    pub from_ms: i64,
    pub to_ms: i64,
    pub oldest_first: bool,
    pub most: usize,
}

impl Ask {
    /// Lo que se pide de una lista que va de antigua a reciente.
    pub fn pick<'a, T>(&self, items: &'a [T], time: impl Fn(&T) -> i64 + 'a) -> Box<dyn Iterator<Item = &'a T> + 'a> {
        let first = items.partition_point(|x| time(x) < self.from_ms);
        let end = items.partition_point(|x| time(x) <= self.to_ms).max(first);
        let inside = items[first..end].iter();
        if self.oldest_first {
            Box::new(inside.take(self.most))
        } else {
            Box::new(inside.rev().take(self.most))
        }
    }
}

/// Los datos de un servidor. Un error es un fallo al leerlos.
pub trait Source {
    fn entries(&self, ask: Ask) -> Result<Vec<Entry>, String>;
    fn treatments(&self, ask: Ask) -> Result<Vec<Treatment>, String>;
    /// Lo nuevo, lo corregido y lo borrado después de `since_ms`, en el orden en que cambió.
    fn treatment_changes(&self, since_ms: i64, most: usize) -> Result<Vec<Treatment>, String>;
    /// Cuándo cambió el diario por última vez; 0 si está vacío.
    fn treatments_modified_ms(&self) -> Result<i64, String>;
    /// Límites de baja y alta, en mg/dL.
    fn limits(&self) -> (i32, i32);
    /// Nombre y versión del servidor.
    fn about(&self) -> (&str, &str);
}

enum Problem {
    /// Lo que se pidió no se entiende.
    Asked(String),
    /// No se pudieron leer los datos.
    Read(String),
}

impl From<String> for Problem {
    fn from(error: String) -> Self {
        Self::Asked(error)
    }
}

/// Si `path` es una de estas rutas. Con o sin `.json` al final.
pub fn is_route(path: &str) -> bool {
    let route = plain(path);
    matches!(
        route,
        "/status" | "/sgv" | "/pebble" | "/api/v1/status" | "/api/v1/entries" | "/api/v1/entries/sgv" | "/api/v1/entries/current"
            | "/api/v1/treatments" | "/api/v1/devicestatus" | "/api/v2/properties" | "/api/v3/version" | "/api/v3/status"
            | "/api/v3/lastModified" | "/api/v3/entries" | "/api/v3/treatments" | "/api/v3/devicestatus"
    ) || ["/api/v2/properties/", "/api/v3/treatments/history/", "/api/v3/devicestatus/history/"].iter().any(|p| route.starts_with(p))
}

fn plain(path: &str) -> &str {
    let path = path.trim_end_matches('/');
    path.strip_suffix(".json").unwrap_or(path)
}

/// Código HTTP y respuesta de una ruta de [`is_route`]. Quién puede leer se comprueba antes.
pub fn respond(source: &impl Source, path: &str, query: &str, now_ms: i64) -> (u16, Value) {
    match answer(source, plain(path), &Params::parse(query), now_ms) {
        Ok(found) => found,
        Err(Problem::Asked(error)) => (400, json!({ "status": 400, "message": error })),
        Err(Problem::Read(error)) => (500, json!({ "status": 500, "message": error })),
    }
}

fn answer(source: &impl Source, route: &str, params: &Params, now_ms: i64) -> Result<(u16, Value), Problem> {
    let v3 = |result: Value| (200, json!({ "status": 200, "result": result }));
    if let Some(since) = route.strip_prefix("/api/v3/treatments/history/") {
        let since = since.parse::<i64>().map_err(|_| "lastModified must be a number".to_string())?;
        let most = params.limit("limit", V3_MAX_LIMIT, V3_MAX_LIMIT)?;
        let changes = source.treatment_changes(as_millis(since), most).map_err(Problem::Read)?;
        return Ok(v3(changes.iter().map(treatment).collect()));
    }
    if let Some(names) = route.strip_prefix("/api/v2/properties") {
        return Ok((200, properties(source, names.trim_start_matches('/'))?));
    }
    Ok(match route {
        "/status" | "/api/v1/status" => (200, status(source, now_ms)),
        "/sgv" | "/api/v1/entries" | "/api/v1/entries/sgv" => {
            let mut items = entries(source, &Search::v1(params, 288)?)?;
            if let (true, Some(first)) = (route == "/sgv", items.first_mut()) {
                first["units_hint"] = json!("mgdl");
            }
            (200, Value::Array(items))
        }
        "/api/v1/entries/current" => (200, Value::Array(entries(source, &Search::latest())?)),
        "/api/v1/treatments" => (200, Value::Array(treatments(source, &Search::v1(params, 200)?)?)),
        "/api/v1/devicestatus" => (200, json!([])),
        "/pebble" => (200, pebble(source, params, now_ms)?),
        "/api/v3/version" | "/api/v3/status" => v3(status_v3(route.ends_with("/status"), now_ms)),
        "/api/v3/lastModified" => v3(last_modified(source, now_ms)?),
        "/api/v3/entries" => {
            let search = Search::v3(params)?;
            v3(Value::Array(search.project(entries(source, &search)?)))
        }
        "/api/v3/treatments" => {
            let search = Search::v3(params)?;
            v3(Value::Array(search.project(treatments(source, &search)?)))
        }
        _ => v3(json!([])), // devicestatus: estos servidores no lo tienen
    })
}

/// Si la consulta acota las fechas.
pub fn has_dates(query: &str) -> bool {
    Params::parse(query).0.iter().any(|(key, _)| TIME_FIELDS.iter().any(|f| key.starts_with(&format!("find[{f}]"))))
}

// --- Permisos -------------------------------------------------------------------------------------------------------

/// La clave de `/api/v2/authorization/request/…`, que se cambia por un permiso temporal. `None` si no es esa ruta.
pub fn authorization_request(path: &str) -> Option<String> {
    let asked = decode(plain(path).strip_prefix("/api/v2/authorization/request/")?);
    Some(asked.strip_prefix("token=").map(str::to_string).unwrap_or(asked))
}

/// El permiso es la propia clave, que ya se acepta como `Bearer`.
pub fn authorization(credential: &str, now_ms: i64) -> Value {
    let now = now_ms / 1_000;
    json!({ "token": credential, "sub": "nivela", "permissionGroups": [["*:*:read"]], "iat": now, "exp": now + TOKEN_SECS })
}

pub fn unauthorized() -> (u16, Value) {
    (401, json!({ "status": 401, "message": "Unauthorized", "error": "unauthorized" }))
}

// --- Consultas ------------------------------------------------------------------------------------------------------

/// `%41` y lo demás. Lo que no se entiende se deja como vino.
fn decode(text: &str) -> String {
    let bytes = text.as_bytes();
    let mut out = Vec::with_capacity(bytes.len());
    let mut i = 0;
    while i < bytes.len() {
        // Por bytes: cortar el &str en medio de un carácter no ASCII haría panic
        let hex = |at: usize| bytes.get(at).and_then(|b| char::from(*b).to_digit(16));
        match (bytes[i], hex(i + 1), hex(i + 2)) {
            (b'%', Some(hi), Some(lo)) => {
                out.push((hi * 16 + lo) as u8);
                i += 3;
            }
            (byte, ..) => {
                out.push(byte);
                i += 1;
            }
        }
    }
    String::from_utf8_lossy(&out).into_owned()
}

/// Lo que se pide en la dirección, ya descodificado.
struct Params(Vec<(String, String)>);

impl Params {
    fn parse(query: &str) -> Self {
        let decode = |s: &str| decode(&s.replace('+', " "));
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

    /// Qué hay que leer para responder. Lo que no sean fechas se filtra después, así que hay que leer de más.
    /// `dated` es si la hora de modificación es la misma del registro.
    fn ask(&self, dated: bool) -> Ask {
        let mut ask = Ask { from_ms: 0, to_ms: i64::MAX, oldest_first: self.oldest_first, most: self.skip.saturating_add(self.limit).min(MAX_READ) };
        let modified = if dated { self.modified.as_slice() } else { &[] };
        for (op, v) in self.time.iter().chain(modified) {
            match op {
                Op::Eq => (ask.from_ms, ask.to_ms) = (ask.from_ms.max(*v), ask.to_ms.min(*v)),
                Op::Gt => ask.from_ms = ask.from_ms.max(v.saturating_add(1)),
                Op::Gte => ask.from_ms = ask.from_ms.max(*v),
                Op::Lt => ask.to_ms = ask.to_ms.min(v.saturating_sub(1)),
                Op::Lte => ask.to_ms = ask.to_ms.min(*v),
                Op::Ne => ask.most = MAX_READ,
            }
        }
        let all_are = |(field, op, wanted): &(String, Op, String)| dated && field == "type" && *op == Op::Eq && wanted == "sgv";
        if !self.fields.iter().all(all_are) || (!dated && !self.modified.is_empty()) {
            ask.most = MAX_READ;
        }
        ask
    }

    /// `items` ya viene en el orden pedido.
    fn take<T>(&self, items: Vec<T>, times: impl Fn(&T) -> (i64, i64), to_json: impl Fn(&T) -> Value) -> Vec<Value> {
        let in_time = items.iter().filter(|x| {
            let (time_ms, modified_ms) = times(x);
            self.accepts_times(time_ms, modified_ms)
        });
        in_time.map(to_json).filter(|v| self.accepts_fields(v)).skip(self.skip).take(self.limit).collect()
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

/// Una fecha como la mandan los clientes: número o ISO 8601.
pub fn parse_time(text: &str) -> Option<i64> {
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

pub fn iso(ms: i64) -> String {
    DateTime::from_timestamp_millis(ms).map(|d| d.to_rfc3339_opts(SecondsFormat::Millis, true)).unwrap_or_default()
}

// --- Datos ----------------------------------------------------------------------------------------------------------

fn entries(source: &impl Source, search: &Search) -> Result<Vec<Value>, Problem> {
    let found = source.entries(search.ask(true)).map_err(Problem::Read)?;
    Ok(search.take(found, |e| (e.time_ms, e.time_ms), entry))
}

fn entry(e: &Entry) -> Value {
    let mut item = exported_entry(e);
    item["_id"] = json!(e.id);
    item["identifier"] = json!(e.id);
    item["srvCreated"] = json!(e.time_ms);
    item["srvModified"] = json!(e.time_ms);
    item["isValid"] = json!(true);
    item
}

fn exported_entry(e: &Entry) -> Value {
    let when = iso(e.time_ms);
    let mut item = e.extra.clone();
    item.extend([
        ("type".into(), json!("sgv")),
        ("sgv".into(), json!(e.mgdl)),
        ("date".into(), json!(e.time_ms)),
        ("mills".into(), json!(e.time_ms)),
        ("dateString".into(), json!(when)),
        ("sysTime".into(), json!(when)),
        ("utcOffset".into(), json!(0)),
        ("noise".into(), json!(1)),
        ("app".into(), json!("Nivela")),
    ]);
    if !e.direction.is_empty() {
        item.insert("direction".into(), json!(e.direction));
    }
    item.entry("device").or_insert_with(|| json!(device(e)));
    Value::Object(item)
}

fn device(e: &Entry) -> &str {
    if e.sensor.is_empty() { "Nivela" } else { &e.sensor }
}

fn treatments(source: &impl Source, search: &Search) -> Result<Vec<Value>, Problem> {
    let found = source.treatments(search.ask(false)).map_err(Problem::Read)?;
    Ok(search.take(found, |t| (t.time_ms, t.modified_ms), treatment))
}

fn treatment(t: &Treatment) -> Value {
    let mut item = exported_treatment(t);
    item["_id"] = json!(t.id);
    item["srvCreated"] = json!(t.modified_ms);
    item["srvModified"] = json!(t.modified_ms);
    item["isValid"] = json!(t.valid);
    item
}

fn exported_treatment(t: &Treatment) -> Value {
    let when = iso(t.time_ms);
    let mut item = json!({
        "identifier": t.id,
        "app": "Nivela",
        "enteredBy": t.entered_by,
        "eventType": t.event_type,
        "created_at": when,
        "sysTime": when,
        "date": t.time_ms,
        "mills": t.time_ms,
        "timestamp": t.time_ms,
        "utcOffset": 0,
        // Nightscout pone null cuando no hay, y hay clientes que cuentan con la clave
        "carbs": t.carbs,
        "insulin": t.insulin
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

/// Un archivo con las mismas listas que aceptan `POST /api/v1/entries` y `POST /api/v1/treatments`. Sin `_id`, que
/// Nightscout pone el suyo.
pub fn export(entries: &[Entry], treatments: &[Treatment], now_ms: i64) -> String {
    json!({
        "generatedAt": iso(now_ms),
        "entries": entries.iter().map(exported_entry).collect::<Vec<_>>(),
        "treatments": treatments.iter().map(exported_treatment).collect::<Vec<_>>()
    })
    .to_string()
}

fn last_modified(source: &impl Source, now_ms: i64) -> Result<Value, Problem> {
    let entries = latest(source, 1)?.first().map_or(0, |e| e.time_ms);
    let treatments = source.treatments_modified_ms().map_err(Problem::Read)?;
    Ok(json!({ "srvDate": now_ms, "collections": { "devicestatus": 0, "entries": entries, "treatments": treatments } }))
}

fn status(source: &impl Source, now_ms: i64) -> Value {
    let (low, high) = source.limits();
    let (name, version) = source.about();
    json!({
        "status": "ok",
        "name": name,
        "version": version,
        "serverTime": iso(now_ms),
        "serverTimeEpoch": now_ms,
        "apiEnabled": true,
        "careportalEnabled": false,
        "settings": {
            "units": "mg/dl",
            "thresholds": { "bgHigh": high, "bgTargetTop": high, "bgTargetBottom": low, "bgLow": low }
        }
    })
}

fn status_v3(with_permissions: bool, now_ms: i64) -> Value {
    // La versión de Nightscout cuyo formato sigue (la misma que anunciaba Juggluco): hay clientes que la comprueban
    let mut out = json!({ "version": "14.2.6", "apiVersion": "3.0.3-alpha", "srvDate": now_ms });
    if with_permissions {
        out["apiPermissions"] = json!({ "devicestatus": "r", "entries": "r", "treatments": "r" });
    }
    out
}

fn latest(source: &impl Source, most: usize) -> Result<Vec<Entry>, Problem> {
    source.entries(Ask { from_ms: 0, to_ms: i64::MAX, oldest_first: false, most }).map_err(Problem::Read)
}

/// Lo de la última media hora hasta `last`, de antigua a reciente.
fn until(source: &impl Source, last: &Entry) -> Result<Vec<Entry>, Problem> {
    source.entries(Ask { from_ms: last.time_ms - RECENT_MS, to_ms: last.time_ms, oldest_first: true, most: MAX_COUNT }).map_err(Problem::Read)
}

/// De una lista de antigua a reciente, la del mismo sensor más cercana a 5 minutos antes de `r`: entre 3 y 15.
pub fn minutes_before<'a, T>(items: &'a [T], r: &T, time: impl Fn(&T) -> i64, sensor: impl Fn(&T) -> &str) -> Option<&'a T> {
    let minutes = |x: &T| (time(r) - time(x)) as f64 / 60_000.0;
    let end = items.partition_point(|x| time(x) <= time(r) - 3 * 60_000);
    items[..end]
        .iter()
        .rev()
        .take_while(|x| minutes(x) <= 15.0)
        .filter(|x| sensor(x) == sensor(r))
        .min_by(|a, b| (minutes(a) - 5.0).abs().total_cmp(&(minutes(b) - 5.0).abs()))
}

fn before<'a>(items: &'a [Entry], r: &Entry) -> Option<&'a Entry> {
    minutes_before(items, r, |e| e.time_ms, |e| &e.sensor)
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
fn change(latest: &Entry, before: &Entry) -> (i32, i32, bool) {
    let absolute = latest.mgdl - before.mgdl;
    let minutes = (latest.time_ms - before.time_ms) as f64 / 60_000.0;
    let interpolated = minutes > 9.0;
    let mgdl = if interpolated { (f64::from(absolute) / minutes * 5.0).round() as i32 } else { absolute };
    (absolute, mgdl, interpolated)
}

fn mmol(mgdl: i32) -> String {
    format!("{:.1}", f64::from(mgdl) / 18.0182)
}

/// Lo que leen las esferas de reloj hechas para Pebble, Garmin o Fitbit.
fn pebble(source: &impl Source, params: &Params, now_ms: i64) -> Result<Value, Problem> {
    let in_mmol = params.get("units") == Some("mmol");
    let found = latest(source, params.limit("count", 1, MAX_COUNT)?)?;
    let delta = match found.first() {
        Some(last) => before(&until(source, last)?, last).map_or(0, |b| change(last, b).1),
        None => 0,
    };
    let bgs: Vec<_> = found
        .iter()
        .enumerate()
        .map(|(i, e)| {
            let sgv = if in_mmol { mmol(e.mgdl) } else { e.mgdl.to_string() };
            let mut item = json!({ "sgv": sgv, "trend": trend_number(&e.direction), "direction": e.direction, "datetime": e.time_ms });
            if i == 0 {
                item["bgdelta"] = if in_mmol { json!(mmol(delta)) } else { json!(delta) };
            }
            item
        })
        .collect();
    Ok(json!({ "status": [{ "now": now_ms }], "bgs": bgs, "cals": [] }))
}

/// `bgnow`, `delta`, `direction` y `buckets`; todas o solo las de `names`, separadas por comas.
fn properties(source: &impl Source, names: &str) -> Result<Value, Problem> {
    let names = decode(names);
    let wants = |name: &str| names.is_empty() || names.split(',').any(|n| n.trim() == name);
    let mut out = json!({});
    let Some(last) = latest(source, 1)?.pop() else {
        return Ok(out);
    };
    let recent = until(source, &last)?;
    let group = |e: &Entry| json!({ "mean": e.mgdl, "last": e.mgdl, "mills": e.time_ms, "sgvs": [sgv(e)] });
    if wants("bgnow") {
        out["bgnow"] = group(&last);
    }
    if wants("direction") {
        out["direction"] = json!({ "display": null, "value": last.direction, "label": trend_arrow(&last.direction) });
    }
    if let Some(before) = before(&recent, &last).filter(|_| wants("delta")) {
        let (absolute, mgdl, interpolated) = change(&last, before);
        out["delta"] = json!({
            "absolute": absolute,
            "elapsedMins": (last.time_ms - before.time_ms) as f64 / 60_000.0,
            "interpolated": interpolated,
            "mean5MinsAgo": last.mgdl - mgdl,
            "times": { "recent": last.time_ms, "previous": before.time_ms },
            "mgdl": mgdl,
            "scaled": mgdl,
            "display": format!("{mgdl:+}"),
            "previous": group(before)
        });
    }
    if wants("buckets") {
        out["buckets"] = (0..4).map(|i| bucket(&recent, &last, i)).collect();
    }
    Ok(out)
}

fn bucket(recent: &[Entry], last: &Entry, index: i64) -> Value {
    let to = last.time_ms - index * 5 * 60_000 + 150_000;
    let from = to - 5 * 60_000;
    let inside: Vec<_> = recent.iter().rev().filter(|e| (from..to).contains(&e.time_ms) && e.sensor == last.sensor).collect();
    let mut out = json!({ "index": index, "fromMills": from, "toMills": to, "sgvs": inside.iter().map(|e| sgv(e)).collect::<Vec<_>>() });
    match inside.first() {
        Some(newest) => {
            out["mean"] = json!(inside.iter().map(|e| f64::from(e.mgdl)).sum::<f64>() / inside.len() as f64);
            out["last"] = json!(newest.mgdl);
            out["mills"] = json!(newest.time_ms);
        }
        None => out["isEmpty"] = json!(true),
    }
    out
}

fn sgv(e: &Entry) -> Value {
    json!({
        "_id": e.id,
        "mgdl": e.mgdl,
        "mills": e.time_ms,
        "device": device(e),
        "direction": e.direction,
        "type": "sgv",
        "scaled": e.mgdl
    })
}

#[cfg(test)]
mod tests;
