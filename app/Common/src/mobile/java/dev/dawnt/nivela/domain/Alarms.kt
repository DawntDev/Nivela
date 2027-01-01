// SPDX-License-Identifier: GPL-3.0-or-later
package dev.dawnt.nivela.domain

/*
 * Cuándo suena una alarma y cuándo calla. Kotlin puro y sin reloj propio: recibe la hora, para poder
 * probar una noche entera en un test.
 */

/** Niveles fijos, en mg/dL. El rango objetivo de Ajustes no los mueve. */
object AlarmLimits {
    const val URGENT = 54
    const val LOW = 70
    const val HIGH = 250

    /** mg/dL por minuto, hacia arriba o hacia abajo. */
    const val FAST = 3.0
}

/** Del más grave al menos grave. */
enum class AlarmKind { Urgent, Low, Forecast, Falling, High, Rising, Lost }

data class AlarmSwitches(
    val urgent: Boolean = true,
    val low: Boolean = true,
    val high: Boolean = true,
    val lost: Boolean = true,
    /** Subida o bajada rápida. Las dos que miran al futuro empiezan apagadas: suenan más y no todos las quieren. */
    val rate: Boolean = false,
    val forecast: Boolean = false,
    /** No suena como alarma: es un aviso normal en las notificaciones. */
    val sensorEnd: Boolean = true,
)

/** Hacia dónde va la glucosa, además de cuánto vale; null lo que no se sabe. */
data class Outlook(
    val mgdlPerMinute: Double? = null,
    /** Lo más bajo que se proyecta entre 25 y 30 minutos. */
    val predictedMgdl: Double? = null,
)

/** Con lecturas de hace más de [FORECAST_FRESH_MS] no hay ni velocidad ni proyección. */
fun outlook(readings: List<GlucoseReading>, mgdlPerMinute: Float?, nowMs: Long): Outlook {
    val fresh = readings.isNotEmpty() && nowMs - readings.last().timeMs <= FORECAST_FRESH_MS
    val points = if (fresh) trendForecast(readings) else emptyList()
    return Outlook(
        mgdlPerMinute = mgdlPerMinute?.toDouble()?.takeIf { fresh && it.isFinite() } ?: recentDelta(readings)?.takeIf { fresh }?.let { it / 5 },
        predictedMgdl = points.takeLast(2).minOfOrNull { it.mgdl },
    )
}

/** Pausa de una alarma hasta [untilMs]; [mgdl] es la lectura al silenciarla. */
data class Snooze(val untilMs: Long, val mgdl: Double)

const val SNOOZE_MS = 15 * 60_000L

/** Nadie respondió: calla un rato para no agotar la batería y vuelve a sonar pronto. */
const val MAX_RING_MS = 10 * 60_000L
const val UNANSWERED_PAUSE_MS = 5 * 60_000L

/** Pasado este tiempo sin datos ya no es un corte: el sensor terminó o se quitó. */
const val LOST_GIVE_UP_MS = 6 * 3_600_000L

/** El interruptor de Ajustes que manda sobre esta alarma. */
fun AlarmSwitches.allows(kind: AlarmKind): Boolean = when (kind) {
    AlarmKind.Urgent -> urgent
    AlarmKind.Low -> low
    AlarmKind.High -> high
    AlarmKind.Lost -> lost
    AlarmKind.Falling, AlarmKind.Rising -> rate
    AlarmKind.Forecast -> forecast
}

