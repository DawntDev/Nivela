//! Passive BLE advertisement glucose decoder for AiDEX X / LinX sensors (Nordic `0x0059`).
//!
//! Decodes the unencrypted 20-byte manufacturer data payload (16-byte glucose frame + 4-byte LE
//! CRC-32) directly from passive BLE advertisements without opening a GATT connection, so a Mesh
//! node can stream live 1-minute readings (plus the 2 preceding minutes for backfill) while
//! coexisting cleanly with a phone or another node.

use std::collections::{HashMap, HashSet, VecDeque};

use chrono::DateTime;
use tracing::{info, warn};

use crate::spool::GlucoseEntry;

/// Nordic Semiconductor Bluetooth SIG company identifier used by AiDEX X / LinX passive beacons.
pub const AIDEX_MFG_COMPANY_ID: u16 = 0x0059;

const AIDEX_X_MIN_MGDL: i32 = 18;
const AIDEX_X_MAX_MGDL: i32 = 800;
/// Durante la primera hora el sensor se está asentando y sus valores no son fiables.
const WARMUP_MINUTES: u16 = 60;
/// Minutos de historia con los que se calcula la hora de inicio del sensor.
const CLOCK_WINDOW_MINUTES: u16 = 30;
/// Un anuncio se repite como mucho durante un minuto. Un desfase mayor es un salto de reloj de este equipo.
const CLOCK_JUMP_MS: i64 = 90_000;
/// Cada cuánto se repite en el log que un sensor se oye pero no da glucosa.
const PROBLEM_LOG_MS: i64 = 600_000;

/// Single decoded glucose point extracted from a passive `0x0059` advertisement.
#[derive(Debug, Clone, PartialEq)]
pub struct DecodedAidexPoint {
    pub minutes_from_start: u16,
    pub mgdl: i32,
    pub rate_mgdl_per_min: Option<f32>,
    pub direction: String,
    pub quality: u8,
}

/// Normal MSB-first CRC-32 with custom seed (matches Juggluco `aidexx/crc.cpp` and `nivela-core`).
pub fn crc32_normal(data: &[u8], seed: u32) -> u32 {
    let mut crc = seed;
    for &b in data {
        crc ^= u32::from(b) << 24;
        for _ in 0..8 {
            if crc & 0x8000_0000 != 0 {
                crc = (crc << 1) ^ 0x04C1_1DB7;
            } else {
                crc <<= 1;
            }
        }
    }
    crc
}

