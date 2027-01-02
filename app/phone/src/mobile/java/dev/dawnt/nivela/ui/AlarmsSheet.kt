// SPDX-License-Identifier: GPL-3.0-or-later
package dev.dawnt.nivela.ui

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.focusable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.Orientation
import androidx.compose.foundation.gestures.draggable
import androidx.compose.foundation.gestures.rememberDraggableState
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.ProgressBarRangeInfo
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.progressBarRangeInfo
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.setProgress
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.dawnt.nivela.data.Problem
import dev.dawnt.nivela.data.Tone
import dev.dawnt.nivela.domain.AlarmKind
import dev.dawnt.nivela.domain.AlarmLimits
import dev.dawnt.nivela.domain.AlarmSwitches
import dev.dawnt.nivela.domain.GlucoseUnit
import dev.dawnt.nivela.domain.MGDL_PER_MMOL
import dev.dawnt.nivela.domain.allows
import dev.dawnt.nivela.domain.formatGlucose
import tk.glucodata.R
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.ln
import kotlin.math.roundToInt

/** El menú de alarmas. Se abre desde Ajustes. */
@Composable
fun AlarmsSheet(ui: NivelaUi, state: DashboardState, nav: Nav, actions: NivelaActions) = SheetFrame(stringResource(R.string.nivela_alarms), nav, full = true) {
    if (missing(ui, actions).isNotEmpty()) Summary(ui, actions)
    AlarmScale(ui.settings.alarms, state.unit)
    AlarmSettings(ui, state.unit, nav, actions, remember { Setting.entries.filterTo(LinkedHashSet()) { it.group == SettingGroup.Alarms } }, titles = true)
}

