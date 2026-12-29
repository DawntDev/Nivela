// SPDX-License-Identifier: GPL-3.0-or-later
package dev.dawnt.nivela.ui

import androidx.annotation.StringRes
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.awaitLongPressOrCancellation
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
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
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.RectangleShape
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.changedToUpIgnoreConsumed
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.onLongClick
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.dawnt.nivela.alarm.title
import dev.dawnt.nivela.data.reportCsv
import dev.dawnt.nivela.data.writeReportPdf
import dev.dawnt.nivela.domain.ClinicalStats
import dev.dawnt.nivela.domain.Day
import dev.dawnt.nivela.domain.DiaryEvent
import dev.dawnt.nivela.domain.GlucoseReading
import dev.dawnt.nivela.domain.GlucoseZone
import dev.dawnt.nivela.domain.between
import dev.dawnt.nivela.domain.computeAgp
import dev.dawnt.nivela.domain.computeStats
import dev.dawnt.nivela.domain.dayParts
import dev.dawnt.nivela.domain.daysBetween
import dev.dawnt.nivela.domain.elapsedMs
import dev.dawnt.nivela.domain.joinedCoverage
import dev.dawnt.nivela.domain.recentDays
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
    /** El día desde el que se arma un rango: el último que se tocó. */
    var anchor by rememberSaveable { mutableIntStateOf(0) }
    var week by rememberSaveable { mutableIntStateOf(0) }
    val readings = remember(ui.history, ui.snapshot) { ui.allReadings() }
    val days = remember(state.nowMs / 60_000) { recentDays(state.nowMs, DAYS) }
    val loading = ui.snapshot == null || (ui.history == null && readings.isEmpty())
    val byDay = remember(readings, days) { days.map { readings.between(it.fromMs, it.toMs - 1) } }
    val stats = remember(byDay, state.range) { byDay.map { computeStats(it, state.range) } }
    // Del más antiguo al más reciente
    val chosen = remember(picked) { picked.map { DAYS - 1 - it }.sorted() }
    val selection = remember(chosen, days, byDay, state.range) { Selection(chosen.map(days::get), chosen.map(byDay::get), state) }
    val events = remember(ui.events, selection.days) { ui.events.filter { e -> selection.days.any { e.timeMs in it.fromMs until it.toMs } } }
    val covered = joinedCoverage(selection.days, selection.byDay, state.nowMs)
    val title = selectionTitle(picked, selection.days, dates)
    // El tiempo con sensor de verdad: es lo que se reparte entre las zonas
    val coveredMs = (covered * elapsedMs(selection.days, state.nowMs)).toLong()
    val period = if (chosen.size > 1) periodText(picked, selection, dates) else null
    val share = @Composable {
        if (!loading && selection.stats != null) {
            RoundButton(R.drawable.nivela_ic_share, stringResource(R.string.nivela_share_title), colors.ink, {
                nav.share(Report(title, period, selection.stats, covered, coveredMs, selection.parts, events, state.unit, state.range, selection.days, selection.readings))
            }, background = colors.surfaceSubtle)
        }
    }
    Page(stringResource(R.string.nivela_tab_history), nav, share) { width ->
        if (loading) {
            Text(stringResource(R.string.nivela_loading), NivelaType.body, colors.muted)
            return@Page
        }
        DayStrip(
            days, stats, picked, week, dates, onWeek = { week = it },
            onPick = { anchor = it; picked = listOf(it) }, onRange = { picked = daysBetween(anchor, it) },
            onPeriod = { picked = List(it) { ago -> ago }; anchor = 0; week = 0 },
        )

        if (chosen.size == 1) OneDay(selection, title, covered, coveredMs, readings, events, state, width)
        else ManyDays(selection, title, period.orEmpty(), covered, coveredMs, state, width)
        if (selection.stats != null) Metrics(selection.stats, state.unit, state.range, coverage = covered.takeIf { chosen.size > 1 })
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

private fun endsToday(picked: List<Int>) = picked.first() == 0

/** «Hoy, lun 29 dic», «Últimos 14 días» o «23 dic – 28 dic». */
@Composable
private fun selectionTitle(picked: List<Int>, days: List<Day>, dates: Dates): String {
    val name = dates.day(days.last().fromMs + NOON)
    return when {
        picked == listOf(0) -> stringResource(R.string.nivela_today_date, name)
        picked.size == 1 -> name
        endsToday(picked) -> stringResource(R.string.nivela_last_days, picked.size)
        else -> spanText(days, dates)
    }
}

private fun spanText(days: List<Day>, dates: Dates) = "${dates.date(days.first().fromMs + NOON)} – ${dates.date(days.last().fromMs + NOON)}"

/** Lo que el título no dice, las fechas o cuántos días son, y cuántos tienen lecturas si falta alguno. */
@Composable
private fun periodText(picked: List<Int>, selection: Selection, dates: Dates): String {
    val count = selection.days.size
    val whole = selection.withData == count
    val data = stringResource(R.string.nivela_days_with_data, selection.withData, count)
    return when {
        endsToday(picked) -> spanText(selection.days, dates).let { if (whole) it else stringResource(R.string.nivela_event_amount, it, data) }
        whole -> pluralStringResource(R.plurals.nivela_days, count, count)
        else -> data
    }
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
private fun ManyDays(selection: Selection, title: String, period: String, covered: Double, coveredMs: Long, state: DashboardState, width: Dp) {
    val colors = NivelaTheme.colors
    val stats = selection.stats
    val profile = remember(selection) { computeAgp(selection.readings) }
    Card {
        FlowDayTitle(title, stats)
        Text(period, NivelaType.small, colors.muted, Modifier.padding(top = 2.dp))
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

/** Lo elegido en Historial, para enviarlo. */
@Composable
fun ShareSheet(nav: Nav, actions: NivelaActions) = SheetFrame(stringResource(R.string.nivela_share_title), nav) {
    val report = nav.report ?: return@SheetFrame
    val context = LocalContext.current
    val header = listOf(R.string.nivela_csv_date, R.string.nivela_csv_time, R.string.nivela_csv_type, R.string.nivela_csv_value, R.string.nivela_unit, R.string.nivela_event_note).map { stringResource(it) }
    val name = {
        val stamp = SimpleDateFormat("yyyy-MM-dd", Locale.US)
        "nivela-" + listOf(report.days.first(), report.days.last()).map { stamp.format(Date(it.fromMs + NOON)) }.distinct().joinToString("_")
    }
    Column {
        Text(report.title, NivelaType.label, NivelaTheme.colors.ink)
        Text(stringResource(R.string.nivela_share_note), NivelaType.small, NivelaTheme.colors.muted, Modifier.padding(top = 2.dp))
    }
    WideButton(stringResource(R.string.nivela_share_pdf), {
        nav.close()
        val now = System.currentTimeMillis()
        actions.shareFile("${name()}.pdf", "application/pdf") { out -> writeReportPdf(context, report, now, out) }
    })
    WideButton(stringResource(R.string.nivela_share_summary), { nav.close(); actions.shareText(context.reportText(report)) }, primary = false)
    WideButton(stringResource(R.string.nivela_share_csv), {
        nav.close()
        actions.shareFile("${name()}.csv", "text/csv") { out ->
            val csv = reportCsv(
                report.readings, report.events, report.unit, header,
                kinds = { context.getString(it?.label ?: R.string.nivela_csv_glucose) }, unitOf = { it.unitLabel(report.unit) },
            )
            out.write(csv.toByteArray())
        }
    }, primary = false)
}

/** Los últimos 7, 14 o 30 días de un toque. El círculo es pequeño; lo que se toca, no. */
@Composable
private fun PeriodDots(picked: List<Int>, onPeriod: (Int) -> Unit) {
    val colors = NivelaTheme.colors
    Row(Modifier.selectableGroup()) {
        for (count in QUICK_PERIODS) {
            val selected = picked.size == count && endsToday(picked)
            val background by animateColorAsState(if (selected) colors.accent else colors.surfaceSubtle, tween(160), label = "period")
            val spoken = stringResource(R.string.nivela_last_days, count)
            Box(
                Modifier.size(44.dp, 48.dp).clip(CircleShape).selectable(selected, role = Role.RadioButton) { onPeriod(count) }
                    .clearAndSetSemantics { contentDescription = spoken },
                Alignment.Center,
            ) {
                Box(Modifier.size(34.dp).background(background, CircleShape), Alignment.Center) {
                    // Con letra enorme el número no puede salirse del círculo
                    val scale = LocalDensity.current.fontScale
                    Text("$count", NivelaType.axis.copy(fontWeight = FontWeight.SemiBold, fontSize = (13 * minOf(scale, 1.25f) / scale).sp), if (selected) colors.onAccent else colors.ink, maxLines = 1)
                }
            }
        }
    }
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
 * Una barra por día, tan alta como el tiempo en rango; una semana a la vez, hasta 30 días atrás. Tocar un día
 * lo elige; mantener presionado otro arma el rango entre los dos, y sin soltar se puede ajustar.
 */
@Composable
private fun DayStrip(
    days: List<Day>, stats: List<ClinicalStats?>, picked: List<Int>, week: Int, dates: Dates,
    onWeek: (Int) -> Unit, onPick: (Int) -> Unit, onRange: (Int) -> Unit, onPeriod: (Int) -> Unit,
) {
    val colors = NivelaTheme.colors
    val today = stringResource(R.string.nivela_today)
    val noData = stringResource(R.string.nivela_no_data)
    val oldest = (days.size - 1) / WEEK
    // La última página retrocede solo lo justo, para no dejar huecos: los 7 días más antiguos
    val newestAgo = minOf(week * WEEK, days.size - WEEK)
    val shown = (newestAgo + WEEK - 1 downTo newestAgo).toList()
    val rangeTo = stringResource(R.string.nivela_range_to)
    val many = picked.size > 1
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
        Row(Modifier.selectableGroup().rangeGesture(shown, onRange)) {
            for (ago in shown) {
                val selected = ago in picked
                val noon = day(ago).fromMs + NOON
                val whole = stats[days.lastIndex - ago]?.let { zoneShares(it)[GlucoseZone.InRange.ordinal].whole }
                val spoken = "${dates.day(noon)}, ${if (whole == null) noData else stringResource(R.string.nivela_percent_in_range, whole)}"
                // Los extremos del rango van rellenos; lo de en medio, en una banda que los une
                val end = selected && (ago == picked.first() || ago == picked.last())
                val background by animateColorAsState(if (end) colors.accent else if (selected) colors.surfaceSubtle else colors.surfaceSubtle.copy(alpha = 0f), tween(160), label = "day")
                val track = if (end) colors.onAccent.copy(alpha = 0.28f) else if (selected) colors.surface else colors.surfaceSubtle
                val bar by animateColorAsState(if (end) colors.onAccent else colors.zones.inRange, tween(160), label = "bar")
                val height = animateFloatAsState((whole ?: 0) / 100f, tween(380, easing = Motion.EaseInOut), label = "height")
                Column(
                    Modifier.weight(1f)
                        .drawBehind {
                            val half = size.width / 2
                            if (end && many) drawRect(colors.surfaceSubtle, Offset(if (ago == picked.last()) half else 0f, 0f), Size(half, size.height))
                        }
                        .clip(if (selected && !end) RectangleShape else RoundedCornerShape(16.dp)).background(background)
                        .selectable(selected, role = Role.Tab) { onPick(ago) }
                        .padding(vertical = 10.dp)
                        .clearAndSetSemantics { contentDescription = spoken; onLongClick(rangeTo) { onRange(ago); true } },
                    horizontalAlignment = Alignment.CenterHorizontally,
                ) {
                    Box(
                        Modifier.size(12.dp, 60.dp).clip(CircleShape).background(track)
                            .drawBehind { drawRoundRect(bar, Offset(0f, size.height * (1 - height.value)), Size(size.width, size.height * height.value), CornerRadius(size.width / 2)) },
                    )
                    val scale = LocalDensity.current.fontScale
                    val style = NivelaType.axis.copy(fontWeight = FontWeight.SemiBold, fontSize = (13 * minOf(scale, 1.25f) / scale).sp)
                    val ink = if (end) colors.onAccent else colors.ink
                    Text(if (ago == 0) today else dates.weekday(noon), style, ink, Modifier.padding(top = 8.dp), maxLines = 1)
                    // Con varias semanas, «lun» ya no basta para saber qué día es
                    Text(dates.dayOfMonth(noon), style.copy(fontWeight = FontWeight.Normal), if (end) colors.onAccent else colors.muted, maxLines = 1)
                }
            }
        }
        val hint = if (many) stringResource(R.string.nivela_range_clear, picked.size) else stringResource(R.string.nivela_range_hint)
        // Con letra muy grande la frase no cabe al lado de los círculos
        if (LocalDensity.current.fontScale > 1.3f) {
            Text(hint, NivelaType.axis, colors.muted, Modifier.padding(start = 10.dp, top = 10.dp, end = 10.dp))
            PeriodDots(picked, onPeriod)
        } else Row(Modifier.fillMaxWidth().padding(start = 10.dp, top = 6.dp), verticalAlignment = Alignment.CenterVertically) {
            Text(hint, NivelaType.axis, colors.muted, Modifier.weight(1f).padding(end = 8.dp))
            PeriodDots(picked, onPeriod)
        }
    }
}

/**
 * Mantener presionado un día y, sin soltar, deslizar. Desde que empieza el rango los toques se consumen antes
 * de que lleguen a los días y a la página: al soltar no se elige un solo día ni la pantalla se desplaza.
 */
@Composable
private fun Modifier.rangeGesture(shown: List<Int>, onRange: (Int) -> Unit): Modifier {
    val haptic = LocalHapticFeedback.current
    val range by rememberUpdatedState(onRange)
    return pointerInput(shown) {
        fun ago(x: Float) = shown[(x / size.width * shown.size).toInt().coerceIn(shown.indices)]
        awaitEachGesture {
            val down = awaitFirstDown(requireUnconsumed = false)
            val held = awaitLongPressOrCancellation(down.id) ?: return@awaitEachGesture
            var last = ago(held.position.x)
            haptic.performHapticFeedback(HapticFeedbackType.LongPress)
            range(last)
            while (true) {
                val event = awaitPointerEvent(PointerEventPass.Initial)
                val change = event.changes.firstOrNull { it.id == down.id } ?: break
                val now = ago(change.position.x)
                if (now != last) {
                    last = now
                    range(now)
                }
                val up = change.changedToUpIgnoreConsumed()
                event.changes.forEach { it.consume() }
                if (up) break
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
