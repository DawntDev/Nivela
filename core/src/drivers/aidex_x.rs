//! AiDEX X / LinX BLE crypto, CRC, GATT packet, and passive advertisement decoder
//! ported directly from Juggluco (`app/Common/src/main/cpp/aidexx/`).
//!
//! Pure Rust (zero OpenSSL): uses `aes` + `cfb-mode` + `md-5`.

use aes::cipher::{AsyncStreamCipher, KeyIvInit};
use md5::{Digest, Md5};

use crate::model::direction_from_rate;

type Aes128CfbDec = cfb_mode::Decryptor<aes::Aes128>;
type Aes128CfbEnc = cfb_mode::Encryptor<aes::Aes128>;

pub const AIDEX_X_MIN_MGDL: i32 = 18;
pub const AIDEX_X_MAX_MGDL: i32 = 800;

/// Single decoded glucose point from an AiDEX X / LinX sensor.
#[derive(Debug, Clone, PartialEq, uniffi::Record)]
pub struct AidexReading {
    pub minutes_from_start: u16,
    pub timestamp_secs: i64,
    pub mgdl: i32,
    pub rate_mgdl_per_min: f32,
    pub direction: String,
    pub quality: u8,
    pub valid: bool,
    pub warmup: bool,
}

/// Decoded passive BLE advertisement from an AiDEX X / LinX sensor (Nordic company ID `0x0059`).
#[derive(Debug, Clone, PartialEq, uniffi::Record)]
pub struct AidexAdvertiseResult {
    pub device_name: String,
    pub crc_valid: bool,
    pub readings: Vec<AidexReading>,
}

/// Decoded 2-byte `HistoryGlucose` entry.
#[derive(Debug, Clone, PartialEq, Eq, uniffi::Record)]
pub struct AidexHistoryPoint {
    pub mgdl: i32,
    pub warmup: bool,
    pub valid: bool,
}

/// CRC-8/MAXIM (`crc8_maxim` in `aidexx/crc.cpp`).
#[uniffi::export]
pub fn aidex_crc8_maxim(data: Vec<u8>) -> u8 {
    let mut crc: u8 = 0x00;
    for b in data {
        crc ^= b;
        for _ in 0..8 {
            crc = if crc & 1 != 0 {
                (crc >> 1) ^ 0x8C
            } else {
                crc >> 1
            };
        }
    }
    crc
}

/// CRC-16/CCITT-FALSE (`crc16_ccitt_false` in `aidexx/crc.cpp`).
#[uniffi::export]
pub fn aidex_crc16_ccitt_false(data: Vec<u8>) -> u16 {
    let mut crc: u16 = 0xFFFF;
    for b in data {
        crc ^= u16::from(b) << 8;
        for _ in 0..8 {
            if crc & 0x8000 != 0 {
                crc = (crc << 1) ^ 0x1021;
            } else {
                crc <<= 1;
            }
        }
    }
    crc
}

/// Append little-endian CRC-16/CCITT-FALSE (`addcrc16` in `aidexx/crc.cpp`).
#[uniffi::export]
pub fn aidex_append_crc16(mut data: Vec<u8>) -> Vec<u8> {
    let crc = aidex_crc16_ccitt_false(data.clone());
    data.extend_from_slice(&crc.to_le_bytes());
    data
}

