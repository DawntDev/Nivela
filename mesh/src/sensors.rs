use std::collections::HashMap;

use serde::{Deserialize, Serialize};

/// Known Bluetooth SIG / vendor service UUIDs extracted from Juggluco multi-sensor drivers.
pub const UUID_SIG_CGM: &str = "0000181f-0000-1000-8000-00805f9b34fb";
pub const UUID_LIBRE2: &str = "0000fde3-0000-1000-8000-00805f9b34fb";
pub const UUID_LIBRE3_DATA: &str = "089810cc-ef89-11e9-81b4-2a2ae2dbcce4";
pub const UUID_LIBRE3_SEC: &str = "0898203a-ef89-11e9-81b4-2a2ae2dbcce4";
pub const UUID_DEXCOM: &str = "0000febc-0000-1000-8000-00805f9b34fb";
pub const UUID_SIBIONICS: &str = "0000ff30-0000-1000-8000-00805f9b34fb";
pub const UUID_CARESENS_AIR: &str = "c4de9a20-5a9d-11e9-8647-d663bd873d93";
pub const UUID_AIDEX_OTA: &str = "1d14d6ee-fd63-4fa1-bfa4-8f47b42119f0";
pub const UUID_ANYTIME_PRIMARY: &str = "00001000-1212-efde-1523-785feabcd123";
pub const UUID_MEDTRUM_CGMS: &str = "669a9002-0008-968f-e311-6050405558b3";
pub const UUID_OTTAI_AUTH: &str = "e06e1d43-1319-4ebf-94b0-5b0e5313b1f4";
pub const UUID_MQ_NUS: &str = "6e400001-b5a3-f393-e0a9-e50e24dcca9e";

#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
pub enum CgmFamily {
    Libre2,
    Libre3,
    Dexcom,
    AidexX,
    AccuChek,
    CareSensAir,
    Sibionics,
    ICan,
    Anytime,
    Medtrum,
    Ottai,
    GlutecMq,
    GenericCgm,
    Watched,
}

impl CgmFamily {
    pub fn as_str(&self) -> &'static str {
        match self {
            CgmFamily::Libre2 => "libre2",
            CgmFamily::Libre3 => "libre3",
            CgmFamily::Dexcom => "dexcom",
            CgmFamily::AidexX => "aidex-x",
            CgmFamily::AccuChek => "accu-chek",
            CgmFamily::CareSensAir => "caresens-air",
            CgmFamily::Sibionics => "sibionics",
            CgmFamily::ICan => "ican",
            CgmFamily::Anytime => "anytime",
            CgmFamily::Medtrum => "medtrum",
            CgmFamily::Ottai => "ottai",
            CgmFamily::GlutecMq => "glutec-mq",
            CgmFamily::GenericCgm => "ble-cgm",
            CgmFamily::Watched => "watched-cgm",
        }
    }
}

/// Raw passive BLE advertisement snapshot from BlueZ, WinRT, or CoreBluetooth.
#[derive(Debug, Clone)]
pub struct BleAdvertisement {
    pub mac: String,
    pub name: String,
    pub rssi: i32,
    pub service_uuids: Vec<String>,
    pub manufacturer_data: HashMap<u16, Vec<u8>>,
    pub connected: bool,
    pub seen_at_ms: i64,
}

/// Classified CGM sensor sighting ready to be reported to the Mesh Coordinator.
#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct MatchedSensor {
    #[serde(rename = "sensorId")]
    pub sensor_id: String,
    #[serde(rename = "sensorType")]
    pub sensor_type: String,
    pub mac: String,
    pub name: String,
    pub rssi: i32,
    pub connected: bool,
    #[serde(rename = "seenAtMs")]
    pub seen_at_ms: i64,
}

fn has_uuid(uuids: &[String], target: &str) -> bool {
    let short = target
        .strip_prefix("0000")
        .and_then(|s| s.strip_suffix("-0000-1000-8000-00805f9b34fb"));
    uuids.iter().any(|u| {
        let lower = u.trim().to_ascii_lowercase();
        lower == target || short.map(|s| lower == s).unwrap_or(false)
    })
}

fn normalize_watch_token(raw: &str) -> String {
    raw.trim()
        .trim_start_matches('x')
        .trim_start_matches('X')
        .to_ascii_uppercase()
}

fn canonical_sensor_id(family: &CgmFamily, name: &str, mac: &str) -> String {
    let n = name.trim();
    match family {
        CgmFamily::Libre2 => {
            if let Some(rest) = n.strip_prefix("ABBOTT") {
                if !rest.is_empty() {
                    return rest.to_string();
                }
            }
        }
        CgmFamily::AidexX => {
            // Normalize "AiDEX X-22000DEMO1" / "LinX-22000DEMO1" -> "x22000DEMO1" (matching Juggluco)
            if let Some((_, serial)) = n.rsplit_once('-') {
                let s = serial.trim();
                if s.len() >= 6 {
                    return format!("x{s}");
                }
            }
        }
        CgmFamily::CareSensAir => {
            if let Some(rest) = n.strip_prefix("CSAir ") {
                if !rest.is_empty() {
                    return format!("CSAir-{}", rest.trim());
                }
            }
        }
        _ => {}
    }

    if !n.is_empty() && !n.eq_ignore_ascii_case(mac) {
        n.to_string()
    } else {
        mac.to_ascii_uppercase()
    }
}

