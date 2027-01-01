// SPDX-License-Identifier: GPL-3.0-or-later
package dev.dawnt.nivela.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.dawnt.nivela.domain.Day
import java.util.Calendar
import tk.glucodata.R

private const val WEEK = 7
private val Day.noon get() = fromMs + (toMs - fromMs) / 2

/** Los días del mes que está [ago] meses antes del de [nowMs], y cuántas casillas vacías van antes del primero. */
internal fun monthOf(nowMs: Long, ago: Int): Pair<Int, List<Day>> {
    val clock = Calendar.getInstance().apply {
        timeInMillis = nowMs
        set(Calendar.DAY_OF_MONTH, 1)
        set(Calendar.HOUR_OF_DAY, 0)
        set(Calendar.MINUTE, 0)
        set(Calendar.SECOND, 0)
        set(Calendar.MILLISECOND, 0)
        add(Calendar.MONTH, -ago)
    }
    val empty = (clock.get(Calendar.DAY_OF_WEEK) - clock.firstDayOfWeek).mod(WEEK)
    val days = List(clock.getActualMaximum(Calendar.DAY_OF_MONTH)) {
        val start = clock.timeInMillis
        clock.add(Calendar.DAY_OF_MONTH, 1)
        Day(start, clock.timeInMillis)
    }
    return empty to days
}

/** Un mes a la vez, con el periodo de [first] a [last] marcado. Los días que no han llegado no se pueden tocar. */
@Composable
fun MonthCalendar(nowMs: Long, first: Day, last: Day, dates: Dates, onPick: (Day) -> Unit, modifier: Modifier = Modifier) {
    val colors = NivelaTheme.colors
    var ago by rememberSaveable { mutableIntStateOf((0..24).first { it == 24 || monthOf(nowMs, it).second.first().fromMs <= last.fromMs }) }
    val (empty, days) = remember(ago, nowMs / 3_600_000) { monthOf(nowMs, ago) }
    Column(modifier) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            ArrowButton(R.string.nivela_month_before, back = true, enabled = ago < 24) { ago++ }
            Text(dates.month(days[0].noon).sentence(), NivelaType.smallStrong.copy(textAlign = TextAlign.Center), colors.ink, Modifier.weight(1f).semantics { heading() })
            ArrowButton(R.string.nivela_month_after, back = false, enabled = ago > 0) { ago-- }
        }
        // Con letra enorme los números no pueden salirse de su casilla
        val scale = LocalDensity.current.fontScale
        val style = NivelaType.axis.copy(fontSize = (14 * minOf(scale, 1.25f) / scale).sp, textAlign = TextAlign.Center)
        Row(Modifier.fillMaxWidth().padding(bottom = 4.dp).clearAndSetSemantics { }) {
            // Siete días seguidos del mes ya traen los nombres en el orden de este idioma
            for (i in 0 until WEEK) Text(dates.weekday(days[(i - empty).mod(WEEK)].noon), style.copy(fontSize = style.fontSize * 0.86f), colors.muted, Modifier.weight(1f), maxLines = 1)
        }
        for (week in (List<Day?>(empty) { null } + days).chunked(WEEK)) Row(Modifier.fillMaxWidth()) {
            for (day in week) {
                if (day == null) {
                    Spacer(Modifier.weight(1f))
                    continue
                }
                val chosen = day.fromMs in first.fromMs..last.fromMs
                val start = day.fromMs == first.fromMs
                val end = day.fromMs == last.fromMs
                val enabled = day.fromMs <= nowMs
                val spoken = dates.day(day.noon)
                Box(
                    Modifier.weight(1f).height(44.dp).padding(vertical = 2.dp)
                        .drawBehind {
                            if (!chosen || start && end) return@drawBehind
                            val half = size.width / 2
                            drawRect(colors.surfaceSubtle, Offset(if (start) half else 0f, 0f), Size(if (start || end) half else size.width, size.height))
                        }
                        .selectable(chosen, enabled, Role.Button) { onPick(day) }
                        .clearAndSetSemantics { contentDescription = spoken },
                    Alignment.Center,
                ) {
                    Box(Modifier.size(40.dp).clip(CircleShape).background(if (start || end) colors.accent else colors.accent.copy(alpha = 0f)), Alignment.Center) {
                        Text(
                            dates.dayOfMonth(day.noon), style.copy(fontWeight = if (chosen) FontWeight.SemiBold else FontWeight.Normal),
                            if (start || end) colors.onAccent else if (enabled) colors.ink else colors.muted.copy(alpha = 0.45f), maxLines = 1,
                        )
                    }
                }
            }
            repeat(WEEK - week.size) { Spacer(Modifier.weight(1f)) }
        }
    }
}
