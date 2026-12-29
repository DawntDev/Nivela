// SPDX-License-Identifier: GPL-3.0-or-later
package dev.dawnt.nivela.ui

import androidx.compose.animation.Crossfade
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.displayCutout
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.statusBars
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.union
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.layout.windowInsetsTopHeight
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import dev.dawnt.nivela.data.GlucoseSnapshot
import dev.dawnt.nivela.domain.GlucoseReading
import dev.dawnt.nivela.domain.GlucoseUnit
import dev.dawnt.nivela.domain.GlucoseZone
import dev.dawnt.nivela.domain.Trend
import dev.dawnt.nivela.domain.between
import dev.dawnt.nivela.domain.computeStats
import dev.dawnt.nivela.domain.coverage
import dev.dawnt.nivela.domain.isStale
import dev.dawnt.nivela.domain.recentDelta
import dev.dawnt.nivela.domain.trendOf
import dev.dawnt.nivela.domain.zoneOf
import tk.glucodata.NivelaBridge.Screen
import tk.glucodata.R

/** Todo lo que pinta la pantalla. Se calcula aquí a partir de las lecturas, el reloj y el periodo. */
class DashboardState(
    val loading: Boolean,
    val engineFailed: Boolean,
    val readings: List<GlucoseReading>,
    val visible: List<GlucoseReading>,
    val unit: GlucoseUnit,
    val sensor: String?,
    val trend: Trend,
    val delta: Double?,
    val nowMs: Long,
    val fromMs: Long,
    val toMs: Long,
    val hours: Int,
) {
    val latest: GlucoseReading? = readings.lastOrNull()
    val stale: Boolean = isStale(latest, nowMs)
    val hero: HeroState = when {
        // Mientras carga no se enseña la cabecera gris de "sin señal"
        loading -> HeroState.Ok
        latest == null -> HeroState.Ok
        stale -> HeroState.Stale
        else -> when (zoneOf(latest.mgdl)) {
            GlucoseZone.VeryLow, GlucoseZone.Low -> HeroState.Low
            GlucoseZone.InRange -> HeroState.Ok
            GlucoseZone.High, GlucoseZone.VeryHigh -> HeroState.High
        }
    }
}

fun dashboardState(snapshot: GlucoseSnapshot?, nowMs: Long, hours: Int): DashboardState {
    val data = snapshot ?: GlucoseSnapshot()
    val to = maxOf(nowMs, data.readings.lastOrNull()?.timeMs ?: 0)
    val from = to - hours * 3_600_000L
    return DashboardState(
        loading = snapshot == null,
        engineFailed = data.engineFailed,
        readings = data.readings,
        visible = data.readings.between(from, to),
        unit = data.unit,
        sensor = data.sensor,
        trend = trendOf(data.mgdlPerMinute),
        delta = recentDelta(data.readings),
        nowMs = nowMs,
        fromMs = from,
        toMs = to,
        hours = hours,
    )
}

@Composable
fun NivelaScreen(
    snapshot: GlucoseSnapshot?,
    nowMs: Long,
    hours: Int,
    dark: Boolean,
    bedside: Boolean,
    alarmRinging: Boolean,
    onHours: (Int) -> Unit,
    onToggleTheme: () -> Unit,
    onBedside: (Boolean) -> Unit,
    onStopAlarm: () -> Unit,
    onOpen: (Screen) -> Unit,
) {
    val state = remember(snapshot, nowMs, hours) { dashboardState(snapshot, nowMs, hours) }
    val scroll = rememberScrollState()
    NivelaTheme(dark) {
        Crossfade(bedside, animationSpec = tween(250), label = "bedside") { night ->
            if (night) Bedside(state, alarmRinging, onStopAlarm, { onBedside(false) })
            else Dashboard(state, dark, scroll, onHours, onToggleTheme, { onBedside(true) }, onOpen)
        }
    }
}

@Composable
private fun Dashboard(
    state: DashboardState,
    dark: Boolean,
    scroll: ScrollState,
    onHours: (Int) -> Unit,
    onToggleTheme: () -> Unit,
    onBedside: () -> Unit,
    onOpen: (Screen) -> Unit,
) {
    val colors = NivelaTheme.colors
    val hero = colors.hero(state.hero)
    val heroBackground = animateColorAsState(hero.background, tween(400), label = "hero")
    val sides = WindowInsets.navigationBars.union(WindowInsets.displayCutout).only(WindowInsetsSides.Horizontal)

    BoxWithConstraints(Modifier.fillMaxSize().background(colors.canvas)) {
        val width = maxWidth
        val short = maxHeight < 480.dp
        val gutter = if (width < 600.dp) 20.dp else 32.dp
        Column(Modifier.verticalScroll(scroll)) {
            Box(Modifier.fillMaxWidth().drawBehind { drawRect(heroBackground.value) }, Alignment.TopCenter) {
                Hero(
                    state, hero, dark, width, short, onHours, onToggleTheme,
                    onSettings = { onOpen(Screen.Settings) },
                    onPair = { onOpen(Screen.Pair) },
                    onClassic = { onOpen(Screen.Classic) },
                    onBedside = onBedside,
                    modifier = Modifier.statusBarsPadding().windowInsetsPadding(sides).widthIn(max = 1152.dp).padding(horizontal = gutter),
                )
            }
            Column(
                Modifier
                    .align(Alignment.CenterHorizontally)
                    .windowInsetsPadding(sides)
                    .widthIn(max = 1152.dp)
                    .padding(horizontal = gutter, vertical = 24.dp)
                    .navigationBarsPadding(),
                verticalArrangement = Arrangement.spacedBy(if (width < 600.dp) 12.dp else 20.dp),
            ) {
                val stats = remember(state.visible) { computeStats(state.visible) }
                val covered = remember(state.visible, state.toMs) { coverage(state.visible, state.fromMs, state.toMs) }
                if (width >= 840.dp) {
                    Row(Modifier.height(IntrinsicSize.Max), horizontalArrangement = Arrangement.spacedBy(20.dp)) {
                        RangeCard(stats, covered, state.hours, state.unit, Modifier.weight(3f).fillMaxHeight())
                        Metrics(stats, state.unit, Modifier.weight(2f).fillMaxHeight(), fill = true)
                    }
                } else {
                    RangeCard(stats, covered, state.hours, state.unit, Modifier.fillMaxWidth())
                    Metrics(stats, state.unit)
                }
                Shortcuts(onOpen, Modifier.fillMaxWidth())
                Text(stringResource(R.string.nivela_footer), NivelaType.small, colors.muted, Modifier.padding(horizontal = 8.dp, vertical = 12.dp))
            }
        }
        // La barra de estado conserva el color de la cabecera al desplazarse, para que la hora se lea
        Spacer(Modifier.fillMaxWidth().windowInsetsTopHeight(WindowInsets.statusBars).drawBehind { drawRect(heroBackground.value) })
    }
}
