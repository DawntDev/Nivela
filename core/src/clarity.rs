//! Sube a Dexcom Clarity lo que ya está en Nivela, para que una clínica que trabaja con Clarity lo vea.
//!
//! Es el mismo protocolo que usa la app G7 de Dexcom, portado del C++ de Juggluco (GPL-3.0-or-later). No es una API
//! pública: Dexcom puede cambiarla. Las claves de esa app no vienen aquí, las pone cada persona ([`keys`]).
//!
//! El teléfono solo hace dos cosas por fuera ([`ClarityPlatform`]): abrir las conexiones y revisar certificados.

use std::fs;
use std::path::PathBuf;
use std::sync::{Mutex, MutexGuard, PoisonError};
use std::time::{SystemTime, UNIX_EPOCH};

use serde::{Deserialize, Serialize};
use serde_json::{json, Value};

mod account;
mod certificate;
mod codec;
mod keys;
mod outbox;
mod protocol;
mod records;

use account::{Account, Attempt, Certificate, CertificateRequest, Services, TOKEN_URL};
use codec::from_base64url;
use keys::{KeyTable, Provider, SOFTWARE_ID};
use outbox::{read_json, write_json, write_private, Diary, Outbox};
use protocol::{open, seal, Header, Identity, Opened};

const DISCOVERY_URL: &str = "https://gcs2.dexcom.com/gcs/listOfUrls";
const APP_NAME: &str = "com.dexcom.g7";
const APP_NUMBER: &str = "SW12299";
/// Con menos vida que esto, se pide otro certificado.
const CERTIFICATE_MARGIN: i64 = 86_400;
const MAX_REDIRECTS: usize = 3;

#[derive(Debug, Clone, PartialEq, uniffi::Error)]
pub enum ClarityError {
    /// Falta el archivo de claves.
    MissingKeys,
    /// El archivo elegido no es de claves de Clarity, o está incompleto.
    InvalidKeys,
    /// No hay cuenta, o Dexcom ya no acepta sus permisos.
    SignedOut,
    Login { detail: String },
    Offline,
    /// Dexcom respondió con un error.
    Rejected { status: u16, detail: String },
    /// La respuesta no es la que se espera: probablemente Dexcom cambió su servicio.
    Protocol { detail: String },
    Storage { detail: String },
}

impl std::fmt::Display for ClarityError {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        match self {
            Self::MissingKeys => write!(f, "no Clarity keys"),
            Self::InvalidKeys => write!(f, "not a Clarity key file"),
            Self::SignedOut => write!(f, "signed out of Dexcom"),
            Self::Offline => write!(f, "Dexcom could not be reached"),
            Self::Rejected { status, detail } => write!(f, "Dexcom answered {status}: {detail}"),
            Self::Login { detail } | Self::Protocol { detail } | Self::Storage { detail } => f.write_str(detail),
        }
    }
}

impl std::error::Error for ClarityError {}

fn protocol_error(detail: &str) -> ClarityError {
    ClarityError::Protocol { detail: detail.to_owned() }
}

fn login_error(detail: &str) -> ClarityError {
    ClarityError::Login { detail: detail.to_owned() }
}

fn storage_error(error: impl std::fmt::Display) -> ClarityError {
    ClarityError::Storage { detail: error.to_string() }
}

#[derive(Debug, Clone, uniffi::Record)]
pub struct ClarityHeader {
    pub name: String,
    pub value: String,
}

/// Con qué se presenta el teléfono al abrir la conexión. Todo en DER; la clave, en PKCS#8.
#[derive(Debug, Clone, uniffi::Record)]
pub struct ClarityClientCertificate {
    pub certificate: Vec<u8>,
    pub issuer: Vec<u8>,
    pub private_key: Vec<u8>,
}

#[derive(Debug, Clone, uniffi::Record)]
pub struct ClarityResponse {
    /// 0 si no hubo respuesta.
    pub status: u16,
    pub body: String,
    pub location: Option<String>,
}

#[derive(Debug, Clone, uniffi::Record)]
pub struct ClarityValidity {
    pub from: i64,
    pub until: i64,
}

