// SPDX-License-Identifier: GPL-3.0-or-later

use crate::calendar::{Calendar, DAY, HOUR, MINUTE};
use crate::findings::{Chart, Tone};
use crate::*;

/// 1 de junio de 2026, lunes, a medianoche UTC.
const START: i64 = 1_780_272_000_000;

fn reading(time_ms: i64, mgdl: f64) -> Reading {
    Reading { time_ms, mgdl }
}

/// Una lectura cada 5 minutos desde `from` y durante `days`.
fn every_five(from: i64, days: i64, value: impl Fn(i64) -> f64) -> Vec<Reading> {
    (0..days * 288).map(|i| from + i * 5 * MINUTE).map(|t| reading(t, value(t))).collect()
}

fn input(readings: Vec<Reading>, from: &str, to: &str) -> Input {
    Input {
        readings,
        events: vec![],
        from: from.into(),
        to: to.into(),
        now_ms: START + 400 * DAY,
        offsets: vec![],
        low: 70.0,
        high: 180.0,
        unit: Unit::MgDl,
        language: Language::Es,
        detail: Detail::Full,
    }
}

fn report(readings: Vec<Reading>, from: &str, to: &str) -> Report {
    Report::new(&input(readings, from, to)).expect("hay lecturas")
}

fn near(a: f64, b: f64) -> bool {
    (a - b).abs() < 1e-6
}

#[test]
fn figures_match_the_ones_done_by_hand() {
    // 50, 60, 100, 200 y 300: una lectura por zona
    let values = [50.0, 60.0, 100.0, 200.0, 300.0];
    let report = report(values.iter().enumerate().map(|(i, v)| reading(START + i as i64 * 5 * MINUTE, *v)).collect(), "2026-06-01", "2026-06-01");
    let s = &report.analysis.stats;
    assert_eq!(s.zones, [20.0; 5]);
    assert!(near(s.average, 142.0) && near(s.median, 100.0) && near(s.min, 50.0) && near(s.max, 300.0));
    // Varianza: (92² + 82² + 42² + 58² + 158²) / 5 = 9056
    assert!(near(s.sd, 9056f64.sqrt()));
    assert!(near(s.cv, 9056f64.sqrt() / 142.0 * 100.0));
    assert!(near(s.gmi, 3.31 + 0.02392 * 142.0));
    assert!(near(s.q1, 60.0) && near(s.q3, 200.0));
    let a = &report.analysis;
    assert!(near(a.below.percent, 40.0) && near(a.very_low.percent, 20.0) && near(a.in_range.percent, 20.0));
    assert!(near(a.above.percent, 40.0) && near(a.very_high.percent, 20.0) && near(a.tight, 20.0));
}

#[test]
fn whole_percents_always_add_up_to_100() {
    let mut readings = every_five(START, 1, |_| 100.0);
    for (i, r) in readings.iter_mut().enumerate() {
        r.mgdl = [40.0, 60.0, 100.0, 200.0, 300.0, 100.0, 110.0][i % 7];
    }
    for cut in 1..40 {
        let report = report(readings[..cut].to_vec(), "2026-06-01", "2026-06-01");
        assert_eq!(report.analysis.stats.whole().iter().sum::<u32>(), 100, "{cut}");
    }
}

#[test]
fn goals_are_judged_by_the_figure_on_the_page() {
    let goal = |percent, limit, above| Goal { percent, limit, above }.met();
    assert!(!goal(3.96, 4.0, false), "se ve 4.0 %");
    assert!(goal(3.94, 4.0, false), "se ve 3.9 %");
    assert!(!goal(70.04, 70.0, true), "se ve 70.0 %");
    assert!(goal(70.06, 70.0, true), "se ve 70.1 %");
}

/// Todo a 120 salvo los tramos `(minuto, duración, valor)` del primer día.
fn with_falls(falls: &[(i64, i64, f64)]) -> Report {
    let value = |t: i64| {
        let minute = (t - START) / MINUTE;
        falls.iter().find(|(at, length, _)| (*at..at + length).contains(&minute)).map_or(120.0, |f| f.2)
    };
    report(every_five(START, 1, value), "2026-06-01", "2026-06-01")
}

