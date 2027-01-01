// SPDX-License-Identifier: GPL-3.0-or-later
//! Reportes con datos inventados, para ver el diseño: `cargo run --example sample -- CARPETA`.

use nivela_report::*;

const MIN: i64 = 60_000;
const DAY: i64 = 1_440 * MIN;
const ZONE: i64 = -6 * 60 * MIN;

/// Azar repetible.
struct Dice(u64);

impl Dice {
    fn roll(&mut self) -> f64 {
        self.0 ^= self.0 << 13;
        self.0 ^= self.0 >> 7;
        self.0 ^= self.0 << 17;
        (self.0 % 10_000) as f64 / 10_000.0
    }

    fn around(&mut self, middle: f64, spread: f64) -> f64 {
        middle + (self.roll() + self.roll() - 1.0) * spread
    }
}

fn bump(hour: f64, at: f64, rise: f64, width: f64) -> f64 {
    let x = (hour - at) / width;
    if x < 0.0 { rise * (-x * x * 3.0).exp() } else { rise * (-x * x * 0.7).exp() }
}

/// Una persona con desayunos altos, amanecer marcado y alguna baja de madrugada.
fn life(first_midnight: i64, days: i64, now: i64) -> (Vec<Reading>, Vec<Event>) {
    let mut dice = Dice(0x9e37_79b9_7f4a_7c15);
    let (mut readings, mut events) = (Vec::new(), Vec::new());
    for day in 0..days {
        let start = first_midnight + day * DAY;
        let weekend = (start / DAY + 3).rem_euclid(7) >= 5;
        let older = day < days / 2;
        let base = dice.around(if older { 124.0 } else { 112.0 }, 18.0);
        let meals = [(dice.around(8.2, 0.9), 92.0), (dice.around(14.5, 1.0), 62.0), (dice.around(21.0, 1.0), 74.0)];
        let meals = meals.map(|(at, rise)| (at, dice.around(rise * if weekend { 1.45 } else { 1.0 }, 46.0)));
        let low = (dice.roll() < 0.38).then(|| (dice.around(3.0, 1.6), dice.around(58.0, 22.0)));
        let dawn = dice.around(30.0, 20.0);
        for (at, rise) in meals {
            let time_ms = start + (at * 60.0) as i64 * MIN;
            events.push(Event { time_ms, kind: EventKind::Carbs, amount: Some((rise / 1.7).round()) });
            events.push(Event { time_ms, kind: EventKind::Insulin, amount: Some((rise / 16.0).round()) });
        }
        if day % 3 != 1 {
            let time_ms = start + (dice.around(18.3, 1.5) * 60.0) as i64 * MIN;
            events.push(Event { time_ms, kind: EventKind::Exercise, amount: Some(dice.around(50.0, 30.0).round()) });
        }
        let mut drift = 0.0;
        for step in 0..288 {
            // Un día el sensor se cayó y otro se cambió
            if (day == days - 5 && (130..230).contains(&step)) || (day == days - 9 && step > 250) {
                continue;
            }
            let hour = step as f64 / 12.0;
            drift = drift * 0.96 + dice.around(0.0, 5.0);
            let mut mgdl = base + drift + bump(hour, 6.8, dawn, 1.7);
            for (at, rise) in meals {
                mgdl += bump(hour, at + 1.2, rise, 1.25);
            }
            if let Some((at, fall)) = low {
                mgdl -= bump(hour, at, fall, 0.9);
            }
            let time_ms = start + step * 5 * MIN;
            if time_ms <= now {
                readings.push(Reading { time_ms, mgdl: mgdl.clamp(41.0, 390.0).round() });
            }
        }
    }
    (readings, events)
}

fn change(input: &Input, to: impl Fn(&Reading) -> f64) -> Vec<Reading> {
    input.readings.iter().map(|r| Reading { mgdl: to(r), ..*r }).collect()
}

fn main() {
    let folder = std::env::args().nth(1).expect("carpeta de salida");
    // 31 de diciembre de 2026 a las 21:40, hora del centro de México
    let midnight = 1_798_675_200_000 - ZONE;
    let now = midnight + (21 * 60 + 40) * MIN;
    let (readings, events) = life(midnight - 59 * DAY, 60, now);
    let input = Input {
        readings,
        events,
        from: "2026-12-18".into(),
        to: "2026-12-31".into(),
        now_ms: now,
        offsets: vec![Offset { since_ms: 0, offset_ms: ZONE }],
        low: 70.0,
        high: 180.0,
        unit: Unit::MgDl,
        language: Language::Es,
        detail: Detail::Full,
    };
    let cases = [
        ("completo-14-dias", input.clone()),
        ("resumen-14-dias", Input { detail: Detail::Summary, ..input.clone() }),
        ("un-dia", Input { from: "2026-12-29".into(), to: "2026-12-29".into(), ..input.clone() }),
        ("rango-10-dias-mmol-en", Input { from: "2026-12-05".into(), to: "2026-12-14".into(), unit: Unit::MmolL, language: Language::En, ..input.clone() }),
        ("sin-comparar-45-dias", Input { from: "2026-11-17".into(), ..input.clone() }),
        ("altibajos", Input { readings: change(&input, |r| if r.time_ms > midnight - 14 * DAY { ((r.mgdl - 120.0) * 2.1 + 120.0).clamp(72.0, 400.0) } else { r.mgdl }), ..input.clone() }),
        ("tranquilo", Input { readings: change(&input, |r| (r.mgdl - 120.0) * 0.5 + 120.0), ..input.clone() }),
        ("glucosa-alta", Input { readings: change(&input, |r| (r.mgdl * 1.9 - 62.0).clamp(28.0, 443.0)), ..input }),
    ];
    for (name, input) in cases {
        let start = std::time::Instant::now();
        let report = Report::new(&input).expect(name);
        let pdf = report.pdf().expect(name);
        println!("{name}: {} páginas, {} KB, {:?}", report.svg().len(), pdf.len() / 1024, start.elapsed());
        std::fs::write(format!("{folder}/{name}.pdf"), pdf).unwrap();
        std::fs::write(format!("{folder}/{name}.txt"), report.text()).unwrap();
        for (i, svg) in report.svg().iter().enumerate() {
            std::fs::write(format!("{folder}/{name}-{}.svg", i + 1), svg).unwrap();
        }
    }
}
