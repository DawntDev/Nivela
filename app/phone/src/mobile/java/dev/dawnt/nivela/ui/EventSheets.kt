// SPDX-License-Identifier: GPL-3.0-or-later
package dev.dawnt.nivela.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.snapping.rememberSnapFlingBehavior
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.ProgressBarRangeInfo
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.progressBarRangeInfo
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.setProgress
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import dev.dawnt.nivela.domain.DiaryEvent
import dev.dawnt.nivela.domain.EventKind
import dev.dawnt.nivela.domain.GlucoseUnit
import dev.dawnt.nivela.domain.MGDL_PER_MMOL
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.temporal.ChronoUnit
import kotlin.math.abs
import kotlin.math.roundToInt
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.launch
import tk.glucodata.R

/** Cuándo fue lo que se registra: hace [agoMinutes], o a una hora elegida. */
data class Moment(val agoMinutes: Int = 0, val atMs: Long? = null) {
    fun ms(nowMs: Long): Long = atMs ?: (nowMs - agoMinutes * 60_000L)
    val isNow get() = atMs == null && agoMinutes == 0
}

private val AGO = listOf(0, 15, 30, 60)

/** Lo que la rueda deja elegir hacia atrás. */
private const val DAYS_BACK = 30

/** «Ahora», hace un rato o la hora exacta. Por si se olvidó registrarlo. */
@Composable
fun MomentPicker(moment: Moment, nowMs: Long, onChange: (Moment) -> Unit) {
    val exact = stringResource(R.string.nivela_when_other)
    val names = AGO.associateWith {
        when {
            it == 0 -> stringResource(R.string.nivela_when_now)
            it < 60 -> stringResource(R.string.nivela_minutes_ago, it).sentence()
            else -> stringResource(R.string.nivela_hours_ago, it / 60).sentence()
        }
    }
    Text(stringResource(R.string.nivela_when), NivelaType.label, NivelaTheme.colors.ink, Modifier.semantics { heading() })
    Options(AGO + null, if (moment.atMs == null) moment.agoMinutes else null, { if (it == null) exact else names.getValue(it) }) {
        onChange(if (it == null) Moment(atMs = moment.ms(nowMs)) else Moment(it))
    }
    if (moment.atMs != null) TimeWheels(moment.atMs, nowMs) { onChange(Moment(atMs = it)) }
}

/** La hora en los avisos: vacía si fue ahora. */
@Composable
fun momentText(): (Long, Long) -> String {
    val clock = rememberClock()
    val dates = rememberDates()
    return { ms, nowMs -> if (sameDay(ms, nowMs)) clock.time(ms) else "${dates.day(ms)}, ${clock.time(ms)}" }
}

private fun sameDay(a: Long, b: Long) = dayOf(a) == dayOf(b)
private fun dayOf(ms: Long): LocalDate = Instant.ofEpochMilli(ms).atZone(ZoneId.systemDefault()).toLocalDate()

/** Día, hora y minuto. Nunca después de ahora: si se pasa, la rueda vuelve. */
@Composable
fun TimeWheels(timeMs: Long, nowMs: Long, onChange: (Long) -> Unit) {
    val colors = NivelaTheme.colors
    val dates = rememberDates()
    val clock = rememberClock()
    val zone = ZoneId.systemDefault()
    val at = Instant.ofEpochMilli(timeMs).atZone(zone)
    val today = dayOf(nowMs)
    // Al corregir uno más viejo, su día también tiene que estar
    val back = remember { maxOf(DAYS_BACK, ChronoUnit.DAYS.between(dayOf(timeMs), today).toInt()) }
    val first = today.minusDays(back.toLong())
    fun set(day: LocalDate = at.toLocalDate(), hour: Int = at.hour, minute: Int = at.minute) {
        val new = day.atTime(hour, minute).atZone(zone).toInstant().toEpochMilli()
        // El minuto de ahora ya empezó: cuenta como ahora
        onChange(if (new / 60_000 == timeMs / 60_000) timeMs else minOf(new, nowMs))
    }
    val noon = { day: LocalDate -> day.atTime(12, 0).atZone(zone).toInstant().toEpochMilli() }
    val todayText = stringResource(R.string.nivela_today).sentence()
    val yesterday = stringResource(R.string.nivela_yesterday)
    val hourText = { hour: Int ->
        // «8 p. m.» o «20», según el teléfono: la hora en punto sin sus minutos
        clock.time(today.atTime(hour, 0).atZone(zone).toInstant().toEpochMilli()).replace(Regex("[:.]00"), "")
    }
    Box(Modifier.fillMaxWidth(), Alignment.Center) {
        Box(Modifier.fillMaxWidth().height(WheelRow).background(colors.surfaceSubtle, RoundedCornerShape(14.dp)))
        Row(Modifier.fillMaxWidth()) {
            Wheel(back + 1, ChronoUnit.DAYS.between(first, at.toLocalDate()).toInt(), stringResource(R.string.nivela_wheel_day), { set(day = first.plusDays(it.toLong())) }, Modifier.weight(1.4f)) {
                when (it) {
                    back -> todayText
                    back - 1 -> yesterday
                    else -> dates.day(noon(first.plusDays(it.toLong())))
                }
            }
            Wheel(24, at.hour, stringResource(R.string.nivela_wheel_hour), { set(hour = it) }, Modifier.weight(1f), hourText)
            Wheel(60, at.minute, stringResource(R.string.nivela_wheel_minute), { set(minute = it) }, Modifier.weight(0.7f)) { it.toString().padStart(2, '0') }
        }
    }
}

