// SPDX-License-Identifier: GPL-3.0-or-later
//! Los textos del reporte, cada uno en español e inglés, uno junto al otro.

use crate::analysis::{Analysis, Comparison, Stats};
use crate::calendar::weekday;
use crate::{EventKind, Language, Unit};
use chrono::{Datelike, NaiveDate};

/// El factor de la app (el del motor de Juggluco), para que el reporte diga lo mismo que la pantalla.
const MGDL_PER_MMOL: f64 = 18.0;

#[derive(Clone, Copy, Debug)]
pub struct Words {
    pub language: Language,
    pub unit: Unit,
}

const DAYS: [[&str; 7]; 2] = [["lun", "mar", "mié", "jue", "vie", "sáb", "dom"], ["Mon", "Tue", "Wed", "Thu", "Fri", "Sat", "Sun"]];
const LONG_DAYS: [[&str; 7]; 2] = [
    ["Lunes", "Martes", "Miércoles", "Jueves", "Viernes", "Sábado", "Domingo"],
    ["Monday", "Tuesday", "Wednesday", "Thursday", "Friday", "Saturday", "Sunday"],
];
const MONTHS: [[&str; 12]; 2] = [
    ["ene", "feb", "mar", "abr", "may", "jun", "jul", "ago", "sep", "oct", "nov", "dic"],
    ["Jan", "Feb", "Mar", "Apr", "May", "Jun", "Jul", "Aug", "Sep", "Oct", "Nov", "Dec"],
];

