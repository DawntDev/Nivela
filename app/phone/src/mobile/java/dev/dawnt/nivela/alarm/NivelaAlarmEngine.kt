// SPDX-License-Identifier: GPL-3.0-or-later
package dev.dawnt.nivela.alarm

import android.annotation.SuppressLint
import android.content.Context
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import androidx.core.content.edit
import androidx.core.content.getSystemService
import dev.dawnt.nivela.data.GlucoseSnapshot
import dev.dawnt.nivela.data.Origin
import dev.dawnt.nivela.data.Settings
import dev.dawnt.nivela.domain.ALARM_MARGIN
import dev.dawnt.nivela.domain.AlarmKind
import dev.dawnt.nivela.domain.GlucoseReading
import dev.dawnt.nivela.domain.GlucoseUnit
import dev.dawnt.nivela.domain.MAX_RING_MS
import dev.dawnt.nivela.domain.Outlook
import dev.dawnt.nivela.domain.SNOOZE_MS
import dev.dawnt.nivela.domain.STALE_MS
import dev.dawnt.nivela.domain.Snooze
import dev.dawnt.nivela.domain.Trend
import dev.dawnt.nivela.domain.UNANSWERED_PAUSE_MS
import dev.dawnt.nivela.domain.allows
import dev.dawnt.nivela.domain.conditions
import dev.dawnt.nivela.domain.dueAlarm
import dev.dawnt.nivela.domain.fleeting
import dev.dawnt.nivela.domain.nextCheck
import dev.dawnt.nivela.domain.outlook
import dev.dawnt.nivela.domain.pauseMs
import dev.dawnt.nivela.domain.recentDelta
import dev.dawnt.nivela.domain.snoozed
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/** Lo que enseñan la pantalla y la notificación de alarma. */
data class Alarm(
    val kind: AlarmKind,
    val mgdl: Double,
    val readingMs: Long,
    val deltaMgdl: Double?,
    val trend: Trend,
    val unit: GlucoseUnit,
    val test: Boolean = false,
    /** A dónde se proyecta en media hora; solo en [AlarmKind.Forecast]. */
    val predictedMgdl: Double? = null,
)

sealed interface AlarmState {
    data object Quiet : AlarmState
    data class Ringing(val alarm: Alarm) : AlarmState

    /** Recién silenciada: la pantalla confirma hasta cuándo. */
    data class Silenced(val alarm: Alarm, val untilMs: Long) : AlarmState
}

/**
 * Una alarma que sonó y que nadie ha detenido todavía. Su notificación sigue puesta aunque ya no suene.
 *
 * @param againMs a qué hora vuelve a sonar si nadie responde
 * @param endMs a qué hora dejó de hacer falta; null si lo que la causó sigue pasando
 * @param endMgdl la lectura de ese momento, si la había
 */
data class OpenAlarm(val alarm: Alarm, val againMs: Long? = null, val endMs: Long? = null, val endMgdl: Double? = null)

/** Sonido y notificación. En los tests se sustituyen por un registro. */
interface AlarmOutput {
    fun ring(alarm: Alarm, settings: Settings)

    /** Sigue sonando la misma alarma, con otra lectura. */
    fun update(alarm: Alarm) = Unit

    /** Se salió sin silenciarla o se descartó su notificación: asegurar que siga a la vista. */
    fun remind(alarm: Alarm, silent: Boolean = false) = Unit

    /** Deja de sonar sin que nadie la detuviera: la notificación se queda. */
    fun settle(open: OpenAlarm) = Unit

    /** La detuvo la persona: ni sonido ni notificación. */
    fun hush()
}

/**
 * Decide con las reglas de domain/Alarms.kt y hace sonar. Recuerda las pausas en disco: si Android reinicia
 * la app a media noche, una alarma recién silenciada no vuelve a sonar. También recuerda la que nadie detuvo,
 * para no perder su notificación.
 *
 * Todo ocurre en el hilo principal.
 */
