use std::time::Duration;

use aes_gcm::aead::Aead;
use aes_gcm::{Aes128Gcm, KeyInit, Nonce};
use base64::engine::general_purpose::{STANDARD, URL_SAFE, URL_SAFE_NO_PAD};
use base64::Engine;
use chrono::Utc;
use hkdf::Hkdf;
use p256::ecdh::diffie_hellman;
use p256::ecdsa::signature::Signer;
use p256::ecdsa::{Signature, SigningKey};
use p256::elliptic_curve::sec1::ToEncodedPoint;
use p256::{PublicKey, SecretKey};
use rand::RngCore;
use reqwest::Client;
use serde::{Deserialize, Serialize};
use serde_json::json;
use sha2::Sha256;
use tokio::sync::broadcast;
use tracing::{info, warn};
use url::Url;

use crate::db::Db;
use crate::model::GlucoseEntry;

const FRESH_MS: i64 = 15 * 60_000;
const HYSTERESIS_MARGIN: i32 = 5;
const REPEAT_VERY_LOW_MS: i64 = 5 * 60_000;
const REPEAT_VERY_HIGH_MS: i64 = 30 * 60_000;
/// The longest the "high" alert may wait before repeating; also covers `minutes` in `push/snooze`.
pub const HIGH_REPEAT_MIN: std::ops::RangeInclusive<i32> = 15..=240;
const REPEAT_STALE_MS: i64 = 30 * 60_000;

/// Stored Web Push subscription + per-device alert rules (matches web/src/lib/alerts.ts).
#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct PushSubscription {
    pub endpoint: String,
    pub p256dh: String,
    pub auth: String,
    #[serde(default)]
    pub label: String,
    #[serde(default = "default_unit")]
    pub unit: String,
    #[serde(default = "default_true")]
    pub enabled: bool,
    #[serde(rename = "veryLowOn", default = "default_true")]
    pub very_low_on: bool,
    #[serde(rename = "veryLowLimit", default = "default_very_low")]
    pub very_low_limit: i32,
    #[serde(rename = "veryHighOn", default = "default_true")]
    pub very_high_on: bool,
    #[serde(rename = "veryHighLimit", default = "default_very_high")]
    pub very_high_limit: i32,
    #[serde(rename = "highOn", default)]
    pub high_on: bool,
    #[serde(rename = "highLimit", default = "default_high")]
    pub high_limit: i32,
    #[serde(rename = "highRepeatMinutes", default = "default_high_repeat")]
    pub high_repeat_minutes: i32,
    #[serde(rename = "staleMinutes", default)]
    pub stale_minutes: i32,
    #[serde(rename = "lastZone", default, skip_serializing_if = "Option::is_none")]
    pub last_zone: Option<String>,
    #[serde(rename = "nextAtMs", default)]
    pub next_at_ms: i64,
    #[serde(rename = "lastStaleMs", default)]
    pub last_stale_ms: i64,
    #[serde(rename = "createdAt", default)]
    pub created_at: String,
    #[serde(rename = "updatedAt", default)]
    pub updated_at: String,
}

impl From<PushSubscription> for PushSubscriptionSummary {
    fn from(s: PushSubscription) -> Self {
        Self {
            endpoint: s.endpoint,
            label: s.label,
            unit: s.unit,
            enabled: s.enabled,
            very_low_on: s.very_low_on,
            very_low_limit: s.very_low_limit,
            very_high_on: s.very_high_on,
            very_high_limit: s.very_high_limit,
            high_on: s.high_on,
            high_limit: s.high_limit,
            high_repeat_minutes: s.high_repeat_minutes,
            stale_minutes: s.stale_minutes,
            last_zone: s.last_zone,
            next_at_ms: s.next_at_ms,
            updated_at: s.updated_at,
        }
    }
}

