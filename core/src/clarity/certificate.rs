//! Petición del certificado con el que Dexcom reconoce a este teléfono al abrir la conexión.

use p256::ecdsa::{signature::Signer, DerSignature, SigningKey};
use p256::elliptic_curve::rand_core::OsRng;
use p256::pkcs8::{EncodePrivateKey, EncodePublicKey};
use p256::SecretKey;

use super::codec::base64;
use super::{protocol_error, ClarityError};

fn der(tag: u8, content: &[u8]) -> Vec<u8> {
    let mut out = vec![tag];
    match content.len() {
        n @ 0..=127 => out.push(n as u8),
        n @ 128..=255 => out.extend([0x81, n as u8]),
        n => out.extend([0x82, (n >> 8) as u8, n as u8]),
    }
    out.extend(content);
    out
}

/// Los mismos datos que pone la app de Dexcom; con atributo de nombre X.520 y tipo de texto.
const SUBJECT: [(u8, u8, &str); 6] =
    [(3, 0x0c, "dexcom.com"), (10, 0x0c, "Dexcom"), (11, 0x0c, "R&D"), (7, 0x0c, "San Diego"), (8, 0x0c, "California"), (6, 0x13, "US")];

/// BasicConstraints crítico con cA=TRUE, como en la petición de la app de Dexcom.
const EXTENSIONS: [u8; 19] = [0x30, 0x11, 0x30, 0x0f, 0x06, 0x03, 0x55, 0x1d, 0x13, 0x01, 0x01, 0xff, 0x04, 0x05, 0x30, 0x03, 0x01, 0x01, 0xff];

pub struct Request {
    /// PKCS#8, lo que entiende Android.
    pub private_key: Vec<u8>,
    pub pem: String,
}

pub fn request() -> Result<Request, ClarityError> {
    let secret = SecretKey::random(&mut OsRng);
    let failed = |_| protocol_error("could not create the certificate key");
    let public = secret.public_key().to_public_key_der().map_err(|_| protocol_error("could not create the certificate key"))?;
    let private_key = secret.to_pkcs8_der().map_err(failed)?.as_bytes().to_vec();

    let name: Vec<u8> = SUBJECT
        .iter()
        .flat_map(|(attribute, kind, text)| der(0x31, &der(0x30, &[vec![0x06, 3, 0x55, 4, *attribute], der(*kind, text.as_bytes())].concat())))
        .collect();
    // extensionRequest, 1.2.840.113549.1.9.14
    let attribute = [vec![0x06, 9, 0x2a, 0x86, 0x48, 0x86, 0xf7, 0x0d, 1, 9, 14], der(0x31, &EXTENSIONS)].concat();
    let info = der(0x30, &[vec![0x02, 1, 0], der(0x30, &name), public.as_bytes().to_vec(), der(0xa0, &der(0x30, &attribute))].concat());
    let signature: DerSignature = SigningKey::from(&secret).sign(&info);
    // ecdsa-with-SHA256, 1.2.840.10045.4.3.2
    let algorithm = der(0x30, &[0x06, 8, 0x2a, 0x86, 0x48, 0xce, 0x3d, 4, 3, 2]);
    let whole = der(0x30, &[info, algorithm, der(0x03, &[&[0], signature.as_bytes()].concat())].concat());

    let text = base64(&whole);
    let lines: Vec<&str> = text.as_bytes().chunks(64).map(|l| std::str::from_utf8(l).expect("base64 es ASCII")).collect();
    Ok(Request { private_key, pem: format!("-----BEGIN CERTIFICATE REQUEST-----\n{}\n-----END CERTIFICATE REQUEST-----\n", lines.join("\n")) })
}
