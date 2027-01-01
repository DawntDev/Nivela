//! Lo que se manda a Clarity: lecturas, sensores y lo que la persona registró.

use std::collections::BTreeSet;

use serde::{Deserialize, Serialize};
use serde_json::{json, Value};

use super::codec::{local, sha256, utc};
use super::{ClarityEvent, ClarityEventKind, ClaritySensor};

/// Clarity espera una lectura cada 5 minutos; se admiten 30 s de adelanto.
const SPACING: i64 = 270;
/// Segundo del transmisor en que empieza la sesión, como en la app de Dexcom.
const SESSION_START: i64 = 79;
const VALID: std::ops::RangeInclusive<i32> = 20..=600;

/// Hora local de cada momento, en segundos de diferencia con UTC.
pub type Offset<'a> = &'a dyn Fn(i64) -> i32;

/// Un sensor que ya dio lecturas. Se recuerda aunque se quite, para que otro más viejo no ocupe su lugar.
#[derive(Debug, Clone, PartialEq, Serialize, Deserialize)]
pub struct Source {
    pub sensor: String,
    pub start: i64,
    pub first: i64,
}

#[derive(Debug, Clone, Copy, PartialEq)]
pub struct Reading<'a> {
    pub sensor: &'a ClaritySensor,
    pub time: i64,
    pub mgdl: i32,
    /// mg/dL por minuto frente a la lectura de hace unos 5 minutos; None si no hay con qué comparar.
    pub rate: Option<f64>,
}

fn usable(sensor: &ClaritySensor, time: i64, mgdl: i32, now: i64) -> bool {
    time >= sensor.start && time <= now && VALID.contains(&mgdl)
}

/// Apunta los sensores nuevos y adelanta la primera lectura de los que recuperaron historial. Cierto si algo cambió.
pub fn remember(sources: &mut Vec<Source>, sensors: &[ClaritySensor], now: i64) -> bool {
    let mut changed = false;
    for s in sensors {
        let first = s.readings.iter().filter(|r| usable(s, r.time, r.mgdl, now)).map(|r| r.time).min();
        let Some(first) = first else { continue };
        match sources.iter_mut().find(|known| known.sensor == s.name) {
            Some(known) if known.first <= first && known.start == s.start => continue,
            Some(known) => {
                known.first = known.first.min(first);
                known.start = s.start;
            }
            None => sources.push(Source { sensor: s.name.clone(), start: s.start, first }),
        }
        changed = true;
    }
    changed
}

/// El sensor que cuenta en ese momento: de los que ya leían, el que se puso más tarde.
fn current(sources: &[Source], time: i64) -> Option<&str> {
    sources.iter().filter(|s| s.first <= time).max_by_key(|s| (s.start, &s.sensor)).map(|s| s.sensor.as_str())
}

/// Hasta [limit] lecturas sin mandar, de la más antigua a la más reciente y separadas unos 5 minutos.
pub fn select<'a>(sensors: &'a [ClaritySensor], sources: &[Source], sent: &BTreeSet<i64>, since: i64, now: i64, limit: usize) -> Vec<Reading<'a>> {
    let mut all: Vec<Reading> = Vec::new();
    for sensor in sensors {
        let mut own: Vec<(i64, i32)> = sensor.readings.iter().filter(|r| usable(sensor, r.time, r.mgdl, now)).map(|r| (r.time, r.mgdl)).collect();
        own.sort_unstable();
        own.dedup_by_key(|r| r.0);
        all.extend(own.iter().enumerate().filter(|(_, r)| r.0 >= since).map(|(i, r)| Reading { sensor, time: r.0, mgdl: r.1, rate: rate(&own, i) }));
    }
    all.sort_by_key(|r| r.time);
    let mut out: Vec<Reading> = Vec::new();
    for r in all {
        if out.len() == limit {
            break;
        }
        let near_sent = sent.range(r.time - SPACING + 1..r.time + SPACING).next().is_some();
        let near_chosen = out.last().is_some_and(|last| r.time - last.time < SPACING);
        if !near_sent && !near_chosen && current(sources, r.time) == Some(&r.sensor.name) {
            out.push(r);
        }
    }
    out
}

fn rate(readings: &[(i64, i32)], at: usize) -> Option<f64> {
    let (time, mgdl) = readings[at];
    let past = readings[..at].iter().rev().take_while(|r| time - r.0 <= 600).filter(|r| time - r.0 >= 180).min_by_key(|r| (time - r.0 - 300).abs())?;
    Some(f64::from(mgdl - past.1) * 60.0 / (time - past.0) as f64)
}

/// Dexcom numera cada transmisor con 12 cifras. Aquí sale del sensor y de esta instalación, y empieza por 99.
pub fn transmitter_id(installation: &str, sensor: &str) -> String {
    let hash = sha256(format!("{installation}/{sensor}").as_bytes());
    let n = u64::from_be_bytes(hash[..8].try_into().expect("8 de 32 bytes"));
    format!("99{:010}", n % 10_000_000_000)
}

