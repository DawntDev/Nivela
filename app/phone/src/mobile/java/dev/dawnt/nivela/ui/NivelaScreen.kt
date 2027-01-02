// SPDX-License-Identifier: GPL-3.0-or-later
package dev.dawnt.nivela.ui

import android.util.Log
import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.Crossfade
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.displayCutout
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBars
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.union
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.layout.windowInsetsTopHeight
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.dawnt.nivela.alarm.AlarmState
import dev.dawnt.nivela.alarm.title
import dev.dawnt.nivela.data.Settings
import kotlinx.coroutines.delay
import tk.glucodata.R

private val Tab.label: Int
    get() = when (this) {
        Tab.Today -> R.string.nivela_tab_today
        Tab.History -> R.string.nivela_tab_history
        Tab.Sensor -> R.string.nivela_tab_sensor
        Tab.Home -> R.string.nivela_tab_home
    }

private val Tab.icon: Int
    get() = when (this) {
        Tab.Today -> R.drawable.nivela_ic_today
        Tab.History -> R.drawable.nivela_ic_history
        Tab.Sensor -> R.drawable.nivela_ic_target
        Tab.Home -> R.drawable.nivela_ic_home
    }

/** Toda la app: cuatro destinos, las hojas que se abren encima y el modo mesita. */
@Composable
fun NivelaScreen(ui: NivelaUi, nowMs: Long, dark: Boolean, actions: NivelaActions, nav: Nav = rememberNav(ui.settings.chartHours)) {
    val state = remember(ui.snapshot, nowMs, nav.hours, ui.settings.range) { dashboardState(ui.snapshot, nowMs, nav.hours, ui.settings.range) }
    val ringingKind = (ui.alarmState as? AlarmState.Ringing)?.alarm?.kind
    // Toda alarma, real o de prueba, lleva al modo mesita
    LaunchedEffect(ringingKind) {
        if (ringingKind != null) nav.bedside = true
    }
    // Tras silenciar una alarma real en modo mesita, la confirmación se retira sola para volver al reloj tranquilo
    LaunchedEffect(ui.alarmState) {
        val silenced = ui.alarmState as? AlarmState.Silenced
        if (silenced != null && !silenced.alarm.test) {
            delay(18_000)
            actions.dismissAlarm()
        }
    }
    NivelaTheme(dark) {
        Crossfade(nav.bedside, animationSpec = tween(320), label = "bedside") { night ->
            if (night) Bedside(
                state = state,
                onStop = actions::stopAlarm,
                onExit = {
                    if (ui.alarmState is AlarmState.Ringing) actions.remindAlarm()
                    actions.dismissAlarm()
                    nav.bedside = false
                },
                alarmState = ui.alarmState,
                onSilencedAction = {
                    actions.dismissAlarm()
                    nav.bedside = false
                },
            ) else Shell(ui, state, nav, actions)
        }
    }
}

@Composable
private fun Shell(ui: NivelaUi, state: DashboardState, nav: Nav, actions: NivelaActions) {
    val colors = NivelaTheme.colors
    val saved = rememberSaveableStateHolder()
    val drop = remember { Drop() }
    BackHandler(nav.sheet == null && nav.tab != Tab.Today) { nav.tab = Tab.Today }
    Box(Modifier.fillMaxSize().background(colors.canvas)) {
        // Con una hoja abierta, TalkBack no debe recorrer lo que quedó detrás
        Column(if (nav.sheet != null) Modifier.fillMaxSize().clearAndSetSemantics { } else Modifier.fillMaxSize()) {
            Box(Modifier.weight(1f)) {
                AnimatedContent(nav.tab, transitionSpec = { fadeIn(tween(180)) togetherWith fadeOut(tween(90)) }, label = "tab") { tab ->
                    saved.SaveableStateProvider(tab.name) {
                        when (tab) {
                            Tab.Today -> Today(ui, state, nav, drop, actions)
                            Tab.History -> History(ui, state, nav, actions)
                            Tab.Sensor -> SensorTab(ui, state, nav, actions)
                            Tab.Home -> Home(ui, state, nav, actions)
                        }
                    }
                }
            }
            TabBar(nav, drop)
        }
        SheetHost(nav) { sheet ->
            when (sheet) {
                Sheet.Settings -> SettingsSheet(ui, state, nav, actions)
                Sheet.Alarms -> AlarmsSheet(ui, state, nav, actions)
                Sheet.Log -> LogSheet(ui.foods, state, nav, actions)
                Sheet.Event -> EventSheet(ui, state, nav, actions)
                Sheet.Pair -> PairSheet(ui, nav, actions)
                Sheet.Sensor -> SensorSheet(nav.sensor.orEmpty(), state, nav, actions)
                Sheet.Calibrate -> CalibrateSheet(state, nav, actions, several = ui.sensors.size > 1)
                Sheet.Server -> ServerSheet(ui.settings, nav, actions)
                Sheet.Link -> LinkSheet(ui.settings, nav, actions)
                Sheet.Mesh -> MeshSheet(ui, nav, actions)
                Sheet.Share -> ShareSheet(state, nav, actions)
                Sheet.Foods -> FoodsSheet(ui, nav, actions)
                Sheet.Food -> FoodSheet(ui, state, nav, actions)
                Sheet.FoodEdit -> FoodEditSheet(nav, actions)
                Sheet.Clarity -> ClaritySheet(ui, state.nowMs, nav, actions)
                Sheet.Engine -> EngineSheet(ui, state.nowMs, nav, actions)
                Sheet.Backup -> BackupSheet(ui, state.nowMs, nav, actions)
            }
        }
        ToastHost(nav, Modifier.align(Alignment.BottomCenter))
    }
}

