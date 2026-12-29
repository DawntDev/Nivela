// SPDX-License-Identifier: GPL-3.0-or-later
package dev.dawnt.nivela.ui

import androidx.annotation.StringRes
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
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.dawnt.nivela.domain.ClinicalStats
import dev.dawnt.nivela.domain.DayPart
import dev.dawnt.nivela.domain.PartStats
import dev.dawnt.nivela.domain.TargetRange
import dev.dawnt.nivela.domain.zoneOf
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
 * @param day las últimas 24 h; [today], desde medianoche
 * @param longDays días que cubre de verdad [long]: con un sensor nuevo todavía no hay 14
 */
@Composable
fun SummaryCard(day: ClinicalStats?, dayCoverage: Double, today: ClinicalStats?, long: ClinicalStats?, longDays: Int, unit: GlucoseUnit, modifier: Modifier = Modifier) {
    val colors = NivelaTheme.colors
    val inRange = zoneShares(day)[GlucoseZone.InRange.ordinal].whole
    val stats = listOf<@Composable (Modifier) -> Unit>(
        { Stat(if (day == null) NONE else percent(inRange), inRange.toDouble(), stringResource(R.string.nivela_in_range_24h), colors.zones.inRange, it) },
        { Stat(long?.let { s -> percent(gmi(s)) } ?: NONE, long?.gmiPercent ?: 0.0, stringResource(R.string.nivela_gmi_days, longDays), colors.ink, it) },
        { Stat(long?.let { s -> percent(s.cvPercent.roundToInt()) } ?: NONE, long?.cvPercent ?: 0.0, stringResource(R.string.nivela_cv_days, longDays), colors.ink, it) },
    )
    val glucose = @Composable { name: Int, mgdl: Double?, size: Modifier ->
        Stat(mgdl?.let { formatGlucose(it, unit) } ?: NONE, mgdl ?: 0.0, stringResource(name), colors.ink, size)
    }
    val todays = listOf<@Composable (Modifier) -> Unit>(
        { glucose(R.string.nivela_average_today, today?.averageMgdl, it) },
        { glucose(R.string.nivela_min_today, today?.minMgdl, it) },
        { glucose(R.string.nivela_max_today, today?.maxMgdl, it) },
    )
    Card(modifier) {
        StatRow(stats)
        Spacer(Modifier.height(14.dp))
        RangeBar(zoneShares(day))
        if (day != null && dayCoverage < ENOUGH_COVERAGE) {
            Text(stringResource(R.string.nivela_coverage, (dayCoverage * 100).roundToInt()), NivelaType.small, colors.muted, Modifier.padding(top = 10.dp))
        }
        Box(Modifier.padding(vertical = 14.dp).fillMaxWidth().height(1.dp).background(colors.border))
        StatRow(todays)
    }
}

/** Tres cifras en fila; con letra grande, una debajo de otra. */
@Composable
private fun StatRow(stats: List<@Composable (Modifier) -> Unit>) {
    if (LocalDensity.current.fontScale > 1.3f) Column(verticalArrangement = Arrangement.spacedBy(12.dp)) { for (stat in stats) stat(Modifier.fillMaxWidth()) }
    else Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) { for (stat in stats) stat(Modifier.weight(1f)) }
}

@get:StringRes
val DayPart.label: Int
    get() = when (this) {
        DayPart.Dawn -> R.string.nivela_part_dawn
        DayPart.Morning -> R.string.nivela_part_morning
        DayPart.Afternoon -> R.string.nivela_part_afternoon
        DayPart.Night -> R.string.nivela_part_night
    }

