// SPDX-License-Identifier: GPL-3.0-or-later
//! Lo que la app, el servidor de casa (`back/`) y el del teléfono (`core/src/embedded_server.rs`) tienen que calcular
//! igual; la página web usa las alarmas. Solo cuentas: va aparte de `nivela-core` para que la imagen del servidor no lleve ni los sensores ni UniFFI.

mod alarms;
mod calibration;
pub mod forecast;
pub mod nightscout;
mod pace;
mod settings;
#[cfg(target_arch = "wasm32")]
mod web;

pub use alarms::{Alarm, AlarmCheck, AlarmLimit, AlarmMemory, AlarmOutput, AlarmRules, ALARM_HISTORY_MS};
pub use calibration::{Calibration, Calibrations, SensorCalibration};
pub use pace::{pace, Pace, PaceLimits, Side};
pub use settings::{SettingsChange, SharedSettings};
