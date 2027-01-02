use std::collections::BTreeMap;

use chrono::{DateTime, FixedOffset};
use nivela_glucose::forecast::ForecastPoint;
use serde::{Deserialize, Serialize};

/// Sensor-agnostic CGM reading (Nightscout-compatible JSON shape).
/// Works with Libre 2/2+/3/3+, Dexcom G7/ONE+, Sibionics, AiDEX X / LinX,
/// Accu-Chek SmartGuide, CareSens Air, or any Juggluco / Mesh source.
#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct GlucoseEntry {
    #[serde(rename = "_id", default)]
    pub id: String,
    #[serde(rename = "type", default = "default_entry_type")]
    pub entry_type: String,
    pub sgv: i32,
    /// Lo que dio el sensor, cuando `sgv` ya lleva la calibración del teléfono. Nunca se recibe ni se guarda.
    #[serde(rename = "rawSgv", skip_deserializing, skip_serializing_if = "Option::is_none")]
    pub raw_sgv: Option<i32>,
    #[serde(default)]
    pub date: i64, // epoch ms
    #[serde(rename = "dateString", default)]
    pub date_string: String,
    #[serde(default = "default_direction")]
    pub direction: String,
    #[serde(default)]
    pub delta: f64,
    #[serde(default = "default_device")]
    pub device: String,
    #[serde(rename = "sensorId", default, skip_serializing_if = "String::is_empty")]
    pub sensor_id: String,
    #[serde(rename = "sensorType", default, skip_serializing_if = "String::is_empty")]
    pub sensor_type: String,
    #[serde(rename = "nodeId", default, skip_serializing_if = "String::is_empty")]
    pub node_id: String,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub rssi: Option<i32>,
    #[serde(default = "default_source")]
    pub source: String,
}

fn default_entry_type() -> String {
    "sgv".to_string()
}
fn default_direction() -> String {
    "NONE".to_string()
}
fn default_device() -> String {
    "Juggluco".to_string()
}
fn default_source() -> String {
    "upload".to_string()
}

/// Diabetes diary event (meal, insulin, exercise, calibration, note).
#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct Treatment {
    #[serde(rename = "_id", default)]
    pub id: String,
    #[serde(rename = "eventType", default = "default_event_type")]
    pub event_type: String,
    #[serde(default)]
    pub created_at: String,
    #[serde(default)]
    pub timestamp: i64, // epoch ms
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub carbs: Option<f64>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub insulin: Option<f64>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub duration: Option<i32>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub glucose: Option<f64>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub notes: Option<String>,
    #[serde(rename = "enteredBy", default = "default_entered_by")]
    pub entered_by: String,
    #[serde(default = "default_source")]
    pub source: String,
}

