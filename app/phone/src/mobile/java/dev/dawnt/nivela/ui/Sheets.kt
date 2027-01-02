// SPDX-License-Identifier: GPL-3.0-or-later
package dev.dawnt.nivela.ui

import androidx.activity.compose.BackHandler
import androidx.annotation.StringRes
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalAccessibilityManager
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.paneTitle
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import dev.dawnt.nivela.alarm.title
import dev.dawnt.nivela.data.FoodLibrary
import dev.dawnt.nivela.data.FoundSensor
import dev.dawnt.nivela.data.Problem
import dev.dawnt.nivela.data.SensorScanState
import dev.dawnt.nivela.data.ServerConfig
import dev.dawnt.nivela.data.ServerProblem
import dev.dawnt.nivela.data.Settings
import dev.dawnt.nivela.data.isHomeHost
import dev.dawnt.nivela.data.normalizeServerUrl
import dev.dawnt.nivela.data.scanNearbySensors
import dev.dawnt.nivela.domain.DiaryEvent
import dev.dawnt.nivela.domain.EventKind
import dev.dawnt.nivela.domain.GlucoseUnit
import dev.dawnt.nivela.domain.MGDL_PER_MMOL
import dev.dawnt.nivela.domain.PairStep
import dev.dawnt.nivela.domain.Pairing
import dev.dawnt.nivela.domain.SensorFamily
import dev.dawnt.nivela.domain.Support
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import tk.glucodata.NivelaBridge.Screen
import tk.glucodata.R

private val SheetShape = RoundedCornerShape(topStart = 28.dp, topEnd = 28.dp)

/** Hoja que sube desde abajo. Se cierra con la X, tocando fuera o con el gesto de volver. */
@Composable
fun SheetHost(nav: Nav, content: @Composable (Sheet) -> Unit) {
    val sheet = nav.sheet
    BackHandler(sheet != null) { nav.close() }
    // Al cerrar, la hoja baja con lo que tenía dentro
    var last by remember { mutableStateOf(sheet) }
    if (sheet != null && sheet != last) last = sheet
    AnimatedVisibility(sheet != null, enter = fadeIn(tween(200)), exit = fadeOut(tween(180))) {
        Box(Modifier.fillMaxSize().background(Color(0x990A1238)).blockTouches { nav.close() }.clearAndSetSemantics { })
    }
    AnimatedVisibility(
        sheet != null,
        enter = slideInVertically(tween(320, easing = Motion.EaseOut)) { it },
        exit = slideOutVertically(tween(220, easing = Motion.EaseOut)) { it },
    ) {
        Box(Modifier.fillMaxSize().statusBarsPadding().padding(top = 8.dp), Alignment.BottomCenter) {
            last?.let { content(it) }
        }
    }
}

@Composable
fun SheetFrame(title: String, nav: Nav, full: Boolean = false, onClose: () -> Unit = nav::close, content: @Composable ColumnScope.() -> Unit) {
    val colors = NivelaTheme.colors
    Column(
        Modifier
            .widthIn(max = 640.dp)
            .fillMaxWidth()
            .then(if (full) Modifier.fillMaxHeight() else Modifier)
            .clip(SheetShape)
            .background(if (full) colors.canvas else colors.surface)
            .blockTouches()
            .semantics { paneTitle = title }
            .imePadding(),
    ) {
        Row(Modifier.fillMaxWidth().padding(start = 20.dp, end = 16.dp, top = 16.dp, bottom = 8.dp), verticalAlignment = Alignment.CenterVertically) {
            Text(title, NivelaType.headline, colors.ink, Modifier.weight(1f).semantics { heading() })
            RoundButton(R.drawable.nivela_ic_close, stringResource(R.string.nivela_close), colors.ink, onClose, background = colors.surfaceSubtle)
        }
        Column(
            Modifier
                .weight(1f, fill = full)
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 20.dp)
                .padding(top = 8.dp, bottom = 24.dp)
                .navigationBarsPadding(),
            verticalArrangement = Arrangement.spacedBy(14.dp),
            content = content,
        )
    }
}

