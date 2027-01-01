// SPDX-License-Identifier: GPL-3.0-or-later
//! La calibración que la persona hizo en su teléfono, para las lecturas que trae un nodo Mesh: el sensor las anuncia
//! sin calibrar. Es la misma cuenta que `app/Common/src/main/cpp/calibrate/` (`calibrateValue` y `calibrateONE`).

use serde::{Deserialize, Serialize};
use std::collections::BTreeMap;

/// Cuánto pierde fuerza una calibración por segundo: a los 5,5 días vale la mitad.
const FADE: f64 = 2.3148148148148148e-6;

/// Más de las que guarda el teléfono por sensor.
const MAX_POINTS: usize = 64;
const MAX_SENSORS: usize = 32;

/// `valor · a + b`, en mg/dL, desde `time_ms`.
#[derive(Clone, Copy, Debug, PartialEq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct Calibration {
    pub time_ms: i64,
    pub a: f64,
    pub b: f64,
}

#[derive(Clone, Debug, PartialEq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct SensorCalibration {
    pub sensor_id: String,
    /// La última calibración vale también para lo anterior a ella
    #[serde(default)]
    pub past: bool,
    pub points: Vec<Calibration>,
}

impl SensorCalibration {
    /// Nada si a esa hora no había ninguna que aplicar.
    fn apply(&self, time_ms: i64, mgdl: f64) -> Option<f64> {
        // El motor del teléfono cuenta en segundos
        let time = time_ms.div_euclid(1000);
        let second = |c: &Calibration| c.time_ms.div_euclid(1000);
        let used = if self.past { self.points.last()? } else { self.points.iter().rev().find(|c| second(c) < time)? };
        let full = mgdl * used.a + used.b;
        let age = time - second(used);
        if age <= 0 {
            return Some(full);
        }
        let weight = 2.0 / (1.0 + (FADE * age as f64).exp());
        Some(weight * full + (1.0 - weight) * mgdl)
    }
}

/// Las de todos los sensores, por nombre.
#[derive(Clone, Debug, Default, PartialEq, Serialize, Deserialize)]
pub struct Calibrations(BTreeMap<String, SensorCalibration>);

impl Calibrations {
    /// Sustituye las de los sensores que vienen; los demás se quedan como están. Cierto si algo cambió.
    pub fn set(&mut self, incoming: Vec<SensorCalibration>) -> Result<bool, &'static str> {
        if incoming.len() > MAX_SENSORS {
            return Err("too many sensors");
        }
        for sensor in &incoming {
            if sensor.sensor_id.trim().is_empty() || sensor.sensor_id.len() > 64 || sensor.points.len() > MAX_POINTS {
                return Err("invalid sensor or too many calibrations");
            }
            if !sensor.points.iter().all(|c| c.time_ms > 0 && (0.1..=10.0).contains(&c.a) && c.b.abs() <= 400.0) {
                return Err("calibration out of range");
            }
        }
        let mut changed = false;
        for mut sensor in incoming {
            sensor.points.sort_by_key(|c| c.time_ms);
            let key = key(&sensor.sensor_id);
            changed |= if sensor.points.is_empty() {
                self.0.remove(&key).is_some()
            } else {
                self.0.insert(key, sensor.clone()).as_ref() != Some(&sensor)
            };
        }
        Ok(changed)
    }

    /// El valor calibrado, en mg/dL; nada si ese sensor no tenía calibración a esa hora.
    pub fn apply(&self, sensor_id: &str, time_ms: i64, mgdl: i32) -> Option<i32> {
        if self.0.is_empty() {
            return None;
        }
        let value = self.0.get(&key(sensor_id))?.apply(time_ms, mgdl.into())?;
        Some(value.round().clamp(18.0, 800.0) as i32)
    }
}

/// El teléfono y los nodos pueden escribir el mismo sensor con mayúsculas distintas.
fn key(sensor_id: &str) -> String {
    sensor_id.trim().to_ascii_lowercase()
}

#[cfg(test)]
mod tests {
    use super::*;

    const START: i64 = 1_766_966_400_000;
    const DAY: i64 = 86_400_000;

    fn sensor(past: bool, points: &[(i64, f64, f64)]) -> SensorCalibration {
        let points = points.iter().map(|&(time_ms, a, b)| Calibration { time_ms, a, b }).collect();
        SensorCalibration { sensor_id: "X22000DEMO1".into(), past, points }
    }

    fn with(sensor: SensorCalibration) -> Calibrations {
        let mut all = Calibrations::default();
        assert_eq!(all.set(vec![sensor]), Ok(true));
        all
    }

    #[test]
    fn fades_towards_the_sensor_value() {
        let all = with(sensor(false, &[(START, 1.2, 10.0)]));
        assert_eq!(all.apply("x22000demo1", START + 1000, 100), Some(130));
        // w = 2 / (1 + e^(2,3148e-6 · 432000)) = 0,5379 a los cinco días
        assert_eq!(all.apply("X22000DEMO1", START + 5 * DAY, 100), Some(116));
        assert_eq!(all.apply("X22000DEMO1", START + 300 * DAY, 100), Some(100));
    }

    #[test]
    fn each_reading_uses_the_calibration_it_had() {
        let points = [(START, 1.0, 20.0), (START + DAY, 1.0, -20.0)];
        let all = with(sensor(false, &points));
        assert_eq!(all.apply("X22000DEMO1", START, 100), None, "el mismo segundo aún no");
        assert_eq!(all.apply("X22000DEMO1", START + 60_000, 100), Some(120));
        assert_eq!(all.apply("X22000DEMO1", START + DAY + 60_000, 100), Some(80));
        let all = with(sensor(true, &points));
        assert_eq!(all.apply("X22000DEMO1", START - DAY, 100), Some(80), "también lo anterior");
    }

    #[test]
    fn only_the_sensors_that_come_change() {
        let mut all = with(sensor(false, &[(START, 1.0, 20.0)]));
        assert_eq!(all.set(vec![sensor(false, &[(START, 1.0, 20.0)])]), Ok(false));
        assert_eq!(all.set(vec![SensorCalibration { sensor_id: "other".into(), ..sensor(false, &[]) }]), Ok(false));
        assert!(all.apply("X22000DEMO1", START + 1000, 100).is_some());
        assert_eq!(all.set(vec![sensor(false, &[])]), Ok(true), "se borró en el teléfono");
        assert_eq!(all, Calibrations::default());
    }

    #[test]
    fn nonsense_is_rejected_whole() {
        let mut all = Calibrations::default();
        for bad in [(START, f64::NAN, 0.0), (START, 0.0, 0.0), (START, 1.0, 900.0), (0, 1.0, 0.0)] {
            assert!(all.set(vec![sensor(false, &[(START, 1.0, 1.0)]), sensor(false, &[bad])]).is_err());
        }
        assert_eq!(all, Calibrations::default());
    }

    #[test]
    fn travels_as_json() {
        let text = r#"[{"sensorId":"X22000DEMO1","points":[{"timeMs":1766966400000,"a":1.1,"b":-3.5}]}]"#;
        let read: Vec<SensorCalibration> = serde_json::from_str(text).unwrap();
        assert_eq!(read, [sensor(false, &[(START, 1.1, -3.5)])]);
    }
}