/// Safe public summary for admin listing (omits crypto key material).
#[derive(Debug, Clone, Serialize)]
pub struct PushSubscriptionSummary {
    pub endpoint: String,
    pub label: String,
    pub unit: String,
    pub enabled: bool,
    #[serde(rename = "veryLowOn")]
    pub very_low_on: bool,
    #[serde(rename = "veryLowLimit")]
    pub very_low_limit: i32,
    #[serde(rename = "veryHighOn")]
    pub very_high_on: bool,
    #[serde(rename = "veryHighLimit")]
    pub very_high_limit: i32,
    #[serde(rename = "highOn")]
    pub high_on: bool,
    #[serde(rename = "highLimit")]
    pub high_limit: i32,
    #[serde(rename = "highRepeatMinutes")]
    pub high_repeat_minutes: i32,
    #[serde(rename = "staleMinutes")]
    pub stale_minutes: i32,
    #[serde(rename = "lastZone", skip_serializing_if = "Option::is_none")]
    pub last_zone: Option<String>,
    #[serde(rename = "nextAtMs")]
    pub next_at_ms: i64,
    #[serde(rename = "updatedAt")]
    pub updated_at: String,
}

fn default_unit() -> String {
    "mg/dL".to_string()
}
fn default_true() -> bool {
    true
}
fn default_very_low() -> i32 {
    60
}
fn default_very_high() -> i32 {
    270
}
pub fn default_high() -> i32 {
    180
}
pub fn default_high_repeat() -> i32 {
    60
}

#[derive(Debug, Clone, Serialize)]
pub struct PushPayload {
    pub title: String,
    pub body: String,
    pub zone: String,
    pub tag: String,
    pub urgent: bool,
    pub url: String,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub sgv: Option<i32>,
    pub unit: String,
    pub timestamp: i64,
}

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum SendOutcome {
    Delivered,
    Gone,
}

#[derive(Clone)]
pub struct PushService {
    signing_key: SigningKey,
    public_key_b64: String,
    subject: String,
    client: Client,
}

impl PushService {
    /// Load VAPID private key from env override or SQLite `server_meta`, generating and
    /// persisting a fresh P-256 keypair automatically on first startup.
    pub fn init(db: &Db, env_private_key: Option<&str>, subject: String) -> Result<Self, String> {
        let secret = if let Some(raw) = env_private_key.filter(|s| !s.trim().is_empty()) {
            let bytes = decode_b64_any(raw.trim())?;
            SecretKey::from_slice(&bytes).map_err(|e| format!("invalid NIVELA_VAPID_PRIVATE_KEY: {e}"))?
        } else if let Some(stored) = db
            .get_meta("vapid_private_key")
            .map_err(|e| format!("read vapid key from sqlite: {e}"))?
        {
            let bytes = decode_b64_any(stored.trim())?;
            SecretKey::from_slice(&bytes).map_err(|e| format!("invalid stored vapid key: {e}"))?
        } else {
            let generated = generate_p256_secret();
            let encoded = URL_SAFE_NO_PAD.encode(generated.to_bytes());
            db.set_meta("vapid_private_key", &encoded)
                .map_err(|e| format!("persist vapid key in sqlite: {e}"))?;
            info!("Generated and persisted new VAPID P-256 keypair in SQLite");
            generated
        };

        let public_uncompressed = secret.public_key().to_encoded_point(false);
        let public_key_b64 = URL_SAFE_NO_PAD.encode(public_uncompressed.as_bytes());
        let signing_key = SigningKey::from(&secret);

        let client = Client::builder()
            .timeout(Duration::from_secs(15))
            .build()
            .map_err(|e| format!("build push http client: {e}"))?;

        Ok(Self {
            signing_key,
            public_key_b64,
            subject,
            client,
        })
    }

    pub fn public_key_b64(&self) -> &str {
        &self.public_key_b64
    }

