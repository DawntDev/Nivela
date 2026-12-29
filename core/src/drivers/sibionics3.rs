//! Sibionics GS3 V3 BLE packet codec & crypto ported directly from Juggluco
//! (`app/Common/src/main/cpp/sibionics3/v3protocol.hpp`).
//!
//! Pure Rust (uses `aes::Aes128` block cipher in per-packet OFB mode).

use aes::cipher::{BlockEncrypt, KeyInit};
use aes::Aes128;

pub const GS3_TRANSPORT_KEY: [u8; 16] = [
    0x01, 0x38, 0x0b, 0x9a, 0x00, 0x5b, 0x02, 0x5d, 0xcd, 0x9e, 0xc3, 0x99, 0x09, 0x37, 0xaa, 0xe8,
];
pub const GS3_ALGORITHM_KEY: [u8; 16] = [
    0x11, 0xb8, 0xab, 0x00, 0x01, 0x4b, 0x2a, 0x5f, 0xcb, 0x91, 0xf3, 0xaa, 0x99, 0x27, 0xbf, 0xe0,
];
pub const GS3_GLOBAL_REGISTRATION: [u8; 16] = *b"THE544U0TYITE461";

/// Decoded Sibionics GS3 V3 glucose measurement record.
#[derive(Debug, Clone, PartialEq, Eq, uniffi::Record)]
pub struct Gs3Record {
    pub index: u16,
    pub remaining: u16,
    pub display_glucose: u16,
    pub algorithm_glucose_decoded: u16,
    pub display_valid: bool,
    pub trend: u8,
    pub present_cstate: u8,
    pub algorithm_cstate: u8,
    pub temperature_wire: u16,
    pub current_wire: u16,
}

/// Decoded Sibionics GS3 V3 device clock payload (`0xf0 0x03`).
#[derive(Debug, Clone, PartialEq, Eq, uniffi::Record)]
pub struct Gs3DeviceTime {
    pub startover_time: u16,
    pub activation_time: u32,
    pub current_time: u32,
    pub last_time: u32,
    pub last_index: u16,
}

fn encrypt_block(key: &[u8; 16], input: &[u8; 16]) -> [u8; 16] {
    let cipher = Aes128::new(key.into());
    let mut block = (*input).into();
    cipher.encrypt_block(&mut block);
    block.into()
}

fn make_iv(address: &[u8; 6]) -> [u8; 16] {
    let mut iv = [0u8; 16];
    for (i, &b) in address.iter().rev().enumerate() {
        iv[i] = b;
    }
    iv
}

fn ofb_crypt(key: &[u8; 16], iv: &[u8; 16], input: &[u8]) -> Vec<u8> {
    let mut feedback = *iv;
    let mut out = vec![0u8; input.len()];
    for (chunk_idx, chunk) in input.chunks(16).enumerate() {
        feedback = encrypt_block(key, &feedback);
        let base = chunk_idx * 16;
        for (i, &b) in chunk.iter().enumerate() {
            out[base + i] = b ^ feedback[i];
        }
    }
    out
}

fn apply_checksum(frame: &mut [u8]) {
    if frame.is_empty() {
        return;
    }
    let mut sum: u8 = 0;
    for &b in &frame[..frame.len() - 1] {
        sum = sum.wrapping_add(b);
    }
    frame[frame.len() - 1] = sum.wrapping_neg();
}

/// Validate GS3 V3 frame framing (`frame[0] + 1 == len`, zero-sum checksum).
#[uniffi::export]
pub fn gs3_valid_frame(frame: Vec<u8>) -> bool {
    if frame.len() < 4 || frame.len() > 250 || usize::from(frame[0]) + 1 != frame.len() {
        return false;
    }
    let sum: u8 = frame.iter().copied().fold(0u8, u8::wrapping_add);
    sum == 0
}

