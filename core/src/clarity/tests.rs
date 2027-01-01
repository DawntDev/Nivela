//! Un Dexcom de mentira, con claves inventadas, que revisa cada petición como lo haría el de verdad.

use std::collections::VecDeque;
use std::sync::Arc;

use super::codec::{base64, base64url, cbc_decrypt, cbc_encrypt, gunzip, signature, uuid};
use super::*;

const ACCOUNT: &str = "11111111-2222-4333-8444-555555555555";
const ENC: [u8; 32] = [9; 32];
const SIG: [u8; 32] = [8; 32];

#[derive(Clone, Copy, PartialEq, Debug)]
enum Fault {
    Offline,
    /// Guarda el lote, pero la respuesta se pierde.
    LostAnswer,
    Expired,
    Error,
}

#[derive(Default)]
struct Dexcom {
    faults: Mutex<VecDeque<(&'static str, Fault)>>,
    seen: Mutex<Vec<String>>,
    /// Lotes guardados, por número.
    posts: Mutex<Vec<Value>>,
    access: Mutex<u32>,
    nonce: Mutex<String>,
}

fn jwt(claims: Value) -> String {
    format!("{}.{}.x", base64url(b"{}"), base64url(claims.to_string().as_bytes()))
}

impl Dexcom {
    fn token(&self) -> String {
        let n = *locked(&self.access);
        jwt(json!({"sub": ACCOUNT, "client_id": "B7DC62F4-7A40-44B0-A48B-98A95039A48A", "country_code": "MX", "n": n}))
    }

    /// Comprueba firma y contenido y devuelve la cabecera y el mensaje.
    fn unseal(table: &KeyTable, body: &str) -> (Value, Vec<u8>) {
        let token: String = serde_json::from_str(body).expect("el sobre es un texto JSON");
        let parts: Vec<&str> = token.split('.').collect();
        let h: Value = serde_json::from_slice(&from_base64url(parts[0]).unwrap()).unwrap();
        let (enc, salt) = (h["EncKey"]["ID"].as_str().unwrap(), h["SaltId"].as_str().unwrap());
        let signing = if salt == "PRIVATE" { &SIG[..] } else { assert!(salt.starts_with("HSK_")); table.raw(salt) };
        let mac = signature(signing, format!("{}.{}", parts[0], parts[1]).as_bytes());
        assert_eq!(from_base64url(parts[2]).unwrap(), mac);
        let key = if enc == "PRIVATE" { &ENC[..] } else { assert!(enc.starts_with("QEK_")); table.raw(enc) };
        let mut plain = from_base64url(parts[1]).unwrap();
        let iv = from_base64url(h["EncKey"]["IV"].as_str().unwrap()).unwrap().try_into().unwrap();
        cbc_decrypt(key.try_into().unwrap(), iv, &mut plain).unwrap();
        plain.truncate(plain.len() - usize::from(*plain.last().unwrap()));
        (h, from_base64url(std::str::from_utf8(&plain).unwrap()).unwrap())
    }

    fn seal(table: &KeyTable, request: &Value, session: bool, account: Value, iv: [u8; 16], plain: &[u8]) -> String {
        let (enc, salt) = if session { ("Private", "Private") } else { ("REK_0001", "HSK_0002") };
        let (key, signing) = if session { (&ENC[..], &SIG[..]) } else { (table.raw(enc), table.raw(salt)) };
        let h = json!({"AccountId": account, "RequestId": request["RequestId"], "EncKey": {"ID": enc, "IV": base64url(&iv)}, "SaltId": salt, "IsZip": false});
        let mut body = base64url(plain).into_bytes();
        let padding = 16 - body.len() % 16;
        body.resize(body.len() + padding, padding as u8);
        cbc_encrypt(key.try_into().unwrap(), iv, &mut body).unwrap();
        let signed = format!("{}.{}", base64url(h.to_string().as_bytes()), base64url(&body));
        format!("{signed}.{}", base64url(&signature(signing, signed.as_bytes())))
    }