#[test]
fn an_episode_lasts_at_least_15_minutes() {
    assert_eq!(with_falls(&[(600, 10, 65.0)]).analysis.lows.all.len(), 0);
    let lows = with_falls(&[(600, 15, 65.0)]).analysis.lows;
    assert_eq!((lows.all.len(), lows.all[0].minutes, lows.severe), (1, 15, 0));
    assert_eq!(lows.all[0].part, 1, "las 10 son de la mañana");
}

#[test]
fn a_short_recovery_does_not_split_an_episode() {
    let one = with_falls(&[(120, 30, 60.0), (160, 30, 50.0)]).analysis.lows;
    assert_eq!((one.all.len(), one.all[0].minutes, one.all[0].extreme, one.severe), (1, 70, 50.0, 1));
    let two = with_falls(&[(120, 30, 60.0), (170, 30, 50.0)]).analysis.lows;
    assert_eq!((two.all.len(), two.longest().map(|e| e.minutes)), (2, Some(30)));
    assert_eq!(two.busiest(), Some((0, 2)));
}

#[test]
fn a_gap_ends_an_episode_at_the_last_reading() {
    let mut readings = every_five(START, 1, |t| if t - START < 2 * HOUR { 200.0 } else { 120.0 });
    readings.retain(|r| !(HOUR + 5 * MINUTE..3 * HOUR).contains(&(r.time_ms - START)));
    let highs = report(readings, "2026-06-01", "2026-06-01").analysis.highs;
    assert_eq!((highs.all.len(), highs.all[0].minutes), (1, 60));
}

#[test]
fn compares_with_the_same_number_of_days_before() {
    // La mitad del tiempo en rango la semana anterior; todo, en la actual
    let readings = every_five(START, 14, |t| if t < START + 7 * DAY && (t / (5 * MINUTE)) % 2 == 0 { 200.0 } else { 120.0 });
    let r = report(readings.clone(), "2026-06-08", "2026-06-14");
    let previous = r.analysis.previous.as_ref().expect("hay semana anterior");
    assert_eq!((previous.from.to_string(), previous.to.to_string()), ("2026-06-01".into(), "2026-06-07".into()));
    assert_eq!(previous.stats.whole()[2], 50);
    assert!(r.text().contains("50 puntos más que los 7 días anteriores"));
    assert!(r.findings.iter().any(|f| f.tone == Tone::Good && f.proof == "Del 50 % al 100 %"));
    assert_eq!(crate::previous("2026-06-08", "2026-06-14").as_deref(), Some("2026-06-01"));
    assert_eq!(crate::previous("2026-06-14", "2026-06-08"), None);

    // Con solo dos días de la semana anterior, la comparación engañaría
    let few: Vec<Reading> = readings.into_iter().filter(|r| r.time_ms >= START + 5 * DAY).collect();
    assert!(report(few, "2026-06-08", "2026-06-14").analysis.previous.is_none());
}

#[test]
fn today_only_counts_what_has_passed() {
    let mut input = input(every_five(START, 1, |_| 100.0), "2026-06-01", "2026-06-30");
    input.readings.truncate(144);
    input.now_ms = START + 12 * HOUR;
    let a = Report::new(&input).unwrap().analysis;
    assert_eq!((a.days.len(), a.current), (1, true), "los días que no han llegado no cuentan");
    assert!(a.coverage > 0.99, "{}", a.coverage);
    assert!(a.best_day().is_some());
}

#[test]
fn time_without_sensor_is_not_covered() {
    let mut readings = every_five(START, 2, |_| 100.0);
    readings.retain(|r| r.time_ms < START + DAY);
    let a = report(readings, "2026-06-01", "2026-06-02").analysis;
    assert!((a.coverage - 0.5).abs() < 0.01, "{}", a.coverage);
    assert_eq!((a.days.len(), a.with_data()), (2, 1));
}

#[test]
fn days_follow_the_wall_clock_through_a_time_change() {
    // Nueva York: el 8 de marzo de 2026 dura 23 horas
    let change = 1_772_953_200_000;
    let calendar = Calendar::new(&[Offset { since_ms: 0, offset_ms: -5 * HOUR }, Offset { since_ms: change, offset_ms: -4 * HOUR }]);
    let day = |d| chrono::NaiveDate::from_ymd_opt(2026, 3, d).unwrap();
    assert_eq!(calendar.midnight(day(9)) - calendar.midnight(day(8)), 23 * HOUR);
    assert_eq!(calendar.midnight(day(8)) - calendar.midnight(day(7)), DAY);
    assert_eq!((calendar.hour(change - 1), calendar.hour(change)), (1, 3));
    assert_eq!(calendar.date(calendar.midnight(day(9)) - 1), day(8));
}