/// Lo que pone el teléfono. Ninguna de estas funciones debe lanzar excepciones.
#[uniffi::export(callback_interface)]
pub trait ClarityPlatform: Send + Sync {
    /// Un solo POST, sin seguir redirecciones.
    fn post(&self, url: String, headers: Vec<ClarityHeader>, body: String, client: Option<ClarityClientCertificate>) -> ClarityResponse;

    /// Vigencia del certificado, o None si no lo firmó [issuer], no va con su clave o no sirve para presentarse.
    fn check(&self, client: ClarityClientCertificate) -> Option<ClarityValidity>;

    /// Diferencia de la hora local con UTC en ese momento, en segundos.
    fn utc_offset(&self, time: i64) -> i32;
}

#[derive(Debug, Clone, Serialize, Deserialize, uniffi::Record)]
pub struct ClarityDevice {
    pub manufacturer: String,
    pub model: String,
    pub os_version: String,
}

/// Horas en segundos UTC, como todas las de este módulo.
#[derive(Debug, Clone, PartialEq, uniffi::Record)]
pub struct ClarityReading {
    pub time: i64,
    pub mgdl: i32,
}

#[derive(Debug, Clone, PartialEq, uniffi::Record)]
pub struct ClaritySensor {
    pub name: String,
    pub start: i64,
    /// Lo que dura y lo que tarda en calentar, en segundos.
    pub length: i64,
    pub warmup: i64,
    pub readings: Vec<ClarityReading>,
}

#[derive(Debug, Clone, Copy, PartialEq, Eq, Serialize, Deserialize, uniffi::Enum)]
pub enum ClarityEventKind {
    RapidInsulin,
    LongInsulin,
    Carbs,
    Fingerstick,
    Note,
}

#[derive(Debug, Clone, uniffi::Record)]
pub struct ClarityEvent {
    pub id: String,
    pub time: i64,
    pub kind: ClarityEventKind,
    /// Unidades, gramos o mg/dL.
    pub amount: Option<f64>,
    pub text: String,
}

#[derive(Debug, Clone, uniffi::Record)]
pub struct ClarityDiary {
    pub events: Vec<ClarityEvent>,
    /// Falso si no se pudo leer entero: entonces lo que falte no se borra de Clarity.
    pub complete: bool,
}

#[derive(Debug, Clone, Default, PartialEq, uniffi::Record)]
pub struct ClarityStatus {
    pub has_keys: bool,
    pub signed_in: bool,
    /// Lecturas que Clarity ya confirmó, y la hora de la última.
    pub sent: u32,
    pub last_reading: Option<i64>,
    /// Lecturas y registros guardados que esperan respuesta.
    pub pending: u32,
    pub last_upload: Option<i64>,
}

#[derive(Debug, Clone, PartialEq, uniffi::Record)]
pub struct ClarityUpload {
    pub readings: u32,
    pub events: u32,
    /// Cierto si se mandó algo: puede quedar más.
    pub more: bool,
}

#[derive(Default)]
struct Session {
    keys: Option<KeyTable>,
    account: Option<Account>,
    outbox: Option<Outbox>,
}

/// Una sola copia por proceso. Todo menos [`Self::status`] puede tardar lo que tarde la red.
#[derive(uniffi::Object)]
pub struct Clarity {
    folder: PathBuf,
    platform: Box<dyn ClarityPlatform>,
    session: Mutex<Session>,
    attempt: Mutex<Option<Attempt>>,
    /// Copia que se puede leer mientras hay una subida en marcha.
    status: Mutex<ClarityStatus>,
}

fn locked<T>(mutex: &Mutex<T>) -> MutexGuard<'_, T> {
    mutex.lock().unwrap_or_else(PoisonError::into_inner)
}

fn now() -> i64 {
    SystemTime::now().duration_since(UNIX_EPOCH).map_or(0, |d| d.as_secs() as i64)
}

