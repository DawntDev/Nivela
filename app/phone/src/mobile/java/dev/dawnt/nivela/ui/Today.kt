// SPDX-License-Identifier: GPL-3.0-or-later
package dev.dawnt.nivela.ui

import android.util.Log
import androidx.annotation.StringRes
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.collectIsFocusedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBars
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.layout.windowInsetsTopHeight
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionInRoot
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import dev.dawnt.nivela.alarm.Notifications
import dev.dawnt.nivela.data.Problem
import dev.dawnt.nivela.data.Settings
import dev.dawnt.nivela.domain.DiaryEvent
import dev.dawnt.nivela.domain.EventKind
import dev.dawnt.nivela.domain.GlucoseUnit
import dev.dawnt.nivela.domain.Trend
import dev.dawnt.nivela.domain.between
import dev.dawnt.nivela.domain.cadenceMinutes
import dev.dawnt.nivela.domain.computeStats
import dev.dawnt.nivela.domain.coverage
import dev.dawnt.nivela.domain.dayParts
import dev.dawnt.nivela.domain.formatDelta
import dev.dawnt.nivela.domain.formatGlucose
import dev.dawnt.nivela.domain.recentDays
import dev.dawnt.nivela.domain.recentReadings
import dev.dawnt.nivela.domain.zoneOf
import kotlinx.coroutines.flow.map
import tk.glucodata.R

private const val DAY_MS = 24 * 3_600_000L

/** Periodo de GMI y CV: el que recomienda el consenso, aunque haya un mes cargado. */
private const val LONG_DAYS = 14

/** Los avisos que de verdad dejan mudas las alarmas: son los únicos que interrumpen la pantalla principal. */
fun mutingProblems(ui: NivelaUi): Set<Problem> = ui.problems intersect setOf(Problem.Volume, Problem.DndMutesAlarms, Problem.Notifications)

@Composable
fun Today(ui: NivelaUi, state: DashboardState, nav: Nav, drop: Drop, actions: NivelaActions) {
    val colors = NivelaTheme.colors
    val hero = animateHero(state.hero)
    BoxWithConstraints(Modifier.fillMaxSize().background(colors.canvas)) {
        val width = maxWidth
        val short = maxHeight < 440.dp
        val gutter = if (width < 600.dp) 20.dp else 32.dp
        val scroll = rememberScrollState()
        if (short) SideEffect { drop.x = Float.NaN } else DropOnScroll(drop, scroll)
        Column(Modifier.verticalScroll(scroll)) {
            Box(Modifier.fillMaxWidth().drawBehind { drawRect(hero.value.background) }, Alignment.TopCenter) {
                Hero(
                    ui, state, hero, width, short, nav, actions,
                    Modifier.statusBarsPadding().windowInsetsPadding(sideInsets()).widthIn(max = 960.dp).padding(horizontal = gutter),
                )
            }
            Column(
                Modifier.align(Alignment.CenterHorizontally).windowInsetsPadding(sideInsets()).widthIn(max = 960.dp)
                    .padding(horizontal = gutter).padding(top = 18.dp, bottom = 24.dp),
                verticalArrangement = Arrangement.spacedBy(14.dp),
            ) {
                if (!state.engineFailed) Warnings(ui, state, nav)
                val readings = remember(ui.history, ui.snapshot) { ui.allReadings() }
                val range = state.range
                val today = remember(state.nowMs / 60_000) { recentDays(state.nowMs, 1).single() }
                if (state.readings.isNotEmpty()) RecentCard(state)
                if (readings.isNotEmpty()) {
                    val from = state.toMs - DAY_MS
                    val day = remember(readings, from, range) { readings.between(from, state.toMs) }
                    val stats = remember(day, range) { computeStats(day, range) }
                    val covered = remember(day, from) { coverage(day, from, state.toMs) }
                    val recent = remember(readings, from) { readings.between(state.toMs - LONG_DAYS * DAY_MS, state.toMs) }
                    val long = remember(recent, range) { computeStats(recent, range) }
                    val first = recent.firstOrNull()?.timeMs ?: state.toMs
                    val days = ((state.toMs - first + DAY_MS - 1) / DAY_MS).toInt().coerceIn(1, LONG_DAYS)
                    val sinceMidnight = remember(readings, today) { readings.between(today.fromMs, today.toMs - 1) }
                    val todays = remember(sinceMidnight, range) { computeStats(sinceMidnight, range) }
                    SummaryCard(stats, covered, todays, long, days, state.unit)
                    val parts = remember(sinceMidnight, range) { dayParts(sinceMidnight, range) }
                    DayPartsCard(stringResource(R.string.nivela_parts_today), parts, state.unit, range)
                }
                val events = remember(ui.events, today) { ui.events.filter { it.timeMs in today.fromMs until today.toMs }.asReversed() }
                if (events.isNotEmpty()) EventsCard(events, state.unit, nav::openEvent)
            }
        }
        // La barra de estado conserva el color de la cabecera al desplazarse, para que la hora se lea
        Spacer(Modifier.fillMaxWidth().windowInsetsTopHeight(WindowInsets.statusBars).drawBehind { drawRect(hero.value.background) })
        val log = stringResource(R.string.nivela_log)
        val focused by drop.touch.collectIsFocusedAsState()
        // Aquí solo se toca; la gota la dibuja la barra de pestañas, que es donde se mete.
        // Con el teléfono acostado taparía la curva: allí el botón está en la cabecera
        if (!short) Box(
            Modifier.align(Alignment.BottomEnd).windowInsetsPadding(sideInsets()).padding(gutter, Drop.Gap).size(Drop.Size)
                .onGloballyPositioned { drop.x = it.positionInRoot().x + it.size.width / 2f }
                .then(
                    if (drop.hidden) Modifier
                    else Modifier.clip(CircleShape).then(if (focused) Modifier.border(3.dp, colors.ink, CircleShape) else Modifier)
                        .clickable(drop.touch, indication = null, role = Role.Button) { nav.log() }.semantics { contentDescription = log },
                ),
        )
    }
}