fn compute_adv_seed(data16: &[u8]) -> u32 {
    let w0 = u32::from_le_bytes(data16[0..4].try_into().unwrap());
    let w1 = u32::from_le_bytes(data16[4..8].try_into().unwrap());
    let w2 = u32::from_le_bytes(data16[8..12].try_into().unwrap());
    let w3 = u32::from_le_bytes(data16[12..16].try_into().unwrap());
    w0.wrapping_add(w1)
        .wrapping_add(w2)
        .wrapping_add(w3)
        % 0x007F_A777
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

/// Decode a 20-byte Nordic `0x0059` AiDEX X / LinX manufacturer data payload.
///
/// Returns `Some(points)` (1 to 3 valid readings, newest first) if the payload length and CRC-32
/// match, or `None` if this is not a valid AiDEX X passive glucose frame.
pub fn decode_aidex_mfg_payload(mfg_payload: &[u8]) -> Option<Vec<DecodedAidexPoint>> {
    if mfg_payload.len() < 20 {
        return None;
    }
    let data16 = &mfg_payload[0..16];
    let given_crc = u32::from_le_bytes(mfg_payload[16..20].try_into().ok()?);
    let seed = compute_adv_seed(data16);
    if crc32_normal(data16, seed) != given_crc {
        return None;
    }

    let min_from_start = u16::from_le_bytes([data16[0], data16[1]]);
    let trend_raw = data16[4] as i8;
    let bits = u16::from_le_bytes([data16[5], data16[6]]);
    let quality = data16[7];
    let mgdl = i32::from(bits & 0x03FF);
    // Newer AiDEX X / LinX 3.0V sensors leave bit 15 (`0x8000`) at 0 on valid readings;
    // match Juggluco (`aidexXscanBytes`/`savepast`) by checking CRC-32 + physiological range
    // (error/empty slots encode 0 or 1023).
    let valid = (AIDEX_X_MIN_MGDL..=AIDEX_X_MAX_MGDL).contains(&mgdl);

    if !valid {
        return Some(Vec::new());
    }

    let rate = f32::from(trend_raw) * 0.1_f32;
    let mut readings = Vec::with_capacity(3);
    readings.push(DecodedAidexPoint {
        minutes_from_start: min_from_start,
        mgdl,
        rate_mgdl_per_min: Some(rate),
        direction: direction_from_rate(f64::from(rate)).to_string(),
        quality,
    });

    // Two preceding 1-minute readings (`NextGlucose prev[2]` at bytes 8..11 and 11..14)
    let mut id = min_from_start;
    for chunk in [&data16[8..11], &data16[11..14]] {
        if id == 0 {
            break;
        }
        id -= 1;
        let prev_bits = u16::from_le_bytes([chunk[0], chunk[1]]);
        let prev_quality = chunk[2];
        let prev_mgdl = i32::from(prev_bits & 0x03FF);
        let prev_valid = (AIDEX_X_MIN_MGDL..=AIDEX_X_MAX_MGDL).contains(&prev_mgdl);
        if prev_valid {
            readings.push(DecodedAidexPoint {
                minutes_from_start: id,
                mgdl: prev_mgdl,
                rate_mgdl_per_min: None,
                direction: "NONE".to_string(),
                quality: prev_quality,
            });
        }
    }

    Some(readings)
}

pub fn hex(bytes: &[u8]) -> String {
    bytes.iter().map(|b| format!("{b:02x}")).collect()
}

/// Diagnóstico legible de un payload `0x0059` (CRC-32, minuto, estado, glucosa, validez y bit 15)
/// para `nivela capture` en Windows, Linux y macOS.
pub fn diagnose_aidex_mfg_payload(mfg_payload: &[u8]) -> String {
    if mfg_payload.len() < 20 {
        return format!("corto({}B)", mfg_payload.len());
    }
    let data16 = &mfg_payload[0..16];
    let given_crc = u32::from_le_bytes(mfg_payload[16..20].try_into().unwrap());
    let calc_crc = crc32_normal(data16, compute_adv_seed(data16));
    if calc_crc != given_crc {
        return format!("CRC_FAIL(calc={calc_crc:08x} given={given_crc:08x})");
    }
    let min = u16::from_le_bytes([data16[0], data16[1]]);
    let status = data16[2];
    let bits = u16::from_le_bytes([data16[5], data16[6]]);
    let quality = data16[7];
    let mgdl = i32::from(bits & 0x03FF);
    let bit15 = u8::from((bits & 0x8000) != 0);
    let valid = (AIDEX_X_MIN_MGDL..=AIDEX_X_MAX_MGDL).contains(&mgdl);
    format!("CRC_OK min={min} st={status} mgdl={mgdl} valid={valid} bit15={bit15} q={quality}")
}

#[derive(Debug, Default)]
struct SensorClockState {
    /// Por cada minuto nuevo: `(minuto, hora en que se oyó − minuto)`. Un anuncio nunca llega antes de medirse,
    /// así que el menor desfase es el que más se acerca a la hora real de inicio.
    anchors: VecDeque<(u16, i64)>,
    highest_minute: Option<u16>,
    emitted_minutes: HashSet<u16>,
    /// Lecturas del primer minuto oído: esperan al segundo, porque con uno solo la hora puede fallar casi un minuto.
    held: Vec<DecodedAidexPoint>,
    last_status: u8,
    problem_logged_ms: Option<i64>,
}

impl SensorClockState {
    /// Anota un minuto nuevo. Devuelve el inicio estimado (ms), o `None` si aún no hay con qué contrastarlo.
    fn observe(&mut self, minute: u16, seen_at_ms: i64) -> Option<i64> {
        let offset = seen_at_ms - i64::from(minute) * 60_000;
        if self.start_ms().is_some_and(|start| (offset - start).abs() > CLOCK_JUMP_MS) {
            self.anchors.clear();
        }
        self.anchors.push_back((minute, offset));
        self.anchors.retain(|&(m, _)| m.saturating_add(CLOCK_WINDOW_MINUTES) >= minute);
        if self.anchors.len() < 2 {
            return None;
        }
        self.start_ms()
    }

    fn start_ms(&self) -> Option<i64> {
        self.anchors.iter().map(|&(_, offset)| offset).min()
    }
}

/// Stateful per-sensor tracker that converts passive AiDEX X `minutes_from_start` readings into
/// accurate, deduplicated `GlucoseEntry` records ready for `/api/nivela/mesh/ingest`.
#[derive(Debug, Default)]
pub struct AidexPassiveTracker {
    sensors: HashMap<String, SensorClockState>,
}

impl AidexPassiveTracker {
    pub fn new() -> Self {
        Self::default()
    }

    /// Process a passive `0x0059` payload for `sensor_id` observed at `seen_at_ms`.
    ///
    /// Returns only NEW (not yet emitted) `GlucoseEntry` items sorted oldest-first.
    pub fn ingest_payload(
        &mut self,
        sensor_id: &str,
        mfg_payload: &[u8],
        seen_at_ms: i64,
        rssi: i32,
        node_id: &str,
        node_name: &str,
    ) -> Vec<GlucoseEntry> {
        // El sensor manda además un anuncio corto, con la misma etiqueta y sin glucosa
        if mfg_payload.len() < 20 {
            return Vec::new();
        }
        let state = self.sensors.entry(sensor_id.to_string()).or_default();
        let (points, minute) = match decode_aidex_mfg_payload(mfg_payload) {
            Some(points) if !points.is_empty() => {
                let minute = points[0].minutes_from_start;
                (points, minute)
            }
            other => {
                if state.problem_logged_ms.is_none_or(|t| seen_at_ms - t >= PROBLEM_LOG_MS) {
                    let reason = if other.is_some() { "glucose value out of range" } else { "checksum mismatch" };
                    warn!(sensor_id, reason, payload = %hex(mfg_payload), "sensor heard, but no glucose could be read");
                    state.problem_logged_ms = Some(seen_at_ms);
                }
                return Vec::new();
            }
        };

        // No se sabe qué significa cada valor, así que no se descarta nada: queda en el log por si hay que investigar
        let status = mfg_payload[2];
        if status != state.last_status {
            info!(sensor_id, status, minute, "AiDEX status byte changed");
            state.last_status = status;
        }

        if let Some(highest) = state.highest_minute {
            if minute.saturating_add(5) < highest {
                info!(sensor_id, minute, highest, "sensor restarted its minute counter");
                *state = SensorClockState { last_status: status, ..Default::default() };
            } else if minute <= highest {
                return Vec::new();
            }
        }
        state.highest_minute = Some(minute);
        if minute < WARMUP_MINUTES {
            return Vec::new();
        }

        let Some(start_ms) = state.observe(minute, seen_at_ms) else {
            state.held.extend(points);
            return Vec::new();
        };
        let mut ready = std::mem::take(&mut state.held);
        ready.extend(points);
        ready.sort_by_key(|p| p.minutes_from_start);

        let device_label = if node_name.trim().is_empty() {
            format!("Nivela Mesh ({node_id})")
        } else {
            format!("Nivela Mesh ({})", node_name.trim())
        };

        let mut out = Vec::new();
        for p in ready {
            if p.minutes_from_start < WARMUP_MINUTES || !state.emitted_minutes.insert(p.minutes_from_start) {
                continue;
            }
            let ts_ms = (start_ms + i64::from(p.minutes_from_start) * 60_000).min(seen_at_ms);
            let date_string = DateTime::from_timestamp_millis(ts_ms)
                .map(|dt| dt.to_rfc3339())
                .unwrap_or_default();

            out.push(GlucoseEntry {
                id: format!("{sensor_id}#{}", p.minutes_from_start),
                entry_type: "sgv".into(),
                sgv: p.mgdl,
                date: ts_ms,
                date_string,
                direction: p.direction,
                delta: 0.0,
                device: device_label.clone(),
                sensor_id: sensor_id.to_string(),
                sensor_type: "aidex-x".into(),
                node_id: node_id.to_string(),
                rssi: Some(rssi),
                source: "mesh".into(),
            });
        }

        // Keep emitted set bounded (~24 hours of 1-min IDs)
        if state.emitted_minutes.len() > 1500 {
            let cutoff = minute.saturating_sub(1440);
            state.emitted_minutes.retain(|&m| m >= cutoff);
        }

        out
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    fn build_valid_mfg_payload(
        min_id: u16,
        mgdl: u16,
        trend_raw: i8,
        prev1_mgdl: Option<u16>,
        prev2_mgdl: Option<u16>,
    ) -> Vec<u8> {
        let mut data16 = [0u8; 16];
        data16[0..2].copy_from_slice(&min_id.to_le_bytes());
        data16[4] = trend_raw as u8;
        let bits: u16 = (mgdl & 0x03FF) | 0x8000;
        data16[5..7].copy_from_slice(&bits.to_le_bytes());
        data16[7] = 95;

        if let Some(p1) = prev1_mgdl {
            let b1: u16 = (p1 & 0x03FF) | 0x8000;
            data16[8..10].copy_from_slice(&b1.to_le_bytes());
            data16[10] = 92;
        }
        if let Some(p2) = prev2_mgdl {
            let b2: u16 = (p2 & 0x03FF) | 0x8000;
            data16[11..13].copy_from_slice(&b2.to_le_bytes());
            data16[13] = 90;
        }

        let seed = compute_adv_seed(&data16);
        let crc = crc32_normal(&data16, seed);
        let mut out = data16.to_vec();
        out.extend_from_slice(&crc.to_le_bytes());
        out
    }

    #[test]
    fn decodes_valid_aidex_mfg_payload_and_rejects_bad_crc() {
        let payload = build_valid_mfg_payload(200, 128, 15, Some(126), Some(125));
        let pts = decode_aidex_mfg_payload(&payload).expect("valid crc");
        assert_eq!(pts.len(), 3);
        assert_eq!(pts[0].minutes_from_start, 200);
        assert_eq!(pts[0].mgdl, 128);
        assert_eq!(pts[0].direction, "FortyFiveUp");
        assert_eq!(pts[1].minutes_from_start, 199);
        assert_eq!(pts[1].mgdl, 126);
        assert_eq!(pts[2].minutes_from_start, 198);
        assert_eq!(pts[2].mgdl, 125);

        let mut bad = payload.clone();
        bad[19] ^= 0xFF;
        assert!(decode_aidex_mfg_payload(&bad).is_none());
    }

    /// Anuncio real tomado de `aidexx/crc.cpp` de Juggluco (lote con bit 15 = 1).
    #[test]
    fn decodes_a_real_sensor_frame() {
        let frame = [
            0x60, 0x54, 0x01, 0x00, 0x1F, 0x5C, 0x80, 0x3E, 0x54, 0x80, 0x3A, 0x4E, 0x80, 0x36, 0x00, 0x00, 0x7E, 0xAE,
            0xDD, 0x01,
        ];
        let pts = decode_aidex_mfg_payload(&frame).expect("valid crc");
        assert_eq!(pts.iter().map(|p| (p.minutes_from_start, p.mgdl)).collect::<Vec<_>>(), [(21600, 92), (21599, 84), (21598, 78)]);
    }

    /// Anuncio real capturado de un AiDEX X revisión 3.0V (bit 15 = 0 en lecturas válidas).
    #[test]
    fn decodes_real_3v_sensor_frame_without_valid_bit() {
        let frame = [
            0xf0, 0x04, 0x00, 0x00, 0x04, 0x4b, 0x01, 0x64, 0x4a, 0x01, 0x64, 0x49, 0x01, 0x64, 0x00, 0x00, 0x74, 0x91,
            0x6d, 0xa7,
        ];
        let pts = decode_aidex_mfg_payload(&frame).expect("valid crc");
        assert_eq!(
            pts.iter().map(|p| (p.minutes_from_start, p.mgdl)).collect::<Vec<_>>(),
            [(1264, 331), (1263, 330), (1262, 329)]
        );
        assert_eq!(pts[0].quality, 100);
        assert_eq!(pts[0].direction, "Flat");
        assert_eq!(
            diagnose_aidex_mfg_payload(&frame),
            "CRC_OK min=1264 st=0 mgdl=331 valid=true bit15=0 q=100"
        );

        // Error/empty sentinel values (0 and 1023) with valid CRC are still rejected.
        for sentinel in [0u16, 1023u16] {
            let mut data16 = [0u8; 16];
            data16[0..2].copy_from_slice(&1264u16.to_le_bytes());
            data16[5..7].copy_from_slice(&sentinel.to_le_bytes());
            let crc = crc32_normal(&data16, compute_adv_seed(&data16));
            let mut out = data16.to_vec();
            out.extend_from_slice(&crc.to_le_bytes());
            assert_eq!(decode_aidex_mfg_payload(&out), Some(Vec::new()));
        }
    }

    const START: i64 = 1_800_000_000_000;

    /// Oye el minuto `m` con `late` segundos de retraso y devuelve `(minuto, mg/dL, error de hora en s)`.
    fn hear(t: &mut AidexPassiveTracker, m: u16, late: i64) -> Vec<(i64, i32, i64)> {
        let frame = build_valid_mfg_payload(m, 100 + m % 50, 0, Some(100 + (m - 1) % 50), Some(100 + (m - 2) % 50));
        t.ingest_payload("x22000DEMO1", &frame, START + (i64::from(m) * 60 + late) * 1000, -65, "pc1", "Laptop")
            .iter()
            .map(|e| {
                let minute: i64 = e.id.rsplit_once('#').unwrap().1.parse().unwrap();
                (minute, e.sgv, (e.date - START) / 1000 - minute * 60)
            })
            .collect()
    }

    #[test]
    fn first_minute_waits_for_the_second_and_repeats_are_ignored() {
        let mut t = AidexPassiveTracker::new();
        assert!(hear(&mut t, 200, 40).is_empty());
        assert!(hear(&mut t, 200, 50).is_empty());
        // Con el segundo minuto salen también los anteriores, todos con la hora buena
        assert_eq!(hear(&mut t, 201, 2), [(198, 148, 2), (199, 149, 2), (200, 100, 2), (201, 101, 2)]);
        assert!(hear(&mut t, 201, 10).is_empty());
    }

    #[test]
    fn missed_ads_do_not_shift_the_clock() {
        let mut t = AidexPassiveTracker::new();
        hear(&mut t, 200, 5);
        hear(&mut t, 201, 1);
        for (m, late) in [(205, 50), (206, 1), (207, 58), (240, 45), (241, 3)] {
            for (minute, _, error) in hear(&mut t, m, late) {
                assert!(error.abs() <= 3 || m == 240, "minuto {minute}: error de {error} s");
            }
        }
    }

    #[test]
    fn warmup_is_skipped_and_a_restarted_sensor_starts_over() {
        let mut t = AidexPassiveTracker::new();
        for m in [5, 58, 59] {
            assert!(hear(&mut t, m, 1).is_empty());
        }
        hear(&mut t, 60, 1);
        assert_eq!(hear(&mut t, 61, 1).iter().map(|r| r.0).collect::<Vec<_>>(), [60, 61]);
        hear(&mut t, 5000, 1);
        assert!(hear(&mut t, 70, 1).is_empty());
        assert_eq!(hear(&mut t, 71, 1).iter().map(|r| r.0).collect::<Vec<_>>(), [68, 69, 70, 71]);
    }

    #[test]
    fn host_clock_jump_recovers() {
        let mut t = AidexPassiveTracker::new();
        hear(&mut t, 200, 1);
        hear(&mut t, 201, 1);
        // El reloj de este equipo se adelanta una hora (p. ej. una Raspberry sin RTC al sincronizar)
        assert!(hear(&mut t, 202, 3600).is_empty());
        assert!(hear(&mut t, 203, 3601).iter().all(|r| r.2 == 3600));
    }
}