/** Las cuatro franjas de un día: su promedio y el color de la zona en que cae. */
@Composable
fun DayPartsCard(title: String, parts: List<PartStats>, unit: GlucoseUnit, range: TargetRange, modifier: Modifier = Modifier) {
    val colors = NivelaTheme.colors
    // «Madrugada» necesita su ancho: en pantallas estrechas o con letra grande, menos por fila
    val scale = LocalDensity.current.fontScale
    val perRow = if (scale > 1.6f) 1 else if (scale > 1.15f || LocalConfiguration.current.screenWidthDp < 380) 2 else 4
    Card(modifier) {
        Text(title, NivelaType.label, colors.ink, Modifier.semantics { heading() })
        for (row in parts.chunked(perRow)) Row(Modifier.fillMaxWidth().padding(top = 12.dp), Arrangement.spacedBy(8.dp)) {
            for ((part, stats) in row) Column(Modifier.weight(1f).semantics(mergeDescendants = true) { }) {
                Text(stringResource(part.label), NivelaType.axis.copy(fontWeight = FontWeight.SemiBold), colors.ink, maxLines = 1)
                Text(part.hours, NivelaType.axis, colors.muted, maxLines = 1)
                Row(Modifier.padding(top = 4.dp), verticalAlignment = Alignment.CenterVertically) {
                    val zone = stats?.let { zoneOf(it.averageMgdl, range) }
                    val spoken = stringResource(zone?.label ?: R.string.nivela_no_data)
                    Box(
                        Modifier.size(10.dp).background(zone?.let { colors.zones[it] } ?: colors.border, CircleShape)
                            .semantics { contentDescription = spoken },
                    )
                    Roll(stats?.let { formatGlucose(it.averageMgdl, unit) } ?: NONE, stats?.averageMgdl ?: 0.0, NivelaType.metric.copy(fontSize = 22.sp), if (stats == null) colors.muted else colors.ink, Modifier.padding(start = 6.dp))
                }
            }
        }
    }
}

/** El patrón de varios días juntos: por franja, promedio, tiempo en rango y reparto por zonas. */
@Composable
fun PartPatternCard(parts: List<PartStats>, unit: GlucoseUnit, modifier: Modifier = Modifier) {
    val colors = NivelaTheme.colors
    Card(modifier) {
        Text(stringResource(R.string.nivela_pattern), NivelaType.title.copy(fontSize = 22.sp), colors.ink, Modifier.semantics { heading() })
        for ((part, stats) in parts) Column(Modifier.padding(top = 14.dp).semantics(mergeDescendants = true) { }) {
            val shares = zoneShares(stats)
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.Bottom) {
                Column(Modifier.weight(1f).padding(end = 8.dp)) {
                    Text(stringResource(part.label), NivelaType.label, colors.ink)
                    Text("${part.hours} h", NivelaType.axis, colors.muted)
                }
                Column(horizontalAlignment = Alignment.End) {
                    Text(stats?.let { "${formatGlucose(it.averageMgdl, unit)} ${unit.label}" } ?: stringResource(R.string.nivela_no_data), NivelaType.label.copy(fontFeatureSettings = "tnum"), colors.ink)
                    if (stats != null) Text(stringResource(R.string.nivela_percent_in_range, shares[GlucoseZone.InRange.ordinal].whole), NivelaType.axis, colors.muted)
                }
            }
            RangeBar(shares, Modifier.padding(top = 6.dp))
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

/**
 * Dos por fila; con letra muy grande, una, para que ninguna cifra se parta.
 *
 * @param coverage con varios días juntos: añade el tiempo en rango y el tiempo con sensor
 */
@Composable
fun Metrics(stats: ClinicalStats?, unit: GlucoseUnit, modifier: Modifier = Modifier, coverage: Double? = null) {
    val fmt = { v: Double -> formatGlucose(v, unit) }
    val inRange = zoneShares(stats)[GlucoseZone.InRange.ordinal].whole
    val metrics = listOfNotNull(
        coverage?.let { Metric(stringResource(R.string.nivela_time_in_range), if (stats == null) NONE else percent(inRange), inRange.toDouble(), stringResource(R.string.nivela_tir_note)) },
        coverage?.let { Metric(stringResource(R.string.nivela_time_with_sensor), percent((it * 100).roundToInt()), it, stringResource(R.string.nivela_time_with_sensor_note)) },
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
