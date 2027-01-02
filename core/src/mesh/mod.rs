//! Lo que hace un nodo Mesh con lo que oye, igual en Windows, Linux, macOS y Android: reconocer el sensor, leer la glucosa
//! de su anuncio y ponerle hora, guardar la cola y preparar los mensajes al servidor.
//!
//! Cada sistema pone solo la escucha Bluetooth, los permisos, el segundo plano y la petición HTTP. Las computadoras usan
//! estas piezas directamente (`mesh/src`) y Android a través de [`node::MeshNode`] (`mesh/android`).

pub mod aidex;
pub mod delivery;
mod limits;
pub mod node;
pub mod release;
pub mod silence;
pub mod spool;

use std::collections::HashMap;

use serde::{Deserialize, Serialize};
use serde_json::{json, Value};

use crate::drivers::aidex_x::{aidex_diagnose_mfg_payload, aidex_passive_points};
use crate::sensors::{self, classify_ble_sensor};
use aidex::AidexPassiveTracker;
use spool::GlucoseEntry;

/// Código Bluetooth de Nordic, que los AiDEX X / LinX usan en sus anuncios.
pub const AIDEX_MFG_COMPANY_ID: u16 = 0x0059;

/// Un sensor que no se oye desde hace más de esto ya no está cerca.
pub const SIGHTING_TTL_MS: i64 = 120_000;

/// Anuncio BLE tal como lo entrega cada sistema.
#[derive(Debug, Clone, Default)]
pub struct BleAdvertisement {
    pub mac: String,
    pub name: String,
    pub rssi: i32,
    pub service_uuids: Vec<String>,
    pub manufacturer_data: HashMap<u16, Vec<u8>>,
    pub connected: bool,
    pub seen_at_ms: i64,
}

/// Sensor reconocido, con la forma que espera el servidor.
#[derive(Debug, Clone, PartialEq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct MatchedSensor {
    pub sensor_id: String,
    pub sensor_type: String,
    pub mac: String,
    pub name: String,
    pub rssi: i32,
    pub connected: bool,
    pub seen_at_ms: i64,
}

/// Quién es este nodo. Va en todos los mensajes al servidor.
#[derive(Debug, Clone, Default)]
pub struct NodeIdentity {
    pub node_id: String,
    pub name: String,
    pub room: String,
    pub platform: String,
    pub capabilities: String,
    pub version: String,
}

impl NodeIdentity {
    /// Pulso del nodo. Con `entries` es también la entrega de lecturas.
    pub fn message(&self, uptime_secs: i64, sightings: &[MatchedSensor], entries: Option<&[GlucoseEntry]>) -> Value {
        let mut body = json!({
            "nodeId": self.node_id,
            "name": self.name,
            "room": self.room,
            "platform": self.platform,
            "capabilities": self.capabilities,
            "uptimeSecs": uptime_secs,
            "version": self.version,
            "sightings": sightings,
        });
        if let Some(entries) = entries {
            body["entries"] = json!(entries);
        }
        body
    }
}

pub fn classify_advertisement(ad: &BleAdvertisement, watch_list: &[String]) -> Option<MatchedSensor> {
    let found = classify_ble_sensor(ad.mac.clone(), ad.name.clone(), ad.service_uuids.clone(), watch_list.to_vec())?;
    Some(MatchedSensor {
        sensor_id: found.sensor_id,
        sensor_type: found.sensor_type,
        mac: found.mac,
        name: found.name,
        rssi: ad.rssi,
        connected: ad.connected,
        seen_at_ms: ad.seen_at_ms,
    })
}

/// Convierte anuncios en sensores cercanos y lecturas con hora.
#[derive(Debug, Default)]
pub struct AdvertisementReader {
    tracker: AidexPassiveTracker,
}

