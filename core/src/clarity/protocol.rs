//! Sobre firmado y cifrado en el que va todo lo que se habla con Dexcom, y el lote de datos que lleva dentro.

use serde_json::{json, Value};

use super::codec::{base64, base64url, from_base64url, gunzip, gzip, is_uuid, message_time, random, signature, uuid};
use super::keys::{Provider, SOFTWARE_ID};
use super::{protocol_error, ClarityError};

const MAX_RESPONSE: usize = 8 * 1024 * 1024;

pub struct Identity<'a> {
    pub account: &'a str,
    pub app_instance: &'a str,
}

pub struct Header {
    pub request_id: String,
    json: Value,
}

impl Header {
    pub fn new(provider: &Provider, who: &Identity, session: bool, now: i64, offset: i32) -> Self {
        let request_id = uuid();
        let json = json!({
            "AccountId": who.account,
            "AppInstanceId": who.app_instance,
            "EncKey": { "ID": provider.encryption_id(session), "IV": base64url(&random::<16>()) },
            "IsZip": false,
            "Nonce": uuid(),
            "RequestId": request_id,
            "SaltId": provider.signing_id(session),
            "SoftwareId": SOFTWARE_ID,
            "Timestamp": message_time(now, offset),
        });
        Self { request_id, json }
    }
}

fn text<'a>(value: &'a Value, path: &str) -> Result<&'a str, ClarityError> {
    value.pointer(path).and_then(Value::as_str).ok_or_else(|| protocol_error("incomplete message header"))
}

fn iv(header: &Value) -> Result<[u8; 16], ClarityError> {
    from_base64url(text(header, "/EncKey/IV")?)?.try_into().map_err(|_| protocol_error("invalid message IV"))
}

/// `cabecera.contenido.firma`, entre comillas porque el servidor espera un texto JSON.
pub fn seal(provider: &Provider, header: &Header, plain: &[u8]) -> Result<String, ClarityError> {
    let h = &header.json;
    let mut body = base64url(plain).into_bytes();
    let padding = 16 - body.len() % 16;
    body.resize(body.len() + padding, padding as u8);
    provider.encrypt(text(h, "/EncKey/ID")?, iv(h)?, &mut body)?;
    let signed = format!("{}.{}", base64url(h.to_string().as_bytes()), base64url(&body));
    let mac = provider.sign(text(h, "/SaltId")?, signed.as_bytes())?;
    Ok(format!("\"{signed}.{}\"", base64url(&mac)))
}

pub struct Opened {
    pub iv: [u8; 16],
    pub plain: Vec<u8>,
}

/// Comprueba de quién es la respuesta y su firma antes de descifrarla. [anonymous]: las de servicios regionales y las
/// del certificado llegan sin cuenta.
pub fn open(provider: &Provider, body: &str, request_id: &str, account: &str, anonymous: bool) -> Result<Opened, ClarityError> {
    if body.len() > MAX_RESPONSE {
        return Err(protocol_error("response too large"));
    }
    let token = body.trim().trim_matches('"');
    let mut parts = token.split('.');
    let (Some(head), Some(content), Some(mac), None) = (parts.next(), parts.next(), parts.next(), parts.next()) else {
        return Err(protocol_error("the response is not a signed message"));
    };
    let header: Value = serde_json::from_slice(&from_base64url(head)?).map_err(|_| protocol_error("invalid message header"))?;
    let from_account = match &header["AccountId"] {
        Value::Null => anonymous && header.get("AccountId").is_some(),
        id => id == account,
    };
    if header["RequestId"] != request_id || !from_account {
        return Err(protocol_error("the response belongs to another request"));
    }
    if !provider.verify(text(&header, "/SaltId")?, &token.as_bytes()[..head.len() + 1 + content.len()], &from_base64url(mac)?)? {
        return Err(protocol_error("the response signature does not match"));
    }
    let iv = iv(&header)?;
    let mut padded = from_base64url(content)?;
    provider.decrypt(text(&header, "/EncKey/ID")?, iv, &mut padded)?;
    let count = padded.last().copied().unwrap_or(0);
    if !(1..=16).contains(&count) || padded[padded.len() - usize::from(count)..].iter().any(|b| *b != count) {
        return Err(protocol_error("invalid response padding"));
    }
    padded.truncate(padded.len() - usize::from(count));
    let encoded = std::str::from_utf8(&padded).map_err(|_| protocol_error("invalid response content"))?;
    let plain = from_base64url(encoded)?;
    Ok(Opened { iv, plain: if header["IsZip"] == true { gunzip(&plain)? } else { plain } })
}

fn wrap(account: &str, value: &Value, compressed: bool) -> String {
    let mut content = value.to_string();
    if compressed {
        content = base64(&gzip(content.as_bytes()));
    }
    let mac = signature(format!("DxDs{account}").as_bytes(), content.as_bytes());
    json!({ "Content": content, "Hmac": base64(&mac), "IsZip": compressed }).to_string()
}

/// Los resúmenes llevan siete decimales donde los registros llevan tres.
fn precise(date: &str) -> String {
    match date.find('.') {
        Some(dot) if date.len() >= dot + 4 => format!("{}0000{}", &date[..dot + 4], &date[dot + 4..]),
        _ => date.to_owned(),
    }
}