/// Classify a passive BLE advertisement across all Juggluco-supported CGM families + explicit watch list.
pub fn classify_advertisement(
    ad: &BleAdvertisement,
    watch_list: &[String],
) -> Option<MatchedSensor> {
    let name = ad.name.trim();
    let upper_name = name.to_ascii_uppercase();
    let upper_mac = ad.mac.trim().to_ascii_uppercase();

    // 1) Explicit user watch list (serial, suffix, or MAC)
    let matched_watch = watch_list.iter().find(|w| {
        let w_raw = w.trim().to_ascii_uppercase();
        if w_raw.is_empty() {
            return false;
        }
        let w_norm = normalize_watch_token(w);
        upper_mac == w_raw
            || upper_name.contains(&w_raw)
            || (!w_norm.is_empty() && w_norm.len() >= 4 && upper_name.contains(&w_norm))
    });

    // 2) Detect CGM family by service UUID and/or vendor advertising name
    let family = if has_uuid(&ad.service_uuids, UUID_LIBRE2) || upper_name.starts_with("ABBOTT") {
        Some(CgmFamily::Libre2)
    } else if has_uuid(&ad.service_uuids, UUID_LIBRE3_DATA)
        || has_uuid(&ad.service_uuids, UUID_LIBRE3_SEC)
    {
        Some(CgmFamily::Libre3)
    } else if has_uuid(&ad.service_uuids, UUID_DEXCOM)
        || upper_name.starts_with("DXCM")
        || upper_name.starts_with("DX0")
        || upper_name.starts_with("DEXCOM")
    {
        Some(CgmFamily::Dexcom)
    } else if has_uuid(&ad.service_uuids, UUID_CARESENS_AIR) || upper_name.starts_with("CSAIR ") {
        Some(CgmFamily::CareSensAir)
    } else if has_uuid(&ad.service_uuids, UUID_SIBIONICS)
        || upper_name.starts_with("SIBIONICS")
        || upper_name.starts_with("SIB-")
        || upper_name.starts_with("GS1-")
        || upper_name.starts_with("GS2-")
        || upper_name.starts_with("GS3-")
    {
        Some(CgmFamily::Sibionics)
    } else if upper_name.starts_with("AC-") {
        Some(CgmFamily::AccuChek)
    } else if has_uuid(&ad.service_uuids, UUID_AIDEX_OTA)
        || upper_name.contains("AIDEX")
        || upper_name.contains("LINX")
        || upper_name.starts_with("AIDX")
    {
        Some(CgmFamily::AidexX)
    } else if has_uuid(&ad.service_uuids, UUID_MEDTRUM_CGMS)
        || upper_name == "MT"
        || upper_name.starts_with("MEDTRUM")
    {
        Some(CgmFamily::Medtrum)
    } else if has_uuid(&ad.service_uuids, UUID_ANYTIME_PRIMARY)
        || upper_name.contains("ANYTIME")
        || upper_name.contains("YUWELL")
        || upper_name.starts_with("ANY-")
    {
        Some(CgmFamily::Anytime)
    } else if has_uuid(&ad.service_uuids, UUID_OTTAI_AUTH)
        || upper_name.contains("OTTAI")
        || upper_name.contains("SYAI")
    {
        Some(CgmFamily::Ottai)
    } else if upper_name.contains("ICAN") || upper_name.starts_with("SINO") {
        Some(CgmFamily::ICan)
    } else if upper_name.starts_with("MQ-")
        || upper_name.contains("GLUTEC")
        || (has_uuid(&ad.service_uuids, UUID_MQ_NUS) && upper_name.starts_with("W25"))
    {
        Some(CgmFamily::GlutecMq)
    } else if has_uuid(&ad.service_uuids, UUID_SIG_CGM) {
        Some(CgmFamily::GenericCgm)
    } else if matched_watch.is_some() {
        Some(CgmFamily::Watched)
    } else {
        None
    }?;

    let sensor_id = if let Some(w) = matched_watch {
        // If user watched "x22000DEMO1" and device advertises MAC/name, keep canonical Juggluco ID
        let canonical = canonical_sensor_id(&family, name, &upper_mac);
        if canonical == upper_mac && !w.contains(':') {
            w.trim().to_string()
        } else {
            canonical
        }
    } else {
        canonical_sensor_id(&family, name, &upper_mac)
    };

    Some(MatchedSensor {
        sensor_id,
        sensor_type: family.as_str().to_string(),
        mac: upper_mac,
        name: name.to_string(),
        rssi: ad.rssi,
        connected: ad.connected,
        seen_at_ms: ad.seen_at_ms,
    })
}

#[cfg(test)]
mod tests {
    use super::*;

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
}
