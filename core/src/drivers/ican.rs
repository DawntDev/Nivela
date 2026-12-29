// SPDX-License-Identifier: GPL-3.0-or-later
//! Sinocare iCan i3 / i6 / i7 pure-Rust AES-128-ECB & AES-128-CBC/PKCS7 crypto and
//! 19-byte CGM measurement parser (ported from Glucy/JugglucoNG).

use aes::cipher::{BlockDecrypt, BlockEncrypt, KeyInit};
use aes::Aes128;
use serde::{Deserialize, Serialize};

#[derive(Debug, Clone, PartialEq, Serialize, Deserialize, uniffi::Record)]
pub struct ICanLiveReading {
    pub sequence_number: u16,
    pub status_byte: u8,
    pub glucose_mmol: f32,
    pub glucose_mgdl: i32,
}

/// Build the 16-byte CBC IV from the 4-byte F3 auth challenge (`[1]=c0, [6]=c1, [10]=c2, [15]=c3`).
#[uniffi::export]
pub fn ican_build_auth_iv(challenge: Vec<u8>) -> Option<Vec<u8>> {
    if challenge.len() != 4 {
        return None;
    }
    let mut iv = vec![0u8; 16];
    iv[1] = challenge[0];
    iv[6] = challenge[1];
    iv[10] = challenge[2];
    iv[15] = challenge[3];
    Some(iv)
}

/// AES-128-ECB encrypt a single 16-byte block.
#[uniffi::export]
pub fn ican_aes_ecb_encrypt(plaintext: Vec<u8>, key: Vec<u8>) -> Option<Vec<u8>> {
    if plaintext.len() != 16 || key.len() != 16 {
        return None;
    }
    let cipher = Aes128::new_from_slice(&key).ok()?;
    let mut block = aes::Block::clone_from_slice(&plaintext);
    cipher.encrypt_block(&mut block);
    Some(block.to_vec())
}

/// AES-128-ECB decrypt a single 16-byte block.
#[uniffi::export]
pub fn ican_aes_ecb_decrypt(ciphertext: Vec<u8>, key: Vec<u8>) -> Option<Vec<u8>> {
    if ciphertext.len() != 16 || key.len() != 16 {
        return None;
    }
    let cipher = Aes128::new_from_slice(&key).ok()?;
    let mut block = aes::Block::clone_from_slice(&ciphertext);
    cipher.decrypt_block(&mut block);
    Some(block.to_vec())
}

/// AES-128-CBC + PKCS7 encrypt in pure Rust.
#[uniffi::export]
pub fn ican_aes_cbc_encrypt_pkcs7(plaintext: Vec<u8>, key: Vec<u8>, iv: Vec<u8>) -> Option<Vec<u8>> {
    if key.len() != 16 || iv.len() != 16 {
        return None;
    }
    let cipher = Aes128::new_from_slice(&key).ok()?;
    let pad = 16 - (plaintext.len() % 16);
    let mut padded = plaintext;
    padded.resize(padded.len() + pad, pad as u8);

    let mut out = Vec::with_capacity(padded.len());
    let mut prev = [0u8; 16];
    prev.copy_from_slice(&iv);
    for chunk in padded.chunks_exact(16) {
        let mut xored = [0u8; 16];
        for i in 0..16 {
            xored[i] = chunk[i] ^ prev[i];
        }
        let mut block = aes::Block::from(xored);
        cipher.encrypt_block(&mut block);
        prev.copy_from_slice(&block);
        out.extend_from_slice(&block);
    }
    Some(out)
}

/// AES-128-CBC + PKCS7 decrypt in pure Rust.
#[uniffi::export]
pub fn ican_aes_cbc_decrypt_pkcs7(ciphertext: Vec<u8>, key: Vec<u8>, iv: Vec<u8>) -> Option<Vec<u8>> {
    if key.len() != 16 || iv.len() != 16 || ciphertext.is_empty() || ciphertext.len() % 16 != 0 {
        return None;
    }
    let cipher = Aes128::new_from_slice(&key).ok()?;
    let mut out = Vec::with_capacity(ciphertext.len());
    let mut prev = [0u8; 16];
    prev.copy_from_slice(&iv);
    for chunk in ciphertext.chunks_exact(16) {
        let mut block = aes::Block::clone_from_slice(chunk);
        cipher.decrypt_block(&mut block);
        for i in 0..16 {
            out.push(block[i] ^ prev[i]);
        }
        prev.copy_from_slice(chunk);
    }
    let pad = *out.last()? as usize;
    if pad == 0 || pad > 16 || pad > out.len() {
        return None;
    }
    if !out[out.len() - pad..].iter().all(|&b| b as usize == pad) {
        return None;
    }
    out.truncate(out.len() - pad);
    Some(out)
}

