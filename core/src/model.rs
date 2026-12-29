use std::collections::BTreeMap;

use chrono::{DateTime, FixedOffset};
use serde::{Deserialize, Serialize};

/// Sensor-agnostic glucose reading shared across `back/`, `mesh/`, Android (`app/`), and iOS (`ios/`).
#[derive(Debug, Clone, PartialEq, Serialize, Deserialize, uniffi::Record)]
pub struct GlucoseReading {
    pub id: String,
    pub sgv_mgdl: i32,
    pub timestamp_ms: i64,
    pub direction: String,
    pub delta_mgdl: f64,
    pub sensor_id: String,
    pub sensor_type: String,
    pub node_id: String,
    pub rssi: Option<i32>,
}

/// Clinical glycemic summary metrics (TIR / GMI / CV / SD).
#[derive(Debug, Clone, PartialEq, Default, Serialize, Deserialize, uniffi::Record)]
pub struct ClinicalStats {
    pub count: u32,
    pub average_mgdl: f64,
    pub std_dev_mgdl: f64,
    pub cv_percent: f64,
    pub gmi_percent: f64,
    pub very_low_pct: f64,
    pub low_pct: f64,
    pub in_range_pct: f64,
    pub high_pct: f64,
    pub very_high_pct: f64,
    pub min_mgdl: i32,
    pub max_mgdl: i32,
}

/// Hourly AGP 24-hour percentile bucket.
#[derive(Debug, Clone, PartialEq, Serialize, Deserialize, uniffi::Record)]
pub struct AgpBucket {
    pub hour: u32,
    pub count: u32,
    pub p10: f64,
    pub p25: f64,
    pub p50: f64,
    pub p75: f64,
    pub p90: f64,
}

/// Per-day clinical rollup.
#[derive(Debug, Clone, PartialEq, Serialize, Deserialize, uniffi::Record)]
pub struct DailySummary {
    pub date: String,
    pub count: u32,
    pub average_mgdl: f64,
    pub min_mgdl: i32,
    pub max_mgdl: i32,
    pub in_range_pct: f64,
    pub low_pct: f64,
    pub high_pct: f64,
}

/// Canonical 15-second deduplication bucket shared with `back/` and `mesh/`.
#[uniffi::export]
pub fn dedup_bucket_15s(timestamp_ms: i64) -> i64 {
    timestamp_ms / 15_000
}

/// Convert mg/dL to mmol/L rounded to 1 decimal place.
#[uniffi::export]
pub fn mgdl_to_mmol(mgdl: i32) -> f64 {
    ((f64::from(mgdl) / 18.0182) * 10.0).round() / 10.0
}

/// Nightscout / clinical trend arrow name from rate of change in mg/dL per minute.
#[uniffi::export]
pub fn direction_from_rate(mgdl_per_min: f64) -> String {
    let s = if mgdl_per_min >= 3.0 {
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
    };
    s.to_string()
}

