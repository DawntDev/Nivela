// SPDX-License-Identifier: GPL-3.0-or-later
package dev.dawnt.nivela.watch

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.wrapContentHeight
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.unit.Dp
import java.util.Calendar

/** El día desde medianoche: cuánto en rango, cuánto fuera, y entre qué valores. La cuenta viene hecha del teléfono. */
@Composable
fun TodayPage(reading: Reading, day: Day, nowMs: Long) = Round { face ->
    Column(Modifier.fillMaxSize().padding(top = face.of(40)), horizontalAlignment = Alignment.CenterHorizontally) {
        Words(stringResource(R.string.today), Type.label, Palette.muted)
        // Pasada la medianoche, hasta la primera lectura, lo que hay es de ayer
        if (!sameDay(reading.atMs, nowMs)) return@Column Box(Modifier.weight(1f).padding(bottom = face.of(60)), Alignment.Center) {
            Words(stringResource(R.string.today_empty), Type.title, Palette.ink, Modifier.widthIn(max = face.of(340)), lines = 3)
        }
        Figure("${day.zones[Zone.InRange.ordinal]}\u00A0%", Type.number, face.of(104), Modifier.padding(top = face.of(10)), Palette.zone(Zone.InRange))
        Words(stringResource(R.string.today_in_range), Type.label, Palette.ink, Modifier.padding(top = face.of(4)))
        val low = day.zones[0] + day.zones[1]
        val high = day.zones[3] + day.zones[4]
        Row(Modifier.padding(top = face.of(22)).width(face.of(340)).height(face.of(24)).clip(RoundedCornerShape(face.of(12))), Arrangement.spacedBy(face.of(4))) {
            for (zone in Zone.entries) {
                val part = day.zones[zone.ordinal]
                if (part > 0) Spacer(Modifier.weight(maxOf(part, 2).toFloat()).height(face.of(24)).clip(RoundedCornerShape(face.of(4))).background(Palette.zone(zone)))
            }
        }
        Row(Modifier.padding(top = face.of(10)).width(face.of(340)), Arrangement.SpaceBetween) {
            Words(stringResource(R.string.today_low, low), Type.label, Palette.zone(Zone.Low))
            Words(stringResource(R.string.today_high, high), Type.label, Palette.zone(Zone.High))
        }
        Row(Modifier.padding(top = face.of(22)).width(face.of(336))) {
            for ((label, mgdl) in listOf(R.string.today_min to day.min, R.string.today_mean to day.mean, R.string.today_max to day.max)) {
                val value = formatGlucose(mgdl.toDouble(), reading.unit)
                val name = stringResource(label)
                Column(Modifier.weight(1f).clearAndSetSemantics { contentDescription = "$name $value" }, horizontalAlignment = Alignment.CenterHorizontally) {
                    Figure(value, Type.number, face.of(46))
                    Words(name, smallType(face), Palette.muted, Modifier.fillMaxWidth().padding(top = face.of(4)))
                }
            }
        }
    }
}

/** Una cifra sin el hueco que la letra deja para las tildes, como en [Count]. */
@Composable
private fun Figure(text: String, style: TextStyle, size: Dp, modifier: Modifier = Modifier, color: Color = Palette.ink) =
    Box(modifier.height(size * 0.8f).wrapContentHeight(unbounded = true)) {
        Words(text, style.copy(fontSize = with(LocalDensity.current) { size.toSp() }), color)
    }

fun sameDay(a: Long, b: Long): Boolean {
    val (x, y) = listOf(a, b).map { Calendar.getInstance().apply { timeInMillis = it } }
    return x.get(Calendar.YEAR) == y.get(Calendar.YEAR) && x.get(Calendar.DAY_OF_YEAR) == y.get(Calendar.DAY_OF_YEAR)
}
