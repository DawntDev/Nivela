// SPDX-License-Identifier: GPL-3.0-or-later
//! Los ajustes que valen a la vez en el teléfono y en su servidor.

use serde::{Deserialize, Serialize};

/// Gana el cambio más reciente, venga de donde venga.
#[derive(Clone, Copy, Debug, Default, PartialEq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct SharedSettings {
    /// Predecir con el historial de la persona
    pub personal_forecast: bool,
    /// Cuándo lo cambió alguien; 0 si nadie lo ha tocado
    #[serde(default)]
    pub changed_ms: i64,
}

/// Lo que llega en una petición. El teléfono dice cuándo lo cambió, por si entonces no había red; la web lo cambia al momento.
#[derive(Clone, Copy, Debug, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct SettingsChange {
    personal_forecast: bool,
    changed_ms: Option<i64>,
}

impl SharedSettings {
    /// Cierto si el valor guardado cambió.
    pub fn receive(&mut self, change: SettingsChange, now_ms: i64) -> bool {
        let before = *self;
        match change.changed_ms {
            Some(changed_ms) => {
                self.merge(Self { personal_forecast: change.personal_forecast, changed_ms }, now_ms);
            }
            None => self.set_personal_forecast(change.personal_forecast, now_ms),
        }
        *self != before
    }

    /// Cierto si `other` cambió el valor guardado. Un reloj adelantado no puede dejar fuera los cambios siguientes.
    fn merge(&mut self, other: Self, now_ms: i64) -> bool {
        let changed_ms = other.changed_ms.min(now_ms);
        if changed_ms <= self.changed_ms {
            return false;
        }
        *self = Self { changed_ms, ..other };
        true
    }

    /// Un cambio hecho aquí y ahora: gana siempre.
    fn set_personal_forecast(&mut self, on: bool, now_ms: i64) {
        *self = Self { personal_forecast: on, changed_ms: now_ms.max(self.changed_ms + 1) };
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    const NOW: i64 = 1_766_966_400_000;

    #[test]
    fn the_latest_change_wins() {
        let mut kept = SharedSettings::default();
        assert!(!kept.merge(SharedSettings::default(), NOW), "nadie lo ha tocado");
        assert!(kept.merge(SharedSettings { personal_forecast: true, changed_ms: NOW - 10 }, NOW));
        assert!(!kept.merge(SharedSettings { personal_forecast: false, changed_ms: NOW - 20 }, NOW));
        assert!(kept.personal_forecast);
        assert!(kept.merge(SharedSettings { personal_forecast: false, changed_ms: NOW - 5 }, NOW));
        assert!(!kept.personal_forecast);
    }

    #[test]
    fn a_fast_clock_does_not_block_later_changes() {
        let mut kept = SharedSettings::default();
        assert!(kept.merge(SharedSettings { personal_forecast: true, changed_ms: NOW + 1_000_000 }, NOW));
        assert!(kept.merge(SharedSettings { personal_forecast: false, changed_ms: NOW + 1 }, NOW + 1));
        // La web no dice la hora: cuenta la del servidor
        let change = serde_json::from_str(r#"{"personalForecast":true}"#).unwrap();
        assert!(kept.receive(change, NOW));
        assert_eq!(serde_json::to_string(&kept).unwrap(), format!(r#"{{"personalForecast":true,"changedMs":{}}}"#, NOW + 2));
    }
}
