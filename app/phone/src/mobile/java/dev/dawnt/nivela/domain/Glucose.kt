// SPDX-License-Identifier: GPL-3.0-or-later
package dev.dawnt.nivela.domain

import java.util.Locale
import kotlin.math.abs
import kotlin.math.floor
import kotlin.math.roundToInt
import kotlin.math.sqrt

/*
 * Equivalente en Kotlin de web/src/lib/glucose.ts y RangeBar.tsx. Kotlin puro, sin Android: es lo que
 * sustituirá nivela-core (UniFFI), y los tests fijan los mismos límites y fórmulas que la web.
 */

/**
 * El factor del motor de Juggluco (Applic.mgdLmult), no el 18.0182 de la web: así la pantalla enseña la
 * misma cifra que la notificación, el widget y el reloj. Entre uno y otro cambia, a veces, una décima.
 */
const val MGDL_PER_MMOL = 18.0

enum class GlucoseUnit(val label: String) { MgDl("mg/dL"), MmolL("mmol/L") }

data class GlucoseReading(val timeMs: Long, val mgdl: Double)

/** Rangos del consenso internacional de monitoreo continuo (Battelino et al., 2019), en mg/dL. */
object Standard {
    const val VERY_LOW = 54.0
    const val LOW = 70.0
    const val HIGH = 180.0
    const val VERY_HIGH = 250.0
}

/** Rango objetivo elegido en Ajustes, en mg/dL. No cambia cuándo suenan las alarmas. */
data class TargetRange(val low: Int = 70, val high: Int = 180) {
    companion object {
        val Standard = TargetRange()
        val Tight = TargetRange(70, 140)
        val LOW_LIMITS = 65..100
        val HIGH_LIMITS = 130..200
    }
}

enum class GlucoseZone { VeryLow, Low, InRange, High, VeryHigh }

fun zoneOf(mgdl: Double, range: TargetRange = TargetRange.Standard): GlucoseZone = when {
    mgdl < Standard.VERY_LOW -> GlucoseZone.VeryLow
    mgdl < range.low -> GlucoseZone.Low
    mgdl <= range.high -> GlucoseZone.InRange
    mgdl <= Standard.VERY_HIGH -> GlucoseZone.High
    else -> GlucoseZone.VeryHigh
}

/** [angle] en grados, con 0 hacia la derecha y positivo hacia abajo. */
enum class Trend(val angle: Float, val double: Boolean = false) {
    DoubleUp(-90f, true),
    Up(-90f),
    SlightUp(-45f),
    Flat(0f),
    SlightDown(45f),
    Down(90f),
    DoubleDown(90f, true),
    None(0f),
}

fun trendOf(mgdlPerMinute: Float?): Trend = when {
    mgdlPerMinute == null || !mgdlPerMinute.isFinite() -> Trend.None
    mgdlPerMinute >= 3f -> Trend.DoubleUp
    mgdlPerMinute >= 2f -> Trend.Up
    mgdlPerMinute >= 1f -> Trend.SlightUp
    mgdlPerMinute <= -3f -> Trend.DoubleDown
    mgdlPerMinute <= -2f -> Trend.Down
    mgdlPerMinute <= -1f -> Trend.SlightDown
    else -> Trend.Flat
}

fun formatGlucose(mgdl: Double, unit: GlucoseUnit): String = when {
    !mgdl.isFinite() -> "--"
    unit == GlucoseUnit.MmolL -> String.format(Locale.US, "%.1f", mgdl / MGDL_PER_MMOL)
    else -> mgdl.roundToInt().toString()
}

/** Cambio con signo y unidad; null si se redondea a cero. */
fun formatDelta(deltaMgdl: Double, unit: GlucoseUnit): String? {
    if (deltaMgdl.roundToInt() == 0) return null
    val sign = if (deltaMgdl > 0) "+" else ""
    return "$sign${formatGlucose(deltaMgdl, unit)} ${unit.label}"
}

/** Sin lectura en este tiempo, el número ya no se presenta como actual. */
const val STALE_MS = 15 * 60_000L

fun isStale(latest: GlucoseReading?, nowMs: Long): Boolean = latest == null || nowMs - latest.timeMs > STALE_MS

/**
 * Cambio frente a la lectura de hace unos 5 minutos. Hay sensores que envían cada minuto; comparar
 * con la lectura inmediata anterior enseñaría sobre todo ruido.
 */
fun recentDelta(readings: List<GlucoseReading>): Double? {
    val last = readings.lastOrNull() ?: return null
    val target = last.timeMs - 5 * 60_000L
    val previous = readings.asReversed().asSequence().drop(1)
        .takeWhile { last.timeMs - it.timeMs <= 10 * 60_000L }
        .filter { last.timeMs - it.timeMs >= 3 * 60_000L }
        .minByOrNull { abs(it.timeMs - target) } ?: return null
    return last.mgdl - previous.mgdl
}

