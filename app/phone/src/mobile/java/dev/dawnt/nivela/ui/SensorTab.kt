// SPDX-License-Identifier: GPL-3.0-or-later
package dev.dawnt.nivela.ui

import android.os.SystemClock
import androidx.annotation.StringRes
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.dawnt.nivela.alarm.title
import dev.dawnt.nivela.data.Problem
import dev.dawnt.nivela.data.Signal
import dev.dawnt.nivela.domain.LinkEvent
import dev.dawnt.nivela.domain.LinkKind
import dev.dawnt.nivela.domain.STALE_MS
import dev.dawnt.nivela.domain.SensorFamily
import dev.dawnt.nivela.domain.SensorInfo
import dev.dawnt.nivela.domain.Trend
import dev.dawnt.nivela.domain.cadenceMinutes
import dev.dawnt.nivela.domain.formatGlucose
import kotlinx.coroutines.delay
import tk.glucodata.NivelaBridge.Screen
import tk.glucodata.R

@Composable
fun SensorTab(ui: NivelaUi, state: DashboardState, nav: Nav, actions: NivelaActions) {
    val colors = NivelaTheme.colors
    Page(stringResource(R.string.nivela_tab_sensor), nav) {
        if (ui.sensors.isEmpty()) NoSensor(state)
        for (sensor in ui.sensors.sortedByDescending { it.name == state.main }) {
            SensorCard(sensor, state, nav, actions, several = ui.sensors.size > 1)
        }
        if (ui.sensors.isNotEmpty()) WideButton(stringResource(R.string.nivela_add_sensor), { nav.show(Sheet.Pair) }, primary = false, icon = R.drawable.nivela_ic_plus)
        if (ui.sensors.isNotEmpty()) ConnectionCard(ui.links, ui.sensors.size)
        if (ui.sensors.isEmpty()) WideButton(stringResource(R.string.nivela_pair), { nav.show(Sheet.Pair) }, icon = R.drawable.nivela_ic_sensor)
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
            if (state.fromNode) stringResource(R.string.nivela_no_sensor_node)
            else if (state.fromHome) stringResource(R.string.nivela_no_sensor_home, state.sensor ?: stringResource(R.string.nivela_home_sensor))
            else stringResource(R.string.nivela_no_sensor_note),
            NivelaType.body, colors.muted, Modifier.padding(top = 4.dp),
        )
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun SensorCard(sensor: SensorInfo, state: DashboardState, nav: Nav, actions: NivelaActions, several: Boolean) {
    val colors = NivelaTheme.colors
    val context = LocalContext.current
    val clock = rememberClock()
    val dates = rememberDates()
    val left = sensor.daysLeft(state.nowMs)
    val used = sensor.used(state.nowMs)
    Card {
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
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
            RoundButton(R.drawable.nivela_ic_ruler, stringResource(R.string.nivela_calibrate), colors.ink, { nav.show(Sheet.Calibrate) }, background = colors.surfaceSubtle)
            RoundButton(R.drawable.nivela_ic_bang, stringResource(R.string.nivela_sensor_details), colors.ink, { actions.open(Screen.Sensors) }, background = colors.surfaceSubtle)
        }
        if (used != null) {
            LifeBar(used, Modifier.padding(top = 14.dp))
            FlowRow(Modifier.fillMaxWidth().padding(top = 8.dp), Arrangement.SpaceBetween) {
                Text(stringResource(R.string.nivela_sensor_used, context.spanText(minOf(state.nowMs, sensor.endMs) - sensor.startMs)), NivelaType.smallStrong, colors.ink)
                if (left != 0) Text(stringResource(R.string.nivela_sensor_left, context.spanText(sensor.endMs - state.nowMs)), NivelaType.smallStrong, colors.ink)
            }
        }
        Column(Modifier.padding(top = 10.dp), Arrangement.spacedBy(2.dp)) {
            if (sensor.startMs > 0) Text(stringResource(R.string.nivela_sensor_started, dates.day(sensor.startMs), clock.time(sensor.startMs)), NivelaType.small, colors.muted)
            if (left != null && left > 0) Text(stringResource(R.string.nivela_sensor_ends, dates.day(sensor.endMs), clock.time(sensor.endMs)), NivelaType.small, colors.muted)
        }
    }
    val quiet = sensor.lastReadingMs <= 0 || state.nowMs - sensor.lastReadingMs > STALE_MS
    val signal = if (quiet) Signal.None else signalOf(sensor.rssi)
    RowsCard(
        { Line({ Icon(R.drawable.nivela_ic_target, colors.ink, size = 24.dp) }, sensor.family.label, sensor.name, if (!several) null else {
            {
                if (sensor.name == state.main) Pill(stringResource(R.string.nivela_sensor_in_use))
                else SmallButton(stringResource(R.string.nivela_sensor_use), { actions.useSensor(sensor.name) })
            }
        }) },
        {
            val since = when {
                sensor.linked -> stringResource(R.string.nivela_connected_since, clock.time(sensor.connectedMs))
                // Hay sensores que cuelgan entre una lectura y otra: solo es un corte si además no llega nada
                quiet && sensor.lostMs > 0 -> stringResource(R.string.nivela_lost_since, clock.time(sensor.lostMs))
                else -> null
            }
            val note = when {
                quiet -> since ?: stringResource(R.string.nivela_waiting)
                sensor.rssi != null -> listOfNotNull("${sensor.rssi} dBm", since?.replaceFirstChar(Char::lowercase)).joinToString(", ")
                else -> since ?: stringResource(R.string.nivela_signal_unknown)
            }
            // Sin medida de señal pero con lecturas al día, lo cierto es que está conectado
            val title = if (!quiet && sensor.rssi == null) stringResource(R.string.nivela_connected) else stringResource(R.string.nivela_signal, stringResource(signal.label).lowercase()).takeIf { signal != Signal.None } ?: stringResource(R.string.nivela_no_signal)
            Line({ Bars(if (!quiet && sensor.rssi == null) Signal.Good else signal) }, title, note)
        },
        if (sensor.lastReadingMs <= 0) null else {
            { LastReading(sensor, state) }
        },
    )
}