/// Compute clinical glycemic metrics (TIR, GMI, CV, SD, min/max) over a list of readings.
#[uniffi::export]
pub fn compute_clinical_stats(
    readings: Vec<GlucoseReading>,
    low_limit: i32,
    high_limit: i32,
) -> ClinicalStats {
    let low = if low_limit > 0 { low_limit } else { 70 };
    let high = if high_limit > low { high_limit } else { 180 };
    let n = readings.len();
    if n == 0 {
        return ClinicalStats::default();
    }

    let mut sum = 0.0_f64;
    let mut min_v = readings[0].sgv_mgdl;
    let mut max_v = readings[0].sgv_mgdl;
    let (mut v_low, mut lo, mut in_rng, mut hi, mut v_hi) = (0usize, 0, 0, 0, 0);

    for e in &readings {
        let v = e.sgv_mgdl;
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
    let var = readings
        .iter()
        .map(|e| {
            let d = f64::from(e.sgv_mgdl) - mean;
            d * d
        })
        .sum::<f64>()
        / nf;
    let sd = var.sqrt();
    let cv = if mean > 0.0 { (sd / mean) * 100.0 } else { 0.0 };
    let gmi = 3.31 + 0.02392 * mean;
    let pct = |c: usize| ((c as f64 / nf) * 1000.0).round() / 10.0;

    ClinicalStats {
        count: n as u32,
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

/// Compute 24-hour Ambulatory Glucose Profile (AGP) percentiles by local hour.
#[uniffi::export]
pub fn compute_agp_24h(readings: Vec<GlucoseReading>, tz_offset_secs: i32) -> Vec<AgpBucket> {
    let mut hourly: Vec<Vec<f64>> = vec![Vec::new(); 24];
    let offset_ms = i64::from(tz_offset_secs) * 1000;
    for e in &readings {
        let local_secs = (e.timestamp_ms + offset_ms).div_euclid(1000);
        let hour = (local_secs.div_euclid(3600)).rem_euclid(24) as usize;
        hourly[hour].push(f64::from(e.sgv_mgdl));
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
                count: vals.len() as u32,
                p10: percentile(&vals, 0.10),
                p25: percentile(&vals, 0.25),
                p50: percentile(&vals, 0.50),
                p75: percentile(&vals, 0.75),
                p90: percentile(&vals, 0.90),
            }
        })
        .collect()
}

/// Compute daily summaries grouped by local calendar date (`YYYY-MM-DD`).
#[uniffi::export]
pub fn compute_daily_summaries(
    readings: Vec<GlucoseReading>,
    low_limit: i32,
    high_limit: i32,
    tz_offset_secs: i32,
) -> Vec<DailySummary> {
    let low = if low_limit > 0 { low_limit } else { 70 };
    let high = if high_limit > low { high_limit } else { 180 };
    let tz = FixedOffset::east_opt(tz_offset_secs)
        .unwrap_or_else(|| FixedOffset::east_opt(0).unwrap());

    let mut by_day: BTreeMap<String, Vec<i32>> = BTreeMap::new();
    for e in &readings {
        if let Some(dt) = DateTime::from_timestamp_millis(e.timestamp_ms) {
            let day = dt.with_timezone(&tz).format("%Y-%m-%d").to_string();
            by_day.entry(day).or_default().push(e.sgv_mgdl);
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
                count: n as u32,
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

    fn mk(ts: i64, sgv: i32) -> GlucoseReading {
        GlucoseReading {
            id: format!("r_{ts}"),
            sgv_mgdl: sgv,
            timestamp_ms: ts,
            direction: "Flat".into(),
            delta_mgdl: 0.0,
            sensor_id: "x22000DEMO1".into(),
            sensor_type: "aidex-x".into(),
            node_id: "direct".into(),
            rssi: None,
        }
    }

    #[test]
    fn clinical_stats_and_agp_match_backend_formulas() {
        let base = 1_798_520_400_000_i64;
        let readings = vec![
            mk(base, 65),
            mk(base + 60_000, 100),
            mk(base + 120_000, 140),
            mk(base + 180_000, 210),
        ];
        let st = compute_clinical_stats(readings.clone(), 70, 180);
        assert_eq!(st.count, 4);
        assert_eq!(st.in_range_pct, 50.0);
        assert_eq!(st.low_pct, 25.0);
        assert_eq!(st.high_pct, 25.0);
        assert_eq!(st.average_mgdl, 128.8);
        assert_eq!(mgdl_to_mmol(180), 10.0);
        assert_eq!(direction_from_rate(2.4), "SingleUp");
        assert_eq!(direction_from_rate(-0.4), "Flat");

        let agp = compute_agp_24h(readings, -6 * 3600);
        assert_eq!(agp.len(), 24);
        let non_empty: Vec<_> = agp.iter().filter(|b| b.count > 0).collect();
        assert_eq!(non_empty.len(), 1);
        assert_eq!(non_empty[0].p50, 120.0);
    }
}
