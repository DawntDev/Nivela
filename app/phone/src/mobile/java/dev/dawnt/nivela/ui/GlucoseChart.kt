// SPDX-License-Identifier: GPL-3.0-or-later
package dev.dawnt.nivela.ui

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.tween
import androidx.compose.foundation.focusable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.awaitHorizontalTouchSlopOrCancellation
import androidx.compose.foundation.gestures.horizontalDrag
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.CacheDrawScope
import androidx.compose.ui.draw.DrawResult
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.ColorFilter
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.clipRect
import androidx.compose.ui.graphics.drawscope.translate
import androidx.compose.ui.graphics.painter.Painter
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.input.pointer.PointerInputScope
import androidx.compose.ui.input.pointer.changedToUp
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.ProgressBarRangeInfo
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.progressBarRangeInfo
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.setProgress
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.TextMeasurer
import androidx.compose.ui.text.drawText
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.unit.toSize
import dev.dawnt.nivela.domain.DiaryEvent
import dev.dawnt.nivela.domain.EventKind
import dev.dawnt.nivela.domain.ForecastPoint
import dev.dawnt.nivela.domain.GlucoseReading
import dev.dawnt.nivela.domain.GlucoseUnit
import dev.dawnt.nivela.domain.Standard
import dev.dawnt.nivela.domain.TargetRange
import dev.dawnt.nivela.domain.chartRuns
import dev.dawnt.nivela.domain.formatGlucose
import dev.dawnt.nivela.domain.hourTicks
import dev.dawnt.nivela.domain.monotoneSlopes
import dev.dawnt.nivela.domain.nearestIndex
import kotlin.math.abs
import kotlin.math.roundToInt

/** Lo que abarca la gráfica: tiempo en horizontal, mg/dL en vertical. */
data class ChartView(val fromMs: Long, val toMs: Long, val low: Double, val high: Double)

private fun between(a: ChartView, b: ChartView, t: Float) = ChartView(
    a.fromMs + ((b.fromMs - a.fromMs) * t.toDouble()).toLong(),
    a.toMs + ((b.toMs - a.toMs) * t.toDouble()).toLong(),
    a.low + (b.low - a.low) * t,
    a.high + (b.high - a.high) * t,
)

/** Lleva la vista de un periodo a otro. Si se cambia a medio camino, sigue desde donde va. */
private class ViewTween(initial: ChartView) {
    private var start by mutableStateOf(initial)
    private var end by mutableStateOf(initial)
    private val progress = Animatable(1f)

    val current: ChartView
        get() = progress.value.let { if (it >= 1f) end else between(start, end, it) }

    suspend fun moveTo(target: ChartView) {
        val span = (target.toMs - target.fromMs).toDouble()
        val clockAdvance = abs(target.fromMs - end.fromMs) + abs(target.toMs - end.toMs) < span * 0.02 &&
            abs(target.low - end.low) + abs(target.high - end.high) < 1
        start = if (clockAdvance && progress.value >= 1f) target else current
        end = target
        if (start == end) {
            progress.snapTo(1f)
        } else {
            progress.snapTo(0f)
            progress.animateTo(1f, tween(380, easing = Motion.EaseInOut))
        }
    }
}

/** Medidas de la zona de dibujo, en píxeles. */
private data class Plot(val left: Float, val right: Float, val top: Float, val bottom: Float) {
    fun x(timeMs: Long, view: ChartView) =
        left + ((timeMs - view.fromMs).toDouble() / (view.toMs - view.fromMs)).toFloat() * (right - left)

    fun y(mgdl: Double, view: ChartView) =
        top + (1 - (mgdl - view.low) / (view.high - view.low)).toFloat() * (bottom - top)

    fun time(x: Float, view: ChartView) =
        view.fromMs + (((x - left) / (right - left)).toDouble() * (view.toMs - view.fromMs)).toLong()
}

/**
 * Curva de glucosa. Arrastrar en horizontal o tocar señala una lectura; en vertical, la página se
 * desplaza. El trazado y el cursor se dibujan en capas aparte: mover el dedo no reconstruye la curva.
 *
 * @param readings todo el historial cargado, para que la curva entre por el borde izquierdo
 * @param pickable lo que se puede señalar: las lecturas del periodo y, tras la última, la línea punteada
 * @param events lo registrado, con su icono al pie; al tocarlo, [onEvent] recibe su id
 * @param forecast lo que viene: punteado y con su margen, para que no se confunda con lo medido
 */
