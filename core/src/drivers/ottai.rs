// SPDX-License-Identifier: GPL-3.0-or-later
//! Ottai M8 / X1 (SyAi) BLE payload framing & 8/9-byte record parser (ported from Glucy/JugglucoNG).

use serde::{Deserialize, Serialize};

pub const OTTAI_AUTH_SERVICE_UUID: &str = "e06e1d43-1319-4ebf-94b0-5b0e5313b1f4";
pub const OTTAI_HEADER_SIZE: usize = 8;

#[derive(Debug, Clone, PartialEq, Serialize, Deserialize, uniffi::Record)]
pub struct OttaiRecord {
    pub data_no: u16,
    pub voltage: u8,
    pub runtime_sec: u32,
    pub raw_current: u16,
    pub temperature_c: f64,
    pub sane: bool,
    pub is_average_tick: bool,
}

fn parse_12b_record(rec: &[u8; 12]) -> OttaiRecord {
    let data_no = u16::from_le_bytes([rec[2], rec[3]]);
    let voltage = rec[4];
    // Confirmed mixed-endian runtime: (b5<<16) | (b7<<8) | b6
    let runtime_sec = ((rec[5] as u32) << 16) | ((rec[7] as u32) << 8) | (rec[6] as u32);
    let raw_current = u16::from_le_bytes([rec[8], rec[9]]);
    let temperature_c = u16::from_le_bytes([rec[10], rec[11]]) as f64 / 100.0;
    let sane = data_no != 0xFFFF
        && !(data_no >= 60 && ((data_no as i64) - ((runtime_sec / 60) as i64)).abs() > 120);
    let is_average_tick = runtime_sec >= 3200 && data_no >= 5 && data_no % 5 == 0;
    OttaiRecord {
        data_no,
        voltage,
        runtime_sec,
        raw_current,
        temperature_c,
        sane,
        is_average_tick,
    }
}

/// Frame and parse an Ottai decrypted BLE payload with explicit record width (`8` or `9` bytes).
#[uniffi::export]
pub fn ottai_parse_payload(payload: Vec<u8>, record_width: u8) -> Vec<OttaiRecord> {
    let width = if record_width == 9 { 9usize } else { 8usize };
    if payload.len() <= OTTAI_HEADER_SIZE {
        return Vec::new();
    }
    let front = u16::from_le_bytes([payload[4], payload[5]]);
    let count = (payload.len() - OTTAI_HEADER_SIZE) / width;
    let mut out = Vec::with_capacity(count);

    for i in 0..count {
        let src = OTTAI_HEADER_SIZE + i * width;
        let slice = &payload[src..src + width];
        if width == 9 && slice.iter().all(|&b| b == 0) {
            continue;
        }
        let data_no = front.wrapping_add(i as u16);
        let mut rec = [0u8; 12];
        let dn = data_no.to_le_bytes();
        rec[2] = dn[0];
        rec[3] = dn[1];
        if width == 9 {
            let runtime = (data_no as u32) * 60;
            rec[4] = slice[6];
            rec[5] = ((runtime >> 16) & 0xFF) as u8;
            rec[6] = (runtime & 0xFF) as u8;
            rec[7] = ((runtime >> 8) & 0xFF) as u8;
            rec[8] = slice[0];
            rec[9] = slice[1];
            rec[10] = slice[7];
            rec[11] = slice[8];
        } else {
            rec[4..12].copy_from_slice(slice);
        }
        out.push(parse_12b_record(&rec));
    }
    out
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn ottai_parses_8b_and_9b_records_with_mixed_endian_runtime() {
        // 8-byte record: frontDataNo = 60, runtime = 3600s = 0x000E10 -> b5=0x00, b6=0x10, b7=0x0E
        let mut p8 = vec![0u8; 16];
        p8[4..6].copy_from_slice(&60u16.to_le_bytes());
        p8[8] = 200; // voltage
        p8[9] = 0x00;
        p8[10] = 0x10;
        p8[11] = 0x0E;
        p8[12..14].copy_from_slice(&2500u16.to_le_bytes()); // current
        p8[14..16].copy_from_slice(&3640u16.to_le_bytes()); // 36.40 C
        let r8 = ottai_parse_payload(p8, 8);
        assert_eq!(r8.len(), 1);
        assert_eq!(r8[0].data_no, 60);
        assert_eq!(r8[0].runtime_sec, 3600);
        assert_eq!(r8[0].raw_current, 2500);
        assert!((r8[0].temperature_c - 36.4).abs() < 1e-6);
        assert!(r8[0].sane);
        assert!(r8[0].is_average_tick);

        // 9-byte record + zero padding tail
        let mut p9 = vec![0u8; 8 + 18];
        p9[4..6].copy_from_slice(&10u16.to_le_bytes());
        p9[8..10].copy_from_slice(&3100u16.to_le_bytes());
        p9[14] = 195;
        p9[15..17].copy_from_slice(&3590u16.to_le_bytes());
        let r9 = ottai_parse_payload(p9, 9);
        assert_eq!(r9.len(), 1);
        assert_eq!(r9[0].data_no, 10);
        assert_eq!(r9[0].raw_current, 3100);
        assert!((r9[0].temperature_c - 35.9).abs() < 1e-6);
    }
}