impl Words {
    fn l(&self, es: &'static str, en: &'static str) -> &'static str {
        if self.spanish() { es } else { en }
    }

    fn spanish(&self) -> bool {
        self.language == Language::Es
    }

    pub fn code(&self) -> &'static str {
        self.l("es", "en")
    }

    // --- Cifras

    pub fn unit(&self) -> &'static str {
        match self.unit {
            Unit::MgDl => "mg/dL",
            Unit::MmolL => "mmol/L",
        }
    }

    pub fn glucose(&self, mgdl: f64) -> String {
        match self.unit {
            Unit::MgDl => format!("{}", mgdl.round() as i64),
            Unit::MmolL => format!("{:.1}", mgdl / MGDL_PER_MMOL),
        }
    }

    pub fn with_unit(&self, mgdl: f64) -> String {
        format!("{} {}", self.glucose(mgdl), self.unit())
    }

    pub fn percent(&self, value: impl std::fmt::Display) -> String {
        if self.spanish() { format!("{value} %") } else { format!("{value}%") }
    }

    pub fn rounded(&self, percent: f64) -> String {
        self.percent(percent.round() as i64)
    }

    /// Un entero de [`Stats::whole`]. Lo poco que se redondea a cero no es lo mismo que nada.
    pub fn whole(&self, whole: u32, exact: f64) -> String {
        if whole == 0 && exact > 0.0 { format!("<{}", self.percent(1)) } else { self.percent(whole) }
    }

    pub fn tenths(&self, percent: f64) -> String {
        self.percent(format!("{percent:.1}"))
    }

    pub fn thousands(&self, value: usize) -> String {
        let digits = value.to_string();
        let mut out = String::new();
        for (i, c) in digits.chars().enumerate() {
            if i > 0 && (digits.len() - i) % 3 == 0 {
                out.push(',');
            }
            out.push(c);
        }
        out
    }

    pub fn duration(&self, minutes: i64) -> String {
        match (minutes / 60, minutes % 60) {
            (0, m) => format!("{m} min"),
            (h, 0) => format!("{h} h"),
            (h, m) => format!("{h} h {m} min"),
        }
    }

    // --- Fechas

    fn month(&self, date: NaiveDate) -> &'static str {
        MONTHS[self.language as usize][date.month0() as usize]
    }

    /// «29 dic» o «Dec 29».
    pub fn date(&self, date: NaiveDate) -> String {
        if self.spanish() { format!("{} {}", date.day(), self.month(date)) } else { format!("{} {}", self.month(date), date.day()) }
    }

    /// «lun 29 dic» o «Mon, Dec 29».
    pub fn day(&self, date: NaiveDate) -> String {
        let name = DAYS[self.language as usize][weekday(date)];
        if self.spanish() { format!("{name} {}", self.date(date)) } else { format!("{name}, {}", self.date(date)) }
    }

    pub fn weekday(&self, day: usize) -> &'static str {
        LONG_DAYS[self.language as usize][day]
    }

    pub fn span(&self, from: NaiveDate, to: NaiveDate) -> String {
        let year = |d: NaiveDate| if self.spanish() { format!("{} {}", self.date(d), d.year()) } else { format!("{}, {}", self.date(d), d.year()) };
        if from == to {
            year(from)
        } else if from.year() == to.year() {
            format!("{} – {}", self.date(from), year(to))
        } else {
            format!("{} – {}", year(from), year(to))
        }
    }

    /// «mié 24 dic, vie 26 dic y lun 29 dic». Con muchos, los más recientes y cuántos más hay.
    pub fn days(&self, dates: &[NaiveDate]) -> String {
        let and = self.l("y", "and");
        let shown: Vec<String> = dates.iter().rev().take(4).rev().map(|d| self.day(*d)).collect();
        let separator = self.l(", ", "; ");
        let more = dates.len() - shown.len();
        if more > 0 {
            format!("{} {and} {more} {}", shown.join(separator), if more == 1 { self.l("día más", "more day") } else { self.l("días más", "more days") })
        } else if let [first @ .., last] = &shown[..] {
            if first.is_empty() { last.clone() } else { format!("{} {and} {last}", first.join(separator)) }
        } else {
            String::new()
        }
    }

    // --- Encabezado

    pub fn report(&self) -> &'static str {
        self.l("Reporte de glucosa", "Glucose report")
    }

    pub fn page(&self, page: usize, of: usize) -> String {
        if self.spanish() { format!("Página {page} de {of}") } else { format!("Page {page} of {of}") }
    }

    pub fn title(&self, a: &Analysis) -> String {
        let count = a.days.len();
        match (a.current, count) {
            (true, 1) => format!("{}, {}", self.l("Hoy", "Today"), self.day(a.to)),
            (true, _) => if self.spanish() { format!("Últimos {count} días") } else { format!("Last {count} days") },
            (false, 1) => capital(&self.day(a.to)),
            _ => self.span(a.from, a.to),
        }
    }

    pub fn created(&self, when: &str) -> String {
        format!("{} {when}", self.l("Generado el", "Created"))
    }

    /// Las fechas o los días que son, y cuántos tienen lecturas si falta alguno.
    pub fn period(&self, a: &Analysis) -> String {
        let (count, data) = (a.days.len(), a.with_data());
        let what = if a.current || count == 1 { self.span(a.from, a.to) } else if self.spanish() { format!("{count} días") } else { format!("{count} days") };
        if data == count {
            what
        } else if self.spanish() {
            format!("{what} ({data} con datos)")
        } else {
            format!("{what} ({data} with data)")
        }
    }

    pub fn target(&self, a: &Analysis) -> String {
        format!("{} {}–{} {}", self.l("Rango objetivo:", "Target range:"), self.glucose(a.low), self.glucose(a.high), self.unit())
    }

    // --- Tiempo en rango

    pub fn in_range_line(&self, low: f64, high: f64) -> String {
        let (low, high, unit) = (self.glucose(low), self.glucose(high), self.unit());
        if self.spanish() { format!("del tiempo en rango, entre {low} y {high} {unit}") } else { format!("of the time in range, {low} to {high} {unit}") }
    }

    /// «6 puntos más que los 14 días anteriores». Resta las cifras que se ven, no los decimales.
    pub fn change(&self, a: &Analysis, previous: &Comparison) -> (i64, String) {
        let change = i64::from(a.stats.whole()[2]) - i64::from(previous.stats.whole()[2]);
        let count = a.days.len();
        let points = change.abs();
        let text = if self.spanish() {
            let before = if count == 1 { "el día anterior".into() } else { format!("los {count} días anteriores") };
            match change {
                0 => format!("Igual que {before}"),
                _ => format!("{points} {} {} que {before}", if points == 1 { "punto" } else { "puntos" }, if change > 0 { "más" } else { "menos" }),
            }
        } else {
            let before = if count == 1 { "the day before".into() } else { format!("the previous {count} days") };
            match change {
                0 => format!("Same as {before}"),
                _ => format!("{points} {} {} than {before}", if points == 1 { "point" } else { "points" }, if change > 0 { "more" } else { "less" }),
            }
        };
        (change, text)
    }

    pub fn zone(&self, zone: usize) -> &'static str {
        [
            self.l("Muy baja", "Very low"),
            self.l("Baja", "Low"),
            self.l("En rango", "In range"),
            self.l("Alta", "High"),
            self.l("Muy alta", "Very high"),
        ][zone]
    }

    pub fn below(&self, mgdl: f64) -> String {
        format!("{} {}", self.l("Menos de", "Below"), self.glucose(mgdl))
    }

    pub fn above(&self, mgdl: f64) -> String {
        format!("{} {}", self.l("Más de", "Above"), self.glucose(mgdl))
    }

    pub fn from_to(&self, low: f64, high: f64) -> String {
        if self.spanish() { format!("De {} a {}", self.glucose(low), self.glucose(high)) } else { format!("{} to {}", self.glucose(low), self.glucose(high)) }
    }

    pub fn goal(&self, limit: f64, above: bool) -> String {
        format!("{} {}{}", self.l("Meta", "Goal"), if above { ">" } else { "<" }, self.percent(limit))
    }

    // --- Cifras clínicas

    pub fn average(&self) -> &'static str {
        self.l("Promedio", "Average")
    }

    pub fn median(&self) -> &'static str {
        self.l("Mediana", "Median")
    }

    pub fn gmi_note(&self) -> &'static str {
        self.l("HbA1c estimada", "Estimated HbA1c")
    }

    pub fn variability(&self) -> &'static str {
        self.l("Variabilidad, CV", "Variability, CV")
    }

    pub fn stable(&self, yes: bool) -> String {
        let limit = self.percent(36);
        if yes { format!("{} <{limit}", self.l("Estable", "Stable")) } else { format!("{} {limit}", self.l("Variable, desde", "Variable, from")) }
    }

    pub fn sd(&self) -> &'static str {
        self.l("Desviación estándar", "Standard deviation")
    }

    pub fn iqr(&self) -> &'static str {
        self.l("Mitad central, IQR", "Middle half, IQR")
    }

    pub fn iqr_note(&self, s: &Stats) -> String {
        if self.spanish() { format!("De {} a {} {}", self.glucose(s.q1), self.glucose(s.q3), self.unit()) } else { format!("{} to {} {}", self.glucose(s.q1), self.glucose(s.q3), self.unit()) }
    }

    pub fn min_max(&self) -> &'static str {
        self.l("Mínima y máxima", "Lowest and highest")
    }

    pub fn sensor_time(&self) -> &'static str {
        self.l("Tiempo con sensor", "Time with sensor")
    }

    pub fn readings(&self, count: usize) -> String {
        format!("{} {}", self.thousands(count), if count == 1 { self.l("lectura", "reading") } else { self.l("lecturas", "readings") })
    }

    // --- Gráfica

    pub fn profile(&self) -> &'static str {
        self.l("Perfil de 24 horas", "24-hour profile")
    }

    pub fn curve(&self) -> &'static str {
        self.l("Curva del día", "Curve of the day")
    }

    pub fn legend(&self) -> [&'static str; 3] {
        [self.l("Mediana", "Median"), self.l("La mitad", "Half"), self.l("8 de cada 10", "8 out of 10")]
    }

    pub fn marked(&self, kind: EventKind) -> &'static str {
        match kind {
            EventKind::Carbs => self.l("Comida", "Food"),
            EventKind::Insulin => self.l("Insulina", "Insulin"),
            _ => self.l("Ejercicio", "Exercise"),
        }
    }

    // --- Episodios

    pub fn lows(&self) -> String {
        format!("{} {}", self.l("Bajas, menos de", "Lows, below"), self.with_unit(crate::analysis::LOW))
    }

    pub fn highs(&self) -> String {
        format!("{} {}", self.l("Altas, más de", "Highs, above"), self.with_unit(crate::analysis::HIGH))
    }

    pub fn episodes(&self, count: usize) -> &'static str {
        if count == 1 { self.l("episodio", "episode") } else { self.l("episodios", "episodes") }
    }

    pub fn longest(&self, minutes: i64) -> String {
        format!("{} {}", self.l("La más larga:", "Longest:"), self.duration(minutes))
    }

    /// «de madrugada».
    fn during(&self, part: usize) -> &'static str {
        [
            self.l("de madrugada", "overnight"),
            self.l("por la mañana", "in the morning"),
            self.l("por la tarde", "in the afternoon"),
            self.l("por la noche", "in the evening"),
        ][part]
    }

    pub fn most_in(&self, part: usize, count: usize) -> String {
        format!("{count} {}, {}", self.during(part), self.part_hours(part))
    }

    pub fn went_below(&self, count: usize, mgdl: f64) -> String {
        let verb = if count == 1 { self.l("bajó de", "went below") } else { self.l("bajaron de", "went below") };
        format!("{count} {verb} {}", self.glucose(mgdl))
    }

    pub fn went_above(&self, count: usize, mgdl: f64) -> String {
        let verb = if count == 1 { self.l("pasó de", "went above") } else { self.l("pasaron de", "went above") };
        format!("{count} {verb} {}", self.glucose(mgdl))
    }

    pub fn none(&self) -> &'static str {
        self.l("Ninguna de 15 min o más", "None of 15 min or more")
    }

    // --- Franjas y registros

    pub fn parts(&self) -> &'static str {
        self.l("Por franja horaria", "By time of day")
    }

    pub fn part(&self, part: usize) -> &'static str {
        [self.l("Madrugada", "Overnight"), self.l("Mañana", "Morning"), self.l("Tarde", "Afternoon"), self.l("Noche", "Evening")][part]
    }

    pub fn part_hours(&self, part: usize) -> String {
        format!("{:02}–{:02} h", part * 6, part * 6 + 6)
    }

    pub fn share_in_range(&self, whole: u32) -> String {
        format!("{} {}", self.percent(whole), self.l("en rango", "in range"))
    }

    pub fn no_data(&self) -> &'static str {
        self.l("Sin datos", "No data")
    }

    pub fn logged(&self) -> &'static str {
        self.l("Registros", "Log")
    }

    pub fn event(&self, kind: EventKind, count: usize, total: f64) -> String {
        let (name, unit) = match kind {
            EventKind::Carbs => (self.l("Carbohidratos", "Carbs"), "g"),
            EventKind::Insulin => (self.l("Insulina", "Insulin"), "U"),
            EventKind::Exercise => (self.l("Ejercicio", "Exercise"), "min"),
            EventKind::Fingerstick => (self.l("Glucómetro", "Meter"), ""),
            EventKind::Note => (self.l("Notas", "Notes"), ""),
        };
        let tenths = (total * 10.0).round() as usize;
        let mut amount = self.thousands(tenths / 10);
        if tenths % 10 > 0 {
            amount += &format!(".{}", tenths % 10);
        }
        if tenths > 0 { format!("{name}: {count} ({amount} {unit})") } else { format!("{name}: {count}") }
    }

    // --- Patrones

    pub fn patterns(&self) -> &'static str {
        self.l("Patrones", "Patterns")
    }

    pub fn repeats(&self) -> &'static str {
        self.l("Lo que se repite", "What repeats")
    }

    pub fn nothing_repeats(&self) -> &'static str {
        self.l("No hay un patrón claro en este periodo.", "There is no clear pattern in this period.")
    }

    pub fn few_days(&self) -> &'static str {
        self.l("Con 14 días o más, los patrones son más confiables.", "Patterns are more reliable with 14 days or more.")
    }

    pub fn severe_lows(&self, count: usize) -> String {
        let limit = self.with_unit(crate::analysis::VERY_LOW);
        match (self.spanish(), count) {
            (true, 1) => format!("Hubo 1 baja de menos de {limit}"),
            (true, _) => format!("Hubo {count} bajas de menos de {limit}"),
            (false, 1) => format!("There was 1 low below {limit}"),
            (false, _) => format!("There were {count} lows below {limit}"),
        }
    }

    pub fn lows_in(&self, part: usize, count: usize, of: usize) -> String {
        let during = self.during(part);
        match (self.spanish(), count == of) {
            (true, true) => format!("Las {of} bajas empezaron {during}"),
            (true, false) => format!("{count} de las {of} bajas empezaron {during}"),
            (false, true) => format!("All {of} lows started {during}"),
            (false, false) => format!("{count} of the {of} lows started {during}"),
        }
    }

    pub fn high_in(&self, part: usize, share: f64, limit: f64) -> String {
        let (share, limit) = (self.rounded(share), self.with_unit(limit));
        let during = self.during(part);
        if self.spanish() {
            format!("{}, el {share} del tiempo pasa de {limit}", capital(during))
        } else {
            format!("{}, {share} of the time is above {limit}", capital(during))
        }
    }

    pub fn high_proof(&self, overall: f64) -> String {
        format!("{} {}", self.l("En todo el día es el", "For the whole day it is"), self.rounded(overall))
    }

    pub fn dawn_rise(&self, rise: f64) -> String {
        let rise = self.with_unit(rise);
        if self.spanish() { format!("Al amanecer la glucosa sube unos {rise}") } else { format!("Glucose rises about {rise} at dawn") }
    }

    pub fn dawn_proof(&self, risen: usize, nights: usize) -> String {
        let least = self.with_unit(20.0);
        if self.spanish() { format!("Subió {least} o más en {risen} de {nights} noches") } else { format!("It rose {least} or more on {risen} of {nights} nights") }
    }

    pub fn changed(&self, a: &Analysis) -> String {
        let (_, change) = self.change(a, a.previous.as_ref().expect("hay con qué comparar"));
        format!("{} {change}", self.l("Tiempo en rango:", "Time in range:"))
    }

    pub fn changed_proof(&self, previous: &Comparison, now: &Stats) -> String {
        let (before, now) = (self.percent(previous.stats.whole()[2]), self.percent(now.whole()[2]));
        if self.spanish() { format!("Del {before} al {now}") } else { format!("From {before} to {now}") }
    }

    pub fn weekend(&self, worse: bool) -> String {
        if worse {
            self.l("El fin de semana hay menos tiempo en rango", "There is less time in range on weekends")
        } else {
            self.l("El fin de semana hay más tiempo en rango", "There is more time in range on weekends")
        }
        .into()
    }

    pub fn weekend_proof(&self, free: f64, work: f64) -> String {
        let (free, work) = (self.rounded(free), self.rounded(work));
        if self.spanish() { format!("{free} en sábado y domingo, {work} entre semana") } else { format!("{free} on Saturday and Sunday, {work} on weekdays") }
    }

    pub fn unstable(&self) -> String {
        self.l("La glucosa sube y baja mucho", "Glucose goes up and down a lot").into()
    }

    pub fn unstable_proof(&self, cv: f64) -> String {
        let (cv, goal) = (self.rounded(cv), self.percent(36));
        if self.spanish() { format!("CV de {cv}; se considera estable por debajo de {goal}") } else { format!("CV of {cv}; below {goal} is considered stable") }
    }

    pub fn best(&self, date: NaiveDate, stats: &Stats) -> String {
        let share = self.share_in_range(stats.whole()[2]);
        if self.spanish() { format!("Mejor día: {}, con {share}", self.day(date)) } else { format!("Best day: {}, with {share}", self.day(date)) }
    }

    pub fn best_proof(&self, stats: &Stats) -> String {
        format!("{} {}", self.l("Promedio de", "Average of"), self.with_unit(stats.average))
    }

    pub fn by_hour(&self) -> &'static str {
        self.l("Zonas por hora", "Zones by hour")
    }

    pub fn by_weekday(&self) -> &'static str {
        self.l("La semana, hora por hora", "The week, hour by hour")
    }

    pub fn day_count(&self, days: usize) -> String {
        format!("{days} {}", if days == 1 { self.l("día", "day") } else { self.l("días", "days") })
    }

    /// Qué significa el punto del mapa de la semana.
    pub fn low_started(&self) -> &'static str {
        self.l("Empezó una baja", "A low started")
    }

    /// El nombre de un color del mapa: todo lo que hay entre dos promedios.
    pub fn band(&self, from: Option<f64>, to: Option<f64>) -> String {
        match (from, to) {
            (Some(from), Some(to)) => format!("{}–{}", self.glucose(from), self.glucose(to)),
            (Some(from), None) => format!(">{}", self.glucose(from)),
            (None, to) => format!("<{}", self.glucose(to.unwrap_or(0.0))),
        }
    }

    pub fn week_parts(&self) -> [&'static str; 2] {
        [self.l("Sáb y dom", "Sat and Sun"), self.l("Lun a vie", "Mon to Fri")]
    }

    pub fn dawn(&self) -> &'static str {
        self.l("Cambio al amanecer", "Change at dawn")
    }

    pub fn dawn_note(&self) -> &'static str {
        self.l("De las 2–4 h a las 6–7 h", "From 2–4 h to 6–7 h")
    }

    pub fn tight(&self) -> &'static str {
        self.l("Rango estrecho", "Tight range")
    }

    pub fn tight_note(&self) -> String {
        format!("{} {}", self.from_to(crate::analysis::LOW, crate::analysis::TIGHT), self.unit())
    }

    pub fn best_day(&self) -> &'static str {
        self.l("Mejor día", "Best day")
    }

    pub fn versus(&self) -> &'static str {
        self.l("Comparado con el periodo anterior", "Compared with the previous period")
    }

    pub fn before(&self) -> &'static str {
        self.l("Antes", "Before")
    }

    pub fn now(&self) -> &'static str {
        self.l("Ahora", "Now")
    }

    pub fn difference(&self) -> &'static str {
        self.l("Cambio", "Change")
    }

    pub fn not_comparable(&self) -> &'static str {
        self.l("No hay suficientes lecturas del periodo anterior para comparar.", "There are not enough readings from the previous period to compare.")
    }

    pub fn points(&self, change: i64) -> String {
        let unit = if change.abs() == 1 { self.l("punto", "point") } else { self.l("puntos", "points") };
        if change == 0 { self.same().into() } else { format!("{}{} {unit}", if change > 0 { '+' } else { '−' }, change.abs()) }
    }

    pub fn same(&self) -> &'static str {
        self.l("igual", "same")
    }

    /// Un cambio de glucosa con su signo, o «igual» si no se nota en la cifra que se enseña.
    pub fn glucose_change(&self, now: f64, before: f64) -> String {
        let shown = |v: f64| match self.unit {
            Unit::MgDl => v.round(),
            Unit::MmolL => (v / MGDL_PER_MMOL * 10.0).round() / 10.0,
        };
        let change = shown(now) - shown(before);
        if change.abs() < 0.05 {
            return self.same().into();
        }
        let size = match self.unit {
            Unit::MgDl => format!("{:.0}", change.abs()),
            Unit::MmolL => format!("{:.1}", change.abs()),
        };
        format!("{}{size}", if change > 0.0 { '+' } else { '−' })
    }

    pub fn in_range(&self) -> &'static str {
        self.l("En rango", "In range")
    }

    // --- Cada día

    pub fn day_by_day(&self) -> &'static str {
        self.l("Día por día", "Day by day")
    }

    // --- Pie

    pub fn note(&self) -> &'static str {
        self.l("Informativo. No sustituye el consejo de tu equipo médico.", "For information only. It does not replace the advice of your care team.")
    }

    pub fn method(&self) -> String {
        self.l(
            "Metas generales para adultos; tu equipo médico puede darte otras. Una baja o alta cuenta desde 15 min.",
            "General goals for adults; your care team may give you others. A low or high counts from 15 min.",
        )
        .into()
    }
}

pub fn capital(text: &str) -> String {
    let mut chars = text.chars();
    chars.next().map_or(String::new(), |c| c.to_uppercase().chain(chars).collect())
}
