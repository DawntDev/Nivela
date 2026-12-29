// SPDX-License-Identifier: GPL-3.0-or-later
package dev.dawnt.nivela.ui

import androidx.annotation.StringRes
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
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
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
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
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.dawnt.nivela.alarm.title
import dev.dawnt.nivela.domain.ClinicalStats
import dev.dawnt.nivela.data.reportCsv
import dev.dawnt.nivela.data.writeReportPdf
import dev.dawnt.nivela.domain.Day
import dev.dawnt.nivela.domain.DiaryEvent
import dev.dawnt.nivela.domain.GlucoseReading
import dev.dawnt.nivela.domain.GlucoseZone
import dev.dawnt.nivela.domain.between
import dev.dawnt.nivela.domain.computeAgp
import dev.dawnt.nivela.domain.computeStats
import dev.dawnt.nivela.domain.dayParts
import dev.dawnt.nivela.domain.elapsedMs
import dev.dawnt.nivela.domain.joinedCoverage
import dev.dawnt.nivela.domain.recentDays
import dev.dawnt.nivela.domain.toggleDay
import dev.dawnt.nivela.domain.zoneShares
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.roundToInt
import kotlinx.coroutines.flow.map
import tk.glucodata.NivelaBridge.Screen
import tk.glucodata.R

private const val DAYS = 30
private const val WEEK = 7
private const val NOON = 12 * 3_600_000L

/** Con menos días, un perfil AGP todavía no representa lo habitual. */
private const val PROFILE_DAYS = 14

/** Registros que se enseñan de entrada; un mes entero puede traer cientos. */
private const val FIRST_EVENTS = 8

private val QUICK_PERIODS = listOf(7, 14, 30)

@Composable
fun History(ui: NivelaUi, state: DashboardState, nav: Nav, actions: NivelaActions) {
    val colors = NivelaTheme.colors
    val dates = rememberDates()
    // Cuántos días atrás, para que a medianoche lo elegido no salte de «hoy» a un día vacío
    var picked by rememberSaveable { mutableStateOf(listOf(0)) }
    var joining by rememberSaveable { mutableStateOf(false) }
    var week by rememberSaveable { mutableIntStateOf(0) }
    val readings = remember(ui.history, ui.snapshot) { ui.allReadings() }
    val days = remember(state.nowMs / 60_000) { recentDays(state.nowMs, DAYS) }
    Page(stringResource(R.string.nivela_tab_history), nav) { width ->
        if (ui.snapshot == null || (ui.history == null && readings.isEmpty())) {
            Text(stringResource(R.string.nivela_loading), NivelaType.body, colors.muted)
            return@Page
        }
        val byDay = remember(readings, days) { days.map { readings.between(it.fromMs, it.toMs - 1) } }
        val stats = remember(byDay, state.range) { byDay.map { computeStats(it, state.range) } }
        PeriodChips(picked, joining, { picked = List(it) { ago -> ago }; week = 0 }) { joining = !joining }
        DayStrip(days, stats, picked, joining, week, dates, { week = it }) { picked = if (joining) toggleDay(picked, it) else listOf(it) }

        // Del más antiguo al más reciente
        val chosen = remember(picked) { picked.map { DAYS - 1 - it }.sorted() }
        val selection = remember(chosen, days, byDay, state.range) { Selection(chosen.map(days::get), chosen.map(byDay::get), state) }
        val events = remember(ui.events, selection.days) { ui.events.filter { e -> selection.days.any { e.timeMs in it.fromMs until it.toMs } } }
        val covered = joinedCoverage(selection.days, selection.byDay, state.nowMs)
        val title = selectionTitle(picked, selection.days, dates)
        // El tiempo con sensor de verdad: es lo que se reparte entre las zonas
        val coveredMs = (covered * elapsedMs(selection.days, state.nowMs)).toLong()
        if (chosen.size == 1) OneDay(selection, title, covered, coveredMs, readings, events, state, width)
        else ManyDays(selection, title, covered, coveredMs, state, width, dates)
        if (selection.stats != null) {
            Metrics(selection.stats, state.unit, state.range, coverage = covered.takeIf { chosen.size > 1 })
            ShareButtons(selection, title, covered, coveredMs, events, state, dates, actions)
        }
        Events(events, state, dates.takeIf { chosen.size > 1 }, picked)
        if (state.engineFailed) WideButton(stringResource(R.string.nivela_classic), { actions.open(Screen.Classic) }, primary = false)
    }
}

