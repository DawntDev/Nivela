// SPDX-License-Identifier: GPL-3.0-or-later
package dev.dawnt.nivela.domain

import kotlin.math.exp
import kotlin.math.pow
import kotlin.math.sqrt

/** Hasta dónde se proyecta la curva. Más allá, sin saber de comidas ni dosis, sería adivinar. */
const val FORECAST_MINUTES = 30

/** Con una lectura más vieja que esto, la tendencia ya no dice nada del presente. */
const val FORECAST_FRESH_MS = 10 * 60_000L

/** Un punto de la proyección, en mg/dL. [low] y [high] encierran unos dos de cada tres desenlaces. */
data class ForecastPoint(val timeMs: Long, val mgdl: Double, val low: Double, val high: Double)

private const val WINDOW_MS = 30 * 60_000L
private const val MAX_STEP_MS = 16 * 60_000L

/** Peso de una lectura según su edad, en minutos: lo reciente manda. */
private const val MEMORY = 9.0

/** La tendencia se va apagando: ninguna subida ni bajada sigue recta mucho tiempo. */
private const val DAMPING = 40.0

/** Lo que cambia una glucosa sin freno. Más pendiente que esto es ruido del sensor. */
private const val MAX_SLOPE = 4.0

/** Error típico a 30 minutos de una proyección que solo mira la curva. */
private const val SPREAD = 18.0

/**
 * Proyección causal: solo usa lecturas ya recibidas. Ajusta una recta a la última media hora, con más peso
 * a lo reciente, y la prolonga amortiguada. No sabe de insulina ni de comida, y por eso lleva su margen.
 *
 * El primer punto es la última lectura, para que la curva continúe sin salto. Vacía si no hay de dónde
 * sacar una tendencia: menos de tres lecturas seguidas o menos de diez minutos.
 */
fun forecast(readings: List<GlucoseReading>): List<ForecastPoint> {
    val last = readings.lastOrNull() ?: return emptyList()
    var first = readings.lastIndex
    while (first > 0 && last.timeMs - readings[first - 1].timeMs <= WINDOW_MS && readings[first].timeMs - readings[first - 1].timeMs <= MAX_STEP_MS) first--
    val recent = readings.subList(first, readings.size)
    if (recent.size < 3 || last.timeMs - recent.first().timeMs < 10 * 60_000L) return emptyList()

    fun age(r: GlucoseReading) = (r.timeMs - last.timeMs) / 60_000.0
    var total = 0.0
    var meanX = 0.0
    var meanY = 0.0
    for (r in recent) {
        val w = exp(age(r) / MEMORY)
        total += w
        meanX += w * age(r)
        meanY += w * r.mgdl
    }
    meanX /= total
    meanY /= total
    var xy = 0.0
    var xx = 0.0
    for (r in recent) {
        val w = exp(age(r) / MEMORY)
        xy += w * (age(r) - meanX) * (r.mgdl - meanY)
        xx += w * (age(r) - meanX).pow(2)
    }
    val slope = (xy / xx).coerceIn(-MAX_SLOPE, MAX_SLOPE)
    val level = meanY - slope * meanX
    val noise = sqrt(recent.sumOf { exp(age(it) / MEMORY) * (it.mgdl - level - slope * age(it)).pow(2) } / total)

    // Lo que mide un sensor; si la última lectura ya se sale, la curva no la contradice
    val floor = minOf(40.0, last.mgdl)
    val ceiling = maxOf(400.0, last.mgdl)
    return (0..FORECAST_MINUTES step 5).map { minute ->
        val settle = exp(-minute / 5.0)
        val value = last.mgdl * settle + level * (1 - settle) + slope * DAMPING * (1 - exp(-minute / DAMPING))
        val margin = noise * (1 - settle) + SPREAD * minute / FORECAST_MINUTES
        ForecastPoint(
            last.timeMs + minute * 60_000L,
            value.coerceIn(floor, ceiling), (value - margin).coerceIn(floor, ceiling), (value + margin).coerceIn(floor, ceiling),
        )
    }
}

/** La proyección, solo si la última lectura es de ahora. */
fun freshForecast(readings: List<GlucoseReading>, nowMs: Long): List<ForecastPoint> {
    val last = readings.lastOrNull() ?: return emptyList()
    return if (nowMs - last.timeMs > FORECAST_FRESH_MS) emptyList() else forecast(readings)
}