    fn post(&self, url: &str, headers: &[ClarityHeader], body: &str, client: bool) -> ClarityResponse {
        let answer = |status: u16, body: String| ClarityResponse { status, body, location: None };
        let step = url.rsplit('/').next().unwrap().to_owned();
        locked(&self.seen).push(step.clone());
        let fault = {
            let mut faults = locked(&self.faults);
            if faults.front().is_some_and(|f| f.0 == step) { faults.pop_front().map(|f| f.1) } else { None }
        };
        match fault {
            Some(Fault::Offline) => return answer(0, String::new()),
            Some(Fault::Expired) => return answer(401, String::new()),
            Some(Fault::Error) => return answer(503, json!({"message": "try again juan@example.com", "token": "secreto"}).to_string()),
            _ => {}
        }
        if step == "token" {
            if url.contains("global.dexcom.com") {
                return ClarityResponse { status: 307, body: String::new(), location: Some("https://accounts-api.dexcom.com/connect/token".into()) };
            }
            assert!(body.contains("client_secret="));
            *locked(&self.access) += 1;
            return answer(200, json!({"access_token": self.token(), "refresh_token": "r2", "expires_in": 3600}).to_string());
        }
        let value = |name: &str| headers.iter().find(|h| h.name == name).map(|h| h.value.clone()).unwrap();
        assert_eq!(value("Authorization"), format!("Bearer {}", self.token()));
        assert_eq!(value("X-Account-Id"), ACCOUNT);
        let table = KeyTable::parse(&keys::testing::material()).unwrap();
        let (h, plain) = Self::unseal(&table, body);
        assert_eq!(value("X-Trace-Id"), h["RequestId"].as_str().unwrap());
        let message: Value = serde_json::from_slice(&plain).unwrap();
        let fixed = |account: Value, iv, plain: Value| answer(200, Self::seal(&table, &h, false, account, iv, plain.to_string().as_bytes()));
        match step.as_str() {
            "listOfUrls" => {
                assert_eq!(message["CountryCode"], "MX");
                fixed(Value::Null, [1; 16], json!([
                    {"UrlType": "OTHER", "Url": "https://x.example/"},
                    {"UrlType": "UDP_API_GATEWAY_BASE", "Url": "https://mobile.dexcom.com/"},
                    {"UrlType": "CLM_PROXY", "Url": "https://clm.dexcom.com/"},
                ]))
            }
            "UserCert" => {
                assert!(message["UserCsr"].as_str().unwrap().starts_with("-----BEGIN CERTIFICATE REQUEST-----\n"));
                assert!(!client);
                fixed(Value::Null, [2; 16], json!({"Certificate": base64url(b"cert"), "Issuer": base64url(b"issuer")}))
            }
            "updateSessionKeys" => {
                assert!(client);
                assert_eq!(message["ClientOAuthToken"], self.token());
                let iv = [3; 16];
                let wrap = |mut key: [u8; 32]| {
                    cbc_encrypt(table.raw("SessionWrapKey").try_into().unwrap(), iv, &mut key).unwrap();
                    base64url(&key)
                };
                fixed(json!(ACCOUNT), iv, json!({"EncKey": wrap(ENC), "SigKey": wrap(SIG)}))
            }
            "postBulkData" => {
                assert!(client);
                assert_eq!(h["SaltId"], "PRIVATE");
                let sequence = &message["DataPost"]["SequenceID"];
                let mut posts = locked(&self.posts);
                if posts.iter().any(|p| p["DataPost"]["SequenceID"] == *sequence) {
                    return answer(500, json!({"Code": "DuplicatePostSequence", "Message": "x"}).to_string());
                }
                posts.push(message);
                if fault == Some(Fault::LostAnswer) {
                    return answer(0, String::new());
                }
                answer(200, Self::seal(&table, &h, true, json!(ACCOUNT), [4; 16], uuid().as_bytes()))
            }
            other => panic!("petición inesperada: {other}"),
        }
    }

