// SPDX-License-Identifier: GPL-3.0-or-later
package dev.dawnt.nivela.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.focusable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.ProgressBarRangeInfo
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.progressBarRangeInfo
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.setProgress
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.drawText
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.dawnt.nivela.domain.AgpPoint
import dev.dawnt.nivela.domain.GlucoseUnit
import dev.dawnt.nivela.domain.TargetRange
import dev.dawnt.nivela.domain.agpRuns
import dev.dawnt.nivela.domain.formatGlucose
import dev.dawnt.nivela.domain.monotoneSlopes
import kotlin.math.abs
import kotlin.math.roundToInt
import tk.glucodata.R

private const val OUTER = 0.16f
private const val INNER = 0.36f

/** «14–15 h», la hora que resume un punto. */
private fun hours(point: AgpPoint) = String.format(java.util.Locale.US, "%02d–%02d h", point.hour.toInt(), point.hour.toInt() + 1)

/**
 * Perfil de 24 h con varios días juntos: la mediana, la mitad central de las lecturas y ocho de cada diez.
 * Se toca o se arrastra para leer una hora, igual que la curva del día.
 */
@Composable
fun AgpChart(points: List<AgpPoint>, unit: GlucoseUnit, range: TargetRange, height: Dp, modifier: Modifier = Modifier) {
    val colors = NivelaTheme.colors
    val measurer = rememberTextMeasurer()
    val haptics = LocalHapticFeedback.current
    val density = LocalDensity.current
    var picked by remember(points) { mutableStateOf<AgpPoint?>(null) }
    val fmt = { v: Double -> formatGlucose(v, unit) }
    val current by rememberUpdatedState(points)

    val low = minOf(range.low - 16.0, (points.minOfOrNull { it.p10 } ?: Double.MAX_VALUE) - 8)
    val high = maxOf(range.high + 24.0, (points.maxOfOrNull { it.p90 } ?: 0.0) + 12)
    val axisWidth = remember(measurer, density) { measurer.measure("180", NivelaType.axis).size.width }
    val left = with(density) { axisWidth + 12.dp.toPx() }
    val right = with(density) { 14.dp.toPx() }

    fun pick(x: Float, width: Int) {
        val hour = (x - left) / (width - left - right) * 24
        current.minByOrNull { abs(it.hour - hour) }?.let { picked = it }
    }

    val description = if (points.isEmpty()) stringResource(R.string.nivela_chart_empty)
    else stringResource(R.string.nivela_agp_a11y, fmt(points.minOf { it.p50 }), fmt(points.maxOf { it.p50 }), unit.label)
    val detail = picked?.let { stringResource(R.string.nivela_agp_point, hours(it), fmt(it.p50), fmt(it.p25), fmt(it.p75)) }
    Column(modifier) {
        Box(
            Modifier.fillMaxWidth().height(height)
                .pointerInput(left, right) {
                    pickByDrag({ haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove) }) { pick(it, size.width) }
                }
                .semantics {
                    contentDescription = description
                    if (points.size > 1) {
                        detail?.let { stateDescription = it }
                        progressBarRangeInfo = ProgressBarRangeInfo(points.indexOf(picked).coerceAtLeast(0).toFloat(), 0f..points.lastIndex.toFloat())
                        setProgress { picked = points[it.roundToInt().coerceIn(points.indices)]; true }
                    }
                }
                .focusable(),
        ) {
            Spacer(
                Modifier.fillMaxSize().drawWithCache {
                    val top = 8.dp.toPx()
                    val bottom = size.height - 12.dp.toPx() - 16.sp.toPx()
                    val end = size.width - right
                    fun x(hour: Float) = left + hour / 24 * (end - left)
                    fun y(mgdl: Double) = top + (1 - (mgdl - low) / (high - low)).toFloat() * (bottom - top)

                    val outer = Path()
                    val inner = Path()
                    val median = Path()
                    for (run in agpRuns(points)) {
                        val xs = FloatArray(run.size) { x(run[it].hour) }
                        fun ys(value: (AgpPoint) -> Double) = FloatArray(run.size) { y(value(run[it])) }
                        outer.addBand(xs, ys(AgpPoint::p90), ys(AgpPoint::p10))
                        inner.addBand(xs, ys(AgpPoint::p75), ys(AgpPoint::p25))
                        median.addSmooth(xs, ys(AgpPoint::p50))
                    }
                    val stroke = Stroke(4.dp.toPx(), cap = StrokeCap.Round, join = StrokeJoin.Round)
                    val dotted = PathEffect.dashPathEffect(floatArrayOf(2.dp.toPx(), 6.dp.toPx()))
                    val limits = listOf(range.low.toDouble(), range.high.toDouble())
                    // Una marca más arriba solo si el perfil llega lejos
                    val marks = limits + listOf(250.0, 350.0).filter { it < high && y(range.high.toDouble()) - y(it) > 24.sp.toPx() }
                    val values = marks.map { measurer.measure(formatGlucose(it, unit), NivelaType.axis.copy(fontWeight = if (it in limits) FontWeight.Bold else FontWeight.Normal)) }
                    val times = listOf(0, 6, 12, 18, 24).map { it to measurer.measure(String.format(java.util.Locale.US, "%02d h", it), NivelaType.axis, maxLines = 1) }

                    onDrawBehind {
                        drawRect(colors.zones.inRange, Offset(left, y(limits[1])), Size(end - left, y(limits[0]) - y(limits[1])), 0.12f)
                        drawPath(outer, colors.accent, OUTER)
                        drawPath(inner, colors.accent, INNER)
                        marks.forEachIndexed { i, mark ->
                            val limit = mark in limits
                            drawLine(
                                if (limit) colors.zones.inRange else colors.ink, Offset(left, y(mark)), Offset(end, y(mark)), (if (limit) 1.5f else 1f).dp.toPx(), StrokeCap.Round,
                                if (limit) dotted else null, if (limit) 1f else 0.16f,
                            )
                            drawText(values[i], if (limit) colors.ink else colors.muted, Offset(left - 9.dp.toPx() - values[i].size.width, y(mark) - values[i].size.height / 2f))
                        }
                        drawPath(median, colors.accent, style = stroke)
                        for ((hour, label) in times) {
                            val at = (x(hour.toFloat()) - label.size.width / 2f).coerceAtMost(size.width - label.size.width)
                            drawText(label, colors.muted, Offset(at, size.height - label.size.height))
                        }
                    }
                },
            )
            Spacer(
                Modifier.fillMaxSize().drawBehind {
                    val point = picked ?: return@drawBehind
                    val top = 8.dp.toPx()
                    val bottom = size.height - 12.dp.toPx() - 16.sp.toPx()
                    val at = Offset(
                        left + point.hour / 24 * (size.width - right - left),
                        top + (1 - (point.p50 - low) / (high - low)).toFloat() * (bottom - top),
                    )
                    drawLine(colors.ink, Offset(at.x, top), Offset(at.x, bottom), 1.5.dp.toPx())
                    drawCircle(colors.surface, 10.dp.toPx(), at)
                    drawCircle(colors.accent, 7.dp.toPx(), at)
                },
            )
        }
        // Reserva su alto siempre, para que la página no salte bajo el dedo
        Box(Modifier.fillMaxWidth().heightIn(min = 44.dp).padding(top = 4.dp), Alignment.CenterStart) {
            if (detail == null) Text(stringResource(if (points.isEmpty()) R.string.nivela_chart_empty else R.string.nivela_agp_hint), NivelaType.small, colors.muted)
            else Text(detail, NivelaType.smallStrong, colors.ink)
        }
        if (points.isNotEmpty()) Legend()
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun Legend() {
    val accent = NivelaTheme.colors.accent
    FlowRow(Modifier.padding(top = 6.dp), Arrangement.spacedBy(16.dp), Arrangement.spacedBy(6.dp)) {
        Key(accent, 4.dp, stringResource(R.string.nivela_agp_median))
        Key(accent.copy(alpha = INNER + OUTER), 14.dp, stringResource(R.string.nivela_agp_half))
        Key(accent.copy(alpha = OUTER), 14.dp, stringResource(R.string.nivela_agp_most))
    }
}

@Composable
private fun Key(color: Color, height: Dp, text: String) = Row(verticalAlignment = Alignment.CenterVertically) {
    Box(Modifier.size(18.dp, height).background(color, RoundedCornerShape(3.dp)))
    Text(text, NivelaType.axis, NivelaTheme.colors.muted, Modifier.padding(start = 7.dp))
}

/** Área entre dos curvas suaves: va por la de arriba y vuelve por la de abajo. */
internal fun Path.addBand(xs: FloatArray, upper: FloatArray, lower: FloatArray) {
    addSmooth(xs, upper)
    val slopes = monotoneSlopes(xs, lower)
    lineTo(xs.last(), lower.last())
    for (i in xs.lastIndex downTo 1) {
        val h = (xs[i] - xs[i - 1]) / 3
        cubicTo(xs[i] - h, lower[i] - slopes[i] * h, xs[i - 1] + h, lower[i - 1] + slopes[i - 1] * h, xs[i - 1], lower[i - 1])
    }
    close()
}