fn arrow(rate: f64) -> &'static str {
    match rate {
        r if !(-8.0..=8.0).contains(&r) => "None",
        r if r <= -3.0 => "DoubleDown",
        r if r <= -2.0 => "SingleDown",
        r if r <= -1.0 => "FortyFiveDown",
        r if r < 1.0 => "Flat",
        r if r < 2.0 => "FortyFiveUp",
        r if r < 3.0 => "SingleUp",
        _ => "DoubleUp",
    }
}

pub fn glucose_record(r: &Reading, transmitter: &str, offset: Offset) -> Value {
    let (at, here) = (utc(r.time), local(r.time, offset(r.time)));
    let trend = r.rate.map_or("None", arrow);
    let mut record = json!({
        "RecordVersion": "1.2",
        "Value": r.mgdl,
        "TransmitterId": transmitter,
        "TransmitterTime": SESSION_START + r.time - r.sensor.start,
        "SessionStartTime": SESSION_START,
        "InternalStatus": 6,
        "SecondaryAlgorithmState": if trend == "None" { 12 } else { 14 },
        "IsBackfilled": false,
        "CapturedBy": "Phone",
        "TrendArrow": trend,
        "RecordedSystemTime": at, "RecordedDisplayTime": here,
        "GlucoseSystemTime": at, "GlucoseDisplayTime": here,
        "CapturedBySystemTime": at, "CapturedByDisplayTime": here,
    });
    if trend != "None" {
        record["TrendRate"] = json!(r.rate);
    }
    record
}

/// El aviso de que empezó un sensor y el de que sigue en marcha con la primera lectura que se manda.
pub fn session_records(r: &Reading, transmitter: &str, offset: Offset) -> [Value; 2] {
    let s = r.sensor;
    let record = |state: &str, time: i64| {
        json!({
            "RecordVersion": "1.1",
            "RecordedSystemTime": utc(time),
            "RecordedDisplayTime": local(time, offset(time)),
            "SensorSessionLength": s.length,
            "SensorWarmupLength": s.warmup,
            "SessionCalibrationType": "FactoryCalMode",
            "SessionId": format!("{transmitter}|{SESSION_START}"),
            "SessionState": state,
            "TransmitterId": transmitter,
            "TransmitterTime": SESSION_START + time - s.start,
        })
    };
    [record("SessionStartedOnTransmitterFromThisDisplay", s.start), record("InSession", r.time)]
}

/// Lo que se ve en Clarity de un registro. Si cambia, hay que avisar; la hora local queda como se mandó.
#[derive(Debug, Clone, PartialEq, Serialize, Deserialize)]
pub struct EventContent {
    pub kind: ClarityEventKind,
    pub time: i64,
    pub value: String,
    pub description: String,
}

/// None si no dice nada que Clarity pueda guardar.
pub fn event_content(e: &ClarityEvent) -> Option<EventContent> {
    use ClarityEventKind::*;
    let amount = e.amount.filter(|a| a.is_finite() && *a >= 0.0 && *a < 1e6);
    let text = e.text.trim();
    let (value, description) = match e.kind {
        // Las unidades van en centésimas
        RapidInsulin | LongInsulin => (decimal((amount? * 100.0).round()), format!("{text} {}", decimal(amount?))),
        Carbs => (decimal(amount?.round()), String::new()),
        Fingerstick => {
            let mgdl = amount.filter(|a| *a > 0.0)?.round();
            (decimal(mgdl), format!("{text} {} mg/dL", decimal(mgdl)))
        }
        Note => (Some(text).filter(|t| !t.is_empty())?.to_owned(), String::new()),
    };
    Some(EventContent { kind: e.kind, time: e.time, value, description: description.trim().to_owned() })
}

/// Como `%.9g` de C: nueve cifras y sin ceros de más.
fn decimal(v: f64) -> String {
    let digits = if v < 1.0 { 0 } else { v.log10().floor() as usize + 1 };
    let text = format!("{v:.*}", 9usize.saturating_sub(digits));
    if text.contains('.') { text.trim_end_matches('0').trim_end_matches('.').to_owned() } else { text }
}

#[derive(Debug, Clone, Copy, PartialEq, Eq, Serialize, Deserialize)]
pub enum EventStatus {
    New,
    Updated,
    Deleted,
}

