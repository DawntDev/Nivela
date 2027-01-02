// SPDX-License-Identifier: GPL-3.0-or-later
package dev.dawnt.nivela.ui

import androidx.annotation.StringRes
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import dev.dawnt.nivela.domain.BluetoothRules
import dev.dawnt.nivela.domain.LinkStep
import dev.dawnt.nivela.domain.PastSensor
import dev.dawnt.nivela.domain.SensorDetail
import dev.dawnt.nivela.domain.SensorTask
import kotlinx.coroutines.delay
import tk.glucodata.R

internal const val SENSOR_DOCS = "$APP_DOCS#sensor"

/** Lo que el sensor permite, con lo que pasa al aceptarlo. */
private enum class SensorStep(@param:StringRes val title: Int, @param:StringRes val note: Int, @param:StringRes val yes: Int) {
    Finish(R.string.nivela_sensor_finish, R.string.nivela_sensor_finish_note, R.string.nivela_sensor_finish),
    Unpair(R.string.nivela_sensor_unpair, R.string.nivela_sensor_unpair_note, R.string.nivela_sensor_unpair),
    Restart(R.string.nivela_sensor_restart, R.string.nivela_sensor_restart_note, R.string.nivela_sensor_restart),
    Reset(R.string.nivela_sensor_reset, R.string.nivela_sensor_reset_note, R.string.nivela_sensor_reset),
}

/** Detalles de un sensor: dónde se corta la conexión y qué se puede hacer. */
@Composable
fun SensorSheet(name: String, state: DashboardState, nav: Nav, actions: NivelaActions) {
    val sensors = actions.sensors
    val colors = NivelaTheme.colors
    val browser = LocalUriHandler.current
    var changes by remember { mutableIntStateOf(0) }
    var found by remember(name) { mutableStateOf(sensors.detail(name)) }
    var bluetooth by remember { mutableStateOf(sensors.bluetooth()) }
    var asking by rememberSaveable { mutableStateOf<SensorStep?>(null) }
    var task by remember { mutableStateOf<SensorTask?>(null) }
    // El motor no avisa: se le mira mientras la hoja está abierta
    LaunchedEffect(name, changes) {
        while (true) {
            found = sensors.detail(name)
            bluetooth = sensors.bluetooth()
            delay(2_000)
        }
    }
    val finished = stringResource(R.string.nivela_sensor_finished, name)
    val resetMsg = stringResource(R.string.nivela_sensor_reset_done)
    fun apply(step: SensorStep) {
        asking = null
        when (step) {
            SensorStep.Finish -> {
                sensors.finish(name)
                nav.close()
                nav.toast = Toast(finished) { sensors.useAgain(name) }
            }
            SensorStep.Unpair -> { task = SensorTask(); sensors.unpair(name) { task = it } }
            SensorStep.Restart -> { task = SensorTask(); sensors.restart(name) { task = it } }
            SensorStep.Reset -> { sensors.resetTransmitter(name); changes++; nav.toast = Toast(resetMsg) }
        }
    }
    SheetFrame(stringResource(R.string.nivela_sensor_details), nav, full = true) {
        val detail = found
        if (detail == null) {
            Text(stringResource(R.string.nivela_sensor_gone), NivelaType.body, colors.muted)
            return@SheetFrame
        }
        Column {
            Text(detail.family.label, NivelaType.title, colors.ink)
            Text(listOfNotNull(detail.name, detail.address, detail.rssi?.let { "$it dBm" }).joinToString(" · "), NivelaType.small, colors.muted)
        }
        if (detail.unattended) Text(stringResource(if (bluetooth.on) R.string.nivela_sensor_unattended else R.string.nivela_sensor_bluetooth_off), NivelaType.label, colors.ink)
        else Steps(detail, state)
        if (!detail.unattended) {
            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                WideButton(stringResource(R.string.nivela_sensor_search_again), { sensors.searchAgain(name); changes++ }, primary = false, icon = R.drawable.nivela_ic_search)
                Text(stringResource(R.string.nivela_sensor_search_again_note), NivelaType.small, colors.muted, Modifier.padding(horizontal = 4.dp))
            }
        }
        Warmup(detail) { sensors.setWarmup(name, it); changes++ }
        val steps = buildList {
            if (detail.canReset) add(SensorStep.Reset)
            if (detail.canUnpair) { add(SensorStep.Unpair); add(SensorStep.Restart) }
            add(SensorStep.Finish)
        }
        // En el sitio de los botones: quien los tocó está mirando ahí
        val now = task
        val step = asking
        if (now != null) TaskCard(now) { task = null }
        else if (step != null) Ask(stringResource(step.title), stringResource(step.note), stringResource(step.yes), { apply(step) }) { asking = null }
        else RowsCard(*steps.map<SensorStep, @Composable () -> Unit> { step ->
            {
                SettingRow(
                    when (step) { SensorStep.Finish -> R.drawable.nivela_ic_close; SensorStep.Unpair -> R.drawable.nivela_ic_link; else -> R.drawable.nivela_ic_history },
                    stringResource(step.title), if (step == SensorStep.Reset && detail.resetting) stringResource(R.string.nivela_sensor_reset_done) else null, tint = colors.muted,
                ) { SmallButton(stringResource(R.string.nivela_sensor_do), { asking = step }, description = stringResource(step.title)) }
            }
        }.toTypedArray())
        BluetoothFold(detail, bluetooth) { sensors.setBluetooth(it); changes++ }
        if (detail.facts.isNotEmpty()) {
            var open by rememberSaveable { mutableStateOf(false) }
            Fold(R.drawable.nivela_ic_info, stringResource(R.string.nivela_sensor_facts), stringResource(R.string.nivela_sensor_facts_note), open, { open = it }) {
                Text(detail.facts, NivelaType.small, colors.ink, Modifier.padding(bottom = 14.dp))
            }
        }
        WideButton(stringResource(R.string.nivela_clarity_docs), { runCatching { browser.openUri(SENSOR_DOCS) } }, primary = false)
    }
}