/** Lo que está pasando ahora, de lo más grave a lo menos, aunque esté en pausa. */
fun conditions(latest: GlucoseReading, nowMs: Long, on: AlarmSwitches, outlook: Outlook): List<AlarmKind> {
    val age = nowMs - latest.timeMs
    if (age > STALE_MS) return listOfNotNull(AlarmKind.Lost.takeIf { on.lost && age <= LOST_GIVE_UP_MS })
    // Con la urgente apagada, una lectura menor de 54 sigue siendo una baja
    if (latest.mgdl < AlarmLimits.URGENT && on.urgent) return listOf(AlarmKind.Urgent)
    if (latest.mgdl < AlarmLimits.LOW && on.low) return listOf(AlarmKind.Low)
    val rate = outlook.mgdlPerMinute ?: 0.0
    val predicted = outlook.predictedMgdl
    return listOfNotNull(
        // Rozar el límite sin moverse no es una baja en camino: tiene que estar bajando de verdad
        AlarmKind.Forecast.takeIf { on.forecast && latest.mgdl >= AlarmLimits.LOW && predicted != null && predicted < AlarmLimits.LOW && latest.mgdl - predicted >= 5 },
        AlarmKind.Falling.takeIf { on.rate && rate <= -AlarmLimits.FAST },
        AlarmKind.High.takeIf { on.high && latest.mgdl > AlarmLimits.HIGH },
        AlarmKind.Rising.takeIf { on.rate && rate >= AlarmLimits.FAST },
    )
}

/** Dependen de la tendencia, que va y viene: tras sonar una vez esperan [SNOOZE_MS] aunque nadie las silencie. */
val AlarmKind.fleeting: Boolean get() = this == AlarmKind.Forecast || this == AlarmKind.Falling || this == AlarmKind.Rising

/** Cuánto debe seguir bajando la glucosa para que una alarma silenciada vuelva a sonar antes de tiempo. */
private fun furtherDrop(kind: AlarmKind): Double? = when (kind) {
    AlarmKind.Urgent -> 5.0
    AlarmKind.Low -> 10.0
    else -> null
}

/** La alarma que debe estar sonando ahora, o null. */
fun dueAlarm(latest: GlucoseReading?, nowMs: Long, on: AlarmSwitches, snoozes: Map<AlarmKind, Snooze>, outlook: Outlook = Outlook()): AlarmKind? =
    conditions(latest ?: return null, nowMs, on, outlook).firstOrNull { kind ->
        val snooze = snoozes[kind]?.takeIf { nowMs < it.untilMs } ?: return@firstOrNull true
        val drop = furtherDrop(kind)
        drop != null && latest.mgdl <= snooze.mgdl - drop
    }

/**
 * Silenciar una alarma calla también las menos graves del mismo lado: al subir de 53 a 56, una urgente
 * recién silenciada no debe volver como baja. Nunca calla una más grave: tras silenciar una baja en camino,
 * la baja de verdad vuelve a sonar.
 */
fun snoozed(snoozes: Map<AlarmKind, Snooze>, kind: AlarmKind, mgdl: Double, untilMs: Long): Map<AlarmKind, Snooze> {
    val pause = Snooze(untilMs, mgdl)
    val lesser = when (kind) {
        AlarmKind.Urgent -> listOf(AlarmKind.Low, AlarmKind.Forecast, AlarmKind.Falling)
        AlarmKind.Low -> listOf(AlarmKind.Forecast, AlarmKind.Falling)
        AlarmKind.Forecast -> listOf(AlarmKind.Falling)
        AlarmKind.High -> listOf(AlarmKind.Rising)
        else -> emptyList()
    }
    return snoozes + (lesser + kind).associateWith { pause }
}

/**
 * Cuándo hay que despertar el teléfono aunque no llegue ninguna lectura: al cumplirse los 15 minutos sin
 * datos o al acabar la pausa de esa alarma. null si no hay nada que vigilar.
 */
fun nextCheck(latest: GlucoseReading?, nowMs: Long, on: AlarmSwitches, snoozes: Map<AlarmKind, Snooze>): Long? {
    if (latest == null || !on.lost) return null
    val lostAt = latest.timeMs + STALE_MS + 1_000
    if (lostAt > nowMs) return lostAt
    if (nowMs - latest.timeMs > LOST_GIVE_UP_MS) return null
    return snoozes[AlarmKind.Lost]?.untilMs?.takeIf { it > nowMs }
}