    pub async fn send(
        &self,
        sub: &PushSubscription,
        payload: &PushPayload,
        ttl_secs: u32,
        urgency: &str,
    ) -> Result<SendOutcome, String> {
        let json_bytes = serde_json::to_vec(payload).map_err(|e| e.to_string())?;
        let encrypted = encrypt_aes128gcm(&sub.p256dh, &sub.auth, &json_bytes)?;
        let auth_header = self.build_vapid_header(&sub.endpoint)?;

        let resp = self
            .client
            .post(&sub.endpoint)
            .header("Authorization", auth_header)
            .header("Content-Encoding", "aes128gcm")
            .header("Content-Type", "application/octet-stream")
            .header("TTL", ttl_secs.to_string())
            .header("Urgency", urgency)
            .header("Topic", &payload.tag)
            .body(encrypted)
            .send()
            .await
            .map_err(|e| format!("push http request failed: {e}"))?;

        let status = resp.status();
        if status.is_success() {
            Ok(SendOutcome::Delivered)
        } else if status.as_u16() == 404 || status.as_u16() == 410 {
            Ok(SendOutcome::Gone)
        } else {
            let body = resp.text().await.unwrap_or_default();
            Err(format!("push endpoint returned HTTP {}: {}", status.as_u16(), body))
        }
    }

    pub fn build_vapid_header(&self, endpoint: &str) -> Result<String, String> {
        let parsed = Url::parse(endpoint).map_err(|e| format!("invalid push endpoint URL: {e}"))?;
        let scheme = parsed.scheme();
        let host = parsed
            .host_str()
            .ok_or_else(|| "push endpoint missing host".to_string())?;
        let aud = match parsed.port() {
            Some(port) => format!("{scheme}://{host}:{port}"),
            None => format!("{scheme}://{host}"),
        };
        let exp = Utc::now().timestamp() + 12 * 3600;

        let header_b64 = URL_SAFE_NO_PAD.encode(r#"{"typ":"JWT","alg":"ES256"}"#);
        let claims_json = json!({
            "aud": aud,
            "exp": exp,
            "sub": self.subject,
        })
        .to_string();
        let claims_b64 = URL_SAFE_NO_PAD.encode(claims_json.as_bytes());
        let signing_input = format!("{header_b64}.{claims_b64}");

        let sig: Signature = self.signing_key.sign(signing_input.as_bytes());
        let sig_b64 = URL_SAFE_NO_PAD.encode(sig.to_bytes());

        Ok(format!("vapid t={signing_input}.{sig_b64}, k={}", self.public_key_b64))
    }
}

/// Pure alert evaluation mirroring `web/src/lib/alerts.ts`.
/// Returns `(next_zone, next_at_ms, zone_to_fire)`.
pub fn evaluate_subscription(
    latest: &GlucoseEntry,
    sub: &PushSubscription,
    now_ms: i64,
) -> (Option<String>, i64, Option<&'static str>) {
    if !sub.enabled || now_ms - latest.date > FRESH_MS {
        return (sub.last_zone.clone(), sub.next_at_ms, None);
    }

    let sgv = latest.sgv;
    let low_lim = sub.very_low_limit.clamp(40, 120);
    let high_lim = sub.very_high_limit.clamp(130, 400);

    // "high" also covers the values above `high_lim` when the very-high alert is off
    let zone: Option<&'static str> = if sgv < low_lim {
        Some("very-low")
    } else if sgv > high_lim && sub.very_high_on {
        Some("very-high")
    } else if sgv > sub.high_limit && sub.high_on {
        Some("high")
    } else {
        None
    };

    let Some(z) = zone else {
        if let Some(prev) = sub.last_zone.as_deref() {
            let settled = match prev {
                "very-low" => sgv >= low_lim + HYSTERESIS_MARGIN,
                "high" => sgv <= sub.high_limit - HYSTERESIS_MARGIN,
                _ => sgv <= high_lim - HYSTERESIS_MARGIN,
            };
            if settled {
                return (None, 0, None);
            }
        }
        return (sub.last_zone.clone(), sub.next_at_ms, None);
    };

    if z == "very-low" && !sub.very_low_on {
        return (sub.last_zone.clone(), sub.next_at_ms, None);
    }