/** La antigüedad cuenta segundos: es como se nota que el sensor sigue vivo. Solo esta fila se repinta. */
@Composable
private fun LastReading(sensor: SensorInfo, state: DashboardState) {
    val now by produceState(state.nowMs, state.nowMs) {
        value = state.nowMs
        val start = SystemClock.elapsedRealtime()
        while (true) {
            delay(1_000)
            value = state.nowMs + SystemClock.elapsedRealtime() - start
        }
    }
    val seconds = ((now - sensor.lastReadingMs) / 1000).coerceAtLeast(0).toInt()
    val age = if (seconds < 120) stringResource(R.string.nivela_seconds_ago, seconds) else ageText(sensor.lastReadingMs, now)
    val latest = state.latest?.takeIf { !state.fromHome && (state.main == null || state.main == sensor.name) }
    val every = remember(state.readings) { cadenceMinutes(state.readings) }?.takeIf { latest != null }
    Line(
        { Icon(R.drawable.nivela_ic_clock, NivelaTheme.colors.ink, size = 24.dp) }, stringResource(R.string.nivela_last_reading, age),
        listOfNotNull(
            latest?.let { "${formatGlucose(it.mgdl, state.unit)} ${state.unit.label}" }, rememberClock().time(sensor.lastReadingMs),
            every?.let { stringResource(R.string.nivela_every_minutes, it).lowercase() },
        ).joinToString(", "),
    )
}

/** Líneas del registro que se enseñan; en memoria hay algunas más. */
private const val LOG_LINES = 15

