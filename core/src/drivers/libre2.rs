//! FreeStyle Libre 2 / 2+ (EU & US14Day) NFC and BLE stream cryptography & framing
//! ported directly from Juggluco (`app/Common/src/main/cpp/libre2_imp/processing/{eu_crypto.hpp, persistent_state.hpp, nfc_payload.hpp}`).

/// Decrypted 44-byte Libre 2 EU BLE stream packet with CRC-16 validity flag.
#[derive(Debug, Clone, PartialEq, Eq, uniffi::Record)]
pub struct Libre2DecryptedBle {
    pub valid: bool,
    pub bytes: Vec<u8>,
}

/// Unpacked 6-byte Libre NFC trend/history measurement record (`unpack_nfc_record`).
#[derive(Debug, Clone, PartialEq, Eq, uniffi::Record)]
pub struct Libre2RawRecord {
    pub raw_glucose: u16,
    pub raw_temperature: u16,
    pub quality_high: u16,
    pub thermistor_denominator: u16,
    pub quality_low: u16,
}

fn rd_u16(b: &[u8]) -> u16 {
    u16::from_le_bytes([b[0], b[1]])
}

fn wr_u16(b: &mut [u8], v: u16) {
    let le = v.to_le_bytes();
    b[0] = le[0];
    b[1] = le[1];
}

/// Reflected 0x8408 CRC-16 with initial 0xFFFF followed by 16-bit reversal (`state_crc` in `persistent_state.hpp`).
#[uniffi::export]
pub fn libre2_state_crc(bytes: Vec<u8>) -> u16 {
    let mut crc: u16 = 0xFFFF;
    for b in bytes {
        crc ^= u16::from(b);
        for _ in 0..8 {
            crc = if crc & 1 != 0 {
                (crc >> 1) ^ 0x8408
            } else {
                crc >> 1
            };
        }
    }
    crc.reverse_bits()
}

fn eu_shift(v: u16) -> u16 {
    (v >> 2)
        ^ if v & 1 != 0 { 0x6860 } else { 0 }
        ^ if v & 2 != 0 { 0xA0C5 } else { 0 }
}

fn eu_crypto_round(v: [u16; 4]) -> [u16; 4] {
    let mut r = [0u16; 8];
    for i in 0..4 {
        let prev = if i > 0 { r[i - 1] } else { v[0] };
        r[i] = eu_shift(prev) ^ v[3 - i];
    }
    r[4] = eu_shift(r[3]);
    for i in 5..8 {
        r[i] = eu_shift(r[i - 1] ^ r[i - 5]);
    }
    [r[3] ^ r[7], r[2] ^ r[6], r[1] ^ r[5], r[0] ^ r[4]]
}

fn eu_crypto_seed(uid: &[u8; 8], x: u16, y: u16) -> [u16; 4] {
    [
        rd_u16(&uid[4..6]).wrapping_add(x).wrapping_add(y),
        rd_u16(&uid[2..4]),
        rd_u16(&uid[0..2]).wrapping_add(x.wrapping_mul(2)),
        0x241A ^ 0x14C6,
    ]
}

fn eu_crypto_seed4(uid: &[u8; 8], v: [u16; 4]) -> [u16; 4] {
    [
        rd_u16(&uid[4..6]).wrapping_add(v[0]),
        rd_u16(&uid[2..4]).wrapping_add(v[1]),
        rd_u16(&uid[0..2]).wrapping_add(v[2]),
        v[3].wrapping_add(0x14C6),
    ]
}

fn eu_word_bytes(words: [u16; 4]) -> [u8; 8] {
    let mut out = [0u8; 8];
    for (i, w) in words.iter().enumerate() {
        wr_u16(&mut out[2 * i..2 * i + 2], *w);
    }
    out
}

fn eu_command_signature(uid: &[u8; 8], command: u16, argument: u16) -> [u8; 4] {
    let w = eu_crypto_round(eu_crypto_seed(uid, command, argument));
    let mut out = [0u8; 4];
    wr_u16(&mut out[0..2], w[0] ^ 0x4163);
    wr_u16(&mut out[2..4], w[1] ^ 0x4344);
    out
}

fn eu_ble_key(uid: &[u8; 8], nonce: u16) -> [u8; 64] {
    let sig = eu_command_signature(uid, 0x1B, 0x1B6A);
    let x = (rd_u16(&sig[0..2]) ^ rd_u16(&sig[2..4])) | 0x63;
    let mut words = eu_crypto_round(eu_crypto_seed(uid, x, nonce ^ 0x63));
    let mut out = [0u8; 64];
    for block in 0..8 {
        let bytes = eu_word_bytes(words);
        out[8 * block..8 * block + 8].copy_from_slice(&bytes);
        words = eu_crypto_round(words);
    }
    out
}

