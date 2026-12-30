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
import dev.dawnt.nivela.data.Settings
import dev.dawnt.nivela.domain.AlarmKind
import dev.dawnt.nivela.domain.GlucoseReading
import dev.dawnt.nivela.domain.GlucoseUnit
import dev.dawnt.nivela.domain.MAX_RING_MS
import dev.dawnt.nivela.domain.Outlook
import dev.dawnt.nivela.domain.SNOOZE_MS
import dev.dawnt.nivela.domain.Snooze
import dev.dawnt.nivela.domain.Trend
import dev.dawnt.nivela.domain.UNANSWERED_PAUSE_MS
import dev.dawnt.nivela.domain.dueAlarm
import dev.dawnt.nivela.domain.fleeting
import dev.dawnt.nivela.domain.nextCheck
import dev.dawnt.nivela.domain.outlook
import dev.dawnt.nivela.domain.recentDelta
import dev.dawnt.nivela.domain.snoozed
import dev.dawnt.nivela.domain.trendOf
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

/** Sonido, notificación y pausa del motor clásico. En los tests se sustituyen por un registro. */
interface AlarmOutput {
    fun ring(alarm: Alarm, settings: Settings)

    /** Sigue sonando la misma alarma, con otra lectura. */
    fun update(alarm: Alarm) = Unit

    /** Se salió sin silenciarla o se descartó su notificación: asegurar que siga a la vista. */
    fun remind(alarm: Alarm, silent: Boolean = false) = Unit
    fun hush()
}

/**
 * Decide con las reglas de domain/Alarms.kt y hace sonar. Recuerda las pausas en disco: si Android reinicia
 * la app a media noche, una alarma recién silenciada no vuelve a sonar.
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
        val outlook = outlook(snapshot.readings, snapshot.mgdlPerMinute, clock())
        val due = dueAlarm(reading, clock(), settings.value.alarms, snoozes, outlook)
        val ringing = (current.value as? AlarmState.Ringing)?.alarm
        when {
            due == null || reading == null -> if (ringing != null && !ringing.test) {
                // Sin esta espera, una tendencia que roza el límite sonaría y callaría cada minuto
                if (ringing.kind.fleeting) remember(ringing.kind, ringing.mgdl, clock() + SNOOZE_MS)
                quiet()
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

    fun silence() = pause(SNOOZE_MS, announce = true)

    /** La pantalla de alarma se cerró: ya no hay nada que confirmar. */
    fun dismissed() {
        if (current.value is AlarmState.Silenced) current.value = AlarmState.Quiet
    }

    /** Vuelve a mostrar la notificación si la alarma sigue sonando (al salir sin silenciar o al descartarla). */
    fun remind(silent: Boolean = false) {
        val alarm = (current.value as? AlarmState.Ringing)?.alarm ?: return
        output.remind(alarm, silent)
    }

    private fun pause(durationMs: Long, announce: Boolean) {
        val alarm = (current.value as? AlarmState.Ringing)?.alarm ?: return
        val until = clock() + durationMs
        if (!alarm.test) remember(alarm.kind, alarm.mgdl, until)
        quiet()
        if (announce) current.value = AlarmState.Silenced(alarm, until)
    }

    private fun remember(kind: AlarmKind, mgdl: Double, untilMs: Long) {
        snoozes = snoozed(snoozes, kind, mgdl, untilMs)
        // commit: si el proceso muere justo después, la pausa ya está guardada
        prefs.edit(commit = true) {
            for ((each, snooze) in snoozes) {
                putLong("until.$each", snooze.untilMs)
                putFloat("mgdl.$each", snooze.mgdl.toFloat())
            }
        }
    }

    // Se suelta solo a los MAX_RING_MS y en quiet()
    @SuppressLint("WakelockTimeout")
    private fun ring(alarm: Alarm) {
        handler.removeCallbacksAndMessages(null)
        wakeLock?.acquire(MAX_RING_MS + 10_000)
        current.value = AlarmState.Ringing(alarm)
        output.ring(alarm, settings.value)
        handler.postDelayed({ pause(UNANSWERED_PAUSE_MS, announce = false) }, if (alarm.test) 60_000 else MAX_RING_MS)
    }

    private fun quiet() {
        handler.removeCallbacksAndMessages(null)
        output.hush()
        current.value = AlarmState.Quiet
        if (wakeLock?.isHeld == true) wakeLock.release()
    }

    private fun alarm(kind: AlarmKind, reading: GlucoseReading, s: GlucoseSnapshot, outlook: Outlook) = Alarm(
        kind, reading.mgdl, reading.timeMs, recentDelta(s.readings), trendOf(s.mgdlPerMinute), s.unit,
        predictedMgdl = outlook.predictedMgdl.takeIf { kind == AlarmKind.Forecast },
    )
}