/** Conexiones, lecturas y cortes, lo último primero. Sirve para entender un hueco en la curva. */
@Composable
private fun ConnectionCard(links: List<LinkEvent>, sensors: Int) {
    val colors = NivelaTheme.colors
    val clock = rememberClock()
    var open by rememberSaveable { mutableStateOf(false) }
    Fold(R.drawable.nivela_ic_bluetooth, stringResource(R.string.nivela_connection_log), stringResource(R.string.nivela_connection_log_note), open, { open = it }) {
        if (links.isEmpty()) Text(stringResource(R.string.nivela_connection_log_empty), NivelaType.small, colors.muted, Modifier.padding(bottom = 14.dp))
        for (event in links.takeLast(LOG_LINES).asReversed()) {
            Divider()
            val (color, name) = when (event.kind) {
                LinkKind.Connected -> colors.zones.inRange to stringResource(R.string.nivela_connected)
                LinkKind.Reading -> colors.accent to pluralStringResource(R.plurals.nivela_readings, event.count, event.count)
                LinkKind.Lost -> colors.zones.high to stringResource(R.string.nivela_connection_lost)
            }
            val time = clock.time(event.timeMs)
            val since = clock.time(event.sinceMs)
            Row(Modifier.fillMaxWidth().padding(vertical = 10.dp).semantics(mergeDescendants = true) { }, verticalAlignment = Alignment.CenterVertically) {
                Box(Modifier.size(12.dp).background(color, CircleShape))
                Column(Modifier.weight(1f).padding(horizontal = 12.dp)) {
                    Text(name, NivelaType.small, colors.ink)
                    if (sensors > 1) Text(event.sensor, NivelaType.small, colors.muted)
                }
                Text(if (since == time) time else stringResource(R.string.nivela_time_span, since, time), NivelaType.small, colors.muted)
            }
        }
    }
}

/**
 * Calibrar mientras la glucosa cambia rápido compara dos momentos distintos: el sensor va unos minutos atrás.
 * Con [several] lo advierte: el motor calcula el ajuste de cada sensor con la misma medición, no de uno solo.
 */
@Composable
fun CalibrateSheet(state: DashboardState, nav: Nav, actions: NivelaActions, several: Boolean) = SheetFrame(stringResource(R.string.nivela_calibrate), nav) {
    val fast = state.trend in setOf(Trend.DoubleUp, Trend.Up, Trend.Down, Trend.DoubleDown)
    val old = state.stale || state.fromHome
    Text(stringResource(if (several) R.string.nivela_calibrate_note_all else R.string.nivela_calibrate_note), NivelaType.body, NivelaTheme.colors.muted)
    if (old || fast) Text(stringResource(if (old) R.string.nivela_calibrate_old else R.string.nivela_calibrate_fast), NivelaType.label, NivelaTheme.colors.ink)
    WideButton(stringResource(R.string.nivela_calibrate_now), {
        nav.close()
        actions.open(Screen.Calibrate)
    }, enabled = !fast && !old)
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

/** Vida útil: lo que ya pasó, en gris; lo que queda, en color. */
@Composable
private fun LifeBar(used: Float, modifier: Modifier = Modifier) {
    val colors = NivelaTheme.colors
    Box(
        modifier.fillMaxWidth().height(14.dp).clip(CircleShape).drawBehind {
            drawRect(colors.surfaceSubtle)
            val from = size.width * used
            if (used < 1f) drawRoundRect(colors.accent, Offset(from, 0f), Size(size.width - from, size.height), CornerRadius(size.height / 2))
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
                SensorFamily.AidexX, SensorFamily.Dexcom, SensorFamily.CareSens, SensorFamily.ICan, SensorFamily.Anytime, SensorFamily.Medtrum -> plate(48f, 32f, 16f)
                SensorFamily.Sibionics, SensorFamily.AccuChek, SensorFamily.Ottai, SensorFamily.GlutecMq -> plate(38f, 36f, 12f)
            }
            if (family == SensorFamily.Libre || family == SensorFamily.Sibionics || family == SensorFamily.AccuChek) drawCircle(colors.accent, 4.5f * u, middle, style = stroke)
            else drawLine(colors.accent, middle - Offset(8 * u, 0f), middle + Offset(8 * u, 0f), 2.5f * u, StrokeCap.Round)
        },
    )
}
