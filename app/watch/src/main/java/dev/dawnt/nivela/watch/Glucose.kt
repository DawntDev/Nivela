// SPDX-License-Identifier: GPL-3.0-or-later
package dev.dawnt.nivela.watch

import org.json.JSONArray
import org.json.JSONObject
import java.util.Locale
import kotlin.math.roundToInt

/*
 * Las mismas reglas que dev.dawnt.nivela.domain en el teléfono, copiadas: depender de `:phone` traería el motor entero.
 * Si cambian allí, cambian aquí.
 */

enum class GlucoseUnit(val label: String) { MgDl("mg/dL"), MmolL("mmol/L") }

enum class Zone { VeryLow, Low, InRange, High, VeryHigh }

/** [angle] en grados, con 0 hacia la derecha y positivo hacia abajo. */
enum class Trend(val angle: Float, val double: Boolean = false) {
    DoubleUp(-90f, true), Up(-90f), SlightUp(-45f), Flat(0f), SlightDown(45f), Down(90f), DoubleDown(90f, true), None(0f)
}

enum class AlarmKind { Urgent, Low, Forecast, Falling, High, Rising, Lost }

/** Con una lectura más vieja que esto, el número ya no se presenta como actual. */
const val STALE_MS = 15 * 60_000L

/** Lo que calla una alarma al silenciarla. */
const val SNOOZE_MS = 15 * 60_000L

/** El teléfono deja de sonar solo pasado este tiempo. */
const val MAX_RING_MS = 10 * 60_000L

/** Sin lecturas durante más de esto, la curva se corta en vez de inventar un puente. */
const val GAP_MINUTES = 25

fun formatGlucose(mgdl: Double, unit: GlucoseUnit): String =
    if (unit == GlucoseUnit.MmolL) String.format(Locale.US, "%.1f", mgdl / 18) else mgdl.roundToInt().toString()

/** Cambio con signo y unidad; null si se redondea a cero. */
fun formatDelta(deltaMgdl: Double, unit: GlucoseUnit): String? {
    if (deltaMgdl.roundToInt() == 0) return null
    return (if (deltaMgdl > 0) "+" else "−") + formatGlucose(kotlin.math.abs(deltaMgdl), unit) + " " + unit.label
}

/** Un punto de la curva: [minute] cuenta desde la última lectura, negativo hacia atrás. */
data class Point(val minute: Int, val mgdl: Int)

/** El día desde medianoche. [zones] en porcentaje, de muy baja a muy alta; lo demás, en mg/dL. */
data class Day(val zones: List<Int>, val min: Int, val mean: Int, val max: Int)

/** Lo último que mandó el teléfono. */
data class Reading(
    val atMs: Long,
    val mgdl: Double,
    val delta: Double?,
    val trend: Trend,
    val unit: GlucoseUnit,
    val low: Int,
    val high: Int,
    /** De la más antigua a la última. */
    val curve: List<Point>,
    /** La próxima media hora, cada 5 minutos; vacía si no se sabe o si está apagada en Ajustes. */
    val next: List<Point>,
    /** El día de la última lectura; null si el teléfono tiene una versión que no lo manda. */
    val day: Day? = null,
) {
    val zone: Zone get() = zoneOf(mgdl)

    fun zoneOf(mgdl: Double): Zone = when {
        mgdl < 54 -> Zone.VeryLow
        mgdl < low -> Zone.Low
        mgdl <= high -> Zone.InRange
        mgdl <= 250 -> Zone.High
        else -> Zone.VeryHigh
    }

    fun stale(nowMs: Long) = nowMs - atMs > STALE_MS
}

data class Alarm(
    /** La misma mientras suena la misma alarma. */
    val id: Long,
    val kind: AlarmKind,
    val atMs: Long,
    val mgdl: Double,
    val delta: Double?,
    val trend: Trend,
    val unit: GlucoseUnit,
    val predicted: Double?,
    val test: Boolean,
    /** Cuánto descansa en el teléfono al silenciarla. */
    val pauseMs: Long = SNOOZE_MS,
)

private fun JSONObject.number(name: String): Double? = if (has(name)) getDouble(name) else null
private fun JSONArray.ints() = List(length(), ::getInt)
private inline fun <reified T : Enum<T>> JSONObject.one(name: String, other: T): T = enumValues<T>().firstOrNull { it.name == optString(name) } ?: other

/** Lo que escribe `watchReading` en el teléfono (WatchLink.kt). */
fun parseReading(text: String): Reading = JSONObject(text).run {
    val mgdl = getDouble("mgdl")
    val values = getJSONArray("values").ints()
    Reading(
        atMs = getLong("at"), mgdl = mgdl, delta = number("delta"), trend = one("trend", Trend.None), unit = one("unit", GlucoseUnit.MgDl),
        low = getInt("low"), high = getInt("high"),
        curve = getJSONArray("ago").ints().mapIndexed { i, ago -> Point(-ago, values[i]) } + Point(0, mgdl.roundToInt()),
        next = getJSONArray("next").ints().mapIndexed { i, v -> Point(i * 5, v) },
        day = optJSONObject("day")?.run { Day(getJSONArray("zones").ints(), getInt("min"), getInt("mean"), getInt("max")) },
    )
}

/** Lo que escribe `watchAlarm` en el teléfono; null si no suena ninguna. */
fun parseAlarm(text: String): Alarm? = JSONObject(text).run {
    if (!getBoolean("ringing")) return null
    Alarm(
        id = getLong("id"), kind = one("kind", AlarmKind.Urgent), atMs = getLong("at"), mgdl = getDouble("mgdl"), delta = number("delta"),
        trend = one("trend", Trend.None), unit = one("unit", GlucoseUnit.MgDl), predicted = number("predicted"), test = optBoolean("test"),
        pauseMs = if (has("pause")) getInt("pause") * 60_000L else SNOOZE_MS,
    )
}