/** Conexión, clave y glucosa, en el orden en que tienen que salir bien. */
@Composable
private fun Steps(detail: SensorDetail, state: DashboardState) = RowsCard(
    { Step(R.string.nivela_sensor_link, detail.link, state, false) },
    { Step(R.string.nivela_sensor_key, detail.key, state, true) },
    { Step(R.string.nivela_sensor_glucose, detail.glucose, state, true) },
)

/** [errors]: su segunda hora es un fallo. En la conexión es un corte, que en muchos sensores es lo normal. */
@Composable
private fun Step(@StringRes title: Int, step: LinkStep, state: DashboardState, errors: Boolean) {
    val colors = NivelaTheme.colors
    val moment = momentText()
    val text = when {
        !step.happened -> stringResource(R.string.nivela_sensor_step_none)
        step.failing -> listOfNotNull(
            stringResource(if (errors) R.string.nivela_sensor_step_failed else R.string.nivela_sensor_step_cut, moment(step.failedMs, state.nowMs)),
            if (step.okMs > 0) stringResource(R.string.nivela_sensor_step_before, moment(step.okMs, state.nowMs)) else null,
            step.note.ifEmpty { null },
        ).joinToString("\n")
        else -> stringResource(R.string.nivela_sensor_step_ok, moment(step.okMs, state.nowMs))
    }
    val bad = step.failing && errors
    Line({ Icon(if (!step.happened) R.drawable.nivela_ic_clock else if (bad) R.drawable.nivela_ic_warn else R.drawable.nivela_ic_check, if (bad) colors.zones.high else if (step.happened && !step.failing) colors.zones.inRange else colors.muted, size = 22.dp) }, stringResource(title), text)
}

/** Minutos del principio que no cuentan en la curva, las estadísticas ni las alarmas. */
@Composable
private fun Warmup(detail: SensorDetail, onChange: (Int) -> Unit) = RowsCard({
    val change = { by: Int -> onChange(((detail.warmup / WARMUP_STEP) * WARMUP_STEP + by).coerceIn(detail.warmupFloor, WARMUP_MAX)) }
    SettingRow(R.drawable.nivela_ic_clock, stringResource(R.string.nivela_sensor_warmup), stringResource(R.string.nivela_sensor_warmup_note, detail.warmup)) {
        Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            RoundButton(R.drawable.nivela_ic_minus, stringResource(R.string.nivela_less), NivelaTheme.colors.ink, { change(-WARMUP_STEP) }, background = NivelaTheme.colors.surfaceSubtle)
            RoundButton(R.drawable.nivela_ic_plus, stringResource(R.string.nivela_more), NivelaTheme.colors.ink, { change(WARMUP_STEP) }, background = NivelaTheme.colors.surfaceSubtle)
        }
    }
})

private const val WARMUP_STEP = 5

/** El motor lo guarda en un byte. */
private const val WARMUP_MAX = 255