/** Aviso breve; con «Deshacer» cuando lo que se hizo tiene vuelta atrás. */
@Composable
fun ToastHost(nav: Nav, modifier: Modifier = Modifier) {
    val toast = nav.toast
    var last by remember { mutableStateOf(toast) }
    if (toast != null && toast !== last) last = toast
    // En Hoy queda por encima del botón de registrar
    val bottom = if (nav.sheet == null && nav.tab == Tab.Today) 156.dp else 80.dp
    val accessibility = LocalAccessibilityManager.current
    val lifecycle = LocalLifecycleOwner.current
    LaunchedEffect(toast) {
        if (toast == null) return@LaunchedEffect
        // Detrás de la hoja de compartir nadie lo lee: el tiempo empieza al volver
        lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
            delay(accessibility?.calculateRecommendedTimeoutMillis(8_000, containsText = true, containsControls = toast.undo != null) ?: 8_000)
            nav.toast = null
        }
    }
    AnimatedVisibility(
        toast != null, modifier.navigationBarsPadding().padding(horizontal = 16.dp).padding(bottom = bottom),
        enter = fadeIn(tween(160)) + slideInVertically(tween(220, easing = Motion.EaseOut)) { it / 2 }, exit = fadeOut(tween(140)),
    ) {
        val shown = last ?: return@AnimatedVisibility
        Row(
            Modifier.widthIn(max = 520.dp).background(Color(0xFF0C1452), RoundedCornerShape(18.dp))
                .border(1.dp, Color(0xFF2A3E9A), RoundedCornerShape(18.dp))
                .padding(start = 18.dp, end = 8.dp, top = 6.dp, bottom = 6.dp).heightIn(min = 48.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(shown.text, NivelaType.small, Color.White, Modifier.weight(1f, fill = false).semantics { liveRegion = LiveRegionMode.Polite })
            Spacer(Modifier.width(10.dp))
            if (shown.undo != null) {
                Pressable({ shown.undo.invoke(); nav.toast = null }, Color.Transparent, Color.White, Modifier.heightIn(min = 48.dp)) {
                    Text(stringResource(R.string.nivela_undo), NivelaType.smallStrong, Color(0xFF7DB8FF), Modifier.padding(horizontal = 12.dp))
                }
            }
        }
    }
}

private class Favorite(@param:StringRes val name: Int, val kind: EventKind, val amount: Double)

private val FAVORITES = listOf(
    Favorite(R.string.nivela_fav_coffee, EventKind.Carbs, 20.0),
    Favorite(R.string.nivela_fav_insulin, EventKind.Insulin, 4.0),
    Favorite(R.string.nivela_fav_snack, EventKind.Carbs, 15.0),
    Favorite(R.string.nivela_fav_walk, EventKind.Exercise, 20.0),
)

/** Cantidad inicial, paso y valores que tienen sentido, en la unidad en que se escribe. */
internal class Amount(val start: Double, val step: Double, val limits: ClosedFloatingPointRange<Double>)

internal fun amountOf(kind: EventKind, unit: GlucoseUnit): Amount? = when (kind) {
    EventKind.Carbs -> Amount(15.0, 5.0, 1.0..500.0)
    EventKind.Insulin -> Amount(2.0, 0.5, 0.1..100.0)
    EventKind.Exercise -> Amount(20.0, 5.0, 1.0..1440.0)
    EventKind.Fingerstick -> if (unit == GlucoseUnit.MmolL) Amount(6.5, 0.1, 1.1..33.3) else Amount(118.0, 1.0, 20.0..600.0)
    EventKind.Note -> null
}