/** Los días elegidos y sus cifras, ya juntas. */
private class Selection(val days: List<Day>, val byDay: List<List<GlucoseReading>>, state: DashboardState) {
    val readings = byDay.flatten()
    val stats = computeStats(readings, state.range)
    val parts = dayParts(readings, state.range)
    val withData = byDay.count { it.isNotEmpty() }
}

/** «Hoy, lun 29 dic», «Últimos 14 días» o «3 días juntos». */
@Composable
private fun selectionTitle(picked: List<Int>, days: List<Day>, dates: Dates): String {
    val name = dates.day(days.last().fromMs + NOON)
    return when {
        picked == listOf(0) -> stringResource(R.string.nivela_today_date, name)
        picked.size == 1 -> name
        picked.last() == picked.size - 1 -> stringResource(R.string.nivela_last_days, picked.size)
        else -> stringResource(R.string.nivela_joined_days, picked.size)
    }
}

/** «16 dic – 29 dic»; con huecos de por medio, además cuántos días tienen lecturas. */
@Composable
private fun periodText(selection: Selection, dates: Dates): String {
    val span = "${dates.date(selection.days.first().fromMs + NOON)} – ${dates.date(selection.days.last().fromMs + NOON)}"
    return if (selection.withData == selection.days.size) span
    else stringResource(R.string.nivela_event_amount, span, stringResource(R.string.nivela_days_with_data, selection.withData, selection.days.size))
}

@Composable
private fun OneDay(selection: Selection, title: String, covered: Double, coveredMs: Long, readings: List<GlucoseReading>, events: List<DiaryEvent>, state: DashboardState, width: Dp) {
    val day = selection.days.single()
    val stats = selection.stats
    Card {
        FlowDayTitle(title, stats)
        ChartPanel(
            readings, day.fromMs, day.toMs, state, events, NivelaTheme.colors.card,
            height = if (width < 600.dp) 220.dp else 280.dp, compact = true, modifier = Modifier.padding(top = 4.dp), day = title,
        )
        if (stats != null) {
            RangeBar(zoneShares(stats), Modifier.padding(top = 10.dp))
            ZoneList(stats, coveredMs, Modifier.padding(top = 10.dp))
            LowCoverage(covered)
        }
    }
    if (stats != null) DayPartsCard(stringResource(R.string.nivela_parts_day), selection.parts, state.unit, state.range)
}

@Composable
private fun ManyDays(selection: Selection, title: String, covered: Double, coveredMs: Long, state: DashboardState, width: Dp, dates: Dates) {
    val colors = NivelaTheme.colors
    val stats = selection.stats
    val profile = remember(selection) { computeAgp(selection.readings) }
    Card {
        FlowDayTitle(title, stats)
        Text(periodText(selection, dates), NivelaType.small, colors.muted, Modifier.padding(top = 2.dp))
        AgpChart(profile, state.unit, state.range, if (width < 600.dp) 240.dp else 300.dp, Modifier.padding(top = 12.dp))
        if (stats != null && selection.withData < PROFILE_DAYS) {
            Text(stringResource(R.string.nivela_agp_few_days, PROFILE_DAYS), NivelaType.small, colors.muted, Modifier.padding(top = 10.dp))
        }
    }
    if (stats == null) return
    Card {
        RangeBar(zoneShares(stats))
        ZoneList(stats, coveredMs, Modifier.padding(top = 10.dp))
        LowCoverage(covered)
    }
    PartPatternCard(selection.parts, state.unit)
}

@Composable
private fun LowCoverage(covered: Double) {
    if (covered < 0.7) Text(
        stringResource(R.string.nivela_coverage, (covered * 100).roundToInt()), NivelaType.small, NivelaTheme.colors.muted, Modifier.padding(top = 8.dp),
    )
}

@Composable
private fun Events(events: List<DiaryEvent>, state: DashboardState, dates: Dates?, picked: List<Int>) {
    if (events.isEmpty()) {
        val text = if (dates == null) R.string.nivela_no_events else R.string.nivela_no_events_days
        return Text(stringResource(text), NivelaType.small, NivelaTheme.colors.muted, Modifier.padding(horizontal = 4.dp))
    }
    var all by rememberSaveable(picked) { mutableStateOf(false) }
    val shown = if (all) events else events.takeLast(FIRST_EVENTS)
    EventsCard(shown.asReversed(), state.unit, dates = dates)
    if (shown.size < events.size) WideButton(stringResource(R.string.nivela_all_events, events.size), { all = true }, primary = false)
}

