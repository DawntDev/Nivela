// SPDX-License-Identifier: GPL-3.0-or-later
package dev.dawnt.nivela.domain

import uniffi.nivela_core.AlarmKeeper
import uniffi.nivela_core.AlarmLimit
import uniffi.nivela_core.Alarm as CoreAlarm
import uniffi.nivela_core.AlarmRules as CoreRules

/*
 * Cuándo suena una alarma y cuándo calla lo decide core/glucose/src/alarms.rs, en Rust: es lo mismo que usan la web y el
 * servidor. Aquí están los ajustes de la persona y un respaldo por si esa librería no carga.
 */

/** A partir de qué valor suena cada alarma, en mg/dL. El rango objetivo de Ajustes no los mueve. */
data class AlarmLimits(
    val urgent: Int = 54,
    val low: Int = 70,
    val elevated: Int = 180,
    val high: Int = 250,
    /** Cada cuántos minutos vuelve a sonar [AlarmKind.Elevated] mientras siga alta. */
    val elevatedEvery: Int = 60,
) {
    /** Entre qué valores se puede mover cada límite sin que dos se crucen. */
    fun range(kind: AlarmKind): IntRange = when (kind) {
        AlarmKind.Urgent -> 40..minOf(65, low - GAP)
        AlarmKind.Low -> maxOf(60, urgent + GAP)..100
        AlarmKind.Elevated -> 140..minOf(300, high - GAP)
        else -> maxOf(180, elevated + GAP)..400
    }

    operator fun get(kind: AlarmKind): Int = when (kind) {
        AlarmKind.Urgent -> urgent
        AlarmKind.Low -> low
        AlarmKind.Elevated -> elevated
        else -> high
    }

    fun with(kind: AlarmKind, mgdl: Int): AlarmLimits = mgdl.coerceIn(range(kind)).let {
        when (kind) {
            AlarmKind.Urgent -> copy(urgent = it)
            AlarmKind.Low -> copy(low = it)
            AlarmKind.Elevated -> copy(elevated = it)
            else -> copy(high = it)
        }
    }

    companion object {
        private const val GAP = 5

        /** mg/dL por minuto, hacia arriba o hacia abajo. */
        const val FAST = 3.0

        /** Las que tienen un límite que se puede mover, de menor a mayor glucosa. */
        val KINDS = listOf(AlarmKind.Urgent, AlarmKind.Low, AlarmKind.Elevated, AlarmKind.High)
        val EVERY = listOf(30, 60, 90, 120)
    }
}

/**
 * Del más grave al menos grave. En pantalla, [Urgent] es «Muy baja», [High] es «Muy alta» y [Elevated], «Alta»: los dos
 * primeros conservan su nombre porque con él están guardadas las pausas y los ajustes, y con él los conoce el reloj.
 */
enum class AlarmKind { Urgent, Low, Forecast, Falling, High, Elevated, Rising, Lost }

data class AlarmSwitches(
    val urgent: Boolean = true,
    val low: Boolean = true,
    val high: Boolean = true,
    /** Empieza apagada: suena al pasar de 180, y eso ocurre después de muchas comidas. */
    val elevated: Boolean = false,
    val lost: Boolean = true,
    /** Subida o bajada rápida. Las dos que miran al futuro empiezan apagadas: suenan más y no todos las quieren. */
    val rate: Boolean = false,
    val forecast: Boolean = false,
    /** No suena como alarma: es un aviso normal en las notificaciones. */
    val sensorEnd: Boolean = true,
    val limits: AlarmLimits = AlarmLimits(),
)

/** Silenciar significa que la persona ya atendió lo que pasa: por eso descansa siempre lo mismo, sin importar el ritmo. */
const val SNOOZE_MS = 15 * 60_000L

/** El interruptor de Ajustes que manda sobre esta alarma. */
fun AlarmSwitches.allows(kind: AlarmKind): Boolean = when (kind) {
    AlarmKind.Urgent -> urgent
    AlarmKind.Low -> low
    AlarmKind.High -> high
    AlarmKind.Elevated -> elevated
    AlarmKind.Lost -> lost
    AlarmKind.Falling, AlarmKind.Rising -> rate
    AlarmKind.Forecast -> forecast
}

/** Qué hacer tras mirar la última lectura. */
data class AlarmCheck(
    /** La que empieza a sonar ahora. */
    val fire: AlarmKind?,
    /** Cuánto debe sonar. */
    val ringMs: Long,
    /** La que sonó y nadie ha silenciado, mientras siga pasando. */
    val open: AlarmKind?,
    /** Si esa todavía debe estar sonando. */
    val sounding: Boolean,
    /** Acaba de cumplir su tiempo sin respuesta: a qué hora vuelve si nada cambia. null si no vuelve. */
    val againMs: Long?,
    /** A dónde se proyecta en media hora. */
    val predictedMgdl: Double? = null,
)

/** Decide con Rust y, si no se puede, con [ValueAlarms]. [saved] es lo que recordaba antes de que Android cerrara la app. */
class AlarmDecider(saved: String?) {
    private val core: AlarmKeeper? = native(null) { AlarmKeeper(saved) }
    private val backup = ValueAlarms()

    val saved: String? get() = native(null) { core?.saved() }

    /** [mgdlPerMinute] es el cambio que da el propio sensor, si lo da. */
    fun check(readings: List<GlucoseReading>, mgdlPerMinute: Double?, on: AlarmSwitches, nowMs: Long): AlarmCheck {
        val last = readings.last()
        return native(null) {
            core?.check(readings.between(last.timeMs - HISTORY_MS, last.timeMs).map { it.toCore() }, mgdlPerMinute, on.toCore(), nowMs)?.let {
                AlarmCheck(it.fire?.toKind(), it.seconds * 1_000, it.open?.toKind(), it.sounding, it.againMs, it.predicted)
            }
        } ?: backup.check(last, on, nowMs)
    }