    let high_repeat_ms = i64::from(sub.high_repeat_minutes) * 60_000;
    if z == "high" {
        // Coming down from very high: that alert already told it, so this one only counts its interval
        if sub.last_zone.as_deref() == Some("very-high") {
            return if sgv > high_lim - HYSTERESIS_MARGIN {
                (sub.last_zone.clone(), sub.next_at_ms, None)
            } else {
                (Some("high".into()), now_ms + high_repeat_ms, None)
            };
        }
        // Already on its way down: nothing to add
        if latest.direction.ends_with("Down") {
            let last_zone = sub.last_zone.clone().filter(|prev| prev == "high");
            let next_at_ms = if last_zone.is_some() { sub.next_at_ms } else { 0 };
            return (last_zone, next_at_ms, None);
        }
    }

    // Crossing to the opposite extreme always fires immediately even if snoozed
    if sub.last_zone.as_deref() == Some(z) && now_ms < sub.next_at_ms {
        return (sub.last_zone.clone(), sub.next_at_ms, None);
    }

    let repeat_ms = match z {
        "very-low" => REPEAT_VERY_LOW_MS,
        "high" => high_repeat_ms,
        _ => REPEAT_VERY_HIGH_MS,
    };
    (Some(z.to_string()), now_ms + repeat_ms, Some(z))
}

/// How the web names each zone.
pub fn zone_label(zone: &str) -> &'static str {
    match zone {
        "very-low" => "muy baja",
        "high" => "alta",
        _ => "muy alta",
    }
}

pub fn zone_limit(zone: &str, sub: &PushSubscription) -> i32 {
    match zone {
        "very-low" => sub.very_low_limit,
        "high" => sub.high_limit,
        _ => sub.very_high_limit,
    }
}

pub fn build_glucose_payload(entry: &GlucoseEntry, zone: &str, sub: &PushSubscription) -> PushPayload {
    let is_mmol = sub.unit.eq_ignore_ascii_case("mmol/L");
    let fmt_val = |mgdl: i32| -> String {
        if is_mmol {
            format!("{:.1}", f64::from(mgdl) / 18.0182)
        } else {
            mgdl.to_string()
        }
    };
    let unit_label = if is_mmol { "mmol/L" } else { "mg/dL" };
    let zone_label = zone_label(zone);
    let limit = zone_limit(zone, sub);
    let trend = trend_label(&entry.direction);
    let delta_str = if is_mmol {
        let d = entry.delta / 18.0182;
        format!("{:+.1} mmol/L", d)
    } else {
        format!("{:+.0} mg/dL", entry.delta)
    };
    let sensor = if !entry.sensor_id.is_empty() {
        format!(" · {}", entry.sensor_id)
    } else {
        String::new()
    };

    PushPayload {
        title: format!("Glucosa {zone_label}: {} {unit_label}", fmt_val(entry.sgv)),
        body: format!(
            "{trend} ({delta_str}). Tu límite es {} {unit_label}{sensor}.",
            fmt_val(limit)
        ),
        zone: zone.to_string(),
        tag: "nivela-glucosa".to_string(),
        urgent: zone == "very-low",
        url: "/".to_string(),
        sgv: Some(entry.sgv),
        unit: unit_label.to_string(),
        timestamp: entry.date,
    }
}

pub fn build_stale_payload(latest: &GlucoseEntry, age_min: i64, sub: &PushSubscription) -> PushPayload {
    let unit_label = if sub.unit.eq_ignore_ascii_case("mmol/L") {
        "mmol/L"
    } else {
        "mg/dL"
    };
    let sensor = if !latest.sensor_id.is_empty() {
        format!(" ({})", latest.sensor_id)
    } else {
        String::new()
    };
    PushPayload {
        title: format!("Sin señal del sensor: hace {age_min} min"),
        body: format!("Revisa la conexión Bluetooth o la app en tu teléfono{sensor}."),
        zone: "stale".to_string(),
        tag: "nivela-stale".to_string(),
        urgent: false,
        url: "/".to_string(),
        sgv: Some(latest.sgv),
        unit: unit_label.to_string(),
        timestamp: latest.date,
    }
}

