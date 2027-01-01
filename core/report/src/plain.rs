// SPDX-License-Identifier: GPL-3.0-or-later
//! El reporte como mensaje de texto.

use crate::analysis::{CV_GOAL, VERY_HIGH, VERY_LOW};
use crate::words::capital;
use crate::Report;

pub fn text(report: &Report) -> String {
    let (a, w) = (&report.analysis, &report.words);
    let st = &a.stats;
    let whole = st.whole();
    let mut out = vec![w.report().to_string(), report.title(), w.period(a), w.target(a), String::new()];
    let mut line = |name: &str, value: String| out.push(if value.is_empty() { name.into() } else { format!("{name}: {value}") });

    for zone in (0..whole.len()).rev() {
        line(w.zone(zone), w.whole(whole[zone], st.zones[zone]));
    }
    if let Some(previous) = &a.previous {
        line(&w.change(a, previous).1, String::new());
    }
    line("", String::new());
    line(w.average(), w.with_unit(st.average));
    line(w.median(), w.with_unit(st.median));
    line("GMI", w.tenths(st.gmi));
    line(w.variability(), format!("{} ({})", w.rounded(st.cv), w.stable(st.cv.round() < CV_GOAL).to_lowercase()));
    line(w.sd(), w.with_unit(st.sd));
    line(w.min_max(), format!("{}–{}", w.glucose(st.min), w.with_unit(st.max)));
    line(w.sensor_time(), w.rounded(a.coverage * 100.0));
    line("", String::new());

    for (name, episodes, severe) in [(w.lows(), &a.lows, w.went_below(a.lows.severe, VERY_LOW)), (w.highs(), &a.highs, w.went_above(a.highs.severe, VERY_HIGH))] {
        let mut facts = vec![episodes.all.len().to_string()];
        facts.extend(episodes.longest().map(|e| w.longest(e.minutes).to_lowercase()));
        facts.extend((episodes.severe > 0).then_some(severe));
        line(&name, facts.join("; "));
    }
    line("", String::new());
    line(w.parts(), String::new());
    for (i, part) in a.parts.iter().enumerate() {
        let value = part.stats.as_ref().map_or(w.no_data().into(), |s| format!("{}, {}", w.with_unit(s.average), w.share_in_range(s.whole()[2])));
        line(&format!("{} ({})", w.part(i), w.part_hours(i)), value);
    }
    if !report.findings.is_empty() {
        line("", String::new());
        line(w.repeats(), String::new());
        for finding in &report.findings {
            line(&format!("- {}. {}", finding.text, capital(&finding.proof)), String::new());
        }
    }
    if !a.events.is_empty() {
        line("", String::new());
        line(w.logged(), String::new());
        for (kind, count, total) in &a.events {
            line(&w.event(*kind, *count, *total), String::new());
        }
    }
    line("", String::new());
    line(w.note(), String::new());
    out.join("\n")
}