pub struct Batch<'a> {
    pub account: &'a str,
    pub installation: &'a str,
    pub sequence: i32,
    /// El de la última lectura; vacío si solo van registros.
    pub transmitter: &'a str,
    /// En el orden de la app de Dexcom: sensores, lecturas y registros.
    pub groups: &'a [(&'static str, Vec<Value>)],
}

pub fn post(b: &Batch) -> Result<String, ClarityError> {
    if !is_uuid(b.account) || !is_uuid(b.installation) {
        return Err(protocol_error("invalid account"));
    }
    let (mut entries, mut manifests, mut counts) = (vec![], vec![], vec![]);
    for (kind, records) in b.groups {
        let field = |r: &Value, name: &str| r[name].as_str().unwrap_or_default().to_owned();
        let when = |r: &&Value| field(r, "RecordedSystemTime");
        // Como en la app de Dexcom: de los que empatan, el primero abre y el último cierra
        let (Some(first), Some(last)) = (records.iter().min_by_key(when), records.iter().max_by_key(when)) else { continue };
        let mut manifest = json!({
            "Count": records.len(),
            "FirstDateTime": precise(&field(first, "RecordedDisplayTime")),
            "LastDateTime": precise(&field(last, "RecordedDisplayTime")),
            "RecordType": kind,
        });
        if matches!(*kind, "GlucoseRecord" | "SensorSessionRecord") {
            let key = |r: &Value| json!(format!("{}|{}", field(r, "TransmitterId"), r["TransmitterTime"]));
            manifest["FirstKey"] = key(first);
            manifest["LastKey"] = key(last);
        }
        manifests.push(manifest);
        entries.push(json!({ "RecordType": kind, "Records": Value::from(records.as_slice()).to_string() }));
        counts.push(json!({ "count": records.len(), "recordType": kind }));
    }
    let header = json!({
        "InstallationId": b.installation,
        "PatientId": b.account,
        "RecordVersion": "1.1",
        "SequenceNumber": b.sequence,
        "SourceStream": "Phone18",
        "TransmitterNumber": b.transmitter,
        "TransmitterSW": "",
        "TransmitterVersion": "",
    });
    let list = |entries: Vec<Value>| wrap(b.account, &json!({ "Entries": entries }), true);
    Ok(json!({ "DataPost": {
        "AccountID": b.account,
        "PostHeader": wrap(b.account, &header, false),
        "PrivateDataContent": list(vec![]),
        "PrivateDataManifest": list(vec![]),
        "PublicDataContent": list(entries),
        "PublicDataManifest": list(manifests),
        "RecordCount": counts,
        "Route": "NORMAL",
        "SequenceID": b.sequence,
        "Version": 0,
    }})
    .to_string())
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::clarity::keys::{testing, KeyTable};

    const ACCOUNT: &str = "11111111-2222-4333-8444-555555555555";

    /// Una respuesta como las de Dexcom: cifrada con una clave REK y firmada con una HSK.
    fn reply(table: &KeyTable, request: &str, account: Value, zip: bool) -> String {
        let plain = if zip { gzip(b"hola") } else { b"hola".to_vec() };
        let header = json!({"AccountId": account, "RequestId": request, "EncKey": {"ID": "REK_0003", "IV": base64url(&[7; 16])}, "SaltId": "HSK_0004", "IsZip": zip});
        let mut body = base64url(&plain).into_bytes();
        let padding = 16 - body.len() % 16;
        body.resize(body.len() + padding, padding as u8);
        crate::clarity::codec::cbc_encrypt(table.raw("REK_0003").try_into().unwrap(), [7; 16], &mut body).unwrap();
        let signed = format!("{}.{}", base64url(header.to_string().as_bytes()), base64url(&body));
        format!("{signed}.{}", base64url(&signature(table.raw("HSK_0004"), signed.as_bytes())))
    }

    #[test]
    fn opens_only_answers_to_its_own_request() {
        let table = KeyTable::parse(&testing::material()).unwrap();
        let p = Provider::new(&table);
        for zip in [false, true] {
            let good = reply(&table, "r1", json!(ACCOUNT), zip);
            assert_eq!(open(&p, &good, "r1", ACCOUNT, false).unwrap().plain, b"hola");
            assert_eq!(open(&p, &format!(" \"{good}\"\n"), "r1", ACCOUNT, false).unwrap().plain, b"hola");
            assert!(open(&p, &good, "r2", ACCOUNT, false).is_err(), "otra petición");
            assert!(open(&p, &good, "r1", "otra", false).is_err(), "otra cuenta");
            let mut forged = good.clone().into_bytes();
            let middle = good.find('.').unwrap() + 3;
            forged[middle] = if forged[middle] == b'A' { b'B' } else { b'A' };
            assert!(open(&p, std::str::from_utf8(&forged).unwrap(), "r1", ACCOUNT, false).is_err(), "contenido cambiado");
        }
        let anonymous = reply(&table, "r1", Value::Null, false);
        assert!(open(&p, &anonymous, "r1", ACCOUNT, false).is_err());
        assert!(open(&p, &anonymous, "r1", ACCOUNT, true).is_ok());
        for bad in ["", "a.b", "a.b.c.d", "<html>", "\""] {
            assert!(open(&p, bad, "r1", ACCOUNT, true).is_err());
        }
    }
}