/** Los ajustes de alarmas que están en [found], también para el buscador de Ajustes. */
@Composable
internal fun AlarmSettings(ui: NivelaUi, unit: GlucoseUnit, nav: Nav, actions: NivelaActions, found: Set<Setting>, titles: Boolean = false) {
    val colors = NivelaTheme.colors
    val on = ui.settings.alarms
    val change = { new: (AlarmSwitches) -> AlarmSwitches -> actions.update { it.copy(alarms = new(it.alarms)) } }
    val level = { mgdl: Number -> "${formatGlucose(mgdl.toDouble(), unit)} ${unit.label}" }
    val urgentOff = stringResource(R.string.nivela_urgent_was_off)
    var open by rememberSaveable { mutableStateOf<AlarmKind?>(null) }

    @Composable
    fun Limit(kind: AlarmKind, icon: Int, title: Int, tint: Color, onSwitch: (Boolean) -> Unit) = LimitRow(
        kind, icon, stringResource(title), tint, on, unit, open == kind, { open = if (it) kind else null }, onSwitch, { limits -> change { it.copy(limits = limits(it.limits)) } },
    )

    if (titles) SectionHeader(stringResource(R.string.nivela_alarms_glucose), null, Modifier.padding(top = 8.dp))
    FoundRows(
        found.row(Setting.Urgent) {
            Limit(AlarmKind.Urgent, R.drawable.nivela_ic_warn, R.string.nivela_alarm_urgent, colors.zones.veryLow) { value ->
                change { it.copy(urgent = value) }
                nav.toast = if (value) null else Toast(urgentOff) { change { it.copy(urgent = true) } }
            }
        },
        found.row(Setting.Low) { Limit(AlarmKind.Low, R.drawable.nivela_ic_down, R.string.nivela_alarm_low, colors.zones.low) { v -> change { it.copy(low = v) } } },
        found.row(Setting.Elevated) { Limit(AlarmKind.Elevated, R.drawable.nivela_ic_up, R.string.nivela_alarm_elevated, colors.zones.high) { v -> change { it.copy(elevated = v) } } },
        found.row(Setting.High) { Limit(AlarmKind.High, R.drawable.nivela_ic_warn, R.string.nivela_alarm_high, colors.zones.veryHigh) { v -> change { it.copy(high = v) } } },
    )
    if (titles) SectionHeader(stringResource(R.string.nivela_alarms_other), null, Modifier.padding(top = 8.dp))
    FoundRows(
        found.row(Setting.Lost) {
            SwitchRow(R.drawable.nivela_ic_sensor, stringResource(R.string.nivela_alarm_lost), stringResource(R.string.nivela_alarm_lost_note), on.lost, { v -> change { it.copy(lost = v) } }, tint = colors.muted)
        },
        found.row(Setting.SensorEnd) {
            SwitchRow(R.drawable.nivela_ic_clock, stringResource(R.string.nivela_alarm_sensor), stringResource(R.string.nivela_alarm_sensor_note), on.sensorEnd, { v -> change { it.copy(sensorEnd = v) } }, tint = colors.muted)
        },
        found.row(Setting.Forecast) {
            SwitchRow(R.drawable.nivela_ic_curve, stringResource(R.string.nivela_alarm_forecast), stringResource(R.string.nivela_alarm_forecast_note, level(AlarmLimits.FAST), level(on.limits.low)), on.forecast, { v -> change { it.copy(forecast = v) } }, tint = colors.zones.low)
        },
        found.row(Setting.Rate) {
            SwitchRow(R.drawable.nivela_ic_arrow, stringResource(R.string.nivela_alarm_rate), stringResource(R.string.nivela_alarm_rate_note, level(AlarmLimits.FAST)), on.rate, { v -> change { it.copy(rate = v) } }, tint = colors.zones.high)
        },
    )
    if (titles) SectionHeader(stringResource(R.string.nivela_alarms_sound), null, Modifier.padding(top = 8.dp))
    FoundRows(
        found.row(Setting.Tone) { Tones(ui.settings.tone) { tone -> actions.update { it.copy(tone = tone) }; actions.preview(tone) } },
        found.row(Setting.VibrateFirst) {
            SwitchRow(R.drawable.nivela_ic_vibrate, stringResource(R.string.nivela_vibrate_first), stringResource(R.string.nivela_vibrate_first_note), ui.settings.vibrateFirst, { v -> actions.update { it.copy(vibrateFirst = v) } })
        },
        found.row(Setting.Speak) {
            SwitchRow(R.drawable.nivela_ic_volume, stringResource(R.string.nivela_speak), stringResource(R.string.nivela_speak_note), ui.settings.speak, { v -> actions.update { it.copy(speak = v) } })
        },
        found.row(Setting.OpenAppOnAlarm) {
            val missingOverlay = Problem.Overlay in ui.problems
            SwitchRow(
                R.drawable.nivela_ic_expand,
                stringResource(R.string.nivela_alarm_open),
                stringResource(if (missingOverlay) R.string.nivela_alarm_open_missing else R.string.nivela_alarm_open_note),
                ui.settings.openAppOnAlarm && !missingOverlay,
                { v ->
                    actions.update { it.copy(openAppOnAlarm = v) }
                    if (v && missingOverlay) actions.fix(Problem.Overlay)
                },
            )
        },
        found.row(Setting.Volume) { VolumeRow(ui.problems, actions) },
        found.row(Setting.AlarmDnd) { DndRow(ui.problems, actions, R.string.nivela_dnd_permission, R.string.nivela_dnd_ok, R.string.nivela_dnd_missing) },
    )
    if (Setting.Test in found) WideButton(stringResource(R.string.nivela_test_alarm), actions::testAlarm, icon = R.drawable.nivela_ic_play)
}

private const val SCALE_MIN = 40.0
private const val SCALE_MAX = 400.0

/** Logarítmica: así 54 y 70 quedan tan separados como 180 y 250. */
private fun at(mgdl: Int): Float = (ln(mgdl / SCALE_MIN) / ln(SCALE_MAX / SCALE_MIN)).toFloat()

