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
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.em
import androidx.compose.ui.unit.sp
import dev.dawnt.nivela.domain.ClinicalStats
import dev.dawnt.nivela.domain.GlucoseUnit
import dev.dawnt.nivela.domain.GlucoseZone
import dev.dawnt.nivela.domain.Standard
import dev.dawnt.nivela.domain.ZoneShare
import dev.dawnt.nivela.domain.formatGlucose
import dev.dawnt.nivela.domain.zoneShares
import tk.glucodata.R
import java.util.Locale
import kotlin.math.roundToInt

/** Con menos del 70 % del periodo cubierto, el consenso no considera representativas estas métricas. */
private const val ENOUGH_COVERAGE = 0.7

val PanelShape = RoundedCornerShape(28.dp)

@Composable
fun RangeCard(stats: ClinicalStats?, coverage: Double, hours: Int, unit: GlucoseUnit, modifier: Modifier = Modifier) {
    val colors = NivelaTheme.colors
    val shares = zoneShares(stats)
    Column(modifier.background(colors.block, PanelShape).padding(24.dp), verticalArrangement = Arrangement.SpaceBetween) {
        Column(Modifier.semantics(mergeDescendants = true) { }) {
            val inRange = shares[GlucoseZone.InRange.ordinal].whole
            Roll(
                if (stats == null) stringResource(R.string.nivela_no_data) else stringResource(R.string.nivela_percent, "$inRange"),
                inRange.toDouble(),
                NivelaType.display.copy(fontSize = if (stats == null) 40.sp else 80.sp, lineHeight = 1.em),
                colors.onBlock,
            )
            Text(
                if (stats == null) stringResource(R.string.nivela_chart_empty) else stringResource(
                    R.string.nivela_in_range_hours, formatGlucose(Standard.LOW, unit), formatGlucose(Standard.HIGH, unit), unit.label, hours,
                ),
                NivelaType.body, colors.onBlock, Modifier.padding(top = 8.dp),
            )
            if (stats != null && coverage < ENOUGH_COVERAGE) {
                Text(
                    stringResource(R.string.nivela_coverage, (coverage * 100).roundToInt()),
                    NivelaType.small, colors.onBlock.copy(alpha = 0.8f), Modifier.padding(top = 6.dp),
                )
            }
        }
        Column(Modifier.padding(top = 28.dp)) {
            RangeBar(shares)
            Spacer(Modifier.height(18.dp))
            for (share in shares) {
                Row(
                    Modifier.fillMaxWidth().padding(vertical = 4.dp).semantics(mergeDescendants = true) { },
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Box(Modifier.size(12.dp).background(ZonesOnDark[share.zone], CircleShape))
                    Spacer(Modifier.width(10.dp))
                    Text(stringResource(share.zone.label), NivelaType.body, colors.onBlock, Modifier.weight(1f))
                    Text(
                        if (stats == null) "--" else stringResource(R.string.nivela_percent, "${share.whole}"),
                        NivelaType.label.copy(fontFeatureSettings = "tnum"), colors.onBlock,
                    )
                }
            }
        }
    }
}

@Composable
private fun RangeBar(shares: List<ZoneShare>) {
    val spec = tween<Float>(380, easing = Motion.EaseInOut)
    val starts = shares.map { animateFloatAsState(it.start, spec, label = "start") }
    val ends = shares.map { animateFloatAsState(it.end, spec, label = "end") }
    Box(
        Modifier.fillMaxWidth().height(20.dp).clip(CircleShape).drawBehind {
            val gap = 2.dp.toPx()
            shares.forEachIndexed { i, share ->
                val from = size.width * starts[i].value
                val to = size.width * ends[i].value - if (ends[i].value < 0.999f) gap else 0f
                if (to > from) drawRect(ZonesOnDark[share.zone], Offset(from, 0f), Size(to - from, size.height))
            }
        },
    )
}

private class Metric(val name: String, val text: String, val value: Double, val note: String)

/**
 * Dos por fila; con letra muy grande, una, para que ninguna cifra se parta.
 * @param fill reparte entre las filas todo el alto disponible
 */
@Composable
fun Metrics(stats: ClinicalStats?, unit: GlucoseUnit, modifier: Modifier = Modifier, fill: Boolean = false) {
    val none = "--"
    val fmt = { v: Double -> formatGlucose(v, unit) }
    val metrics = listOf(
        Metric(stringResource(R.string.nivela_average), stats?.let { fmt(it.averageMgdl) } ?: none, stats?.averageMgdl ?: 0.0, unit.label),
        Metric(
            stringResource(R.string.nivela_gmi),
            stats?.let { stringResource(R.string.nivela_percent, String.format(Locale.US, "%.1f", it.gmiPercent)) } ?: none,
            stats?.gmiPercent ?: 0.0, stringResource(R.string.nivela_gmi_note),
        ),
        Metric(
            stringResource(R.string.nivela_cv),
            stats?.let { stringResource(R.string.nivela_percent, "${it.cvPercent.roundToInt()}") } ?: none,
            stats?.cvPercent ?: 0.0, stringResource(R.string.nivela_cv_note),
        ),
        Metric(
            stringResource(R.string.nivela_min_max), stats?.let { "${fmt(it.minMgdl)}–${fmt(it.maxMgdl)}" } ?: none,
            stats?.maxMgdl ?: 0.0, unit.label,
        ),
    )
    val perRow = if (LocalDensity.current.fontScale > 1.5f) 1 else 2
    Column(modifier, verticalArrangement = Arrangement.spacedBy(12.dp)) {
        for (row in metrics.chunked(perRow)) {
            val height = if (fill) Modifier.weight(1f) else Modifier.height(IntrinsicSize.Max)
            Row(Modifier.fillMaxWidth().then(height), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                for (metric in row) MetricCard(metric, Modifier.weight(1f).fillMaxHeight())
            }
        }
    }
}

@Composable
private fun MetricCard(metric: Metric, modifier: Modifier = Modifier) {
    val colors = NivelaTheme.colors
    Column(
        modifier.background(colors.surface, PanelShape).padding(18.dp).semantics(mergeDescendants = true) { },
        verticalArrangement = Arrangement.SpaceBetween,
    ) {
        Text(metric.name, NivelaType.body.copy(fontSize = 16.sp), colors.ink)
        Column(Modifier.padding(top = 14.dp)) {
            Roll(metric.text, metric.value, NivelaType.metric, colors.ink)
            Text(metric.note, NivelaType.small, colors.muted, Modifier.padding(top = 2.dp))
        }
    }
}