#[uniffi::export]
impl Clarity {
    /// [folder] tiene que ser privada de la app y quedar fuera de las copias de seguridad.
    #[uniffi::constructor]
    pub fn new(folder: String, platform: Box<dyn ClarityPlatform>) -> Result<Self, ClarityError> {
        let folder = PathBuf::from(folder);
        fs::create_dir_all(&folder).map_err(storage_error)?;
        let keys = fs::read(folder.join("clarity.mat")).ok().and_then(|file| KeyTable::parse(&file).ok());
        let account: Option<Account> = read_json(&folder.join("account.json"))?;
        let outbox = account.as_ref().map(|a| Outbox::open(&folder, &a.id)).transpose()?;
        let clarity = Self { folder, platform, session: Mutex::default(), attempt: Mutex::default(), status: Mutex::default() };
        let session = Session { keys, account, outbox };
        clarity.publish(&session);
        *locked(&clarity.session) = session;
        Ok(clarity)
    }

    pub fn status(&self) -> ClarityStatus {
        locked(&self.status).clone()
    }

    pub fn import_keys(&self, file: Vec<u8>) -> Result<(), ClarityError> {
        let keys = KeyTable::parse(&file)?;
        let mut session = locked(&self.session);
        write_private(&self.folder.join("clarity.mat"), &file)?;
        session.keys = Some(keys);
        self.publish(&session);
        Ok(())
    }

    pub fn forget_keys(&self) -> Result<(), ClarityError> {
        let mut session = locked(&self.session);
        remove(&self.folder.join("clarity.mat"))?;
        session.keys = None;
        self.publish(&session);
        Ok(())
    }

    /// La dirección de Dexcom donde la persona entra con su cuenta.
    pub fn begin_login(&self, country: String, locale: String, device: ClarityDevice) -> Result<String, ClarityError> {
        let attempt = account::begin(&country, &locale, device, now())?;
        let url = attempt.url.clone();
        *locked(&self.attempt) = Some(attempt);
        Ok(url)
    }

    /// [callback] es la dirección `dexcomg7://` a la que vuelve la página. Sirve una sola vez.
    pub fn finish_login(&self, callback: String) -> Result<(), ClarityError> {
        let attempt = locked(&self.attempt).take().ok_or_else(|| login_error("no sign-in in progress"))?;
        let exchange = account::exchange(attempt, &callback, now())?;
        // La app de Dexcom manda el país vacío la primera vez: el de la cuenta lo dice la respuesta
        let response = self.send(TOKEN_URL, token_headers(""), &exchange.form, None)?;
        if response.status != 200 {
            return Err(rejected(&response));
        }
        let account = account::accept(exchange, &response.body, now())?;
        let mut session = locked(&self.session);
        let outbox = Outbox::open(&self.folder, &account.id)?;
        session.outbox = Some(outbox);
        self.keep(&mut session.account, account)?;
        self.publish(&session);
        Ok(())
    }

    /// Olvida la cuenta. Lo que ya se mandó se recuerda, por si vuelve a entrar.
    pub fn sign_out(&self) -> Result<(), ClarityError> {
        let mut session = locked(&self.session);
        remove(&self.folder.join("account.json"))?;
        session.account = None;
        session.outbox = None;
        self.publish(&session);
        Ok(())
    }

    /// Manda un lote: el que quedó pendiente o el siguiente. Hay que llamarla otra vez mientras `more` sea cierto.
    /// Sin [diary], lo registrado no se toca.
    pub fn sync(&self, sensors: Vec<ClaritySensor>, diary: Option<ClarityDiary>, since: i64) -> Result<ClarityUpload, ClarityError> {
        let mut session = locked(&self.session);
        let result = self.upload(&mut session, &sensors, diary.as_ref(), since);
        self.publish(&session);
        result
    }
}

fn remove(path: &std::path::Path) -> Result<(), ClarityError> {
    match fs::remove_file(path) {
        Err(e) if e.kind() != std::io::ErrorKind::NotFound => Err(storage_error(e)),
        _ => Ok(()),
    }
}

fn header(name: &str, value: &str) -> ClarityHeader {
    ClarityHeader { name: name.to_owned(), value: value.to_owned() }
}

fn token_headers(country: &str) -> Vec<ClarityHeader> {
    vec![header("Content-Type", "application/x-www-form-urlencoded"), header("Accept", "application/json"), header("X-Dexcom-Country", country)]
}

enum Reply {
    Opened(Opened),
    /// Dexcom ya tenía ese lote.
    Duplicate,
}

