// SPDX-License-Identifier: GPL-3.0-or-later
package dev.dawnt.nivela.ui

import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.State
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
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ColorFilter
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.platform.LocalContext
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
import dev.dawnt.nivela.alarm.changeText
import dev.dawnt.nivela.domain.ActiveDoses
import dev.dawnt.nivela.domain.DiaryEvent
import dev.dawnt.nivela.domain.ForecastPoint
import dev.dawnt.nivela.domain.GlucoseReading
import dev.dawnt.nivela.domain.Trend
import dev.dawnt.nivela.domain.activeDoses
import dev.dawnt.nivela.domain.between
import dev.dawnt.nivela.domain.chartRange
import dev.dawnt.nivela.domain.formatGlucose
import dev.dawnt.nivela.domain.freshForecast
import dev.dawnt.nivela.domain.nearestIndex
import dev.dawnt.nivela.domain.zoneOf
import kotlin.math.roundToInt
import tk.glucodata.NivelaBridge.Screen
import tk.glucodata.R

/** Horas a la vista; la última son tres días. */
val PERIODS = listOf(1, 3, 6, 12, 24, 72)

/** En ventanas más largas, media hora no se distinguiría del borde. */
private const val FORECAST_HOURS = 12

/** Cabecera: la lectura, su estado y la gráfica. Recibe el [State] para que solo ella se recomponga mientras cambia de color. */
@Composable
fun Hero(ui: NivelaUi, state: DashboardState, hero: State<HeroColors>, width: Dp, short: Boolean, nav: Nav, actions: NivelaActions, modifier: Modifier = Modifier) {
    val colors = hero.value
    val compact = width < 600.dp
    val latest = state.latest
    Column(modifier) {
        Row(Modifier.fillMaxWidth().padding(top = 12.dp), verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f).padding(end = 8.dp), Arrangement.spacedBy(6.dp)) {
                if (latest != null) LiveLine(state, latest, colors) else Brand(colors)
                if (state.fromHome) SourceBadge(state.fromNode, colors)
            }
            if (short) {
                RoundButton(R.drawable.nivela_ic_plus, stringResource(R.string.nivela_log), colors.ink, { nav.log() }, background = colors.tint)
                Spacer(Modifier.width(8.dp))
            }
            RoundButton(R.drawable.nivela_ic_moon_star, stringResource(R.string.nivela_bedside), colors.ink, { nav.bedside = true }, background = colors.tint)
            Spacer(Modifier.width(8.dp))
            SettingsButton(nav, colors.ink, colors.tint)
        }
        val periods = @Composable { size: Modifier ->
            Periods(state.hours, colors, { hours -> nav.hours = hours; actions.update { it.copy(chartHours = hours) } }, size)
        }
        // Lo que trae el motor cubre un día; para tres hace falta el historial
        val readings = if (state.hours > 24) remember(ui.history, ui.snapshot) { ui.allReadings() } else state.readings
        val forecast = remember(state.readings, state.nowMs, state.hours, ui.settings.forecast, ui.personalForecast) {
            // Lo que viene nunca ocupa más que lo ya medido
            if (ui.settings.forecast && state.hours <= FORECAST_HOURS) freshForecast(state.readings, state.nowMs, ui.personalForecast).let { points ->
                points.filter { it.timeMs - points.first().timeMs <= state.hours * 3_600_000L }
            } else emptyList()
        }
        val chart = @Composable { height: Dp, size: Modifier ->
            ChartPanel(readings, state.fromMs, state.toMs, state, ui.events, colors, height, compact || short, size, forecast = forecast, onEvent = nav::openEvent)
        }
        val active = remember(ui.events, state.nowMs / 60_000) { activeDoses(ui.events, state.nowMs) }
        when {
            latest == null -> Waiting(state, colors, nav, actions, Modifier.padding(top = 28.dp, bottom = 8.dp))
            // Teléfono acostado: la curva va al lado, para verla sin desplazarse
            short && !compact -> Row(Modifier.padding(top = 4.dp), Arrangement.spacedBy(24.dp), Alignment.CenterVertically) {
                Column(Modifier.weight(0.42f)) {
                    Reading(latest, state, colors, (width - 64.dp) * 0.42f, Modifier)
                    if (active != null) Doses(active, colors, Modifier.padding(top = 10.dp))
                    periods(Modifier.fillMaxWidth().padding(top = 14.dp))
                }
                chart(210.dp, Modifier.weight(0.58f))
            }
            else -> {
                Reading(latest, state, colors, width, Modifier.padding(top = 6.dp))
                if (active != null) Doses(active, colors, Modifier.padding(top = 10.dp))
                Spacer(Modifier.height(12.dp))
                periods(if (compact) Modifier.fillMaxWidth() else Modifier.width(360.dp))
                chart(if (compact) 232.dp else 340.dp, Modifier)
            }
        }
        Spacer(Modifier.height(20.dp))
    }
}