fn default_event_type() -> String {
    "Note".to_string()
}
fn default_entered_by() -> String {
    "Nivela".to_string()
}

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct ShareLink {
    pub token: String,
    pub label: String,
    #[serde(rename = "createdAt")]
    pub created_at: String,
    #[serde(rename = "expiresAt", skip_serializing_if = "Option::is_none")]
    pub expires_at: Option<String>,
    pub active: bool,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct PairCodeInfo {
    pub code: String,
    pub role: String,
    #[serde(skip_serializing_if = "String::is_empty")]
    pub room: String,
    #[serde(skip_serializing_if = "String::is_empty")]
    pub label: String,
    #[serde(rename = "createdAt")]
    pub created_at: String,
    #[serde(rename = "expiresAt")]
    pub expires_at: String,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct DeviceTokenSummary {
    #[serde(rename = "deviceId")]
    pub device_id: String,
    pub label: String,
    pub role: String,
    #[serde(skip_serializing_if = "String::is_empty")]
    pub room: String,
    #[serde(rename = "createdAt")]
    pub created_at: String,
    #[serde(rename = "lastUsedAt", skip_serializing_if = "Option::is_none")]
    pub last_used_at: Option<String>,
    pub active: bool,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct MeshNode {
    #[serde(rename = "nodeId")]
    pub node_id: String,
    pub name: String,
    #[serde(default, skip_serializing_if = "String::is_empty")]
    pub room: String,
    #[serde(default, skip_serializing_if = "String::is_empty")]
    pub platform: String,
    #[serde(default, skip_serializing_if = "String::is_empty")]
    pub capabilities: String,
    #[serde(rename = "lastSeenMs")]
    pub last_seen_ms: i64,
    #[serde(rename = "ageSeconds", default)]
    pub age_seconds: i64,
    #[serde(default)]
    pub online: bool,
    #[serde(rename = "lastSensorId", skip_serializing_if = "Option::is_none")]
    pub last_sensor_id: Option<String>,
    #[serde(rename = "lastRssi", skip_serializing_if = "Option::is_none")]
    pub last_rssi: Option<i32>,
    /// Hace cuánto oyó un sensor por última vez; `null` si nunca. `lastRssi` es de ese momento, no de ahora.
    #[serde(rename = "sensorAgeSeconds", default)]
    pub sensor_age_seconds: Option<i64>,
    /// Hace cuánto oyó cualquier aparato Bluetooth. Solo está si el nodo lo dice; hoy, los ESP32.
    #[serde(rename = "bluetoothAgeSeconds", default, skip_serializing_if = "Option::is_none")]
    pub bluetooth_age_seconds: Option<i64>,
    #[serde(rename = "entriesRelayed", default)]
    pub entries_relayed: i64,
    #[serde(rename = "sightingsCount", default)]
    pub sightings_count: i64,
    #[serde(rename = "uptimeSecs", default)]
    pub uptime_secs: i64,
    #[serde(default, skip_serializing_if = "String::is_empty")]
    pub version: String,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub task: Option<crate::mesh::MeshTask>,
}

#[derive(Debug, Clone, Serialize, Default)]
pub struct ClinicalStats {
    pub count: usize,
    #[serde(rename = "averageMgdl")]
    pub average_mgdl: f64,
    #[serde(rename = "stdDevMgdl")]
    pub std_dev_mgdl: f64,
    #[serde(rename = "cvPercent")]
    pub cv_percent: f64,
    #[serde(rename = "gmiPercent")]
    pub gmi_percent: f64,
    #[serde(rename = "veryLowPct")]
    pub very_low_pct: f64,
    #[serde(rename = "lowPct")]
    pub low_pct: f64,
    #[serde(rename = "inRangePct")]
    pub in_range_pct: f64,
    #[serde(rename = "highPct")]
    pub high_pct: f64,
    #[serde(rename = "veryHighPct")]
    pub very_high_pct: f64,
    #[serde(rename = "minMgdl")]
    pub min_mgdl: i32,
    #[serde(rename = "maxMgdl")]
    pub max_mgdl: i32,
}

#[derive(Debug, Clone, Serialize)]
pub struct AgpBucket {
    pub hour: u32,
    pub count: usize,
    pub p10: f64,
    pub p25: f64,
    pub p50: f64,
    pub p75: f64,
    pub p90: f64,
}

#[derive(Debug, Clone, Serialize)]
pub struct SensorSummary {
    #[serde(rename = "sensorId")]
    pub sensor_id: String,
    #[serde(rename = "sensorType", skip_serializing_if = "String::is_empty")]
    pub sensor_type: String,
    pub device: String,
    #[serde(rename = "firstSeenMs")]
    pub first_seen_ms: i64,
    #[serde(rename = "lastSeenMs")]
    pub last_seen_ms: i64,
    #[serde(rename = "lastSgv")]
    pub last_sgv: i32,
    pub count: usize,
    #[serde(rename = "activeDays")]
    pub active_days: f64,
}

#[derive(Debug, Clone, Serialize)]
pub struct DailySummary {
    pub date: String,
    pub count: usize,
    #[serde(rename = "averageMgdl")]
    pub average_mgdl: f64,
    #[serde(rename = "minMgdl")]
    pub min_mgdl: i32,
    #[serde(rename = "maxMgdl")]
    pub max_mgdl: i32,
    #[serde(rename = "inRangePct")]
    pub in_range_pct: f64,
    #[serde(rename = "lowPct")]
    pub low_pct: f64,
    #[serde(rename = "highPct")]
    pub high_pct: f64,
}

#[derive(Debug, Clone, Serialize)]
pub struct ReportResponse {
    #[serde(rename = "generatedAt")]
    pub generated_at: String,
    pub days: i64,
    #[serde(rename = "fromMs")]
    pub from_ms: i64,
    #[serde(rename = "toMs")]
    pub to_ms: i64,
    #[serde(rename = "lowLimit")]
    pub low_limit: i32,
    #[serde(rename = "highLimit")]
    pub high_limit: i32,
    pub stats: ClinicalStats,
    pub agp: Vec<AgpBucket>,
    pub daily: Vec<DailySummary>,
    pub sensors: Vec<SensorSummary>,
    #[serde(rename = "treatmentsCount")]
    pub treatments_count: usize,
}

#[derive(Debug, Clone, Serialize)]
pub struct OverviewResponse {
    #[serde(rename = "serverTime")]
    pub server_time: i64,
    #[serde(rename = "readOnly")]
    pub read_only: bool,
    #[serde(rename = "shareLabel", skip_serializing_if = "Option::is_none")]
    pub share_label: Option<String>,
    pub latest: Option<GlucoseEntry>,
    #[serde(rename = "ageSeconds")]
    pub age_seconds: i64,
    #[serde(rename = "windowHours")]
    pub window_hours: i64,
    pub entries: Vec<GlucoseEntry>,
    pub treatments: Vec<Treatment>,
    pub stats: ClinicalStats,
    pub agp: Vec<AgpBucket>,
    #[serde(rename = "activeSensors")]
    pub active_sensors: Vec<String>,
    #[serde(rename = "meshNodes")]
    pub mesh_nodes: Vec<MeshNode>,
    /// Vacía si la última lectura es vieja o no hay de dónde sacar una tendencia.
    pub forecast: Vec<ForecastPoint>,
    /// Si la predicción usa el historial de la persona.
    #[serde(rename = "personalForecast")]
    pub personal_forecast: bool,
}

pub fn direction_from_rate(mgdl_per_min: f64) -> &'static str {
    if mgdl_per_min >= 3.0 {
        "DoubleUp"
    } else if mgdl_per_min >= 2.0 {
        "SingleUp"
    } else if mgdl_per_min >= 1.0 {
        "FortyFiveUp"
    } else if mgdl_per_min <= -3.0 {
        "DoubleDown"
    } else if mgdl_per_min <= -2.0 {
        "SingleDown"
    } else if mgdl_per_min <= -1.0 {
        "FortyFiveDown"
    } else {
        "Flat"
    }
}

pub fn compute_stats(entries: &[GlucoseEntry], low_limit: i32, high_limit: i32) -> ClinicalStats {
    let low = if low_limit > 0 { low_limit } else { 70 };
    let high = if high_limit > low { high_limit } else { 180 };
    let n = entries.len();
    if n == 0 {
        return ClinicalStats::default();
    }

    let mut sum = 0.0_f64;
    let mut min_v = entries[0].sgv;
    let mut max_v = entries[0].sgv;
    let (mut v_low, mut lo, mut in_rng, mut hi, mut v_hi) = (0usize, 0, 0, 0, 0);

    for e in entries {
        let v = e.sgv;
        sum += f64::from(v);
        if v < min_v {
            min_v = v;
        }
        if v > max_v {
            max_v = v;
        }
        if v < 54 {
            v_low += 1;
        } else if v < low {
            lo += 1;
        } else if v <= high {
            in_rng += 1;
        } else if v <= 250 {
            hi += 1;
        } else {
            v_hi += 1;
        }
    }

    let nf = n as f64;
    let mean = sum / nf;
    let var = entries
        .iter()
        .map(|e| {
            let d = f64::from(e.sgv) - mean;
            d * d
        })
        .sum::<f64>()
        / nf;
    let sd = var.sqrt();
    let cv = if mean > 0.0 { (sd / mean) * 100.0 } else { 0.0 };
    let gmi = 3.31 + 0.02392 * mean;

    let pct = |c: usize| ((c as f64 / nf) * 1000.0).round() / 10.0;

    ClinicalStats {
        count: n,
        average_mgdl: (mean * 10.0).round() / 10.0,
        std_dev_mgdl: (sd * 10.0).round() / 10.0,
        cv_percent: (cv * 10.0).round() / 10.0,
        gmi_percent: (gmi * 100.0).round() / 100.0,
        very_low_pct: pct(v_low),
        low_pct: pct(lo),
        in_range_pct: pct(in_rng),
        high_pct: pct(hi),
        very_high_pct: pct(v_hi),
        min_mgdl: min_v,
        max_mgdl: max_v,
    }
}

pub fn compute_agp(entries: &[GlucoseEntry], tz_offset_secs: i32) -> Vec<AgpBucket> {
    let mut hourly: Vec<Vec<f64>> = vec![Vec::new(); 24];
    let offset_ms = i64::from(tz_offset_secs) * 1000;
    for e in entries {
        let local_secs = (e.date + offset_ms).div_euclid(1000);
        let hour = (local_secs.div_euclid(3600)).rem_euclid(24) as usize;
        hourly[hour].push(f64::from(e.sgv));
    }

    hourly
        .into_iter()
        .enumerate()
        .map(|(h, mut vals)| {
            if vals.is_empty() {
                return AgpBucket {
                    hour: h as u32,
                    count: 0,
                    p10: 0.0,
                    p25: 0.0,
                    p50: 0.0,
                    p75: 0.0,
                    p90: 0.0,
                };
            }
            vals.sort_by(|a, b| a.total_cmp(b));
            AgpBucket {
                hour: h as u32,
                count: vals.len(),
                p10: percentile(&vals, 0.10),
                p25: percentile(&vals, 0.25),
                p50: percentile(&vals, 0.50),
                p75: percentile(&vals, 0.75),
                p90: percentile(&vals, 0.90),
            }
        })
        .collect()
}

pub fn compute_daily_summaries(
    entries: &[GlucoseEntry],
    low_limit: i32,
    high_limit: i32,
    tz_offset_secs: i32,
) -> Vec<DailySummary> {
    let low = if low_limit > 0 { low_limit } else { 70 };
    let high = if high_limit > low { high_limit } else { 180 };
    let tz = FixedOffset::east_opt(tz_offset_secs).unwrap_or_else(|| FixedOffset::east_opt(0).unwrap());

    let mut by_day: BTreeMap<String, Vec<i32>> = BTreeMap::new();
    for e in entries {
        if let Some(dt) = DateTime::from_timestamp_millis(e.date) {
            let day = dt.with_timezone(&tz).format("%Y-%m-%d").to_string();
            by_day.entry(day).or_default().push(e.sgv);
        }
    }

    by_day
        .into_iter()
        .map(|(date, vals)| {
            let n = vals.len();
            let nf = n as f64;
            let mut sum = 0.0_f64;
            let mut min_v = vals[0];
            let mut max_v = vals[0];
            let (mut lo, mut in_rng, mut hi) = (0usize, 0, 0);
            for v in vals {
                sum += f64::from(v);
                if v < min_v {
                    min_v = v;
                }
                if v > max_v {
                    max_v = v;
                }
                if v < low {
                    lo += 1;
                } else if v <= high {
                    in_rng += 1;
                } else {
                    hi += 1;
                }
            }
            let pct = |c: usize| ((c as f64 / nf) * 1000.0).round() / 10.0;
            DailySummary {
                date,
                count: n,
                average_mgdl: ((sum / nf) * 10.0).round() / 10.0,
                min_mgdl: min_v,
                max_mgdl: max_v,
                in_range_pct: pct(in_rng),
                low_pct: pct(lo),
                high_pct: pct(hi),
            }
        })
        .collect()
}

fn csv_escape(s: &str) -> String {
    if s.contains([',', '"', '\n', '\r']) {
        format!("\"{}\"", s.replace('"', "\"\""))
    } else {
        s.to_string()
    }
}

pub fn entries_to_csv(entries: &[GlucoseEntry]) -> String {
    let mut out = String::with_capacity(entries.len() * 96 + 128);
    out.push_str(
        "timestamp_ms,date_iso,sgv_mgdl,sgv_mmol,delta_mgdl,direction,sensor_id,sensor_type,device,node_id,rssi,source\n",
    );
    for e in entries {
        let mmol = (f64::from(e.sgv) / 18.0182 * 10.0).round() / 10.0;
        let rssi_str = e.rssi.map(|r| r.to_string()).unwrap_or_default();
        out.push_str(&format!(
            "{},{},{},{:.1},{:.1},{},{},{},{},{},{},{}\n",
            e.date,
            csv_escape(&e.date_string),
            e.sgv,
            mmol,
            e.delta,
            csv_escape(&e.direction),
            csv_escape(&e.sensor_id),
            csv_escape(&e.sensor_type),
            csv_escape(&e.device),
            csv_escape(&e.node_id),
            rssi_str,
            csv_escape(&e.source),
        ));
    }
    out
}

fn percentile(sorted: &[f64], p: f64) -> f64 {
    if sorted.is_empty() {
        return 0.0;
    }
    if sorted.len() == 1 {
        return sorted[0];
    }
    let pos = p * (sorted.len() - 1) as f64;
    let lo = pos.floor() as usize;
    let hi = pos.ceil() as usize;
    if lo == hi {
        return (sorted[lo] * 10.0).round() / 10.0;
    }
    let frac = pos - lo as f64;
    let v = sorted[lo] * (1.0 - frac) + sorted[hi] * frac;
    (v * 10.0).round() / 10.0
}

#[cfg(test)]
mod tests {
    use super::*;

    fn mk(ts: i64, sgv: i32) -> GlucoseEntry {
        GlucoseEntry {
            raw_sgv: None,
            id: format!("e_{ts}"),
            entry_type: "sgv".into(),
            sgv,
            date: ts,
            date_string: String::new(),
            direction: "Flat".into(),
            delta: 0.0,
            device: "Juggluco".into(),
            sensor_id: "s1".into(),
            sensor_type: String::new(),
            node_id: String::new(),
            rssi: None,
            source: "test".into(),
        }
    }

    #[test]
    fn stats_compute_tir_and_gmi() {
        let entries = vec![mk(1000, 65), mk(2000, 100), mk(3000, 140), mk(4000, 210)];
        let st = compute_stats(&entries, 70, 180);
        assert_eq!(st.count, 4);
        assert_eq!(st.in_range_pct, 50.0);
        assert_eq!(st.low_pct, 25.0);
        assert_eq!(st.high_pct, 25.0);
        assert_eq!(st.min_mgdl, 65);
        assert_eq!(st.max_mgdl, 210);
        assert!(st.gmi_percent > 6.0 && st.gmi_percent < 6.8);
    }
}
