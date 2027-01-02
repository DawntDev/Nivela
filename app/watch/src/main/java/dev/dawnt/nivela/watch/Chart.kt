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
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.wrapContentHeight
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
import androidx.compose.ui.graphics.ColorFilter
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.clipRect
import androidx.compose.ui.graphics.drawscope.translate
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.drawText
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlin.math.abs

private val HOURS = listOf(3, 6, 12, 24)

@Composable
fun ChartPage(reading: Reading, logged: List<Logged>, nowMs: Long) = Round { face ->
    var hours by rememberSaveable { mutableIntStateOf(3) }
    var picked by remember(reading, hours) { mutableStateOf<Point?>(null) }
    var event by remember(hours) { mutableStateOf<Logged?>(null) }
    // Quitarlo pide dos toques: el primero puede ser sin querer
    var sure by remember(event) { mutableStateOf(false) }
    val context = LocalContext.current
    LaunchedEffect(picked, event, sure) {
        if (picked != null || event != null) {
            delay(5_000)
            picked = null
            event = null
        }
    }
    val stale = reading.stale(nowMs)
    val line = with(LocalDensity.current) { (Type.body.fontSize * Type.body.lineHeight.value).toDp() }
    Column(
        Modifier.fillMaxSize().padding(top = face.of(36), bottom = face.of(20)),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        val point = picked
        val mark = event
        Words(
            when {
                mark != null -> mark.amount?.let { "${plain(it)} ${mark.kind.short}" } ?: stringResource(mark.kind.title)
                point != null -> "${formatGlucose(point.mgdl.toDouble(), reading.unit)} ${reading.unit.label}"
                stale -> stringResource(R.string.old_reading)
                reading.trend == Trend.None -> stringResource(R.string.chart)
                reading.trend.angle < 0 -> stringResource(R.string.trend_up)
                reading.trend.angle > 0 -> stringResource(R.string.trend_down)
                else -> stringResource(R.string.trend_flat)
            },
            Type.title, mark?.kind?.color ?: Palette.ink, Modifier.widthIn(max = face.of(250)),
        )
        val ahead = reading.next.lastOrNull()?.takeIf { !stale && nowMs - reading.atMs <= 10 * 60_000 }
        Words(
            when {
                mark != null -> clockText(mark.atMs) + ", " + mark.title()
                point != null -> clockText(reading.atMs + point.minute * 60_000L)
                ahead != null -> stringResource(R.string.predicted, formatGlucose(ahead.mgdl.toDouble(), reading.unit), ahead.minute)
                else -> ageText(reading.atMs, nowMs)
            },
            // Un nombre largo encoge la letra: el alto no cambia, para que la gráfica no salte
            Type.body, Palette.muted, Modifier.widthIn(max = face.of(330)).height(line).wrapContentHeight(),
        )
        Curve(reading, logged, hours, nowMs, picked, event, { point, mark -> picked = point; event = mark }, face, Modifier.fillMaxWidth().weight(1f).padding(top = face.of(10), bottom = face.of(8)))
        // 48 dp de alto para el dedo, aunque la pastilla se vea más baja
        val label = when {
            mark == null -> stringResource(R.string.change_hours, hours)
            sure -> stringResource(R.string.remove_sure)
            else -> stringResource(R.string.remove)
        }
        Box(
            Modifier.clip(CircleShape)
                .clickable {
                    when {
                        mark == null -> hours = HOURS[(HOURS.indexOf(hours) + 1) % HOURS.size]
                        !sure -> sure = true
                        else -> {
                            event = null
                            // Aunque se cierre la app a la vez
                            MainScope().launch { Logbook.remove(context.applicationContext, mark.id) }
                        }
                    }
                }
                .heightIn(min = 48.dp).widthIn(min = 64.dp).semantics { contentDescription = label },
            contentAlignment = Alignment.Center,
        ) {
            Box(Modifier.clip(CircleShape).background(if (sure) Palette.action else Palette.subtle).padding(horizontal = face.of(36), vertical = face.of(12))) {
                Words(if (mark == null) stringResource(R.string.hours, hours) else label, Type.label, if (sure) Palette.onAction else Palette.ink)
            }
        }
    }
}

/** Qué fue, sin la porción que el teléfono pone detrás: «Arroz (1 × 150 g)». */
@Composable
private fun Logged.title() = name?.substringBeforeLast(" (") ?: stringResource(kind.title)

/** La curva del teléfono: toma el color de la zona por la que pasa y se corta donde faltan lecturas. */
@Composable
private fun Curve(
    reading: Reading, logged: List<Logged>, hours: Int, nowMs: Long, picked: Point?, event: Logged?, onPick: (Point?, Logged?) -> Unit, face: Face, modifier: Modifier,
) {
    val measurer = rememberTextMeasurer()
    val axis = smallType(face)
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
    val marks = remember(logged, reading.atMs, from, to) { logged.filter { (it.atMs - reading.atMs) / 60_000f in from.toFloat()..to.toFloat() } }
    val icons = LogKind.entries.associateWith { painterResource(it.icon) }
    val icon = with(density) { 14.dp.toPx() }
    fun places(width: Float): List<Float> {
        val right = width - inset
        return spread(marks.map { left + ((it.atMs - reading.atMs) / 60_000f - from) / (to - from) * (right - left) }, icon, left + icon / 2, right - icon / 2)
    }
    val spoken = (listOf(stringResource(R.string.chart_a11y, hours)) + marks.map { m ->
        listOfNotNull(m.title(), m.amount?.let { "${plain(it)} ${m.kind.short}" }, clockText(m.atMs)).joinToString(" ")
    }).joinToString(", ")
    Spacer(
        modifier.semantics { contentDescription = spoken }
            .pointerInput(seen, marks, from, to) {
                detectTapGestures { at ->
                    // La franja de las marcas, y un poco más: el dedo es más grande que ellas
                    val mark = if (at.y < size.height - 42.dp.toPx()) null else touched(places(size.width.toFloat()), at.x, 24.dp.toPx())
                    if (mark != null) return@detectTapGestures onPick(null, marks[mark])
                    val minute = from + (at.x - left) / (size.width - inset - left) * (to - from)
                    seen.minByOrNull { abs(it.minute - minute) }?.let { onPick(it, null) }
                }
            }
            .drawWithCache {
                val right = size.width - inset
                val low = measurer.measure(formatGlucose(reading.low.toDouble(), reading.unit), axis)
                val high = measurer.measure(formatGlucose(reading.high.toDouble(), reading.unit), axis)
                val start = measurer.measure(context.clock(reading.atMs + from * 60_000L, short = true), axis)
                val end = measurer.measure(context.getString(R.string.now), axis)
                val top = 6.dp.toPx()
                val lane = if (marks.isEmpty()) 0f else icon + 3.dp.toPx()
                val bottom = size.height - start.size.height - 6.dp.toPx() - lane
                val spots = places(size.width)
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
                    marks.forEachIndexed { i, mark ->
                        val dim = if (event == null || event == mark) 1f else 0.4f
                        translate(spots[i] - icon / 2, bottom + 4.dp.toPx()) {
                            with(icons.getValue(mark.kind)) { draw(Size(icon, icon), dim, ColorFilter.tint(mark.kind.color)) }
                        }
                    }
                    event?.let {
                        val x = left + ((it.atMs - reading.atMs) / 60_000f - from) / (to - from) * (right - left)
                        drawLine(it.kind.color, Offset(x, top), Offset(x, bottom), 1.5.dp.toPx())
                    }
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