@Composable
private fun Brand(colors: HeroColors) {
    Image(painterResource(R.drawable.nivela_logo), stringResource(R.string.nivela_name), Modifier.height(32.dp), colorFilter = ColorFilter.tint(colors.ink))
}

/** Punto rojo que respira mientras llegan lecturas; apagado y quieto en cuanto una se atrasa. */
@Composable
private fun LiveLine(state: DashboardState, latest: GlucoseReading, colors: HeroColors) {
    val text = stringResource(
        if (state.stale) R.string.nivela_no_data_since else if (state.late) R.string.nivela_last_reading else R.string.nivela_live_since,
        ageText(latest.timeMs, state.nowMs),
    )
    Row(verticalAlignment = Alignment.CenterVertically) {
        if (state.late) Box(Modifier.size(9.dp).background(colors.dot.copy(alpha = 0.45f), CircleShape)) else LiveDot(colors)
        Spacer(Modifier.width(8.dp))
        Text(text, NivelaType.smallStrong, colors.ink)
    }
}

/** Las lecturas vienen del servidor de casa o de un nodo, no de un sensor conectado a este teléfono. */
@Composable
private fun SourceBadge(node: Boolean, colors: HeroColors, modifier: Modifier = Modifier) {
    Row(modifier.background(colors.tint, CircleShape).padding(start = 10.dp, end = 13.dp, top = 5.dp, bottom = 5.dp), verticalAlignment = Alignment.CenterVertically) {
        Icon(if (node) R.drawable.nivela_ic_server else R.drawable.nivela_ic_home, colors.ink, size = 17.dp)
        Spacer(Modifier.width(6.dp))
        Text(stringResource(if (node) R.string.nivela_from_node else R.string.nivela_from_home), NivelaType.smallStrong, colors.ink)
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun Reading(latest: GlucoseReading, state: DashboardState, colors: HeroColors, width: Dp, modifier: Modifier) {
    val density = LocalDensity.current
    val value = formatGlucose(latest.mgdl, state.unit)
    // Crece con la letra del sistema, pero deja siempre sitio para el estado a su derecha
    val room = (width - 170.dp).coerceIn(120.dp, 380.dp) / (value.length.coerceAtLeast(3) * 0.65f)
    val size = with(density) { minOf(128.dp * fontScale, room).toSp() }
    val spoken = stringResource(R.string.nivela_reading_a11y, value, state.unit.label)
    FlowRow(
        modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp),
        itemVerticalAlignment = Alignment.CenterVertically,
    ) {
        Count(
            latest.mgdl, state.unit, NivelaType.display.copy(fontSize = size, lineHeight = 0.9.em), colors.ink,
            Modifier.semantics { contentDescription = spoken }.graphicsLayer { alpha = if (state.stale) 0.6f else 1f },
        )
        Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
            if (!state.stale && state.trend != Trend.None) {
                Box(Modifier.background(colors.tint, CircleShape).padding(10.dp)) { TrendArrow(state.trend, colors.ink, 32.dp) }
            }
            // TalkBack anuncia el cambio de estado, no cada lectura ni cada minuto que pasa
            val zone = zoneOf(latest.mgdl, state.range)
            val zoneName = stringResource(zone.label)
            val spokenState = if (state.stale) stringResource(R.string.nivela_stale) else stateText(zone, state.trend)
            Text(
                if (state.stale) stringResource(R.string.nivela_last_reading_label) else zoneName, NivelaType.label, colors.ink,
                Modifier.semantics { contentDescription = spokenState; liveRegion = LiveRegionMode.Polite },
            )
            Text(LocalContext.current.changeText(state.delta.takeUnless { state.stale }, state.unit), NivelaType.small, colors.soft)
        }
    }
}

/** Insulina y carbohidratos registrados que todavía hacen efecto. Solo se enseña si queda algo. */
@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun Doses(active: ActiveDoses, colors: HeroColors, modifier: Modifier = Modifier) {
    val chips = listOfNotNull(
        plain(active.insulin).takeIf { active.insulin > 0 }?.let { stringResource(R.string.nivela_active_insulin, it) to stringResource(R.string.nivela_active_insulin_a11y, it) },
        "${active.carbs.roundToInt()}".takeIf { active.carbs > 0 }?.let { stringResource(R.string.nivela_active_carbs, it) to stringResource(R.string.nivela_active_carbs_a11y, it) },
    )
    FlowRow(modifier, Arrangement.spacedBy(8.dp), Arrangement.spacedBy(6.dp)) {
        for ((text, spoken) in chips) Text(
            text, NivelaType.smallStrong, colors.ink,
            Modifier.background(colors.tint, CircleShape).padding(horizontal = 13.dp, vertical = 5.dp).clearAndSetSemantics { contentDescription = spoken },
        )
    }
}