/** Cuántas lecturas caben sin que la lista compita con la curva. */
private const val RECENT = 5

/** Las últimas lecturas, una por fila: hora, cifra, cambio y flecha. */
@Composable
private fun RecentCard(state: DashboardState) {
    val colors = NivelaTheme.colors
    val clock = rememberClock()
    val context = LocalContext.current
    var open by rememberSaveable { mutableStateOf(false) }
    val recent = remember(state.readings) { recentReadings(state.readings, RECENT) }
    val every = remember(state.readings) { cadenceMinutes(state.readings) }
    Fold(R.drawable.nivela_ic_clock, stringResource(R.string.nivela_recent), every?.let { stringResource(R.string.nivela_every_minutes, it) }, open, { open = it }) {
        for ((reading, delta, trend) in recent) {
            Divider()
            val value = formatGlucose(reading.mgdl, state.unit)
            val change = delta?.let { formatDelta(it, state.unit)?.substringBefore(' ') ?: "±0" }
            val spoken = listOfNotNull(
                clock.time(reading.timeMs), "$value ${state.unit.label}", delta?.let { formatDelta(it, state.unit) ?: context.getString(R.string.nivela_no_change) },
                context.getString(trend.label).takeIf { trend != Trend.None },
            ).joinToString(", ")
            Row(Modifier.fillMaxWidth().padding(vertical = 10.dp).clearAndSetSemantics { contentDescription = spoken }, verticalAlignment = Alignment.CenterVertically) {
                Box(Modifier.size(12.dp).background(colors.zones[zoneOf(reading.mgdl, state.range)], CircleShape))
                Text(clock.time(reading.timeMs), NivelaType.small, colors.muted, Modifier.padding(start = 12.dp).weight(1f), maxLines = 1)
                Text(value, NivelaType.label.copy(fontFeatureSettings = "tnum"), colors.ink, maxLines = 1)
                Text(change.orEmpty(), NivelaType.small.copy(textAlign = TextAlign.End, fontFeatureSettings = "tnum"), colors.muted, Modifier.weight(0.7f), maxLines = 1)
                // El hueco se reserva aunque no haya flecha, para que las cifras queden en columna
                Box(Modifier.padding(start = 12.dp).size(40.dp, 22.dp), Alignment.CenterStart) { if (trend != Trend.None) TrendArrow(trend, colors.card.ink, 20.dp) }
            }
        }
    }
}

