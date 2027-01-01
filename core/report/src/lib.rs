// SPDX-License-Identifier: GPL-3.0-or-later
//! El reporte de glucosa de Nivela. La app lo usa por UniFFI y la web por WebAssembly: lo que se cambia aquí cambia en
//! las dos. Recibe lecturas y devuelve páginas en PDF o SVG, o un resumen en texto. No lee archivos, red ni reloj.

mod analysis;
mod calendar;
mod findings;
mod pages;
mod plain;
mod scene;
mod words;

#[cfg(test)]
mod tests;
#[cfg(target_arch = "wasm32")]
mod web;

pub use analysis::{Analysis, Comparison, Dawn, Day, Episode, Episodes, Goal, Part, Stats, Weekday};
pub use calendar::Offset;
pub use findings::{Finding, Tone};

use chrono::{Days, NaiveDate};
use serde::{Deserialize, Serialize};
use words::Words;

#[derive(Clone, Copy, Debug, PartialEq, Serialize, Deserialize)]
pub struct Reading {
    pub time_ms: i64,
    pub mgdl: f64,
}

#[derive(Clone, Copy, Debug, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "lowercase")]
pub enum EventKind {
    Carbs,
    Insulin,
    Exercise,
    Fingerstick,
    Note,
}

/// Algo que la persona registró: gramos, unidades, minutos o mg/dL, según el tipo.
#[derive(Clone, Copy, Debug, PartialEq, Serialize, Deserialize)]
pub struct Event {
    pub time_ms: i64,
    pub kind: EventKind,
    pub amount: Option<f64>,
}

#[derive(Clone, Copy, Debug, Default, PartialEq, Eq, Serialize, Deserialize)]
pub enum Unit {
    #[default]
    #[serde(rename = "mg/dL")]
    MgDl,
    #[serde(rename = "mmol/L")]
    MmolL,
}

#[derive(Clone, Copy, Debug, Default, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "lowercase")]
pub enum Language {
    #[default]
    Es,
    En,
}

/// Cuánto enseña: la primera página, o también los patrones y cada día.
#[derive(Clone, Copy, Debug, Default, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "lowercase")]
pub enum Detail {
    Summary,
    #[default]
    Full,
}

#[derive(Clone, Debug, Serialize, Deserialize)]
pub struct Input {
    /// Las del periodo y, para comparar, las de otros tantos días antes. Ver [`previous`].
    pub readings: Vec<Reading>,
    #[serde(default)]
    pub events: Vec<Event>,
    /// Primer y último día, `AAAA-MM-DD`, los dos incluidos.
    pub from: String,
    pub to: String,
    pub now_ms: i64,
    /// Los cambios de hora desde antes de la primera lectura.
    pub offsets: Vec<Offset>,
    /// Rango objetivo de la persona, en mg/dL.
    pub low: f64,
    pub high: f64,
    #[serde(default)]
    pub unit: Unit,
    #[serde(default)]
    pub language: Language,
    #[serde(default)]
    pub detail: Detail,
}

#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum ReportError {
    /// Las fechas no se entienden, están al revés o no han llegado.
    Period,
    /// No hay ninguna lectura en el periodo.
    Empty,
}

impl std::fmt::Display for ReportError {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        f.write_str(match self {
            Self::Period => "period",
            Self::Empty => "empty",
        })
    }
}

impl std::error::Error for ReportError {}

/// El primer día con el que se compara un periodo: las lecturas hacen falta desde ahí.
pub fn previous(from: &str, to: &str) -> Option<String> {
    let (from, to) = (parse(from)?, parse(to)?);
    let days = (to - from).num_days() + 1;
    (days > 0).then(|| from.checked_sub_days(Days::new(days as u64)))?.map(|d| d.to_string())
}

fn parse(date: &str) -> Option<NaiveDate> {
    NaiveDate::parse_from_str(date, "%Y-%m-%d").ok()
}

pub struct Report {
    pub analysis: Analysis,
    pub findings: Vec<Finding>,
    pub(crate) words: Words,
    created_ms: i64,
    created_offset_ms: i64,
    pages: Vec<scene::Scene>,
}

impl Report {
    pub fn new(input: &Input) -> Result<Self, ReportError> {
        let (from, to) = parse(&input.from).zip(parse(&input.to)).ok_or(ReportError::Period)?;
        let analysis = Analysis::new(input, from, to)?;
        let words = Words { language: input.language, unit: input.unit };
        let findings = findings::find(&analysis, &words);
        let offset = calendar::Calendar::new(&input.offsets).offset(input.now_ms);
        let pages = pages::draw(&analysis, &findings, &words, input.now_ms + offset, input.detail);
        Ok(Self { analysis, findings, words, created_ms: input.now_ms, created_offset_ms: offset, pages })
    }

    /// «Últimos 14 días» o «4 – 17 dic 2026».
    pub fn title(&self) -> String {
        self.words.title(&self.analysis)
    }

    pub fn pdf(&self) -> Result<Vec<u8>, String> {
        let title = format!("{}: {}", self.words.report(), self.title());
        scene::pdf(&self.pages, &title, self.words.code(), self.created_ms + self.created_offset_ms)
    }

    /// Una imagen vectorial por página. Las letras son texto: quien las enseña pone Figtree y Gabarito.
    pub fn svg(&self) -> Vec<String> {
        self.pages.iter().enumerate().map(|(i, page)| scene::svg(page, &self.words.page(i + 1, self.pages.len()))).collect()
    }

    /// El resumen, para mandarlo en un mensaje.
    pub fn text(&self) -> String {
        plain::text(self)
    }
}