/// Una petición firmada: a dónde va y qué admite de vuelta.
struct Call<'a> {
    url: &'a str,
    /// Con las claves de este envío, y no con las fijas.
    session: bool,
    anonymous: bool,
    client: Option<&'a Certificate>,
}

impl Clarity {
    fn publish(&self, session: &Session) {
        let p = session.outbox.as_ref().map(Outbox::progress).unwrap_or_default();
        *locked(&self.status) = ClarityStatus {
            has_keys: session.keys.is_some(),
            signed_in: session.account.is_some(),
            sent: p.sent,
            last_reading: p.last_reading,
            pending: p.pending,
            last_upload: p.last_upload,
        };
    }

    /// Guarda la cuenta antes de usarla: un permiso renovado que se pierde obliga a entrar otra vez.
    fn keep(&self, slot: &mut Option<Account>, account: Account) -> Result<(), ClarityError> {
        write_json(&self.folder.join("account.json"), &account)?;
        *slot = Some(account);
        Ok(())
    }

    fn upload(&self, session: &mut Session, sensors: &[ClaritySensor], diary: Option<&ClarityDiary>, since: i64) -> Result<ClarityUpload, ClarityError> {
        let Session { keys, account, outbox } = session;
        let keys = keys.as_ref().ok_or(ClarityError::MissingKeys)?;
        let (Some(current), Some(outbox)) = (account.clone(), outbox.as_mut()) else { return Err(ClarityError::SignedOut) };
        let diary = diary.map(|d| Diary { events: &d.events, complete: d.complete });
        if !outbox.prepare(sensors, diary.as_ref(), since, now(), &|t| self.platform.utc_offset(t))? {
            return Ok(ClarityUpload { readings: 0, events: 0, more: false });
        }
        let mut link = Link { clarity: self, provider: Provider::new(keys), slot: account, account: current };
        link.deliver(outbox.pending().unwrap_or_default())?;
        let (readings, events) = outbox.acknowledge(now())?;
        Ok(ClarityUpload { readings, events, more: true })
    }

    /// Dexcom reparte a cada cuenta a su servidor con 307 y 308. Solo se siguen dentro de Dexcom y a la misma ruta.
    fn send(&self, url: &str, headers: Vec<ClarityHeader>, body: &str, client: Option<&Certificate>) -> Result<ClarityResponse, ClarityError> {
        let client = client.map(|c| ClarityClientCertificate { certificate: c.certificate.clone(), issuer: c.issuer.clone(), private_key: c.private_key.clone() });
        let mut at = url.to_owned();
        for _ in 0..=MAX_REDIRECTS {
            if !account::is_dexcom(&at) {
                return Err(protocol_error("unexpected address"));
            }
            let response = self.platform.post(at.clone(), headers.clone(), body.to_owned(), client.clone());
            match response.status {
                0 => return Err(ClarityError::Offline),
                307 | 308 => {}
                _ => return Ok(response),
            }
            let next = redirect(&at, response.location.as_deref().unwrap_or_default());
            let token = path(url).ends_with("/connect/token") && matches!(path(&next), "/connect/token" | "/identity/connect/token");
            // El certificado solo se enseña al servidor para el que se pidió
            if (path(&next) != path(url) && !token) || (client.is_some() && host(&next) != host(url)) {
                return Err(protocol_error("unexpected redirect"));
            }
            at = next;
        }
        Err(protocol_error("too many redirects"))
    }
}

fn host(url: &str) -> &str {
    url.splitn(4, '/').nth(2).unwrap_or_default()
}

fn path(url: &str) -> &str {
    let rest = url.find("://").map_or(url, |at| &url[at + 3..]);
    let start = rest.find('/').unwrap_or(rest.len());
    rest[start..].split('?').next().unwrap_or_default()
}

fn redirect(from: &str, location: &str) -> String {
    match location {
        l if l.starts_with("//") => format!("https:{l}"),
        l if l.starts_with('/') => format!("https://{}{l}", host(from)),
        l => l.to_owned(),
    }
}