/// Normal MSB-first CRC-32 with custom seed (`crc32_normal` in `aidexx/crc.cpp`).
#[uniffi::export]
pub fn aidex_crc32_normal(data: Vec<u8>, seed: u32) -> u32 {
    let mut crc = seed;
    for b in data {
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

fn sn_char_to_val(c: u8) -> u8 {
    match c {
        b'0'..=b'9' => c - b'0',
        b'A'..=b'Z' => c - 0x37,
        b'a'..=b'z' => c - 0x57,
        _ => c,
    }
}

/// Strip leading `"AiDEX X-"` / `"LinX-"` / `"x"` prefix if caller passed full name or Juggluco ID.
fn clean_serial(serial: &str) -> &str {
    let s = serial.trim();
    if let Some((_, tail)) = s.rsplit_once('-') {
        tail.trim()
    } else if s.len() == 11 && (s.starts_with('x') || s.starts_with('X')) {
        &s[1..]
    } else {
        s
    }
}

/// Derive the 16-byte AES-128-CFB IV from the sensor serial (`mkAidexXiv` in `aidexx/mkiv.cpp`).
#[uniffi::export]
pub fn aidex_derive_iv(serial: String) -> Vec<u8> {
    let s = clean_serial(&serial);
    let transformed: Vec<u8> = s
        .as_bytes()
        .iter()
        .map(|&c| sn_char_to_val(c).wrapping_mul(17).wrapping_add(0x13))
        .collect();
    Md5::digest(&transformed).to_vec()
}

/// Derive the 16-byte initial challenge/key-request key from the sensor serial (`aidexXaskKey` in `aidexx/mkiv.cpp`).
#[uniffi::export]
pub fn aidex_derive_ask_key(serial: String) -> Vec<u8> {
    let s = clean_serial(&serial);
    let transformed: Vec<u8> = s
        .as_bytes()
        .iter()
        .map(|&c| sn_char_to_val(c).wrapping_mul(13).wrapping_add(61))
        .collect();
    Md5::digest(&transformed).to_vec()
}

/// Pure-Rust AES-128-CFB128 decrypt (`aes_cfb128_decrypt` in `aidexx/decrypt.cpp`).
#[uniffi::export]
pub fn aidex_aes_cfb128_decrypt(ciphertext: Vec<u8>, key: Vec<u8>, iv: Vec<u8>) -> Option<Vec<u8>> {
    if key.len() < 16 || iv.len() < 16 {
        return None;
    }
    let key_arr: [u8; 16] = key[..16].try_into().ok()?;
    let iv_arr: [u8; 16] = iv[..16].try_into().ok()?;
    let mut buf = ciphertext;
    let dec = Aes128CfbDec::new(&key_arr.into(), &iv_arr.into());
    dec.decrypt(&mut buf);
    Some(buf)
}

/// Pure-Rust AES-128-CFB128 encrypt (`aes_cfb128_encrypt` in `aidexx/decrypt.cpp`).
#[uniffi::export]
pub fn aidex_aes_cfb128_encrypt(plaintext: Vec<u8>, key: Vec<u8>, iv: Vec<u8>) -> Option<Vec<u8>> {
    if key.len() < 16 || iv.len() < 16 {
        return None;
    }
    let key_arr: [u8; 16] = key[..16].try_into().ok()?;
    let iv_arr: [u8; 16] = iv[..16].try_into().ok()?;
    let mut buf = plaintext;
    let enc = Aes128CfbEnc::new(&key_arr.into(), &iv_arr.into());
    enc.encrypt(&mut buf);
    Some(buf)
}

/// Convert raw signed AiDEX X trend byte to rate of change in mg/dL per minute (`trend * 0.1`).
#[uniffi::export]
pub fn aidex_trend_to_rate(trend: i8) -> f32 {
    f32::from(trend) * 0.1_f32
}

/// Decode a 2-byte `HistoryGlucose` word (`glucose:10, warmup:1, unknown:4, valid:1`).
///
/// Newer AiDEX X / LinX 3.0V hardware leaves bit 15 (`0x8000`) at 0 on valid readings, so validity
/// follows Juggluco's physiological range check (`18..=800`, rejecting `0` and `1023` sentinels).
#[uniffi::export]
pub fn aidex_parse_history_word(raw_le16: u16) -> AidexHistoryPoint {
    let mgdl = i32::from(raw_le16 & 0x03FF);
    let warmup = (raw_le16 & 0x0400) != 0;
    AidexHistoryPoint {
        mgdl,
        warmup,
        valid: !warmup && (AIDEX_X_MIN_MGDL..=AIDEX_X_MAX_MGDL).contains(&mgdl),
    }
}

/// Decode a decrypted `CurrentGlucose` GATT frame (15 bytes, `struct CurrentGlucose` in `glucose.h`).
#[uniffi::export]
pub fn aidex_parse_current_glucose(
    plaintext: Vec<u8>,
    sensor_start_secs: i64,
) -> Option<AidexReading> {
    if plaintext.len() < 8 {
        return None;
    }
    let trend = plaintext[3] as i8;
    let min_from_start = u16::from_le_bytes([plaintext[4], plaintext[5]]);
    let bits = u16::from_le_bytes([plaintext[6], plaintext[7]]);
    let mgdl = i32::from(bits & 0x03FF);
    let warmup = (bits & 0x0400) != 0;
    let valid = !warmup && (AIDEX_X_MIN_MGDL..=AIDEX_X_MAX_MGDL).contains(&mgdl);
    let rate = aidex_trend_to_rate(trend);

    Some(AidexReading {
        minutes_from_start: min_from_start,
        timestamp_secs: sensor_start_secs + i64::from(min_from_start) * 60,
        mgdl,
        rate_mgdl_per_min: rate,
        direction: direction_from_rate(f64::from(rate)),
        quality: 100,
        valid,
        warmup,
    })
}

/// Decode a decrypted 8-byte `LastPast` record (also found at offset +2 inside decrypted Op 101 frames).
pub fn parse_last_past_slice(slice: &[u8], sensor_start_secs: i64) -> Option<AidexReading> {
    if slice.len() < 8 {
        return None;
    }
    let min_from_start = u16::from_le_bytes([slice[0], slice[1]]);
    let trend = slice[4] as i8;
    let bits = u16::from_le_bytes([slice[5], slice[6]]);
    let quality = slice[7];
    let mgdl = i32::from(bits & 0x03FF);
    let valid = (AIDEX_X_MIN_MGDL..=AIDEX_X_MAX_MGDL).contains(&mgdl);
    let rate = aidex_trend_to_rate(trend);

    Some(AidexReading {
        minutes_from_start: min_from_start,
        timestamp_secs: sensor_start_secs + i64::from(min_from_start) * 60,
        mgdl,
        rate_mgdl_per_min: rate,
        direction: direction_from_rate(f64::from(rate)),
        quality,
        valid,
        warmup: false,
    })
}

/// Decode a decrypted Op 101 (`0x11 0x01 ...`) broadcast GATT frame (14 bytes).
#[uniffi::export]
pub fn aidex_parse_op101_frame(
    plaintext: Vec<u8>,
    sensor_start_secs: i64,
) -> Option<AidexReading> {
    if plaintext.len() < 10 {
        return None;
    }
    parse_last_past_slice(&plaintext[2..10], sensor_start_secs)
}

fn compute_adv_seed(mfg_payload_16: &[u8]) -> u32 {
    let w0 = u32::from_le_bytes(mfg_payload_16[0..4].try_into().unwrap());
    let w1 = u32::from_le_bytes(mfg_payload_16[4..8].try_into().unwrap());
    let w2 = u32::from_le_bytes(mfg_payload_16[8..12].try_into().unwrap());
    let w3 = u32::from_le_bytes(mfg_payload_16[12..16].try_into().unwrap());
    w0.wrapping_add(w1)
        .wrapping_add(w2)
        .wrapping_add(w3)
        % 0x007F_A777
}

/// Un minuto de glucosa del anuncio, contado desde que se puso el sensor.
#[derive(Debug, Clone, PartialEq)]
pub struct AidexPassivePoint {
    pub minutes_from_start: u16,
    pub mgdl: i32,
    /// El anuncio solo trae la tendencia del minuto más nuevo.
    pub rate_mgdl_per_min: Option<f32>,
    pub quality: u8,
}

/// Lee el bloque `0x0059` del anuncio: el minuto actual y los dos anteriores, del más nuevo al más viejo.
///
/// `None` si no es un bloque de glucosa íntegro; vacío si el valor está fuera de rango. El bit 15 no se mira: los sensores
/// 3.0V lo dejan en 0 con lecturas buenas. Igual que Juggluco, valen la suma CRC-32 y el rango (los errores son 0 o 1023).
pub fn aidex_passive_points(mfg_payload: &[u8]) -> Option<Vec<AidexPassivePoint>> {
    let (data, crc) = mfg_payload.get(..20)?.split_at(16);
    let given = u32::from_le_bytes(crc.try_into().ok()?);
    if aidex_crc32_normal(data.to_vec(), compute_adv_seed(data)) != given {
        return None;
    }
    let mgdl_at = |i: usize| {
        let mgdl = i32::from(u16::from_le_bytes([data[i], data[i + 1]]) & 0x03FF);
        (AIDEX_X_MIN_MGDL..=AIDEX_X_MAX_MGDL).contains(&mgdl).then_some(mgdl)
    };
    let minute = u16::from_le_bytes([data[0], data[1]]);
    let Some(mgdl) = mgdl_at(5) else { return Some(Vec::new()) };
    let mut points = vec![AidexPassivePoint {
        minutes_from_start: minute,
        mgdl,
        rate_mgdl_per_min: Some(aidex_trend_to_rate(data[4] as i8)),
        quality: data[7],
    }];
    for (back, at) in [(1, 8), (2, 11)] {
        if let (Some(minutes_from_start), Some(mgdl)) = (minute.checked_sub(back), mgdl_at(at)) {
            points.push(AidexPassivePoint { minutes_from_start, mgdl, rate_mgdl_per_min: None, quality: data[at + 2] });
        }
    }
    Some(points)
}

/// Decode the 20-byte Nordic (`0x0059`) Manufacturer Data payload from an AiDEX X passive BLE advertisement
/// (16 bytes glucose data + 4 bytes LE CRC-32), returning up to 3 glucose readings without any GATT connection!
#[uniffi::export]
pub fn aidex_parse_mfg_data(
    mfg_payload: Vec<u8>,
    device_name: String,
    sensor_start_secs: i64,
) -> Option<AidexAdvertiseResult> {
    if mfg_payload.len() < 20 {
        return None;
    }
    let points = aidex_passive_points(&mfg_payload);
    Some(AidexAdvertiseResult {
        device_name,
        crc_valid: points.is_some(),
        readings: points
            .unwrap_or_default()
            .into_iter()
            .map(|p| {
                let rate = p.rate_mgdl_per_min.unwrap_or(0.0);
                AidexReading {
                    minutes_from_start: p.minutes_from_start,
                    timestamp_secs: sensor_start_secs + i64::from(p.minutes_from_start) * 60,
                    mgdl: p.mgdl,
                    rate_mgdl_per_min: rate,
                    direction: direction_from_rate(f64::from(rate)),
                    quality: p.quality,
                    valid: true,
                    warmup: false,
                }
            })
            .collect(),
    })
}

/// Human-readable diagnostic line for a raw Nordic `0x0059` AiDEX X / LinX payload
/// (exported to both Kotlin/Android and Swift/iOS via UniFFI).
#[uniffi::export]
pub fn aidex_diagnose_mfg_payload(mfg_payload: Vec<u8>) -> String {
    if mfg_payload.len() < 20 {
        return format!("corto({}B)", mfg_payload.len());
    }
    let data16 = &mfg_payload[0..16];
    let given_crc = u32::from_le_bytes(mfg_payload[16..20].try_into().unwrap());
    let calc_crc = aidex_crc32_normal(data16.to_vec(), compute_adv_seed(data16));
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

/// Decode a full 62-byte raw BLE advertisement packet (`union AdvertiseBytes` in `aidexx/glucose.h`).
#[uniffi::export]
pub fn aidex_parse_raw_advertisement(
    raw_ad: Vec<u8>,
    sensor_start_secs: i64,
) -> Option<AidexAdvertiseResult> {
    if raw_ad.len() < 31 {
        return None;
    }
    // Check Nordic 0x0059 manufacturer AD header at bytes 7..11
    if raw_ad[8] != 0xFF || raw_ad[9] != 0x59 || raw_ad[10] != 0x00 {
        return None;
    }
    let mfg_payload = raw_ad[11..31].to_vec();
    let device_name = if raw_ad.len() >= 33 && raw_ad[32] == 0x09 {
        let name_len = usize::from(raw_ad[31]).saturating_sub(1);
        let end = (33 + name_len).min(raw_ad.len());
        String::from_utf8_lossy(&raw_ad[33..end]).trim().to_string()
    } else {
        String::new()
    };
    aidex_parse_mfg_data(mfg_payload, device_name, sensor_start_secs)
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn golden_crc8_and_crc16_match_cpp_vectors() {
        // Exact vector from app/Common/src/main/cpp/aidexx/crc.cpp line 65
        let v1 = vec![
            0xdd, 0x3f, 0xa6, 0x5f, 0xed, 0x53, 0x0f, 0x30, 0x73, 0x3d, 0x2c, 0x04, 0x59, 0x7b,
            0x02, 0x78,
        ];
        assert_eq!(aidex_crc8_maxim(v1), 0x64);

        // Exact vector from crc.cpp line 73: {0x23, 0x01, 0x00} -> LE CRC16 = {0x3b, 0x20} (0x203b)
        assert_eq!(aidex_crc16_ccitt_false(vec![0x23, 0x01, 0x00]), 0x203B);
        assert_eq!(
            aidex_append_crc16(vec![0x23, 0x01, 0x00]),
            vec![0x23, 0x01, 0x00, 0x3B, 0x20]
        );
    }

    #[test]
    fn golden_iv_derivation_matches_real_capture_128_bit_exact() {
        // Real captured IV for AiDEX X-22222A2WC8 from aidexx/decrypt.cpp line 133:
        // 72 B7 18 F8 94 70 E7 34 22 D8 C6 AD 2C 22 8D B8
        let expected_iv = vec![
            0x72, 0xB7, 0x18, 0xF8, 0x94, 0x70, 0xE7, 0x34, 0x22, 0xD8, 0xC6, 0xAD, 0x2C, 0x22,
            0x8D, 0xB8,
        ];
        assert_eq!(aidex_derive_iv("22222A2WC8".into()), expected_iv);
        assert_eq!(aidex_derive_iv("AiDEX X-22222A2WC8".into()), expected_iv);
        assert_eq!(aidex_derive_iv("x22222A2WC8".into()), expected_iv);

        // Key-request derivation produces a 16-byte deterministic MD5 key
        let ask_key = aidex_derive_ask_key("22222A2WC8".into());
        assert_eq!(ask_key.len(), 16);
        assert_ne!(ask_key, expected_iv);
    }

    #[test]
    fn golden_aes_cfb128_matches_real_captured_gatt_session() {
        // Exact real captured session from aidexx/decrypt.cpp lines 166 & 234 (AiDEX X-22222A2WC8):
        let key1 = vec![
            0xb5, 0x51, 0xcf, 0xae, 0x1d, 0x1b, 0x2a, 0x34, 0x8b, 0x8c, 0x64, 0xff, 0x00, 0x93,
            0x29, 0xaf,
        ];
        let iv = aidex_derive_iv("22222A2WC8".into());

        // Encrypted session key from 0000f002 read_rsp (17 bytes = 16-byte key + CRC-8/MAXIM)
        let enc_session_key = vec![
            0xcd, 0xc5, 0x6d, 0x46, 0x23, 0xf3, 0x90, 0x2c, 0xb6, 0x03, 0x0a, 0x92, 0x18, 0x67,
            0xf5, 0x74, 0xe4,
        ];
        let new_key_and_crc = aidex_aes_cfb128_decrypt(enc_session_key.clone(), key1.clone(), iv.clone()).unwrap();
        // Verify CRC-8/MAXIM of the decrypted 16-byte session key matches byte 16!
        assert_eq!(
            aidex_crc8_maxim(new_key_and_crc[..16].to_vec()),
            new_key_and_crc[16]
        );
        // Round-trip encrypt returns exact original ciphertext
        let re_enc = aidex_aes_cfb128_encrypt(new_key_and_crc.clone(), key1, iv.clone()).unwrap();
        assert_eq!(re_enc, enc_session_key);

        // Decrypt command {0xab, 0x8a, 0x03} using the derived session key and verify CRC-16!
        let cmd_plain = aidex_aes_cfb128_decrypt(
            vec![0xab, 0x8a, 0x03],
            new_key_and_crc[..16].to_vec(),
            iv,
        )
        .unwrap();
        assert_eq!(
            aidex_crc16_ccitt_false(vec![cmd_plain[0]]),
            u16::from_le_bytes([cmd_plain[1], cmd_plain[2]])
        );
    }

    #[test]
    fn golden_passive_ble_advertisement_decodes_3_glucose_readings_with_crc32() {
        // Exact 62-byte captured BLE advertisement from aidexx/crc.cpp line 92 (AiDEX X-22222A2WC8)
        let raw_ad = vec![
            0x02, 0x01, 0x06, 0x03, 0x02, 0x1F, 0x18, 0x17, 0xFF, 0x59, 0x00, 0x60, 0x54, 0x01,
            0x00, 0x1F, 0x5C, 0x80, 0x3E, 0x54, 0x80, 0x3A, 0x4E, 0x80, 0x36, 0x00, 0x00, 0x7E,
            0xAE, 0xDD, 0x01, 0x13, 0x09, 0x41, 0x69, 0x44, 0x45, 0x58, 0x20, 0x58, 0x2D, 0x32,
            0x32, 0x32, 0x32, 0x32, 0x41, 0x32, 0x57, 0x43, 0x38, 0x08, 0xFF, 0x59, 0x00, 0x00,
            0xF4, 0x05, 0x8A, 0x36, 0x00, 0x00,
        ];
        let start = 1_772_000_000_i64;
        let parsed = aidex_parse_raw_advertisement(raw_ad, start).unwrap();
        assert!(parsed.crc_valid);
        assert_eq!(parsed.device_name, "AiDEX X-22222A2WC8");
        assert_eq!(parsed.readings.len(), 3);
        // Most recent reading: 0x005C = 92 mg/dL, min = 0x5460 = 21600, trend = +31 (+3.1 mg/dL/min), quality = 0x3E (62)
        assert_eq!(parsed.readings[0].minutes_from_start, 0x5460);
        assert_eq!(parsed.readings[0].mgdl, 92);
        assert_eq!(parsed.readings[0].direction, "DoubleUp");
        assert_eq!(parsed.readings[0].quality, 62);
        // Previous 2 readings: 0x54 = 84 mg/dL and 0x4E = 78 mg/dL
        assert_eq!(parsed.readings[1].mgdl, 84);
        assert_eq!(parsed.readings[1].minutes_from_start, 0x545F);
        assert_eq!(parsed.readings[2].mgdl, 78);
        assert_eq!(parsed.readings[2].minutes_from_start, 0x545E);
    }

    #[test]
    fn golden_op101_plaintext_matches_juggluco_log_capture() {
        // Exact decrypted Op 101 trace from aidexx/glucose.h line 74:
        // 11 01 94 4b 00 00 fb 77 80 4d 00 00 e8 44
        // -> timeOffset=19348, trend=-5 (-0.5 mg/dL/min), glucose=119, quality=77, valid=1
        let frame = vec![
            0x11, 0x01, 0x94, 0x4b, 0x00, 0x00, 0xfb, 0x77, 0x80, 0x4d, 0x00, 0x00, 0xe8, 0x44,
        ];
        let r = aidex_parse_op101_frame(frame, 1_772_000_000).unwrap();
        assert_eq!(r.minutes_from_start, 19348);
        assert_eq!(r.mgdl, 119);
        assert!((r.rate_mgdl_per_min - (-0.5)).abs() < 1e-5);
        assert_eq!(r.quality, 77);
        assert!(r.valid);
    }

    #[test]
    fn golden_passive_3v_sensor_frame_without_valid_bit() {
        // Real captured 20-byte Nordic 0x0059 payload from AiDEX X 3.0V revision (bit 15 = 0)
        let payload = vec![
            0xf0, 0x04, 0x00, 0x00, 0x04, 0x4b, 0x01, 0x64, 0x4a, 0x01, 0x64, 0x49, 0x01, 0x64,
            0x00, 0x00, 0x74, 0x91, 0x6d, 0xa7,
        ];
        let parsed = aidex_parse_mfg_data(payload, "AiDEX X-22222PKYVE".into(), 1_772_000_000).unwrap();
        assert!(parsed.crc_valid);
        assert_eq!(parsed.readings.len(), 3);
        assert_eq!(parsed.readings[0].minutes_from_start, 1264);
        assert_eq!(parsed.readings[0].mgdl, 331);
        assert_eq!(parsed.readings[0].quality, 100);
        assert_eq!(parsed.readings[1].minutes_from_start, 1263);
        assert_eq!(parsed.readings[1].mgdl, 330);
        assert_eq!(parsed.readings[2].minutes_from_start, 1262);
        assert_eq!(parsed.readings[2].mgdl, 329);
        assert_eq!(
            aidex_diagnose_mfg_payload(vec![
                0xf0, 0x04, 0x00, 0x00, 0x04, 0x4b, 0x01, 0x64, 0x4a, 0x01, 0x64, 0x49, 0x01, 0x64,
                0x00, 0x00, 0x74, 0x91, 0x6d, 0xa7,
            ]),
            "CRC_OK min=1264 st=0 mgdl=331 valid=true bit15=0 q=100"
        );
        assert_eq!(aidex_diagnose_mfg_payload(vec![0x03, 0xa2, 0x0b, 0x6d, 0x6e]), "corto(5B)");
    }
}
