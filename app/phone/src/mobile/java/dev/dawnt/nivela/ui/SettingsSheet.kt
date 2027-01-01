// SPDX-License-Identifier: GPL-3.0-or-later
package dev.dawnt.nivela.ui

import androidx.annotation.StringRes
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.focusable
import androidx.compose.foundation.gestures.Orientation
import androidx.compose.foundation.gestures.draggable
import androidx.compose.foundation.gestures.rememberDraggableState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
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
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.clipPath
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.ProgressBarRangeInfo
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.progressBarRangeInfo
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.setProgress
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.dawnt.nivela.alarm.Notifications
import dev.dawnt.nivela.alarm.title
import dev.dawnt.nivela.data.Problem
import dev.dawnt.nivela.data.Settings
import dev.dawnt.nivela.data.ThemeChoice
import dev.dawnt.nivela.data.Tone
import dev.dawnt.nivela.domain.AlarmLimits
import dev.dawnt.nivela.domain.AlarmSwitches
import dev.dawnt.nivela.domain.GlucoseUnit
import dev.dawnt.nivela.domain.GlucoseZone
import dev.dawnt.nivela.domain.Standard
import dev.dawnt.nivela.domain.TargetRange
import dev.dawnt.nivela.domain.computeStats
import dev.dawnt.nivela.domain.formatGlucose
import dev.dawnt.nivela.domain.zoneShares
import kotlin.math.roundToInt
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import tk.glucodata.NivelaBridge.Screen
import tk.glucodata.R

@Composable
fun SettingsSheet(ui: NivelaUi, state: DashboardState, nav: Nav, actions: NivelaActions) = SheetFrame(stringResource(R.string.nivela_settings), nav, full = true) {
    var query by rememberSaveable { mutableStateOf("") }
    val searching = query.isNotBlank()
    val context = LocalContext.current
    val config = LocalConfiguration.current
    // Lo que en este teléfono no se enseña, tampoco se encuentra
    val hidden = setOfNotNull(
        Setting.Bluetooth.takeIf { ui.sensors.isEmpty() },
        Setting.Mirror.takeIf { ui.settings.server == null },
        Setting.Link.takeIf { ui.settings.server != null },
        Setting.Clarity.takeIf { !ui.clarity.available },
    )
    val found = remember(query, config) { searchSettings(query) { context.getString(it) } } - hidden
    SearchField(query, { query = it })
    if (!searching) Summary(ui, actions)
    if (found.isEmpty()) Text(
        stringResource(R.string.nivela_search_none, query.trim()), NivelaType.body, NivelaTheme.colors.muted,
        Modifier.padding(horizontal = 4.dp, vertical = 12.dp).semantics { liveRegion = LiveRegionMode.Polite },
    )
    // El teclado, el foco y lo desplegado no se mezclan entre grupos aunque aparezcan y desaparezcan
    for (group in SettingGroup.entries) if (found.any { it.group == group }) key(group) {
        when (group) {
            SettingGroup.Alarms -> Alarms(ui, state.unit, nav, actions, found)
            SettingGroup.Foods -> Section(R.string.nivela_foods, R.string.nivela_foods_note) { FoodCatalog(ui, actions, found) { nav.show(Sheet.Foods) } }
            SettingGroup.Units -> Units(ui, state, actions)
            SettingGroup.Appearance -> Appearance(ui.settings, state.unit, actions, found)
            SettingGroup.Permissions -> Permissions(ui, actions, found)
            SettingGroup.Server -> Server(ui, state, nav, actions, found)
            SettingGroup.Advanced -> Advanced(ui.settings, nav, actions, found, searching)
        }
    }
}

/** La fila, o null si la búsqueda no la incluye. */
private fun Set<Setting>.row(setting: Setting, row: @Composable () -> Unit): (@Composable () -> Unit)? = row.takeIf { setting in this }

@Composable
private fun FoundRows(vararg rows: (@Composable () -> Unit)?) {
    if (rows.any { it != null }) RowsCard(*rows)
}

