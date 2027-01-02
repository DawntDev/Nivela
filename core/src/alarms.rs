// SPDX-License-Identifier: GPL-3.0-or-later
//! Las alarmas de `core/glucose`, para la app por UniFFI.

use std::sync::{Mutex, PoisonError};

use nivela_glucose::{self as glucose, AlarmMemory, AlarmOutput};

use crate::forecast::{given, ForecastReading};

/// De la más grave a la menos grave.
#[derive(Clone, Copy, Debug, PartialEq, Eq, uniffi::Enum)]
pub enum Alarm {
    VeryLow,
    Low,
    /// «Baja en camino»
    Forecast,
    Falling,
    VeryHigh,
    High,
    Rising,
    /// Dejaron de llegar lecturas
    Lost,
}

impl From<glucose::Alarm> for Alarm {
    fn from(alarm: glucose::Alarm) -> Self {
        match alarm {
            glucose::Alarm::VeryLow => Alarm::VeryLow,
            glucose::Alarm::Low => Alarm::Low,
            glucose::Alarm::Forecast => Alarm::Forecast,
            glucose::Alarm::Falling => Alarm::Falling,
            glucose::Alarm::VeryHigh => Alarm::VeryHigh,
            glucose::Alarm::High => Alarm::High,
            glucose::Alarm::Rising => Alarm::Rising,
            glucose::Alarm::Lost => Alarm::Lost,
        }
    }
}

/// El límite va en mg/dL y cuenta aunque su alarma esté apagada.
#[derive(Clone, Copy, Debug, PartialEq, uniffi::Record)]
pub struct AlarmLimit {
    pub on: bool,
    pub limit: f64,
}

#[derive(Clone, Copy, Debug, PartialEq, uniffi::Record)]
pub struct AlarmRules {
    pub very_low: AlarmLimit,
    pub low: AlarmLimit,
    pub high: AlarmLimit,
    pub very_high: AlarmLimit,
    /// Cada cuántos minutos vuelve «Alta» mientras siga alta
    pub high_repeat: i64,
    pub forecast: bool,
    pub rate: bool,
    pub lost: bool,
}

impl From<AlarmRules> for glucose::AlarmRules {
    fn from(r: AlarmRules) -> Self {
        let at = |AlarmLimit { on, limit }| glucose::AlarmLimit { on, limit };
        Self {
            very_low: at(r.very_low),
            low: at(r.low),
            high: at(r.high),
            very_high: at(r.very_high),
            high_repeat: r.high_repeat,
            forecast: r.forecast,
            rate: r.rate,
            lost: r.lost,
        }
    }
}

#[derive(Clone, Copy, Debug, PartialEq, uniffi::Record)]
pub struct AlarmCheck {
    /// La que empieza a sonar ahora
    pub fire: Option<Alarm>,
    /// Cuántos segundos debe sonar
    pub seconds: i64,
    /// La que sonó y nadie ha silenciado, mientras siga pasando
    pub open: Option<Alarm>,
    /// Si esa todavía debe estar sonando
    pub sounding: bool,
    /// Acaba de cumplir su tiempo sin respuesta: a qué hora vuelve si nada cambia. Nada si no vuelve
    pub again_ms: Option<i64>,
    /// A dónde se proyecta en media hora, en mg/dL
    pub predicted: Option<f64>,
}

/// Decide qué alarma suena y recuerda lo que ya sonó. No guarda nada en disco: eso lo hace la app con `saved`.
#[derive(uniffi::Object)]
pub struct AlarmKeeper(Mutex<AlarmMemory>);

#[uniffi::export]
impl AlarmKeeper {
    /// `saved` es lo que devolvió `saved()`; con algo que no se entiende, empieza de nuevo. Lo que sonaba se cortó al
    /// cerrarse la app: suena otra vez si sigue pasando.
    #[uniffi::constructor]
    pub fn new(saved: Option<String>) -> Self {
        let mut memory: AlarmMemory = saved.and_then(|s| serde_json::from_str(&s).ok()).unwrap_or_default();
        memory.interrupted();
        Self(Mutex::new(memory))
    }

    pub fn saved(&self) -> String {
        serde_json::to_string(&*self.memory()).unwrap_or_default()
    }

    /// Mira la última lectura. Basta con las últimas tres horas, en orden. `rate` es el cambio por minuto que da el propio
    /// sensor, si lo da.
    pub fn check(&self, readings: Vec<ForecastReading>, rate: Option<f64>, rules: AlarmRules, now_ms: i64) -> AlarmCheck {
        let c = self.memory().check(&given(&readings), rate, &rules.into(), AlarmOutput::Sound, now_ms);
        AlarmCheck {
            fire: c.fire.map(Alarm::from),
            seconds: c.seconds,
            open: c.open.map(Alarm::from),
            sounding: c.sounding,
            again_ms: c.again_ms,
            predicted: c.predicted,
        }
    }

    /// La persona atendió la que sonó, suene todavía o no. Devuelve hasta cuándo descansa; nada si no había ninguna.
    pub fn silence(&self, rules: AlarmRules, now_ms: i64) -> Option<i64> {
        self.memory().silence(&rules.into(), None, None, now_ms)
    }

    /// Lo que sonaba se cortó sin que nadie lo atendiera.
    pub fn interrupted(&self) {
        self.memory().interrupted();
    }

    /// Cuándo volver a mirar aunque no llegue ninguna lectura.
    pub fn next_check(&self, last_reading_ms: i64, rules: AlarmRules, now_ms: i64) -> Option<i64> {
        self.memory().next_check_ms(last_reading_ms, &rules.into(), now_ms)
    }
}

impl AlarmKeeper {
    fn memory(&self) -> std::sync::MutexGuard<'_, AlarmMemory> {
        self.0.lock().unwrap_or_else(PoisonError::into_inner)
    }
}
