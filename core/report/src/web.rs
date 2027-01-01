// SPDX-License-Identifier: GPL-3.0-or-later
//! La puerta para la web. `web/src/lib/report.ts` escribe aquí un [`Input`] en JSON y lee el PDF y las páginas.
//! Solo entran números y salen direcciones de memoria: no hace falta `wasm-bindgen`.

use crate::{Input, Report, ReportError};
use serde::Serialize;
use std::cell::RefCell;

#[derive(Default)]
struct Desk {
    input: Vec<u8>,
    pdf: Vec<u8>,
    view: Vec<u8>,
}

thread_local!(static DESK: RefCell<Desk> = RefCell::default());

#[derive(Serialize)]
struct View {
    title: String,
    text: String,
    pages: Vec<String>,
}

/// Hace sitio para `len` bytes de JSON y dice dónde escribirlos.
#[no_mangle]
pub extern "C" fn input(len: usize) -> *mut u8 {
    DESK.with_borrow_mut(|desk| {
        desk.input = vec![0; len];
        desk.input.as_mut_ptr()
    })
}

/// 0, listo; 1, el periodo no vale; 2, no hay lecturas; 3, no se pudo armar.
#[no_mangle]
pub extern "C" fn build() -> u32 {
    DESK.with_borrow_mut(|desk| {
        let input = std::mem::take(&mut desk.input);
        match make(&input) {
            Ok(made) => {
                (desk.pdf, desk.view) = made;
                0
            }
            Err(code) => code,
        }
    })
}

fn make(input: &[u8]) -> Result<(Vec<u8>, Vec<u8>), u32> {
    let input: Input = serde_json::from_slice(input).map_err(|_| 3u32)?;
    let report = Report::new(&input).map_err(|e| match e {
        ReportError::Period => 1u32,
        ReportError::Empty => 2,
    })?;
    let view = View { title: report.title(), text: report.text(), pages: report.svg() };
    Ok((report.pdf().map_err(|_| 3u32)?, serde_json::to_vec(&view).map_err(|_| 3u32)?))
}

#[no_mangle]
pub extern "C" fn pdf() -> *const u8 {
    DESK.with_borrow(|desk| desk.pdf.as_ptr())
}

#[no_mangle]
pub extern "C" fn pdf_len() -> usize {
    DESK.with_borrow(|desk| desk.pdf.len())
}

/// Las páginas en SVG, el título y el resumen en texto, en JSON.
#[no_mangle]
pub extern "C" fn view() -> *const u8 {
    DESK.with_borrow(|desk| desk.view.as_ptr())
}

#[no_mangle]
pub extern "C" fn view_len() -> usize {
    DESK.with_borrow(|desk| desk.view.len())
}
