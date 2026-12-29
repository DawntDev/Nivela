//! CareSens Air BLE packet framing & history record mapping ported from Juggluco
//! (`app/Common/src/main/cpp/air/{air.hpp, java.cpp}`).

/// Decoded CareSens Air 30-sample ADC measurement packet (`struct n` / `struct m` in `air.hpp`).
#[derive(Debug, Clone, PartialEq, uniffi::Record)]
pub struct CareSensRawPacket {
    pub sequence_number: u16,
    pub measurement_time_secs: u32,
    pub adc_samples: Vec<u16>,
    pub temperature: Option<f64>,
}

/// Decoded CareSens Air calibrated history point (`airsavehistory` in `air/java.cpp`).
#[derive(Debug, Clone, PartialEq, Eq, uniffi::Record)]
pub struct CareSensGlucosePoint {
    pub sequence_id: i32,
    pub life_count_min: i32,
    pub timestamp_secs: i64,
    pub mgdl: i32,
}

/// Parse a 66-byte (`struct n`) or 74-byte (`struct m`, with f64 temperature) CareSens Air BLE frame.
#[uniffi::export]
pub fn caresens_parse_raw_packet(payload: Vec<u8>) -> Option<CareSensRawPacket> {
    if payload.len() < 66 {
        return None;
    }
    let sequence_number = u16::from_le_bytes([payload[0], payload[1]]);
    let measurement_time_secs = u32::from_le_bytes(payload[2..6].try_into().ok()?);
    let mut adc_samples = Vec::with_capacity(30);
    for i in 0..30 {
        let off = 6 + i * 2;
        adc_samples.push(u16::from_le_bytes([payload[off], payload[off + 1]]));
    }
    let temperature = if payload.len() >= 74 {
        Some(f64::from_le_bytes(payload[66..74].try_into().ok()?))
    } else {
        None
    };
    Some(CareSensRawPacket {
        sequence_number,
        measurement_time_secs,
        adc_samples,
        temperature,
    })
}

/// Map a CareSens Air sequence ID and calibrated glucose value to timestamp & 5-min lifeCount (`airsavehistory`).
#[uniffi::export]
pub fn caresens_map_history_point(
    seq_id: i32,
    last_seq_id: i32,
    last_time_secs: i64,
    mgdl_exact: f64,
) -> Option<CareSensGlucosePoint> {
    if seq_id <= 0 || !mgdl_exact.is_finite() || mgdl_exact <= 0.0 {
        return None;
    }
    let timestamp_secs = last_time_secs + i64::from(seq_id - last_seq_id) * 5 * 60;
    Some(CareSensGlucosePoint {
        sequence_id: seq_id,
        life_count_min: seq_id * 5,
        timestamp_secs,
        mgdl: mgdl_exact.round() as i32,
    })
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn golden_caresens_raw_packet_and_history_mapping() {
        let mut pkt = vec![0u8; 74];
        pkt[0..2].copy_from_slice(&42u16.to_le_bytes());
        pkt[2..6].copy_from_slice(&1_760_000_000u32.to_le_bytes());
        pkt[6..8].copy_from_slice(&1024u16.to_le_bytes());
        pkt[64..66].copy_from_slice(&1050u16.to_le_bytes());
        pkt[66..74].copy_from_slice(&34.25f64.to_le_bytes());

        let parsed = caresens_parse_raw_packet(pkt).unwrap();
        assert_eq!(parsed.sequence_number, 42);
        assert_eq!(parsed.adc_samples.len(), 30);
        assert_eq!(parsed.adc_samples[0], 1024);
        assert_eq!(parsed.adc_samples[29], 1050);
        assert_eq!(parsed.temperature, Some(34.25));

        let pt = caresens_map_history_point(40, 42, 1_760_000_000, 117.6).unwrap();
        assert_eq!(pt.life_count_min, 200);
        assert_eq!(pt.timestamp_secs, 1_760_000_000 - 600);
        assert_eq!(pt.mgdl, 118);
    }
}
