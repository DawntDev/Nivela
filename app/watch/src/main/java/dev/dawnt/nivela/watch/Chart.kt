// SPDX-License-Identifier: GPL-3.0-or-later
package dev.dawnt.nivela.watch

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.clipRect
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.drawText
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.delay
import kotlin.math.abs

private val HOURS = listOf(3, 6, 12)

@Composable
fun ChartPage(reading: Reading, nowMs: Long) = Round { face ->
    var hours by rememberSaveable { mutableIntStateOf(3) }
    var picked by remember(reading, hours) { mutableStateOf<Point?>(null) }
    LaunchedEffect(picked) {
        if (picked != null) {
            delay(5_000)
            picked = null
        }
    }
    val stale = reading.stale(nowMs)
    Column(
        Modifier.fillMaxSize().padding(top = face.of(36), bottom = face.of(20)),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        val point = picked
        Words(
            when {
                point != null -> "${formatGlucose(point.mgdl.toDouble(), reading.unit)} ${reading.unit.label}"
                stale -> stringResource(R.string.old_reading)
                reading.trend == Trend.None -> stringResource(R.string.chart)
                reading.trend.angle < 0 -> stringResource(R.string.trend_up)
                reading.trend.angle > 0 -> stringResource(R.string.trend_down)
                else -> stringResource(R.string.trend_flat)
            },
            Type.title, Palette.ink, Modifier.widthIn(max = face.of(250)),
        )
        val ahead = reading.next.lastOrNull()?.takeIf { !stale && nowMs - reading.atMs <= 10 * 60_000 }
        Words(
            when {
                point != null -> clockText(reading.atMs + point.minute * 60_000L)
                ahead != null -> stringResource(R.string.predicted, formatGlucose(ahead.mgdl.toDouble(), reading.unit), ahead.minute)
                else -> ageText(reading.atMs, nowMs)
            },
            Type.body, Palette.muted, Modifier.widthIn(max = face.of(330)),
        )
        Curve(reading, hours, nowMs, picked, { picked = it }, face, Modifier.fillMaxWidth().weight(1f).padding(top = face.of(10), bottom = face.of(8)))
        // 48 dp de alto para el dedo, aunque la pastilla se vea más baja
        val label = stringResource(R.string.change_hours, hours)
        Box(
            Modifier.clip(CircleShape).clickable { hours = HOURS[(HOURS.indexOf(hours) + 1) % HOURS.size] }
                .heightIn(min = 48.dp).widthIn(min = 64.dp).semantics { contentDescription = label },
            contentAlignment = Alignment.Center,
        ) {
            Box(Modifier.clip(CircleShape).background(Palette.subtle).padding(horizontal = face.of(36), vertical = face.of(12))) {
                Words(stringResource(R.string.hours, hours), Type.label, Palette.ink)
            }
        }
    }
}

