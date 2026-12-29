use serde::{Deserialize, Serialize};

pub const UUID_SIG_CGM: &str = "0000181f-0000-1000-8000-00805f9b34fb";
pub const UUID_LIBRE2: &str = "0000fde3-0000-1000-8000-00805f9b34fb";
pub const UUID_LIBRE3_DATA: &str = "089810cc-ef89-11e9-81b4-2a2ae2dbcce4";
pub const UUID_LIBRE3_SEC: &str = "0898203a-ef89-11e9-81b4-2a2ae2dbcce4";
pub const UUID_DEXCOM: &str = "0000febc-0000-1000-8000-00805f9b34fb";
pub const UUID_SIBIONICS: &str = "0000ff30-0000-1000-8000-00805f9b34fb";
pub const UUID_CARESENS_AIR: &str = "c4de9a20-5a9d-11e9-8647-d663bd873d93";
pub const UUID_AIDEX_OTA: &str = "1d14d6ee-fd63-4fa1-bfa4-8f47b42119f0";

#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize, uniffi::Enum)]
pub enum SensorFamily {
    Libre2,
    Libre3,
    Dexcom,
    AidexX,
    AccuChek,
    CareSensAir,
    Sibionics,
    GenericCgm,
    Watched,
}

impl SensorFamily {
    pub fn as_str(&self) -> &'static str {
        match self {
            SensorFamily::Libre2 => "libre2",
            SensorFamily::Libre3 => "libre3",
            SensorFamily::Dexcom => "dexcom",
            SensorFamily::AidexX => "aidex-x",
            SensorFamily::AccuChek => "accu-chek",
            SensorFamily::CareSensAir => "caresens-air",
            SensorFamily::Sibionics => "sibionics",
            SensorFamily::GenericCgm => "ble-cgm",
            SensorFamily::Watched => "watched-cgm",
        }
    }
}

#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize, uniffi::Record)]
pub struct ClassifiedSensor {
    pub sensor_id: String,
    pub sensor_type: String,
    pub family: SensorFamily,
    pub mac: String,
    pub name: String,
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

fn canonical_sensor_id(family: &SensorFamily, name: &str, mac: &str) -> String {
    let n = name.trim();
    match family {
        SensorFamily::Libre2 => {
            if let Some(rest) = n.strip_prefix("ABBOTT") {
                if !rest.is_empty() {
                    return rest.to_string();
                }
            }
        }
        SensorFamily::AidexX => {
            if let Some((_, serial)) = n.rsplit_once('-') {
                let s = serial.trim();
                if s.len() >= 6 {
                    return format!("x{s}");
                }
            }
        }
        SensorFamily::CareSensAir => {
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

/// Multi-sensor CGM BLE advertisement classifier exported to Rust, Kotlin, and Swift.
#[uniffi::export]
pub fn classify_ble_sensor(
    mac: String,
    name: String,
    service_uuids: Vec<String>,
    watch_list: Vec<String>,
) -> Option<ClassifiedSensor> {
    let trimmed_name = name.trim();
    let upper_name = trimmed_name.to_ascii_uppercase();
    let upper_mac = mac.trim().to_ascii_uppercase();

    let matched_watch = watch_list.iter().find(|w| {
        let w_raw = w.trim().to_ascii_uppercase();
        if w_raw.is_empty() {
            return false;
        }
        let w_norm = w_raw.trim_start_matches('X');
        upper_mac == w_raw
            || upper_name.contains(&w_raw)
            || (w_norm.len() >= 4 && upper_name.contains(w_norm))
    });

    let family = if has_uuid(&service_uuids, UUID_LIBRE2) || upper_name.starts_with("ABBOTT") {
        SensorFamily::Libre2
    } else if has_uuid(&service_uuids, UUID_LIBRE3_DATA)
        || has_uuid(&service_uuids, UUID_LIBRE3_SEC)
    {
        SensorFamily::Libre3
    } else if has_uuid(&service_uuids, UUID_DEXCOM)
        || upper_name.starts_with("DXCM")
        || upper_name.starts_with("DX0")
        || upper_name.starts_with("DEXCOM")
    {
        SensorFamily::Dexcom
    } else if has_uuid(&service_uuids, UUID_CARESENS_AIR) || upper_name.starts_with("CSAIR ") {
        SensorFamily::CareSensAir
    } else if has_uuid(&service_uuids, UUID_SIBIONICS)
        || upper_name.starts_with("SIBIONICS")
        || upper_name.starts_with("SIB-")
        || upper_name.starts_with("GS1-")
        || upper_name.starts_with("GS2-")
        || upper_name.starts_with("GS3-")
    {
        SensorFamily::Sibionics
    } else if upper_name.starts_with("AC-") {
        SensorFamily::AccuChek
    } else if has_uuid(&service_uuids, UUID_AIDEX_OTA)
        || upper_name.contains("AIDEX")
        || upper_name.contains("LINX")
        || upper_name.starts_with("AIDX")
    {
        SensorFamily::AidexX
    } else if has_uuid(&service_uuids, UUID_SIG_CGM) {
        SensorFamily::GenericCgm
    } else if matched_watch.is_some() {
        SensorFamily::Watched
    } else {
        return None;
    };

    let sensor_id = canonical_sensor_id(&family, trimmed_name, &upper_mac);
    Some(ClassifiedSensor {
        sensor_id,
        sensor_type: family.as_str().to_string(),
        family,
        mac: upper_mac,
        name: trimmed_name.to_string(),
    })
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn classifies_all_supported_cgm_families() {
        let a = classify_ble_sensor(
            "6C:E4:A4:12:1A:5A".into(),
            "AiDEX X-22222PKYVE".into(),
            vec![UUID_SIG_CGM.into()],
            vec![],
        )
        .unwrap();
        assert_eq!(a.family, SensorFamily::AidexX);
        assert_eq!(a.sensor_id, "x22222PKYVE");

        let ac = classify_ble_sensor(
            "AA:BB:CC:DD:EE:FF".into(),
            "AC-123456".into(),
            vec![UUID_SIG_CGM.into()],
            vec![],
        )
        .unwrap();
        assert_eq!(ac.family, SensorFamily::AccuChek);
        assert_eq!(ac.sensor_id, "AC-123456");

        let l2 = classify_ble_sensor(
            "11:22:33:44:55:66".into(),
            "ABBOTT3MH00ABC".into(),
            vec![UUID_LIBRE2.into()],
            vec![],
        )
        .unwrap();
        assert_eq!(l2.family, SensorFamily::Libre2);
        assert_eq!(l2.sensor_id, "3MH00ABC");
    }
}