@Composable
private fun Waiting(state: DashboardState, colors: HeroColors, nav: Nav, actions: NivelaActions, modifier: Modifier) {
    Column(modifier.widthIn(max = 460.dp)) {
        Text(
            stringResource(if (state.loading) R.string.nivela_loading else R.string.nivela_waiting), NivelaType.headline, colors.ink,
            Modifier.semantics { heading(); liveRegion = LiveRegionMode.Polite },
        )
        if (state.loading) return@Column
        Text(stringResource(if (state.engineFailed) R.string.nivela_engine_failed else R.string.nivela_waiting_help), NivelaType.body, colors.soft, Modifier.padding(top = 8.dp, bottom = 16.dp))
        if (state.engineFailed) PillButton(stringResource(R.string.nivela_classic), R.drawable.nivela_ic_curve, colors.ink, colors.background, { actions.open(Screen.Classic) })
        else PillButton(stringResource(R.string.nivela_pair), R.drawable.nivela_ic_sensor, colors.ink, colors.background, { nav.show(Sheet.Pair) })
        Spacer(Modifier.height(10.dp))
        PillButton(stringResource(R.string.nivela_server_connect), R.drawable.nivela_ic_home, colors.tint, colors.ink, { nav.show(Sheet.Server) })
    }
}

/** Gira como una aguja con resorte; en los cambios rápidos la segunda flecha sale de la primera. */
@Composable
fun TrendArrow(trend: Trend, ink: Color, size: Dp, modifier: Modifier = Modifier) {
    val angle = animateFloatAsState(trend.angle, Motion.Turn, label = "trend")
    val second = animateFloatAsState(if (trend.double) 1f else 0f, Motion.Turn, label = "second")
    val step = size * 0.8f
    Box(modifier.width(if (trend.double) size + step else size)) {
        Icon(R.drawable.nivela_ic_arrow, ink, Modifier.graphicsLayer { rotationZ = angle.value }, size)
        Icon(
            R.drawable.nivela_ic_arrow, ink,
            Modifier.offset { IntOffset((step.toPx() * second.value).roundToInt(), 0) }.graphicsLayer {
                rotationZ = angle.value
                alpha = second.value.coerceIn(0f, 1f)
            },
            size,
        )
    }
}

@Composable
private fun LiveDot(colors: HeroColors) {
    val blink = rememberInfiniteTransition("live")
        .animateFloat(1f, 0.22f, infiniteRepeatable(tween(800, easing = Motion.EaseInOut), RepeatMode.Reverse), "blink")
    Box(Modifier.size(9.dp).graphicsLayer { alpha = blink.value }.background(colors.live, CircleShape))
}

/** La marca se desliza de un periodo a otro. */
@Composable
private fun Periods(hours: Int, colors: HeroColors, onHours: (Int) -> Unit, modifier: Modifier = Modifier) {
    val position = animateFloatAsState(PERIODS.indexOf(hours).toFloat(), Motion.Settle, label = "period")
    val label = stringResource(R.string.nivela_period)
    // Seis en una fila: con letra muy grande crecen solo lo que cabe
    val scale = LocalDensity.current.fontScale
    val style = NivelaType.smallStrong.copy(textAlign = TextAlign.Center, fontSize = NivelaType.smallStrong.fontSize * (minOf(scale, 1.15f) / scale))
    Row(
        modifier
            .clip(RoundedCornerShape(16.dp))
            .background(colors.tint)
            .padding(4.dp)
            .drawBehind {
                val slot = size.width / PERIODS.size
                drawRoundRect(colors.ink, Offset(slot * position.value, 0f), Size(slot, size.height), CornerRadius(12.dp.toPx()))
            }
            .selectableGroup()
            .semantics { contentDescription = label },
    ) {
        for (h in PERIODS) {
            // Se anima la selección y no el color: así no se retrasa cuando cambia el de la cabecera
            val chosen by animateFloatAsState(if (h == hours) 1f else 0f, tween(160), label = "period text")
            val color = lerp(colors.ink, colors.background, chosen)
            Box(
                Modifier
                    .weight(1f)
                    .heightIn(min = 48.dp)
                    .clip(CircleShape)
                    .selectable(h == hours, role = Role.RadioButton) { onHours(h) },
                contentAlignment = Alignment.Center,
            ) { Text(if (h > 24) stringResource(R.string.nivela_days_short, h / 24) else stringResource(R.string.nivela_hours, h), style, color, maxLines = 1) }
        }
    }
}

/** Más que el día más largo del año, de 25 horas. */
private const val MANY_DAYS_MS = 30 * 3_600_000L