/// Encrypt or decrypt a GS3 V3 transport packet using per-packet AES-128-OFB (`transport` in `v3protocol.hpp`).
#[uniffi::export]
pub fn gs3_transport_crypt(address_6: Vec<u8>, payload: Vec<u8>) -> Option<Vec<u8>> {
    let addr: [u8; 6] = address_6.try_into().ok()?;
    Some(ofb_crypt(&GS3_TRANSPORT_KEY, &make_iv(&addr), &payload))
}

/// Decrypt a raw BLE frame and validate its length + zero-sum checksum (`decrypt_frame`).
#[uniffi::export]
pub fn gs3_decrypt_frame(address_6: Vec<u8>, encrypted: Vec<u8>) -> Option<Vec<u8>> {
    if encrypted.len() < 4 || encrypted.len() > 250 {
        return None;
    }
    let plain = gs3_transport_crypt(address_6, encrypted)?;
    if gs3_valid_frame(plain.clone()) {
        Some(plain)
    } else {
        None
    }
}

/// Build the 38-byte plaintext GS3 V3 authentication packet (`auth_plain`).
#[uniffi::export]
pub fn gs3_build_auth_plain(address_6: Vec<u8>, account_12: Vec<u8>) -> Option<Vec<u8>> {
    let addr: [u8; 6] = address_6.try_into().ok()?;
    let acc: [u8; 12] = account_12.try_into().ok()?;
    let mut p = vec![0u8; 38];
    p[0] = 0x25;
    p[1] = 0xe2;
    p[2] = 0x00;
    for (i, &b) in addr.iter().rev().enumerate() {
        p[3 + i] = b;
    }
    p[9..25].copy_from_slice(&GS3_GLOBAL_REGISTRATION);
    p[25..37].copy_from_slice(&acc);
    apply_checksum(&mut p);
    Some(p)
}

/// Build a 4-byte plaintext GS3 V3 query frame (`query_plain`).
#[uniffi::export]
pub fn gs3_build_query_plain(subcommand: u8) -> Vec<u8> {
    let mut p = vec![0x03, 0xf0, subcommand, 0x00];
    apply_checksum(&mut p);
    p
}

/// Build a 7-byte plaintext GS3 V3 history request frame (`history_plain`).
#[uniffi::export]
pub fn gs3_build_history_plain(first: u16, last: u16) -> Vec<u8> {
    let f = first.to_le_bytes();
    let l = last.to_le_bytes();
    let mut p = vec![0x06, 0x39, f[0], f[1], l[0], l[1], 0x00];
    apply_checksum(&mut p);
    p
}

/// Parse a decrypted GS3 V3 glucose frame (`0x32` live, `0x36` cached, `0x39` history).
#[uniffi::export]
pub fn gs3_parse_records(plain: Vec<u8>) -> Option<Vec<Gs3Record>> {
    if !gs3_valid_frame(plain.clone()) || plain.len() < 8 {
        return None;
    }
    if !matches!(plain[1], 0x32 | 0x36 | 0x39) {
        return None;
    }
    let count = usize::from(plain[2]);
    if count == 0 || plain.len() != 8 + 16 * count {
        return None;
    }
    let start = u16::from_le_bytes([plain[3], plain[4]]);
    let tail = u16::from_le_bytes([plain[plain.len() - 3], plain[plain.len() - 2]]);
    if usize::from(start) + count - 1 > 0xffff || usize::from(tail) + count - 1 > 0xffff {
        return None;
    }

    let mask = encrypt_block(&GS3_ALGORITHM_KEY, &[0u8; 16]);
    let alg_mask = u16::from_le_bytes([mask[0], mask[1]]);

    let mut out = Vec::with_capacity(count);
    for i in 0..count {
        let r = &plain[5 + 16 * i..5 + 16 * (i + 1)];
        let display_glucose = u16::from_le_bytes([r[6], r[7]]);
        let algorithm_wire = u16::from_le_bytes([r[8], r[9]]);
        let present_cstate = (r[10] >> 3) & 1;
        out.push(Gs3Record {
            index: start + i as u16,
            remaining: tail + (count - 1 - i) as u16,
            display_glucose,
            algorithm_glucose_decoded: algorithm_wire ^ alg_mask,
            display_valid: display_glucose > 0 && display_glucose < 0xff00 && present_cstate == 0,
            trend: r[10] & 7,
            present_cstate,
            algorithm_cstate: r[10] >> 4,
            temperature_wire: u16::from_le_bytes([r[0], r[1]]),
            current_wire: u16::from_le_bytes([r[4], r[5]]),
        });
    }
    Some(out)
}