pub fn event_record(e: &EventContent, id: &str, status: EventStatus, now: i64, offset: Offset) -> Value {
    use ClarityEventKind::*;
    let mut record = json!({
        "RecordVersion": "1.1",
        "EventId": id,
        "RecordStatus": status,
        "EventSystemTime": utc(e.time),
        "EventDisplayTime": local(e.time, offset(e.time)),
        "RecordedSystemTime": utc(now),
        "RecordedDisplayTime": local(now, offset(now)),
        "Value": e.value,
    });
    let mut put = |key: &str, value: &str| record[key] = json!(value);
    match e.kind {
        RapidInsulin | LongInsulin => {
            put("Name", "Insulin");
            put("Units", "units");
            put("SubType", if e.kind == RapidInsulin { "Fast-Acting" } else { "Long-Acting" });
            put("ValueDescription", &e.description);
        }
        Carbs => {
            put("Name", "Carbs");
            put("Units", "grams");
        }
        Fingerstick => {
            put("Name", "BG");
            put("Units", "mgdl");
            put("ValueDescription", &e.description);
        }
        Note => put("Name", "Note"),
    }
    record
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::clarity::ClarityReading;

    fn sensor(name: &str, start: i64, readings: &[(i64, i32)]) -> ClaritySensor {
        ClaritySensor { name: name.into(), start, length: 864_000, warmup: 1800, readings: readings.iter().map(|r| ClarityReading { time: r.0, mgdl: r.1 }).collect() }
    }

    fn times(sensors: &[ClaritySensor], sources: &[Source], sent: &[i64]) -> Vec<(String, i64)> {
        select(sensors, sources, &sent.iter().copied().collect(), 0, 100_000, 256).iter().map(|r| (r.sensor.name.clone(), r.time)).collect()
    }

    #[test]
    fn sends_one_reading_every_five_minutes_and_none_twice() {
        let every_minute: Vec<_> = (0..11).map(|i| (1000 + i * 60, 120)).collect();
        let s = [sensor("A", 1000, &every_minute)];
        let mut sources = Vec::new();
        assert!(remember(&mut sources, &s, 100_000));
        assert!(!remember(&mut sources, &s, 100_000), "nada nuevo que apuntar");
        assert_eq!(times(&s, &sources, &[]), [("A".into(), 1000), ("A".into(), 1300), ("A".into(), 1600)]);
        assert_eq!(times(&s, &sources, &[1000, 1300]), [("A".into(), 1600)]);
    }

    #[test]
    fn ignores_impossible_readings() {
        let s = [sensor("A", 1000, &[(900, 120), (1000, 19), (1300, 601), (1600, 100), (200_000, 100)])];
        let mut sources = Vec::new();
        remember(&mut sources, &s, 100_000);
        assert_eq!(times(&s, &sources, &[]), [("A".into(), 1600)]);
    }

    #[test]
    fn the_last_sensor_put_on_counts_from_its_first_reading() {
        let old = sensor("A", 0, &[(1000, 100), (2000, 100), (3000, 100), (4000, 100)]);
        let new = sensor("B", 1500, &[(2900, 110), (3900, 110)]);
        let both = [old.clone(), new];
        let mut sources = Vec::new();
        remember(&mut sources, &both, 100_000);
        let expected = [("A".to_owned(), 1000), ("A".into(), 2000), ("B".into(), 2900), ("B".into(), 3900)];
        assert_eq!(times(&both, &sources, &[]), expected);
        // Al quitar el nuevo, el viejo no rellena lo que ya no le toca
        assert_eq!(times(&[old], &sources, &[]), expected[..2]);
    }

    #[test]
    fn computes_the_trend_from_five_minutes_before() {
        assert_eq!(rate(&[(0, 100), (240, 110), (300, 110), (600, 120)], 3), Some(2.0));
        assert_eq!(rate(&[(0, 100), (60, 110)], 1), None);
        assert_eq!(rate(&[(0, 100), (700, 110)], 1), None);
        assert_eq!([arrow(0.99), arrow(1.0), arrow(-3.0), arrow(9.0), arrow(f64::NAN)], ["Flat", "FortyFiveUp", "DoubleDown", "None", "None"]);
    }

    #[test]
    fn writes_amounts_like_the_dexcom_app() {
        assert_eq!([0.0, 0.05, 4.5, 450.0, 1234.5678].map(decimal), ["0", "0.05", "4.5", "450", "1234.5678"]);
        let event = |kind, amount, text: &str| event_content(&ClarityEvent { id: "x".into(), time: 0, kind, amount, text: text.into() }).map(|c| (c.value, c.description));
        assert_eq!(event(ClarityEventKind::RapidInsulin, Some(4.5), "Insulin"), Some(("450".into(), "Insulin 4.5".into())));
        assert_eq!(event(ClarityEventKind::Carbs, Some(44.6), "Pan"), Some(("45".into(), String::new())));
        assert_eq!(event(ClarityEventKind::Carbs, None, "Pan"), None);
        assert_eq!(event(ClarityEventKind::Fingerstick, Some(0.0), "BG"), None);
        assert_eq!(event(ClarityEventKind::Note, None, "  "), None);
    }
}