/// Encrypt or decrypt a 344-byte Libre 2 EU (or US 14-day) NFC FRAM payload (`crypt_nfc`).
#[uniffi::export]
pub fn libre2_crypt_nfc(
    uid_8: Vec<u8>,
    patch_info_6: Vec<u8>,
    fram_344: Vec<u8>,
    us14day: bool,
) -> Option<Vec<u8>> {
    let uid: [u8; 8] = uid_8.try_into().ok()?;
    let info: [u8; 6] = patch_info_6.try_into().ok()?;
    if fram_344.len() != 344 {
        return None;
    }
    let patch_word = rd_u16(&info[4..6]);
    let body_arg = if us14day { patch_word } else { patch_word ^ 0x44 };
    let mut out = vec![0u8; 344];
    for block in 0..43u16 {
        let arg = if us14day && (block < 3 || block >= 40) {
            0xCADC
        } else {
            body_arg
        };
        let key = eu_word_bytes(eu_crypto_round(eu_crypto_seed(&uid, block, arg)));
        let base = usize::from(block) * 8;
        for j in 0..8 {
            out[base + j] = fram_344[base + j] ^ key[j];
        }
    }
    Some(out)
}

/// Build the 5-byte NFC activation payload (`activation_payload_eu`).
#[uniffi::export]
pub fn libre2_activation_payload(uid_8: Vec<u8>) -> Option<Vec<u8>> {
    let uid: [u8; 8] = uid_8.try_into().ok()?;
    let sig = eu_command_signature(&uid, 0x1B, 0x1B6A);
    Some(vec![0x1B, sig[0], sig[1], sig[2], sig[3]])
}

/// Build the 9-byte NFC enable-streaming payload (`enable_streaming_payload_eu`).
#[uniffi::export]
pub fn libre2_enable_streaming_payload(
    uid_8: Vec<u8>,
    patch_info_6: Vec<u8>,
    unlock_code: u32,
) -> Option<Vec<u8>> {
    let uid: [u8; 8] = uid_8.try_into().ok()?;
    let info: [u8; 6] = patch_info_6.try_into().ok()?;
    let mut out = vec![0u8; 9];
    out[0] = 0x1E;
    out[1..5].copy_from_slice(&unlock_code.to_le_bytes());
    let sig = eu_command_signature(&uid, 0x1E, (unlock_code as u16) ^ rd_u16(&info[4..6]));
    out[5..9].copy_from_slice(&sig);
    Some(out)
}

/// Build the 12-byte BLE login/streaming unlock payload (`streaming_unlock_payload_eu`).
#[uniffi::export]
pub fn libre2_streaming_unlock_payload(
    uid_8: Vec<u8>,
    patch_info_6: Vec<u8>,
    unlock_code: u32,
    unlock_count: u32,
) -> Option<Vec<u8>> {
    let uid: [u8; 8] = uid_8.try_into().ok()?;
    let info: [u8; 6] = patch_info_6.try_into().ok()?;
    let activation = eu_command_signature(&uid, 0x1B, 0x1B6A);
    let enable = eu_command_signature(&uid, 0x1E, (unlock_code as u16) ^ rd_u16(&info[4..6]));
    let time = unlock_code.wrapping_add(u32::from(unlock_count as u16));
    let mut out = vec![0u8; 12];
    out[0..4].copy_from_slice(&time.to_le_bytes());

    let intermediate = eu_word_bytes(eu_crypto_round(eu_crypto_seed4(
        &uid,
        [
            rd_u16(&enable[0..2]) ^ ((time >> 16) as u16),
            rd_u16(&activation[0..2]),
            rd_u16(&enable[2..4]) ^ (time as u16),
            rd_u16(&activation[2..4]),
        ],
    )));
    let a = vec![
        0xC1,
        0xC4,
        0xC3,
        0xC0,
        0xD4,
        0xE1,
        0xE7,
        0xBA,
        intermediate[0],
        intermediate[1],
    ];
    let b = vec![
        activation[0],
        activation[1],
        activation[2],
        activation[3],
        enable[0],
        enable[1],
    ];
    let c = vec![enable[2], enable[3], out[0], out[1], out[2], out[3]];
    let checksums = [
        libre2_state_crc(a),
        libre2_state_crc(intermediate[2..8].to_vec()),
        libre2_state_crc(b),
        libre2_state_crc(c),
    ];
    let response = eu_word_bytes(eu_crypto_round(eu_crypto_seed4(&uid, checksums)));
    out[4..12].copy_from_slice(&response);
    Some(out)
}

