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
}

/** Del más grave al menos grave. */
enum class AlarmKind { Urgent, Low, High, Lost }

data class AlarmSwitches(
    val urgent: Boolean = true,
    val low: Boolean = true,
    val high: Boolean = true,
    val lost: Boolean = true,
)

/** Pausa de una alarma hasta [untilMs]; [mgdl] es la lectura al silenciarla. */
data class Snooze(val untilMs: Long, val mgdl: Double)

const val SNOOZE_MS = 15 * 60_000L

/** Nadie respondió: calla un rato para no agotar la batería y vuelve a sonar pronto. */
const val MAX_RING_MS = 10 * 60_000L
const val UNANSWERED_PAUSE_MS = 5 * 60_000L

/** Pasado este tiempo sin datos ya no es un corte: el sensor terminó o se quitó. */
const val LOST_GIVE_UP_MS = 6 * 3_600_000L

private fun condition(latest: GlucoseReading, nowMs: Long, on: AlarmSwitches): AlarmKind? {
    val age = nowMs - latest.timeMs
    if (age > STALE_MS) return AlarmKind.Lost.takeIf { on.lost && age <= LOST_GIVE_UP_MS }
    return when {
        latest.mgdl < AlarmLimits.URGENT && on.urgent -> AlarmKind.Urgent
        // Con la urgente apagada, una lectura menor de 54 sigue siendo una baja
        latest.mgdl < AlarmLimits.LOW && on.low -> AlarmKind.Low
        latest.mgdl > AlarmLimits.HIGH && on.high -> AlarmKind.High
        else -> null
    }
}

/** Cuánto debe seguir bajando la glucosa para que una alarma silenciada vuelva a sonar antes de tiempo. */
private fun furtherDrop(kind: AlarmKind): Double? = when (kind) {
    AlarmKind.Urgent -> 5.0
    AlarmKind.Low -> 10.0
    else -> null
}

/** La alarma que debe estar sonando ahora, o null. */
fun dueAlarm(latest: GlucoseReading?, nowMs: Long, on: AlarmSwitches, snoozes: Map<AlarmKind, Snooze>): AlarmKind? {
    val kind = condition(latest ?: return null, nowMs, on) ?: return null
    val snooze = snoozes[kind]?.takeIf { nowMs < it.untilMs } ?: return kind
    val drop = furtherDrop(kind) ?: return null
    return kind.takeIf { latest.mgdl <= snooze.mgdl - drop }
}

/**
 * Silenciar una alarma calla también las menos graves del mismo lado: al subir de 53 a 56, una urgente
 * recién silenciada no debe volver como baja. Nunca calla una más grave.
 */
fun snoozed(snoozes: Map<AlarmKind, Snooze>, kind: AlarmKind, mgdl: Double, untilMs: Long): Map<AlarmKind, Snooze> {
    val pause = Snooze(untilMs, mgdl)
    return snoozes + (kind to pause) + (if (kind == AlarmKind.Urgent) mapOf(AlarmKind.Low to pause) else emptyMap())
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