impl AdvertisementReader {
    pub fn read(
        &mut self,
        ad: &BleAdvertisement,
        watch_list: &[String],
        node: &NodeIdentity,
    ) -> Option<(MatchedSensor, Vec<GlucoseEntry>)> {
        let sensor = classify_advertisement(ad, watch_list)?;
        // Sin nombre no se sabe el serial, y la lectura quedaría guardada como si fuera de otro sensor
        let readable = matches!(sensor.sensor_type.as_str(), "aidex-x" | "watched-cgm")
            && !sensor.sensor_id.eq_ignore_ascii_case(&sensor.mac);
        let entries = match ad.manufacturer_data.get(&AIDEX_MFG_COMPANY_ID) {
            Some(payload) if readable => self.tracker.ingest_payload(
                &sensor.sensor_id,
                payload,
                ad.seen_at_ms,
                sensor.rssi,
                &node.node_id,
                &node.name,
            ),
            _ => Vec::new(),
        };
        Some((sensor, entries))
    }
}

/// Campos de un anuncio crudo: tipo y contenido. Se detiene en el relleno o donde esté cortado.
fn fields(mut data: &[u8]) -> impl Iterator<Item = (u8, &[u8])> {
    std::iter::from_fn(move || {
        let (&len, tail) = data.split_first()?;
        let (field, rest) = tail.split_at_checked(usize::from(len))?;
        let (&kind, content) = field.split_first()?;
        data = rest;
        Some((kind, content))
    })
}

/// Todos los bloques `0x0059` de un anuncio crudo.
fn aidex_blocks(record: &[u8]) -> impl Iterator<Item = &[u8]> {
    fields(record).filter_map(|(kind, content)| match (kind, content) {
        (0xFF, [lo, hi, payload @ ..]) if u16::from_le_bytes([*lo, *hi]) == AIDEX_MFG_COMPANY_ID => Some(payload),
        _ => None,
    })
}

/// El bloque de glucosa de un anuncio crudo. El sensor manda dos con el mismo código, y los sistemas que guardan uno por
/// código se quedan a veces con el corto, que no la trae.
pub fn glucose_block(record: &[u8]) -> Option<&[u8]> {
    aidex_blocks(record).find(|payload| aidex_passive_points(payload).is_some())
}

impl BleAdvertisement {
    /// Lee un anuncio crudo completo, seguido o no de la respuesta al escaneo, como lo da Android.
    pub fn from_record(mac: &str, rssi: i32, record: &[u8], seen_at_ms: i64) -> Self {
        let mut ad = Self { mac: mac.into(), rssi, seen_at_ms, ..Self::default() };
        for (kind, content) in fields(record) {
            match kind {
                0x02 | 0x03 => ad.service_uuids.extend(
                    content.chunks_exact(2).map(|b| format!("0000{:02x}{:02x}-0000-1000-8000-00805f9b34fb", b[1], b[0])),
                ),
                0x04 | 0x05 => ad.service_uuids.extend(
                    content.chunks_exact(4).map(|b| format!("{:08x}-0000-1000-8000-00805f9b34fb", u32::from_le_bytes([b[0], b[1], b[2], b[3]]))),
                ),
                0x06 | 0x07 => ad.service_uuids.extend(content.chunks_exact(16).map(|b| {
                    let h = hex(&b.iter().rev().copied().collect::<Vec<u8>>());
                    format!("{}-{}-{}-{}-{}", &h[..8], &h[8..12], &h[12..16], &h[16..20], &h[20..])
                })),
                // El nombre completo (0x09) manda sobre el abreviado (0x08)
                0x09 => ad.name = String::from_utf8_lossy(content).into_owned(),
                0x08 if ad.name.is_empty() => ad.name = String::from_utf8_lossy(content).into_owned(),
                _ => {}
            }
        }
        if let Some(block) = glucose_block(record).or_else(|| aidex_blocks(record).last()) {
            ad.manufacturer_data.insert(AIDEX_MFG_COMPANY_ID, block.to_vec());
        }
        ad
    }
}

pub fn hex(bytes: &[u8]) -> String {
    bytes.iter().map(|b| format!("{b:02x}")).collect()
}