    /** La persona atendió la que sonó, suene todavía o no. Devuelve hasta cuándo descansa; null si no había ninguna. */
    fun silence(on: AlarmSwitches, nowMs: Long): Long? = native(null) { core?.silence(on.toCore(), nowMs) } ?: backup.silence(on, nowMs)

    /** Lo que sonaba se cortó sin que nadie lo atendiera. */
    fun interrupted() {
        native(Unit) { core?.interrupted() }
        backup.interrupted()
    }

    /** Cuándo hay que despertar el teléfono aunque no llegue ninguna lectura. null si no hay nada que vigilar. */
    fun nextCheck(lastReadingMs: Long, on: AlarmSwitches, nowMs: Long): Long? = native(null) { core?.nextCheck(lastReadingMs, on.toCore(), nowMs) }
        ?: (lastReadingMs + STALE_MS + 1_000).takeIf { on.lost && it > nowMs }

    private companion object {
        /** `ALARM_HISTORY_MS` de core/glucose/src/alarms.rs. */
        const val HISTORY_MS = 3 * 3_600_000L
    }
}

/**
 * El respaldo: si la librería nativa no carga, tu glucosa sigue sonando por su valor. Sin tendencia ni proyección, así que
 * vuelve cada cinco minutos si nadie contesta. No se guarda: tras un reinicio puede repetir una recién silenciada.
 */
class ValueAlarms {
    private var open: AlarmKind? = null
    private var ringUntilMs: Long? = null
    private val rests = mutableMapOf<AlarmKind, Long>()

    fun check(latest: GlucoseReading, on: AlarmSwitches, nowMs: Long): AlarmCheck {
        open?.let { kind ->
            val end = ringUntilMs?.takeIf { nowMs >= it } ?: return@let
            rest(kind, if (kind == AlarmKind.Elevated) end - RING_MS + on.pauseMs(kind) else end + UNANSWERED_MS)
            ringUntilMs = null
        }
        val kind = happening(latest, on, nowMs)
        if (kind != open) ringUntilMs = null
        val fire = kind?.takeIf { ringUntilMs == null && nowMs >= (rests[it] ?: 0) }
        if (fire != null) ringUntilMs = nowMs + RING_MS
        open = if (fire != null || kind == open) kind else null
        return AlarmCheck(fire, RING_MS, open, ringUntilMs != null, open?.takeIf { ringUntilMs == null }?.let { rests[it] })
    }

    private fun happening(latest: GlucoseReading, on: AlarmSwitches, nowMs: Long): AlarmKind? {
        val age = nowMs - latest.timeMs
        if (age > STALE_MS) return AlarmKind.Lost.takeIf { on.lost && age <= LOST_GIVE_UP_MS }
        fun below(kind: AlarmKind) = on.allows(kind) && latest.mgdl < on.limits[kind] + if (open == kind) MARGIN else 0
        fun above(kind: AlarmKind) = on.allows(kind) && latest.mgdl > on.limits[kind] - if (open == kind) MARGIN else 0
        return when {
            below(AlarmKind.Urgent) -> AlarmKind.Urgent
            below(AlarmKind.Low) -> AlarmKind.Low
            above(AlarmKind.High) -> AlarmKind.High
            above(AlarmKind.Elevated) -> AlarmKind.Elevated
            else -> null
        }
    }

    fun silence(on: AlarmSwitches, nowMs: Long): Long? {
        val kind = open ?: return null
        interrupted()
        open = null
        return (nowMs + on.pauseMs(kind)).also { rest(kind, it) }
    }

    fun interrupted() {
        ringUntilMs = null
    }

    /** Calla también la menos grave del mismo lado: al subir de 53 a 56, una muy baja silenciada no debe volver como baja. */
    private fun rest(kind: AlarmKind, untilMs: Long) {
        rests[kind] = untilMs
        when (kind) {
            AlarmKind.Urgent -> rests[AlarmKind.Low] = untilMs
            AlarmKind.High -> rests[AlarmKind.Elevated] = untilMs
            else -> Unit
        }
    }

    private companion object {
        const val RING_MS = 10 * 60_000L
        const val UNANSWERED_MS = 5 * 60_000L
        const val MARGIN = 5

        /** Pasado este tiempo sin datos ya no es un corte: el sensor terminó o se quitó. */
        const val LOST_GIVE_UP_MS = 6 * 3_600_000L
    }
}

private fun AlarmSwitches.pauseMs(kind: AlarmKind): Long = if (kind == AlarmKind.Elevated) limits.elevatedEvery * 60_000L else SNOOZE_MS

private fun AlarmSwitches.toCore(): CoreRules {
    fun at(kind: AlarmKind) = AlarmLimit(allows(kind), limits[kind].toDouble())
    return CoreRules(
        veryLow = at(AlarmKind.Urgent), low = at(AlarmKind.Low), high = at(AlarmKind.Elevated), veryHigh = at(AlarmKind.High),
        highRepeat = limits.elevatedEvery.toLong(), forecast = forecast, rate = rate, lost = lost,
    )
}

private fun CoreAlarm.toKind(): AlarmKind = when (this) {
    CoreAlarm.VERY_LOW -> AlarmKind.Urgent
    CoreAlarm.LOW -> AlarmKind.Low
    CoreAlarm.FORECAST -> AlarmKind.Forecast
    CoreAlarm.FALLING -> AlarmKind.Falling
    CoreAlarm.VERY_HIGH -> AlarmKind.High
    CoreAlarm.HIGH -> AlarmKind.Elevated
    CoreAlarm.RISING -> AlarmKind.Rising
    CoreAlarm.LOST -> AlarmKind.Lost
}
