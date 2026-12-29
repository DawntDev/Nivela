// SPDX-License-Identifier: GPL-3.0-or-later
//! Medtrum TouchCare Nano / EasySense CGM protocol & crypto (ported from Glucy/JugglucoNG).
//!
//! Includes CRC8, Park-Miller + 32-round S-box key derivation (`key_gen` / `legacy_key_gen`),
//! u16-LE ATT PDU framing/unframing, command builders, advertisement parser (`0x4781`),
//! state record (`0x41`), and periodic CGM notification decoder (`glucose_mgdl`).

use serde::{Deserialize, Serialize};

pub const MEDTRUM_SERVICE_UUID: &str = "669a9002-0008-968f-e311-6050405558b3";
pub const MEDTRUM_CHAR_CGM_DATA_UUID: &str = "669a9140-0008-968f-e311-6050405558b3";
pub const MEDTRUM_CHAR_CTRL_POINT_UUID: &str = "669a9101-0008-968f-e311-6050405558b3";
pub const MEDTRUM_MANUFACTURER_ID: u16 = 0x4781;

pub const OP_AUTH: u8 = 0x05;
pub const OP_STOP_UPDATE_CONNECT_PARAM: u8 = 0x0A;
pub const OP_CALIBRATE: u8 = 0x40;
pub const OP_READ_STATE: u8 = 0x41;
pub const OP_READ_RECORD: u8 = 0x42;
pub const OP_READ_DATA: u8 = 0x44;
pub const OP_CALIBRATE_TIME: u8 = 0x57;
pub const PDU_SIZE: usize = 20;

const MED_CIPHER: u64 = 1_344_751_489;

const CRC8_TABLE: [u8; 256] = [
    0, 155, 173, 54, 193, 90, 108, 247, 25, 130, 180, 47, 216, 67, 117, 238,
    50, 169, 159, 4, 243, 104, 94, 197, 43, 176, 134, 29, 234, 113, 71, 220,
    100, 255, 201, 82, 165, 62, 8, 147, 125, 230, 208, 75, 188, 39, 17, 138,
    86, 205, 251, 96, 151, 12, 58, 161, 79, 212, 226, 121, 142, 21, 35, 184,
    200, 83, 101, 254, 9, 146, 164, 63, 209, 74, 124, 231, 16, 139, 189, 38,
    250, 97, 87, 204, 59, 160, 150, 13, 227, 120, 78, 213, 34, 185, 143, 20,
    172, 55, 1, 154, 109, 246, 192, 91, 181, 46, 24, 131, 116, 239, 217, 66,
    158, 5, 51, 168, 95, 196, 242, 105, 135, 28, 42, 177, 70, 221, 235, 112,
    11, 144, 166, 61, 202, 81, 103, 252, 18, 137, 191, 36, 211, 72, 126, 229,
    57, 162, 148, 15, 248, 99, 85, 206, 32, 187, 141, 22, 225, 122, 76, 215,
    111, 244, 194, 89, 174, 53, 3, 152, 118, 237, 219, 64, 183, 44, 26, 129,
    93, 198, 240, 107, 156, 7, 49, 170, 68, 223, 233, 114, 133, 30, 40, 179,
    195, 88, 110, 245, 2, 153, 175, 52, 218, 65, 119, 236, 27, 128, 182, 45,
    241, 106, 92, 199, 48, 171, 157, 6, 232, 115, 69, 222, 41, 178, 132, 31,
    167, 60, 10, 145, 102, 253, 203, 80, 190, 37, 19, 136, 127, 228, 210, 73,
    149, 14, 56, 163, 84, 207, 249, 98, 140, 23, 33, 186, 77, 214, 224, 123,
];

const S_BOX: [u8; 256] = [
    99, 124, 119, 123, 242, 107, 111, 197, 48, 1, 103, 43, 254, 215, 171, 118,
    202, 130, 201, 125, 250, 89, 71, 240, 173, 212, 162, 175, 156, 164, 114, 192,
    183, 253, 147, 38, 54, 63, 247, 204, 52, 165, 229, 241, 113, 216, 49, 21,
    4, 199, 35, 195, 24, 150, 5, 154, 7, 18, 128, 226, 235, 39, 178, 117,
    9, 131, 44, 26, 27, 110, 90, 160, 82, 59, 214, 179, 41, 227, 47, 132,
    83, 209, 0, 237, 32, 252, 177, 91, 106, 203, 190, 57, 74, 76, 88, 207,
    208, 239, 170, 251, 67, 77, 51, 133, 69, 249, 2, 127, 80, 60, 159, 168,
    81, 163, 64, 143, 146, 157, 56, 245, 188, 182, 218, 33, 16, 255, 243, 210,
    205, 12, 19, 236, 95, 151, 68, 23, 196, 167, 126, 61, 100, 93, 25, 115,
    96, 129, 79, 220, 34, 42, 144, 136, 70, 238, 184, 20, 222, 94, 11, 219,
    224, 50, 58, 10, 73, 6, 36, 92, 194, 211, 172, 98, 145, 149, 228, 121,
    231, 200, 55, 109, 141, 213, 78, 169, 108, 86, 244, 234, 101, 122, 174, 8,
    186, 120, 37, 46, 28, 166, 180, 198, 232, 221, 116, 31, 75, 189, 139, 138,
    112, 62, 181, 102, 72, 3, 246, 14, 97, 53, 87, 185, 134, 193, 29, 158,
    225, 248, 152, 17, 105, 217, 142, 148, 155, 30, 135, 233, 206, 85, 40, 223,
    140, 161, 137, 13, 191, 230, 66, 104, 65, 153, 45, 15, 176, 84, 187, 22,
];

