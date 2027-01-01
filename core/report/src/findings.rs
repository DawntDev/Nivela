// SPDX-License-Identifier: GPL-3.0-or-later
//! Lo que se repite: una frase y la gráfica que la demuestra. Describe lo que pasó y en qué días; nunca dice qué dosis cambiar.

use crate::analysis::{Analysis, Day, Stats, CV_GOAL, HIGH};
use crate::calendar::weekday;
use crate::words::Words;
use chrono::NaiveDate;

/// De qué habla, para darle su color.
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum Tone {
    Low,
    High,
    Plain,
    Good,
}

/// La gráfica que lo demuestra.
#[derive(Clone, Copy, Debug, PartialEq)]
pub enum Chart {
    /// A qué hora y hasta dónde llegó cada baja.
    Lows,
    /// Bajas en cada franja; destaca una.
    LowsByPart(usize),
    /// Tiempo por encima de 180 en cada franja; destaca una.
    HighsByPart(usize),
    /// Lo que subió cada noche.
    Dawn,
    /// Las zonas de antes y las de ahora.
    Versus,
    /// Tiempo en rango del fin de semana y de entre semana.
    Weekend(f64, f64),
    Variability,
    BestDay,
}

#[derive(Clone, Debug, PartialEq)]
pub struct Finding {
    pub tone: Tone,
    pub text: String,
    /// Los días o las cifras que lo respaldan.
    pub proof: String,
    pub chart: Chart,
}

const MOST: usize = 4;
/// Con menos días no hay nada que se repita.
pub const FEWEST_DAYS: usize = 5;
/// Una diferencia de 5 puntos en el tiempo en rango ya importa en la clínica; entre grupos de días se pide el doble.
const CHANGE: f64 = 5.0;

fn dates(episodes: impl Iterator<Item = NaiveDate>) -> Vec<NaiveDate> {
    let mut dates: Vec<NaiveDate> = episodes.collect();
    dates.dedup();
    dates
}

fn average<'a>(days: impl Iterator<Item = &'a Day>) -> Option<f64> {
    let values: Vec<f64> = days.filter_map(|d| d.stats.as_ref()).map(Stats::in_range).collect();
    (values.len() >= 2).then(|| values.iter().sum::<f64>() / values.len() as f64)
}

/// Lo más importante primero: las bajas, luego las altas y al final lo que va bien.
pub fn find(a: &Analysis, w: &Words) -> Vec<Finding> {
    let mut found = Vec::new();
    if a.with_data() < FEWEST_DAYS {
        return found;
    }
    let mut add = |tone, chart, text: String, proof: String| found.push(Finding { tone, text, proof, chart });

    if a.lows.severe > 0 {
        let days = dates(a.lows.all.iter().filter(|e| e.extreme < crate::analysis::VERY_LOW).map(|e| e.date));
        add(Tone::Low, Chart::Lows, w.severe_lows(a.lows.severe), w.days(&days));
    }
    if let Some((part, count)) = a.lows.busiest() {
        let days = dates(a.lows.all.iter().filter(|e| e.part == part).map(|e| e.date));
        if days.len() >= 2 {
            add(Tone::Low, Chart::LowsByPart(part), w.lows_in(part, count, a.lows.all.len()), w.days(&days));
        }
    }
    let worst = (0..4).filter(|p| a.parts[*p].stats.is_some()).max_by(|x, y| a.parts[*x].above.total_cmp(&a.parts[*y].above));
    if let Some(part) = worst.filter(|p| a.parts[*p].above >= 25.0 && a.parts[*p].above >= a.above.percent + CHANGE) {
        add(Tone::High, Chart::HighsByPart(part), w.high_in(part, a.parts[part].above, HIGH), w.high_proof(a.above.percent));
    }
    if let Some(dawn) = a.dawn.as_ref().filter(|d| d.rise >= 20.0 && d.risen * 2 > d.nights) {
        add(Tone::High, Chart::Dawn, w.dawn_rise(dawn.rise), w.dawn_proof(dawn.risen, dawn.nights));
    }
    if let Some(change) = a.previous.as_ref().map(|p| a.stats.in_range() - p.stats.in_range()).filter(|c| c.abs() >= CHANGE) {
        let previous = a.previous.as_ref().expect("se acaba de ver");
        let tone = if change > 0.0 { Tone::Good } else { Tone::Plain };
        add(tone, Chart::Versus, w.changed(a), w.changed_proof(previous, &a.stats));
    }
    let weekend = |d: &&Day| weekday(d.date) >= 5;
    if let Some((free, work)) = average(a.days.iter().filter(weekend)).zip(average(a.days.iter().filter(|d| !weekend(d)))) {
        if (free - work).abs() >= 2.0 * CHANGE {
            add(Tone::Plain, Chart::Weekend(free, work), w.weekend(free < work), w.weekend_proof(free, work));
        }
    }
    if a.stats.cv.round() >= CV_GOAL {
        add(Tone::Plain, Chart::Variability, w.unstable(), w.unstable_proof(a.stats.cv));
    }
    found.truncate(MOST);
    // Siempre que quepa, también lo que salió bien
    if let Some(day) = a.best_day().filter(|_| found.len() < MOST) {
        let stats = day.stats.as_ref().expect("los mejores días tienen lecturas");
        found.push(Finding { tone: Tone::Good, text: w.best(day.date, stats), proof: w.best_proof(stats), chart: Chart::BestDay });
    }
    found
}
