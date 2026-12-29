//! Accu-Chek SmartGuide BLE protocol decoder ported directly from Juggluco
//! (`app/Common/src/main/cpp/accu/{shortfloat.hpp, java.cpp}`).

use crate::model::direction_from_rate;

/// Minimum byte length of an `AccuData` measurement notification (`sizeof(AccuData)` = 13 bytes).
pub const ACCU_DATA_LEN: usize = 13;

/// Decoded outcome from an Accu-Chek SmartGuide CGM measurement notification.
#[derive(Debug, Clone, PartialEq, uniffi::Enum)]
pub enum AccuPacketOutcome {
    Reading {
        minutes_from_start: u16,
        timestamp_secs: i64,
        mgdl: i32,
        mgdl_exact: f32,
        rate_mgdl_per_min: f32,
        direction: String,
        quality: u8,
    },
    LowSentinel {
        minutes_from_start: u16,
        timestamp_secs: i64,
        mgdl: i32,
    },
    SensorError {
        minutes_from_start: u16,
    },
    InvalidPacket,
}

/// Decode IEEE-11073 16-bit SFLOAT (`shortfloat.hpp`):
/// low 12 bits = signed mantissa, high 4 bits = signed base-10 exponent.
#[uniffi::export]
pub fn accu_decode_short_float(whole: u16) -> f32 {
    match whole {
        0x07FE => f32::INFINITY,
        0x0802 => f32::NEG_INFINITY,
        0x07FF | 0x0800 | 0x0801 => f32::NAN,
        _ => {
            // Sign-extend 12-bit mantissa
            let raw_m = (whole & 0x0FFF) as i16;
            let mantissa = if raw_m & 0x0800 != 0 {
                raw_m | !0x0FFF
            } else {
                raw_m
            };
            // Sign-extend 4-bit exponent
            let raw_e = ((whole >> 12) & 0x000F) as i8;
            let exponent = if raw_e & 0x08 != 0 {
                raw_e | !0x0F
            } else {
                raw_e
            };
            (f32::from(mantissa)) * 10.0_f32.powi(i32::from(exponent))
        }
    }
}

/// Build the 5-byte `indexCmd` (`accuAskValues`) written to request readings starting from `ask_index`.
///
/// Mirrors `int askindex = last >= 0 ? (last + 5) : 60;` in `accu/java.cpp`.
#[uniffi::export]
pub fn accu_build_ask_values_cmd(last_index: Option<i32>) -> Vec<u8> {
    let ask_index: u16 = match last_index {
        Some(last) if last >= 0 => (last + 5).clamp(0, u16::MAX as i32) as u16,
        _ => 60,
    };
    let le = ask_index.to_le_bytes();
    vec![0x01, 0x03, 0x01, le[0], le[1]]
}

/// Parse the 7-byte `StartBytes` payload from characteristic `00002aa9-0000-1000-8000-00805f9b34fb`
/// (`accuSetStartTime`) and return the sensor start epoch in seconds.
#[uniffi::export]
pub fn accu_parse_start_time(payload: Vec<u8>, now_secs: i64) -> Option<i64> {
    if payload.len() < 7 {
        return None;
    }
    let min_back = u16::from_le_bytes([payload[0], payload[1]]);
    Some(now_secs - i64::from(min_back) * 60)
}

