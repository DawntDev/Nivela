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
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import dev.dawnt.nivela.alarm.Notifications
import dev.dawnt.nivela.data.Problem
import dev.dawnt.nivela.data.Settings
import dev.dawnt.nivela.domain.DiaryEvent
import dev.dawnt.nivela.domain.EventKind
import dev.dawnt.nivela.domain.GlucoseUnit
import dev.dawnt.nivela.domain.between
import dev.dawnt.nivela.domain.computeStats
import dev.dawnt.nivela.domain.coverage
import kotlinx.coroutines.flow.map
import tk.glucodata.R

private const val DAY_MS = 24 * 3_600_000L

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
                if (readings.isNotEmpty()) {
                    val range = state.range
                    val from = state.toMs - DAY_MS
                    val day = remember(readings, from, range) { readings.between(from, state.toMs) }
                    val stats = remember(day, range) { computeStats(day, range) }
                    val covered = remember(day, from) { coverage(day, from, state.toMs) }
                    val long = remember(readings, range) { computeStats(readings, range) }
                    val days = ((state.toMs - readings.first().timeMs + DAY_MS - 1) / DAY_MS).toInt().coerceIn(1, 14)
                    SummaryCard(stats, covered, long, days)
                }
                val recent = remember(ui.events, state.nowMs) { ui.events.filter { it.timeMs > state.nowMs - DAY_MS }.asReversed() }
                if (recent.isNotEmpty()) EventsCard(recent, state.unit)
            }
        }
        // La barra de estado conserva el color de la cabecera al desplazarse, para que la hora se lea
        Spacer(Modifier.fillMaxWidth().windowInsetsTopHeight(WindowInsets.statusBars).drawBehind { drawRect(heroBackground.value) })
        val log = stringResource(R.string.nivela_log)
        // Con el teléfono acostado taparía la curva: allí el botón está en la cabecera
        if (!short) Pressable(
            { nav.show(Sheet.Log) }, colors.accent, colors.ink,
            Modifier.align(Alignment.BottomEnd).windowInsetsPadding(sideInsets()).padding(gutter, 16.dp)
                .shadow(8.dp, RoundedCornerShape(20.dp)).border(2.dp, colors.surface, RoundedCornerShape(20.dp)).size(60.dp).semantics { contentDescription = log },
            RoundedCornerShape(20.dp),
        ) { Icon(R.drawable.nivela_ic_plus, colors.onAccent, size = 30.dp) }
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

@Composable
fun EventsCard(events: List<DiaryEvent>, unit: GlucoseUnit, modifier: Modifier = Modifier) {
    val colors = NivelaTheme.colors
    val context = LocalContext.current
    val clock = rememberClock()
    RowsCard(
        *events.map<DiaryEvent, @Composable () -> Unit> { event ->
            {
                Row(Modifier.fillMaxWidth().padding(vertical = 12.dp).semantics(mergeDescendants = true) { }, verticalAlignment = Alignment.CenterVertically) {
                    val color = when (event.kind) {
                        EventKind.Carbs -> colors.carbs
                        EventKind.Insulin -> colors.accent
                        EventKind.Exercise -> colors.zones.inRange
                        else -> colors.muted
                    }
                    Box(Modifier.size(12.dp).background(color, CircleShape))
                    Column(Modifier.padding(start = 14.dp)) {
                        Text(context.eventText(event, unit), NivelaType.label, colors.ink)
                        Text(clock.time(event.timeMs), NivelaType.small, colors.muted)
                    }
                }
            }
        }.toTypedArray(),
        modifier = modifier,
    )
}
