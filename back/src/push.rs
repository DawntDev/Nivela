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

use nivela_glucose::{Alarm, AlarmLimit, AlarmMemory, AlarmOutput, AlarmRules, ALARM_HISTORY_MS};

use crate::db::Db;
use crate::forecast::person;
use crate::model::GlucoseEntry;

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
    #[serde(rename = "lowOn", default)]
    pub low_on: bool,
    #[serde(rename = "lowLimit", default = "default_low")]
    pub low_limit: i32,
    #[serde(rename = "forecastOn", default)]
    pub forecast_on: bool,
    #[serde(rename = "rateOn", default)]
    pub rate_on: bool,
    /// An [`AlarmMemory`] as JSON; empty until the first check.
    #[serde(rename = "alarmState", default)]
    pub alarm_state: String,
    #[serde(rename = "lastStaleMs", default)]
    pub last_stale_ms: i64,
    #[serde(rename = "createdAt", default)]
    pub created_at: String,
    #[serde(rename = "updatedAt", default)]
    pub updated_at: String,
}

impl PushSubscription {
    pub fn rules(&self) -> AlarmRules {
        let limit = |on, mgdl: i32, min, max| AlarmLimit { on, limit: f64::from(mgdl.clamp(min, max)) };
        AlarmRules {
            very_low: limit(self.very_low_on, self.very_low_limit, 40, 120),
            low: limit(self.low_on, self.low_limit, 45, 125),
            high: limit(self.high_on, self.high_limit, 130, 400),
            very_high: limit(self.very_high_on, self.very_high_limit, 130, 400),
            high_repeat: i64::from(self.high_repeat_minutes),
            forecast: self.forecast_on,
            rate: self.rate_on,
            lost: false,
        }
    }

