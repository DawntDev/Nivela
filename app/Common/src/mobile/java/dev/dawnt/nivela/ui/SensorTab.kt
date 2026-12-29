// SPDX-License-Identifier: GPL-3.0-or-later
package dev.dawnt.nivela.ui

import androidx.annotation.StringRes
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.dawnt.nivela.alarm.title
import dev.dawnt.nivela.data.Problem
import dev.dawnt.nivela.data.Signal
import dev.dawnt.nivela.domain.STALE_MS
import dev.dawnt.nivela.domain.SensorFamily
import dev.dawnt.nivela.domain.SensorInfo
import dev.dawnt.nivela.domain.Trend
import dev.dawnt.nivela.domain.formatGlucose
import tk.glucodata.NivelaBridge.Screen
import tk.glucodata.R

@Composable
fun SensorTab(ui: NivelaUi, state: DashboardState, nav: Nav, actions: NivelaActions) {
    val colors = NivelaTheme.colors
    Page(stringResource(R.string.nivela_tab_sensor), nav) {
        if (ui.sensors.isEmpty()) NoSensor(state)
        for (sensor in ui.sensors) SensorCard(sensor, state)
        if (ui.sensors.isNotEmpty()) {
            CalibrateCard(state, actions)
            WideButton(stringResource(R.string.nivela_change_sensor), { nav.show(Sheet.Pair) })
            WideButton(stringResource(R.string.nivela_sensor_details), { actions.open(Screen.Sensors) }, primary = false)
        } else {
            WideButton(stringResource(R.string.nivela_pair), { nav.show(Sheet.Pair) }, icon = R.drawable.nivela_ic_scan)
        }
        if (Problem.Bluetooth in ui.problems) RowsCard({
            SettingRow(R.drawable.nivela_ic_bluetooth, stringResource(R.string.nivela_bluetooth_off), stringResource(R.string.nivela_bluetooth_off_note), tint = colors.zones.high) {
                SmallButton(stringResource(R.string.nivela_fix), { actions.fix(Problem.Bluetooth) }, warn = true)
            }
        })
    }
}

@Composable
private fun NoSensor(state: DashboardState) {
    val colors = NivelaTheme.colors
    Card {
        SensorShape(SensorFamily.Libre, Modifier.size(72.dp))
        Text(stringResource(R.string.nivela_no_sensor), NivelaType.title, colors.ink, Modifier.padding(top = 12.dp))
        Text(
            if (state.fromHome) stringResource(R.string.nivela_no_sensor_home, state.sensor ?: stringResource(R.string.nivela_home_sensor))
            else stringResource(R.string.nivela_no_sensor_note),
            NivelaType.body, colors.muted, Modifier.padding(top = 4.dp),
        )
    }
}

@Composable
private fun SensorCard(sensor: SensorInfo, state: DashboardState) {
    val colors = NivelaTheme.colors
    val clock = rememberClock()
    val dates = rememberDates()
    val left = sensor.daysLeft(state.nowMs)
    Card {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f).semantics(mergeDescendants = true) { }) {
                when (left) {
                    null -> Text(sensor.family.label, NivelaType.title, colors.ink)
                    0 -> Text(stringResource(R.string.nivela_sensor_ended), NivelaType.title, colors.ink)
                    else -> {
                        Text(pluralStringResource(R.plurals.nivela_days, left, left), NivelaType.display.copy(fontSize = 46.sp, lineHeight = 50.sp), colors.ink)
                        if (sensor.totalDays > 0) Text(stringResource(R.string.nivela_days_of, sensor.totalDays), NivelaType.small, colors.muted)
                    }
                }
            }
            SensorShape(sensor.family, Modifier.size(80.dp, 60.dp))
        }
        if (left != null && sensor.totalDays in 1..60) LifeBar(left, sensor.totalDays, Modifier.padding(top = 14.dp))
        if (left != null && left > 0) {
            Text(stringResource(R.string.nivela_sensor_ends, dates.day(sensor.endMs), clock.time(sensor.endMs)), NivelaType.small, colors.muted, Modifier.padding(top = 10.dp))
        }
    }
    val quiet = sensor.lastReadingMs <= 0 || state.nowMs - sensor.lastReadingMs > STALE_MS
    val signal = if (quiet) Signal.None else signalOf(sensor.rssi)
    RowsCard(
        { Line({ Icon(R.drawable.nivela_ic_target, colors.ink, size = 24.dp) }, sensor.family.label, sensor.name) },
        {
            val note = when {
                quiet && sensor.lastReadingMs > 0 -> stringResource(R.string.nivela_no_data_since, ageText(sensor.lastReadingMs, state.nowMs))
                quiet -> stringResource(R.string.nivela_waiting)
                sensor.rssi != null -> "${sensor.rssi} dBm"
                else -> stringResource(R.string.nivela_signal_unknown)
            }
            // Sin medida de señal pero con lecturas al día, lo cierto es que está conectado
            val title = if (!quiet && sensor.rssi == null) stringResource(R.string.nivela_connected) else stringResource(R.string.nivela_signal, stringResource(signal.label).lowercase()).takeIf { signal != Signal.None } ?: stringResource(R.string.nivela_no_signal)
            Line({ Bars(if (!quiet && sensor.rssi == null) Signal.Good else signal) }, title, note)
        },
        state.latest?.takeIf { sensor.lastReadingMs > 0 && !state.fromHome }?.let { latest ->
            {
                Line(
                    { Icon(R.drawable.nivela_ic_check, colors.ink, size = 24.dp) }, "${formatGlucose(latest.mgdl, state.unit)} ${state.unit.label}",
                    stringResource(R.string.nivela_last_reading_at, clock.time(latest.timeMs)),
                )
            }
        },
    )
}