/** La barra de glucosa, con una campana donde empieza a sonar cada alarma encendida. */
@Composable
private fun AlarmScale(on: AlarmSwitches, unit: GlucoseUnit) {
    val colors = NivelaTheme.colors
    val kinds = AlarmLimits.KINDS.filter(on::allows)
    val names = kinds.map { "${stringResource(it.short)} ${formatGlucose(on.limits[it].toDouble(), unit)}" }
    val spoken = if (names.isEmpty()) stringResource(R.string.nivela_alarm_scale_none) else stringResource(R.string.nivela_alarm_scale, names.joinToString(", "))
    val color = { kind: AlarmKind ->
        when (kind) {
            AlarmKind.Urgent -> colors.zones.veryLow
            AlarmKind.Low -> colors.zones.low
            AlarmKind.Elevated -> colors.zones.high
            else -> colors.zones.veryHigh
        }
    }
    Card(Modifier.clearAndSetSemantics { contentDescription = spoken }) {
        BoxWithConstraints(Modifier.fillMaxWidth().height(80.dp)) {
            val width = maxWidth
            Box(
                Modifier.fillMaxWidth().padding(top = 62.dp).height(18.dp).clip(CircleShape).background(colors.surfaceSubtle).drawBehind {
                    kinds.forEachIndexed { i, kind ->
                        val low = kind == AlarmKind.Urgent || kind == AlarmKind.Low
                        val from = if (!low) at(on.limits[kind]) else if (i == 0) 0f else at(on.limits[kinds[i - 1]])
                        val to = if (low) at(on.limits[kind]) else kinds.getOrNull(i + 1)?.let { at(on.limits[it]) } ?: 1f
                        drawRect(color(kind), Offset(from * size.width, 0f), Size((to - from) * size.width - if (to < 1f) 2.dp.toPx() else 0f, size.height))
                    }
                },
            )
            val scale = LocalDensity.current.fontScale
            for (kind in kinds) Column(Modifier.offset(width * at(on.limits[kind]) - 24.dp).width(48.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                Text(
                    formatGlucose(on.limits[kind].toDouble(), unit), NivelaType.smallStrong.copy(textAlign = TextAlign.Center, fontSize = (15 * minOf(scale, 1.2f) / scale).sp, lineHeight = (20 * minOf(scale, 1.1f) / scale).sp),
                    colors.ink, maxLines = 1,
                )
                Box(Modifier.size(28.dp).background(color(kind), CircleShape), Alignment.Center) { Icon(R.drawable.nivela_ic_bell, colors.surface, size = 17.dp) }
                Box(Modifier.width(3.dp).height(14.dp).background(color(kind)))
            }
        }
    }
}

private val AlarmKind.short: Int
    get() = when (this) {
        AlarmKind.Urgent -> R.string.nivela_alarm_urgent
        AlarmKind.Low -> R.string.nivela_alarm_low
        AlarmKind.Elevated -> R.string.nivela_alarm_elevated
        else -> R.string.nivela_alarm_high
    }

private fun every(minutes: Int): Int = when (minutes) {
    30 -> R.string.nivela_every_half
    60 -> R.string.nivela_every_hour
    90 -> R.string.nivela_every_hour_half
    else -> R.string.nivela_every_two
}

/** Tocar la fila abre su límite; el interruptor va aparte. Encenderla también la abre. */
@Composable
private fun LimitRow(
    kind: AlarmKind, icon: Int, title: String, tint: Color, on: AlarmSwitches, unit: GlucoseUnit,
    open: Boolean, onOpen: (Boolean) -> Unit, onSwitch: (Boolean) -> Unit, onLimits: ((AlarmLimits) -> AlarmLimits) -> Unit,
) {
    val colors = NivelaTheme.colors
    val limits = on.limits
    val checked = on.allows(kind)
    val shown = open && checked
    val low = kind == AlarmKind.Urgent || kind == AlarmKind.Low
    val value = formatGlucose(limits[kind].toDouble(), unit)
    val note = when {
        kind == AlarmKind.Elevated -> stringResource(R.string.nivela_more_than_every, value, stringResource(every(limits.elevatedEvery)))
        else -> stringResource(if (low) R.string.nivela_less_than else R.string.nivela_more_than, value)
    }
    val turn = animateFloatAsState(if (shown) -90f else 90f, tween(200), label = "chevron")
    val spoken = stringResource(if (shown) R.string.nivela_expanded else R.string.nivela_collapsed)
    SettingRow(
        icon, title, note,
        if (checked) Modifier.clickable(remember { MutableInteractionSource() }, null, role = Role.Button) { onOpen(!shown) }.semantics { stateDescription = spoken } else Modifier,
        tint,
    ) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            if (checked) Icon(R.drawable.nivela_ic_chevron, colors.muted, Modifier.graphicsLayer { rotationZ = turn.value })
            Box(
                Modifier.size(52.dp, 48.dp).toggleable(checked, remember { MutableInteractionSource() }, null, role = Role.Switch) { onSwitch(it); onOpen(it) }
                    .semantics { contentDescription = title },
                Alignment.Center,
            ) { SwitchMark(checked) }
        }
    }
    AnimatedVisibility(shown, enter = expandVertically(tween(260, easing = Motion.EaseOut)) + fadeIn(), exit = shrinkVertically(tween(200, easing = Motion.EaseOut)) + fadeOut()) {
        Column(Modifier.padding(bottom = 16.dp)) {
            val name = stringResource(R.string.nivela_alarm_limit, title)
            val range = limits.range(kind)
            val step = { direction: Int -> onLimits { it.with(kind, nextLimit(it[kind], direction, low, unit)) } }
            Row(Modifier.fillMaxWidth(), Arrangement.Center, Alignment.CenterVertically) {
                StepButton(R.drawable.nivela_ic_minus, "${stringResource(R.string.nivela_less)}. $name", limits[kind] > range.first) { step(-1) }
                Row(Modifier.width(150.dp), Arrangement.Center, Alignment.Bottom) {
                    Text(value, NivelaType.metric.copy(fontSize = 34.sp, lineHeight = 38.sp), colors.ink, maxLines = 1)
                    Text(unit.label, NivelaType.small, colors.muted, Modifier.padding(start = 5.dp, bottom = 4.dp), maxLines = 1)
                }
                StepButton(R.drawable.nivela_ic_plus, "${stringResource(R.string.nivela_more)}. $name", limits[kind] < range.last) { step(1) }
            }
            LimitSlider(limits[kind], range, if (low) 1 else 5, name, "$value ${unit.label}", { mgdl -> onLimits { it.with(kind, mgdl) } }, Modifier.padding(top = 4.dp))
            if (kind == AlarmKind.Elevated) {
                Text(stringResource(R.string.nivela_alarm_again_every), NivelaType.small, colors.ink, Modifier.padding(top = 8.dp, bottom = 8.dp))
                val perRow = if (LocalDensity.current.fontScale > 1.3f) 2 else 4
                Column(Modifier.selectableGroup(), Arrangement.spacedBy(8.dp)) {
                    for (row in AlarmLimits.EVERY.chunked(perRow)) Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        for (minutes in row) {
                            val chosen = minutes == limits.elevatedEvery
                            Box(
                                Modifier.weight(1f).heightIn(min = 48.dp).clip(RoundedCornerShape(16.dp)).background(if (chosen) colors.accent else colors.surfaceSubtle)
                                    .selectable(chosen, role = Role.RadioButton) { onLimits { it.copy(elevatedEvery = minutes) } }.padding(horizontal = 2.dp),
                                Alignment.Center,
                            ) {
                                Text(
                                    stringResource(if (minutes == 60) R.string.nivela_every_hour_long else every(minutes)),
                                    NivelaType.smallStrong.copy(textAlign = TextAlign.Center), if (chosen) colors.onAccent else colors.ink, maxLines = 1,
                                )
                            }
                        }
                    }
                }
            }
        }
    }
}