/// Línea de diagnóstico de un bloque `0x0059`, igual en `nivela capture` y en la app de Android.
pub fn capture_line(mac: &str, name: &str, rssi: i32, payload: &[u8]) -> String {
    let diagnosis = aidex_diagnose_mfg_payload(payload.to_vec());
    format!("{mac} rssi={rssi} name={name} 0x0059({}B)={} [{diagnosis}]", payload.len(), hex(payload))
}

/// Servicios por los que se reconoce un sensor aunque no diga su nombre. Android los usa para escuchar con la pantalla
/// apagada. Falta a propósito el de Glutec: es uno genérico que también anuncian muchos aparatos que no son sensores.
#[uniffi::export]
pub fn mesh_scan_service_uuids() -> Vec<String> {
    [
        sensors::UUID_SIG_CGM,
        sensors::UUID_LIBRE2,
        sensors::UUID_LIBRE3_DATA,
        sensors::UUID_LIBRE3_SEC,
        sensors::UUID_DEXCOM,
        sensors::UUID_SIBIONICS,
        sensors::UUID_CARESENS_AIR,
        sensors::UUID_AIDEX_OTA,
        sensors::UUID_ANYTIME_PRIMARY,
        sensors::UUID_MEDTRUM_CGMS,
        sensors::UUID_OTTAI_AUTH,
    ]
    .map(String::from)
    .to_vec()
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::sensors::*;

    fn mk_ad(mac: &str, name: &str, uuids: &[&str], rssi: i32) -> BleAdvertisement {
        BleAdvertisement {
            mac: mac.into(),
            name: name.into(),
            rssi,
            service_uuids: uuids.iter().map(|s| s.to_string()).collect(),
            manufacturer_data: HashMap::new(),
            connected: false,
            seen_at_ms: 1_798_528_000_000,
        }
    }

    #[test]
    fn recognizes_all_supported_cgm_families() {
        // AiDEX X
        let m = classify_advertisement(
            &mk_ad("AA:11:22:33:44:55", "AiDEX X-22000DEMO1", &[UUID_SIG_CGM], -62),
            &[],
        )
        .unwrap();
        assert_eq!(m.sensor_type, "aidex-x");
        assert_eq!(m.sensor_id, "x22000DEMO1");

        // FreeStyle Libre 2
        let m = classify_advertisement(
            &mk_ad("BB:11:22:33:44:55", "ABBOTT3MH00ABCDEF", &[UUID_LIBRE2], -70),
            &[],
        )
        .unwrap();
        assert_eq!(m.sensor_type, "libre2");
        assert_eq!(m.sensor_id, "3MH00ABCDEF");

        // FreeStyle Libre 3
        let m = classify_advertisement(
            &mk_ad("CC:11:22:33:44:55", "", &[UUID_LIBRE3_DATA], -65),
            &[],
        )
        .unwrap();
        assert_eq!(m.sensor_type, "libre3");

        // Dexcom G7 / ONE+
        let m = classify_advertisement(
            &mk_ad("DD:11:22:33:44:55", "DXCM9A", &[UUID_DEXCOM], -58),
            &[],
        )
        .unwrap();
        assert_eq!(m.sensor_type, "dexcom");
        assert_eq!(m.sensor_id, "DXCM9A");

        // Accu-Chek SmartGuide
        let m = classify_advertisement(
            &mk_ad("EE:11:22:33:44:55", "AC-9876543", &[UUID_SIG_CGM], -66),
            &[],
        )
        .unwrap();
        assert_eq!(m.sensor_type, "accu-chek");
        assert_eq!(m.sensor_id, "AC-9876543");

        // CareSens Air
        let m = classify_advertisement(
            &mk_ad("FF:11:22:33:44:55", "CSAir 2339", &[UUID_CARESENS_AIR], -72),
            &[],
        )
        .unwrap();
        assert_eq!(m.sensor_type, "caresens-air");
        assert_eq!(m.sensor_id, "CSAir-2339");

        // Sibionics GS1/GS2/GS3
        let m = classify_advertisement(
            &mk_ad("11:22:33:44:55:66", "SIB-0042", &[UUID_SIBIONICS], -69),
            &[],
        )
        .unwrap();
        assert_eq!(m.sensor_type, "sibionics");

        // Non-CGM device is ignored
        assert!(classify_advertisement(
            &mk_ad("22:33:44:55:66:77", "Sony WH-1000XM5", &["0000110b-0000-1000-8000-00805f9b34fb"], -50),
            &[],
        )
        .is_none());

        // Custom watch-list matches by serial suffix even without standard name
        let m = classify_advertisement(
            &mk_ad("33:44:55:66:77:88", "CGM_22000DEMO1", &[], -64),
            &["x22000DEMO1".to_string()],
        )
        .unwrap();
        assert_eq!(m.sensor_type, "watched-cgm");
    }

    /// Anuncio y respuesta reales de un AiDEX X (`aidexx/crc.cpp` de Juggluco): el segundo bloque 0x0059 no trae glucosa.
    pub(super) const REAL: [u8; 40] = [
        0x02, 0x01, 0x06, 0x03, 0x02, 0x1F, 0x18, 0x17, 0xFF, 0x59, 0x00, 0x60, 0x54, 0x01, 0x00, 0x1F, 0x5C, 0x80, 0x3E,
        0x54, 0x80, 0x3A, 0x4E, 0x80, 0x36, 0x00, 0x00, 0x7E, 0xAE, 0xDD, 0x01, 0x08, 0xFF, 0x59, 0x00, 0x00, 0xF4, 0x05,
        0x8A, 0x36,
    ];

    #[test]
    fn reads_a_raw_record_with_two_blocks_under_the_same_code() {
        let mut record = REAL.to_vec();
        record.extend([19, 0x09]);
        record.extend(b"AiDEX X-22000DEMO1");
        record.resize(62 + 20, 0);
        let ad = BleAdvertisement::from_record("AA:11:22:33:44:55", -60, &record, 1);
        assert_eq!(ad.name, "AiDEX X-22000DEMO1");
        assert_eq!(ad.service_uuids, [UUID_SIG_CGM]);
        let points = aidex_passive_points(&ad.manufacturer_data[&AIDEX_MFG_COMPANY_ID]).unwrap();
        assert_eq!(points.iter().map(|p| (p.minutes_from_start, p.mgdl)).collect::<Vec<_>>(), [(21600, 92), (21599, 84), (21598, 78)]);
        assert_eq!(classify_advertisement(&ad, &[]).unwrap().sensor_id, "x22000DEMO1");
    }

    #[test]
    fn a_cut_or_altered_record_gives_no_glucose() {
        for cut in 0..31 {
            assert!(glucose_block(&REAL[..cut]).is_none(), "{cut}");
        }
        let mut altered = REAL;
        altered[17] = 0x7F;
        assert!(glucose_block(&altered).is_none());
    }

    #[test]
    fn reads_long_service_ids_and_short_names() {
        let mut record = vec![17, 0x07];
        let id: Vec<u8> = (0..16).map(|i| u8::from_str_radix(&UUID_LIBRE3_DATA.replace('-', "")[i * 2..i * 2 + 2], 16).unwrap()).collect();
        record.extend(id.iter().rev());
        record.extend([3, 0x08, b'M', b'T']);
        let ad = BleAdvertisement::from_record("AA:11:22:33:44:55", -60, &record, 1);
        assert_eq!((ad.service_uuids, ad.name.as_str()), (vec![UUID_LIBRE3_DATA.to_string()], "MT"));
    }

    #[test]
    fn a_watched_sensor_without_a_name_keeps_the_watched_id() {
        let mut ad = mk_ad("AA:11:22:33:44:55", "", &[UUID_SIG_CGM], -60);
        let id = |ad: &BleAdvertisement, watch: &str| classify_advertisement(ad, &[watch.into()]).unwrap().sensor_id;
        assert_eq!(id(&ad, "aa:11:22:33:44:55"), "AA:11:22:33:44:55");
        ad.name = "AiDEX X-22000DEMO1".into();
        assert_eq!(id(&ad, "22000DEMO1"), "x22000DEMO1");
    }
}