#[test]
fn dawn_compares_the_night_with_the_early_morning() {
    let hour = |t: i64| (t - START).rem_euclid(DAY) / HOUR;
    let readings = every_five(START, 14, |t| if hour(t) >= 6 { 150.0 } else { 110.0 });
    let mut input = input(readings, "2026-06-01", "2026-06-14");
    let dawn = Report::new(&input).unwrap().analysis.dawn.expect("catorce noches");
    assert_eq!((dawn.rise, dawn.nights, dawn.risen), (40.0, 14, 14));
    assert!(dawn.each.len() == 14 && dawn.each.iter().all(|(_, rise)| *rise == 40.0));
    // Las noches en que comió no cuentan, y con cuatro no hay patrón
    input.events = (0..10).map(|d| Event { time_ms: START + d * DAY + 3 * HOUR, kind: EventKind::Carbs, amount: Some(20.0) }).collect();
    assert_eq!(Report::new(&input).unwrap().analysis.dawn, None);
}

#[test]
fn finds_repeated_lows_and_names_their_days() {
    let low = |t: i64| [1, 3, 8].contains(&((t - START) / DAY)) && (2 * HOUR..3 * HOUR).contains(&((t - START) % DAY));
    let r = report(every_five(START, 14, |t| if low(t) { 60.0 } else { 120.0 }), "2026-06-01", "2026-06-14");
    assert_eq!(r.findings[0].text, "Las 3 bajas empezaron de madrugada");
    assert_eq!(r.findings[0].proof, "mar 2 jun, jue 4 jun y mar 9 jun");
}

#[test]
fn a_steady_period_has_nothing_to_warn_about() {
    let r = report(every_five(START, 14, |_| 120.0), "2026-06-01", "2026-06-14");
    assert!(r.findings.iter().all(|f| f.tone == Tone::Good), "{:?}", r.findings);
}

#[test]
fn findings_never_talk_about_doses() {
    for r in wild() {
        let text = r.text().to_lowercase();
        for word in ["dosis", "dose", "sube la insulina", "ajusta", "adjust"] {
            assert!(!text.contains(word), "{word}");
        }
    }
}

#[test]
fn rejects_what_cannot_be_reported() {
    let some = every_five(START, 1, |_| 100.0);
    let error = |from: &str, to: &str| Report::new(&input(some.clone(), from, to)).err();
    assert_eq!(error("2026-06-02", "2026-06-01"), Some(ReportError::Period));
    assert_eq!(error("ayer", "2026-06-01"), Some(ReportError::Period));
    assert_eq!(error("2028-12-01", "2028-12-02"), Some(ReportError::Period), "no ha llegado");
    assert_eq!(error("2026-06-03", "2026-06-04"), Some(ReportError::Empty));
}

#[test]
fn the_week_map_has_each_hour_and_where_lows_started() {
    // El martes 2 a las 3:00, media hora en 60
    let fall = START + DAY + 3 * HOUR;
    let r = report(every_five(START, 14, |t| if (fall..fall + HOUR / 2).contains(&t) { 60.0 } else { 120.0 }), "2026-06-01", "2026-06-14");
    let [monday, tuesday, ..] = &r.analysis.weekdays;
    assert_eq!((monday.hours[3], monday.lows), (Some(120.0), [0; 24]));
    // Dos martes: 6 lecturas de 60 y 18 de 120
    assert_eq!((tuesday.hours[3], tuesday.lows[3], tuesday.lows.iter().sum::<usize>()), (Some(105.0), 1, 1));
    assert_eq!(r.analysis.lows.all[0].minute, 180);
}

