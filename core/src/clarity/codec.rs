//! Base64, AES-CBC, HMAC, gzip, UUID y fechas tal como los usa el protocolo de Clarity.

use std::io::{Read, Write};

use aes::cipher::{generic_array::GenericArray, BlockDecrypt, BlockEncrypt, KeyInit};
use aes::Aes256;
use base64ct::{Base64, Base64UrlUnpadded, Encoding};
use chrono::{FixedOffset, TimeZone};
use flate2::{read::GzDecoder, write::GzEncoder, Compression};
use hmac::{Hmac, Mac};
use p256::elliptic_curve::rand_core::{OsRng, RngCore};
use sha2::{Digest, Sha256};

use super::{protocol_error, ClarityError};

const MAX_PLAIN: u64 = 16 * 1024 * 1024;

pub fn random<const N: usize>() -> [u8; N] {
    let mut out = [0; N];
    OsRng.fill_bytes(&mut out);
    out
}

pub fn sha256(data: &[u8]) -> [u8; 32] {
    Sha256::digest(data).into()
}

pub fn hmac(key: &[u8], data: &[u8]) -> [u8; 32] {
    let mut mac = <Hmac<Sha256> as Mac>::new_from_slice(key).expect("HMAC admite claves de cualquier largo");
    mac.update(data);
    mac.finalize().into_bytes().into()
}

/// Dexcom firma con los primeros 16 bytes del HMAC.
pub fn signature(key: &[u8], data: &[u8]) -> [u8; 16] {
    hmac(key, data)[..16].try_into().expect("16 de 32 bytes")
}

pub fn same(a: &[u8], b: &[u8]) -> bool {
    a.len() == b.len() && a.iter().zip(b).fold(0, |diff, (x, y)| diff | (x ^ y)) == 0
}

pub fn cbc_encrypt(key: &[u8; 32], iv: [u8; 16], data: &mut [u8]) -> Result<(), ClarityError> {
    whole_blocks(data)?;
    let cipher = Aes256::new(GenericArray::from_slice(key));
    let mut previous = iv;
    for block in data.chunks_exact_mut(16) {
        block.iter_mut().zip(previous).for_each(|(b, p)| *b ^= p);
        cipher.encrypt_block(GenericArray::from_mut_slice(block));
        previous.copy_from_slice(block);
    }
    Ok(())
}

pub fn cbc_decrypt(key: &[u8; 32], iv: [u8; 16], data: &mut [u8]) -> Result<(), ClarityError> {
    whole_blocks(data)?;
    let cipher = Aes256::new(GenericArray::from_slice(key));
    let mut previous = iv;
    for block in data.chunks_exact_mut(16) {
        let current: [u8; 16] = (&*block).try_into().expect("bloque de 16 bytes");
        cipher.decrypt_block(GenericArray::from_mut_slice(block));
        block.iter_mut().zip(previous).for_each(|(b, p)| *b ^= p);
        previous = current;
    }
    Ok(())
}

fn whole_blocks(data: &[u8]) -> Result<(), ClarityError> {
    if data.is_empty() || data.len() % 16 != 0 {
        return Err(protocol_error("encrypted data has a wrong length"));
    }
    Ok(())
}

pub fn base64(data: &[u8]) -> String {
    Base64::encode_string(data)
}

pub fn base64url(data: &[u8]) -> String {
    Base64UrlUnpadded::encode_string(data)
}

pub fn from_base64url(text: &str) -> Result<Vec<u8>, ClarityError> {
    Base64UrlUnpadded::decode_vec(text).map_err(|_| protocol_error("invalid base64"))
}

pub fn gzip(data: &[u8]) -> Vec<u8> {
    let mut out = GzEncoder::new(Vec::new(), Compression::default());
    out.write_all(data).and_then(|()| out.finish()).expect("escribir en memoria no falla")
}

pub fn gunzip(data: &[u8]) -> Result<Vec<u8>, ClarityError> {
    let mut out = Vec::new();
    GzDecoder::new(data)
        .take(MAX_PLAIN + 1)
        .read_to_end(&mut out)
        .map_err(|_| protocol_error("invalid gzip"))?;
    if out.len() as u64 > MAX_PLAIN {
        return Err(protocol_error("response too large"));
    }
    Ok(out)
}

fn format_uuid(mut b: [u8; 16]) -> String {
    b[6] = (b[6] & 0x0f) | 0x40;
    b[8] = (b[8] & 0x3f) | 0x80;
    let hex: String = b.iter().map(|x| format!("{x:02x}")).collect();
    format!("{}-{}-{}-{}-{}", &hex[..8], &hex[8..12], &hex[12..16], &hex[16..20], &hex[20..])
}

pub fn uuid() -> String {
    format_uuid(random())
}

/// El mismo nombre da siempre el mismo UUID: así un cambio llega al registro que ya está en Clarity.
pub fn stable_uuid(name: &str) -> String {
    format_uuid(sha256(name.as_bytes())[..16].try_into().expect("16 de 32 bytes"))
}

pub fn is_uuid(s: &str) -> bool {
    s.len() == 36
        && s.bytes().enumerate().all(|(i, c)| match i {
            8 | 13 | 18 | 23 => c == b'-',
            _ => matches!(c, b'0'..=b'9' | b'a'..=b'f'),
        })
}

fn date(seconds: i64, offset: i32) -> String {
    FixedOffset::east_opt(offset)
        .and_then(|zone| zone.timestamp_opt(seconds, 0).single())
        .map(|t| t.format("%Y-%m-%dT%H:%M:%S").to_string())
        .unwrap_or_else(|| "1970-01-01T00:00:00".into())
}

fn zone(offset: i32) -> String {
    let minutes = offset.abs() / 60;
    format!("{}{:02}:{:02}", if offset < 0 { '-' } else { '+' }, minutes / 60, minutes % 60)
}

pub fn utc(seconds: i64) -> String {
    format!("{}.000Z", date(seconds, 0))
}

/// Hora local de la persona en ese momento, con su diferencia con UTC en segundos.
pub fn local(seconds: i64, offset: i32) -> String {
    format!("{}.000{}", date(seconds, offset), zone(offset))
}

/// La cabecera de cada mensaje lleva siete decimales.
pub fn message_time(seconds: i64, offset: i32) -> String {
    format!("{}.0000000{}", date(seconds, offset), zone(offset))
}
