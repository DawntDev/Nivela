// SPDX-License-Identifier: GPL-3.0-or-later
package dev.dawnt.nivela.ui

import android.content.Context
import dev.dawnt.nivela.domain.ClinicalStats
import dev.dawnt.nivela.domain.GlucoseUnit
import dev.dawnt.nivela.domain.GlucoseZone
import dev.dawnt.nivela.domain.Goals
import dev.dawnt.nivela.domain.TargetRange
import dev.dawnt.nivela.domain.formatGlucose
import dev.dawnt.nivela.domain.zoneOf
import java.util.Locale
import kotlin.math.roundToInt
import tk.glucodata.R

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