/** Los altos van de 5 en 5 mg/dL (0.5 mmol/L) y los bajos de 1 en 1 (0.1): ahí cada punto cuenta. */
internal fun nextLimit(mgdl: Int, direction: Int, fine: Boolean, unit: GlucoseUnit): Int = when {
    unit == GlucoseUnit.MmolL -> (((mgdl / MGDL_PER_MMOL * 10).roundToInt() + direction * if (fine) 1 else 5) / 10.0 * MGDL_PER_MMOL).roundToInt()
    fine -> mgdl + direction
    direction > 0 -> (floor(mgdl / 5.0).toInt() + 1) * 5
    else -> (ceil(mgdl / 5.0).toInt() - 1) * 5
}

@Composable
private fun StepButton(icon: Int, description: String, enabled: Boolean, onClick: () -> Unit) {
    val colors = NivelaTheme.colors
    Pressable(
        onClick, colors.surfaceSubtle, colors.ink,
        Modifier.size(48.dp).graphicsLayer { alpha = if (enabled) 1f else 0.45f }.semantics { contentDescription = description }, CircleShape, enabled = enabled,
    ) { Icon(icon, colors.ink, size = 22.dp) }
}

@Composable
private fun LimitSlider(value: Int, range: IntRange, step: Int, name: String, spoken: String, onChange: (Int) -> Unit, modifier: Modifier = Modifier) {
    val colors = NivelaTheme.colors
    val density = LocalDensity.current
    val current by rememberUpdatedState(value)
    val change by rememberUpdatedState(onChange)
    val limits by rememberUpdatedState(range)
    var exact by remember { mutableFloatStateOf(0f) }
    val span = (range.last - range.first).coerceAtLeast(1)
    val snap = { v: Float -> ((v / step).roundToInt() * step).coerceIn(limits) }
    BoxWithConstraints(modifier.fillMaxWidth().height(44.dp)) {
        // El tope no se sale de la tarjeta: recorre el ancho menos su tamaño
        val travel = maxWidth - 28.dp
        val mgdlAt = { px: Float -> limits.first + (with(density) { px.toDp() } - 14.dp) / travel * (limits.last - limits.first) }
        val part = (value - range.first).toFloat() / span
        Box(
            Modifier.fillMaxWidth().height(44.dp)
                .pointerInput(Unit) { detectTapGestures { change(snap(mgdlAt(it.x))) } }
                .draggable(
                    rememberDraggableState { delta ->
                        exact += with(density) { delta.toDp() } / travel * (limits.last - limits.first)
                        val next = snap(exact)
                        if (next != current) change(next)
                    },
                    Orientation.Horizontal,
                    onDragStarted = { exact = current.toFloat() },
                )
                .onKeyEvent { event ->
                    val move = when (event.key) {
                        Key.DirectionLeft -> -step
                        Key.DirectionRight -> step
                        else -> return@onKeyEvent false
                    }
                    if (event.type == KeyEventType.KeyDown) change((current + move).coerceIn(limits))
                    true
                }
                .focusable()
                .semantics {
                    contentDescription = name
                    stateDescription = spoken
                    progressBarRangeInfo = ProgressBarRangeInfo(value.toFloat(), range.first.toFloat()..range.last.toFloat())
                    setProgress { change(snap(it)); true }
                }
                .drawBehind {
                    val thick = 6.dp.toPx()
                    val top = (size.height - thick) / 2
                    val edge = 14.dp.toPx() + (size.width - 28.dp.toPx()) * part
                    drawRoundRect(colors.switchOff, Offset(0f, top), Size(size.width, thick), CornerRadius(thick))
                    drawRoundRect(colors.accent, Offset(0f, top), Size(edge, thick), CornerRadius(thick))
                },
        )
        Box(Modifier.padding(top = 8.dp).offset(travel * part).size(28.dp).shadow(3.dp, CircleShape).background(Color.White, CircleShape).border(3.dp, colors.accent, CircleShape))
    }
}