/** Gráfica con lo que dice la lectura señalada debajo. La usan la cabecera y cada día del historial. */
@Composable
fun ChartPanel(
    readings: List<GlucoseReading>,
    fromMs: Long,
    toMs: Long,
    state: DashboardState,
    events: List<DiaryEvent>,
    colors: HeroColors,
    height: Dp,
    compact: Boolean,
    modifier: Modifier = Modifier,
    /** Nombre del día; null en la gráfica de las últimas horas. */
    day: String? = null,
    forecast: List<ForecastPoint> = emptyList(),
    /** Al tocar el icono de un registro. */
    onEvent: (String) -> Unit = {},
) {
    var picked by remember(day) { mutableStateOf<GlucoseReading?>(null) }
    val visible = remember(readings, fromMs, toMs) { readings.between(fromMs, toMs) }
    val pickable = remember(visible, forecast) { visible + forecast.filter { it.line }.drop(1).map { GlucoseReading(it.timeMs, it.mgdl) } }
    // Al avanzar la ventana o cambiar de periodo, lo señalado puede quedar fuera
    val selected = picked?.takeIf { p -> visible.isNotEmpty() && p.timeMs >= visible.first().timeMs }
        ?.let { pickable[nearestIndex(pickable, it.timeMs)] }
    val guess = selected?.let { s -> forecast.firstOrNull { it.line && it.timeMs == s.timeMs && it.timeMs > visible.last().timeMs } }
    val clock = rememberClock()
    val dates = rememberDates()
    val times = remember(clock, dates, toMs - fromMs > MANY_DAYS_MS) { ChartTimes(clock, dates, toMs - fromMs > MANY_DAYS_MS) }
    val range = remember(visible, state.range, forecast) {
        val scale = chartRange(visible, state.range)
        minOf(scale.start, (forecast.minOfOrNull { it.low } ?: scale.start) - 4)..maxOf(scale.endInclusive, (forecast.maxOfOrNull { it.high } ?: 0.0) + 4)
    }
    val fmt = { v: Double -> formatGlucose(v, state.unit) }
    val line = forecast.lastOrNull { it.line }
    val ahead = line?.let { "${fmt(it.mgdl)} ${state.unit.label}" }
    val minutes = if (line == null) 0 else ((line.timeMs - forecast.first().timeMs) / 60_000).toInt()
    val guessText = guess?.let {
        stringResource(R.string.nivela_forecast_point, ((it.timeMs - forecast.first().timeMs) / 60_000).toInt(), "${fmt(it.mgdl)} ${state.unit.label}", fmt(it.low), fmt(it.high))
    }
    Column(modifier) {
        GlucoseChart(
            readings = readings,
            pickable = pickable,
            view = ChartView(fromMs, maxOf(toMs, forecast.lastOrNull()?.timeMs ?: toMs), range.start, range.endInclusive),
            unit = state.unit,
            colors = colors,
            times = times,
            selected = selected,
            description = when {
                visible.isEmpty() -> stringResource(R.string.nivela_chart_empty)
                day != null -> stringResource(R.string.nivela_chart_day_a11y, day, fmt(visible.minOf { it.mgdl }), fmt(visible.maxOf { it.mgdl }), state.unit.label)
                else -> stringResource(
                    R.string.nivela_chart_a11y, state.hours, fmt(visible.minOf { it.mgdl }), fmt(visible.maxOf { it.mgdl }),
                    fmt(visible.last().mgdl), state.unit.label,
                ) + if (ahead == null) "" else ". " + stringResource(R.string.nivela_predicted, ahead, minutes)
            },
            selectedDescription = guessText ?: selected?.let {
                stringResource(R.string.nivela_point_title, "${fmt(it.mgdl)} ${state.unit.label}", times.moment(it.timeMs))
            },
            onSelect = { picked = it },
            height = height,
            compact = compact,
            range = state.range,
            events = events,
            onEvent = onEvent,
            forecast = forecast,
        )
        // Dice qué es lo punteado; con lector de pantalla ya va en la descripción de la gráfica
        if (ahead != null) Text(stringResource(R.string.nivela_forecast_legend, ahead, minutes), NivelaType.small, colors.soft, Modifier.padding(top = 4.dp).clearAndSetSemantics { })
        // Reserva su alto siempre, para que la página no salte bajo el dedo
        Box(Modifier.fillMaxWidth().heightIn(min = 26.dp), Alignment.CenterStart) {
            if (selected == null) {
                Text(stringResource(if (visible.isEmpty()) R.string.nivela_chart_empty else R.string.nivela_chart_hint), NivelaType.small, colors.soft)
            } else if (guessText != null) {
                Text(guessText, NivelaType.smallStrong, colors.ink)
            } else {
                val zone = stringResource(zoneOf(selected.mgdl, state.range).label).lowercase()
                Text("${times.moment(selected.timeMs)}, ${fmt(selected.mgdl)} ${state.unit.label}, $zone", NivelaType.smallStrong, colors.ink)
            }
        }
    }
}