/// Todas las gráficas de los hallazgos salen en algún caso, así que las pruebas de diseño las miran todas.
#[test]
fn every_chart_is_drawn_by_some_case() {
    let charts: Vec<Chart> = wild().iter().flat_map(|r| r.findings.iter().map(|f| f.chart)).collect();
    let seen = |is: fn(&Chart) -> bool| charts.iter().any(is);
    assert!(seen(|c| matches!(c, Chart::Lows)), "{charts:?}");
    assert!(seen(|c| matches!(c, Chart::LowsByPart(_))), "{charts:?}");
    assert!(seen(|c| matches!(c, Chart::HighsByPart(_))), "{charts:?}");
    assert!(seen(|c| matches!(c, Chart::Dawn)), "{charts:?}");
    assert!(seen(|c| matches!(c, Chart::Versus)), "{charts:?}");
    assert!(seen(|c| matches!(c, Chart::Weekend(..))), "{charts:?}");
    assert!(seen(|c| matches!(c, Chart::Variability)), "{charts:?}");
    assert!(seen(|c| matches!(c, Chart::BestDay)), "{charts:?}");
}

/// Casos de todo tipo: cortos, largos, con huecos, extremos, en los dos idiomas y unidades.
fn wild() -> Vec<Report> {
    let mut reports = vec![];
    for (n, (days, middle, swing)) in [(1, 120.0, 50.0), (2, 250.0, 190.0), (6, 95.0, 55.0), (14, 160.0, 130.0), (30, 110.0, 10.0), (90, 220.0, 220.0)].into_iter().enumerate() {
        for language in [Language::Es, Language::En] {
            for unit in [Unit::MgDl, Unit::MmolL] {
                let value = |t: i64| {
                    let x = (t - START) as f64 / HOUR as f64;
                    (middle + swing * (x / 3.1).sin() * (x / 31.0).cos() + 9.0 * (x * 7.0).sin()).clamp(20.0, 500.0)
                };
                let mut readings = every_five(START, days * 2, value);
                readings.retain(|r| n % 2 == 0 || (r.time_ms / HOUR) % 11 > 2);
                let first = START + days * DAY;
                let date = |ms: i64| chrono::DateTime::from_timestamp_millis(ms).unwrap().date_naive().to_string();
                let mut input = input(readings, &date(first), &date(first + (days - 1) * DAY));
                input.events = [EventKind::Carbs, EventKind::Insulin, EventKind::Exercise, EventKind::Fingerstick, EventKind::Note]
                    .into_iter()
                    .flat_map(|kind| (0..days * 4).map(move |i| Event { time_ms: first + i * 6 * HOUR, kind, amount: Some(37.5) }))
                    .collect();
                (input.language, input.unit) = (language, unit);
                if n == 3 {
                    input.now_ms = first + days * DAY - HOUR;
                }
                if n == 4 {
                    (input.low, input.high) = (100.0, 130.0);
                }
                reports.push(Report::new(&input).unwrap());
            }
        }
    }
    // Fines de semana altos, amaneceres marcados y unas tardes con alguna baja
    for (language, unit) in [(Language::Es, Unit::MgDl), (Language::En, Unit::MmolL)] {
        for (weekend, dawn, evening) in [(150.0, 0.0, 0.0), (0.0, 45.0, 0.0), (0.0, 45.0, 90.0), (0.0, 0.0, 0.0)] {
            let value = |t: i64| {
                let (day, hour) = ((t - START) / DAY, (t - START) % DAY / HOUR);
                let free = if day % 7 >= 5 && hour >= 12 { weekend } else { 0.0 };
                let fall = if day % 4 == 1 && hour == 15 { 62.0 } else { 0.0 };
                let before = if day < 14 { 70.0 } else { 0.0 };
                110.0 + free - fall + if (5..9).contains(&hour) { dawn } else { 0.0 } + if hour >= 18 { evening + before } else { 0.0 }
            };
            let mut input = input(every_five(START, 28, value), "2026-06-15", "2026-06-28");
            (input.language, input.unit) = (language, unit);
            reports.push(Report::new(&input).unwrap());
        }
    }
    reports
}

#[test]
fn nothing_overlaps_or_leaves_the_page() {
    for r in wild() {
        for (n, page) in r.pages.iter().enumerate() {
            let texts = page.texts();
            for (i, (text, x, y, width, size)) in texts.iter().enumerate() {
                let place = format!("«{text}», página {} de «{}»", n + 1, r.title());
                assert!(!text.is_empty(), "vacío en la página {}", n + 1);
                assert!(!text.ends_with('…'), "cortado: {place}");
                assert!(*x >= 30.0 && x + width <= scene::WIDTH - 39.0 && *y > 20.0 && *y < scene::HEIGHT - 20.0, "fuera: {place}");
                for (other, ox, oy, owidth, osize) in &texts[i + 1..] {
                    // De la línea base a la altura de las mayúsculas
                    let apart = x + width <= *ox || ox + owidth <= *x || y - size * 0.7 >= *oy || oy - osize * 0.7 >= *y;
                    assert!(apart, "{place} choca con «{other}»");
                }
            }
        }
    }
}

