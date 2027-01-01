// SPDX-License-Identifier: GPL-3.0-or-later
package dev.dawnt.nivela.ui

import android.content.Context
import dev.dawnt.nivela.domain.ClinicalStats
import dev.dawnt.nivela.domain.Day
import dev.dawnt.nivela.domain.DiaryEvent
import dev.dawnt.nivela.domain.EventKind
import dev.dawnt.nivela.domain.GlucoseReading
import dev.dawnt.nivela.domain.GlucoseUnit
import dev.dawnt.nivela.domain.GlucoseZone
import dev.dawnt.nivela.domain.Goals
import dev.dawnt.nivela.domain.PartStats
import dev.dawnt.nivela.domain.TargetRange
import dev.dawnt.nivela.domain.formatGlucose
import dev.dawnt.nivela.domain.zoneMinutes
import dev.dawnt.nivela.domain.zoneOf
import dev.dawnt.nivela.domain.zoneShares
import java.util.Locale
import kotlin.math.roundToInt
import tk.glucodata.R

/** Lo que se ve en Historial, listo para compartirse como texto o como PDF. */
class Report(
    val title: String,
    /** Con varios días, sus fechas y cuántos tienen datos; null con uno solo. */
    val period: String?,
    val stats: ClinicalStats,
    val coverage: Double,
    /** Tiempo con sensor del periodo. */
    val coveredMs: Long,
    val parts: List<PartStats>,
    val events: List<DiaryEvent>,
    val unit: GlucoseUnit,
    val range: TargetRange,
    val days: List<Day>,
    val readings: List<GlucoseReading>,
)

/** «21 h 54 min», «54 min» o «3 h». */
fun Context.durationText(minutes: Int): String = when {
    minutes < 60 -> getString(R.string.nivela_minutes, minutes)
    minutes % 60 == 0 -> getString(R.string.nivela_hours, minutes / 60)
    else -> getString(R.string.nivela_duration, minutes / 60, minutes % 60)
}

/** Una cifra clínica y lo que significa. [good] es null cuando no hay una meta con que compararla. */
class MetricText(val name: String, val value: String, val amount: Double, val note: String, val goal: String? = null, val good: Boolean? = null)

fun gmiText(stats: ClinicalStats): String = String.format(Locale.US, "%.1f", stats.gmiPercent)

/**
 * Las siete cifras del periodo con su lectura clínica. Las metas son las del consenso para la mayoría de los
 * adultos; cada persona puede tener otras.
 */
fun Context.clinicalMetrics(stats: ClinicalStats, unit: GlucoseUnit, range: TargetRange): List<MetricText> {
    val fmt = { v: Double -> formatGlucose(v, unit) }
    val percent = { v: Any -> getString(R.string.nivela_percent, "$v") }
    fun glucose(name: Int, mgdl: Double): MetricText {
        val zone = zoneOf(mgdl, range)
        return MetricText(getString(name), fmt(mgdl), mgdl, unit.label, getString(zone.label), zone == GlucoseZone.InRange)
    }
    val stable = stats.cvPercent < Goals.CV
    return listOf(
        glucose(R.string.nivela_average, stats.averageMgdl),
        glucose(R.string.nivela_median, stats.medianMgdl),
        MetricText(getString(R.string.nivela_gmi), percent(gmiText(stats)), stats.gmiPercent, getString(R.string.nivela_gmi_note), getString(R.string.nivela_goal_gmi), stats.gmiPercent < Goals.GMI),
        MetricText(
            getString(R.string.nivela_cv), percent(stats.cvPercent.roundToInt()), stats.cvPercent, getString(R.string.nivela_cv_note),
            getString(if (stable) R.string.nivela_goal_cv else R.string.nivela_goal_cv_missed), stable,
        ),
        MetricText(getString(R.string.nivela_sd), fmt(stats.sdMgdl), stats.sdMgdl, "SD, ${unit.label}"),
        MetricText(getString(R.string.nivela_iqr), fmt(stats.iqrMgdl), stats.iqrMgdl, getString(R.string.nivela_iqr_note, fmt(stats.q1Mgdl), fmt(stats.q3Mgdl))),
        MetricText(getString(R.string.nivela_min_max), "${fmt(stats.minMgdl)}–${fmt(stats.maxMgdl)}", stats.maxMgdl, unit.label),
    )
}

/** «Carbohidratos» y «12 (180 g)»: cuántos registros de cada tipo y su total. */
fun Context.eventTotals(events: List<DiaryEvent>, unit: GlucoseUnit): List<Pair<String, String>> = EventKind.entries.mapNotNull { kind ->
    val some = events.filter { it.kind == kind }
    if (some.isEmpty()) return@mapNotNull null
    // Sumar gramos, unidades y minutos tiene sentido; sumar glucosas de glucómetro, no
    val total = if (kind == EventKind.Fingerstick || kind == EventKind.Note) null else some.sumOf { it.amount ?: 0.0 }.takeIf { it > 0 }
    getString(kind.label) to if (total == null) "${some.size}" else "${some.size} (${plain(total)} ${kind.unitLabel(unit)})"
}

fun Context.reportText(report: Report): String = buildString {
    val stats = report.stats
    val unit = report.unit
    val fmt = { v: Double -> formatGlucose(v, unit) }
    val percent = { v: Any -> getString(R.string.nivela_percent, "$v") }
    fun line(name: String, value: String) = appendLine("$name: $value")

    appendLine(getString(R.string.nivela_report_title))
    appendLine(report.title.sentence())
    report.period?.let(::appendLine)
    appendLine()
    line(getString(R.string.nivela_target), "${fmt(report.range.low.toDouble())}–${fmt(report.range.high.toDouble())} ${unit.label}")
    val minutes = zoneMinutes(stats, report.coveredMs)
    for (share in zoneShares(stats).asReversed()) line(getString(share.zone.label), "${percent(share.whole)} (${durationText(minutes[share.zone.ordinal])})")
    appendLine()
    line(getString(R.string.nivela_average), "${fmt(stats.averageMgdl)} ${unit.label}")
    line(getString(R.string.nivela_median), "${fmt(stats.medianMgdl)} ${unit.label}")
    line(getString(R.string.nivela_gmi), percent(gmiText(stats)))
    line(getString(R.string.nivela_cv_long), percent(stats.cvPercent.roundToInt()))
    line("${getString(R.string.nivela_sd)} (SD)", "${fmt(stats.sdMgdl)} ${unit.label}")
    line("${getString(R.string.nivela_iqr)} (IQR)", "${fmt(stats.iqrMgdl)} ${unit.label}")
    line(getString(R.string.nivela_min_max), "${fmt(stats.minMgdl)}–${fmt(stats.maxMgdl)} ${unit.label}")
    line(getString(R.string.nivela_time_with_sensor), percent((report.coverage * 100).roundToInt()))
    appendLine()
    appendLine(getString(R.string.nivela_pattern))
    for ((part, s) in report.parts) line(
        "${getString(part.label)} (${part.hours} h)",
        if (s == null) getString(R.string.nivela_no_data)
        else getString(R.string.nivela_event_amount, "${fmt(s.averageMgdl)} ${unit.label}", getString(R.string.nivela_percent_in_range, zoneShares(s)[2].whole)),
    )
    val totals = eventTotals(report.events, unit)
    if (totals.isNotEmpty()) {
        appendLine()
        appendLine(getString(R.string.nivela_report_events))
        for ((name, total) in totals) line(name, total)
    }
    appendLine()
    append(getString(R.string.nivela_report_note))
}