@Composable
fun GlucoseChart(
    readings: List<GlucoseReading>,
    pickable: List<GlucoseReading>,
    view: ChartView,
    unit: GlucoseUnit,
    colors: HeroColors,
    times: ChartTimes,
    selected: GlucoseReading?,
    description: String,
    selectedDescription: String?,
    onSelect: (GlucoseReading?) -> Unit,
    height: Dp,
    compact: Boolean,
    modifier: Modifier = Modifier,
    range: TargetRange = TargetRange.Standard,
    events: List<DiaryEvent> = emptyList(),
    onEvent: (String) -> Unit = {},
    forecast: List<ForecastPoint> = emptyList(),
) {
    val density = LocalDensity.current
    val measurer = rememberTextMeasurer()
    val haptics = LocalHapticFeedback.current
    val tween = remember { ViewTween(view) }
    LaunchedEffect(view) { tween.moveTo(view) }

    val cache = remember(readings, view.toMs - view.fromMs) { RunsCache(readings, view.toMs - view.fromMs) }

    // La curva se dibuja una sola vez de izquierda a derecha, al llegar los primeros datos
    val reveal = remember { Animatable(0f) }
    val hasData = readings.isNotEmpty()
    LaunchedEffect(hasData) { if (hasData) reveal.animateTo(1f, tween(900, easing = Motion.EaseInOut)) }

    // Una onda por lectura nueva: dice que sigue llegando sin moverse todo el tiempo
    val ping = remember { Animatable(1f) }
    val lastTime = readings.lastOrNull()?.timeMs
    LaunchedEffect(lastTime) {
        if (lastTime == null) return@LaunchedEffect
        ping.snapTo(0f)
        ping.animateTo(1f, tween(900, delayMillis = if (reveal.value < 1f) 800 else 0, easing = Motion.EaseOut))
    }

    val axisWidth = remember(measurer, density) { measurer.measure("180", NivelaType.axis).size.width }
    val marks = remember(events, view) { events.filter { it.timeMs in view.fromMs..view.toMs } }
    val icons = EventKind.entries.associateWith { painterResource(it.icon) }
    val lane = if (marks.isEmpty()) 0.dp else MarkSize + 4.dp
    val plotOf = remember(density, axisWidth, compact, lane) {
        { size: Size ->
            with(density) {
                Plot(
                    left = axisWidth + 12.dp.toPx(),
                    right = size.width - (if (compact) 14 else 18).dp.toPx(),
                    top = 14.dp.toPx() + 20.sp.toPx(),
                    bottom = size.height - 12.dp.toPx() - 16.sp.toPx() - lane.toPx(),
                )
            }
        }
    }

    val currentPickable by rememberUpdatedState(pickable)
    val currentSelected by rememberUpdatedState(selected)
    val currentOnSelect by rememberUpdatedState(onSelect)
    val currentMarks by rememberUpdatedState(marks)
    val currentOnEvent by rememberUpdatedState(onEvent)
    fun selectAt(index: Int) {
        currentPickable.getOrNull(index.coerceIn(0, maxOf(0, currentPickable.lastIndex)))?.let {
            if (it != currentSelected) currentOnSelect(it)
        }
    }

    val index = (selected ?: readings.lastOrNull())?.let { nearestIndex(pickable, it.timeMs) } ?: pickable.lastIndex
    val interactive = if (pickable.isEmpty()) Modifier else Modifier
        .pointerInput(plotOf) {
            fun select(x: Float) = selectAt(nearestIndex(currentPickable, plotOf(size.toSize()).time(x, tween.current)))
            pickByDrag({ haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove) }, onPick = ::select, onTap = { at ->
                // De la franja de los iconos hasta abajo: el dedo es más grande que ellos
                val plot = plotOf(size.toSize())
                val mark = if (at.y < plot.bottom) null else touchedMark(markPlaces(currentMarks, plot, tween.current, MarkSize.toPx()), at.x, 24.dp.toPx())
                if (mark != null) currentOnEvent(currentMarks[mark].id)
                mark != null
            })
        }
        .onKeyEvent { event ->
            if (event.type != KeyEventType.KeyDown) return@onKeyEvent false
            when (event.key) {
                Key.DirectionLeft -> selectAt(index - 1)
                Key.DirectionRight -> selectAt(index + 1)
                Key.MoveHome -> selectAt(0)
                Key.MoveEnd -> selectAt(pickable.lastIndex)
                Key.Escape -> if (selected == null) return@onKeyEvent false else onSelect(null)
                else -> return@onKeyEvent false
            }
            true
        }
        .focusable()

    Box(
        modifier
            .fillMaxWidth()
            .height(height)
            .then(interactive)
            .semantics {
                contentDescription = description
                if (pickable.size > 1) {
                    selectedDescription?.let { stateDescription = it }
                    progressBarRangeInfo = ProgressBarRangeInfo(index.toFloat(), 0f..pickable.lastIndex.toFloat())
                    setProgress { selectAt(it.roundToInt()); true }
                }
            },
    ) {
        Spacer(
            Modifier.fillMaxSize().drawWithCache {
                val runs = cache.at(size.width / density.density)
                val plot = plotOf(size)
                drawCurve(runs, plot, tween.current, unit, colors, times, measurer, compact, range, marks, icons, forecast) { reveal.value }
            },
        )
        Spacer(
            Modifier.fillMaxSize().drawBehind {
                val plot = plotOf(size)
                val now = tween.current
                readings.lastOrNull()?.takeIf { it.timeMs in now.fromMs..now.toMs }?.let {
                    val radius = (if (compact) 9 else 12).dp.toPx()
                    val center = Offset(plot.x(it.timeMs, now), plot.y(it.mgdl, now))
                    val shown = ((reveal.value - 0.85f) / 0.15f).coerceIn(0f, 1f)
                    val wave = ping.value
                    if (wave > 0f && wave < 1f) drawCircle(colors.dot, radius * (1 + 2 * wave), center, 0.6f * (1 - wave))
                    if (shown > 0f) drawCircle(colors.dot, radius * (0.9f + 0.1f * shown), center, shown)
                }
                selected?.takeIf { it.timeMs in now.fromMs..now.toMs }?.let {
                    drawCursor(it, it.timeMs > readings.last().timeMs, plot, now, unit, colors, times, measurer)
                }
            },
        )
    }
}

