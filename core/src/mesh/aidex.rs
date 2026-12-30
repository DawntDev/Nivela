//! Pone hora a la glucosa que los AiDEX X / LinX publican en su anuncio (`0x0059`), sin conectarse al sensor.

use std::collections::{HashMap, HashSet, VecDeque};

use tracing::{info, warn};

use super::spool::GlucoseEntry;
use super::hex;
use crate::drivers::aidex_x::{aidex_passive_points, AidexPassivePoint};
use crate::model::direction_from_rate;

/// Durante la primera hora el sensor se está asentando y sus valores no son fiables.
const WARMUP_MINUTES: u16 = 60;
/// Minutos de historia con los que se calcula la hora de inicio del sensor.
const CLOCK_WINDOW_MINUTES: u16 = 30;
/// Un anuncio se repite como mucho durante un minuto. Un desfase mayor es un salto de reloj de este equipo.
const CLOCK_JUMP_MS: i64 = 90_000;
/// Cada cuánto se repite en el log que un sensor se oye pero no da glucosa.
const PROBLEM_LOG_MS: i64 = 600_000;

#[derive(Debug, Default)]
struct SensorClockState {
    /// Por cada minuto nuevo: `(minuto, hora en que se oyó − minuto)`. Un anuncio nunca llega antes de medirse,
    /// así que el menor desfase es el que más se acerca a la hora real de inicio.
    anchors: VecDeque<(u16, i64)>,
    highest_minute: Option<u16>,
    emitted_minutes: HashSet<u16>,
    /// Lecturas del primer minuto oído: esperan al segundo, porque con uno solo la hora puede fallar casi un minuto.
    held: Vec<AidexPassivePoint>,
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
        let (points, minute) = match aidex_passive_points(mfg_payload) {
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

        let mut out = Vec::new();
        for p in ready {
            if p.minutes_from_start < WARMUP_MINUTES || !state.emitted_minutes.insert(p.minutes_from_start) {
                continue;
            }
            let time_ms = (start_ms + i64::from(p.minutes_from_start) * 60_000).min(seen_at_ms);
            let direction = p.rate_mgdl_per_min.map_or_else(|| "NONE".into(), |rate| direction_from_rate(f64::from(rate)));
            out.push(GlucoseEntry::from_mesh(
                sensor_id,
                p.minutes_from_start.into(),
                p.mgdl,
                time_ms,
                direction,
                rssi,
                node_id,
                node_name,
            ));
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
    use crate::drivers::aidex_x::{aidex_crc32_normal, aidex_diagnose_mfg_payload};

    fn with_crc(data16: [u8; 16]) -> Vec<u8> {
        let sum = data16.chunks_exact(4).fold(0u32, |acc, w| acc.wrapping_add(u32::from_le_bytes(w.try_into().unwrap())));
        let mut out = data16.to_vec();
        out.extend_from_slice(&aidex_crc32_normal(out.clone(), sum % 0x007F_A777).to_le_bytes());
        out
    }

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

        with_crc(data16)
    }

    #[test]
    fn decodes_valid_aidex_mfg_payload_and_rejects_bad_crc() {
        let payload = build_valid_mfg_payload(200, 128, 15, Some(126), Some(125));
        let pts = aidex_passive_points(&payload).expect("valid crc");
        assert_eq!(pts.len(), 3);
        assert_eq!(pts[0].minutes_from_start, 200);
        assert_eq!(pts[0].mgdl, 128);
        assert_eq!(direction_from_rate(pts[0].rate_mgdl_per_min.unwrap().into()), "FortyFiveUp");
        assert_eq!(pts[1].minutes_from_start, 199);
        assert_eq!(pts[1].mgdl, 126);
        assert_eq!(pts[2].minutes_from_start, 198);
        assert_eq!(pts[2].mgdl, 125);

        let mut bad = payload.clone();
        bad[19] ^= 0xFF;
        assert!(aidex_passive_points(&bad).is_none());
    }

    /// Anuncio real tomado de `aidexx/crc.cpp` de Juggluco (lote con bit 15 = 1).
    #[test]
    fn decodes_a_real_sensor_frame() {
        let frame = [
            0x60, 0x54, 0x01, 0x00, 0x1F, 0x5C, 0x80, 0x3E, 0x54, 0x80, 0x3A, 0x4E, 0x80, 0x36, 0x00, 0x00, 0x7E, 0xAE,
            0xDD, 0x01,
        ];
        let pts = aidex_passive_points(&frame).expect("valid crc");
        assert_eq!(pts.iter().map(|p| (p.minutes_from_start, p.mgdl)).collect::<Vec<_>>(), [(21600, 92), (21599, 84), (21598, 78)]);
    }

    /// Anuncio real capturado de un AiDEX X revisión 3.0V (bit 15 = 0 en lecturas válidas).
    #[test]
    fn decodes_real_3v_sensor_frame_without_valid_bit() {
        let frame = [
            0xf0, 0x04, 0x00, 0x00, 0x04, 0x4b, 0x01, 0x64, 0x4a, 0x01, 0x64, 0x49, 0x01, 0x64, 0x00, 0x00, 0x74, 0x91,
            0x6d, 0xa7,
        ];
        let pts = aidex_passive_points(&frame).expect("valid crc");
        assert_eq!(
            pts.iter().map(|p| (p.minutes_from_start, p.mgdl)).collect::<Vec<_>>(),
            [(1264, 331), (1263, 330), (1262, 329)]
        );
        assert_eq!(pts[0].quality, 100);
        assert_eq!(pts[0].rate_mgdl_per_min, Some(0.4));
        assert_eq!(
            aidex_diagnose_mfg_payload(frame.to_vec()),
            "CRC_OK min=1264 st=0 mgdl=331 valid=true bit15=0 q=100"
        );

        // Error/empty sentinel values (0 and 1023) with valid CRC are still rejected.
        for sentinel in [0u16, 1023u16] {
            let mut data16 = [0u8; 16];
            data16[0..2].copy_from_slice(&1264u16.to_le_bytes());
            data16[5..7].copy_from_slice(&sentinel.to_le_bytes());
            assert_eq!(aidex_passive_points(&with_crc(data16)), Some(Vec::new()));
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