fn trend_label(direction: &str) -> &'static str {
    match direction {
        "DoubleUp" => "Subiendo muy rápido",
        "SingleUp" => "Subiendo rápido",
        "FortyFiveUp" => "Subiendo",
        "Flat" => "Estable",
        "FortyFiveDown" => "Bajando",
        "SingleDown" => "Bajando rápido",
        "DoubleDown" => "Bajando muy rápido",
        _ => "Sin tendencia",
    }
}

/// Background worker: evaluates push rules on every incoming entry event + every 60s
/// for repeat reminders and optional stale-signal alerts.
pub async fn run_push_worker(db: Db, push: PushService, mut rx: broadcast::Receiver<String>) {
    let mut tick = tokio::time::interval(Duration::from_secs(60));
    tick.set_missed_tick_behavior(tokio::time::MissedTickBehavior::Skip);

    loop {
        tokio::select! {
            msg = rx.recv() => {
                match msg {
                    Ok(kind) if kind == "entries" => {
                        evaluate_and_dispatch(&db, &push).await;
                    }
                    Ok(_) => {}
                    Err(broadcast::error::RecvError::Lagged(_)) => {
                        evaluate_and_dispatch(&db, &push).await;
                    }
                    Err(broadcast::error::RecvError::Closed) => break,
                }
            }
            _ = tick.tick() => {
                evaluate_and_dispatch(&db, &push).await;
            }
        }
    }
}

async fn evaluate_and_dispatch(db: &Db, push: &PushService) {
    let subs = match db.list_push_subscriptions() {
        Ok(s) if !s.is_empty() => s,
        _ => return,
    };
    let latest = match db.latest_entry() {
        Ok(Some(e)) => e,
        _ => return,
    };

    let now_ms = Utc::now().timestamp_millis();
    let age_ms = (now_ms - latest.date).max(0);

    for sub in subs {
        if !sub.enabled {
            continue;
        }

        // 1) Glucose extreme alerts (only for fresh readings <= 15 min)
        let (next_zone, next_at_ms, fire_zone) = evaluate_subscription(&latest, &sub, now_ms);
        if let Some(zone) = fire_zone {
            let payload = build_glucose_payload(&latest, zone, &sub);
            let ttl = if zone == "very-low" { 300 } else { 900 };
            match push.send(&sub, &payload, ttl, "high").await {
                Ok(SendOutcome::Delivered) => {
                    info!(zone, endpoint = %sub.endpoint, sgv = latest.sgv, "Web Push alert delivered");
                    let _ = db.update_push_state(&sub.endpoint, next_zone.as_deref(), next_at_ms);
                }
                Ok(SendOutcome::Gone) => {
                    info!(endpoint = %sub.endpoint, "Removing expired Web Push subscription (404/410)");
                    let _ = db.delete_push_subscription(&sub.endpoint);
                    continue;
                }
                Err(e) => {
                    warn!(error = %e, endpoint = %sub.endpoint, "Failed to deliver Web Push alert");
                }
            }
        } else if next_zone != sub.last_zone || next_at_ms != sub.next_at_ms {
            let _ = db.update_push_state(&sub.endpoint, next_zone.as_deref(), next_at_ms);
        }

        // 2) Optional stale-signal alert (when stale_minutes > 0)
        if sub.stale_minutes > 0 {
            let stale_threshold_ms = i64::from(sub.stale_minutes.clamp(10, 240)) * 60_000;
            if age_ms >= stale_threshold_ms && now_ms - sub.last_stale_ms >= REPEAT_STALE_MS {
                let payload = build_stale_payload(&latest, age_ms / 60_000, &sub);
                match push.send(&sub, &payload, 900, "normal").await {
                    Ok(SendOutcome::Delivered) => {
                        info!(endpoint = %sub.endpoint, age_min = age_ms / 60_000, "Web Push stale alert delivered");
                        let _ = db.update_push_stale(&sub.endpoint, now_ms);
                    }
                    Ok(SendOutcome::Gone) => {
                        let _ = db.delete_push_subscription(&sub.endpoint);
                    }
                    Err(e) => {
                        warn!(error = %e, endpoint = %sub.endpoint, "Failed to deliver stale Web Push");
                    }
                }
            } else if age_ms < stale_threshold_ms && sub.last_stale_ms != 0 {
                let _ = db.update_push_stale(&sub.endpoint, 0);
            }
        }
    }
}

