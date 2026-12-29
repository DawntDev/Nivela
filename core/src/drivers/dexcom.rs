//! Dexcom G7 / ONE+ BLE glucose packet decoder & pure-Rust P-256 EC-JPAKE Schnorr ZKP crypto
//! ported from Juggluco (`app/Common/src/main/cpp/dexcom/{java.cpp, ecJPake.cpp}`).

use p256::elliptic_curve::ops::Reduce;
use p256::elliptic_curve::sec1::{FromEncodedPoint, ToEncodedPoint};
use p256::{AffinePoint, EncodedPoint, ProjectivePoint, Scalar, U256};
use sha2::{Digest, Sha256};

use crate::model::direction_from_rate;

pub const DEXCOM_PACKET_LEN: usize = 19;
pub const DEXCOM_INTERVAL_SECS: i32 = 5 * 60;
pub const DEXCOM_MIN_MGDL: i32 = 39;
pub const DEXCOM_MAX_MGDL: i32 = 501;

/// Party IDs used in Dexcom G7 EC-JPAKE Schnorr proof hashes (`ecJPake.cpp` lines 322-323).
pub const DEXCOM_PARTY_CLIENT: [u8; 6] = [0x63, 0x6c, 0x69, 0x65, 0x6e, 0x74]; // "client"
pub const DEXCOM_PARTY_SENSOR: [u8; 6] = [0x37, 0x56, 0x27, 0x67, 0x56, 0x27];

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

fn point_to_uncompressed65(pt: &ProjectivePoint) -> [u8; 65] {
    let ep = pt.to_affine().to_encoded_point(false);
    let mut out = [0u8; 65];
    out.copy_from_slice(ep.as_bytes());
    out
}

fn point_from_raw64(raw64: &[u8]) -> Option<ProjectivePoint> {
    if raw64.len() != 64 {
        return None;
    }
    let mut sec1 = [0u8; 65];
    sec1[0] = 0x04;
    sec1[1..65].copy_from_slice(raw64);
    let ep = EncodedPoint::from_bytes(sec1).ok()?;
    let aff = Option::<AffinePoint>::from(AffinePoint::from_encoded_point(&ep))?;
    Some(ProjectivePoint::from(aff))
}

fn scalar_from_be32(bytes: &[u8]) -> Option<Scalar> {
    let arr: [u8; 32] = bytes.try_into().ok()?;
    Some(<Scalar as Reduce<U256>>::reduce_bytes(&arr.into()))
}

fn jpake_schnorr_hash(
    generator: &ProjectivePoint,
    gv: &ProjectivePoint,
    pub_key: &ProjectivePoint,
    party: &[u8; 6],
) -> Scalar {
    let mut hasher = Sha256::new();
    for pt in [generator, gv, pub_key] {
        hasher.update(65u32.to_be_bytes());
        hasher.update(point_to_uncompressed65(pt));
    }
    hasher.update((party.len() as u32).to_be_bytes());
    hasher.update(party);
    let digest: [u8; 32] = hasher.finalize().into();
    <Scalar as Reduce<U256>>::reduce_bytes(&digest.into())
}

/// Create a 160-byte Dexcom G7 EC-JPAKE Schnorr ZKP certificate (`PCert::fill` + `byteify` in `ecJPake.cpp`):
/// `[pub_key_xy: 64][gv_xy: 64][proof_r: 32]`.
#[uniffi::export]
pub fn dexcom_jpake_create_cert(
    generator_raw64: Option<Vec<u8>>,
    private_key_32: Vec<u8>,
    random_v_32: Vec<u8>,
    is_client: bool,
) -> Option<Vec<u8>> {
    let g = match generator_raw64 {
        Some(ref raw) => point_from_raw64(raw)?,
        None => ProjectivePoint::GENERATOR,
    };
    let priv_s = scalar_from_be32(&private_key_32)?;
    let rand_v = scalar_from_be32(&random_v_32)?;
    let pub_key = g * priv_s;
    let gv = g * rand_v;
    let party = if is_client {
        &DEXCOM_PARTY_CLIENT
    } else {
        &DEXCOM_PARTY_SENSOR
    };
    let h = jpake_schnorr_hash(&g, &gv, &pub_key, party);
    let proof_r = rand_v - (h * priv_s);

    let mut out = Vec::with_capacity(160);
    out.extend_from_slice(&point_to_uncompressed65(&pub_key)[1..65]);
    out.extend_from_slice(&point_to_uncompressed65(&gv)[1..65]);
    out.extend_from_slice(&proof_r.to_bytes());
    Some(out)
}

/// Verify a 160-byte Dexcom G7 EC-JPAKE Schnorr ZKP certificate (`gv == G*r + pub*h`).
#[uniffi::export]
pub fn dexcom_jpake_verify_cert(
    generator_raw64: Option<Vec<u8>>,
    cert_160: Vec<u8>,
    is_client: bool,
) -> bool {
    if cert_160.len() != 160 {
        return false;
    }
    let g = match generator_raw64 {
        Some(ref raw) => match point_from_raw64(raw) {
            Some(p) => p,
            None => return false,
        },
        None => ProjectivePoint::GENERATOR,
    };
    let Some(pub_key) = point_from_raw64(&cert_160[0..64]) else {
        return false;
    };
    let Some(gv) = point_from_raw64(&cert_160[64..128]) else {
        return false;
    };
    let Some(proof_r) = scalar_from_be32(&cert_160[128..160]) else {
        return false;
    };
    let party = if is_client {
        &DEXCOM_PARTY_CLIENT
    } else {
        &DEXCOM_PARTY_SENSOR
    };
    let h = jpake_schnorr_hash(&g, &gv, &pub_key, party);
    let lhs = (g * proof_r) + (pub_key * h);
    lhs == gv
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn golden_dexcom_g7_glucoseinput_bitfields_and_index() {
        let mut pkt = vec![0u8; 19];
        pkt[0] = 0x4E;
        pkt[1] = 0x00;
        pkt[2..6].copy_from_slice(&3610i32.to_le_bytes());
        pkt[6..8].copy_from_slice(&12u16.to_le_bytes());
        pkt[10..12].copy_from_slice(&10u16.to_le_bytes());
        pkt[12..14].copy_from_slice(&142u16.to_le_bytes());
        pkt[14] = 0x06;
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

    #[test]
    fn golden_dexcom_p256_ec_jpake_schnorr_zkp_roundtrip() {
        let priv_key = vec![0x11u8; 32];
        let rand_v = vec![0x22u8; 32];
        let cert = dexcom_jpake_create_cert(None, priv_key, rand_v, true).unwrap();
        assert_eq!(cert.len(), 160);
        // Valid for client party, rejected for sensor party or tampered byte
        assert!(dexcom_jpake_verify_cert(None, cert.clone(), true));
        assert!(!dexcom_jpake_verify_cert(None, cert.clone(), false));
        let mut bad = cert;
        bad[159] ^= 0x01;
        assert!(!dexcom_jpake_verify_cert(None, bad, true));
    }
}
