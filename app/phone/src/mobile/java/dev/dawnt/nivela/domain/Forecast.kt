// SPDX-License-Identifier: GPL-3.0-or-later
package dev.dawnt.nivela.domain

import android.util.Log
import uniffi.nivela_core.PersonalForecaster
import uniffi.nivela_core.learnForecast
import java.util.TimeZone
import uniffi.nivela_core.ForecastPoint as CorePoint
import uniffi.nivela_core.ForecastReading as CoreReading
import uniffi.nivela_core.arrowRates as coreArrowRates
import uniffi.nivela_core.forecast as coreForecast
import uniffi.nivela_core.trendForecast as coreTrendForecast

// El cálculo está en core/src/forecast/, en Rust: es el mismo que usan los servidores.

/** Hasta dónde se proyecta la curva. Más allá, sin saber de comidas ni dosis, sería adivinar. */
const val FORECAST_MINUTES = 30

/** Con una lectura más vieja que esto, la tendencia ya no dice nada del presente. */
const val FORECAST_FRESH_MS = 10 * 60_000L

/** De cuántos días aprende [PersonalForecast]. */
const val PERSONAL_DAYS = 30

/** Lo que mira la flecha hacia atrás. */
const val ARROW_MS = 30 * 60_000L

private const val DAY_MS = 24 * 3_600_000L

/**
 * Un punto de la proyección, en mg/dL. [low] y [high] encierran unos dos de cada tres desenlaces.
 *
 * @param line falso si queda tan lejos que solo se enseña su margen
 */
data class ForecastPoint(val timeMs: Long, val mgdl: Double, val low: Double, val high: Double, val line: Boolean = true)

/**
 * NV-G30. La proyección de siempre: hacia dónde va la última media hora y si se acelera o se frena, acercado al promedio de 24
 * horas. El primer punto es la última lectura, para que la curva continúe sin salto. Vacía si no hay de dónde sacar una tendencia.
 */
fun forecast(readings: List<GlucoseReading>): List<ForecastPoint> = native(emptyList()) { coreForecast(readings.lastDay()).toPoints() }

/** NV-EL30. Solo la tendencia, sin corregir: es la que usa la alarma de baja en camino, porque avisa más. */
fun trendForecast(readings: List<GlucoseReading>): List<ForecastPoint> = native(emptyList()) { coreTrendForecast(readings.lastDay()).toPoints() }

/**
 * NV-T. El ritmo de la flecha en cada lectura, en mg/dL por minuto: resume la última media hora, para que un bache del sensor
 * no la gire. null donde no hay diez minutos seguidos. Llega unos minutos tarde: las alarmas no lo usan.
 */
fun arrowRates(readings: List<GlucoseReading>): List<Double?> =
    native(List(readings.size) { null }) { coreArrowRates(readings.map { it.toCore() }) }

/** La flecha de la última lectura; [fallback] es el ritmo que se usa mientras no haya bastantes. */
fun latestTrend(readings: List<GlucoseReading>, fallback: Float?): Trend {
    val last = readings.lastOrNull() ?: return trendOf(fallback)
    return trendOf(arrowRates(readings.between(last.timeMs - ARROW_MS, last.timeMs)).last()?.toFloat() ?: fallback)
}

/** La proyección, solo si la última lectura es de ahora. Con [personal] manda la aprendida de esta persona. */
fun freshForecast(readings: List<GlucoseReading>, nowMs: Long, personal: PersonalForecast? = null): List<ForecastPoint> {
    val last = readings.lastOrNull() ?: return emptyList()
    return if (nowMs - last.timeMs > FORECAST_FRESH_MS) emptyList() else personal?.forecast(readings) ?: forecast(readings)
}

/** NV-G120. La proyección aprendida del historial de una persona. No sirve para decidir una alarma: ver [trendForecast]. */
class PersonalForecast private constructor(internal val learned: PersonalForecaster, private val zone: TimeZone) {
    /** null si no hay de dónde sacar una tendencia. [readings] debe traer el último día. */
    fun forecast(readings: List<GlucoseReading>): List<ForecastPoint>? = native(null) {
        readings.lastOrNull()?.let { last -> learned.forecast(readings.lastDay(), zone.getOffset(last.timeMs))?.toPoints() }
    }

    companion object {
        /** Tarda: nunca en el hilo de la pantalla. null sin lecturas. */
        fun learn(history: List<GlucoseReading>, zone: TimeZone = TimeZone.getDefault()): PersonalForecast? = native(null) {
            learnForecast(history.map { it.toCore() }, history.map { zone.getOffset(it.timeMs) })?.let { PersonalForecast(it, zone) }
        }
    }
}

/** Si la librería nativa falla no hay curva, pero lo demás sigue: las alarmas por valor no dependen de ella. */
private inline fun <T> native(otherwise: T, work: () -> T): T = try {
    work()
} catch (e: Exception) {
    otherwise.also { Log.e("Nivela", "forecast failed", e) }
} catch (e: LinkageError) {
    otherwise.also { Log.e("Nivela", "forecast not available", e) }
}

private fun List<GlucoseReading>.lastDay(): List<CoreReading> = lastOrNull()?.let { last -> between(last.timeMs - DAY_MS, last.timeMs).map { it.toCore() } }.orEmpty()

private fun GlucoseReading.toCore() = CoreReading(timeMs, mgdl)

private fun List<CorePoint>.toPoints() = map { ForecastPoint(it.timeMs, it.mgdl, it.low, it.high, it.line) }
