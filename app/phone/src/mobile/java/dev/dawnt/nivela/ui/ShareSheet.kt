// SPDX-License-Identifier: GPL-3.0-or-later
package dev.dawnt.nivela.ui

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.tween
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.unit.dp
import dev.dawnt.nivela.data.PeriodData
import dev.dawnt.nivela.data.ReportPeriod
import dev.dawnt.nivela.data.reportCsv
import dev.dawnt.nivela.data.reportInput
import dev.dawnt.nivela.data.reportNightscout
import dev.dawnt.nivela.domain.Day
import dev.dawnt.nivela.domain.recentDays
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import tk.glucodata.R
import uniffi.nivela_core.ReportProblem
import uniffi.nivela_core.reportPdf
import uniffi.nivela_core.reportText

private val QUICK = listOf(7, 14, 30, ReportPeriod.MOST_DAYS)

/** El reporte de unas fechas: las de Historial u otras, en PDF, en texto, en CSV o con el formato de Nightscout. */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun ShareSheet(state: DashboardState, nav: Nav, actions: NivelaActions) = SheetFrame(stringResource(R.string.nivela_share_title), nav) {
    val opened = nav.report ?: return@SheetFrame
    val colors = NivelaTheme.colors
    val context = LocalContext.current
    val dates = rememberDates()
    val scope = rememberCoroutineScope()
    var period by remember(opened) { mutableStateOf(opened) }
    /** El primer día de un periodo a medio elegir. */
    var anchor by remember(opened) { mutableStateOf<Day?>(null) }
    var choosing by remember(opened) { mutableStateOf(false) }
    var capped by remember(opened) { mutableStateOf(false) }
    var full by rememberSaveable { mutableStateOf(true) }
    var working by remember { mutableStateOf(false) }
    var problem by remember(period) { mutableStateOf<Int?>(null) }
    val spanish = stringResource(R.string.nivela_language) == "es"
    val phoneOnly = stringResource(R.string.nivela_report_phone_only)
    val header = listOf(R.string.nivela_csv_date, R.string.nivela_csv_time, R.string.nivela_csv_type, R.string.nivela_csv_value, R.string.nivela_unit, R.string.nivela_event_note).map { stringResource(it) }

    /** Junta los datos, arma el archivo y lo entrega; si algo falla, lo dice aquí mismo. */
    fun <T> prepare(compare: Boolean, make: (PeriodData) -> T, deliver: (T) -> Unit) {
        val asked = period
        working = true
        problem = null
        scope.launch {
            try {
                val data = actions.period(if (compare) asked.comparesFromMs() else asked.fromMs, asked.toMs)
                if (data.readings.none { it.timeMs >= asked.fromMs }) {
                    // Sin respuesta no se sabe si el servidor tiene esos días
                    problem = if (data.complete) R.string.nivela_report_empty else R.string.nivela_server_unreachable
                    return@launch
                }
                val made = withContext(Dispatchers.Default) { make(data) }
                nav.close()
                deliver(made)
                if (!data.complete) nav.toast = Toast(phoneOnly)
            } catch (_: ReportProblem.Empty) {
                problem = R.string.nivela_report_empty
            } catch (_: ReportProblem) {
                problem = R.string.nivela_report_failed
            } finally {
                working = false
            }
        }
    }
    fun input(data: PeriodData, full: Boolean) =
        reportInput(period, data.readings, data.events, state.unit, state.range, full, spanish, state.nowMs)

    Text(stringResource(R.string.nivela_share_note), NivelaType.small, colors.muted)
    Column {
        FlowRow(Modifier.fillMaxWidth().selectableGroup(), Arrangement.spacedBy(8.dp), Arrangement.spacedBy(8.dp)) {
            for (count in QUICK) {
                val recent = remember(count, state.nowMs / 60_000) { recentDays(state.nowMs, count).let { ReportPeriod(it.first(), it.last()) } }
                Choice(pluralStringResource(R.plurals.nivela_days, count, count), period == recent, !working) { period = recent; anchor = null; capped = false; choosing = false }
            }
        }
        Row(Modifier.fillMaxWidth().padding(top = 10.dp), Arrangement.spacedBy(10.dp)) {
            for ((name, day) in listOf(R.string.nivela_report_from to period.first, R.string.nivela_report_to to period.last)) {
                val open = stringResource(if (choosing) R.string.nivela_expanded else R.string.nivela_collapsed)
                Pressable(
                    { choosing = !choosing; anchor = null }, colors.surfaceSubtle, colors.ink, Modifier.weight(1f).semantics { stateDescription = open },
                    RoundedCornerShape(16.dp), Alignment.CenterStart, enabled = !working,
                ) {
                    Column(Modifier.heightIn(min = 54.dp).padding(horizontal = 16.dp, vertical = 9.dp), Arrangement.Center) {
                        Text(stringResource(name), NivelaType.axis, colors.muted)
                        Text(dates.day((day.fromMs + day.toMs) / 2), NivelaType.label, colors.ink)
                    }
                }
            }
        }
        AnimatedVisibility(choosing, enter = expandVertically(tween(260, easing = Motion.EaseOut)) + fadeIn(), exit = shrinkVertically(tween(200, easing = Motion.EaseOut)) + fadeOut()) {
            MonthCalendar(state.nowMs, period.first, period.last, dates, { day ->
                val from = anchor
                // El primer toque empieza un periodo nuevo y el segundo lo cierra, hacia cualquiera de los dos lados
                if (from == null) {
                    period = ReportPeriod(day, day)
                    anchor = day
                    capped = false
                } else {
                    val wanted = ReportPeriod(minOf(from, day, compareBy(Day::fromMs)), maxOf(from, day, compareBy(Day::fromMs)))
                    capped = wanted.days > ReportPeriod.MOST_DAYS
                    period = if (capped) wanted.capped(from) else wanted
                    anchor = null
                }
            }, Modifier.padding(top = 6.dp))
        }
        if (capped) Text(stringResource(R.string.nivela_report_most, ReportPeriod.MOST_DAYS), NivelaType.small, colors.muted, Modifier.padding(top = 8.dp).semantics { liveRegion = LiveRegionMode.Polite })
    }
    // De un solo día no hay patrones ni más curvas que enseñar
    if (period.days > 1) Column {
        Segmented(
            listOf(false to stringResource(R.string.nivela_report_brief), true to stringResource(R.string.nivela_report_full)), full, { full = it },
            stringResource(R.string.nivela_report_detail),
        )
        Text(
            stringResource(if (full) R.string.nivela_report_full_note else R.string.nivela_report_brief_note), NivelaType.small, colors.muted,
            Modifier.padding(start = 4.dp, top = 6.dp),
        )
    }
    problem?.let { Text(stringResource(it), NivelaType.smallStrong, colors.ink, Modifier.semantics { liveRegion = LiveRegionMode.Assertive }) }
    WideButton(stringResource(if (working) R.string.nivela_report_working else R.string.nivela_share_pdf), {
        val name = "${period.fileName}.pdf"
        prepare(compare = true, { reportPdf(input(it, full)) }) { pdf -> actions.shareFile(name, "application/pdf") { out -> out.write(pdf) } }
    }, enabled = !working)
    WideButton(stringResource(R.string.nivela_share_summary), {
        prepare(compare = true, { reportText(input(it, full = false)) }, actions::shareText)
    }, primary = false, enabled = !working)
    WideButton(stringResource(R.string.nivela_share_csv), {
        val name = "${period.fileName}.csv"
        prepare(
            compare = false,
            { data ->
                reportCsv(
                    data.readings, data.events, state.unit, header,
                    kinds = { context.getString(it?.label ?: R.string.nivela_csv_glucose) }, unitOf = { it.unitLabel(state.unit) },
                ).toByteArray()
            },
        ) { csv -> actions.shareFile(name, "text/csv") { out -> out.write(csv) } }
    }, primary = false, enabled = !working)
    WideButton(stringResource(R.string.nivela_share_nightscout), {
        val name = "${period.fileName}.json"
        prepare(compare = false, { reportNightscout(it.readings, it.events, state.nowMs).toByteArray() }) { json ->
            actions.shareFile(name, "application/json") { out -> out.write(json) }
        }
    }, primary = false, enabled = !working)
}