/// Parse a 19-byte iCan live notification (`[seqLo, seqHi, 0x02, 16B AES-CBC/PKCS7]`).
#[uniffi::export]
pub fn ican_parse_live_notification(
    data: Vec<u8>,
    aes_key: Vec<u8>,
    auth_challenge: Vec<u8>,
) -> Option<ICanLiveReading> {
    if data.len() != 19 {
        return None;
    }
    let header_seq = u16::from_le_bytes([data[0], data[1]]);
    let iv = ican_build_auth_iv(auth_challenge)?;
    let dec = ican_aes_cbc_decrypt_pkcs7(data[3..19].to_vec(), aes_key, iv)?;
    if dec.len() != 13 || dec[0] != 0x0D {
        return None;
    }
    let seq_check = u16::from_le_bytes([dec[4], dec[5]]);
    if seq_check != header_seq {
        return None;
    }
    let raw_u16 = u16::from_le_bytes([dec[2], dec[3]]);
    let mantissa = raw_u16 & 0x0FFF;
    let glucose_mmol = (mantissa as f32) / 100.0;
    let glucose_mgdl = (glucose_mmol * 18.0 + 0.5) as i32;
    Some(ICanLiveReading {
        sequence_number: header_seq,
        status_byte: dec[1],
        glucose_mmol,
        glucose_mgdl,
    })
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn ican_nist_fips197_and_live_notification_roundtrip() {
        // NIST FIPS 197 Appendix B test vector
        let key = vec![
            0x2b, 0x7e, 0x15, 0x16, 0x28, 0xae, 0xd2, 0xa6,
            0xab, 0xf7, 0x15, 0x88, 0x09, 0xcf, 0x4f, 0x3c,
        ];
        let pt = vec![
            0x32, 0x43, 0xf6, 0xa8, 0x88, 0x5a, 0x30, 0x8d,
            0x31, 0x31, 0x98, 0xa2, 0xe0, 0x37, 0x07, 0x34,
        ];
        let expected = vec![
            0x39, 0x25, 0x84, 0x1d, 0x02, 0xdc, 0x09, 0xfb,
            0xdc, 0x11, 0x85, 0x97, 0x19, 0x6a, 0x0b, 0x32,
        ];
        let ct = ican_aes_ecb_encrypt(pt.clone(), key.clone()).unwrap();
        assert_eq!(ct, expected);
        assert_eq!(ican_aes_ecb_decrypt(ct, key.clone()).unwrap(), pt);

        // Live 19-byte notification roundtrip (6.20 mmol/L -> 112 mg/dL, seq 77)
        let challenge = vec![0x11, 0x22, 0x33, 0x44];
        let iv = ican_build_auth_iv(challenge.clone()).unwrap();
        let mut frame13 = vec![0u8; 13];
        frame13[0] = 0x0D;
        frame13[1] = 0x80; // RUNNING
        frame13[2..4].copy_from_slice(&620u16.to_le_bytes());
        frame13[4..6].copy_from_slice(&77u16.to_le_bytes());
        frame13[6] = 0x01;
        let enc = ican_aes_cbc_encrypt_pkcs7(frame13, key.clone(), iv).unwrap();
        assert_eq!(enc.len(), 16);
        let mut notif = vec![77u8, 0, 0x02];
        notif.extend_from_slice(&enc);
        let parsed = ican_parse_live_notification(notif, key, challenge).unwrap();
        assert_eq!(parsed.sequence_number, 77);
        assert_eq!(parsed.status_byte, 0x80);
        assert_eq!(parsed.glucose_mgdl, 112);
    }
}