/// Parse a decrypted 20-byte GS3 V3 device clock response (`0xf0 0x03`).
#[uniffi::export]
pub fn gs3_parse_device_time(plain: Vec<u8>) -> Option<Gs3DeviceTime> {
    if !gs3_valid_frame(plain.clone()) || plain.len() != 20 || plain[1] != 0xf0 || plain[2] != 0x03 {
        return None;
    }
    Some(Gs3DeviceTime {
        startover_time: u16::from_le_bytes([plain[3], plain[4]]),
        activation_time: u32::from_le_bytes(plain[5..9].try_into().ok()?),
        current_time: u32::from_le_bytes(plain[9..13].try_into().ok()?),
        last_time: u32::from_le_bytes(plain[13..17].try_into().ok()?),
        last_index: u16::from_le_bytes([plain[17], plain[18]]),
    })
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn golden_gs3_v3_transport_ofb_auth_history_and_record_decode() {
        let addr = vec![0xF6, 0x09, 0xFF, 0xE2, 0x20, 0xB2];
        let account = b"NIVELA000001".to_vec();

        // Auth frame checksum + OFB round-trip
        let auth = gs3_build_auth_plain(addr.clone(), account).unwrap();
        assert_eq!(auth.len(), 38);
        assert!(gs3_valid_frame(auth.clone()));
        let enc = gs3_transport_crypt(addr.clone(), auth.clone()).unwrap();
        assert_ne!(enc, auth);
        let dec = gs3_decrypt_frame(addr.clone(), enc).unwrap();
        assert_eq!(dec, auth);

        // Query + history frames
        let q = gs3_build_query_plain(0x03);
        assert!(gs3_valid_frame(q.clone()));
        assert_eq!(q[..3], [0x03, 0xf0, 0x03]);
        let h = gs3_build_history_plain(42, 0xffff);
        assert!(gs3_valid_frame(h));

        // Synthetic 1-record live 0x32 packet (8 + 16 = 24 bytes) with AES algorithm mask check
        let mask = encrypt_block(&GS3_ALGORITHM_KEY, &[0u8; 16]);
        let alg_mask = u16::from_le_bytes([mask[0], mask[1]]);
        let mut frame = vec![0u8; 24];
        frame[0] = 23; // len - 1
        frame[1] = 0x32;
        frame[2] = 1; // 1 record
        frame[3..5].copy_from_slice(&120u16.to_le_bytes()); // start index = 120
        // Record payload at 5..21:
        frame[11..13].copy_from_slice(&132u16.to_le_bytes()); // display_glucose = 132
        frame[13..15].copy_from_slice(&(135u16 ^ alg_mask).to_le_bytes()); // algorithm_glucose = 135
        frame[15] = 0x02; // trend = 2, present_cstate = 0
        // Remaining tail = 0 at 21..23
        apply_checksum(&mut frame);

        let enc_rec = gs3_transport_crypt(addr.clone(), frame.clone()).unwrap();
        let dec_rec = gs3_decrypt_frame(addr, enc_rec).unwrap();
        let recs = gs3_parse_records(dec_rec).unwrap();
        assert_eq!(recs.len(), 1);
        assert_eq!(recs[0].index, 120);
        assert_eq!(recs[0].display_glucose, 132);
        assert_eq!(recs[0].algorithm_glucose_decoded, 135);
        assert!(recs[0].display_valid);
        assert_eq!(recs[0].trend, 2);
    }
}
