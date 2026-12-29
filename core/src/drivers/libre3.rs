//! FreeStyle Libre 3 / 3+ & Lingo BLE realtime packet decoders ported from Juggluco
//! (`app/Common/src/main/cpp/libre3/{bluetooth.cpp, lingo_realtime.c}`),
//! plus C-FFI bindings for wrapping the white-box security tables (`libre3/process/libre3_app_core.h`).

use crate::model::direction_from_rate;

pub const LINGO_REALTIME_LEN: usize = 51;
pub const LINGO_ANALYTE_INACTIVE: u8 = 0;
pub const LINGO_ANALYTE_GLUCOSE: u8 = 1;

/// Decoded Libre 3 `struct oneminute` realtime notification (`libre3/bluetooth.cpp`).
#[derive(Debug, Clone, PartialEq, uniffi::Record)]
pub struct Libre3OneMinute {
    pub life_count: u16,
    pub timestamp_secs: i64,
    pub reading_mgdl: u16,
    pub uncapped_current_mgdl: u16,
    pub rate_of_change: i16,
    pub rate_mgdl_per_min: f32,
    pub esa_duration: u16,
    pub projected_glucose: u16,
    pub historical_life_count: u16,
    pub historical_reading_mgdl: u16,
    pub uncapped_historic_mgdl: u16,
    pub trend: u8,
    pub direction: String,
    pub temperature_raw: u16,
    pub valid: bool,
}

/// Decoded 51-byte Lingo / Libre 3+ realtime analyte frame (`lingo_parse_realtime` in `lingo_realtime.c`).
#[derive(Debug, Clone, PartialEq, uniffi::Record)]
pub struct LingoRealtime {
    pub life_count: u16,
    pub historic_life_count: u16,
    pub channel0_type: u8,
    pub channel1_type: u8,
    pub glucose_valid: bool,
    pub glucose_mgdl: u16,
    pub rate_of_change: i16,
    pub trend: u8,
    pub historic_valid: bool,
    pub historic_mgdl: u16,
    pub uncapped_glucose_valid: bool,
    pub uncapped_glucose_mgdl: u16,
    pub uncapped_historic_valid: bool,
    pub uncapped_historic_mgdl: u16,
    pub temperature_valid: bool,
    pub temperature_centi: u16,
}

fn rd_u16(b: &[u8]) -> u16 {
    u16::from_le_bytes([b[0], b[1]])
}

/// Convert Libre 3 trend code (1..=5) to approximate rate of change (`trend2rate` in `bluetooth.cpp`).
#[uniffi::export]
pub fn libre3_trend_to_rate(trend: u8) -> Option<f32> {
    if (1..=5).contains(&trend) {
        Some((f32::from(trend) - 3.0) * 1.3)
    } else {
        None
    }
}

/// Parse a decrypted Libre 3 `oneminute` realtime frame (>= 21 bytes).
#[uniffi::export]
pub fn libre3_parse_one_minute(plain: Vec<u8>, sensor_start_secs: i64) -> Option<Libre3OneMinute> {
    if plain.len() < 21 {
        return None;
    }
    let life_count = rd_u16(&plain[0..2]);
    let reading_mgdl = rd_u16(&plain[2..4]);
    let rate_of_change = rd_u16(&plain[4..6]) as i16;
    let esa_duration = rd_u16(&plain[6..8]);
    let projected_glucose = rd_u16(&plain[8..10]);
    let historical_life_count = rd_u16(&plain[10..12]);
    let historical_reading_mgdl = rd_u16(&plain[12..14]);
    let trend = plain[14] & 0x07;
    let uncapped_current_mgdl = rd_u16(&plain[15..17]);
    let uncapped_historic_mgdl = rd_u16(&plain[17..19]);
    let temperature_raw = rd_u16(&plain[19..21]);

    let rate_f = if rate_of_change != i16::MIN {
        f32::from(rate_of_change) / 100.0
    } else {
        libre3_trend_to_rate(trend).unwrap_or(0.0)
    };
    let effective = if uncapped_current_mgdl > 0 {
        uncapped_current_mgdl
    } else {
        reading_mgdl
    };

    Some(Libre3OneMinute {
        life_count,
        timestamp_secs: sensor_start_secs + i64::from(life_count) * 60,
        reading_mgdl,
        uncapped_current_mgdl,
        rate_of_change,
        rate_mgdl_per_min: rate_f,
        esa_duration,
        projected_glucose,
        historical_life_count,
        historical_reading_mgdl,
        uncapped_historic_mgdl,
        trend,
        direction: direction_from_rate(f64::from(rate_f)),
        temperature_raw,
        valid: (39..=501).contains(&effective),
    })
}

