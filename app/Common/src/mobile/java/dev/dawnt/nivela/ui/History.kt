// SPDX-License-Identifier: GPL-3.0-or-later
package dev.dawnt.nivela.ui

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
import androidx.compose.foundation.layout.height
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
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.dawnt.nivela.alarm.title
import dev.dawnt.nivela.domain.ClinicalStats
import dev.dawnt.nivela.domain.Day
import dev.dawnt.nivela.domain.GlucoseZone
import dev.dawnt.nivela.domain.between
import dev.dawnt.nivela.domain.computeStats
import dev.dawnt.nivela.domain.coverage
import dev.dawnt.nivela.domain.recentDays
import dev.dawnt.nivela.domain.zoneShares
import kotlin.math.roundToInt
import kotlinx.coroutines.flow.map
import tk.glucodata.NivelaBridge.Screen
import tk.glucodata.R

private const val DAYS = 7

@Composable
fun History(ui: NivelaUi, state: DashboardState, nav: Nav, actions: NivelaActions) {
    val colors = NivelaTheme.colors
    val dates = rememberDates()
    // Cuántos días atrás, para que a medianoche lo elegido no salte de «hoy» a un día vacío
    var back by rememberSaveable { mutableIntStateOf(0) }
    val readings = remember(ui.history, ui.snapshot) { ui.allReadings() }
    val days = remember(state.nowMs / 60_000) { recentDays(state.nowMs, DAYS) }
    Page(stringResource(R.string.nivela_tab_history), nav) { width ->
        if (ui.snapshot == null || (ui.history == null && readings.isEmpty())) {
            Text(stringResource(R.string.nivela_loading), NivelaType.body, colors.muted)
            return@Page
        }
        val byDay = remember(readings, days) { days.map { readings.between(it.fromMs, it.toMs - 1) } }
        val stats = remember(byDay, state.range) { byDay.map { computeStats(it, state.range) } }
        DayStrip(days, stats, back, dates) { back = it }

        val i = DAYS - 1 - back
        val day = days[i]
        val name = dates.day(day.fromMs + 12 * 3_600_000L)
        val events = remember(ui.events, day) { ui.events.filter { it.timeMs in day.fromMs until day.toMs } }
        Card {
            FlowDayTitle(if (back == 0) stringResource(R.string.nivela_today_date, name) else name, stats[i])
            ChartPanel(
                readings, day.fromMs, day.toMs, state, events, colors.card,
                height = if (width < 600.dp) 220.dp else 280.dp, compact = true, modifier = Modifier.padding(top = 4.dp), day = name,
            )
            if (stats[i] != null) {
                RangeBar(zoneShares(stats[i]), Modifier.padding(top = 10.dp))
                ZoneList(stats[i]!!, Modifier.padding(top = 10.dp))
                val covered = coverage(byDay[i], day.fromMs, minOf(day.toMs, maxOf(state.nowMs, day.fromMs + 1)))
                if (covered < 0.7) Text(
                    stringResource(R.string.nivela_coverage, (covered * 100).roundToInt()), NivelaType.small, colors.muted, Modifier.padding(top = 8.dp),
                )
            }
        }
        if (stats[i] != null) Metrics(stats[i], state.unit)
        if (events.isNotEmpty()) EventsCard(events.asReversed(), state.unit)
        else Text(stringResource(R.string.nivela_no_events), NivelaType.small, colors.muted, Modifier.padding(horizontal = 4.dp))
        if (state.engineFailed) WideButton(stringResource(R.string.nivela_classic), { actions.open(Screen.Classic) }, primary = false)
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

/** Una barra por día, tan alta como el tiempo en rango. */
@Composable
private fun DayStrip(days: List<Day>, stats: List<ClinicalStats?>, back: Int, dates: Dates, onPick: (Int) -> Unit) {
    val colors = NivelaTheme.colors
    val today = stringResource(R.string.nivela_today)
    val noData = stringResource(R.string.nivela_no_data)
    Card(padding = PaddingValues(8.dp)) {
        Row(Modifier.selectableGroup()) {
            days.forEachIndexed { i, day ->
                val ago = days.lastIndex - i
                val selected = ago == back
                val noon = day.fromMs + 12 * 3_600_000L
                val whole = stats[i]?.let { zoneShares(it)[GlucoseZone.InRange.ordinal].whole }
                val spoken = "${dates.day(noon)}, ${if (whole == null) noData else stringResource(R.string.nivela_percent_in_range, whole)}"
                val background by animateColorAsState(if (selected) colors.accent else colors.surface, tween(160), label = "day")
                val bar by animateColorAsState(if (selected) colors.onAccent else colors.zones.inRange, tween(160), label = "bar")
                val height = animateFloatAsState((whole ?: 0) / 100f, tween(380, easing = Motion.EaseInOut), label = "height")
                Column(
                    Modifier.weight(1f).clip(RoundedCornerShape(16.dp)).background(background)
                        .selectable(selected, role = Role.Tab) { onPick(ago) }
                        .padding(vertical = 10.dp)
                        .clearAndSetSemantics { contentDescription = spoken },
                    horizontalAlignment = Alignment.CenterHorizontally,
                ) {
                    Box(
                        Modifier.size(12.dp, 60.dp).clip(CircleShape).background(if (selected) colors.onAccent.copy(alpha = 0.28f) else colors.surfaceSubtle)
                            .drawBehind { drawRoundRect(bar, Offset(0f, size.height * (1 - height.value)), Size(size.width, size.height * height.value), CornerRadius(size.width / 2)) },
                    )
                    val scale = LocalDensity.current.fontScale
                    Text(
                        if (ago == 0) today else dates.weekday(noon),
                        NivelaType.axis.copy(fontWeight = FontWeight.SemiBold, fontSize = (13 * minOf(scale, 1.25f) / scale).sp), if (selected) colors.onAccent else colors.ink,
                        Modifier.padding(top = 8.dp), maxLines = 1,
                    )
                }
            }
        }
    }
}