@Composable
private fun BluetoothFold(detail: SensorDetail, rules: BluetoothRules, onChange: (BluetoothRules) -> Unit) {
    var open by rememberSaveable { mutableStateOf(false) }
    Fold(R.drawable.nivela_ic_bluetooth, stringResource(R.string.nivela_sensor_bluetooth), stringResource(R.string.nivela_sensor_bluetooth_note), open, { open = it }) {
        Divider()
        SwitchRow(R.drawable.nivela_ic_bluetooth, stringResource(R.string.nivela_sensor_use_bluetooth), stringResource(R.string.nivela_sensor_use_bluetooth_note), rules.on, { onChange(rules.copy(on = it)) })
        if (detail.usesClock) {
            Divider()
            SwitchRow(R.drawable.nivela_ic_clock, stringResource(R.string.nivela_sensor_clock), stringResource(R.string.nivela_sensor_clock_note), rules.clock, { onChange(rules.copy(clock = it)) })
        }
        if (detail.hasHistory) {
            Divider()
            SwitchRow(R.drawable.nivela_ic_history, stringResource(R.string.nivela_sensor_history), stringResource(R.string.nivela_sensor_history_note), rules.history, { onChange(rules.copy(history = it)) })
        }
        Divider()
        SwitchRow(R.drawable.nivela_ic_battery, stringResource(R.string.nivela_sensor_turbo), stringResource(R.string.nivela_sensor_turbo_note), rules.turbo, { onChange(rules.copy(turbo = it)) })
        Divider()
        SwitchRow(R.drawable.nivela_ic_phone, stringResource(R.string.nivela_sensor_system), stringResource(R.string.nivela_sensor_system_note), rules.system, { onChange(rules.copy(system = it)) })
    }
}

/** Cómo va lo que se le pidió al sensor; se puede cerrar cuando acaba. */
@Composable
private fun TaskCard(task: SensorTask, onClose: () -> Unit) {
    val colors = NivelaTheme.colors
    Column(
        Modifier.fillMaxWidth().background(colors.surface, CardShape).padding(18.dp).semantics { liveRegion = LiveRegionMode.Polite },
        Arrangement.spacedBy(10.dp),
    ) {
        Text(
            stringResource(if (!task.done) R.string.nivela_sensor_task else if (task.ok) R.string.nivela_sensor_task_ok else R.string.nivela_sensor_task_failed),
            NivelaType.title, colors.ink, Modifier.semantics { heading() },
        )
        if (task.message.isNotEmpty()) Text(task.message, NivelaType.small, colors.muted)
        if (!task.done) Text(stringResource(R.string.nivela_sensor_task_note), NivelaType.small, colors.muted)
        else WideButton(stringResource(R.string.nivela_close), onClose, primary = false)
    }
}

/** Pregunta antes de hacer algo que no se deshace con un toque. */
@Composable
internal fun Ask(title: String, note: String, yes: String, onYes: () -> Unit, onNo: () -> Unit) = Column(
    Modifier.fillMaxWidth().background(WarnFill, CardShape).padding(18.dp).semantics { liveRegion = LiveRegionMode.Polite },
    Arrangement.spacedBy(10.dp),
) {
    Text(title, NivelaType.title, WarnInk, Modifier.semantics { heading() })
    Text(note, NivelaType.small, WarnInk)
    WideButton(yes, onYes, background = WarnInk, ink = WarnFill)
    WideButton(stringResource(R.string.nivela_cancel), onNo, background = WarnFill, ink = WarnInk)
}

/** Los sensores que ya no se leen. Su historial sigue guardado. [active]: los que sí, para saber cuándo mirar otra vez. */
@Composable
internal fun PastSensors(sensors: SensorActions, active: List<String>, onUse: (PastSensor) -> Unit) {
    var open by rememberSaveable { mutableStateOf(false) }
    val past = remember(open, active) { sensors.past() }
    if (past.isEmpty()) return
    val colors = NivelaTheme.colors
    val dates = rememberDates()
    Fold(R.drawable.nivela_ic_history, stringResource(R.string.nivela_sensor_past), stringResource(R.string.nivela_sensor_past_note), open, { open = it }, tint = colors.muted) {
        for (sensor in past.take(PAST_LINES)) {
            Divider()
            val from = sensor.startMs.takeIf { it > 0 }?.let(dates::day)
            val to = sensor.lastReadingMs.takeIf { it > 0 }?.let(dates::day)
            SettingRow(
                R.drawable.nivela_ic_sensor, sensor.family.label,
                listOfNotNull(sensor.name, if (from != null && to != null) stringResource(R.string.nivela_time_span, from, to) else from).joinToString("\n"), tint = colors.muted,
            ) { SmallButton(stringResource(R.string.nivela_sensor_use_again), { onUse(sensor); open = false }, description = "${stringResource(R.string.nivela_sensor_use_again)} ${sensor.name}") }
        }
    }
}

private const val PAST_LINES = 10