@Composable
private fun TabBar(nav: Nav, drop: Drop) {
    val colors = NivelaTheme.colors
    Column(Modifier.fillMaxWidth().liquidBar(drop, nav.tab == Tab.Today)) {
        Row(
            Modifier
                .align(Alignment.CenterHorizontally)
                .windowInsetsPadding(WindowInsets.navigationBars.union(WindowInsets.displayCutout).only(WindowInsetsSides.Horizontal + WindowInsetsSides.Bottom))
                .widthIn(max = 640.dp)
                .selectableGroup(),
        ) {
            for (tab in Tab.entries) {
                val selected = nav.tab == tab
                val color by animateColorAsState(if (selected) colors.accent else colors.muted, tween(160), label = "tab color")
                Column(
                    Modifier.weight(1f).heightIn(min = 64.dp)
                        .selectable(selected, role = Role.Tab) { nav.tab = tab; nav.toast = null }
                        .padding(vertical = 8.dp),
                    Arrangement.Center, Alignment.CenterHorizontally,
                ) {
                    Icon(tab.icon, color, size = 24.dp)
                    // Con letra enorme el nombre no puede invadir el de al lado
                    val size = minOf(NivelaType.axis.fontSize.value * LocalDensity.current.fontScale, 17f)
                    Text(
                        stringResource(tab.label),
                        NivelaType.axis.copy(fontSize = (size / LocalDensity.current.fontScale).sp, fontWeight = FontWeight.SemiBold, textAlign = TextAlign.Center),
                        color, Modifier.padding(top = 4.dp), maxLines = 1,
                    )
                }
            }
        }
    }
}

/** Título grande y botón de Ajustes: la parte alta de Historial, Sensor y Hogar. */
@Composable
fun Page(title: String, nav: Nav, action: @Composable () -> Unit = { }, content: @Composable ColumnScope.(width: Dp) -> Unit) {
    val colors = NivelaTheme.colors
    BoxWithConstraints(Modifier.fillMaxSize().background(colors.canvas)) {
        val width = maxWidth
        Column(
            Modifier.verticalScroll(rememberScrollState()).statusBarsPadding().windowInsetsPadding(sideInsets()).fillMaxWidth(),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            Column(
                Modifier.widthIn(max = 720.dp).padding(horizontal = 20.dp).padding(top = 12.dp, bottom = 24.dp),
                verticalArrangement = Arrangement.spacedBy(14.dp),
            ) {
                Row(Modifier.fillMaxWidth(), Arrangement.spacedBy(8.dp), Alignment.CenterVertically) {
                    Text(title, NivelaType.headline, colors.ink, Modifier.weight(1f).semantics { heading() })
                    action()
                    SettingsButton(nav, colors.ink, colors.surfaceSubtle)
                }
                content(width)
            }
        }
        // Al desplazarse, el contenido no debe mezclarse con la hora y los iconos del sistema
        Spacer(Modifier.fillMaxWidth().windowInsetsTopHeight(WindowInsets.statusBars).background(colors.canvas))
    }
}

@Composable
fun SettingsButton(nav: Nav, ink: Color, background: Color) {
    RoundButton(R.drawable.nivela_ic_gear, stringResource(R.string.nivela_settings), ink, { nav.show(Sheet.Settings) }, background = background)
}

/** Lados que tapan la cámara o la barra de navegación con el teléfono acostado. */
@Composable
fun sideInsets() = WindowInsets.navigationBars.union(WindowInsets.displayCutout).only(WindowInsetsSides.Horizontal)
