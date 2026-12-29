// SPDX-License-Identifier: GPL-3.0-or-later
package dev.dawnt.nivela.ui

import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.background
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.ColorFilter
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.em
import dev.dawnt.nivela.domain.GlucoseReading
import dev.dawnt.nivela.domain.Trend
import dev.dawnt.nivela.domain.chartRange
import dev.dawnt.nivela.domain.formatGlucose
import dev.dawnt.nivela.domain.nearestIndex
import dev.dawnt.nivela.domain.zoneOf
import tk.glucodata.R
import kotlin.math.roundToInt

val PERIODS = listOf(3, 6, 12, 24)

/** Cabecera: la lectura, su estado y la gráfica. */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun Hero(
    state: DashboardState,
    colors: HeroColors,
    dark: Boolean,
    width: Dp,
    short: Boolean,
    onHours: (Int) -> Unit,
    onToggleTheme: () -> Unit,
    onSettings: () -> Unit,
    onPair: () -> Unit,
    onClassic: () -> Unit,
    onBedside: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val compact = width < 600.dp
    Column(modifier) {
        Row(Modifier.fillMaxWidth().padding(top = 12.dp), verticalAlignment = Alignment.CenterVertically) {
            Image(
                painterResource(R.drawable.nivela_logo),
                stringResource(R.string.nivela_name),
                Modifier.height(if (compact) 32.dp else 44.dp),
                colorFilter = ColorFilter.tint(colors.ink),
            )
            Spacer(Modifier.weight(1f))
            RoundButton(
                if (dark) R.drawable.nivela_ic_sun else R.drawable.nivela_ic_moon,
                stringResource(if (dark) R.string.nivela_theme_light else R.string.nivela_theme_dark),
                colors.ink, onToggleTheme,
            )
            RoundButton(R.drawable.nivela_ic_sliders, stringResource(R.string.nivela_settings), colors.ink, onSettings)
        }
        Spacer(Modifier.height(if (short) 20.dp else if (compact) 36.dp else 56.dp))
        FlowRow(
            Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(40.dp),
            verticalArrangement = Arrangement.spacedBy(20.dp),
            itemVerticalAlignment = Alignment.Bottom,
        ) {
            state.latest?.let { Reading(it, state, colors, width) }
            Status(state, colors, onPair, onClassic, onBedside)
        }
        Spacer(Modifier.height(if (compact) 28.dp else 40.dp))
        ChartSection(state, colors, compact, short, onHours)
        Spacer(Modifier.height(24.dp))
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun Reading(latest: GlucoseReading, state: DashboardState, colors: HeroColors, width: Dp) {
    // Crece con la letra del sistema, pero nunca más de lo que cabe en la pantalla
    val density = LocalDensity.current
    val base = (64.dp + width * 0.14f).coerceIn(112.dp, 224.dp)
    val size = with(density) { minOf(base * fontScale, width * 0.36f).toSp() }
    val text = stringResource(R.string.nivela_reading_a11y, formatGlucose(latest.mgdl, state.unit), state.unit.label)
    FlowRow(
        Modifier.semantics(mergeDescendants = true) { contentDescription = text },
        horizontalArrangement = Arrangement.spacedBy(14.dp),
        itemVerticalAlignment = Alignment.Bottom,
    ) {
        Count(
            latest.mgdl, state.unit, NivelaType.display.copy(fontSize = size, lineHeight = 0.86.em), colors.ink,
            Modifier.graphicsLayer { alpha = if (state.stale) 0.6f else 1f },
        )
        Column(Modifier.padding(bottom = 6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            if (!state.stale && state.trend != Trend.None) TrendArrow(state.trend, colors, if (width < 600.dp) 44.dp else 64.dp)
            Text(state.unit.label, NivelaType.label, colors.ink, Modifier.clearAndSetSemantics { })
        }
    }
}

/** Gira como una aguja con resorte; en los cambios rápidos la segunda flecha sale de la primera. */
@Composable
fun TrendArrow(trend: Trend, colors: HeroColors, size: Dp, modifier: Modifier = Modifier) {
    val angle = animateFloatAsState(trend.angle, Motion.Turn, label = "trend")
    val second = animateFloatAsState(if (trend.double) 1f else 0f, Motion.Turn, label = "second")
    val step = size * 0.8f
    Box(modifier.width(if (trend.double) size + step else size)) {
        Icon(R.drawable.nivela_ic_arrow, colors.ink, Modifier.graphicsLayer { rotationZ = angle.value }, size)
        Icon(
            R.drawable.nivela_ic_arrow, colors.ink,
            Modifier.offset { IntOffset((step.toPx() * second.value).roundToInt(), 0) }.graphicsLayer {
                rotationZ = angle.value
                alpha = second.value.coerceIn(0f, 1f)
            },
            size,
        )
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun Status(
    state: DashboardState,
    colors: HeroColors,
    onPair: () -> Unit,
    onClassic: () -> Unit,
    onBedside: () -> Unit,
) {
    val latest = state.latest
    val headline = when {
        state.loading -> stringResource(R.string.nivela_loading)
        latest == null -> stringResource(R.string.nivela_waiting)
        state.stale -> stringResource(R.string.nivela_stale)
        else -> stateText(zoneOf(latest.mgdl), state.trend)
    }
    Column(Modifier.widthIn(max = 460.dp)) {
        AnimatedContent(
            headline,
            transitionSpec = {
                (fadeIn(tween(180)) + slideInVertically(tween(180, easing = Motion.EaseOut)) { it / 6 }) togetherWith fadeOut(tween(90))
            },
            label = "headline",
        ) {
            // TalkBack anuncia el cambio de estado, no cada lectura ni cada minuto que pasa
            Text(it, NivelaType.headline, colors.ink, Modifier.semantics { heading(); liveRegion = LiveRegionMode.Polite })
        }
        when {
            state.loading -> Unit
            state.engineFailed -> Text(stringResource(R.string.nivela_engine_failed), NivelaType.body, colors.soft, Modifier.padding(top = 8.dp))
            latest == null -> Text(stringResource(R.string.nivela_waiting_help), NivelaType.body, colors.soft, Modifier.padding(top = 8.dp))
            else -> {
                val age = ageText(latest.timeMs, state.nowMs)
                Text(
                    if (state.stale) age.sentence() else stringResource(R.string.nivela_delta_age, deltaText(state.delta, state.unit), age),
                    NivelaType.body, colors.soft, Modifier.padding(top = 8.dp),
                )
                SensorLine(state.sensor, !state.stale, colors)
            }
        }
        if (!state.loading) {
            FlowRow(
                Modifier.padding(top = 16.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                when {
                    state.engineFailed -> PillButton(stringResource(R.string.nivela_classic), R.drawable.nivela_ic_curve, colors.tint, colors.ink, onClassic)
                    latest == null -> PillButton(stringResource(R.string.nivela_pair), R.drawable.nivela_ic_scan, colors.tint, colors.ink, onPair)
                    else -> PillButton(stringResource(R.string.nivela_bedside), R.drawable.nivela_ic_moon_star, colors.tint, colors.ink, onBedside)
                }
            }
        }
    }
}

/** Punto rojo que respira mientras llegan lecturas; apagado y quieto si dejaron de llegar. */
@Composable
private fun SensorLine(sensor: String?, live: Boolean, colors: HeroColors) {
    val name = sensor ?: stringResource(if (live) R.string.nivela_live else R.string.nivela_no_signal)
    val spoken = stringResource(if (live) R.string.nivela_live_a11y else R.string.nivela_stale_a11y, name)
    Row(
        Modifier.padding(top = 6.dp).clearAndSetSemantics { contentDescription = spoken },
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (live) LiveDot(colors) else Box(Modifier.size(9.dp).background(colors.dot.copy(alpha = 0.45f), CircleShape))
        Spacer(Modifier.width(8.dp))
        Text(name, NivelaType.small, colors.soft)
    }
}

@Composable
private fun LiveDot(colors: HeroColors) {
    val blink = rememberInfiniteTransition("live")
        .animateFloat(1f, 0.22f, infiniteRepeatable(tween(800, easing = Motion.EaseInOut), RepeatMode.Reverse), "blink")
    Box(Modifier.size(9.dp).graphicsLayer { alpha = blink.value }.background(colors.live, CircleShape))
}

@Composable
private fun ChartSection(state: DashboardState, colors: HeroColors, compact: Boolean, short: Boolean, onHours: (Int) -> Unit) {
    var picked by remember { mutableStateOf<GlucoseReading?>(null) }
    val visible = state.visible
    // Al avanzar la ventana o cambiar de periodo, lo señalado puede quedar fuera
    val selected = picked?.takeIf { p -> visible.isNotEmpty() && p.timeMs >= visible.first().timeMs }
        ?.let { visible[nearestIndex(visible, it.timeMs)] }
    val clock = rememberClock()
    val range = remember(visible) { chartRange(visible) }
    val view = ChartView(state.fromMs, state.toMs, range.start, range.endInclusive)
    val fmt = { v: Double -> formatGlucose(v, state.unit) }

    Periods(state.hours, colors, onHours, Modifier.then(if (compact) Modifier.fillMaxWidth() else Modifier.width(360.dp)))
    Readout(selected, state, colors, clock) { picked = null }
    GlucoseChart(
        readings = state.readings,
        visible = visible,
        view = view,
        unit = state.unit,
        colors = colors,
        clock = clock,
        selected = selected,
        description = if (visible.isEmpty()) stringResource(R.string.nivela_chart_empty) else stringResource(
            R.string.nivela_chart_a11y, state.hours, fmt(visible.minOf { it.mgdl }), fmt(visible.maxOf { it.mgdl }),
            fmt(visible.last().mgdl), state.unit.label,
        ),
        selectedDescription = selected?.let {
            stringResource(R.string.nivela_point_title, "${fmt(it.mgdl)} ${state.unit.label}", clock.time(it.timeMs))
        },
        onSelect = { picked = it },
        height = if (short) 220.dp else if (compact) 270.dp else 340.dp,
        compact = compact,
    )
}

/** La marca se desliza de un periodo a otro. */
@Composable
private fun Periods(hours: Int, colors: HeroColors, onHours: (Int) -> Unit, modifier: Modifier = Modifier) {
    val position = animateFloatAsState(PERIODS.indexOf(hours).toFloat(), Motion.Settle, label = "period")
    val label = stringResource(R.string.nivela_period)
    Row(
        modifier
            .clip(CircleShape)
            .background(colors.tint)
            .padding(4.dp)
            .drawBehind {
                val slot = size.width / PERIODS.size
                drawRoundRect(colors.ink, Offset(slot * position.value, 0f), Size(slot, size.height), CornerRadius(size.height / 2))
            }
            .selectableGroup()
            .semantics { contentDescription = label },
    ) {
        for (h in PERIODS) {
            val color by animateColorAsState(if (h == hours) colors.background else colors.ink, tween(160), label = "period text")
            Box(
                Modifier
                    .weight(1f)
                    .heightIn(min = 48.dp)
                    .clip(CircleShape)
                    .selectable(h == hours, role = Role.RadioButton) { onHours(h) },
                contentAlignment = Alignment.Center,
            ) { Text(stringResource(R.string.nivela_hours, h), NivelaType.smallStrong.copy(textAlign = TextAlign.Center), color) }
        }
    }
}

/** Lo que dice la lectura señalada. Reserva su alto siempre, para que la gráfica no salte bajo el dedo. */
@Composable
private fun Readout(selected: GlucoseReading?, state: DashboardState, colors: HeroColors, clock: Clock, onClear: () -> Unit) {
    val minHeight = with(LocalDensity.current) { 72.dp * fontScale }
    Row(
        Modifier.fillMaxWidth().padding(top = 16.dp).heightIn(min = minHeight),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        val latest = state.latest
        if (selected == null || latest == null) {
            val text = when {
                state.loading || latest == null -> ""
                state.visible.isEmpty() -> stringResource(R.string.nivela_chart_empty)
                else -> stringResource(R.string.nivela_chart_hint)
            }
            Text(text, NivelaType.small, colors.soft)
            return@Row
        }
        Text(
            formatGlucose(selected.mgdl, state.unit),
            NivelaType.display.copy(fontSize = NivelaType.headline.fontSize * 1.3f, letterSpacing = (-0.02).em),
            colors.ink,
        )
        Spacer(Modifier.width(16.dp))
        Column(Modifier.weight(1f)) {
            Text(
                stringResource(R.string.nivela_point_title, stringResource(zoneOf(selected.mgdl).label), clock.time(selected.timeMs)),
                NivelaType.label, colors.ink,
            )
            val change = latest.mgdl - selected.mgdl
            val detail = if (selected == latest) stringResource(R.string.nivela_is_latest) else stringResource(
                R.string.nivela_point_detail,
                ageText(selected.timeMs, state.nowMs).sentence(),
                if (change.roundToInt() == 0) stringResource(R.string.nivela_since_same)
                else stringResource(R.string.nivela_since, deltaText(change, state.unit)),
            )
            Text(detail, NivelaType.small, colors.soft)
        }
        RoundButton(R.drawable.nivela_ic_close, stringResource(R.string.nivela_clear), colors.ink, onClear)
    }
}
