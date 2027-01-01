// SPDX-License-Identifier: GPL-3.0-or-later
//! El reporte de `core/report`, para la app por UniFFI.

use nivela_report as engine;

/// Una lectura: milisegundos desde 1970 y mg/dL.
#[derive(Clone, Copy, Debug, PartialEq, uniffi::Record)]
pub struct ReportReading {
    pub time_ms: i64,
    pub mgdl: f64,
}

#[derive(Clone, Copy, Debug, PartialEq, Eq, uniffi::Enum)]
pub enum ReportEventKind {
    Carbs,
    Insulin,
    Exercise,
    Fingerstick,
    Note,
}

/// Algo que la persona registró: gramos, unidades, minutos o mg/dL, según el tipo.
#[derive(Clone, Copy, Debug, PartialEq, uniffi::Record)]
pub struct ReportEvent {
    pub time_ms: i64,
    pub kind: ReportEventKind,
    pub amount: Option<f64>,
}

/// Desde `since_ms`, la hora local es la universal más `offset_ms`.
#[derive(Clone, Copy, Debug, PartialEq, Eq, uniffi::Record)]
pub struct ReportOffset {
    pub since_ms: i64,
    pub offset_ms: i64,
}

#[derive(Clone, Debug, uniffi::Record)]
pub struct ReportInput {
    /// Las del periodo y las de antes, para comparar. Ver [`report_compares_from`].
    pub readings: Vec<ReportReading>,
    pub events: Vec<ReportEvent>,
    /// Primer y último día, `AAAA-MM-DD`, los dos incluidos.
    pub from: String,
    pub to: String,
    pub now_ms: i64,
    /// Los cambios de hora desde antes de la primera lectura.
    pub offsets: Vec<ReportOffset>,
    /// Rango objetivo, en mg/dL.
    pub low: f64,
    pub high: f64,
    pub mmol: bool,
    pub spanish: bool,
    /// Falso: solo la primera página.
    pub full: bool,
}

#[derive(Clone, Copy, Debug, PartialEq, Eq, uniffi::Error)]
#[uniffi(flat_error)]
pub enum ReportProblem {
    /// Las fechas no se entienden, están al revés o no han llegado.
    Period,
    /// No hay ninguna lectura en el periodo.
    Empty,
    /// No se pudo escribir el archivo.
    File,
}

impl std::fmt::Display for ReportProblem {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        write!(f, "{self:?}")
    }
}

impl std::error::Error for ReportProblem {}

fn build(input: ReportInput) -> Result<engine::Report, ReportProblem> {
    let kind = |kind| match kind {
        ReportEventKind::Carbs => engine::EventKind::Carbs,
        ReportEventKind::Insulin => engine::EventKind::Insulin,
        ReportEventKind::Exercise => engine::EventKind::Exercise,
        ReportEventKind::Fingerstick => engine::EventKind::Fingerstick,
        ReportEventKind::Note => engine::EventKind::Note,
    };
    engine::Report::new(&engine::Input {
        readings: input.readings.iter().map(|r| engine::Reading { time_ms: r.time_ms, mgdl: r.mgdl }).collect(),
        events: input.events.iter().map(|e| engine::Event { time_ms: e.time_ms, kind: kind(e.kind), amount: e.amount }).collect(),
        from: input.from,
        to: input.to,
        now_ms: input.now_ms,
        offsets: input.offsets.iter().map(|o| engine::Offset { since_ms: o.since_ms, offset_ms: o.offset_ms }).collect(),
        low: input.low,
        high: input.high,
        unit: if input.mmol { engine::Unit::MmolL } else { engine::Unit::MgDl },
        language: if input.spanish { engine::Language::Es } else { engine::Language::En },
        detail: if input.full { engine::Detail::Full } else { engine::Detail::Summary },
    })
    .map_err(|e| match e {
        engine::ReportError::Period => ReportProblem::Period,
        engine::ReportError::Empty => ReportProblem::Empty,
    })
}

/// El PDF, el mismo que da la web con los mismos datos.
#[uniffi::export]
pub fn report_pdf(input: ReportInput) -> Result<Vec<u8>, ReportProblem> {
    build(input)?.pdf().map_err(|_| ReportProblem::File)
}

/// El resumen, para mandarlo en un mensaje.
#[uniffi::export]
pub fn report_text(input: ReportInput) -> Result<String, ReportProblem> {
    Ok(build(input)?.text())
}

/// El primer día con el que se compara un periodo: las lecturas hacen falta desde ahí. Nada si las fechas no valen.
#[uniffi::export]
pub fn report_compares_from(from: String, to: String) -> Option<String> {
    engine::previous(&from, &to)
}

#[cfg(test)]
mod tests {
    use super::*;

    const DAY: i64 = 86_400_000;

    fn input() -> ReportInput {
        // 1 de junio de 2026, a medianoche UTC
        let start = 1_780_272_000_000;
        ReportInput {
            readings: (0..288).map(|i| ReportReading { time_ms: start + i * 300_000, mgdl: 120.0 }).collect(),
            events: vec![ReportEvent { time_ms: start + 3_600_000, kind: ReportEventKind::Carbs, amount: Some(45.0) }],
            from: "2026-06-01".into(),
            to: "2026-06-01".into(),
            now_ms: start + 3 * DAY,
            offsets: vec![],
            low: 70.0,
            high: 180.0,
            mmol: false,
            spanish: true,
            full: true,
        }
    }

    #[test]
    fn the_app_gets_the_report_of_the_engine() {
        assert!(report_pdf(input()).unwrap().starts_with(b"%PDF-"));
        let text = report_text(input()).unwrap();
        assert!(text.contains("En rango: 100 %") && text.contains("Carbohidratos: 1 (45 g)"), "{text}");
        assert_eq!(report_text(ReportInput { from: "2026-06-02".into(), to: "2026-06-02".into(), ..input() }), Err(ReportProblem::Empty));
        assert_eq!(report_compares_from("2026-06-08".into(), "2026-06-14".into()).as_deref(), Some("2026-06-01"));
    }
}