/** Tocar o arrastrar en horizontal señala un punto de una gráfica; en vertical, la página se desplaza. */
internal suspend fun PointerInputScope.pickByDrag(
    onGrab: () -> Unit,
    /** Cierto si el toque era para otra cosa. */
    onTap: (Offset) -> Boolean = { false },
    onPick: (x: Float) -> Unit,
) = awaitEachGesture {
    val down = awaitFirstDown()
    val drag = awaitHorizontalTouchSlopOrCancellation(down.id) { change, _ -> change.consume() }
    if (drag != null) {
        onGrab()
        onPick(drag.position.x)
        horizontalDrag(drag.id) {
            onPick(it.position.x)
            it.consume()
        }
    } else {
        // Sin arrastre: si el dedo se levantó, fue un toque; si no, la página se está desplazando
        currentEvent.changes.firstOrNull { it.id == down.id && it.changedToUp() }?.let {
            if (!onTap(it.position)) onPick(it.position.x)
            it.consume()
        }
    }
}

private val MarkSize = 16.dp

/** Dónde va cada icono para que no se tapen: la comida y su insulina suelen ser del mismo minuto. [marks] va en orden. */
private fun markPlaces(marks: List<DiaryEvent>, plot: Plot, view: ChartView, size: Float): List<Float> =
    spread(marks.map { plot.x(it.timeMs, view) }, size + 1, plot.left + size / 2, plot.right - size / 2)

/** Separa [at], que va en orden, al menos [step]; si no caben, se montan un poco. */
internal fun spread(at: List<Float>, step: Float, from: Float, to: Float): List<Float> {
    if (at.size < 2) return at.map { it.coerceIn(from, to) }
    val gap = minOf(step, (to - from) / (at.size - 1))
    val places = at.toMutableList()
    places[0] = maxOf(places[0], from)
    for (i in 1..places.lastIndex) places[i] = maxOf(places[i], places[i - 1] + gap)
    places[places.lastIndex] = minOf(places.last(), to)
    for (i in places.lastIndex - 1 downTo 0) places[i] = minOf(places[i], places[i + 1] - gap)
    return places
}

private fun touchedMark(places: List<Float>, x: Float, reach: Float): Int? =
    places.indices.minByOrNull { abs(places[it] - x) }?.takeIf { abs(places[it] - x) <= reach }

/** El resumen de la curva para el último ancho: al animar la vista no se recorre un mes en cada cuadro. */
private class RunsCache(private val readings: List<GlucoseReading>, private val spanMs: Long) {
    private var width = 0f
    private var runs = emptyList<List<GlucoseReading>>()
    fun at(widthDp: Float): List<List<GlucoseReading>> {
        if (widthDp != width) {
            width = widthDp
            runs = chartRuns(readings, spanMs, widthDp)
        }
        return runs
    }
}

