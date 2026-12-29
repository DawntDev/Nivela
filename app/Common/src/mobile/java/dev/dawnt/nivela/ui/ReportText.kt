// SPDX-License-Identifier: GPL-3.0-or-later
package dev.dawnt.nivela.ui

import android.content.Context
import dev.dawnt.nivela.domain.ClinicalStats
import dev.dawnt.nivela.domain.DiaryEvent
import dev.dawnt.nivela.domain.EventKind
import dev.dawnt.nivela.domain.GlucoseUnit
import dev.dawnt.nivela.domain.PartStats
import dev.dawnt.nivela.domain.TargetRange
import dev.dawnt.nivela.domain.formatGlucose
import dev.dawnt.nivela.domain.zoneShares
import java.util.Locale
import kotlin.math.roundToInt
import tk.glucodata.R

/** Lo que se ve en Historial, listo para pegarse en un mensaje. */
class Report(
    val title: String,
    /** Con varios días, sus fechas y cuántos tienen datos; null con uno solo. */
    val period: String?,
    val stats: ClinicalStats,
    val coverage: Double,
    val parts: List<PartStats>,
    val events: List<DiaryEvent>,
    val unit: GlucoseUnit,
    val range: TargetRange,
)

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
    for (share in zoneShares(stats).asReversed()) line(getString(share.zone.label), percent(share.whole))
    appendLine()
    line(getString(R.string.nivela_average), "${fmt(stats.averageMgdl)} ${unit.label}")
    line(getString(R.string.nivela_gmi), percent(String.format(Locale.US, "%.1f", stats.gmiPercent)))
    line(getString(R.string.nivela_cv_long), percent(stats.cvPercent.roundToInt()))
    line(getString(R.string.nivela_min_max), "${fmt(stats.minMgdl)}–${fmt(stats.maxMgdl)} ${unit.label}")
    line(getString(R.string.nivela_time_with_sensor), percent((report.coverage * 100).roundToInt()))
    appendLine()
    appendLine(getString(R.string.nivela_pattern))
    for ((part, s) in report.parts) line(
        "${getString(part.label)} (${part.hours} h)",
        if (s == null) getString(R.string.nivela_no_data)
        else getString(R.string.nivela_event_amount, "${fmt(s.averageMgdl)} ${unit.label}", getString(R.string.nivela_percent_in_range, zoneShares(s)[2].whole)),
    )
    if (report.events.isNotEmpty()) {
        appendLine()
        appendLine(getString(R.string.nivela_report_events))
        for (kind in EventKind.entries) {
            val some = report.events.filter { it.kind == kind }
            if (some.isEmpty()) continue
            // Sumar gramos, unidades y minutos tiene sentido; sumar glucosas de glucómetro, no
            val total = if (kind == EventKind.Fingerstick || kind == EventKind.Note) null else some.sumOf { it.amount ?: 0.0 }.takeIf { it > 0 }
            line(getString(kind.label), if (total == null) "${some.size}" else "${some.size} (${plain(total)} ${kind.unitLabel(unit)})")
        }
    }
    appendLine()
    append(getString(R.string.nivela_report_note))
}