#[test]
fn every_letter_is_in_the_fonts() {
    for r in wild() {
        for page in &r.pages {
            for (text, ..) in page.texts() {
                assert!(scene::covers(text), "{text}");
            }
        }
    }
}

#[test]
fn writes_a_valid_pdf_and_the_same_every_time() {
    for r in wild() {
        let pdf = r.pdf().expect("se escribe");
        assert!(pdf.starts_with(b"%PDF-") && pdf.trim_ascii_end().ends_with(b"%%EOF"));
        assert_eq!(pdf, r.pdf().unwrap(), "la app y la web deben dar el mismo archivo");
        assert_eq!(r.svg().len(), r.pages.len());
    }
}

#[test]
fn meals_insulin_and_exercise_are_marked_on_their_day() {
    let mut input = input(every_five(START, 3, |_| 120.0), "2026-06-01", "2026-06-03");
    let event = |hour: i64, kind, amount| Event { time_ms: START + hour * HOUR, kind, amount };
    let pages = |input: &Input| Report::new(input).unwrap().svg();
    let count = |page: &str, color: &str| page.matches(color).count();
    let (food, insulin) = ("#7a2fd0", "#1f3bff");

    let plain = pages(&input);
    assert!(!plain.last().unwrap().contains(food) && !plain.last().unwrap().contains("Comida"));

    input.events = vec![event(8, EventKind::Carbs, Some(45.0)), event(8, EventKind::Insulin, Some(4.0)), event(80, EventKind::Carbs, Some(9.0)), event(9, EventKind::Note, None)];
    let marked = pages(&input);
    let days = marked.last().unwrap();
    // Una en su día y otra en la leyenda; lo de fuera del periodo y las notas, no
    assert_eq!((count(days, food), count(days, insulin)), (2, 2));
    assert!(days.contains("Comida") && days.contains("Insulina") && !days.contains("Ejercicio"));

    // El ejercicio que cruza la medianoche sigue en el día siguiente, y sin duración también se ve
    let bars = |events: Vec<Event>| count(pages(&Input { events, ..input.clone() }).last().unwrap(), "#17805a");
    let one = bars(vec![event(10, EventKind::Exercise, None)]);
    assert_eq!(bars(vec![event(23, EventKind::Exercise, Some(120.0))]), one + 1);

    input.to = input.from.clone();
    assert!(pages(&input)[0].contains("Comida"), "un solo día las lleva en la primera página");
}

#[test]
fn a_summary_is_one_page() {
    let mut input = input(every_five(START, 14, |_| 120.0), "2026-06-01", "2026-06-14");
    assert_eq!(Report::new(&input).unwrap().svg().len(), 3);
    input.detail = Detail::Summary;
    assert_eq!(Report::new(&input).unwrap().svg().len(), 1);
}

#[test]
fn what_was_logged_keeps_one_decimal() {
    let w = Words { language: Language::Es, unit: Unit::MgDl };
    let text = |total| w.event(EventKind::Insulin, 3, total);
    assert_eq!([text(1109.5), text(12.0), text(0.04)], ["Insulina: 3 (1,109.5 U)", "Insulina: 3 (12 U)", "Insulina: 3"]);
}

#[test]
fn the_page_sends_this_json() {
    let input: Input = serde_json::from_str(
        r#"{"readings":[[1780272000000,100]],"from":"2026-06-01","to":"2026-06-01","now_ms":1780300000000,
        "offsets":[{"since_ms":0,"offset_ms":0}],"low":70,"high":180,"unit":"mmol/L","language":"en","detail":"summary",
        "events":[{"time_ms":1780272000000,"kind":"carbs","amount":null}]}"#,
    )
    .unwrap();
    assert_eq!(Report::new(&input).unwrap().title(), "Today, Mon, Jun 1");
}