@Composable
private fun ShareButtons(
    selection: Selection, title: String, covered: Double, coveredMs: Long, events: List<DiaryEvent>, state: DashboardState, dates: Dates, actions: NivelaActions,
) {
    val context = LocalContext.current
    val stats = selection.stats ?: return
    val period = if (selection.days.size > 1) periodText(selection, dates) else null
    val header = listOf(R.string.nivela_csv_date, R.string.nivela_csv_time, R.string.nivela_csv_type, R.string.nivela_csv_value, R.string.nivela_unit, R.string.nivela_event_note).map { stringResource(it) }
    Card {
        Text(stringResource(R.string.nivela_share_title), NivelaType.label, NivelaTheme.colors.ink, Modifier.semantics { heading() })
        Text(stringResource(R.string.nivela_share_note), NivelaType.small, NivelaTheme.colors.muted, Modifier.padding(top = 2.dp, bottom = 12.dp))
        val report = Report(title, period, stats, covered, coveredMs, selection.parts, events, state.unit, state.range, selection.days, selection.readings)
        val name = {
            val stamp = SimpleDateFormat("yyyy-MM-dd", Locale.US)
            "nivela-" + listOf(selection.days.first(), selection.days.last()).map { stamp.format(Date(it.fromMs + NOON)) }.distinct().joinToString("_")
        }
        WideButton(stringResource(R.string.nivela_share_pdf), {
            actions.shareFile("${name()}.pdf", "application/pdf") { out -> writeReportPdf(context, report, state.nowMs, out) }
        })
        WideButton(stringResource(R.string.nivela_share_summary), { actions.shareText(context.reportText(report)) }, Modifier.padding(top = 10.dp), primary = false)
        WideButton(stringResource(R.string.nivela_share_csv), {
            actions.shareFile("${name()}.csv", "text/csv") { out ->
                val csv = reportCsv(
                    selection.readings, events, state.unit, header,
                    kinds = { context.getString(it?.label ?: R.string.nivela_csv_glucose) }, unitOf = { it.unitLabel(state.unit) },
                )
                out.write(csv.toByteArray())
            }
        }, Modifier.padding(top = 10.dp), primary = false)
    }
}

/** Periodos de un toque y el modo para ir marcando días sueltos. */
@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun PeriodChips(picked: List<Int>, joining: Boolean, onPeriod: (Int) -> Unit, onJoin: () -> Unit) {
    FlowRow(Modifier.fillMaxWidth(), Arrangement.spacedBy(8.dp), Arrangement.spacedBy(8.dp)) {
        for (count in QUICK_PERIODS) {
            val selected = picked.size == count && picked.last() == count - 1
            Chip(stringResource(R.string.nivela_days_short, count), selected, Modifier.selectable(selected, role = Role.RadioButton) { onPeriod(count) })
        }
        Chip(stringResource(R.string.nivela_join_days), joining, Modifier.toggleable(joining, role = Role.Switch) { onJoin() })
    }
}

