// SPDX-License-Identifier: GPL-3.0-or-later
//! La puerta para la web. `web/src/lib/alertEngine.ts` escribe aquí un JSON, pide una cuenta y lee la respuesta. Solo entran
//! números y salen direcciones de memoria: no hace falta `wasm-bindgen`.

use std::cell::RefCell;

use serde::{Deserialize, Serialize};

use crate::forecast::{one_person, ForecastReading};
use crate::{AlarmCheck, AlarmMemory, AlarmOutput, AlarmRules};

#[derive(Default)]
struct Desk {
    input: Vec<u8>,
    output: Vec<u8>,
}

thread_local!(static DESK: RefCell<Desk> = RefCell::default());

#[derive(Deserialize)]
struct Ask {
    /// Hora, mg/dL y sensor.
    #[serde(default)]
    readings: Vec<(f64, f64, String)>,
    rules: AlarmRules,
    #[serde(default)]
    memory: AlarmMemory,
    now: f64,
}

#[derive(Serialize)]
struct Answer {
    memory: AlarmMemory,
    #[serde(flatten)]
    check: AlarmCheck,
}

/// Hace sitio para `len` bytes de JSON y dice dónde escribirlos.
#[no_mangle]
pub extern "C" fn input(len: usize) -> *mut u8 {
    DESK.with_borrow_mut(|desk| {
        desk.input = vec![0; len];
        desk.input.as_mut_ptr()
    })
}

/// Mira la última lectura. Como las demás, devuelve cuánto mide la respuesta, o 0 si no se entendió la pregunta.
#[no_mangle]
pub extern "C" fn check() -> usize {
    answer(|ask| {
        let readings = ask.readings.iter().map(|(time, mgdl, sensor)| (sensor.as_str(), ForecastReading { time_ms: *time as i64, mgdl: *mgdl }));
        ask.memory.check(&one_person(readings), None, &ask.rules, AlarmOutput::Sound, ask.now as i64)
    })
}

#[no_mangle]
pub extern "C" fn silence() -> usize {
    answer(|ask| {
        ask.memory.silence(&ask.rules, None, None, ask.now as i64);
        AlarmCheck::default()
    })
}

#[no_mangle]
pub extern "C" fn interrupted() -> usize {
    answer(|ask| {
        ask.memory.interrupted();
        AlarmCheck::default()
    })
}

fn answer(run: impl FnOnce(&mut Ask) -> AlarmCheck) -> usize {
    DESK.with_borrow_mut(|desk| {
        let input = std::mem::take(&mut desk.input);
        desk.output = serde_json::from_slice::<Ask>(&input)
            .ok()
            .and_then(|mut ask| {
                let check = run(&mut ask);
                serde_json::to_vec(&Answer { memory: ask.memory, check }).ok()
            })
            .unwrap_or_default();
        desk.output.len()
    })
}

#[no_mangle]
pub extern "C" fn output() -> *const u8 {
    DESK.with_borrow(|desk| desk.output.as_ptr())
}
