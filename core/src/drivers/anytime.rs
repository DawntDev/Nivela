// SPDX-License-Identifier: GPL-3.0-or-later
//! Yuwell Anytime CT2 / CT3 / CT4 / CT5 wire-format builders & record parsers (ported from Glucy/JugglucoNG).

use serde::{Deserialize, Serialize};

pub const ANYTIME_SERVICE_PRIMARY_UUID: &str = "00001000-1212-efde-1523-785feabcd123";
pub const ANYTIME_SERVICE_LEGACY_CT2_UUID: &str = "0000fff0-0000-1000-8000-00805f9b34fb";

pub const RX_PUSH_GLUCOSE: u8 = 0x07;
pub const RX_PULL_GLUCOSE: u8 = 0x08;
pub const RX_COMPUTED_GLUCOSE: u8 = 0x0C;

#[derive(Debug, Clone, PartialEq, Serialize, Deserialize, uniffi::Record)]
pub struct AnytimeRawRecord {
    pub index_in_packet: u32,
    pub glucose_id: u16,
    pub ib_na: f32,
    pub iw_na: f32,
    pub temperature_c: f32,
}

#[derive(Debug, Clone, PartialEq, Serialize, Deserialize, uniffi::Record)]
pub struct AnytimeComputedRecord {
    pub glucose_id: u16,
    pub hypo_early_warn_minutes: u8,
    pub hyper_early_warn_minutes: u8,
    pub ib_na: f32,
    pub iw_na: f32,
    pub temperature_c: f32,
    pub glu_mmol: f32,
    pub glu_mgdl: i32,
    pub reference_bg_mmol: f32,
    pub error_code: u8,
    pub trend: u8,
    pub warn_code: u8,
    pub has_glucose: bool,
}

/// 8-bit wrapping sum of bytes.
#[uniffi::export]
pub fn anytime_sum(bytes: Vec<u8>) -> u8 {
    bytes.into_iter().fold(0u8, |acc, b| acc.wrapping_add(b))
}

/// Verify trailing 8-bit sum byte.
#[uniffi::export]
pub fn anytime_verify_sum(bytes: Vec<u8>) -> bool {
    if bytes.len() < 2 {
        return false;
    }
    let last = *bytes.last().unwrap();
    let calc = bytes[..bytes.len() - 1]
        .iter()
        .fold(0u8, |acc, &b| acc.wrapping_add(b));
    calc == last
}

/// Parse CT3 9-byte (+8-byte continuation) raw current records (`0x07` / `0x08`).
#[uniffi::export]
pub fn anytime_parse_raw_records(bytes: Vec<u8>) -> Vec<AnytimeRawRecord> {
    if bytes.len() < 9 || (bytes[0] != RX_PUSH_GLUCOSE && bytes[0] != RX_PULL_GLUCOSE) {
        return Vec::new();
    }
    let mut out = Vec::new();
    let mut offset = 1usize;
    let mut idx = 0u32;
    while offset + 8 <= bytes.len() {
        let id = u16::from_le_bytes([bytes[offset], bytes[offset + 1]]);
        let ib = (bytes[offset + 2] as f32) + (bytes[offset + 3] as f32) / 100.0;
        let iw = (bytes[offset + 4] as f32) + (bytes[offset + 5] as f32) / 100.0;
        let temp = (bytes[offset + 6] as i32 - 40) as f32 + (bytes[offset + 7] as f32) / 100.0;
        out.push(AnytimeRawRecord {
            index_in_packet: idx,
            glucose_id: id,
            ib_na: ib,
            iw_na: iw,
            temperature_c: temp,
        });
        offset += 8;
        idx += 1;
    }
    out
}

/// Parse a 19-byte computed-glucose record (`0x0C`).
#[uniffi::export]
pub fn anytime_parse_computed_record(bytes: Vec<u8>) -> Option<AnytimeComputedRecord> {
    if bytes.len() < 19 || bytes[0] != RX_COMPUTED_GLUCOSE {
        return None;
    }
    let glucose_id = u16::from_le_bytes([bytes[1], bytes[2]]);
    let ib_na = (bytes[5] as f32) + (bytes[6] as f32) / 100.0;
    let iw_na = (bytes[7] as f32) + (bytes[8] as f32) / 100.0;
    let temperature_c = (bytes[9] as i32 - 40) as f32 + (bytes[10] as f32) / 100.0;
    let glu_mmol = (bytes[11] as f32) + (bytes[12] as f32) / 100.0;
    let glu_mgdl = (glu_mmol * 18.0 + 0.5) as i32;
    let reference_bg_mmol = (bytes[13] as f32) + (bytes[14] as f32) / 10.0;
    Some(AnytimeComputedRecord {
        glucose_id,
        hypo_early_warn_minutes: bytes[3],
        hyper_early_warn_minutes: bytes[4],
        ib_na,
        iw_na,
        temperature_c,
        glu_mmol,
        glu_mgdl,
        reference_bg_mmol,
        error_code: bytes[15],
        trend: bytes[16],
        warn_code: bytes[17],
        has_glucose: bytes[11] != 0 || bytes[12] != 0,
    })
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn anytime_sum_raw_and_computed() {
        let mut cmd = vec![0x05, 0x55, 0xAA];
        cmd.push(anytime_sum(cmd.clone()));
        assert!(anytime_verify_sum(cmd));

        let raw_pkt = vec![RX_PUSH_GLUCOSE, 0x10, 0x00, 12, 34, 45, 67, 76, 50];
        let recs = anytime_parse_raw_records(raw_pkt);
        assert_eq!(recs.len(), 1);
        assert_eq!(recs[0].glucose_id, 16);
        assert!((recs[0].temperature_c - 36.5).abs() < 0.01);

        let mut comp = vec![0u8; 19];
        comp[0] = RX_COMPUTED_GLUCOSE;
        comp[1..3].copy_from_slice(&100u16.to_le_bytes());
        comp[9] = 76; // 36 C
        comp[10] = 20;
        comp[11] = 6; // 6.50 mmol/L = 117 mg/dL
        comp[12] = 50;
        let parsed = anytime_parse_computed_record(comp).unwrap();
        assert!(parsed.has_glucose);
        assert_eq!(parsed.glu_mgdl, 117);
        assert!((parsed.temperature_c - 36.2).abs() < 0.01);
    }
}