@Composable
private fun Chip(text: String, selected: Boolean, action: Modifier) {
    val colors = NivelaTheme.colors
    val background by animateColorAsState(if (selected) colors.accent else colors.surface, tween(160), label = "chip")
    Box(
        Modifier.clip(CircleShape).background(background).then(action).heightIn(min = 48.dp).padding(horizontal = 16.dp),
        Alignment.Center,
    ) { Text(text, NivelaType.smallStrong, if (selected) colors.onAccent else colors.ink) }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun FlowDayTitle(name: String, stats: ClinicalStats?) {
    val colors = NivelaTheme.colors
    FlowRow(Modifier.fillMaxWidth(), Arrangement.SpaceBetween, itemVerticalAlignment = Alignment.CenterVertically) {
        Text(name, NivelaType.title.copy(fontSize = 22.sp), colors.ink, Modifier.semantics { heading() })
        if (stats != null) {
            val whole = zoneShares(stats)[GlucoseZone.InRange.ordinal].whole
            Text(stringResource(R.string.nivela_percent_in_range, whole), NivelaType.label, colors.zones.inRange)
        }
    }
}

/**
 * Una barra por día, tan alta como el tiempo en rango; una semana a la vez, hasta 30 días atrás. Tocar un
 * día lo elige; al juntar, cada toque lo marca o lo desmarca.
 */
@Composable
private fun DayStrip(
    days: List<Day>, stats: List<ClinicalStats?>, picked: List<Int>, joining: Boolean, week: Int, dates: Dates,
    onWeek: (Int) -> Unit, onPick: (Int) -> Unit,
) {
    val colors = NivelaTheme.colors
    val today = stringResource(R.string.nivela_today)
    val noData = stringResource(R.string.nivela_no_data)
    val oldest = (days.size - 1) / WEEK
    // La última página retrocede solo lo justo, para no dejar huecos: los 7 días más antiguos
    val newestAgo = minOf(week * WEEK, days.size - WEEK)
    val shown = (newestAgo + WEEK - 1 downTo newestAgo).toList()
    fun day(ago: Int) = days[days.lastIndex - ago]
    Card(padding = PaddingValues(8.dp)) {
        Row(Modifier.fillMaxWidth().padding(bottom = 4.dp), verticalAlignment = Alignment.CenterVertically) {
            WeekButton(R.string.nivela_week_before, back = true, enabled = week < oldest) { onWeek(week + 1) }
            Text(
                "${dates.date(day(shown.first()).fromMs + NOON)} – ${dates.date(day(shown.last()).fromMs + NOON)}",
                NivelaType.smallStrong.copy(textAlign = TextAlign.Center), colors.ink, Modifier.weight(1f),
            )
            WeekButton(R.string.nivela_week_after, back = false, enabled = week > 0) { onWeek(week - 1) }
        }
        if (joining) Text(
            stringResource(R.string.nivela_join_hint), NivelaType.small.copy(textAlign = TextAlign.Center), colors.muted,
            Modifier.fillMaxWidth().padding(horizontal = 8.dp).padding(bottom = 8.dp),
        )
        Row(if (joining) Modifier else Modifier.selectableGroup(), Arrangement.spacedBy(2.dp)) {
            for (ago in shown) {
                val selected = ago in picked
                val noon = day(ago).fromMs + NOON
                val whole = stats[days.lastIndex - ago]?.let { zoneShares(it)[GlucoseZone.InRange.ordinal].whole }
                val spoken = "${dates.day(noon)}, ${if (whole == null) noData else stringResource(R.string.nivela_percent_in_range, whole)}"
                val background by animateColorAsState(if (selected) colors.accent else colors.surface, tween(160), label = "day")
                val bar by animateColorAsState(if (selected) colors.onAccent else colors.zones.inRange, tween(160), label = "bar")
                val height = animateFloatAsState((whole ?: 0) / 100f, tween(380, easing = Motion.EaseInOut), label = "height")
                Column(
                    Modifier.weight(1f).clip(RoundedCornerShape(16.dp)).background(background)
                        .then(
                            if (joining) Modifier.toggleable(selected, role = Role.Checkbox) { onPick(ago) }
                            else Modifier.selectable(selected, role = Role.Tab) { onPick(ago) },
                        )
                        .padding(vertical = 10.dp)
                        .clearAndSetSemantics { contentDescription = spoken },
                    horizontalAlignment = Alignment.CenterHorizontally,
                ) {
                    Box(
                        Modifier.size(12.dp, 60.dp).clip(CircleShape).background(if (selected) colors.onAccent.copy(alpha = 0.28f) else colors.surfaceSubtle)
                            .drawBehind { drawRoundRect(bar, Offset(0f, size.height * (1 - height.value)), Size(size.width, size.height * height.value), CornerRadius(size.width / 2)) },
                    )
                    val scale = LocalDensity.current.fontScale
                    val style = NivelaType.axis.copy(fontWeight = FontWeight.SemiBold, fontSize = (13 * minOf(scale, 1.25f) / scale).sp)
                    val ink = if (selected) colors.onAccent else colors.ink
                    Text(if (ago == 0) today else dates.weekday(noon), style, ink, Modifier.padding(top = 8.dp), maxLines = 1)
                    // Con varias semanas, «lun» ya no basta para saber qué día es
                    Text(dates.dayOfMonth(noon), style.copy(fontWeight = FontWeight.Normal), if (selected) colors.onAccent else colors.muted, maxLines = 1)
                }
            }
        }
    }
}

@Composable
private fun WeekButton(@StringRes label: Int, back: Boolean, enabled: Boolean, onClick: () -> Unit) {
    val colors = NivelaTheme.colors
    val name = stringResource(label)
    Pressable(onClick, Color.Transparent, colors.ink, Modifier.size(48.dp).semantics { contentDescription = name }, enabled = enabled) {
        Icon(R.drawable.nivela_ic_chevron, colors.ink, Modifier.graphicsLayer { alpha = if (enabled) 1f else 0.3f; rotationZ = if (back) 180f else 0f }, 22.dp)
    }
}