/// Parse a decrypted 51-byte Lingo / Libre 3+ realtime frame (`lingo_parse_realtime`).
#[uniffi::export]
pub fn libre3_parse_lingo_realtime(plain: Vec<u8>) -> Option<LingoRealtime> {
    if plain.len() != LINGO_REALTIME_LEN {
        return None;
    }

    let life_count = rd_u16(&plain[0..2]);
    let historic_life_count = rd_u16(&plain[2..4]);
    let typemap = plain[34];
    let channel0_type = typemap & 0x0F;
    let channel1_type = (typemap >> 4) & 0x0F;

    let mut out = LingoRealtime {
        life_count,
        historic_life_count,
        channel0_type,
        channel1_type,
        glucose_valid: false,
        glucose_mgdl: 0,
        rate_of_change: -32768,
        trend: 0,
        historic_valid: false,
        historic_mgdl: 0,
        uncapped_glucose_valid: false,
        uncapped_glucose_mgdl: 0,
        uncapped_historic_valid: false,
        uncapped_historic_mgdl: 0,
        temperature_valid: false,
        temperature_centi: 0,
    };

    for ch in 0..2usize {
        let ch_type = if ch == 0 { channel0_type } else { channel1_type };
        if ch_type != LINGO_ANALYTE_GLUCOSE {
            continue;
        }
        let start = 4 + ch * 15;
        let capped = rd_u16(&plain[start..start + 2]);
        if (capped & 0x8000) == 0 {
            out.glucose_valid = true;
            out.glucose_mgdl = capped & 0x0FFF;
        }
        out.rate_of_change = rd_u16(&plain[start + 2..start + 4]) as i16;
        let trend = plain[start + 10] & 0x07;
        out.trend = if trend <= 5 { trend } else { 0 };

        let hist = rd_u16(&plain[start + 8..start + 10]);
        if (hist & 0x8000) == 0 {
            out.historic_valid = true;
            out.historic_mgdl = hist & 0x0FFF;
        }
        let unc = rd_u16(&plain[start + 11..start + 13]);
        if (unc & 0x8000) == 0 {
            out.uncapped_glucose_valid = true;
            out.uncapped_glucose_mgdl = unc & 0x0FFF;
        }
        let unch = rd_u16(&plain[start + 13..start + 15]);
        if (unch & 0x8000) == 0 {
            out.uncapped_historic_valid = true;
            out.uncapped_historic_mgdl = unch & 0x0FFF;
        }
        break;
    }

    let temp = rd_u16(&plain[37..39]);
    if temp != 0x8000 {
        out.temperature_valid = true;
        out.temperature_centi = temp;
    }

    Some(out)
}

/// C-FFI bindings to Juggluco's white-box Libre 3 security core (`libre3/process/libre3_app_core.h`).
/// Linked when building `nivela-core` with `--features libre3-whitebox-ffi`.
#[cfg(feature = "libre3-whitebox-ffi")]
pub mod whitebox_ffi {
    use core::ffi::c_void;