    /// Los registros de un tipo de todos los lotes guardados, con las firmas y los resúmenes revisados.
    fn records(&self, kind: &str) -> Vec<Value> {
        let inner = |text: &Value| -> Value {
            let envelope: Value = serde_json::from_str(text.as_str().unwrap()).unwrap();
            let content = envelope["Content"].as_str().unwrap();
            assert_eq!(envelope["Hmac"], base64(&signature(format!("DxDs{ACCOUNT}").as_bytes(), content.as_bytes())));
            use base64ct::Encoding;
            serde_json::from_slice(&gunzip(&base64ct::Base64::decode_vec(content).unwrap()).unwrap()).unwrap()
        };
        let mut out = Vec::new();
        for post in locked(&self.posts).iter() {
            let post = &post["DataPost"];
            let (content, manifest) = (inner(&post["PublicDataContent"]), inner(&post["PublicDataManifest"]));
            for (entry, summary) in content["Entries"].as_array().unwrap().iter().zip(manifest["Entries"].as_array().unwrap()) {
                let records: Vec<Value> = serde_json::from_str(entry["Records"].as_str().unwrap()).unwrap();
                assert_eq!(summary["Count"], records.len());
                if entry["RecordType"] == kind {
                    out.extend(records);
                }
            }
        }
        out
    }
}

struct Phone(Arc<Dexcom>);

impl ClarityPlatform for Phone {
    fn post(&self, url: String, headers: Vec<ClarityHeader>, body: String, client: Option<ClarityClientCertificate>) -> ClarityResponse {
        self.0.post(&url, &headers, &body, client.is_some())
    }
    fn check(&self, client: ClarityClientCertificate) -> Option<ClarityValidity> {
        (client.certificate == b"cert" && client.issuer == b"issuer").then(|| ClarityValidity { from: 0, until: now() + 90 * 86_400 })
    }
    fn utc_offset(&self, _: i64) -> i32 {
        -6 * 3600
    }
}

struct Folder(PathBuf);

impl Drop for Folder {
    fn drop(&mut self) {
        let _ = fs::remove_dir_all(&self.0);
    }
}

fn folder() -> Folder {
    Folder(std::env::temp_dir().join(format!("clarity-{}", uuid())))
}

fn open_at(folder: &Folder, dexcom: &Arc<Dexcom>) -> Clarity {
    Clarity::new(folder.0.to_str().unwrap().to_owned(), Box::new(Phone(dexcom.clone()))).unwrap()
}

fn login(c: &Clarity, dexcom: &Dexcom) {
    let device = ClarityDevice { manufacturer: "Google".into(), model: "Pixel".into(), os_version: "16".into() };
    let url = c.begin_login("MX".into(), "es-MX".into(), device).unwrap();
    let param = |name: &str| url.split(['?', '&']).find_map(|p| p.strip_prefix(&format!("{name}="))).unwrap().to_owned();
    *locked(&dexcom.nonce) = param("nonce");
    let id = jwt(json!({"sub": ACCOUNT, "nonce": param("nonce")}));
    c.finish_login(format!("dexcomg7://uam_redirect_uri#state={}&code=abc&id_token={id}", param("state"))).unwrap();
}

fn ready(folder: &Folder, dexcom: &Arc<Dexcom>) -> Clarity {
    let c = open_at(folder, dexcom);
    c.import_keys(keys::testing::material()).unwrap();
    login(&c, dexcom);
    c
}

/// Un sensor con una lectura cada 5 minutos hasta hace un momento.
fn sensor(count: i64) -> Vec<ClaritySensor> {
    let end = now() - 60;
    let readings = (0..count).map(|i| ClarityReading { time: end - (count - 1 - i) * 300, mgdl: 100 + (i % 50) as i32 }).collect();
    vec![ClaritySensor { name: "S1".into(), start: end - count * 300 - 3600, length: 864_000, warmup: 1800, readings }]
}

fn event(id: &str, amount: f64) -> ClarityEvent {
    ClarityEvent { id: id.into(), time: now() - 600, kind: ClarityEventKind::Carbs, amount: Some(amount), text: "Pan".into() }
}

fn diary(events: &[ClarityEvent]) -> Option<ClarityDiary> {
    Some(ClarityDiary { events: events.to_vec(), complete: true })
}

fn drain(c: &Clarity, sensors: &[ClaritySensor], diary: Option<ClarityDiary>) -> (u32, u32) {
    let (mut readings, mut events) = (0, 0);
    loop {
        let sent = c.sync(sensors.to_vec(), diary.clone(), 0).unwrap();
        readings += sent.readings;
        events += sent.events;
        if !sent.more {
            return (readings, events);
        }
    }
}

#[test]
fn uploads_everything_once_and_remembers_it_after_a_restart() {
    let (f, dexcom) = (folder(), Arc::new(Dexcom::default()));
    let c = ready(&f, &dexcom);
    let sensors = sensor(600);
    assert_eq!(drain(&c, &sensors, None), (600, 0));
    assert_eq!(locked(&dexcom.posts).len(), 3, "256 por lote");
    assert_eq!(dexcom.records("SensorSessionRecord").len(), 2);
    let sent = dexcom.records("GlucoseRecord");
    assert_eq!(sent.len(), 600);
    assert_eq!((&sent[1]["Value"], &sent[1]["TrendArrow"], &sent[0]["TrendArrow"]), (&json!(101), &json!("Flat"), &json!("None")));
    assert!(sent[0]["GlucoseDisplayTime"].as_str().unwrap().ends_with("-06:00"));
    let status = c.status();
    assert_eq!((status.sent, status.pending, status.signed_in, status.has_keys), (600, 0, true, true));
    drop(c);
    let again = open_at(&f, &dexcom);
    assert_eq!(again.status(), status);
    assert_eq!(drain(&again, &sensors, None), (0, 0));
    // El certificado y los servicios se piden una vez
    let seen = locked(&dexcom.seen);
    assert_eq!(["listOfUrls", "UserCert"].map(|s| seen.iter().filter(|x| *x == s).count()), [1, 1]);
}

#[test]
fn a_lost_answer_neither_loses_nor_repeats_a_batch() {
    let (f, dexcom) = (folder(), Arc::new(Dexcom::default()));
    let c = ready(&f, &dexcom);
    locked(&dexcom.faults).push_back(("postBulkData", Fault::LostAnswer));
    assert_eq!(c.sync(sensor(10), None, 0), Err(ClarityError::Offline));
    assert_eq!((c.status().sent, c.status().pending), (0, 10));
    drop(c);
    let again = open_at(&f, &dexcom);
    assert_eq!(drain(&again, &sensor(10), None).0, 10);
    assert_eq!(dexcom.records("GlucoseRecord").len(), 10);
}

#[test]
fn renews_an_expired_permission_and_reports_other_failures() {
    let (f, dexcom) = (folder(), Arc::new(Dexcom::default()));
    let c = ready(&f, &dexcom);
    locked(&dexcom.faults).extend([("listOfUrls", Fault::Expired), ("updateSessionKeys", Fault::Expired), ("postBulkData", Fault::Error)]);
    let error = c.sync(sensor(3), None, 0).unwrap_err();
    assert_eq!(error, ClarityError::Rejected { status: 503, detail: "try again".into() }, "sin el correo");
    assert_eq!(*locked(&dexcom.access), 3);
    locked(&dexcom.faults).push_back(("updateSessionKeys", Fault::Offline));
    assert_eq!(c.sync(sensor(3), None, 0), Err(ClarityError::Offline));
    assert_eq!(drain(&c, &sensor(3), None).0, 3);
}

#[test]
fn follows_what_changes_in_the_diary() {
    let (f, dexcom) = (folder(), Arc::new(Dexcom::default()));
    let c = ready(&f, &dexcom);
    let statuses = |d: &Dexcom| d.records("UserEventRecord").iter().map(|r| (r["RecordStatus"].as_str().unwrap().to_owned(), r["EventId"].as_str().unwrap().to_owned())).collect::<Vec<_>>();
    let first = event("a", 30.0);
    assert_eq!(drain(&c, &[], diary(&[first.clone()])), (0, 1));
    assert_eq!(drain(&c, &[], diary(&[first.clone()])), (0, 0));
    let more = ClarityEvent { amount: Some(45.0), ..first.clone() };
    assert_eq!(drain(&c, &[], diary(&[more.clone()])), (0, 1));
    assert_eq!(drain(&c, &[], None), (0, 0), "apagar los registros no borra nada");
    assert_eq!(drain(&c, &[], Some(ClarityDiary { events: vec![], complete: false })), (0, 0), "un diario ilegible tampoco");
    assert_eq!(drain(&c, &[], diary(&[])), (0, 1));
    assert_eq!(drain(&c, &[], diary(&[more])), (0, 1));
    let seen = statuses(&dexcom);
    assert_eq!(seen.iter().map(|s| s.0.as_str()).collect::<Vec<_>>(), ["New", "Updated", "Deleted", "New"]);
    assert!(seen[0].1 == seen[1].1 && seen[1].1 == seen[2].1 && seen[2].1 != seen[3].1);
}

#[test]
fn needs_keys_and_an_account() {
    let (f, dexcom) = (folder(), Arc::new(Dexcom::default()));
    let c = open_at(&f, &dexcom);
    assert_eq!(c.sync(vec![], None, 0), Err(ClarityError::MissingKeys));
    assert_eq!(c.import_keys(vec![1, 2, 3]), Err(ClarityError::InvalidKeys));
    c.import_keys(keys::testing::material()).unwrap();
    assert_eq!(c.sync(vec![], None, 0), Err(ClarityError::SignedOut));
    login(&c, &dexcom);
    assert!(c.finish_login("dexcomg7://uam_redirect_uri#state=x".into()).is_err(), "cada entrada sirve una vez");
    c.sign_out().unwrap();
    assert!(!c.status().signed_in);
    drop(c);
    assert!(!open_at(&f, &dexcom).status().signed_in);
}

#[test]
fn rejects_answers_from_another_sign_in() {
    let (f, dexcom) = (folder(), Arc::new(Dexcom::default()));
    let c = open_at(&f, &dexcom);
    let device = || ClarityDevice { manufacturer: "G".into(), model: "P".into(), os_version: "16".into() };
    assert!(c.begin_login("mx".into(), "es".into(), device()).is_err());
    for callback in ["https://evil.example/#state=x", "dexcomg7://uam_redirect_uri#state=otro&code=a&id_token=b.c.d", "dexcomg7://uam_redirect_uri#state", "dexcomg7://uam_redirect_uri#a=%zz"] {
        c.begin_login("MX".into(), "es".into(), device()).unwrap();
        assert!(matches!(c.finish_login(callback.into()), Err(ClarityError::Login { .. })), "{callback}");
    }
}

#[test]
fn talks_only_to_dexcom() {
    for good in ["https://gcs2.dexcom.com/gcs/listOfUrls", "https://a.dexcom.eu/"] {
        assert!(account::is_dexcom(good));
    }
    for bad in ["http://a.dexcom.com/", "https://dexcom.com.evil.example/", "https://evil.example/.dexcom.com/", "https://a@b.dexcom.com/", "https://a.dexcom.com:99/", "https://evil.example?.dexcom.com/", "https://a.dexcom.com"] {
        assert!(!account::is_dexcom(bad), "{bad}");
    }
    assert_eq!(redirect("https://a.dexcom.com/x", "/y?z=1"), "https://a.dexcom.com/y?z=1");
    assert_eq!((path("https://a.dexcom.com/x/y?z"), host("https://a.dexcom.com/x")), ("/x/y", "a.dexcom.com"));
}

/// `golden.json` lo escribió el C++ de Juggluco con las claves inventadas de [`keys::testing`].
#[test]
fn writes_the_same_as_the_original_program() {
    use super::records::*;
    let golden: Value = serde_json::from_str(include_str!("golden.json")).unwrap();
    let table = KeyTable::parse(&keys::testing::material()).unwrap();
    assert_eq!(Provider::new(&table).device_id("AAECAwQFBgcICQoLDA0ODw").unwrap(), golden["deviceId"]);
    let (header, plain) = Dexcom::unseal(&table, golden["sealed"].as_str().unwrap());
    assert_eq!((&header, plain.as_slice()), (&golden["header"], &b"{\"hola\":1}"[..]));
    let provider = Provider::new(&table);
    let ours = Header::new(&provider, &Identity { account: ACCOUNT, app_instance: "x" }, false, now(), -21_600);
    let (ours, _) = Dexcom::unseal(&table, &seal(&provider, &ours, b"{}").unwrap());
    let names = |v: &Value| v.as_object().unwrap().keys().cloned().collect::<Vec<_>>();
    assert_eq!(names(&ours), names(&golden["header"]));

    let installation = "aaaaaaaa-bbbb-4ccc-8ddd-eeeeeeeeeeee";
    let time = 1_798_700_000;
    let sensor = ClaritySensor { name: "S1".into(), start: time - 90_000, length: 864_000, warmup: 1800, readings: vec![] };
    let transmitter = transmitter_id(installation, "S1");
    assert_eq!(transmitter, golden["transmitter"]);
    let offset = |_| -21_600;
    let first = Reading { sensor: &sensor, time, mgdl: 123, rate: Some(1.5) };
    let second = Reading { sensor: &sensor, time: time + 300, mgdl: 45, rate: None };
    let events = [
        (ClarityEventKind::RapidInsulin, 4.55, "Insulina", EventStatus::New),
        (ClarityEventKind::LongInsulin, 12.0, "Basal", EventStatus::Updated),
        (ClarityEventKind::Carbs, 44.6, "Pan", EventStatus::Deleted),
        (ClarityEventKind::Fingerstick, 130.0, "Dedo", EventStatus::New),
    ]
    .map(|(kind, amount, text, status)| {
        let content = event_content(&ClarityEvent { id: "k".into(), time: time - 60, kind, amount: Some(amount), text: text.into() }).unwrap();
        event_record(&content, "99999999-2222-4333-8444-555555555555", status, time + 400, &offset)
    });
    let post = protocol::post(&protocol::Batch {
        account: ACCOUNT,
        installation,
        sequence: 7,
        transmitter: &transmitter,
        groups: &[
            ("SensorSessionRecord", session_records(&first, &transmitter, &offset).to_vec()),
            ("GlucoseRecord", [&first, &second].map(|r| glucose_record(r, &transmitter, &offset)).to_vec()),
            ("UserEventRecord", events.to_vec()),
        ],
    })
    .unwrap();
    let mut post: Value = serde_json::from_str(&post).unwrap();
    let mut expected = golden["post"].clone();
    for name in ["PostHeader", "PrivateDataContent", "PrivateDataManifest", "PublicDataContent", "PublicDataManifest"] {
        use base64ct::Encoding;
        let envelope: Value = serde_json::from_str(post["DataPost"][name].as_str().unwrap()).unwrap();
        let text = envelope["Content"].as_str().unwrap();
        let text = if envelope["IsZip"] == true { gunzip(&base64ct::Base64::decode_vec(text).unwrap()).unwrap() } else { text.as_bytes().to_vec() };
        post["DataPost"][name] = json!({"IsZip": envelope["IsZip"], "Content": serde_json::from_slice::<Value>(&text).unwrap()});
    }
    // Los registros van como texto dentro del texto: se comparan ya leídos, porque el orden de los campos no cuenta
    for side in [&mut post, &mut expected] {
        for entry in side["DataPost"]["PublicDataContent"]["Content"]["Entries"].as_array_mut().unwrap() {
            entry["Records"] = serde_json::from_str(entry["Records"].as_str().unwrap()).unwrap();
        }
    }
    assert_eq!(post, expected);
}
