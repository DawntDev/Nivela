// SPDX-License-Identifier: GPL-3.0-or-later
//! Lo que la app, el servidor de casa (`back/`) y el del teléfono (`core/src/embedded_server.rs`) tienen que calcular
//! igual. Solo cuentas: va aparte de `nivela-core` para que la imagen del servidor no lleve ni los sensores ni UniFFI.

mod calibration;
pub mod forecast;
mod settings;

pub use calibration::{Calibration, Calibrations, SensorCalibration};
pub use settings::{SettingsChange, SharedSettings};