/// El motivo que da Dexcom, sin nada que pueda ser un permiso, un correo o un identificador.
fn rejected(response: &ClarityResponse) -> ClarityError {
    fn reasons(value: &Value, out: &mut Vec<String>) {
        match value {
            Value::Array(list) => list.iter().for_each(|v| reasons(v, out)),
            Value::Object(fields) => {
                for (name, v) in fields {
                    let known = ["code", "subcode", "errorcode", "error", "message", "reason", "title", "detail", "description", "error_description"];
                    match v {
                        Value::String(text) if known.contains(&name.to_lowercase().as_str()) => out.push(text.clone()),
                        Value::Array(_) | Value::Object(_) => reasons(v, out),
                        _ => {}
                    }
                }
            }
            _ => {}
        }
    }
    let mut found = Vec::new();
    if let Ok(body) = serde_json::from_str(&response.body) {
        reasons(&body, &mut found);
    }
    let private = |word: &&str| word.len() < 20 && !word.contains(['@', '=']);
    let detail: String = found.join("; ").split_whitespace().filter(private).collect::<Vec<_>>().join(" ").chars().take(200).collect();
    ClarityError::Rejected { status: response.status, detail }
}

fn is_duplicate(response: &ClarityResponse) -> bool {
    let body: Value = serde_json::from_str(&response.body).unwrap_or_default();
    response.status == 500 && body.as_object().is_some_and(|b| b.iter().any(|(k, v)| k.eq_ignore_ascii_case("code") && v == "DuplicatePostSequence"))
}

/// Un envío: la cuenta, sus claves y dónde se guarda lo que cambie.
struct Link<'a> {
    clarity: &'a Clarity,
    provider: Provider<'a>,
    slot: &'a mut Option<Account>,
    account: Account,
}