/** La parte de un tramo que se ve, con un punto de más a cada lado para que la curva entre por el borde. */
private fun List<GlucoseReading>.seen(view: ChartView): List<GlucoseReading> {
    val from = indexOfFirst { it.timeMs >= view.fromMs }
    val to = indexOfLast { it.timeMs <= view.toMs }
    return if (from < 0 || to < 0) emptyList() else subList((from - 1).coerceAtLeast(0), (to + 2).coerceAtMost(size))
}

/** Ejes y curva. Los objetos se crean al cambiar los datos, el tamaño o la vista, no en cada cuadro. */
private fun CacheDrawScope.drawCurve(
    runs: List<List<GlucoseReading>>,
    plot: Plot,
    view: ChartView,
    unit: GlucoseUnit,
    colors: HeroColors,
    times: ChartTimes,
    measurer: TextMeasurer,
    compact: Boolean,
    range: TargetRange,
    marks: List<DiaryEvent>,
    icons: Map<EventKind, Painter>,
    forecast: List<ForecastPoint>,
    reveal: () -> Float,
): DrawResult {
    val low = range.low.toDouble()
    val high = range.high.toDouble()
    val highY = plot.y(high, view)
    val lowY = plot.y(low, view)

    val values = mutableListOf(low, high)
    val minGap = 20.sp.toPx() * (view.high - view.low) / (plot.bottom - plot.top)
    val extra = if (unit == GlucoseUnit.MmolL) doubleArrayOf(54.0, 126.0, 216.0, 252.0, 288.0, 324.0, 360.0)
    else doubleArrayOf(50.0, 125.0, 220.0, 260.0, 300.0, 350.0, 400.0)
    for (v in extra) if (v > view.low && v < view.high && values.all { abs(it - v) >= minGap }) values += v
    val valueLabels = values.map {
        val limit = it == low || it == high
        measurer.measure(formatGlucose(it, unit), NivelaType.axis.copy(fontWeight = if (limit) FontWeight.Bold else FontWeight.Normal))
    }
    val slot = measurer.measure(times.axis(view.toMs), NivelaType.axis).size.width + 20.dp.toPx()
    // Con varios días, una marca por medianoche
    val ticks = hourTicks(view.fromMs, view.toMs, minOf(if (times.days) 4f else 8f, (plot.right - plot.left) / slot))
    val timeLabels = ticks.map { measurer.measure(times.axis(it), NivelaType.axis, maxLines = 1) }

    val curve = Path()
    val above = Path()
    val below = Path()
    for (whole in runs) {
        val run = whole.seen(view).ifEmpty { continue }
        val xs = FloatArray(run.size) { plot.x(run[it].timeMs, view) }
        val ys = FloatArray(run.size) { plot.y(run[it].mgdl, view) }
        curve.addSmooth(xs, ys)
        // Relleno solo donde la curva sale del rango: se ve cuánto y por cuánto tiempo
        for ((area, edge) in listOf(above to highY, below to lowY)) {
            area.addSmooth(xs, ys)
            area.lineTo(xs.last(), edge)
            area.lineTo(xs.first(), edge)
            area.close()
        }
    }

    val ahead = Path()
    val margin = Path()
    if (forecast.size > 1) {
        val xs = FloatArray(forecast.size) { plot.x(forecast[it].timeMs, view) }
        val line = forecast.count { it.line }
        ahead.addSmooth(xs.copyOf(line), FloatArray(line) { plot.y(forecast[it].mgdl, view) })
        margin.addBand(xs, FloatArray(forecast.size) { plot.y(forecast[it].high, view) }, FloatArray(forecast.size) { plot.y(forecast[it].low, view) })
    }
    val dots = Stroke((if (compact) 3.5f else 4.5f).dp.toPx(), cap = StrokeCap.Round, pathEffect = PathEffect.dashPathEffect(floatArrayOf(0.5f, 8.dp.toPx()), 8.dp.toPx()))

    // La curva toma el color de la zona por la que pasa, con un solo degradado fijado a la escala
    val end = plot.bottom + 8.dp.toPx()
    fun stop(mgdl: Double) = (plot.y(mgdl, view) / end).coerceIn(0f, 1f)
    val brush = Brush.verticalGradient(
        stop(Standard.VERY_HIGH) to colors.veryHigh,
        stop(high) to colors.high,
        stop(high) to colors.line,
        stop(low) to colors.line,
        stop(low) to colors.low,
        startY = 0f,
        endY = end,
    )
    val stroke = Stroke((if (compact) 5 else 7).dp.toPx(), cap = StrokeCap.Round, join = StrokeJoin.Round)
    val dotted = PathEffect.dashPathEffect(floatArrayOf(2.dp.toPx(), 6.dp.toPx()))
    val overhang = 4.dp.toPx()

    val icon = MarkSize.toPx()
    val places = markPlaces(marks, plot, view, icon)

    return onDrawBehind {
        marks.forEachIndexed { i, mark ->
            translate(places[i] - icon / 2, plot.bottom + 4.dp.toPx()) {
                with(icons.getValue(mark.kind)) { draw(Size(icon, icon), colorFilter = ColorFilter.tint(colors.ink)) }
            }
        }
        drawRect(colors.ink, Offset(plot.left, highY), Size(plot.right - plot.left, lowY - highY), 0.07f)
        values.forEachIndexed { i, v ->
            val y = plot.y(v, view)
            val limit = v == low || v == high
            drawLine(
                colors.ink, Offset(plot.left, y), Offset(plot.right, y),
                strokeWidth = (if (limit) 1.5f else 1f).dp.toPx(), cap = StrokeCap.Round,
                pathEffect = if (limit) dotted else null, alpha = if (limit) 0.55f else 0.16f,
            )
            val label = valueLabels[i]
            drawText(label, if (limit) colors.ink else colors.soft, Offset(plot.left - 9.dp.toPx() - label.size.width, y - label.size.height / 2f))
        }
        ticks.forEachIndexed { i, t ->
            val label = timeLabels[i]
            val x = plot.x(t, view) - label.size.width / 2f
            if (x >= plot.left - 8.dp.toPx() && x + label.size.width <= size.width) {
                drawText(label, colors.soft, Offset(x, size.height - label.size.height))
            }
        }
        val shown = plot.left + (plot.right - plot.left + overhang) * reveal()
        clipRect(plot.left - overhang, 0f, shown, end) {
            clipRect(bottom = highY.coerceAtLeast(0f)) { drawPath(above, brush, 0.2f) }
            clipRect(top = lowY) { drawPath(below, brush, 0.2f) }
            drawPath(margin, colors.ink, 0.14f)
            drawPath(ahead, brush, style = dots)
            drawPath(curve, brush, style = stroke)
        }
    }
}