fn generate_p256_secret() -> SecretKey {
    let mut buf = [0u8; 32];
    loop {
        rand::rng().fill_bytes(&mut buf);
        if let Ok(sk) = SecretKey::from_slice(&buf) {
            return sk;
        }
    }
}

fn decode_b64_any(input: &str) -> Result<Vec<u8>, String> {
    URL_SAFE_NO_PAD
        .decode(input)
        .or_else(|_| URL_SAFE.decode(input))
        .or_else(|_| STANDARD.decode(input))
        .map_err(|e| format!("invalid base64 key: {e}"))
}

/// RFC 8291 Web Push content encryption (`aes128gcm`, RFC 8188 single record).
pub fn encrypt_aes128gcm(
    ua_public_b64: &str,
    auth_secret_b64: &str,
    plaintext: &[u8],
) -> Result<Vec<u8>, String> {
    let ua_public_bytes = decode_b64_any(ua_public_b64.trim())?;
    let auth_secret = decode_b64_any(auth_secret_b64.trim())?;
    let as_secret = generate_p256_secret();
    let mut salt = [0u8; 16];
    rand::rng().fill_bytes(&mut salt);
    encrypt_aes128gcm_with_params(&ua_public_bytes, &auth_secret, &as_secret, &salt, plaintext, 4096)
}