@Composable
fun LogSheet(foods: FoodLibrary, state: DashboardState, nav: Nav, actions: NivelaActions) {
    val colors = NivelaTheme.colors
    val context = LocalContext.current
    val saved = stringResource(R.string.nivela_logged)
    val describe = momentText()
    val log = { kind: EventKind, amount: Double?, name: String? ->
        val at = nav.moment.takeUnless { it.isNow }?.ms(state.nowMs)
        val id = actions.addEvent(kind, amount, name, at)
        nav.close()
        nav.toast = Toast(saved.format(listOfNotNull(context.eventText(DiaryEvent(id, 0, kind, amount, name), state.unit), at?.let { describe(it, state.nowMs) }).joinToString(", "))) { actions.removeEvent(id) }
    }
    SheetFrame(stringResource(R.string.nivela_log), nav) {
        MomentPicker(nav.moment, state.nowMs) { nav.moment = it }
        if (nav.logKind == null || nav.logKind == EventKind.Carbs) FoodShortcuts(foods, nav, actions)
        val favorites = FAVORITES.filter { nav.logKind == null || it.kind == nav.logKind }
        for (row in favorites.chunked(if (LocalDensity.current.fontScale > 1.5f) 1 else 2)) {
            Row(Modifier.fillMaxWidth().height(IntrinsicSize.Max), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                for (favorite in row) {
                    val name = stringResource(favorite.name)
                    Pressable(
                        { log(favorite.kind, favorite.amount, name) }, colors.surfaceSubtle, colors.ink,
                        Modifier.weight(1f).fillMaxHeight().heightIn(min = 60.dp), RoundedCornerShape(18.dp), Alignment.CenterStart,
                    ) {
                        Text(
                            context.eventText(DiaryEvent("", 0, favorite.kind, favorite.amount, name), state.unit),
                            NivelaType.label, colors.ink, Modifier.padding(horizontal = 14.dp, vertical = 12.dp),
                        )
                    }
                }
            }
        }
        CustomEvent(state.unit, nav.logKind, log)
        Text(stringResource(R.string.nivela_log_note), NivelaType.small, colors.muted)
    }
}

/** El nombre es lo que distingue una de otra: `isSlowInsulin` no cuenta la basal como insulina activa. */
private enum class InsulinType(@param:StringRes val label: Int, @param:StringRes val logged: Int) {
    Rapid(R.string.nivela_insulin_rapid_short, R.string.nivela_fav_insulin),
    Basal(R.string.nivela_insulin_basal_short, R.string.nivela_insulin_basal),
}

/** Una entre varias. */
@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun <T> Options(all: List<T>, chosen: T?, label: @Composable (T) -> String, pick: (T) -> Unit) {
    val colors = NivelaTheme.colors
    FlowRow(Modifier.selectableGroup(), Arrangement.spacedBy(8.dp), Arrangement.spacedBy(8.dp)) {
        for (option in all) {
            val selected = option == chosen
            Box(
                Modifier.clip(CircleShape).background(if (selected) colors.accent else colors.surfaceSubtle)
                    .selectable(selected, role = Role.RadioButton) { pick(option) }
                    .heightIn(min = 48.dp).padding(horizontal = 16.dp, vertical = 12.dp),
                Alignment.Center,
            ) { Text(label(option), NivelaType.smallStrong, if (selected) colors.onAccent else colors.ink) }
        }
    }
}

@Composable
private fun CustomEvent(unit: GlucoseUnit, initial: EventKind?, log: (EventKind, Double?, String?) -> Unit) {
    val colors = NivelaTheme.colors
    var kind by rememberSaveable(initial) { mutableStateOf(initial) }
    Text(stringResource(R.string.nivela_log_other), NivelaType.label, colors.ink, Modifier.padding(top = 4.dp).semantics { heading() })
    Options(EventKind.entries, kind, { stringResource(it.label) }) { kind = it }
    val chosen = kind ?: return
    key(chosen) {
        val rules = amountOf(chosen, unit)
        var text by rememberSaveable { mutableStateOf(rules?.let { plain(it.start) }.orEmpty()) }
        val value = decimal(text)
        val valid = if (rules == null) text.isNotBlank() else value != null && value in rules.limits
        var type by rememberSaveable { mutableStateOf(InsulinType.Rapid) }
        val typeName = stringResource(type.logged)
        if (chosen == EventKind.Insulin) {
            Text(stringResource(R.string.nivela_insulin_type), NivelaType.label, colors.ink, Modifier.padding(top = 4.dp).semantics { heading() })
            Options(InsulinType.entries, type, { stringResource(it.label) }) { type = it }
        }
        if (rules == null) {
            Field(stringResource(R.string.nivela_event_note), text, { text = it.take(200) }, stringResource(R.string.nivela_note_hint))
        } else {
            AmountField(chosen, unit, rules, text) { text = it }
        }
        WideButton(stringResource(R.string.nivela_save), {
            if (rules == null) log(chosen, null, text.trim())
            else log(chosen, if (chosen == EventKind.Fingerstick && unit == GlucoseUnit.MmolL) value!! * MGDL_PER_MMOL else value, typeName.takeIf { chosen == EventKind.Insulin })
        }, enabled = valid)
    }
}