    pub fn memory(&self) -> AlarmMemory {
        serde_json::from_str(&self.alarm_state).unwrap_or_default()
    }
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
            low_on: s.low_on,
            low_limit: s.low_limit,
            forecast_on: s.forecast_on,
            rate_on: s.rate_on,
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
    #[serde(rename = "lowOn")]
    pub low_on: bool,
    #[serde(rename = "lowLimit")]
    pub low_limit: i32,
    #[serde(rename = "forecastOn")]
    pub forecast_on: bool,
    #[serde(rename = "rateOn")]
    pub rate_on: bool,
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
pub fn default_low() -> i32 {
    70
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

/// The name of each alarm in the API: `very-low`, `forecast`...
pub fn zone_id(alarm: Alarm) -> String {
    serde_json::to_value(alarm).ok().and_then(|v| v.as_str().map(String::from)).unwrap_or_default()
}

/// How the web names each alarm.
pub fn alarm_title(alarm: Alarm) -> &'static str {
    match alarm {
        Alarm::VeryLow => "Glucosa muy baja",
        Alarm::Low => "Glucosa baja",
        Alarm::Forecast => "Baja en camino",
        Alarm::Falling => "Glucosa bajando rápido",
        Alarm::VeryHigh => "Glucosa muy alta",
        Alarm::High => "Glucosa alta",
        Alarm::Rising => "Glucosa subiendo rápido",
        Alarm::Lost => "Sin señal del sensor",
    }
}

/// The ones that cannot wait.
pub fn is_urgent(alarm: Alarm) -> bool {
    matches!(alarm, Alarm::VeryLow | Alarm::Low)
}

/// A reading that would ring it, for the test notification.
pub fn sample(alarm: Alarm, rules: &AlarmRules) -> i32 {
    let mgdl = match alarm {
        Alarm::VeryLow => rules.very_low.limit - 1.0,
        Alarm::Low => rules.low.limit - 1.0,
        Alarm::Forecast => rules.low.limit + 15.0,
        Alarm::High => rules.high.limit + 1.0,
        Alarm::VeryHigh => rules.very_high.limit + 1.0,
        Alarm::Falling | Alarm::Rising | Alarm::Lost => 120.0,
    };
    mgdl as i32
}

pub fn format_mgdl(mgdl: f64, unit: &str) -> String {
    if unit.eq_ignore_ascii_case("mmol/L") {
        format!("{:.1} mmol/L", mgdl / 18.0182)
    } else {
        format!("{mgdl:.0} mg/dL")
    }
}

/// `predicted`: where the glucose is heading in half an hour, in mg/dL.
pub fn build_glucose_payload(entry: &GlucoseEntry, alarm: Alarm, predicted: Option<f64>, sub: &PushSubscription) -> PushPayload {
    let is_mmol = sub.unit.eq_ignore_ascii_case("mmol/L");
    let unit_label = if is_mmol { "mmol/L" } else { "mg/dL" };
    let value = |mgdl: f64| format_mgdl(mgdl, unit_label);
    let trend = trend_label(&entry.direction);
    let delta_str = if is_mmol {
        let d = entry.delta / 18.0182;
        format!("{:+.1} mmol/L", d)
    } else {
        format!("{:+.0} mg/dL", entry.delta)
    };
    let rules = sub.rules();
    let limit = |at: AlarmLimit| format!(" Tu límite es {}", value(at.limit));
    let detail = match alarm {
        Alarm::VeryLow => limit(rules.very_low),
        Alarm::Low => limit(rules.low),
        Alarm::High => limit(rules.high),
        Alarm::VeryHigh => limit(rules.very_high),
        Alarm::Forecast => predicted.map(|p| format!(" En media hora, cerca de {}", value(p))).unwrap_or_default(),
        Alarm::Falling | Alarm::Rising | Alarm::Lost => String::new(),
    };
    let sensor = if entry.sensor_id.is_empty() { String::new() } else { format!(" · {}", entry.sensor_id) };

    PushPayload {
        title: format!("{}: {}", alarm_title(alarm), value(f64::from(entry.sgv))),
        body: format!("{trend} ({delta_str}).{detail}{sensor}."),
        zone: zone_id(alarm),
        tag: "nivela-glucosa".to_string(),
        urgent: is_urgent(alarm),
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
    let readings = person(&db.forecast_readings(now_ms - ALARM_HISTORY_MS).unwrap_or_default());

    for sub in subs {
        if !sub.enabled {
            continue;
        }

        // 1) Glucose alarms, with the same rules as the app and the page
        let mut memory = sub.memory();
        let check = memory.check(&readings, None, &sub.rules(), AlarmOutput::Notification, now_ms);
        let mut told = true;
        if let Some(alarm) = check.fire {
            let payload = build_glucose_payload(&latest, alarm, check.predicted, &sub);
            let ttl = if is_urgent(alarm) || alarm == Alarm::Forecast { 300 } else { 900 };
            match push.send(&sub, &payload, ttl, "high").await {
                Ok(SendOutcome::Delivered) => {
                    info!(zone = payload.zone, endpoint = %sub.endpoint, sgv = latest.sgv, "Web Push alert delivered");
                }
                Ok(SendOutcome::Gone) => {
                    info!(endpoint = %sub.endpoint, "Removing expired Web Push subscription (404/410)");
                    let _ = db.delete_push_subscription(&sub.endpoint);
                    continue;
                }
                Err(e) => {
                    told = false; // the next check tries again
                    warn!(error = %e, endpoint = %sub.endpoint, "Failed to deliver Web Push alert");
                }
            }
        }
        if told && memory != sub.memory() {
            let _ = db.update_push_alarms(&sub.endpoint, &sub.alarm_state, &memory);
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
    fn notifications_say_what_happens_in_the_persons_unit() {
        let sub = PushSubscription {
            endpoint: "https://nivela.example.com/push/abc".into(),
            p256dh: String::new(),
            auth: String::new(),
            label: String::new(),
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
            low_on: true,
            low_limit: 75,
            forecast_on: true,
            rate_on: false,
            alarm_state: String::new(),
            last_stale_ms: 0,
            created_at: String::new(),
            updated_at: String::new(),
        };
        let entry = GlucoseEntry {
            raw_sgv: None,
            id: "e1".into(),
            entry_type: "sgv".into(),
            sgv: 74,
            date: 1_800_000_000_000,
            date_string: String::new(),
            direction: "FortyFiveDown".into(),
            delta: -6.0,
            device: String::new(),
            sensor_id: String::new(),
            sensor_type: String::new(),
            node_id: "direct".into(),
            rssi: None,
            source: "upload".into(),
        };
        let low = build_glucose_payload(&entry, Alarm::Low, Some(51.0), &sub);
        assert_eq!((low.title.as_str(), low.body.as_str()), ("Glucosa baja: 74 mg/dL", "Bajando (-6 mg/dL). Tu límite es 75 mg/dL."));
        assert_eq!((low.zone.as_str(), low.urgent), ("low", true));

        let mmol = PushSubscription { unit: "mmol/L".into(), ..sub };
        let coming = build_glucose_payload(&GlucoseEntry { sgv: 92, ..entry }, Alarm::Forecast, Some(64.0), &mmol);
        assert_eq!((coming.title.as_str(), coming.zone.as_str()), ("Baja en camino: 5.1 mmol/L", "forecast"));
        assert_eq!(coming.body, "Bajando (-0.3 mmol/L). En media hora, cerca de 3.6 mmol/L.");
    }
}