    extern "C" {
        pub fn l3_app_core_authorization_scratch_size() -> usize;
        pub fn l3_app_core_derive_root82_into(
            app_scalar35: *const u8,
            ephemeral_private32: *const u8,
            patch_certificate_public65: *const u8,
            patch_ephemeral_public65: *const u8,
            scratch: *mut c_void,
            scratch_size: usize,
            out82: *mut u8,
            stage_out: *mut u32,
        ) -> i32;
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    fn unhex(s: &str) -> Vec<u8> {
        (0..s.len())
            .step_by(2)
            .map(|i| u8::from_str_radix(&s[i..i + 2], 16).unwrap())
            .collect()
    }

    #[test]
    fn golden_lingo_realtime_matches_all_10_real_captured_vectors() {
        // 4 real warm-up frames from app/Common/src/main/cpp/libre3/lingo_realtime_test.c
        let warmup = [
            ("01000000008000800000ffff00800800800080208000800000ffff0080082080008010000000806d00110cba49680f00080000", 1u16),
            ("02000000008000800000ffff00800800800080208000800000ffff00800820800080100000008070000807b1494f0e00000000", 2),
            ("03000000008000800000ffff00800800800080208000800000ffff00800820800080100000008070001606ec491c0e00000000", 3),
            ("04000000008000800000ffff00800800800080008000800000ffff0080080080008010000000807000d805fe490d0e00000000", 4),
        ];
        for (hex, expected_lc) in warmup {
            let r = libre3_parse_lingo_realtime(unhex(hex)).unwrap();
            assert_eq!(r.life_count, expected_lc);
            assert_eq!(r.channel0_type, LINGO_ANALYTE_INACTIVE);
            assert_eq!(r.channel1_type, LINGO_ANALYTE_GLUCOSE);
            assert!(!r.glucose_valid);
            assert!(!r.temperature_valid);
        }

        // 2 real warmed-up frames decoding to 201 mg/dL (matching official Lingo app)
        for (hex, expected_lc) in [
            ("3a002800008000800000ffff00800800800080c94000800000ffff008008c9000080100000d30c7000b808764de60e00000000", 58u16),
            ("3f002d00008000800000ffff00800800800080c94000800000ffff008008d0000080100000b90c70000109e14ced0e00000000", 63),
        ] {
            let r = libre3_parse_lingo_realtime(unhex(hex)).unwrap();
            assert_eq!(r.life_count, expected_lc);
            assert!(r.glucose_valid);
            assert_eq!(r.glucose_mgdl, 201);
        }

        // 5 real rate/trend frames from lingo_realtime_test.c
        let trends = [
            ("0938F5370080EDFF0000FFFF00800B008000809D00EDFF0000283C9C000B9D009C0010000000806E0024074F48091100080000", -19i16, 3u8),
            ("4438313800808EFF0000FFFF00800A0080008089008EFF0000E02EAC000A8900AC001000000F0C7000C90609495D1000000000", -114, 2),
            ("49383638008034FF0000FFFF00800900800080780034FF0000C422A300097800A300100000100C710063060F49E70F00000000", -204, 1),
            ("BB3AA73A008000010000FFFF00800D008000809E0000010000904C63000D9E006300100000040B70004F052243F41100000000", 256, 5),
            ("473B333B008000800000FFFF00800B008000809B0000800000FFFFC3000B9B00C300100000320C7100F007D3497C1100000000", -32768, 3),
        ];
        for (hex, exp_rate, exp_trend) in trends {
            let r = libre3_parse_lingo_realtime(unhex(hex)).unwrap();
            assert_eq!(r.rate_of_change, exp_rate);
            assert_eq!(r.trend, exp_trend);
        }
    }

    #[test]
    fn golden_libre3_one_minute_packet() {
        let mut p = vec![0u8; 29];
        p[0..2].copy_from_slice(&120u16.to_le_bytes()); // lifeCount = 120
        p[2..4].copy_from_slice(&134u16.to_le_bytes()); // readingMgDl = 134
        p[4..6].copy_from_slice(&150i16.to_le_bytes()); // +1.50 mg/dL/min
        p[14] = 4; // trend = 4
        p[15..17].copy_from_slice(&136u16.to_le_bytes()); // uncappedCurrentMgDl = 136
        let r = libre3_parse_one_minute(p, 1_760_000_000).unwrap();
        assert!(r.valid);
        assert_eq!(r.reading_mgdl, 134);
        assert_eq!(r.uncapped_current_mgdl, 136);
        assert_eq!(r.direction, "FortyFiveUp");
    }
}