/** Lo que hay que saber sin buscarlo: nada, si las alarmas van a sonar y el sensor sigue vivo. */
@Composable
private fun Warnings(ui: NivelaUi, state: DashboardState, nav: Nav) {
    val on = ui.settings.alarms
    val none = !on.urgent && !on.low && !on.high && !on.elevated && !on.rate && !on.forecast && !on.lost
    val settings = { nav.show(Sheet.Settings) }
    when {
        state.latest != null && !ui.settings.monitor -> WarnCard(R.string.nivela_alarms_off, R.string.nivela_warn_monitor, settings)
        state.latest != null && none -> WarnCard(R.string.nivela_alarms_off, R.string.nivela_alarms_off_note, settings)
        mutingProblems(ui).isNotEmpty() -> WarnCard(R.string.nivela_muted_title, R.string.nivela_muted_note, settings)
    }
    val sensor = ui.sensors.firstOrNull { it.name == state.main } ?: ui.sensors.maxByOrNull { it.lastReadingMs }
    if (!state.fromHome && sensor?.daysLeft(state.nowMs) == 0) WarnCard(R.string.nivela_sensor_ended, R.string.nivela_sensor_ended_note, { nav.tab = Tab.Sensor })
}

@Composable
private fun WarnCard(@StringRes title: Int, @StringRes note: Int, onClick: () -> Unit) {
    Pressable(onClick, WarnFill, WarnInk, Modifier.fillMaxWidth(), CardShape, Alignment.CenterStart) {
        Row(Modifier.padding(16.dp), verticalAlignment = Alignment.CenterVertically) {
            Icon(R.drawable.nivela_ic_warn, WarnInk, size = 26.dp)
            Column(Modifier.weight(1f).padding(horizontal = 12.dp)) {
                Text(stringResource(title), NivelaType.label, WarnInk)
                Text(stringResource(note), NivelaType.small, WarnInk)
            }
        }
    }
}

private fun NivelaColors.of(kind: EventKind) = when (kind) {
    EventKind.Carbs -> carbs
    EventKind.Insulin -> accent
    EventKind.Exercise -> zones.inRange
    else -> muted
}

internal val EventKind.icon: Int
    get() = when (this) {
        EventKind.Carbs -> R.drawable.nivela_ic_food
        EventKind.Insulin -> R.drawable.nivela_ic_insulin
        EventKind.Exercise -> R.drawable.nivela_ic_exercise
        EventKind.Fingerstick -> R.drawable.nivela_ic_drop
        EventKind.Note -> R.drawable.nivela_ic_note
    }

/**
 * Al tocar uno se abre para corregirlo o borrarlo.
 * @param dates con registros de varios días, para que cada uno diga el suyo
 */
@Composable
fun EventsCard(events: List<DiaryEvent>, unit: GlucoseUnit, onOpen: (String) -> Unit, modifier: Modifier = Modifier, dates: Dates? = null) = RowsCard(
    *events.map<DiaryEvent, @Composable () -> Unit> { event -> { EventRow(event, unit, { onOpen(event.id) }, dates) } }.toTypedArray(),
    modifier = modifier,
)

@Composable
private fun EventRow(event: DiaryEvent, unit: GlucoseUnit, onOpen: () -> Unit, dates: Dates? = null) {
    val colors = NivelaTheme.colors
    val tint = colors.of(event.kind)
    val time = rememberClock().time(event.timeMs)
    Row(Modifier.fillMaxWidth().clickable(role = Role.Button, onClick = onOpen).padding(vertical = 12.dp), verticalAlignment = Alignment.CenterVertically) {
        Box(Modifier.size(34.dp).background(tint.copy(alpha = 0.14f), RoundedCornerShape(10.dp)), Alignment.Center) {
            Icon(event.kind.icon, tint, size = 19.dp)
        }
        Column(Modifier.weight(1f).padding(start = 12.dp)) {
            Text(LocalContext.current.eventText(event, unit), NivelaType.label, colors.ink)
            Text(if (dates == null) time else stringResource(R.string.nivela_event_amount, dates.day(event.timeMs), time), NivelaType.small, colors.muted)
        }
        Icon(R.drawable.nivela_ic_chevron, colors.muted, size = 20.dp)
    }
}