private val Tone.label: Int
    get() = when (this) {
        Tone.Pico -> R.string.nivela_tone_pico
        Tone.Bell -> R.string.nivela_tone_bell
        Tone.Siren -> R.string.nivela_tone_siren
        Tone.Soft -> R.string.nivela_tone_soft
    }

private val Tone.wave: List<Int>
    get() = when (this) {
        Tone.Pico -> listOf(8, 14, 22, 14, 8)
        Tone.Bell -> listOf(24, 18, 13, 9, 5)
        Tone.Siren -> listOf(10, 24, 10, 24, 10)
        Tone.Soft -> listOf(6, 10, 13, 10, 6)
    }

@Composable
private fun Tones(selected: Tone, onPick: (Tone) -> Unit) {
    val colors = NivelaTheme.colors
    Column(Modifier.padding(vertical = 14.dp)) {
        Text(stringResource(R.string.nivela_tone), NivelaType.label, colors.ink)
        Text(stringResource(R.string.nivela_tone_note), NivelaType.small, colors.muted)
        val perRow = if (LocalDensity.current.fontScale > 1.3f) 2 else 4
        Column(Modifier.padding(top = 12.dp).selectableGroup(), Arrangement.spacedBy(8.dp)) {
            for (row in Tone.entries.chunked(perRow)) Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                for (tone in row) {
                    val on = tone == selected
                    val ink = if (on) colors.onAccent else colors.ink
                    Column(
                        Modifier.weight(1f).clip(RoundedCornerShape(16.dp)).background(if (on) colors.accent else colors.surfaceSubtle)
                            .selectable(on, role = Role.RadioButton) { onPick(tone) }.padding(vertical = 12.dp),
                        horizontalAlignment = Alignment.CenterHorizontally,
                    ) {
                        Box(
                            Modifier.size(34.dp, 26.dp).drawBehind {
                                tone.wave.forEachIndexed { i, height ->
                                    val h = height.dp.toPx()
                                    drawRoundRect(ink, Offset((i * 7 + 1).dp.toPx(), (size.height - h) / 2), Size(4.dp.toPx(), h), CornerRadius(2.dp.toPx()))
                                }
                            },
                        )
                        Text(stringResource(tone.label), NivelaType.smallStrong.copy(fontSize = 14.sp), ink, Modifier.padding(top = 6.dp), maxLines = 1)
                    }
                }
            }
        }
    }
}