/// Decrypt a 46-byte Libre 2 EU BLE stream packet and validate its trailing CRC-16 (`decrypt_ble_eu`).
#[uniffi::export]
pub fn libre2_decrypt_ble(uid_8: Vec<u8>, packet_46: Vec<u8>) -> Option<Libre2DecryptedBle> {
    let uid: [u8; 8] = uid_8.try_into().ok()?;
    if packet_46.len() != 46 {
        return None;
    }
    let key = eu_ble_key(&uid, rd_u16(&packet_46[0..2]));
    let mut bytes = vec![0u8; 44];
    for i in 0..44 {
        bytes[i] = packet_46[i + 2] ^ key[i];
    }
    let valid = libre2_state_crc(bytes[..42].to_vec()) == rd_u16(&bytes[42..44]);
    Some(Libre2DecryptedBle { valid, bytes })
}

/// Encrypt a 44-byte Libre 2 EU BLE plaintext with a 16-bit nonce (`encrypt_ble_eu`).
#[uniffi::export]
pub fn libre2_encrypt_ble(uid_8: Vec<u8>, plain_44: Vec<u8>, nonce: u16) -> Option<Vec<u8>> {
    let uid: [u8; 8] = uid_8.try_into().ok()?;
    if plain_44.len() != 44 {
        return None;
    }
    let mut out = vec![0u8; 46];
    wr_u16(&mut out[0..2], nonce);
    let key = eu_ble_key(&uid, nonce);
    for i in 0..44 {
        out[i + 2] = plain_44[i] ^ key[i];
    }
    Some(out)
}

/// Unpack a 6-byte Libre NFC measurement record (`unpack_nfc_record`).
#[uniffi::export]
pub fn libre2_unpack_nfc_record(
    bytes_6: Vec<u8>,
    thermistor_reference: u16,
    legacy_libre1: bool,
) -> Option<Libre2RawRecord> {
    if bytes_6.len() != 6 {
        return None;
    }
    let mut bits: u64 = 0;
    for (i, &b) in bytes_6.iter().enumerate() {
        bits |= u64::from(b) << (8 * i);
    }
    let delta = ((bits >> 38) & 0x1FF) as i32;
    let denom = i32::from(thermistor_reference) + if (bits >> 47) != 0 { -delta } else { delta };
    let high = ((bits >> 14) & 0xC00) as u16;
    let low = ((bits >> 14) & 0x3FF) as u16;
    Some(Libre2RawRecord {
        raw_glucose: (bits & 0x3FFF) as u16,
        raw_temperature: ((bits >> 26) & 0xFFF) as u16,
        quality_high: if legacy_libre1 && high == 0 { low } else { high },
        thermistor_denominator: denom.clamp(0, u16::MAX as i32) as u16,
        quality_low: if legacy_libre1 {
            if high != 0 { low & 0x1FF } else { 0 }
        } else {
            low
        },
    })
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn golden_libre2_ble_nfc_crypto_and_unlock_payloads() {
        let uid = vec![0xE0, 0x07, 0xA0, 0x00, 0x12, 0x34, 0x56, 0x78];
        let info = vec![0x9D, 0x08, 0x30, 0x01, 0x71, 0x00];

        // Activation & streaming payloads have exact lengths and deterministic signatures
        let act = libre2_activation_payload(uid.clone()).unwrap();
        assert_eq!(act.len(), 5);
        assert_eq!(act[0], 0x1B);

        let en = libre2_enable_streaming_payload(uid.clone(), info.clone(), 42).unwrap();
        assert_eq!(en.len(), 9);
        assert_eq!(en[0], 0x1E);

        let unlock = libre2_streaming_unlock_payload(uid.clone(), info.clone(), 42, 7).unwrap();
        assert_eq!(unlock.len(), 12);
        assert_eq!(u32::from_le_bytes(unlock[0..4].try_into().unwrap()), 49);

        // BLE encrypt -> decrypt round-trip validates trailing state_crc
        let mut plain = vec![0u8; 44];
        for (i, b) in plain[..42].iter_mut().enumerate() {
            *b = (i as u8).wrapping_mul(7).wrapping_add(3);
        }
        let crc = libre2_state_crc(plain[..42].to_vec());
        wr_u16(&mut plain[42..44], crc);

        let pkt = libre2_encrypt_ble(uid.clone(), plain.clone(), 0x1234).unwrap();
        assert_eq!(pkt.len(), 46);
        let dec = libre2_decrypt_ble(uid.clone(), pkt).unwrap();
        assert!(dec.valid);
        assert_eq!(dec.bytes, plain);

        // NFC 344-byte FRAM XOR cipher is involutive (encrypt(encrypt(x)) == x)
        let fram: Vec<u8> = (0..344).map(|i| (i & 0xFF) as u8).collect();
        let enc_fram = libre2_crypt_nfc(uid.clone(), info.clone(), fram.clone(), false).unwrap();
        assert_ne!(enc_fram, fram);
        let dec_fram = libre2_crypt_nfc(uid, info, enc_fram, false).unwrap();
        assert_eq!(dec_fram, fram);
    }
}