/** Calibrar mientras la glucosa cambia rápido compara dos momentos distintos: el sensor va unos minutos atrás. */
@Composable
private fun CalibrateCard(state: DashboardState, actions: NivelaActions) {
    val colors = NivelaTheme.colors
    val fast = state.trend in setOf(Trend.DoubleUp, Trend.Up, Trend.Down, Trend.DoubleDown)
    val old = state.stale || state.fromHome
    Card {
        Text(stringResource(R.string.nivela_calibrate), NivelaType.label, colors.ink)
        Text(
            stringResource(if (old) R.string.nivela_calibrate_old else if (fast) R.string.nivela_calibrate_fast else R.string.nivela_calibrate_note),
            NivelaType.small, colors.muted, Modifier.padding(top = 2.dp, bottom = 12.dp),
        )
        WideButton(stringResource(R.string.nivela_calibrate_now), { actions.open(Screen.Calibrate) }, primary = false, enabled = !fast && !old)
    }
}

/** Fila con un dibujo suelto, sin el cuadro de color de Ajustes. */
@Composable
fun Line(mark: @Composable () -> Unit, title: String, note: String, trailing: (@Composable () -> Unit)? = null) {
    val colors = NivelaTheme.colors
    Row(Modifier.fillMaxWidth().padding(vertical = 12.dp).semantics(mergeDescendants = true) { }, verticalAlignment = Alignment.CenterVertically) {
        Box(Modifier.width(28.dp), Alignment.Center) { mark() }
        Column(Modifier.weight(1f).padding(horizontal = 14.dp)) {
            Text(title, NivelaType.label, colors.ink)
            Text(note, NivelaType.small, colors.muted)
        }
        trailing?.invoke()
    }
}

@Composable
private fun LifeBar(left: Int, total: Int, modifier: Modifier = Modifier) {
    val colors = NivelaTheme.colors
    Box(
        modifier.fillMaxWidth().height(14.dp).clip(CircleShape).drawBehind {
            val gap = 2.dp.toPx()
            val slot = size.width / total
            repeat(total) { i ->
                drawRect(if (i < left) colors.accent else colors.surfaceSubtle, Offset(slot * i, 0f), Size(slot - if (i < total - 1) gap else 0f, size.height))
            }
        },
    )
}

fun signalOf(rssi: Int?): Signal = when {
    rssi == null -> Signal.None
    rssi >= -60 -> Signal.Excellent
    rssi >= -75 -> Signal.Good
    else -> Signal.Weak
}

@get:StringRes
val Signal.label: Int
    get() = when (this) {
        Signal.Excellent -> R.string.nivela_signal_excellent
        Signal.Good -> R.string.nivela_signal_good
        Signal.Weak -> R.string.nivela_signal_weak
        Signal.None -> R.string.nivela_no_signal
    }

@Composable
fun Bars(signal: Signal) {
    val colors = NivelaTheme.colors
    val lit = when (signal) {
        Signal.Excellent -> 4
        Signal.Good -> 3
        Signal.Weak -> 1
        Signal.None -> 0
    }
    Box(
        Modifier.size(26.dp, 22.dp).drawBehind {
            repeat(4) { i ->
                val height = (7 + 5 * i).dp.toPx()
                drawRoundRect(if (i < lit) colors.accent else colors.border, Offset((7 * i).dp.toPx(), size.height - height), Size(5.dp.toPx(), height), CornerRadius(2.dp.toPx()))
            }
        },
    )
}

/** Silueta aproximada de cada familia, para reconocerla sin leer. */
@Composable
fun SensorShape(family: SensorFamily, modifier: Modifier = Modifier) {
    val colors = NivelaTheme.colors
    Box(
        modifier.drawBehind {
            val u = size.height / 48f
            val stroke = Stroke(2.5f * u)
            val middle = center
            fun plate(w: Float, h: Float, r: Float) {
                val at = Offset(middle.x - w * u / 2, middle.y - h * u / 2)
                drawRoundRect(colors.surface, at, Size(w * u, h * u), CornerRadius(r * u))
                drawRoundRect(colors.accent, at, Size(w * u, h * u), CornerRadius(r * u), stroke)
            }
            when (family) {
                SensorFamily.Libre -> plate(40f, 40f, 20f)
                SensorFamily.AidexX, SensorFamily.Dexcom, SensorFamily.CareSens -> plate(48f, 32f, 16f)
                SensorFamily.Sibionics, SensorFamily.AccuChek -> plate(38f, 36f, 12f)
            }
            if (family == SensorFamily.Libre || family == SensorFamily.Sibionics || family == SensorFamily.AccuChek) drawCircle(colors.accent, 4.5f * u, middle, style = stroke)
            else drawLine(colors.accent, middle - Offset(8 * u, 0f), middle + Offset(8 * u, 0f), 2.5f * u, StrokeCap.Round)
        },
    )
}