@Composable
private fun Section(title: Int, note: Int, content: @Composable ColumnScope.() -> Unit) {
    Column(Modifier.padding(top = 12.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
        SectionHeader(stringResource(title), stringResource(note))
        content()
    }
}

private class Missing(@param:StringRes val text: Int, @param:StringRes val button: Int, val fix: () -> Unit)

/** Lo que impide que las alarmas suenen, lo más grave primero. */
private fun missing(ui: NivelaUi, actions: NivelaActions): List<Missing> = buildList {
    val fix = R.string.nivela_fix_now
    if (!ui.settings.monitor) add(Missing(R.string.nivela_warn_monitor, R.string.nivela_monitor_on) { actions.update { it.copy(monitor = true) } })
    if (!ui.settings.alarms.urgent) {
        add(Missing(R.string.nivela_warn_urgent, R.string.nivela_urgent_on) { actions.update { it.copy(alarms = it.alarms.copy(urgent = true)) } })
    }
    for (problem in Problem.entries) if (problem in ui.problems) add(
        when (problem) {
            Problem.Volume -> Missing(R.string.nivela_warn_volume, R.string.nivela_raise_volume) { actions.fix(problem) }
            Problem.DndMutesAlarms -> Missing(R.string.nivela_warn_dnd_mutes, fix) { actions.fix(problem) }
            Problem.Notifications -> Missing(R.string.nivela_warn_notifications, fix) { actions.fix(problem) }
            Problem.Dnd -> Missing(R.string.nivela_warn_dnd, fix) { actions.fix(problem) }
            Problem.FullScreen -> Missing(R.string.nivela_warn_full_screen, fix) { actions.fix(problem) }
            Problem.Battery -> Missing(R.string.nivela_warn_battery, fix) { actions.fix(problem) }
            Problem.Bluetooth -> Missing(R.string.nivela_warn_bluetooth, fix) { actions.fix(problem) }
            Problem.Overlay -> continue
        },
    )
}

@Composable
private fun Summary(ui: NivelaUi, actions: NivelaActions) {
    val colors = NivelaTheme.colors
    val missing = missing(ui, actions)
    val ok = missing.isEmpty()
    val ink = if (ok) colors.onAccent else WarnInk
    Column(Modifier.fillMaxWidth().background(if (ok) colors.accent else WarnFill, CardShape).padding(18.dp)) {
        Row {
            Icon(if (ok) R.drawable.nivela_ic_bell else R.drawable.nivela_ic_warn, ink, size = 30.dp)
            Column(Modifier.padding(start = 14.dp)) {
                Text(
                    if (ok) stringResource(R.string.nivela_alarms_ready) else pluralStringResource(R.plurals.nivela_missing, missing.size, missing.size),
                    NivelaType.title.copy(fontSize = 21.sp, lineHeight = 26.sp), ink, Modifier.semantics { heading() },
                )
                Text(stringResource(missing.firstOrNull()?.text ?: R.string.nivela_alarms_ready_note), NivelaType.small, ink, Modifier.padding(top = 4.dp))
            }
        }
        missing.firstOrNull()?.let {
            WideButton(stringResource(it.button), it.fix, Modifier.padding(top = 14.dp), background = WarnInk, ink = Color.White)
        }
    }
}

@Composable
private fun Alarms(ui: NivelaUi, unit: GlucoseUnit, nav: Nav, actions: NivelaActions, found: Set<Setting>) = Section(R.string.nivela_alarms, R.string.nivela_alarms_note) {
    val colors = NivelaTheme.colors
    val on = ui.settings.alarms
    val change = { new: (AlarmSwitches) -> AlarmSwitches -> actions.update { it.copy(alarms = new(it.alarms)) } }
    val level = { mgdl: Number -> "${formatGlucose(mgdl.toDouble(), unit)} ${unit.label}" }
    val urgentOff = stringResource(R.string.nivela_urgent_was_off)
    // Cuándo avisa
    FoundRows(
        found.row(Setting.Urgent) {
            SwitchRow(
                R.drawable.nivela_ic_warn, stringResource(R.string.nivela_alarm_urgent), stringResource(R.string.nivela_less_than, level(AlarmLimits.URGENT)), on.urgent,
                { value ->
                    change { it.copy(urgent = value) }
                    nav.toast = if (value) null else Toast(urgentOff) { change { it.copy(urgent = true) } }
                },
                tint = colors.zones.veryLow,
            )
        },
        found.row(Setting.Low) {
            SwitchRow(R.drawable.nivela_ic_down, stringResource(R.string.nivela_alarm_low), stringResource(R.string.nivela_less_than, level(AlarmLimits.LOW)), on.low, { v -> change { it.copy(low = v) } }, tint = colors.zones.low)
        },
        found.row(Setting.High) {
            SwitchRow(R.drawable.nivela_ic_up, stringResource(R.string.nivela_alarm_high), stringResource(R.string.nivela_more_than, level(AlarmLimits.HIGH)), on.high, { v -> change { it.copy(high = v) } }, tint = colors.zones.veryHigh)
        },
        found.row(Setting.Forecast) {
            SwitchRow(R.drawable.nivela_ic_curve, stringResource(R.string.nivela_alarm_forecast), stringResource(R.string.nivela_alarm_forecast_note, level(AlarmLimits.LOW)), on.forecast, { v -> change { it.copy(forecast = v) } }, tint = colors.zones.low)
        },
        found.row(Setting.Rate) {
            SwitchRow(R.drawable.nivela_ic_arrow, stringResource(R.string.nivela_alarm_rate), stringResource(R.string.nivela_alarm_rate_note, level(AlarmLimits.FAST)), on.rate, { v -> change { it.copy(rate = v) } }, tint = colors.zones.high)
        },
        found.row(Setting.Lost) {
            SwitchRow(R.drawable.nivela_ic_clock, stringResource(R.string.nivela_alarm_lost), stringResource(R.string.nivela_alarm_lost_note), on.lost, { v -> change { it.copy(lost = v) } }, tint = colors.muted)
        },
        found.row(Setting.SensorEnd) {
            SwitchRow(R.drawable.nivela_ic_target, stringResource(R.string.nivela_alarm_sensor), stringResource(R.string.nivela_alarm_sensor_note), on.sensorEnd, { v -> change { it.copy(sensorEnd = v) } }, tint = colors.muted)
        },
    )
    // Cómo suena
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

@Composable
private fun Permission(icon: Int, title: String, note: String, ok: Boolean, okText: String, fixText: String = stringResource(R.string.nivela_fix), onFix: () -> Unit) {
    val colors = NivelaTheme.colors
    SettingRow(icon, title, note, tint = if (ok) colors.accent else colors.zones.high) {
        if (ok) Pill(okText) else SmallButton(fixText, onFix, warn = true, description = "$fixText: $title")
    }
}

@Composable
private fun VolumeRow(problems: Set<Problem>, actions: NivelaActions) {
    val ok = Problem.Volume !in problems
    Permission(
        R.drawable.nivela_ic_volume, stringResource(R.string.nivela_volume), stringResource(if (ok) R.string.nivela_volume_ok else R.string.nivela_volume_muted),
        ok, stringResource(R.string.nivela_ready), stringResource(R.string.nivela_raise),
    ) { actions.fix(Problem.Volume) }
}

@Composable
private fun DndRow(problems: Set<Problem>, actions: NivelaActions, title: Int, okNote: Int, badNote: Int) {
    val muted = Problem.DndMutesAlarms in problems
    val ok = !muted && Problem.Dnd !in problems
    Permission(
        R.drawable.nivela_ic_moon, stringResource(title), stringResource(if (muted) R.string.nivela_dnd_muted else if (ok) okNote else badNote), ok, stringResource(R.string.nivela_allowed),
    ) { actions.fix(if (Problem.Dnd in problems) Problem.Dnd else Problem.DndMutesAlarms) }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun Units(ui: NivelaUi, state: DashboardState, actions: NivelaActions) = Section(R.string.nivela_units, R.string.nivela_units_note) {
    val colors = NivelaTheme.colors
    val unit = state.unit
    var low by remember(ui.settings.range) { mutableIntStateOf(ui.settings.range.low) }
    var high by remember(ui.settings.range) { mutableIntStateOf(ui.settings.range.high) }
    val fmt = { v: Int -> formatGlucose(v.toDouble(), unit) }
    Card {
        Segmented(GlucoseUnit.entries.map { it to it.label }, unit, { actions.setMmol(it == GlucoseUnit.MmolL) }, stringResource(R.string.nivela_unit))
        FlowRow(Modifier.fillMaxWidth().padding(top = 18.dp), Arrangement.SpaceBetween, itemVerticalAlignment = Alignment.Bottom) {
            Column {
                Text(stringResource(R.string.nivela_target), NivelaType.small, colors.muted)
                Text("${fmt(low)}–${fmt(high)}", NivelaType.metric.copy(fontSize = 32.sp, lineHeight = 36.sp), colors.ink)
            }
            val readings = remember(ui.history, ui.snapshot) { ui.allReadings() }
            val stats = remember(readings, low, high) { computeStats(readings, TargetRange(low, high)) }
            if (stats != null) Column(horizontalAlignment = Alignment.End) {
                Text(stringResource(R.string.nivela_percent, "${zoneShares(stats)[GlucoseZone.InRange.ordinal].whole}"), NivelaType.title, colors.zones.inRange)
                Text(stringResource(R.string.nivela_in_range_long), NivelaType.small, colors.muted)
            }
        }
        RangeSlider(low, high, unit, { low = it }, { high = it }, { actions.setRange(TargetRange(low, high)) }, Modifier.padding(top = 10.dp))
        val presets = listOf(R.string.nivela_range_standard to TargetRange.Standard, R.string.nivela_range_tight to TargetRange.Tight)
        Column(Modifier.padding(top = 12.dp).selectableGroup(), Arrangement.spacedBy(10.dp)) {
            for (row in presets.chunked(if (LocalDensity.current.fontScale > 1.5f) 1 else 2)) Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                for ((name, preset) in row) {
                    val on = preset.low == low && preset.high == high
                    Column(
                        Modifier.weight(1f).clip(RoundedCornerShape(16.dp)).background(colors.surfaceSubtle)
                            .border(2.dp, if (on) colors.accent else Color.Transparent, RoundedCornerShape(16.dp))
                            .selectable(on, role = Role.RadioButton) { actions.setRange(preset) }.padding(horizontal = 14.dp, vertical = 10.dp),
                    ) {
                        Text(stringResource(name), NivelaType.smallStrong, colors.ink)
                        Text("${fmt(preset.low)}–${fmt(preset.high)}", NivelaType.small, colors.ink)
                    }
                }
            }
        }
        Text(stringResource(R.string.nivela_range_note), NivelaType.small, colors.muted, Modifier.padding(top = 12.dp))
    }
}

private const val SCALE_LOW = 40f
private const val SCALE_HIGH = 280f

/** Dos topes sobre las cinco zonas. Se guarda al soltar: moverlos no debe reescribir el motor a cada paso. */
@Composable
fun RangeSlider(low: Int, high: Int, unit: GlucoseUnit, onLow: (Int) -> Unit, onHigh: (Int) -> Unit, onDone: () -> Unit, modifier: Modifier = Modifier) {
    val colors = NivelaTheme.colors
    val fmt = { v: Int -> formatGlucose(v.toDouble(), unit) }
    BoxWithConstraints(modifier.fillMaxWidth().padding(horizontal = 4.dp)) {
        val width = maxWidth
        val at = { mgdl: Int -> width * ((mgdl - SCALE_LOW) / (SCALE_HIGH - SCALE_LOW)) }
        Box(
            Modifier.fillMaxWidth().padding(top = 17.dp).height(14.dp).clip(CircleShape).drawBehind {
                val limits = listOf(SCALE_LOW, 54f, low.toFloat(), high.toFloat(), 250f, SCALE_HIGH)
                GlucoseZone.entries.forEachIndexed { i, zone ->
                    val from = (limits[i] - SCALE_LOW) / (SCALE_HIGH - SCALE_LOW) * size.width
                    val to = (limits[i + 1] - SCALE_LOW) / (SCALE_HIGH - SCALE_LOW) * size.width
                    drawRect(colors.zones[zone], Offset(from, 0f), Size(to - from - if (i < 4) 2.dp.toPx() else 0f, size.height))
                }
            },
        )
        Thumb(low, TargetRange.LOW_LIMITS, width, at(low), stringResource(R.string.nivela_limit_low), "${fmt(low)} ${unit.label}", onLow, onDone)
        Thumb(high, TargetRange.HIGH_LIMITS, width, at(high), stringResource(R.string.nivela_limit_high), "${fmt(high)} ${unit.label}", onHigh, onDone)
        val scale = LocalDensity.current.fontScale
        for (mark in listOfNotNull(54.takeIf { low >= 85 }, low, high, 250)) {
            Text(
                fmt(mark), NivelaType.axis.copy(textAlign = TextAlign.Center, fontSize = (13 * minOf(scale, 1.3f) / scale).sp), colors.muted,
                Modifier.padding(top = 50.dp).offset(at(mark) - 24.dp).width(48.dp).clearAndSetSemantics { }, maxLines = 1,
            )
        }
    }
}

@Composable
private fun Thumb(value: Int, limits: IntRange, width: Dp, at: Dp, name: String, spoken: String, onChange: (Int) -> Unit, onDone: () -> Unit) {
    val colors = NivelaTheme.colors
    val density = LocalDensity.current
    val current by rememberUpdatedState(value)
    val change by rememberUpdatedState(onChange)
    val done by rememberUpdatedState(onDone)
    var exact by remember { mutableFloatStateOf(0f) }
    val snap = { v: Float -> ((v / 5).roundToInt() * 5).coerceIn(limits) }
    Box(
        Modifier.offset(at - 24.dp).size(48.dp)
            .draggable(
                rememberDraggableState { delta ->
                    exact += with(density) { delta.toDp() } / width * (SCALE_HIGH - SCALE_LOW)
                    val next = snap(exact)
                    if (next != current) change(next)
                },
                Orientation.Horizontal,
                onDragStarted = { exact = current.toFloat() },
                onDragStopped = { done() },
            )
            .onKeyEvent { event ->
                val step = when (event.key) {
                    Key.DirectionLeft -> -5
                    Key.DirectionRight -> 5
                    else -> return@onKeyEvent false
                }
                if (event.type == KeyEventType.KeyDown) {
                    change(snap(current + step.toFloat()))
                    done()
                }
                true
            }
            .focusable()
            .semantics {
                contentDescription = name
                stateDescription = spoken
                progressBarRangeInfo = ProgressBarRangeInfo(value.toFloat(), limits.first.toFloat()..limits.last.toFloat(), (limits.last - limits.first) / 5 - 1)
                setProgress { change(snap(it)); done(); true }
            },
        Alignment.Center,
    ) {
        Box(Modifier.size(28.dp).shadow(3.dp, CircleShape).background(Color.White, CircleShape).border(3.dp, colors.zones.inRange, CircleShape))
    }
}

@Composable
private fun Appearance(settings: Settings, unit: GlucoseUnit, actions: NivelaActions, found: Set<Setting>) = Section(R.string.nivela_appearance, R.string.nivela_appearance_note) {
    val colors = NivelaTheme.colors
    if (Setting.Theme in found) Card {
        Row(Modifier.selectableGroup(), Arrangement.spacedBy(8.dp)) {
            for ((theme, name) in listOf(ThemeChoice.System to R.string.nivela_theme_system, ThemeChoice.Electric to R.string.nivela_theme_electric, ThemeChoice.Midnight to R.string.nivela_theme_midnight)) {
                val on = settings.theme == theme
                Column(
                    Modifier.weight(1f).clip(RoundedCornerShape(16.dp)).selectable(on, role = Role.RadioButton) { actions.update { it.copy(theme = theme) } }.padding(vertical = 4.dp),
                    horizontalAlignment = Alignment.CenterHorizontally,
                ) {
                    Box(Modifier.border(2.5.dp, if (on) colors.accent else Color.Transparent, RoundedCornerShape(17.dp)).padding(5.dp)) { ThemePreview(theme, unit) }
                    val scale = LocalDensity.current.fontScale
                    Text(
                        stringResource(name), NivelaType.smallStrong.copy(textAlign = TextAlign.Center, fontSize = (15 * minOf(scale, 1.2f) / scale).sp), if (on) colors.accent else colors.ink,
                        Modifier.padding(top = 6.dp), maxLines = 1,
                    )
                }
            }
        }
    }
    FoundRows(found.row(Setting.ChartForecast) {
        SwitchRow(R.drawable.nivela_ic_curve, stringResource(R.string.nivela_chart_forecast), stringResource(R.string.nivela_chart_forecast_note), settings.forecast, { v -> actions.update { it.copy(forecast = v) } })
    })
}

@Composable
private fun ThemePreview(theme: ThemeChoice, unit: GlucoseUnit) {
    val light = colorsFor(false)
    val dark = colorsFor(true)
    Box(
        Modifier.size(76.dp, 104.dp).clip(RoundedCornerShape(12.dp)).border(1.dp, NivelaTheme.colors.border, RoundedCornerShape(12.dp)).drawBehind {
            fun paint(c: NivelaColors) {
                drawRect(c.canvas)
                drawRect(c.hero(HeroState.Ok).background, size = Size(size.width, size.height * 0.56f))
                val at = Offset(8.dp.toPx(), size.height * 0.64f)
                val card = Size(size.width - 16.dp.toPx(), size.height * 0.26f)
                drawRoundRect(c.surface, at, card, CornerRadius(6.dp.toPx()))
                drawLine(c.zones.inRange, Offset(at.x + 8.dp.toPx(), at.y + card.height / 2), Offset(at.x + card.width - 8.dp.toPx(), at.y + card.height / 2), 4.dp.toPx(), StrokeCap.Round)
            }
            paint(if (theme == ThemeChoice.Midnight) dark else light)
            if (theme == ThemeChoice.System) {
                val half = Path().apply {
                    moveTo(size.width, 0f)
                    lineTo(size.width, size.height)
                    lineTo(0f, size.height)
                    close()
                }
                clipPath(half) { paint(dark) }
            }
        },
        Alignment.TopCenter,
    ) {
        val size = with(LocalDensity.current) { 26.dp.toSp() }
        Text(formatGlucose(118.0, unit), NivelaType.display.copy(fontSize = size), Color.White, Modifier.padding(top = 14.dp).clearAndSetSemantics { })
    }
}

@Composable
private fun Permissions(ui: NivelaUi, actions: NivelaActions, found: Set<Setting>) = Section(R.string.nivela_permissions, R.string.nivela_permissions_note) {
    val problems = ui.problems
    val allowed = stringResource(R.string.nivela_allowed)
    FoundRows(
        found.row(Setting.Monitor) {
            SwitchRow(
                R.drawable.nivela_ic_pin, stringResource(R.string.nivela_monitor), stringResource(R.string.nivela_monitor_note),
                ui.settings.monitor, { on -> actions.update { it.copy(monitor = on) } },
            )
        },
        found.row(Setting.Notifications) {
            Permission(R.drawable.nivela_ic_bell, stringResource(R.string.nivela_notifications), stringResource(R.string.nivela_notifications_note), Problem.Notifications !in problems, allowed) {
                actions.fix(Problem.Notifications)
            }
        },
        found.row(Setting.Dnd) { DndRow(problems, actions, R.string.nivela_dnd, R.string.nivela_dnd_cross, R.string.nivela_dnd_missing) },
        found.row(Setting.FullScreen) {
            Permission(R.drawable.nivela_ic_expand, stringResource(R.string.nivela_full_screen), stringResource(R.string.nivela_full_screen_note), Problem.FullScreen !in problems, allowed) {
                actions.fix(Problem.FullScreen)
            }
        },
        found.row(Setting.Battery) {
            Permission(R.drawable.nivela_ic_battery, stringResource(R.string.nivela_battery), stringResource(R.string.nivela_battery_note), Problem.Battery !in problems, stringResource(R.string.nivela_ready)) {
                actions.fix(Problem.Battery)
            }
        },
        // Sin un sensor en este teléfono, el Bluetooth no hace falta
        found.row(Setting.Bluetooth) {
            Permission(R.drawable.nivela_ic_bluetooth, "Bluetooth", stringResource(R.string.nivela_bluetooth_note), Problem.Bluetooth !in problems, stringResource(R.string.nivela_active)) {
                actions.fix(Problem.Bluetooth)
            }
        },
    )
}

@Composable
private fun Server(ui: NivelaUi, state: DashboardState, nav: Nav, actions: NivelaActions, found: Set<Setting>) = Section(R.string.nivela_server, R.string.nivela_server_note) {
    val server = ui.settings.server
    if (server != null) FoundRows(
        found.row(Setting.Connection) { ServerRow(server, ui.server, state.nowMs) { nav.show(Sheet.Server) } },
        found.row(Setting.Mirror) { MirrorRow(ui.settings, actions) },
    ) else {
        val blocked = ui.settings.embeddedServer
        val blockedNote = stringResource(R.string.nivela_server_disabled_by_embedded)
        FoundRows(
            found.row(Setting.Link) { LinkRow(nav, enabled = !blocked, note = if (blocked) blockedNote else stringResource(R.string.nivela_link_note)) },
            found.row(Setting.Connection) {
                SettingRow(
                    R.drawable.nivela_ic_server,
                    stringResource(R.string.nivela_no_server),
                    if (blocked) blockedNote else stringResource(R.string.nivela_only_phone),
                    tint = NivelaTheme.colors.muted,
                ) {
                    SmallButton(stringResource(R.string.nivela_server_do_connect), { nav.show(Sheet.Server) }, enabled = !blocked)
                }
            },
        )
    }
    if (Setting.Embedded in found) EmbeddedCard(ui, nav, actions)
}

/** Documentación de la app. GitHub Pages distingue mayúsculas: `nivela` va en minúscula. */
internal const val APP_DOCS = "https://dawntdev.github.io/nivela/app/"

/** Plegado de entrada; una búsqueda que encuentra algo aquí dentro lo abre. */
@Composable
private fun Advanced(settings: Settings, nav: Nav, actions: NivelaActions, found: Set<Setting>, searching: Boolean) {
    val colors = NivelaTheme.colors
    var open by rememberSaveable { mutableStateOf(false) }
    Fold(
        R.drawable.nivela_ic_gear, stringResource(R.string.nivela_advanced), stringResource(R.string.nivela_advanced_note),
        open || searching, { open = it }, Modifier.padding(top = 12.dp), colors.muted,
    ) {
        val openText = stringResource(R.string.nivela_open)
        if (Setting.PersonalForecast in found) {
            Divider()
            SwitchRow(
                R.drawable.nivela_ic_curve, stringResource(R.string.nivela_personal_forecast),
                stringResource(if (settings.forecast) R.string.nivela_personal_forecast_note else R.string.nivela_personal_forecast_off),
                settings.personalForecast, { on -> actions.update { it.copy(personalForecast = on) } }, tint = colors.muted, enabled = settings.forecast,
            )
        }
        if (Setting.Compat in found) {
            Divider()
            SettingRow(R.drawable.nivela_ic_link, stringResource(R.string.nivela_compat), stringResource(R.string.nivela_compat_note), tint = colors.muted) {
                SmallButton(openText, { actions.open(Screen.Compat) })
            }
        }
        if (Setting.Clarity in found) {
            Divider()
            OpenRow(R.drawable.nivela_ic_share, stringResource(R.string.nivela_clarity), stringResource(R.string.nivela_clarity_note), { nav.show(Sheet.Clarity) }, tint = colors.muted)
        }
        if (Setting.Classic in found) {
            Divider()
            SettingRow(R.drawable.nivela_ic_phone, stringResource(R.string.nivela_classic), stringResource(R.string.nivela_classic_note), tint = colors.muted) {
                SmallButton(openText, { actions.open(Screen.Classic) })
            }
        }
        if (Setting.Credits in found) {
            Divider()
            val browser = LocalUriHandler.current
            OpenRow(R.drawable.nivela_ic_info, stringResource(R.string.nivela_credits), stringResource(R.string.nivela_credits_note), { runCatching { browser.openUri(APP_DOCS) } }, tint = colors.muted)
            Divider()
            Text(stringResource(R.string.nivela_medical_note), NivelaType.small, colors.muted, Modifier.padding(vertical = 12.dp))
        }
    }
}
