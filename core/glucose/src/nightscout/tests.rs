use super::*;

const T: i64 = 1_798_700_000_000;

#[derive(Default)]
struct Store {
    entries: Vec<Entry>,
    treatments: Vec<Treatment>,
}

impl Source for Store {
    fn entries(&self, ask: Ask) -> Result<Vec<Entry>, String> {
        Ok(ask.pick(&self.entries, |e| e.time_ms).cloned().collect())
    }
    fn treatments(&self, ask: Ask) -> Result<Vec<Treatment>, String> {
        Ok(ask.pick(&self.treatments, |t| t.time_ms).cloned().collect())
    }
    fn treatment_changes(&self, _: i64, _: usize) -> Result<Vec<Treatment>, String> {
        Err("disk".into())
    }
    fn treatments_modified_ms(&self) -> Result<i64, String> {
        Ok(0)
    }
    fn limits(&self) -> (i32, i32) {
        (70, 180)
    }
    fn about(&self) -> (&str, &str) {
        ("Test", "1")
    }
}

fn store() -> Store {
    let entry = |m: i64| Entry { id: format!("r{m}"), time_ms: T - m * 60_000, mgdl: 150 - m as i32, direction: "Flat".into(), sensor: "DEMO".into(), ..Entry::default() };
    let eaten = |id: &str, m: i64, carbs: f64| Treatment {
        id: id.into(), time_ms: T - m * 60_000, event_type: "Meal Bolus".into(), carbs: Some(carbs), insulin: None, duration_mins: None,
        glucose_mgdl: None, notes: None, entered_by: "Nivela".into(), modified_ms: T, valid: true,
    };
    Store { entries: (0..60).rev().map(entry).collect(), treatments: vec![eaten("a", 90, 45.0), eaten("b", 5, 30.0)] }
}

fn sgvs(query: &str) -> Vec<i64> {
    let (code, found) = respond(&store(), "/api/v1/entries.json", query, T);
    assert_eq!(code, 200, "{query}: {found}");
    found.as_array().unwrap().iter().map(|e| e["sgv"].as_i64().unwrap()).collect()
}

#[test]
fn only_what_is_needed_is_read() {
    let ask = |query: &str| Search::v1(&Params::parse(query), 288).ok().unwrap().ask(true);
    let all = Ask { from_ms: 0, to_ms: i64::MAX, oldest_first: false, most: 288 };
    assert_eq!(ask(""), all);
    assert_eq!(ask("find[type]=sgv&count=3"), Ask { most: 3, ..all });
    assert_eq!(ask("find[date][$gt]=1798700000000&find[date][$lte]=1798700060000"), Ask { from_ms: T + 1, to_ms: T + 60_000, ..all });
    // Por el valor hay que mirar más lecturas de las que se devuelven
    assert_eq!(ask("find[sgv][$gte]=148&count=3").most, MAX_READ);
    assert_eq!(ask("find[date][$ne]=1798700000000&count=3").most, MAX_READ);
}

#[test]
fn filters_by_value_look_past_the_first_ones() {
    assert_eq!(sgvs("find[sgv][$lte]=100&count=2"), [100, 99]);
    assert_eq!(sgvs("find[date][$lt]=1798699940000&count=2"), [148, 147]);
    assert_eq!(sgvs("find[date]=1798700000000"), [150]);
    assert!(sgvs("find[date][$gt]=1798700000000").is_empty());
    // Al revés: más allá del final no es un fallo
    assert!(sgvs("find[date][$gte]=1798700000000&find[date][$lt]=1798690000000").is_empty());
}

#[test]
fn a_failed_read_is_not_an_empty_answer() {
    assert_eq!(respond(&store(), "/api/v3/treatments/history/1", "", T).0, 500);
    assert_eq!(respond(&store(), "/api/v3/treatments/history/ayer", "", T).0, 400);
}

#[test]
fn the_export_has_the_lists_nightscout_accepts() {
    let Store { entries, mut treatments } = store();
    treatments[0].glucose_mgdl = Some(110.0);
    let file: Value = serde_json::from_str(&export(&entries, &treatments, T)).unwrap();
    assert_eq!((file["entries"].as_array().unwrap().len(), file["treatments"].as_array().unwrap().len()), (60, 2));
    let last = &file["entries"][59];
    assert_eq!((&last["type"], &last["sgv"], &last["date"], &last["dateString"]), (&json!("sgv"), &json!(150), &json!(T), &json!(iso(T))));
    assert!(last.get("_id").is_none());
    let first = &file["treatments"][0];
    assert_eq!((&first["eventType"], &first["created_at"], &first["units"]), (&json!("Meal Bolus"), &json!(iso(T - 90 * 60_000)), &json!("mg/dl")));
}

#[test]
fn routes_and_dates_in_the_query_are_recognized() {
    assert!(is_route("/api/v1/entries.json") && is_route("/pebble/") && is_route("/api/v2/properties/bgnow"));
    assert!(!is_route("/api/v1/profile") && !is_route("/api/nivela/overview"));
    assert!(has_dates("count=5&find%5Bcreated_at%5D%5B%24gte%5D=2026-12-31"));
    assert!(!has_dates("find[eventType]=Note") && !has_dates("date=1"));
    assert_eq!(authorization_request("/api/v2/authorization/request/token%3Dabc").as_deref(), Some("abc"));
    assert_eq!(authorization_request("/api/v2/properties"), None);
}

#[test]
fn text_from_the_address_survives_malformed_input() {
    assert_eq!(decode("pc%20sala"), "pc sala");
    assert_eq!(decode("%é%4"), "%é%4");
    assert_eq!(decode("a%zz%41"), "a%zzA");
}

#[test]
fn dates_are_read_in_every_form_clients_send() {
    for text in ["1798700000000", "1798700000", "2026-12-31T06:53:20.000Z", "2026-12-31T06:53:20", "2026-12-31T00:53:20-06:00", "2026-12-31T00:53:20-0600"] {
        assert_eq!(parse_time(text), Some(T), "{text}");
    }
    assert_eq!(parse_time("2026-12-31").map(iso).as_deref(), Some("2026-12-31T00:00:00.000Z"));
    assert_eq!(parse_time("ayer"), None);
}
