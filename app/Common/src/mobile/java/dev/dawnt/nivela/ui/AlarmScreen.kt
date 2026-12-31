// SPDX-License-Identifier: GPL-3.0-or-later
package dev.dawnt.nivela.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import dev.dawnt.nivela.alarm.Alarm
import dev.dawnt.nivela.alarm.AlarmState
import dev.dawnt.nivela.domain.AlarmKind
import dev.dawnt.nivela.domain.GlucoseReading
import dev.dawnt.nivela.domain.Standard
import dev.dawnt.nivela.domain.TargetRange

/**
 * Pantalla de alarma sobre bloqueo: usa exactamente el mismo Modo mesita ([Bedside])
 * en un solo sitio del árbol para que el color y el pulso animen suavemente al silenciar.
 */
@Composable
fun AlarmScreen(
    state: AlarmState,
    onSilence: () -> Unit,
    onDone: (openNivela: Boolean) -> Unit,
    dashboard: DashboardState? = null,
    nowMs: Long = System.currentTimeMillis(),
    showExit: Boolean = false,
) {
    val alarm = when (state) {
        is AlarmState.Ringing -> state.alarm
        is AlarmState.Silenced -> state.alarm
        AlarmState.Quiet -> null
    }
    if (alarm == null) {
        // Se resolvió sola mientras Android pide el PIN: se ve el reloj, no una pantalla vacía
        if (dashboard == null) Box(Modifier.fillMaxSize().background(BedsideBackground))
        else Bedside(dashboard, onStop = {}, onExit = { onDone(false) }, showExit = false)
        return
    }
    val effective = dashboard ?: remember(alarm, nowMs) { alarmDashboard(alarm, nowMs) }
    Bedside(
        state = effective,
        onStop = onSilence,
        onExit = { onDone(false) },
        alarmState = state,
        onSilencedAction = { onDone(!alarm.test) },
        showExit = showExit,
    )
}

private fun alarmDashboard(alarm: Alarm, nowMs: Long): DashboardState {
    val reading = GlucoseReading(alarm.readingMs, alarm.mgdl)
    val effectiveNow = if (alarm.kind == AlarmKind.Lost) maxOf(nowMs, alarm.readingMs + 30 * 60_000L) else nowMs
    return DashboardState(
        loading = false,
        engineFailed = false,
        readings = listOf(reading),
        unit = alarm.unit,
        range = TargetRange.Standard,
        sensor = null,
        main = null,
        fromHome = false,
        fromNode = false,
        trend = alarm.trend,
        delta = alarm.deltaMgdl,
        nowMs = effectiveNow,
        fromMs = effectiveNow - 6 * 3_600_000L,
        toMs = effectiveNow,
        hours = 6,
    )
}