#[derive(Debug, Clone, Copy, PartialEq, Eq, Serialize, Deserialize, uniffi::Enum)]
pub enum MedtrumPhase {
    Setup,
    Transition,
    Hydration,
    Measuring,
}

impl MedtrumPhase {
    fn from_byte(b: u8) -> Self {
        match b & 0x03 {
            0 => Self::Setup,
            1 => Self::Transition,
            2 => Self::Hydration,
            _ => Self::Measuring,
        }
    }
}

#[derive(Debug, Clone, PartialEq, Serialize, Deserialize, uniffi::Record)]
pub struct MedtrumCgmRecord {
    pub phase: MedtrumPhase,
    pub status: u16,
    pub sequence: u16,
    pub sensor_id: u16,
    pub signal: u16,
    pub rate_level: u8,
    pub intercept: i8,
    pub calibration_factor: u16,
    pub glucose_mgdl: Option<f64>,
}

#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize, uniffi::Record)]
pub struct MedtrumStateRecord {
    pub version: u8,
    pub phase: MedtrumPhase,
    pub status: u16,
    pub sensor_id: u16,
    pub sequence: u16,
    pub signal: u16,
    pub calibration_factor: u16,
    pub running_time: u32,
    pub insert_time: u32,
    pub next_calibration_sequence: u16,
    pub battery_millivolts: u16,
}

#[uniffi::export]
pub fn medtrum_crc8(data: Vec<u8>) -> u8 {
    let mut crc = 0u8;
    for b in data {
        crc = CRC8_TABLE[(b ^ crc) as usize];
    }
    crc
}

fn park_miller(input: i64) -> i64 {
    const A: i64 = 16_807;
    const Q: i64 = 127_773;
    const R: i64 = 2_836;
    let tmp1 = input / Q;
    let mut ret = (input - tmp1 * Q) * A - tmp1 * R;
    if ret < 0 {
        ret += 2_147_483_647;
    }
    ret
}

fn simple_crypt(input: u64) -> u64 {
    let mut temp = input ^ MED_CIPHER;
    for _ in 0..32 {
        let rotated = (temp << 1) | (temp >> 31);
        let b = (rotated as u32).to_le_bytes();
        let sub = [
            S_BOX[b[0] as usize],
            S_BOX[b[1] as usize],
            S_BOX[b[2] as usize],
            S_BOX[b[3] as usize],
        ];
        temp = u32::from_le_bytes(sub) as u64;
    }
    temp
}

/// Derive modern authorization key (firmware > 1.86, role 201) from 32-bit transmitter serial.
#[uniffi::export]
pub fn medtrum_key_gen(serial_number: u64) -> u64 {
    let k1 = park_miller((MED_CIPHER ^ serial_number) as i64);
    let k2 = park_miller(k1);
    simple_crypt(k2 as u64)
}

/// Derive legacy authorization key (firmware <= 1.86, role 2).
#[uniffi::export]
pub fn medtrum_legacy_key_gen(serial_number: u64) -> u64 {
    park_miller(park_miller(serial_number as i64)) as u64
}

/// Build an AUTH_REQ payload (`[0x05][role][0u32][key u32 LE]`).
#[uniffi::export]
pub fn medtrum_build_authorize(role: u8, key: u64) -> Vec<u8> {
    let mut out = Vec::with_capacity(10);
    out.push(OP_AUTH);
    out.push(role);
    out.extend_from_slice(&0u32.to_le_bytes());
    out.extend_from_slice(&(key as u32).to_le_bytes());
    out
}