fn encrypt_aes128gcm_with_params(
    ua_public_bytes: &[u8],
    auth_secret: &[u8],
    as_secret: &SecretKey,
    salt: &[u8; 16],
    plaintext: &[u8],
    record_size: u32,
) -> Result<Vec<u8>, String> {
    if ua_public_bytes.len() != 65 || ua_public_bytes[0] != 0x04 {
        return Err("p256dh must be a 65-byte uncompressed P-256 public key".into());
    }
    if auth_secret.len() != 16 {
        return Err("auth secret must be 16 bytes".into());
    }

    let ua_public = PublicKey::from_sec1_bytes(ua_public_bytes)
        .map_err(|e| format!("invalid subscriber p256dh key: {e}"))?;
    let as_public_point = as_secret.public_key().to_encoded_point(false);
    let as_public_bytes = as_public_point.as_bytes();

    // 1) ECDH shared secret
    let shared = diffie_hellman(as_secret.to_nonzero_scalar(), ua_public.as_affine());
    let ecdh_secret = shared.raw_secret_bytes();

    // 2) RFC 8291 §3.3: IKM = HKDF(salt=auth_secret, IKM=ecdh_secret, info="WebPush: info\0"||ua_pub||as_pub, L=32)
    let mut key_info = Vec::with_capacity(14 + 65 + 65);
    key_info.extend_from_slice(b"WebPush: info\0");
    key_info.extend_from_slice(ua_public_bytes);
    key_info.extend_from_slice(as_public_bytes);

    let prk_key = Hkdf::<Sha256>::new(Some(auth_secret), ecdh_secret.as_slice());
    let mut ikm = [0u8; 32];
    prk_key
        .expand(&key_info, &mut ikm)
        .map_err(|e| format!("hkdf ikm expand failed: {e}"))?;

    // 3) RFC 8291 §3.4: CEK (16 bytes) and NONCE (12 bytes)
    let prk = Hkdf::<Sha256>::new(Some(salt), &ikm);
    let mut cek = [0u8; 16];
    let mut nonce = [0u8; 12];
    prk.expand(b"Content-Encoding: aes128gcm\0", &mut cek)
        .map_err(|e| format!("hkdf cek expand failed: {e}"))?;
    prk.expand(b"Content-Encoding: nonce\0", &mut nonce)
        .map_err(|e| format!("hkdf nonce expand failed: {e}"))?;

    // 4) Single final record: plaintext || 0x02
    let mut padded = Vec::with_capacity(plaintext.len() + 1);
    padded.extend_from_slice(plaintext);
    padded.push(0x02);

    let cipher = Aes128Gcm::new_from_slice(&cek).map_err(|e| format!("aes key init: {e}"))?;
    let ciphertext = cipher
        .encrypt(Nonce::from_slice(&nonce), padded.as_slice())
        .map_err(|e| format!("aes-gcm encrypt failed: {e}"))?;

    // 5) RFC 8188 header: salt(16) || rs(4 BE) || idlen(1) || as_public(65) || ciphertext
    let mut body = Vec::with_capacity(16 + 4 + 1 + 65 + ciphertext.len());
    body.extend_from_slice(salt);
    body.extend_from_slice(&record_size.to_be_bytes());
    body.push(as_public_bytes.len() as u8);
    body.extend_from_slice(as_public_bytes);
    body.extend_from_slice(&ciphertext);

    Ok(body)
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn rfc8291_section5_test_vector_matches_exact_ciphertext() {
        // Official RFC 8291 Section 5 test vector
        let ua_public = decode_b64_any(
            "BCVxsr7N_eNgVRqvHtD0zTZsEc6-VV-JvLexhqUzORcxaOzi6-AYWXvTBHm4bjyPjs7Vd8pZGH6SRpkNtoIAiw4",
        )
        .unwrap();
        let auth_secret = decode_b64_any("BTBZMqHH6r4Tts7J_aSIgg").unwrap();
        let as_private_bytes =
            decode_b64_any("yfWPiYE-n46HLnH0KqZOF1fJJU3MYrct3AELtAQ-oRw").unwrap();
        let as_secret = SecretKey::from_slice(&as_private_bytes).unwrap();
        let salt_vec = decode_b64_any("DGv6ra1nlYgDCS1FRnbzlw").unwrap();
        let salt: [u8; 16] = salt_vec.try_into().unwrap();

        let plaintext = b"When I grow up, I want to be a watermelon";
        let encrypted =
            encrypt_aes128gcm_with_params(&ua_public, &auth_secret, &as_secret, &salt, plaintext, 4096)
                .unwrap();

        let expected = decode_b64_any(
            "DGv6ra1nlYgDCS1FRnbzlwAAEABBBP4z9KsN6nGRTbVYI_c7VJSPQTBtkgcy27mlmlMoZIIgDll6e3vCYLocInmYWAmS6TlzAC8wEqKK6PBru3jl7A_yl95bQpu6cVPTpK4Mqgkf1CXztLVBSt2Ks3oZwbuwXPXLWyouBWLVWGNWQexSgSxsj_Qulcy4a-fN",
        )
        .unwrap();

        assert_eq!(encrypted, expected);
    }

    #[test]
    fn alert_evaluation_respects_hysteresis_and_repeat_window() {
        let now = 1_800_000_000_000_i64;
        let mut sub = PushSubscription {
            endpoint: "https://fcm.googleapis.com/fcm/send/abc".into(),
            p256dh: String::new(),
            auth: String::new(),
            label: "Phone".into(),
            unit: "mg/dL".into(),
            enabled: true,
            very_low_on: true,
            very_low_limit: 60,
            very_high_on: true,
            very_high_limit: 270,
            high_on: false,
            high_limit: 180,
            high_repeat_minutes: 60,
            stale_minutes: 0,
            last_zone: None,
            next_at_ms: 0,
            last_stale_ms: 0,
            created_at: String::new(),
            updated_at: String::new(),
        };
        let mk = |sgv: i32, ts: i64| GlucoseEntry {
            raw_sgv: None,
            id: "e1".into(),
            entry_type: "sgv".into(),
            sgv,
            date: ts,
            date_string: String::new(),
            direction: "SingleDown".into(),
            delta: -6.0,
            device: "x22000DEMO1".into(),
            sensor_id: "x22000DEMO1".into(),
            sensor_type: String::new(),
            node_id: "direct".into(),
            rssi: None,
            source: "upload".into(),
        };

        // 1) Drops below 60 -> fires very-low
        let (z, next, fire) = evaluate_subscription(&mk(56, now), &sub, now);
        assert_eq!(fire, Some("very-low"));
        assert_eq!(z.as_deref(), Some("very-low"));
        sub.last_zone = z;
        sub.next_at_ms = next;

        // 2) 2 min later still 55 -> does not repeat yet
        let (_, _, fire2) = evaluate_subscription(&mk(55, now + 120_000), &sub, now + 120_000);
        assert_eq!(fire2, None);

        // 3) 6 min later still 58 -> repeats
        let (_, _, fire3) = evaluate_subscription(&mk(58, now + 360_000), &sub, now + 360_000);
        assert_eq!(fire3, Some("very-low"));

        // 4) Rises to 62 (within +5 hysteresis) -> stays active, no fire
        let (z4, _, fire4) = evaluate_subscription(&mk(62, now + 400_000), &sub, now + 400_000);
        assert_eq!(fire4, None);
        assert_eq!(z4.as_deref(), Some("very-low"));

        // 5) Rises to 66 (>= 60 + 5) -> clears episode
        let (z5, next5, fire5) = evaluate_subscription(&mk(66, now + 460_000), &sub, now + 460_000);
        assert_eq!(fire5, None);
        assert_eq!(z5, None);
        assert_eq!(next5, 0);

        // 6) Stale backfill reading (20 min old) never fires
        let (_, _, fire_old) = evaluate_subscription(&mk(50, now - 20 * 60_000), &sub, now);
        assert_eq!(fire_old, None);

        // 7) "high": silent while off, then fires on crossing 180 and repeats after its interval
        const MIN: i64 = 60_000;
        let at = |sub: &mut PushSubscription, sgv: i32, direction: &str, ts: i64| {
            let entry = GlucoseEntry { direction: direction.into(), ..mk(sgv, ts) };
            let (zone, next, fire) = evaluate_subscription(&entry, sub, ts);
            sub.last_zone = zone;
            sub.next_at_ms = next;
            fire
        };
        sub.last_zone = None;
        sub.next_at_ms = 0;
        assert_eq!(at(&mut sub, 200, "Flat", now), None);
        sub.high_on = true;
        assert_eq!(at(&mut sub, 180, "Flat", now), None);
        assert_eq!(at(&mut sub, 181, "FortyFiveUp", now), Some("high"));
        assert_eq!(at(&mut sub, 178, "Flat", now + 5 * MIN), None);
        assert_eq!(at(&mut sub, 182, "Flat", now + 10 * MIN), None, "within the margin it is the same episode");
        assert_eq!(at(&mut sub, 210, "Flat", now + 59 * MIN), None);
        assert_eq!(at(&mut sub, 210, "FortyFiveDown", now + 60 * MIN), None, "already coming down");
        assert_eq!(at(&mut sub, 205, "Flat", now + 65 * MIN), Some("high"));

        // 8) Very high does not wait for that interval, and coming back from it is not news
        assert_eq!(at(&mut sub, 271, "SingleUp", now + 70 * MIN), Some("very-high"));
        assert_eq!(at(&mut sub, 268, "Flat", now + 75 * MIN), None);
        assert_eq!(at(&mut sub, 250, "Flat", now + 80 * MIN), None);
        assert_eq!(at(&mut sub, 250, "Flat", now + 139 * MIN), None);
        assert_eq!(at(&mut sub, 250, "Flat", now + 140 * MIN), Some("high"));

        // 9) Back in range it starts over
        assert_eq!(at(&mut sub, 175, "Flat", now + 145 * MIN), None);
        assert_eq!(at(&mut sub, 181, "Flat", now + 150 * MIN), Some("high"));
    }
}