/** La curva del teléfono: toma el color de la zona por la que pasa y se corta donde faltan lecturas. */
@Composable
private fun Curve(reading: Reading, hours: Int, nowMs: Long, picked: Point?, onPick: (Point) -> Unit, face: Face, modifier: Modifier) {
    val measurer = rememberTextMeasurer()
    val context = LocalContext.current
    val density = LocalDensity.current
    val reveal = remember { Animatable(0f) }
    LaunchedEffect(Unit) { reveal.animateTo(1f, tween(900, easing = Motion.EaseInOut)) }

    val lateBy = ((nowMs - reading.atMs) / 60_000).toInt().coerceAtLeast(0)
    val next = if (lateBy <= 10) reading.next else emptyList()
    val from = lateBy - hours * 60
    val to = maxOf(lateBy, next.lastOrNull()?.minute ?: 0)
    val seen = reading.curve.filter { it.minute >= from }
    val left = with(density) { face.of(84).toPx() }
    val inset = with(density) { face.of(54).toPx() }
    val spoken = stringResource(R.string.chart_a11y, hours)
    Spacer(
        modifier.semantics { contentDescription = spoken }
            .pointerInput(seen, from, to) {
                detectTapGestures { at ->
                    val minute = from + (at.x - left) / (size.width - inset - left) * (to - from)
                    seen.minByOrNull { abs(it.minute - minute) }?.let(onPick)
                }
            }
            .drawWithCache {
                val right = size.width - inset
                val low = measurer.measure(formatGlucose(reading.low.toDouble(), reading.unit), Type.axis)
                val high = measurer.measure(formatGlucose(reading.high.toDouble(), reading.unit), Type.axis)
                val start = measurer.measure(context.clock(reading.atMs + from * 60_000L, short = true), Type.axis)
                val end = measurer.measure(context.getString(R.string.now), Type.axis)
                val top = 6.dp.toPx()
                val bottom = size.height - start.size.height - 6.dp.toPx()
                val floor = minOf(reading.low - 16, ((seen + next).minOfOrNull { it.mgdl } ?: 400) - 8)
                val ceiling = maxOf(reading.high + 24, ((seen + next).maxOfOrNull { it.mgdl } ?: 0) + 12)
                fun x(minute: Int) = left + (minute - from) / (to - from).toFloat() * (right - left)
                fun y(mgdl: Int) = bottom - (mgdl.coerceIn(floor, ceiling) - floor) / (ceiling - floor).toFloat() * (bottom - top)
                val highY = y(reading.high)
                val lowY = y(reading.low)

                val line = Path()
                var run = mutableListOf<Point>()
                fun flush() {
                    if (run.isNotEmpty()) line.smooth(run.map { Offset(x(it.minute), y(it.mgdl)) })
                    run = mutableListOf()
                }
                for (p in seen) {
                    if (run.isNotEmpty() && p.minute - run.last().minute > GAP_MINUTES) flush()
                    run += p
                }
                flush()
                val dots = Path().apply { if (next.size > 1) smooth(next.map { Offset(x(it.minute), y(it.mgdl)) }) }

                fun stop(mgdl: Int) = (y(mgdl) / bottom).coerceIn(0f, 1f)
                val brush = Brush.verticalGradient(
                    stop(250) to Palette.zone(Zone.VeryHigh), stop(reading.high) to Palette.zone(Zone.High), stop(reading.high) to Palette.ink,
                    stop(reading.low) to Palette.ink, stop(reading.low) to Palette.zone(Zone.Low),
                    startY = 0f, endY = bottom,
                )
                val dashed = PathEffect.dashPathEffect(floatArrayOf(2.dp.toPx(), 5.dp.toPx()))
                val stroke = Stroke(3.5.dp.toPx(), cap = StrokeCap.Round, join = StrokeJoin.Round)
                val dotted = Stroke(3.dp.toPx(), cap = StrokeCap.Round, pathEffect = PathEffect.dashPathEffect(floatArrayOf(0.5f, 6.dp.toPx())))
                onDrawBehind {
                    drawRect(Palette.ink, Offset(left, highY), Size(right - left, lowY - highY), 0.07f)
                    for ((edge, label) in listOf(highY to high, lowY to low)) {
                        drawLine(Palette.ink, Offset(left, edge), Offset(right, edge), 1.dp.toPx(), pathEffect = dashed, alpha = 0.55f)
                        drawText(label, Palette.muted, Offset(left - 6.dp.toPx() - label.size.width, edge - label.size.height / 2f))
                    }
                    val feet = size.height - start.size.height
                    drawText(start, Palette.muted, Offset(left, feet))
                    drawText(end, Palette.muted, Offset((x(lateBy) - end.size.width / 2f).coerceAtMost(right - end.size.width), feet))
                    clipRect(right = left + (right - left + 8.dp.toPx()) * reveal.value) {
                        drawPath(dots, brush, style = dotted)
                        drawPath(line, brush, style = stroke)
                    }
                    if (reveal.value > 0.9f) drawCircle(Palette.ink, 5.5.dp.toPx(), Offset(x(0), y(reading.curve.last().mgdl)))
                    picked?.let {
                        drawLine(Palette.ink, Offset(x(it.minute), top), Offset(x(it.minute), bottom), 1.5.dp.toPx())
                        drawCircle(Palette.ink, 6.dp.toPx(), Offset(x(it.minute), y(it.mgdl)))
                    }
                }
            },
    )
}

/** Cúbica monótona: suaviza sin inventar picos ni valles que no están en los datos. */
private fun Path.smooth(points: List<Offset>) {
    moveTo(points[0].x, points[0].y)
    if (points.size == 1) return lineTo(points[0].x + 0.01f, points[0].y)
    val steps = points.zipWithNext { a, b -> (b.y - a.y) / maxOf(0.001f, b.x - a.x) }
    val slopes = points.indices.map { i ->
        when {
            i == 0 -> steps.first()
            i == points.lastIndex -> steps.last()
            steps[i - 1] * steps[i] <= 0f -> 0f
            else -> 2 * steps[i - 1] * steps[i] / (steps[i - 1] + steps[i])
        }
    }
    for (i in 1..points.lastIndex) {
        val (a, b) = points[i - 1] to points[i]
        val h = (b.x - a.x) / 3
        cubicTo(a.x + h, a.y + slopes[i - 1] * h, b.x - h, b.y - slopes[i] * h, b.x, b.y)
    }
}
