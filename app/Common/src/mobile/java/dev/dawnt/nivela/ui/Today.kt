// SPDX-License-Identifier: GPL-3.0-or-later
package dev.dawnt.nivela.ui

import android.util.Log
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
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
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import dev.dawnt.nivela.alarm.Notifications
import dev.dawnt.nivela.data.Problem
import dev.dawnt.nivela.data.Settings
import dev.dawnt.nivela.domain.DiaryEvent
import dev.dawnt.nivela.domain.AlarmLimits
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
fun Today(ui: NivelaUi, state: DashboardState, nav: Nav, actions: NivelaActions) {
    val colors = NivelaTheme.colors
    val hero = colors.hero(state.hero)
    val heroBackground = animateColorAsState(hero.background, tween(400), label = "hero")
    BoxWithConstraints(Modifier.fillMaxSize().background(colors.canvas)) {
        val width = maxWidth
        val short = maxHeight < 440.dp
        val gutter = if (width < 600.dp) 20.dp else 32.dp
        Column(Modifier.verticalScroll(rememberScrollState())) {
            Box(Modifier.fillMaxWidth().drawBehind { drawRect(heroBackground.value) }, Alignment.TopCenter) {
                Hero(
                    ui, state, hero, width, short, nav, actions,
                    Modifier.statusBarsPadding().windowInsetsPadding(sideInsets()).widthIn(max = 960.dp).padding(horizontal = gutter),
                )
            }
            Column(
                Modifier.align(Alignment.CenterHorizontally).windowInsetsPadding(sideInsets()).widthIn(max = 960.dp)
                    // Abajo, sitio para que el botón + no tape la última tarjeta
                    .padding(horizontal = gutter).padding(top = 18.dp, bottom = 96.dp),
                verticalArrangement = Arrangement.spacedBy(14.dp),
            ) {
                if (!state.engineFailed && mutingProblems(ui).isNotEmpty()) MutedCard(nav)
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
                DiaryCard(events, state.unit, nav)
                LiveCard(ui, state, nav)
            }
        }
        // La barra de estado conserva el color de la cabecera al desplazarse, para que la hora se lea
        Spacer(Modifier.fillMaxWidth().windowInsetsTopHeight(WindowInsets.statusBars).drawBehind { drawRect(heroBackground.value) })
        val log = stringResource(R.string.nivela_log)
        // Con el teléfono acostado taparía la curva: allí el botón está en la cabecera
        if (!short) Pressable(
            { nav.log() }, colors.accent, colors.ink,
            Modifier.align(Alignment.BottomEnd).windowInsetsPadding(sideInsets()).padding(gutter, 16.dp)
                .shadow(8.dp, RoundedCornerShape(20.dp)).border(2.dp, colors.surface, RoundedCornerShape(20.dp)).size(60.dp).semantics { contentDescription = log },
            RoundedCornerShape(20.dp),
        ) { Icon(R.drawable.nivela_ic_plus, colors.onAccent, size = 30.dp) }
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

@Composable
private fun MutedCard(nav: Nav) {
    Pressable({ nav.show(Sheet.Settings) }, WarnFill, WarnInk, Modifier.fillMaxWidth(), CardShape, Alignment.CenterStart) {
        Row(Modifier.padding(16.dp), verticalAlignment = Alignment.CenterVertically) {
            Icon(R.drawable.nivela_ic_warn, WarnInk, size = 26.dp)
            Column(Modifier.weight(1f).padding(horizontal = 12.dp)) {
                Text(stringResource(R.string.nivela_muted_title), NivelaType.label, WarnInk)
                Text(stringResource(R.string.nivela_muted_note), NivelaType.small, WarnInk)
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

private val EventKind.icon: Int
    get() = when (this) {
        EventKind.Carbs -> R.drawable.nivela_ic_food
        EventKind.Insulin -> R.drawable.nivela_ic_insulin
        EventKind.Exercise -> R.drawable.nivela_ic_exercise
        EventKind.Fingerstick -> R.drawable.nivela_ic_drop
        EventKind.Note -> R.drawable.nivela_ic_note
    }

/** @param dates con registros de varios días, para que cada uno diga el suyo */
@Composable
fun EventsCard(events: List<DiaryEvent>, unit: GlucoseUnit, modifier: Modifier = Modifier, dates: Dates? = null) = RowsCard(
    *events.map<DiaryEvent, @Composable () -> Unit> { event -> { EventRow(event, unit, dates) } }.toTypedArray(),
    modifier = modifier,
)

@Composable
private fun EventRow(event: DiaryEvent, unit: GlucoseUnit, dates: Dates? = null) {
    val colors = NivelaTheme.colors
    val tint = colors.of(event.kind)
    val time = rememberClock().time(event.timeMs)
    Row(Modifier.fillMaxWidth().padding(vertical = 12.dp).semantics(mergeDescendants = true) { }, verticalAlignment = Alignment.CenterVertically) {
        Box(Modifier.size(34.dp).background(tint.copy(alpha = 0.14f), RoundedCornerShape(10.dp)), Alignment.Center) {
            Icon(event.kind.icon, tint, size = 19.dp)
        }
        Column(Modifier.padding(start = 12.dp)) {
            Text(LocalContext.current.eventText(event, unit), NivelaType.label, colors.ink)
            Text(if (dates == null) time else stringResource(R.string.nivela_event_amount, dates.day(event.timeMs), time), NivelaType.small, colors.muted)
        }
    }
}

private val QUICK = listOf(
    EventKind.Carbs to R.string.nivela_quick_meal,
    EventKind.Insulin to R.string.nivela_event_insulin,
    EventKind.Exercise to R.string.nivela_event_exercise,
    EventKind.Note to R.string.nivela_event_note,
)

/** Registrar en un toque y, debajo, lo que ya se registró hoy. */
@Composable
private fun DiaryCard(events: List<DiaryEvent>, unit: GlucoseUnit, nav: Nav) {
    val colors = NivelaTheme.colors
    val perRow = if (LocalDensity.current.fontScale > 1.15f || LocalConfiguration.current.screenWidthDp < 380) 2 else 4
    Card {
        Text(stringResource(R.string.nivela_diary_today), NivelaType.label, colors.ink, Modifier.semantics { heading() })
        for (row in QUICK.chunked(perRow)) Row(Modifier.fillMaxWidth().padding(top = 10.dp), Arrangement.spacedBy(8.dp)) {
            for ((kind, name) in row) Pressable(
                { nav.log(kind) }, colors.surfaceSubtle, colors.ink, Modifier.weight(1f).heightIn(min = 64.dp), RoundedCornerShape(16.dp),
            ) {
                Column(Modifier.padding(horizontal = 4.dp, vertical = 10.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                    Icon(kind.icon, colors.of(kind), size = 22.dp)
                    Text(stringResource(name), NivelaType.smallStrong, colors.ink, Modifier.padding(top = 6.dp), maxLines = 1)
                }
            }
        }
        if (events.isEmpty()) Text(stringResource(R.string.nivela_diary_empty), NivelaType.small, colors.muted, Modifier.padding(top = 12.dp))
        else Column(Modifier.padding(top = 6.dp)) {
            events.forEachIndexed { i, event ->
                if (i > 0) Box(Modifier.fillMaxWidth().height(1.dp).background(colors.border))
                EventRow(event, unit)
            }
        }
    }
}

/** De dónde vienen las lecturas, si las alarmas están listas y el modo mesita. Cada fila lleva a su sitio. */
@Composable
private fun LiveCard(ui: NivelaUi, state: DashboardState, nav: Nav) = RowsCard(
    { SourceRow(ui, state, nav) },
    { AlarmsRow(ui, state, nav) },
    { OpenRow(R.drawable.nivela_ic_moon_star, stringResource(R.string.nivela_bedside), stringResource(R.string.nivela_bedside_note), { nav.bedside = true }) },
)

@Composable
private fun SourceRow(ui: NivelaUi, state: DashboardState, nav: Nav) {
    val colors = NivelaTheme.colors
    val sensor = ui.sensors.maxByOrNull { it.lastReadingMs }
    if (state.fromHome) {
        val note = listOfNotNull(ui.settings.server?.host, state.latest?.let { ageText(it.timeMs, state.nowMs) }).joinToString(", ")
        return OpenRow(R.drawable.nivela_ic_home, stringResource(R.string.nivela_from_home), note, { nav.tab = Tab.Home })
    }
    val open = { nav.tab = Tab.Sensor }
    if (sensor == null) return OpenRow(R.drawable.nivela_ic_target, stringResource(R.string.nivela_no_sensor), stringResource(R.string.nivela_no_sensor_note), open, tint = colors.muted)
    val left = sensor.daysLeft(state.nowMs)
    val note = when (left) {
        null -> sensor.name
        0 -> stringResource(R.string.nivela_sensor_ended)
        else -> pluralStringResource(R.plurals.nivela_days_left, left, left)
    }
    OpenRow(R.drawable.nivela_ic_target, sensor.family.label, note, open, tint = if (left == 0) colors.zones.high else colors.accent)
}

/** Solo dice «activas» si de verdad van a sonar. */
@Composable
private fun AlarmsRow(ui: NivelaUi, state: DashboardState, nav: Nav) {
    val colors = NivelaTheme.colors
    val on = ui.settings.alarms
    val fmt = { mgdl: Int -> formatGlucose(mgdl.toDouble(), state.unit) }
    val levels = listOfNotNull(
        "<${fmt(AlarmLimits.URGENT)}".takeIf { on.urgent }, "<${fmt(AlarmLimits.LOW)}".takeIf { on.low }, ">${fmt(AlarmLimits.HIGH)}".takeIf { on.high },
        stringResource(R.string.nivela_alarm_rate).lowercase().takeIf { on.rate }, stringResource(R.string.nivela_alarm_forecast).lowercase().takeIf { on.forecast },
        stringResource(R.string.nivela_alarm_lost).lowercase().takeIf { on.lost },
    )
    val (title, note, fine) = when {
        !ui.settings.monitor -> Triple(R.string.nivela_alarms_off, stringResource(R.string.nivela_warn_monitor), false)
        levels.isEmpty() -> Triple(R.string.nivela_alarms_off, stringResource(R.string.nivela_alarms_off_note), false)
        mutingProblems(ui).isNotEmpty() -> Triple(R.string.nivela_alarms_problem, stringResource(R.string.nivela_muted_note), false)
        else -> Triple(R.string.nivela_alarms_on, levels.joinToString(" / "), true)
    }
    OpenRow(if (fine) R.drawable.nivela_ic_bell else R.drawable.nivela_ic_warn, stringResource(title), note, { nav.show(Sheet.Settings) }, tint = if (fine) colors.accent else colors.zones.high)
}
