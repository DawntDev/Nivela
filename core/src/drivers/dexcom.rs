//! Dexcom G7 / ONE+ BLE glucose packet decoder ported from Juggluco
//! (`app/Common/src/main/cpp/dexcom/java.cpp`, `struct glucoseinput`).

use crate::model::direction_from_rate;

pub const DEXCOM_PACKET_LEN: usize = 19;
pub const DEXCOM_INTERVAL_SECS: i32 = 5 * 60;
pub const DEXCOM_MIN_MGDL: i32 = 39;
pub const DEXCOM_MAX_MGDL: i32 = 501;

/// Decoded 19-byte Dexcom G7 / ONE+ glucose notification (`struct glucoseinput`).
#[derive(Debug, Clone, PartialEq, uniffi::Record)]
pub struct DexcomReading {
    pub packet_type: u8,
    pub status: i8,
    pub secs_since_start: i32,
    pub sequence: u16,
    pub age_secs: u16,
    pub index: i32,
    pub timestamp_secs: i64,
    pub mgdl: i32,
    pub display_only: u8,
    pub state: i8,
    pub rate_mgdl_per_min: f32,
    pub direction: String,
    pub predicted_mgdl: i32,
    pub info: u8,
    pub valid: bool,
}

/// Decode a 19-byte Dexcom G7 / ONE+ `glucoseinput` payload.
#[uniffi::export]
pub fn dexcom_decode_glucose(
    payload: Vec<u8>,
    sensor_start_secs: i64,
    warmup_secs: i32,
) -> Option<DexcomReading> {
    if payload.len() < DEXCOM_PACKET_LEN {
        return None;
    }
    let packet_type = payload[0];
    let status = payload[1] as i8;
    let secs_since_start = i32::from_le_bytes(payload[2..6].try_into().ok()?);
    let sequence = u16::from_le_bytes([payload[6], payload[7]]);
    // bytes 8..10 = bogus
    let age_secs = u16::from_le_bytes([payload[10], payload[11]]);
    let glu_bits = u16::from_le_bytes([payload[12], payload[13]]);
    let mgdl = i32::from(glu_bits & 0x0FFF);
    let display_only = ((glu_bits >> 12) & 0x0F) as u8;
    let state = payload[14] as i8;
    let trend_raw = payload[15] as i8;
    let pred_bits = u16::from_le_bytes([payload[16], payload[17]]);
    let predicted_mgdl = i32::from(pred_bits & 0x03FF);
    let info = payload[18];

    let elapsed = secs_since_start - i32::from(age_secs);
    let index = elapsed / DEXCOM_INTERVAL_SECS;
    let timestamp_secs = sensor_start_secs + i64::from(elapsed);
    let rate = f32::from(trend_raw) / 10.0_f32;
    let valid = (DEXCOM_MIN_MGDL..=DEXCOM_MAX_MGDL).contains(&mgdl)
        && secs_since_start >= warmup_secs
        && index >= 0;

    Some(DexcomReading {
        packet_type,
        status,
        secs_since_start,
        sequence,
        age_secs,
        index,
        timestamp_secs,
        mgdl,
        display_only,
        state,
        rate_mgdl_per_min: rate,
        direction: direction_from_rate(f64::from(rate)),
        predicted_mgdl,
        info,
        valid,
    })
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn golden_dexcom_g7_glucoseinput_bitfields_and_index() {
        // Construct a packed 19-byte Dexcom G7 glucoseinput packet:
        // secsSinceStart = 3610, age = 10 -> index = 3600/300 = 12
        // mgdL = 142 (0x08E), display_only = 0 -> 0x008E
        // trend = -15 (-1.5 mg/dL/min -> FortyFiveDown)
        // predicted = 130 (0x082)
        let mut pkt = vec![0u8; 19];
        pkt[0] = 0x4E;
        pkt[1] = 0x00;
        pkt[2..6].copy_from_slice(&3610i32.to_le_bytes());
        pkt[6..8].copy_from_slice(&12u16.to_le_bytes());
        pkt[10..12].copy_from_slice(&10u16.to_le_bytes());
        pkt[12..14].copy_from_slice(&142u16.to_le_bytes());
        pkt[14] = 0x06; // normal calibration state
        pkt[15] = (-15i8) as u8;
        pkt[16..18].copy_from_slice(&130u16.to_le_bytes());
        pkt[18] = 0x01;

        let start = 1_760_000_000_i64;
        let r = dexcom_decode_glucose(pkt, start, 1800).unwrap();
        assert!(r.valid);
        assert_eq!(r.index, 12);
        assert_eq!(r.timestamp_secs, start + 3600);
        assert_eq!(r.mgdl, 142);
        assert_eq!(r.predicted_mgdl, 130);
        assert!((r.rate_mgdl_per_min - (-1.5)).abs() < 1e-5);
        assert_eq!(r.direction, "FortyFiveDown");
    }
}