/// Decode a raw Accu-Chek SmartGuide measurement notification (`accuProcessData`).
#[uniffi::export]
pub fn accu_decode_measurement(
    payload: Vec<u8>,
    sensor_start_secs: i64,
    now_secs: i64,
    last_index: Option<i32>,
    last_mgdl: Option<i32>,
) -> AccuPacketOutcome {
    if payload.len() < ACCU_DATA_LEN {
        return AccuPacketOutcome::InvalidPacket;
    }

    let min = u16::from_le_bytes([payload[4], payload[5]]);

    // Standard glucose measurement header: [0x0D, 0x43]
    if payload[0] == 0x0D && payload[1] == 0x43 {
        let mgdl_raw = u16::from_le_bytes([payload[2], payload[3]]);
        let trend_raw = u16::from_le_bytes([payload[7], payload[8]]);
        let quality = payload[9];

        let mgdl_exact = accu_decode_short_float(mgdl_raw);
        if !mgdl_exact.is_finite() {
            return AccuPacketOutcome::SensorError {
                minutes_from_start: min,
            };
        }
        let rate = accu_decode_short_float(trend_raw);
        let rate_clean = if rate.is_finite() { rate } else { 0.0 };
        let mut event_time = sensor_start_secs + i64::from(min) * 60;
        if event_time > now_secs {
            event_time = now_secs;
        }
        return AccuPacketOutcome::Reading {
            minutes_from_start: min,
            timestamp_secs: event_time,
            mgdl: mgdl_exact.round() as i32,
            mgdl_exact,
            rate_mgdl_per_min: rate_clean,
            direction: direction_from_rate(f64::from(rate_clean)),
            quality,
        };
    }

    // Sensor error frame: 0E C3 FF 07 <min:2> ?? ?? FF 07 FF 07 ...
    if payload[0] == 0x0E && payload[1] == 0xC3 {
        let is_ff07 = |off: usize| payload.get(off..off + 2) == Some(&[0xFF, 0x07]);
        if is_ff07(2) && is_ff07(8) && is_ff07(10) {
            return AccuPacketOutcome::SensorError {
                minutes_from_start: min,
            };
        }
    }

    // Out-of-range low sentinel (<40 mg/dL): 15-byte frame starting with [0x0F, 0xE3, 0x02, 0x08]
    if payload.len() == 15
        && payload[0..4] == [0x0F, 0xE3, 0x02, 0x08]
        && payload[6..9] == [0x08, 0x02, 0x40]
    {
        if let (Some(prev_id), Some(prev_mgdl)) = (last_index, last_mgdl) {
            let diff = i32::from(min) - prev_id;
            if (5..30).contains(&diff) && prev_mgdl < 120 {
                return AccuPacketOutcome::LowSentinel {
                    minutes_from_start: min,
                    timestamp_secs: sensor_start_secs + i64::from(min) * 60,
                    mgdl: 39,
                };
            }
        }
        return AccuPacketOutcome::SensorError {
            minutes_from_start: min,
        };
    }

    AccuPacketOutcome::SensorError {
        minutes_from_start: min,
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn golden_short_float_matches_cpp_bitfields() {
        // 115 mg/dL: mantissa = 115 (0x073), exponent = 0 -> 0x0073
        assert_eq!(accu_decode_short_float(0x0073), 115.0);
        // -1.2 mg/dL/min: mantissa = -12 (0xFF4), exponent = -1 (0xF) -> 0xFFF4
        assert!((accu_decode_short_float(0xFFF4) - (-1.2)).abs() < 1e-5);
        // +2.5 mg/dL/min: mantissa = 25 (0x019), exponent = -1 (0xF) -> 0xF019
        assert!((accu_decode_short_float(0xF019) - 2.5).abs() < 1e-5);
        // IEEE-11073 special sentinels
        assert!(accu_decode_short_float(0x07FF).is_nan());
        assert!(accu_decode_short_float(0x0800).is_nan());
        assert!(accu_decode_short_float(0x07FE).is_infinite());
        assert!(accu_decode_short_float(0x0802).is_sign_negative());
    }

    #[test]
    fn golden_accu_measurement_error_low_and_commands() {
        let start_secs = 1_757_000_000_i64;
        let now_secs = start_secs + 500 * 60;

        // Normal reading: 124 mg/dL (0x007C), min = 120 (0x0078), rate = +1.5 (0xF00F), quality = 98
        let normal = vec![
            0x0D, 0x43, 0x7C, 0x00, 0x78, 0x00, 0x02, 0x0F, 0xF0, 98, 0x00, 0x00, 0x00,
        ];
        match accu_decode_measurement(normal, start_secs, now_secs, None, None) {
            AccuPacketOutcome::Reading {
                minutes_from_start,
                mgdl,
                direction,
                quality,
                ..
            } => {
                assert_eq!(minutes_from_start, 120);
                assert_eq!(mgdl, 124);
                assert_eq!(direction, "FortyFiveUp");
                assert_eq!(quality, 98);
            }
            other => panic!("unexpected outcome: {other:?}"),
        }

        // Exact captured error frame from app/Common/src/main/cpp/accu/java.cpp line 118
        let err_frame = vec![
            0x0E, 0xC3, 0xFF, 0x07, 0xAF, 0x46, 0x08, 0x02, 0xFF, 0x07, 0xFF, 0x07, 0xEA, 0x5C,
        ];
        assert_eq!(
            accu_decode_measurement(err_frame, start_secs, now_secs, None, None),
            AccuPacketOutcome::SensorError {
                minutes_from_start: 0x46AF
            }
        );

        // Exact captured low sentinel frame from accu/java.cpp line 159
        // min = 0x15E5 = 5605; with last_index = 5600 (diff = 5) and last_mgdl = 62 (<120) -> LowSentinel 39 mg/dL
        let low_frame = vec![
            0x0F, 0xE3, 0x02, 0x08, 0xE5, 0x15, 0x08, 0x02, 0x40, 0xF0, 0xFF, 0x38, 0x00, 0x64,
            0x27,
        ];
        assert_eq!(
            accu_decode_measurement(low_frame, start_secs, now_secs + 6000 * 60, Some(5600), Some(62)),
            AccuPacketOutcome::LowSentinel {
                minutes_from_start: 0x15E5,
                timestamp_secs: start_secs + 0x15E5 * 60,
                mgdl: 39,
            }
        );

        // accuAskValues command: initial (None -> 60 = 0x003C) and incremental (100 -> 105 = 0x0069)
        assert_eq!(accu_build_ask_values_cmd(None), vec![0x01, 0x03, 0x01, 0x3C, 0x00]);
        assert_eq!(accu_build_ask_values_cmd(Some(100)), vec![0x01, 0x03, 0x01, 0x69, 0x00]);

        // Exact captured StartBytes from accu/java.cpp line 289: 9A 12 00 02 00 52 8B -> minback = 0x129A = 4762
        let start_bytes = vec![0x9A, 0x12, 0x00, 0x02, 0x00, 0x52, 0x8B];
        assert_eq!(
            accu_parse_start_time(start_bytes, 1_760_000_000),
            Some(1_760_000_000 - 4762 * 60)
        );
    }
}