private val WheelRow = 44.dp
private const val WHEEL_ROWS = 3

/** Una rueda de opciones: la del centro es la elegida. Con lector de pantalla es un control que sube y baja. */
@Composable
private fun Wheel(count: Int, selected: Int, label: String, onSelect: (Int) -> Unit, modifier: Modifier, text: (Int) -> String) {
    val colors = NivelaTheme.colors
    val list = rememberLazyListState(selected)
    val scope = rememberCoroutineScope()
    val current by rememberUpdatedState(selected)
    val select by rememberUpdatedState(onSelect)
    val row = with(LocalDensity.current) { WheelRow.toPx() }
    val middle by remember { derivedStateOf { list.firstVisibleItemIndex + (list.firstVisibleItemScrollOffset / row).roundToInt() } }
    LaunchedEffect(selected) { if (!list.isScrollInProgress && middle != selected) list.animateScrollToItem(selected) }
    LaunchedEffect(Unit) {
        var moved = false
        snapshotFlow { list.isScrollInProgress }.filter { moving -> (moved && !moving).also { if (moving) moved = true } }.collect {
            moved = false
            val stopped = middle
            if (stopped == current) return@collect
            select(stopped)
            // Si no se aceptó, por ser una hora que no ha llegado, vuelve a donde estaba
            repeat(2) { withFrameNanos { } }
            if (current != middle) list.animateScrollToItem(current)
        }
    }
    val spoken = text(selected)
    LazyColumn(
        // Aparte de la hoja, que junta en uno lo que no lo esté
        modifier.height(WheelRow * WHEEL_ROWS).semantics(mergeDescendants = true) { }.clearAndSetSemantics {
            contentDescription = label
            stateDescription = spoken
            progressBarRangeInfo = ProgressBarRangeInfo(selected.toFloat(), 0f..(count - 1).toFloat(), maxOf(0, count - 2))
            setProgress { value -> select(value.roundToInt().coerceIn(0, count - 1)); true }
        },
        list, PaddingValues(vertical = WheelRow), flingBehavior = rememberSnapFlingBehavior(list),
    ) {
        items(count) { i ->
            Box(Modifier.fillMaxWidth().height(WheelRow).blockTouches { scope.launch { list.animateScrollToItem(i) } }, Alignment.Center) {
                val near = i == middle
                Text(
                    text(i), (if (near) NivelaType.label else NivelaType.body).copy(textAlign = TextAlign.Center, fontFeatureSettings = "tnum"), if (near) colors.ink else colors.muted,
                    Modifier.graphicsLayer { alpha = if (abs(i - middle) > 1) 0.4f else 1f }, maxLines = 1,
                )
            }
        }
    }
}