data class ClinicalStats(
    val count: Int,
    val averageMgdl: Double,
    val sdMgdl: Double,
    /** Coeficiente de variación, en %. */
    val cvPercent: Double,
    /** Indicador de gestión de glucosa (Bergenstal et al., 2018), en %. */
    val gmiPercent: Double,
    /** Porcentaje de lecturas por zona, en el orden de [GlucoseZone]. */
    val zonePercent: List<Double>,
    val minMgdl: Double,
    val maxMgdl: Double,
    val medianMgdl: Double,
    /** Cuartiles: la mitad central de las lecturas cae entre los dos. */
    val q1Mgdl: Double,
    val q3Mgdl: Double,
    /** Lecturas por zona, en el orden de [GlucoseZone]. */
    val zoneCount: List<Int>,
) {
    /** Rango intercuartil. */
    val iqrMgdl: Double get() = q3Mgdl - q1Mgdl
}

/** Metas del consenso para la mayoría de los adultos: GMI menor de 7 % y CV menor de 36 %. */
object Goals {
    const val GMI = 7.0
    const val CV = 36.0
}

private fun round(value: Double, decimals: Int): Double {
    val k = if (decimals == 1) 10.0 else 100.0
    return Math.round(value * k) / k
}

fun computeStats(readings: List<GlucoseReading>, range: TargetRange = TargetRange.Standard): ClinicalStats? {
    if (readings.isEmpty()) return null
    val n = readings.size
    val zones = IntArray(GlucoseZone.entries.size)
    var sum = 0.0
    var min = readings[0].mgdl
    var max = min
    for (r in readings) {
        sum += r.mgdl
        min = minOf(min, r.mgdl)
        max = maxOf(max, r.mgdl)
        zones[zoneOf(r.mgdl, range).ordinal]++
    }
    val mean = sum / n
    val sd = sqrt(readings.sumOf { (it.mgdl - mean) * (it.mgdl - mean) } / n)
    val sorted = DoubleArray(n) { readings[it].mgdl }.apply { sort() }
    return ClinicalStats(
        count = n,
        averageMgdl = round(mean, 1),
        sdMgdl = round(sd, 1),
        cvPercent = round(if (mean > 0) sd / mean * 100 else 0.0, 1),
        gmiPercent = round(3.31 + 0.02392 * mean, 2),
        zonePercent = zones.map { round(it * 100.0 / n, 1) },
        minMgdl = min,
        maxMgdl = max,
        medianMgdl = percentile(sorted, 0.50),
        q1Mgdl = percentile(sorted, 0.25),
        q3Mgdl = percentile(sorted, 0.75),
        zoneCount = zones.toList(),
    )
}

/**
 * Minutos en cada zona, en el orden de [GlucoseZone]: el tiempo con sensor, repartido según las lecturas.
 * Los minutos sobrantes del redondeo van a las partes más grandes, para que las cinco sumen lo cubierto.
 */
fun zoneMinutes(stats: ClinicalStats, coveredMs: Long): List<Int> {
    val total = (coveredMs / 60_000).toInt().coerceAtLeast(0)
    val exact = stats.zoneCount.map { it.toDouble() * total / stats.count }
    val whole = exact.map { floor(it).toInt() }.toMutableList()
    exact.indices.sortedByDescending { exact[it] - whole[it] }.take(total - whole.sum()).forEach { whole[it]++ }
    return whole
}

/** Parte de la barra que ocupa una zona, de 0 a 1, y su porcentaje entero. */
data class ZoneShare(val zone: GlucoseZone, val whole: Int, val start: Float, val end: Float)

/** De muy baja a muy alta. Los enteros siempre suman 100 y toda zona con algo de tiempo se ve. */
fun zoneShares(stats: ClinicalStats?): List<ZoneShare> {
    val percent = stats?.zonePercent ?: List(GlucoseZone.entries.size) { 0.0 }
    val whole = percent.map { floor(it).toInt() }.toMutableList()
    if (stats != null) {
        // Lo que sobra al redondear hacia abajo va a las zonas con el decimal más alto. El orden de
        // desempate es el de la web: de muy alta a muy baja
        percent.indices.reversed()
            .sortedByDescending { percent[it] - whole[it] }
            .take((100 - whole.sum()).coerceAtLeast(0))
            .forEach { whole[it]++ }
    }
    val widths = percent.map { if (it > 0) maxOf(1.5, it) else 0.0 }
    val total = widths.sum().takeIf { it > 0 } ?: 1.0
    var at = 0.0
    return GlucoseZone.entries.mapIndexed { i, zone ->
        val start = at / total
        at += widths[i]
        ZoneShare(zone, whole[i], start.toFloat(), (at / total).toFloat())
    }
}

/**
 * Parte del periodo con datos, de 0 a 1. Un hueco de más de [GAP_MS] cuenta como tiempo sin sensor.
 * Sin esto, "95 % en rango" con dos horas de datos se leería como un día entero.
 */
fun coverage(readings: List<GlucoseReading>, fromMs: Long, toMs: Long): Double {
    if (readings.isEmpty() || toMs <= fromMs) return 0.0
    var missing = 0L
    var previous = fromMs
    for (r in readings) {
        if (r.timeMs - previous > GAP_MS) missing += r.timeMs - previous
        previous = r.timeMs
    }
    if (toMs - previous > GAP_MS) missing += toMs - previous
    return (1.0 - missing.toDouble() / (toMs - fromMs)).coerceIn(0.0, 1.0)
}
