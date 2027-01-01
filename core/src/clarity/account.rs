//! Entrada con la cuenta de Dexcom y permisos que se renuevan solos. La contraseña solo la ve la página de Dexcom.

use std::collections::BTreeMap;

use serde::{Deserialize, Serialize};
use serde_json::Value;

use super::codec::{base64url, from_base64url, is_uuid, random, sha256, uuid};
use super::{login_error, protocol_error, ClarityDevice, ClarityError};

/// Registro de la app G7 en Dexcom, el mismo que usaba el código de Juggluco. No es de ninguna persona.
const CLIENT_ID: &str = "B7DC62F4-7A40-44B0-A48B-98A95039A48A";
const CLIENT_SECRET: &str = "12C8CA22-60EB-451F-A5F5-CE8F4DA19154";
const REDIRECT: &str = "dexcomg7://uam_redirect_uri";
const AUTHORIZE: &str = "https://global.dexcom.com/identity/connect/authorize";
pub const TOKEN_URL: &str = "https://global.dexcom.com/identity/connect/token";
const SCOPES: &str = "AccountManagement openid offline_access DataShare egv event calibration";
const LOGIN_SECONDS: i64 = 900;

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct Account {
    pub id: String,
    pub country: String,
    pub access_token: String,
    pub refresh_token: String,
    pub expires_at: i64,
    pub app_instance: String,
    /// 16 bytes al azar que hacen de número de serie del teléfono.
    pub hardware_id: String,
    pub device: ClarityDevice,
    /// None hasta que Dexcom dice qué servidor toca en su país.
    pub services: Option<Services>,
    pub certificate: Option<Certificate>,
    /// Clave y petición guardadas antes de mandarlas, para repetir la misma si se pierde la respuesta.
    pub requested: Option<CertificateRequest>,
}

#[derive(Debug, Clone, PartialEq, Serialize, Deserialize)]
pub struct Services {
    pub session: String,
    pub upload: String,
    pub certificate: String,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct Certificate {
    pub certificate: Vec<u8>,
    pub issuer: Vec<u8>,
    pub private_key: Vec<u8>,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct CertificateRequest {
    pub private_key: Vec<u8>,
    pub pem: String,
}

/// Una entrada empezada, mientras la persona escribe su contraseña en la página de Dexcom.
pub struct Attempt {
    created: i64,
    state: String,
    nonce: String,
    verifier: String,
    device: ClarityDevice,
    pub url: String,
}

pub fn encode(text: &str) -> String {
    text.bytes()
        .map(|b| match b {
            b'a'..=b'z' | b'A'..=b'Z' | b'0'..=b'9' | b'-' | b'.' | b'_' | b'~' => char::from(b).to_string(),
            _ => format!("%{b:02X}"),
        })
        .collect()
}

pub fn form(fields: &[(&str, &str)]) -> String {
    fields.iter().map(|(name, value)| format!("{name}={}", encode(value))).collect::<Vec<_>>().join("&")
}

fn country_code(text: &str) -> bool {
    text.len() == 2 && text.bytes().all(|b| b.is_ascii_uppercase())
}

pub fn begin(country: &str, locale: &str, device: ClarityDevice, now: i64) -> Result<Attempt, ClarityError> {
    if !country_code(country) {
        return Err(login_error("the country must have two letters"));
    }
    let [state, nonce, verifier] = [(); 3].map(|()| base64url(&random::<32>()));
    let url = format!("{AUTHORIZE}?{}", form(&[
        ("client_id", CLIENT_ID),
        ("response_type", "code id_token"),
        ("redirect_uri", REDIRECT),
        ("scope", SCOPES),
        ("prompt", "login"),
        ("state", &state),
        ("nonce", &nonce),
        ("code_challenge_method", "S256"),
        ("code_challenge", &base64url(&sha256(verifier.as_bytes()))),
        ("ui_locales", locale),
        ("phone_location_country_code", country),
    ]));
    Ok(Attempt { created: now, state, nonce, verifier, device, url })
}

fn decode(text: &str) -> Option<String> {
    let mut out = Vec::new();
    let mut bytes = text.bytes();
    while let Some(b) = bytes.next() {
        out.push(match b {
            b'%' => (char::from(bytes.next()?).to_digit(16)? * 16 + char::from(bytes.next()?).to_digit(16)?) as u8,
            b'+' => b' ',
            _ => b,
        });
    }
    String::from_utf8(out).ok()
}

fn callback_fields(callback: &str) -> Option<BTreeMap<String, String>> {
    let query = callback.strip_prefix(REDIRECT)?.strip_prefix(['#', '?'])?;
    let mut fields = BTreeMap::new();
    for field in query.split('&') {
        let (name, value) = field.split_once('=')?;
        if fields.insert(decode(name)?, decode(value)?).is_some() {
            return None;
        }
    }
    Some(fields)
}

/// Lo que dice un token de sí mismo. Quien da fe de él es la conexión segura con Dexcom, no su firma.
fn claims(token: &str) -> Result<Value, ClarityError> {
    let middle = token.split('.').nth(1).ok_or_else(|| protocol_error("invalid token"))?;
    serde_json::from_slice(&from_base64url(middle.trim_end_matches('='))?).map_err(|_| protocol_error("invalid token"))
}

/// El código de un solo uso con el que se piden los permisos. Comprueba que responde a esta entrada y no a otra.
pub struct Exchange {
    attempt: Attempt,
    subject: String,
    pub form: String,
}

pub fn exchange(attempt: Attempt, callback: &str, now: i64) -> Result<Exchange, ClarityError> {
    if !(0..=LOGIN_SECONDS).contains(&(now - attempt.created)) {
        return Err(login_error("the sign-in expired"));
    }
    let fields = callback_fields(callback).ok_or_else(|| login_error("unexpected answer from Dexcom"))?;
    let field = |name: &str| fields.get(name).ok_or_else(|| login_error("incomplete answer from Dexcom"));
    if *field("state")? != attempt.state {
        return Err(login_error("the answer belongs to another sign-in"));
    }
    if fields.contains_key("error") {
        return Err(login_error("Dexcom did not authorize the sign-in"));
    }
    let id = claims(field("id_token")?)?;
    let subject = id["sub"].as_str().filter(|s| is_uuid(s) && id["nonce"] == attempt.nonce.as_str());
    let subject = subject.ok_or_else(|| login_error("the answer belongs to another sign-in"))?.to_owned();
    let form = form(&[
        ("grant_type", "authorization_code"),
        ("client_id", CLIENT_ID),
        ("client_secret", CLIENT_SECRET),
        ("redirect_uri", REDIRECT),
        ("code", field("code")?),
        ("code_verifier", &attempt.verifier),
    ]);
    Ok(Exchange { attempt, subject, form })
}

fn field<'a>(value: &'a Value, name: &str) -> Result<&'a str, ClarityError> {
    value[name].as_str().filter(|s| !s.is_empty() && !s.contains(char::is_control)).ok_or_else(|| protocol_error("incomplete token answer"))
}