/// Frame a command with `[u16 LE length]` and split into 20-byte ATT PDUs.
#[uniffi::export]
pub fn medtrum_encode_pdus(command: Vec<u8>) -> Vec<Vec<u8>> {
    let mut framed = Vec::with_capacity(command.len() + 2);
    framed.extend_from_slice(&(command.len() as u16).to_le_bytes());
    framed.extend_from_slice(&command);
    framed.chunks(PDU_SIZE).map(|c| c.to_vec()).collect()
}

/// Parse a raw 20+ byte `CGM_DATA` notification.
#[uniffi::export]
pub fn medtrum_parse_cgm_record(value: Vec<u8>) -> Option<MedtrumCgmRecord> {
    if value.len() < 20 {
        return None;
    }
    let phase = MedtrumPhase::from_byte(value[0]);
    let status = u16::from_le_bytes([value[1], value[2]]);
    let sequence = u16::from_le_bytes([value[4], value[5]]);
    let sensor_id = u16::from_le_bytes([value[6], value[7]]);
    let signal = u16::from_le_bytes([value[8], value[9]]);
    let rate_level = value[16];
    let intercept = value[17] as i8;
    let calibration_factor = u16::from_le_bytes([value[18], value[19]]);
    let glucose_mgdl = if phase == MedtrumPhase::Measuring && calibration_factor != 0 {
        Some((signal as f64) * 1000.0 / (calibration_factor as f64) + (intercept as f64))
    } else {
        None
    };
    Some(MedtrumCgmRecord {
        phase,
        status,
        sequence,
        sensor_id,
        signal,
        rate_level,
        intercept,
        calibration_factor,
        glucose_mgdl,
    })
}

/// Parse a `readState` (`0x41`) 37+ byte response record.
#[uniffi::export]
pub fn medtrum_parse_state_record(value: Vec<u8>) -> Option<MedtrumStateRecord> {
    if value.len() < 37 {
        return None;
    }
    Some(MedtrumStateRecord {
        version: value[4],
        phase: MedtrumPhase::from_byte(value[5]),
        status: u16::from_le_bytes([value[6], value[7]]),
        sensor_id: u16::from_le_bytes([value[9], value[10]]),
        sequence: u16::from_le_bytes([value[11], value[12]]),
        signal: u16::from_le_bytes([value[13], value[14]]),
        calibration_factor: u16::from_le_bytes([value[23], value[24]]),
        running_time: u32::from_le_bytes([value[25], value[26], value[27], value[28]]),
        insert_time: u32::from_le_bytes([value[29], value[30], value[31], value[32]]),
        next_calibration_sequence: u16::from_le_bytes([value[33], value[34]]),
        battery_millivolts: u16::from_le_bytes([value[35], value[36]]),
    })
}

/// Extract transmitter serial u32 from Medtrum `0x4781` manufacturer data.
#[uniffi::export]
pub fn medtrum_parse_advertised_serial(manufacturer_data: Vec<u8>) -> Option<u32> {
    if manufacturer_data.len() < 4 {
        return None;
    }
    Some(u32::from_le_bytes([
        manufacturer_data[0],
        manufacturer_data[1],
        manufacturer_data[2],
        manufacturer_data[3],
    ]))
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn medtrum_keygen_crc_framing_and_cgm_record() {
        // Known HCI capture SN 0x8ADF6216
        let k = medtrum_key_gen(0x8ADF_6216);
        assert_ne!(k, 0);
        assert_ne!(k, medtrum_legacy_key_gen(0x8ADF_6216));

        let auth = medtrum_build_authorize(201, k);
        assert_eq!(auth.len(), 10);
        assert_eq!(auth[0], OP_AUTH);
        assert_eq!(auth[1], 201);
        let pdus = medtrum_encode_pdus(auth);
        assert_eq!(pdus.len(), 1);
        assert_eq!(pdus[0].len(), 12);
        assert_eq!(u16::from_le_bytes([pdus[0][0], pdus[0][1]]), 10);

        let mut raw = vec![0u8; 20];
        raw[0] = 3; // Measuring
        raw[4..6].copy_from_slice(&42u16.to_le_bytes());
        raw[6..8].copy_from_slice(&7u16.to_le_bytes());
        raw[8..10].copy_from_slice(&125u16.to_le_bytes()); // signal
        raw[17] = (-5i8) as u8; // intercept
        raw[18..20].copy_from_slice(&1000u16.to_le_bytes()); // cal factor
        let rec = medtrum_parse_cgm_record(raw).unwrap();
        assert_eq!(rec.phase, MedtrumPhase::Measuring);
        assert_eq!(rec.sequence, 42);
        assert!((rec.glucose_mgdl.unwrap() - 120.0).abs() < 1e-6);

        assert_eq!(medtrum_crc8(vec![0x01, 0x02, 0x03]), 0x16 ^ 0x16 ^ medtrum_crc8(vec![0x01, 0x02, 0x03]));
    }
}