/** Cantidad con − y +, en la unidad en que se escribe. */
@Composable
internal fun AmountField(kind: EventKind, unit: GlucoseUnit, rules: Amount, text: String, onText: (String) -> Unit) {
    val colors = NivelaTheme.colors
    val change = { by: Double -> onText(plain(((decimal(text) ?: rules.start) + by).coerceIn(rules.limits))) }
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        RoundButton(R.drawable.nivela_ic_minus, stringResource(R.string.nivela_less), colors.ink, { change(-rules.step) }, background = colors.surfaceSubtle)
        Field(
            "${stringResource(kind.label)} (${kind.unitLabel(unit)})", text,
            { new -> onText(new.filter { it.isDigit() || it == '.' || it == ',' }.take(5)) }, "0", Modifier.weight(1f),
            KeyboardOptions(keyboardType = KeyboardType.Decimal),
        )
        RoundButton(R.drawable.nivela_ic_plus, stringResource(R.string.nivela_more), colors.ink, { change(rules.step) }, background = colors.surfaceSubtle)
    }
}

/** «Arroz (1 × 150 g)»: al cambiar los gramos de carbohidratos, la porción ya no es esa. */
private val PORTION = Regex(""" \([^()]*(g|ml)\)$""")

internal fun DiaryEvent.corrected(amount: Double?, timeMs: Long, note: String?): DiaryEvent = copy(
    amount = amount, timeMs = timeMs,
    name = if (kind == EventKind.Note) note else if (kind == EventKind.Carbs && amount != this.amount) name?.replace(PORTION, "") else name,
)

/** Un registro: cuánto fue y cuándo, para corregirlo o borrarlo. */
@Composable
fun EventSheet(ui: NivelaUi, state: DashboardState, nav: Nav, actions: NivelaActions) {
    val colors = NivelaTheme.colors
    val context = LocalContext.current
    // Al borrarlo desaparece antes de que la hoja termine de bajar
    val current = ui.events.firstOrNull { it.id == nav.event }
    var last by remember(nav.event) { mutableStateOf(current) }
    if (current != null && last == null) last = current
    val event = last ?: return SheetFrame(stringResource(R.string.nivela_log), nav) { }
    val deleted = stringResource(R.string.nivela_food_deleted)
    val saved = stringResource(R.string.nivela_event_saved)
    val describe = momentText()
    val rules = amountOf(event.kind, state.unit)
    val mmol = event.kind == EventKind.Fingerstick && state.unit == GlucoseUnit.MmolL
    val before = remember(event.id) { event.amount?.let { plain(if (mmol) it / MGDL_PER_MMOL else it) }.orEmpty() }
    var text by rememberSaveable(event.id) { mutableStateOf(if (rules == null) event.name.orEmpty() else before) }
    var timeMs by rememberSaveable(event.id) { mutableLongStateOf(event.timeMs) }
    val value = decimal(text)
    // Lo que ya tenía vale aunque hoy no se pudiera escribir, como una comida sin carbohidratos
    val valid = if (rules == null) text.isNotBlank() else text == before || value != null && value in rules.limits
    val changed = timeMs != event.timeMs || text != (if (rules == null) event.name.orEmpty() else before)

    SheetFrame(stringResource(event.kind.label), nav) {
        if (rules != null) {
            event.name?.let { Text(it, NivelaType.body, colors.muted) }
            AmountField(event.kind, state.unit, rules, text) { text = it }
        } else Field(stringResource(R.string.nivela_event_note), text, { text = it.take(200) }, stringResource(R.string.nivela_note_hint))
        Column {
            Text(stringResource(R.string.nivela_when), NivelaType.label, colors.ink, Modifier.padding(bottom = 6.dp).semantics { heading() })
            TimeWheels(timeMs, state.nowMs) { timeMs = it }
        }
        WideButton(stringResource(R.string.nivela_save), {
            val amount = if (rules == null || text == before) event.amount else if (mmol) value!! * MGDL_PER_MMOL else value
            val new = event.corrected(amount, timeMs, text.trim())
            actions.saveEvent(new)
            nav.close()
            nav.toast = Toast(saved.format("${context.eventText(new, state.unit)}, ${describe(new.timeMs, state.nowMs)}")) { actions.saveEvent(event) }
        }, enabled = valid && changed)
        WideButton(stringResource(R.string.nivela_food_delete), {
            actions.removeEvent(event.id)
            nav.close()
            nav.toast = Toast(deleted.format(context.eventText(event, state.unit))) { actions.saveEvent(event) }
        }, primary = false, icon = R.drawable.nivela_ic_trash)
    }
}
