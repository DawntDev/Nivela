//! Rutas de Nightscout del servidor embebido, solo para leer: las apps que ya hablan con Nightscout pueden usar el
//! teléfono como fuente. Las respuestas salen de `core/glucose/src/nightscout.rs`, las mismas del servidor de casa; aquí
//! están los datos de este teléfono y quién puede leerlos.

use std::collections::{HashMap, HashSet};

use chrono::Utc;
use nivela_glucose::nightscout::{self, Ask, Entry, Source, Treatment};
use serde_json::Value;
use sha1::{Digest, Sha1};

use super::{check_read_auth, global_server, reading_to_api_json, shown_readings, Guard, SharedServerData};
use crate::model::GlucoseReading;

const MAX_TREATMENTS: usize = 5_000;
/// Borrados que se recuerdan para contárselos a quien sincroniza por cambios.
const MAX_DELETED: usize = 500;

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

/// Lo de [`DiaryTreatment`], con el formato compartido.
fn treatment(t: &DiaryTreatment, modified_ms: i64, valid: bool) -> Treatment {
    Treatment {
        id: t.id.clone(),
        time_ms: t.timestamp_ms,
        event_type: t.event_type.clone(),
        carbs: t.carbs,
        insulin: t.insulin,
        duration_mins: t.duration_mins,
        glucose_mgdl: t.glucose_mgdl,
        notes: t.notes.clone(),
        entered_by: "Nivela".into(),
        modified_ms,
        valid,
    }
}

fn entry(r: &GlucoseReading) -> Entry {
    let Value::Object(extra) = reading_to_api_json(r) else { unreachable!("a reading is an object") };
    Entry { id: r.id.clone(), time_ms: r.timestamp_ms, mgdl: r.sgv_mgdl, direction: r.direction.clone(), sensor: r.sensor_id.clone(), extra }
}

impl Source for SharedServerData {
    fn entries(&self, ask: Ask) -> Result<Vec<Entry>, String> {
        Ok(ask.pick(&shown_readings(self), |r| r.timestamp_ms).map(entry).collect())
    }

    fn treatments(&self, ask: Ask) -> Result<Vec<Treatment>, String> {
        let log = self.treatments.guard();
        let found = ask.pick(&log.current, |s| s.treatment.timestamp_ms).map(|s| treatment(&s.treatment, s.modified_ms, s.valid)).collect();
        Ok(found)
    }

    fn treatment_changes(&self, since_ms: i64, most: usize) -> Result<Vec<Treatment>, String> {
        let log = self.treatments.guard();
        let mut changed: Vec<_> = log.current.iter().chain(&log.deleted).filter(|s| s.modified_ms > since_ms).collect();
        changed.sort_by_key(|s| s.modified_ms);
        Ok(changed.into_iter().take(most).map(|s| treatment(&s.treatment, s.modified_ms, s.valid)).collect())
    }

    fn treatments_modified_ms(&self) -> Result<i64, String> {
        Ok(self.treatments.guard().last_modified_ms)
    }

    fn limits(&self) -> (i32, i32) {
        (*self.low_limit.guard(), *self.high_limit.guard())
    }

    fn about(&self) -> (&str, &str) {
        ("Nivela Embedded", env!("CARGO_PKG_VERSION"))
    }
}

/// Una lectura para exportar: milisegundos desde 1970 y mg/dL.
#[derive(Debug, Clone, Copy, PartialEq, uniffi::Record)]
pub struct ExportReading {
    pub time_ms: i64,
    pub mgdl: f64,
}

/// Lecturas y diario en un archivo JSON con el formato de Nightscout. Las lecturas van de antigua a reciente.
#[uniffi::export]
pub fn nightscout_export(readings: Vec<ExportReading>, treatments: Vec<DiaryTreatment>, now_ms: i64) -> String {
    let entries: Vec<_> = readings.iter().map(|r| Entry { time_ms: r.time_ms, mgdl: r.mgdl.round() as i32, ..Entry::default() }).collect();
    let treatments: Vec<_> = treatments.iter().map(|t| treatment(t, t.timestamp_ms, true)).collect();
    nightscout::export(&entries, &treatments, now_ms)
}

/// Responde a una ruta de Nightscout. `None` si no es una de las suyas.
pub(super) fn handle(data: &SharedServerData, path: &str, query: &str, credential: &str) -> Option<(u16, Value)> {
    let now_ms = Utc::now().timestamp_millis();
    if let Some(asked) = nightscout::authorization_request(path) {
        return Some(if can_read(data, &asked) { (200, nightscout::authorization(&asked, now_ms)) } else { nightscout::unauthorized() });
    }
    nightscout::is_route(path)
        .then(|| if can_read(data, credential) { nightscout::respond(data, path, query, now_ms) } else { nightscout::unauthorized() })
}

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

#[cfg(test)]
mod tests {
    use std::sync::Arc;

    use serde_json::json;

    use super::super::tests::{http_req, pair_node, serve};
    use super::super::upsert_readings_inner;
    use super::*;
    use nivela_glucose::nightscout::iso;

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
}
