// SPDX-License-Identifier: GPL-3.0-or-later
package dev.dawnt.nivela.domain

import java.util.TimeZone
import kotlin.math.ceil
import kotlin.math.floor

/** Percentiles de lo que pasó a una hora del día, en mg/dL. [hour] es el centro del tramo: 0.5 va de 0 a 1 h. */
data class AgpPoint(val hour: Float, val p10: Double, val p25: Double, val p50: Double, val p75: Double, val p90: Double)

/** Con interpolación lineal, como el servidor y la web. [sorted] va de menor a mayor y no está vacío. */
internal fun percentile(sorted: DoubleArray, p: Double): Double {
    val at = p * (sorted.size - 1)
    val lo = floor(at).toInt()
    val hi = ceil(at).toInt()
    return sorted[lo] + (sorted[hi] - sorted[lo]) * (at - lo)
}

/**
 * Perfil ambulatorio (AGP): varios días superpuestos en un solo reloj de 24 h. Un punto por hora con
 * datos, igual que en la web, para que las dos gráficas coincidan.
 */
fun computeAgp(readings: List<GlucoseReading>, zone: TimeZone = TimeZone.getDefault()): List<AgpPoint> =
    readings.groupBy({ hourOfDay(it.timeMs, zone) }, { it.mgdl }).toSortedMap().map { (hour, values) ->
        val sorted = values.toDoubleArray().apply { sort() }
        AgpPoint(
            hour + 0.5f, percentile(sorted, 0.10), percentile(sorted, 0.25), percentile(sorted, 0.50),
            percentile(sorted, 0.75), percentile(sorted, 0.90),
        )
    }

/**
 * Tramos continuos del perfil: una hora sin datos lo corta. Cada tramo se alarga media hora por lado para
 * cubrir sus horas completas, y a medianoche los dos extremos coinciden.
 */
fun agpRuns(points: List<AgpPoint>): List<List<AgpPoint>> {
    if (points.isEmpty()) return emptyList()
    val midnight = if (points.first().hour == 0.5f && points.last().hour == 23.5f) middle(points.last(), points.first()) else null
    val runs = mutableListOf<MutableList<AgpPoint>>()
    for (point in points) {
        if (runs.isEmpty() || point.hour - runs.last().last().hour > 1f) runs += mutableListOf<AgpPoint>()
        runs.last() += point
    }
    return runs.map { run ->
        val start = run.first().hour - 0.5f
        val end = run.last().hour + 0.5f
        listOf((midnight.takeIf { start == 0f } ?: run.first()).copy(hour = start)) + run +
            (midnight.takeIf { end == 24f } ?: run.last()).copy(hour = end)
    }
}

private fun middle(a: AgpPoint, b: AgpPoint) =
    AgpPoint(0f, (a.p10 + b.p10) / 2, (a.p25 + b.p25) / 2, (a.p50 + b.p50) / 2, (a.p75 + b.p75) / 2, (a.p90 + b.p90) / 2)