pub fn accept(exchange: Exchange, body: &str, now: i64) -> Result<Account, ClarityError> {
    let answer: Value = serde_json::from_str(body).map_err(|_| protocol_error("invalid token answer"))?;
    let access = field(&answer, "access_token")?;
    let claims = claims(access)?;
    let country = field(&claims, "country_code")?;
    if claims["sub"] != exchange.subject.as_str() || claims["client_id"] != CLIENT_ID || !country_code(country) {
        return Err(protocol_error("the token belongs to another account"));
    }
    Ok(Account {
        id: exchange.subject,
        country: country.to_owned(),
        access_token: access.to_owned(),
        refresh_token: field(&answer, "refresh_token")?.to_owned(),
        expires_at: expiry(&answer, now)?,
        app_instance: uuid(),
        hardware_id: base64url(&random::<16>()),
        device: exchange.attempt.device,
        services: None,
        certificate: None,
        requested: None,
    })
}

fn expiry(answer: &Value, now: i64) -> Result<i64, ClarityError> {
    answer["expires_in"].as_i64().filter(|s| (60..=31 * 86_400).contains(s)).map(|s| now + s).ok_or_else(|| protocol_error("invalid token lifetime"))
}

impl Account {
    pub fn refresh_form(&self) -> String {
        form(&[("grant_type", "refresh_token"), ("client_id", CLIENT_ID), ("refresh_token", &self.refresh_token), ("client_secret", CLIENT_SECRET)])
    }

    pub fn refreshed(&self, body: &str, now: i64) -> Result<Self, ClarityError> {
        let answer: Value = serde_json::from_str(body).map_err(|_| protocol_error("invalid token answer"))?;
        let access = field(&answer, "access_token")?;
        // Un token opaco no dice de quién es; si lo dice, tiene que ser el mismo
        if claims(access).is_ok_and(|c| c.get("sub").is_some_and(|sub| *sub != self.id.as_str())) {
            return Err(protocol_error("the token belongs to another account"));
        }
        let mut next = self.clone();
        next.access_token = access.to_owned();
        next.expires_at = expiry(&answer, now)?;
        if answer.get("refresh_token").is_some() {
            next.refresh_token = field(&answer, "refresh_token")?.to_owned();
        }
        Ok(next)
    }
}

impl Services {
    pub fn parse(body: &[u8]) -> Result<Self, ClarityError> {
        let list: Vec<Value> = serde_json::from_slice(body).map_err(|_| protocol_error("invalid service list"))?;
        let base = |kind: &str| {
            let mut urls = list.iter().filter(|e| e["UrlType"] == kind).filter_map(|e| e["Url"].as_str());
            match (urls.next(), urls.next()) {
                // Solo el servidor y la barra final: el resto de la dirección lo pone Nivela
                (Some(url), None) if is_dexcom(url) && url.matches('/').count() == 3 && url.ends_with('/') => Ok(url.to_owned()),
                _ => Err(protocol_error("unexpected service address")),
            }
        };
        let gateway = base("UDP_API_GATEWAY_BASE")?;
        Ok(Self {
            session: format!("{gateway}security/v1/patient/updateSessionKeys"),
            upload: format!("{gateway}bulkData/v1/patient/postBulkData"),
            certificate: format!("{}Certificate/UserCert", base("CLM_PROXY")?),
        })
    }
}

/// Solo se habla con Dexcom, y solo por HTTPS en su puerto de siempre.
pub fn is_dexcom(url: &str) -> bool {
    let clean = url.len() <= 1024 && url.bytes().all(|b| b.is_ascii_graphic() && !matches!(b, b'@' | b'#' | b'\\'));
    let host = url.strip_prefix("https://").and_then(|rest| rest.split_once('/')).map_or("", |(host, _)| host);
    clean && !host.contains([':', '?']) && (host.ends_with(".dexcom.com") || host.ends_with(".dexcom.eu"))
}