impl Link<'_> {
    fn change(&mut self, next: Account) -> Result<(), ClarityError> {
        self.clarity.keep(self.slot, next.clone())?;
        self.account = next;
        Ok(())
    }

    fn refresh(&mut self) -> Result<(), ClarityError> {
        let response = self.clarity.send(TOKEN_URL, token_headers(&self.account.country), &self.account.refresh_form(), None)?;
        match response.status {
            200 => self.change(self.account.refreshed(&response.body, now())?),
            400 | 401 => Err(ClarityError::SignedOut),
            _ => Err(rejected(&response)),
        }
    }

    /// Firma, manda y abre la respuesta. Si el permiso caducó antes de tiempo, lo renueva y prueba una vez más.
    fn call(&mut self, call: &Call, content: &dyn Fn(&Account) -> String) -> Result<Reply, ClarityError> {
        let mut retried = false;
        loop {
            let a = &self.account;
            let who = Identity { account: &a.id, app_instance: &a.app_instance };
            let time = now();
            let head = Header::new(&self.provider, &who, call.session, time, self.clarity.platform.utc_offset(time));
            let sealed = seal(&self.provider, &head, content(a).as_bytes())?;
            let headers = vec![
                header("Content-Type", "application/json"),
                header("Accept", "application/json"),
                header("Authorization", &format!("Bearer {}", a.access_token)),
                header("X-Account-Id", &a.id),
                header("X-Software-Id", SOFTWARE_ID),
                header("X-Trace-Id", &head.request_id),
                header("X-Security-Schema", "SignedMessage"),
            ];
            let response = self.clarity.send(call.url, headers, &sealed, call.client)?;
            match response.status {
                200 => return open(&self.provider, &response.body, &head.request_id, &a.id, call.anonymous).map(Reply::Opened),
                401 if !retried => {
                    self.refresh()?;
                    retried = true;
                }
                _ if call.session && is_duplicate(&response) => return Ok(Reply::Duplicate),
                _ => return Err(rejected(&response)),
            }
        }
    }

    fn ask(&mut self, call: &Call, content: &dyn Fn(&Account) -> String) -> Result<Opened, ClarityError> {
        match self.call(call, content)? {
            Reply::Opened(opened) => Ok(opened),
            Reply::Duplicate => Err(protocol_error("unexpected duplicate")),
        }
    }

    fn services(&mut self) -> Result<Services, ClarityError> {
        if let Some(services) = &self.account.services {
            return Ok(services.clone());
        }
        let opened = self.ask(&Call { url: DISCOVERY_URL, session: false, anonymous: true, client: None }, &|a| {
            json!({ "CountryCode": a.country, "UrlTypes": ["UDP_API_GATEWAY_BASE", "CLM_PROXY"], "SoftwareNumber": APP_NUMBER, "AppVersion": "2.15" }).to_string()
        })?;
        let services = Services::parse(&opened.plain)?;
        self.change(Account { services: Some(services.clone()), ..self.account.clone() })?;
        Ok(services)
    }

    fn lasts(&self, c: &Certificate) -> bool {
        let client = ClarityClientCertificate { certificate: c.certificate.clone(), issuer: c.issuer.clone(), private_key: c.private_key.clone() };
        let time = now();
        self.clarity.platform.check(client).is_some_and(|v| v.from <= time && v.until > time + CERTIFICATE_MARGIN)
    }

    fn certificate(&mut self, url: &str) -> Result<Certificate, ClarityError> {
        if let Some(certificate) = self.account.certificate.clone().filter(|c| self.lasts(c)) {
            return Ok(certificate);
        }
        let request = match self.account.requested.clone() {
            Some(request) => request,
            None => {
                let new = certificate::request()?;
                let request = CertificateRequest { private_key: new.private_key, pem: new.pem };
                self.change(Account { requested: Some(request.clone()), ..self.account.clone() })?;
                request
            }
        };
        let device = self.provider.device_id(&self.account.hardware_id)?;
        let opened = self.ask(&Call { url, session: false, anonymous: true, client: None }, &|a| {
            json!({ "DeviceId": device, "HardwareId": a.hardware_id, "RuntimeInfo": runtime(a), "UserCsr": request.pem }).to_string()
        })?;
        let issued: Value = serde_json::from_slice(&opened.plain).map_err(|_| protocol_error("invalid certificate answer"))?;
        let field = |name: &str| from_base64url(issued[name].as_str().unwrap_or_default());
        let certificate = Certificate { certificate: field("Certificate")?, issuer: field("Issuer")?, private_key: request.private_key };
        if !self.lasts(&certificate) {
            return Err(protocol_error("the issued certificate is not valid"));
        }
        self.change(Account { certificate: Some(certificate.clone()), requested: None, ..self.account.clone() })?;
        Ok(certificate)
    }

    /// Termina bien solo si Dexcom confirma que tiene el lote.
    fn deliver(&mut self, batch: &str) -> Result<(), ClarityError> {
        if self.account.expires_at <= now() + 120 {
            self.refresh()?;
        }
        let services = self.services()?;
        let certificate = self.certificate(&services.certificate)?;
        let client = Some(&certificate);
        let device = self.provider.device_id(&self.account.hardware_id)?;
        let request_id = codec::uuid();
        let opened = self.ask(&Call { url: &services.session, session: false, anonymous: false, client }, &|a| {
            json!({
                "DeviceId": device, "HardwareId": a.hardware_id, "ClientOAuthToken": a.access_token,
                "RuntimeInfo": runtime(a), "SessionRequestId": request_id,
            })
            .to_string()
        })?;
        let keys: Value = serde_json::from_slice(&opened.plain).map_err(|_| protocol_error("invalid session keys"))?;
        let key = |name: &str| from_base64url(keys[name].as_str().unwrap_or_default());
        self.provider.open_session(&key("EncKey")?, &key("SigKey")?, opened.iv)?;
        match self.call(&Call { url: &services.upload, session: true, anonymous: false, client }, &|_| batch.to_owned())? {
            Reply::Opened(answer) if std::str::from_utf8(&answer.plain).is_ok_and(codec::is_uuid) => Ok(()),
            Reply::Opened(_) => Err(protocol_error("Dexcom did not confirm the upload")),
            Reply::Duplicate => Ok(()),
        }
    }
}

fn runtime(a: &Account) -> Value {
    json!({
        "AppName": APP_NAME,
        "AppVersion": "2.15.0",
        "AppNumber": APP_NUMBER,
        "DeviceOsName": "Android",
        "DeviceManufacturer": a.device.manufacturer,
        "DeviceModel": a.device.model,
        "DeviceOsVersion": a.device.os_version,
    })
}

#[cfg(test)]
mod tests;
