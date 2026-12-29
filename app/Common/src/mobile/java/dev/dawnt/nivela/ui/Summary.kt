// SPDX-License-Identifier: GPL-3.0-or-later
package dev.dawnt.nivela.ui

import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.dawnt.nivela.domain.ClinicalStats
import dev.dawnt.nivela.domain.GlucoseUnit
import dev.dawnt.nivela.domain.GlucoseZone
import dev.dawnt.nivela.domain.ZoneShare
import dev.dawnt.nivela.domain.formatGlucose
import dev.dawnt.nivela.domain.zoneShares
import tk.glucodata.R
import java.util.Locale
import kotlin.math.roundToInt

/** Con menos del 70 % del periodo cubierto, el consenso no considera representativas estas métricas. */
private const val ENOUGH_COVERAGE = 0.7

private const val NONE = "--"

@Composable
private fun percent(value: Any) = stringResource(R.string.nivela_percent, "$value")

private fun gmi(stats: ClinicalStats) = String.format(Locale.US, "%.1f", stats.gmiPercent)

/**
 * Lo esencial del día y de las últimas dos semanas.
 *
 * @param longDays días que cubre de verdad [long]: con un sensor nuevo todavía no hay 14
 */
@Composable
fun SummaryCard(day: ClinicalStats?, dayCoverage: Double, long: ClinicalStats?, longDays: Int, modifier: Modifier = Modifier) {
    val colors = NivelaTheme.colors
    val inRange = zoneShares(day)[GlucoseZone.InRange.ordinal].whole
    val stats = listOf<@Composable (Modifier) -> Unit>(
        { Stat(if (day == null) NONE else percent(inRange), inRange.toDouble(), stringResource(R.string.nivela_in_range_24h), colors.zones.inRange, it) },
        { Stat(long?.let { s -> percent(gmi(s)) } ?: NONE, long?.gmiPercent ?: 0.0, stringResource(R.string.nivela_gmi_days, longDays), colors.ink, it) },
        { Stat(long?.let { s -> percent(s.cvPercent.roundToInt()) } ?: NONE, long?.cvPercent ?: 0.0, stringResource(R.string.nivela_cv_days, longDays), colors.ink, it) },
    )
    Card(modifier) {
        if (LocalDensity.current.fontScale > 1.3f) Column(verticalArrangement = Arrangement.spacedBy(12.dp)) { for (stat in stats) stat(Modifier.fillMaxWidth()) }
        else Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) { for (stat in stats) stat(Modifier.weight(1f)) }
        Spacer(Modifier.height(14.dp))
        RangeBar(zoneShares(day))
        if (day != null && dayCoverage < ENOUGH_COVERAGE) {
            Text(stringResource(R.string.nivela_coverage, (dayCoverage * 100).roundToInt()), NivelaType.small, colors.muted, Modifier.padding(top = 10.dp))
        }
    }
}

@Composable
private fun Stat(text: String, value: Double, note: String, color: Color, modifier: Modifier) {
    Column(modifier.semantics(mergeDescendants = true) { }) {
        Roll(text, value, NivelaType.metric, color)
        Text(note, NivelaType.small, NivelaTheme.colors.muted)
    }
}

@Composable
fun RangeBar(shares: List<ZoneShare>, modifier: Modifier = Modifier) {
    val colors = NivelaTheme.colors
    val spec = tween<Float>(380, easing = Motion.EaseInOut)
    val starts = shares.map { animateFloatAsState(it.start, spec, label = "start") }
    val ends = shares.map { animateFloatAsState(it.end, spec, label = "end") }
    Box(
        modifier.fillMaxWidth().height(14.dp).clip(CircleShape).background(colors.surfaceSubtle).drawBehind {
            val gap = 2.dp.toPx()
            shares.forEachIndexed { i, share ->
                val from = size.width * starts[i].value
                val to = size.width * ends[i].value - if (ends[i].value < 0.999f) gap else 0f
                if (to > from) drawRect(colors.zones[share.zone], Offset(from, 0f), Size(to - from, size.height))
            }
        },
    )
}

/** Las zonas con algo de tiempo, de muy alta a muy baja. */
@Composable
fun ZoneList(stats: ClinicalStats, modifier: Modifier = Modifier) {
    val colors = NivelaTheme.colors
    Column(modifier) {
        for (share in zoneShares(stats).asReversed()) {
            if (share.end <= share.start) continue
            Row(Modifier.fillMaxWidth().padding(vertical = 3.dp).semantics(mergeDescendants = true) { }, verticalAlignment = Alignment.CenterVertically) {
                Box(Modifier.size(12.dp).background(colors.zones[share.zone], CircleShape))
                Spacer(Modifier.width(10.dp))
                Text(stringResource(share.zone.label), NivelaType.small, colors.ink, Modifier.weight(1f))
                Text(percent(share.whole), NivelaType.smallStrong.copy(fontFeatureSettings = "tnum"), colors.ink)
            }
        }
    }
}

private class Metric(val name: String, val text: String, val value: Double, val note: String)

/** Dos por fila; con letra muy grande, una, para que ninguna cifra se parta. */
@Composable
fun Metrics(stats: ClinicalStats?, unit: GlucoseUnit, modifier: Modifier = Modifier) {
    val fmt = { v: Double -> formatGlucose(v, unit) }
    val metrics = listOf(
        Metric(stringResource(R.string.nivela_average), stats?.let { fmt(it.averageMgdl) } ?: NONE, stats?.averageMgdl ?: 0.0, unit.label),
        Metric(stringResource(R.string.nivela_gmi), stats?.let { percent(gmi(it)) } ?: NONE, stats?.gmiPercent ?: 0.0, stringResource(R.string.nivela_gmi_note)),
        Metric(stringResource(R.string.nivela_cv), stats?.let { percent(it.cvPercent.roundToInt()) } ?: NONE, stats?.cvPercent ?: 0.0, stringResource(R.string.nivela_cv_note)),
        Metric(stringResource(R.string.nivela_min_max), stats?.let { "${fmt(it.minMgdl)}–${fmt(it.maxMgdl)}" } ?: NONE, stats?.maxMgdl ?: 0.0, unit.label),
    )
    val perRow = if (LocalDensity.current.fontScale > 1.5f) 1 else 2
    Column(modifier, verticalArrangement = Arrangement.spacedBy(12.dp)) {
        for (row in metrics.chunked(perRow)) {
            Row(Modifier.fillMaxWidth().height(IntrinsicSize.Max), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                for (metric in row) MetricCard(metric, Modifier.weight(1f).fillMaxHeight())
            }
        }
    }
}

@Composable
private fun MetricCard(metric: Metric, modifier: Modifier = Modifier) {
    val colors = NivelaTheme.colors
    Column(
        modifier.background(colors.surface, CardShape).padding(18.dp).semantics(mergeDescendants = true) { },
        verticalArrangement = Arrangement.SpaceBetween,
    ) {
        Text(metric.name, NivelaType.body.copy(fontSize = 16.sp), colors.ink)
        Column(Modifier.padding(top = 10.dp)) {
            Roll(metric.text, metric.value, NivelaType.metric, colors.ink)
            Text(metric.note, NivelaType.small, colors.muted, Modifier.padding(top = 2.dp))
        }
    }
}