internal fun Path.addSmooth(xs: FloatArray, ys: FloatArray) {
    val slopes = monotoneSlopes(xs, ys)
    moveTo(xs[0], ys[0])
    if (xs.size == 1) lineTo(xs[0] + 0.01f, ys[0])
    for (i in 1 until xs.size) {
        val h = (xs[i] - xs[i - 1]) / 3
        cubicTo(xs[i - 1] + h, ys[i - 1] + slopes[i - 1] * h, xs[i] - h, ys[i] - slopes[i] * h, xs[i], ys[i])
    }
}

private fun DrawScope.drawCursor(
    reading: GlucoseReading,
    /** Es una estimación: línea punteada y círculo hueco, como lo que señala. */
    ahead: Boolean,
    plot: Plot,
    view: ChartView,
    unit: GlucoseUnit,
    colors: HeroColors,
    times: ChartTimes,
    measurer: TextMeasurer,
) {
    val x = plot.x(reading.timeMs, view)
    val y = plot.y(reading.mgdl, view)
    val label = measurer.measure("${if (ahead) "≈ " else ""}${formatGlucose(reading.mgdl, unit)}  ${times.moment(reading.timeMs)}", NivelaType.axis.copy(fontWeight = FontWeight.Bold))
    val width = label.size.width + 24.dp.toPx()
    val height = label.size.height + 10.dp.toPx()
    val left = (x - width / 2).coerceIn(0f, maxOf(0f, size.width - width))
    val dots = if (ahead) PathEffect.dashPathEffect(floatArrayOf(1.dp.toPx(), 6.dp.toPx())) else null
    drawLine(colors.ink, Offset(x, height), Offset(x, plot.bottom), (if (ahead) 2f else 1.5f).dp.toPx(), StrokeCap.Round, dots)
    drawCircle(colors.background, 12.dp.toPx(), Offset(x, y))
    drawCircle(colors.ink, 9.dp.toPx(), Offset(x, y))
    if (ahead) drawCircle(colors.background, 5.5.dp.toPx(), Offset(x, y))
    drawRoundRect(colors.ink, Offset(left, 0f), Size(width, height), CornerRadius(height / 2))
    drawText(label, colors.background, Offset(left + 12.dp.toPx(), 5.dp.toPx()))
}