/** Elegir el sensor y, después, lo que cada uno pida para terminar. */
@Composable
fun PairSheet(ui: NivelaUi, nav: Nav, actions: NivelaActions) {
    var step by rememberSaveable(stateSaver = PairStepSaver) { mutableStateOf<PairStep?>(null) }
    var touching by rememberSaveable { mutableStateOf(false) }
    var reset by rememberSaveable { mutableStateOf(true) }
    val scan = rememberSensorScanner(actions.sensors) { code ->
        val now = step
        step = if (now is PairStep.Transmitter) actions.sensors.pairTransmitter(now.name, code, reset) else actions.sensors.scanned(code)
    }
    if (step != null || touching) PairSteps(step, nav, actions, scan, reset, { reset = it }) { step = it; if (it == null) touching = false }
    else PairChoices(ui, nav, actions) { way ->
        if (way == Pairing.Nfc) touching = true
        // Las versiones sin escáner propio usan el de la pantalla clásica
        else if (scan != null) scan() else { nav.close(); actions.open(Screen.Pair) }
    }
}

@Composable
private fun PairChoices(ui: NivelaUi, nav: Nav, actions: NivelaActions, pairBy: (Pairing) -> Unit) {
    val colors = NivelaTheme.colors
    val context = LocalContext.current
    val connectedMsg = stringResource(R.string.nivela_pair_connected)
    val failedMsg = stringResource(R.string.nivela_pair_connect_failed)
    var scanAttempt by rememberSaveable { mutableIntStateOf(0) }
    var showMethods by rememberSaveable { mutableStateOf(false) }
    var moreOpen by rememberSaveable { mutableStateOf(false) }
    val btProblem = Problem.Bluetooth in ui.problems

    val scan by produceState<SensorScanState>(SensorScanState.Scanning(emptyList(), 10), scanAttempt, btProblem) {
        scanNearbySensors(context).collect { value = it }
    }

    val openFor = { family: SensorFamily -> pairBy(family.pairing) }

    val connectDirect = { sensor: FoundSensor ->
        val paired = actions.pairBleSensor(sensor.deviceName, sensor.address)
        if (paired != null) {
            nav.close()
            nav.toast = Toast(connectedMsg.format(sensor.deviceName))
        } else {
            nav.toast = Toast(failedMsg.format(sensor.deviceName))
        }
    }

    val found = when (val s = scan) {
        is SensorScanState.Scanning -> s.found
        is SensorScanState.Finished -> s.found
        SensorScanState.NeedsBluetooth -> emptyList()
    }
    val methodsVisible = showMethods ||
        scan is SensorScanState.NeedsBluetooth ||
        (scan is SensorScanState.Finished && found.isEmpty())

    SheetFrame(stringResource(R.string.nivela_pair_title), nav) {
        when (val s = scan) {
            SensorScanState.NeedsBluetooth -> {
                Row(
                    Modifier.fillMaxWidth().background(colors.surfaceSubtle, RoundedCornerShape(20.dp)).padding(14.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Box(Modifier.size(44.dp).background(colors.zones.high.copy(alpha = 0.16f), CircleShape), Alignment.Center) {
                        Icon(R.drawable.nivela_ic_bluetooth, colors.zones.high, size = 22.dp)
                    }
                    Column(Modifier.weight(1f).padding(horizontal = 12.dp)) {
                        Text(stringResource(R.string.nivela_pair_bt_needed), NivelaType.label, colors.ink)
                        Text(stringResource(R.string.nivela_pair_bt_needed_note), NivelaType.small, colors.muted)
                    }
                    SmallButton(stringResource(R.string.nivela_pair_bt_enable), { actions.fix(Problem.Bluetooth) }, warn = true)
                }
            }
            is SensorScanState.Scanning -> {
                val pulse = rememberInfiniteTransition(label = "scan")
                val alpha by pulse.animateFloat(
                    initialValue = 0.12f,
                    targetValue = 0.34f,
                    animationSpec = infiniteRepeatable(tween(900), RepeatMode.Reverse),
                    label = "pulse",
                )
                Row(
                    Modifier.fillMaxWidth().background(colors.surfaceSubtle, RoundedCornerShape(20.dp)).padding(14.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Box(Modifier.size(44.dp).background(colors.accent.copy(alpha = alpha), CircleShape), Alignment.Center) {
                        Icon(R.drawable.nivela_ic_sensor, colors.accent, size = 22.dp)
                    }
                    Column(Modifier.weight(1f).padding(start = 12.dp)) {
                        Text(stringResource(R.string.nivela_pair_searching), NivelaType.label, colors.ink)
                        Text(stringResource(R.string.nivela_pair_searching_note, s.secondsLeft), NivelaType.small, colors.muted)
                    }
                }
            }
            is SensorScanState.Finished -> {
                if (s.found.isEmpty()) {
                    Column(
                        Modifier.fillMaxWidth().background(colors.surfaceSubtle, RoundedCornerShape(20.dp)).padding(14.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Box(Modifier.size(40.dp).background(colors.canvas, CircleShape), Alignment.Center) {
                                Icon(R.drawable.nivela_ic_sensor, colors.muted, size = 20.dp)
                            }
                            Column(Modifier.weight(1f).padding(start = 12.dp)) {
                                Text(stringResource(R.string.nivela_pair_not_found), NivelaType.label, colors.ink)
                                Text(stringResource(R.string.nivela_pair_not_found_note), NivelaType.small, colors.muted)
                            }
                        }
                        WideButton(stringResource(R.string.nivela_pair_retry), { scanAttempt++ }, primary = false, icon = R.drawable.nivela_ic_bluetooth)
                    }
                }
            }
        }

        if (found.isNotEmpty()) {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Text(stringResource(R.string.nivela_pair_found_title), NivelaType.smallStrong, colors.ink, Modifier.weight(1f))
                if (scan is SensorScanState.Finished) {
                    SmallButton(stringResource(R.string.nivela_pair_retry), { scanAttempt++ })
                }
            }
            for (sensor in found) {
                val action = {
                    if (sensor.directBle) connectDirect(sensor)
                    else openFor(sensor.family)
                }
                Pressable(action, colors.surfaceSubtle, colors.ink, Modifier.fillMaxWidth(), RoundedCornerShape(20.dp), Alignment.CenterStart) {
                    Row(Modifier.padding(14.dp), verticalAlignment = Alignment.CenterVertically) {
                        SensorShape(sensor.family, Modifier.size(54.dp, 40.dp))
                        Column(Modifier.weight(1f).padding(horizontal = 12.dp)) {
                            Text(sensor.deviceName, NivelaType.label, colors.ink)
                            Text(
                                if (sensor.directBle) stringResource(R.string.nivela_pair_direct_ble)
                                else "${sensor.family.label} · ${stringResource(if (sensor.family.pairing == Pairing.Nfc) R.string.nivela_pair_method_nfc else R.string.nivela_pair_method_qr)}",
                                NivelaType.small,
                                colors.muted,
                            )
                        }
                        Bars(signalOf(sensor.rssi))
                        Spacer(Modifier.width(10.dp))
                        SmallButton(
                            stringResource(if (sensor.directBle) R.string.nivela_pair_connect else if (sensor.family.pairing == Pairing.Nfc) R.string.nivela_pair_method_nfc else R.string.nivela_pair_method_qr),
                            action,
                        )
                    }
                }
            }
        }

        if (!methodsVisible) {
            WideButton(stringResource(R.string.nivela_pair_show_methods), { showMethods = true }, primary = false)
        } else {
            Text(stringResource(R.string.nivela_pair_methods_title), NivelaType.smallStrong, colors.ink, Modifier.padding(top = 4.dp).semantics { heading() })
            val (featured, others) = SensorFamily.entries.partition { it.featured }
            val (connects, protocol) = others.partition { it.support == Support.Connects }
            for (family in featured) {
                val methodLabel = when (family) {
                    SensorFamily.Libre -> R.string.nivela_pair_method_nfc
                    SensorFamily.AidexX -> R.string.nivela_pair_method_ble_qr
                    else -> R.string.nivela_pair_method_qr
                }
                val note = when (family) {
                    SensorFamily.Libre -> R.string.nivela_pair_libre
                    SensorFamily.AidexX -> R.string.nivela_pair_aidex
                    SensorFamily.Sibionics -> R.string.nivela_pair_sibionics
                    else -> R.string.nivela_pair_code
                }
                Pressable({ openFor(family) }, colors.surfaceSubtle, colors.ink, Modifier.fillMaxWidth(), RoundedCornerShape(20.dp), Alignment.CenterStart) {
                    Row(Modifier.padding(14.dp), verticalAlignment = Alignment.CenterVertically) {
                        SensorShape(family, Modifier.size(58.dp, 44.dp))
                        Column(Modifier.weight(1f).padding(horizontal = 14.dp)) {
                            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                Text(family.label, NivelaType.label, colors.ink)
                                Pill(stringResource(methodLabel), ok = true)
                            }
                            Text(stringResource(note), NivelaType.small, colors.muted, Modifier.padding(top = 2.dp))
                        }
                        if (LocalDensity.current.fontScale <= 1.5f) Icon(R.drawable.nivela_ic_chevron, colors.muted)
                    }
                }
            }
            Fold(
                R.drawable.nivela_ic_sensor,
                stringResource(R.string.nivela_pair_more),
                stringResource(R.string.nivela_pair_more_note, connects.size, protocol.size),
                moreOpen,
                { moreOpen = it },
                tint = colors.muted,
            ) {
                Divider()
                Column(Modifier.padding(vertical = 10.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(stringResource(R.string.nivela_pair_connects), NivelaType.smallStrong, colors.ink)
                    for (family in connects) {
                        Pressable({ openFor(family) }, colors.surfaceSubtle, colors.ink, Modifier.fillMaxWidth(), RoundedCornerShape(16.dp), Alignment.CenterStart) {
                            Row(Modifier.padding(horizontal = 12.dp, vertical = 10.dp), verticalAlignment = Alignment.CenterVertically) {
                                SensorShape(family, Modifier.size(44.dp, 32.dp))
                                Column(Modifier.weight(1f).padding(horizontal = 12.dp)) {
                                    Text(family.label, NivelaType.label, colors.ink)
                                    Text(stringResource(R.string.nivela_pair_code), NivelaType.small, colors.muted)
                                }
                                Icon(R.drawable.nivela_ic_chevron, colors.muted)
                            }
                        }
                    }
                    if (protocol.isNotEmpty()) {
                        Text(stringResource(R.string.nivela_pair_protocol), NivelaType.smallStrong, colors.muted, Modifier.padding(top = 6.dp))
                        Text(stringResource(R.string.nivela_pair_protocol_note), NivelaType.small, colors.muted)
                        for (family in protocol) {
                            Row(Modifier.fillMaxWidth().padding(vertical = 4.dp), verticalAlignment = Alignment.CenterVertically) {
                                SensorShape(family, Modifier.size(40.dp, 28.dp))
                                Text(family.label, NivelaType.body, colors.muted, Modifier.weight(1f).padding(horizontal = 12.dp))
                                Pill(stringResource(R.string.nivela_pair_not_yet), ok = false)
                            }
                        }
                    }
                }
            }
            WideButton(stringResource(R.string.nivela_pair_other), { pairBy(Pairing.Code) }, primary = false)
        }
    }
}

@get:StringRes
val ServerProblem.message: Int
    get() = when (this) {
        ServerProblem.Unreachable -> R.string.nivela_server_unreachable
        ServerProblem.Unauthorized -> R.string.nivela_server_unauthorized
        ServerProblem.NotNivela -> R.string.nivela_server_not_nivela
        ServerProblem.Failed -> R.string.nivela_server_failed
        ServerProblem.BadCode -> R.string.nivela_link_bad_code
    }

@Composable
fun serverProblemText(problem: ServerProblem) = stringResource(problem.message)

/** Se guarda solo si el servidor responde. La clave no se conserva si Android cierra la app a la mitad. */
@Composable
fun ServerSheet(settings: Settings, nav: Nav, actions: NivelaActions) {
    val colors = NivelaTheme.colors
    val scope = rememberCoroutineScope()
    var url by rememberSaveable { mutableStateOf(settings.server?.url.orEmpty()) }
    var secret by remember { mutableStateOf(settings.server?.secret.orEmpty()) }
    var error by remember { mutableStateOf<Int?>(null) }
    var busy by remember { mutableStateOf(false) }
    val connected = stringResource(R.string.nivela_server_connected)
    val forgotten = stringResource(R.string.nivela_server_forgotten)
    val keyboardController = LocalSoftwareKeyboardController.current
    val normal = normalizeServerUrl(url)

    fun connect() {
        if (busy || url.isBlank()) return
        if (normal == null) {
            error = R.string.nivela_server_bad_address
            return
        }
        busy = true
        error = null
        scope.launch {
            val problem = actions.connect(ServerConfig(normal, secret.trim()))
            busy = false
            if (problem != null) error = problem.message
            else {
                nav.close()
                nav.toast = Toast(connected)
            }
        }
    }

    SheetFrame(stringResource(R.string.nivela_server_connect), nav) {
        Text(stringResource(R.string.nivela_server_help), NivelaType.body, colors.ink)
        Field(
            stringResource(R.string.nivela_server_address), url, { url = it; error = null }, "192.168.1.20:8080",
            keyboard = KeyboardOptions(keyboardType = KeyboardType.Uri, autoCorrectEnabled = false, imeAction = ImeAction.Next),
        )
        Field(
            stringResource(R.string.nivela_server_key), secret, { secret = it; error = null }, stringResource(R.string.nivela_server_key_hint),
            keyboard = KeyboardOptions(keyboardType = KeyboardType.Password, autoCorrectEnabled = false, imeAction = ImeAction.Done),
            transformation = PasswordVisualTransformation(), onDone = {
                keyboardController?.hide()
                connect()
            },
        )
        if (normal != null && normal.startsWith("http://") && !isHomeHost(ServerConfig(normal, "").host)) {
            Text(stringResource(R.string.nivela_server_insecure), NivelaType.small, colors.ink)
        }
        error?.let { Text(stringResource(it), NivelaType.smallStrong, colors.zones.veryHigh, Modifier.semantics { liveRegion = LiveRegionMode.Assertive }) }
        WideButton(stringResource(if (busy) R.string.nivela_server_checking else R.string.nivela_server_do_connect), { connect() }, enabled = !busy && url.isNotBlank())
        WideButton(linkTitle(), { nav.close(); nav.show(Sheet.Link) }, primary = false, enabled = !busy, icon = R.drawable.nivela_ic_scan)
        if (settings.server != null) WideButton(stringResource(R.string.nivela_server_forget), {
            val old = settings.server
            actions.update { it.copy(server = null) }
            nav.close()
            nav.toast = Toast(forgotten) { actions.update { it.copy(server = old) } }
        }, primary = false)
    }
}