class NivelaAlarmEngine(
    context: Context,
    private val settings: StateFlow<Settings>,
    private val output: AlarmOutput,
    private val clock: () -> Long = System::currentTimeMillis,
) {
    private val prefs = context.getSharedPreferences("nivela.alarm", Context.MODE_PRIVATE)
    private val handler = Handler(Looper.getMainLooper())
    private val wakeLock = context.getSystemService<PowerManager>()
        ?.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "Nivela:alarm")?.apply { setReferenceCounted(false) }
    private val current = MutableStateFlow<AlarmState>(AlarmState.Quiet)
    val state: StateFlow<AlarmState> = current.asStateFlow()

    private var latest: GlucoseSnapshot? = null
    private var snoozes: Map<AlarmKind, Snooze> = AlarmKind.entries.mapNotNull { kind ->
        val until = prefs.getLong("until.$kind", 0)
        if (until <= clock()) null else kind to Snooze(until, prefs.getFloat("mgdl.$kind", 0f).toDouble())
    }.toMap()

    /** La que sonó y nadie detuvo, suene todavía o no. */
    private var open: OpenAlarm? = restore()

    /** Tras un reinicio del teléfono su notificación ya no está. */
    private var restored = open != null

    /** La que sonó y sigue pasando: no termina justo en su límite. */
    private val held: AlarmKind? get() = open?.takeIf { it.endMs == null }?.alarm?.kind

    /** Hora a la que hay que volver a mirar aunque no llegue nada; null si no hace falta. */
    val nextCheckMs: Long? get() = nextCheck(latest?.readings?.lastOrNull(), clock(), settings.value.alarms, snoozes)

    fun onSnapshot(snapshot: GlucoseSnapshot) {
        latest = snapshot
        evaluate()
    }

    /** Con la última lectura conocida: al pasar el tiempo o al cambiar un interruptor. */
    fun evaluate() {
        val snapshot = latest ?: return
        val reading = snapshot.readings.lastOrNull()
        // De un servidor solo llega el ritmo de la flecha, suavizado: la alarma calcula el suyo
        val outlook = outlook(snapshot.readings, snapshot.mgdlPerMinute.takeIf { snapshot.origin == Origin.Phone }, clock())
        // De vuelta en rango, la próxima vez que pase de «Alta» es otra subida: no espera el intervalo de la anterior
        if (reading != null && AlarmKind.Elevated in snoozes && reading.mgdl <= settings.value.alarms.limits.elevated - ALARM_MARGIN) forget(AlarmKind.Elevated)
        val due = dueAlarm(reading, clock(), settings.value.alarms, snoozes, outlook, held)
        val ringing = (current.value as? AlarmState.Ringing)?.alarm
        when {
            due == null || reading == null -> {
                // Sin esta espera, una tendencia que roza el límite sonaría y callaría cada minuto
                if (ringing != null && ringing.kind.fleeting && !ringing.test) remember(ringing.kind, ringing.mgdl, clock() + SNOOZE_MS)
                when {
                    ringing?.test == true -> Unit
                    reading != null -> review(reading, conditions(reading, clock(), settings.value.alarms, outlook, held).isEmpty())
                    // Se quedó sin historial, por ejemplo al cambiar de servidor
                    ringing != null -> open?.let(::settle)
                }
            }
            // La misma alarma sigue sonando: solo se actualiza la cifra
            ringing != null && !ringing.test && ringing.kind == due -> alarm(due, reading, snapshot, outlook).let {
                current.value = AlarmState.Ringing(it)
                output.update(it)
            }
            else -> ring(alarm(due, reading, snapshot, outlook))
        }
    }

    /** Suena igual que una urgente real, por el mismo camino, para comprobar que se oye. */
    fun test() {
        if ((current.value as? AlarmState.Ringing)?.alarm?.test == false) return
        val unit = latest?.unit ?: if (settings.value.mmol) GlucoseUnit.MmolL else GlucoseUnit.MgDl
        ring(Alarm(AlarmKind.Urgent, 48.0, clock(), -9.0, Trend.Down, unit, test = true))
    }

    /** Nadie la detuvo y ya no debe sonar: se queda su notificación, salvo que se haya apagado su interruptor. */
    private fun review(reading: GlucoseReading, over: Boolean) {
        val before = open ?: return
        if (!settings.value.alarms.allows(before.alarm.kind)) return close()
        val fresh = reading.mgdl.takeIf { clock() - reading.timeMs <= STALE_MS }
        val after = if (over && before.endMs == null) before.copy(againMs = null, endMs = clock(), endMgdl = fresh) else before
        if (after == before && current.value !is AlarmState.Ringing && !restored) return
        settle(after)
    }

    /** La persona la detuvo, suene o no. Si lo que la causó sigue, vuelve a sonar tras su pausa. */
    fun silence() {
        val ringing = (current.value as? AlarmState.Ringing)?.alarm
        val alarm = ringing ?: open?.takeIf { it.endMs == null }?.alarm
        val until = clock() + (alarm?.let { settings.value.alarms.pauseMs(it.kind) } ?: SNOOZE_MS)
        if (alarm != null && !alarm.test) remember(alarm.kind, alarm.mgdl, until)
        if (alarm?.test == true) endTest() else close()
        if (alarm != null) current.value = AlarmState.Silenced(alarm, until)
    }

    /** La pantalla de alarma se cerró: ya no hay nada que confirmar. */
    fun dismissed() {
        if (current.value is AlarmState.Silenced) current.value = AlarmState.Quiet
    }

    /** Vuelve a mostrar la notificación si nadie detuvo la alarma (al salir sin silenciar o al descartarla). */
    fun remind(silent: Boolean = false) {
        val ringing = (current.value as? AlarmState.Ringing)?.alarm
        if (ringing != null) output.remind(ringing, silent) else open?.let(output::settle)
    }

    /** Sonó todo su tiempo sin respuesta: descansa y vuelve pronto. */
    private fun unanswered() {
        val alarm = (current.value as? AlarmState.Ringing)?.alarm ?: return
        if (alarm.test) return endTest()
        // El intervalo de «Alta» lo eligió la persona y cuenta desde que empezó a sonar
        val until = clock() + if (alarm.kind == AlarmKind.Elevated) settings.value.alarms.pauseMs(alarm.kind) - MAX_RING_MS else UNANSWERED_PAUSE_MS
        remember(alarm.kind, alarm.mgdl, until)
        settle(OpenAlarm(alarm, againMs = until))
    }

    private fun remember(kind: AlarmKind, mgdl: Double, untilMs: Long) {
        snoozes = snoozed(snoozes, kind, mgdl, untilMs)
        save()
    }

    private fun forget(kind: AlarmKind) {
        snoozes = snoozes - kind
        prefs.edit(commit = true) { remove("until.$kind").remove("mgdl.$kind") }
    }

    private fun save() {
        // commit: si el proceso muere justo después, la pausa ya está guardada
        prefs.edit(commit = true) {
            for ((each, snooze) in snoozes) {
                putLong("until.$each", snooze.untilMs)
                putFloat("mgdl.$each", snooze.mgdl.toFloat())
            }
        }
    }

    private fun keep(alarm: OpenAlarm?) {
        open = alarm
        restored = false
        prefs.edit(commit = true) {
            if (alarm == null) remove("open.kind") else {
                putString("open.kind", alarm.alarm.kind.name)
                putFloat("open.mgdl", alarm.alarm.mgdl.toFloat())
                putLong("open.reading", alarm.alarm.readingMs)
                putLong("open.again", alarm.againMs ?: 0)
                putLong("open.end", alarm.endMs ?: 0)
                putFloat("open.endMgdl", alarm.endMgdl?.toFloat() ?: 0f)
            }
        }
    }

    private fun restore(): OpenAlarm? {
        val kind = prefs.getString("open.kind", null)?.let { name -> AlarmKind.entries.firstOrNull { it.name == name } } ?: return null
        val unit = if (settings.value.mmol) GlucoseUnit.MmolL else GlucoseUnit.MgDl
        return OpenAlarm(
            Alarm(kind, prefs.getFloat("open.mgdl", 0f).toDouble(), prefs.getLong("open.reading", 0), null, Trend.None, unit),
            againMs = prefs.getLong("open.again", 0).takeIf { it > 0 },
            endMs = prefs.getLong("open.end", 0).takeIf { it > 0 },
            endMgdl = prefs.getFloat("open.endMgdl", 0f).toDouble().takeIf { it > 0 },
        )
    }

    // Se suelta solo a los MAX_RING_MS y en rest()
    @SuppressLint("WakelockTimeout")
    private fun ring(alarm: Alarm) {
        handler.removeCallbacksAndMessages(null)
        wakeLock?.acquire(MAX_RING_MS + 10_000)
        current.value = AlarmState.Ringing(alarm)
        if (!alarm.test) keep(OpenAlarm(alarm))
        if (alarm.kind == AlarmKind.High && !alarm.test) {
            // Ya avisó que está por las nubes: al bajar de ahí, «Alta» no tiene nada nuevo que decir hasta su intervalo
            snoozes = snoozes + (AlarmKind.Elevated to Snooze(clock() + settings.value.alarms.pauseMs(AlarmKind.Elevated), alarm.mgdl))
            save()
        }
        output.ring(alarm, settings.value)
        handler.postDelayed(::unanswered, if (alarm.test) 60_000 else MAX_RING_MS)
    }

    /** La prueba usa la misma notificación: si había una real sin detener, se le devuelve. */
    private fun endTest() = open?.let(::settle) ?: close()

    private fun close() {
        if (open != null) keep(null)
        output.hush()
        rest()
    }

    private fun settle(alarm: OpenAlarm) {
        keep(alarm)
        output.settle(alarm)
        rest()
    }

    private fun rest() {
        handler.removeCallbacksAndMessages(null)
        current.value = AlarmState.Quiet
        if (wakeLock?.isHeld == true) wakeLock.release()
    }

    private fun alarm(kind: AlarmKind, reading: GlucoseReading, s: GlucoseSnapshot, outlook: Outlook) = Alarm(
        kind, reading.mgdl, reading.timeMs, recentDelta(s.readings), s.trend, s.unit,
        predictedMgdl = outlook.predictedMgdl.takeIf { kind == AlarmKind.Forecast },
    )
}
