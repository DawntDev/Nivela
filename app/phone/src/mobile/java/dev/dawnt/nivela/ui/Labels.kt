// SPDX-License-Identifier: GPL-3.0-or-later
package dev.dawnt.nivela.ui

import android.content.Context
import android.text.format.DateFormat
import androidx.annotation.StringRes
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.core.os.ConfigurationCompat
import dev.dawnt.nivela.domain.DiaryEvent
import dev.dawnt.nivela.domain.EventKind
import dev.dawnt.nivela.domain.GlucoseUnit
import dev.dawnt.nivela.domain.GlucoseZone
import dev.dawnt.nivela.domain.Trend
import dev.dawnt.nivela.domain.formatDelta
import dev.dawnt.nivela.domain.formatGlucose
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import tk.glucodata.R

@get:StringRes
val GlucoseZone.label: Int
    get() = when (this) {
        GlucoseZone.VeryLow -> R.string.nivela_zone_very_low
        GlucoseZone.Low -> R.string.nivela_zone_low
        GlucoseZone.InRange -> R.string.nivela_zone_in_range
        GlucoseZone.High -> R.string.nivela_zone_high
        GlucoseZone.VeryHigh -> R.string.nivela_zone_very_high
    }

@get:StringRes
val Trend.label: Int
    get() = when (this) {
        Trend.DoubleUp -> R.string.nivela_trend_double_up
        Trend.Up -> R.string.nivela_trend_up
        Trend.SlightUp -> R.string.nivela_trend_slight_up
        Trend.Flat -> R.string.nivela_trend_flat
        Trend.SlightDown -> R.string.nivela_trend_slight_down
        Trend.Down -> R.string.nivela_trend_down
        Trend.DoubleDown -> R.string.nivela_trend_double_down
        Trend.None -> R.string.nivela_trend_none
    }

/** "En rango, estable", o solo la zona si no hay tendencia. */
@Composable
fun stateText(zone: GlucoseZone, trend: Trend): String {
    val name = stringResource(zone.label)
    return if (trend == Trend.None) name else stringResource(R.string.nivela_state_with_trend, name, stringResource(trend.label))
}

@Composable
fun ageText(timeMs: Long, nowMs: Long): String {
    val minutes = ((nowMs - timeMs) / 60_000).coerceAtLeast(0).toInt()
    return when {
        minutes < 1 -> stringResource(R.string.nivela_now)
        minutes < 60 -> stringResource(R.string.nivela_minutes_ago, minutes)
        minutes < 24 * 60 -> stringResource(R.string.nivela_hours_ago, minutes / 60)
        else -> stringResource(R.string.nivela_days_ago, minutes / (24 * 60))
    }
}

/** «5 d 3 h» o, con menos de un día, «3 h 20 min». */
fun Context.spanText(ms: Long): String {
    val minutes = (ms.coerceAtLeast(0) / 60_000).toInt()
    return if (minutes < 24 * 60) durationText(minutes) else getString(R.string.nivela_days_hours, minutes / (24 * 60), minutes / 60 % 24)
}

@Composable
fun deltaText(deltaMgdl: Double?, unit: GlucoseUnit): String = when (deltaMgdl) {
    null -> stringResource(R.string.nivela_unknown)
    else -> formatDelta(deltaMgdl, unit) ?: stringResource(R.string.nivela_no_change)
}

fun String.sentence() = replaceFirstChar { it.uppercase() }

/** Hora del reloj, en 12 o 24 horas según el teléfono. */
class Clock(is24: Boolean, locale: Locale) {
    private val time = SimpleDateFormat(if (is24) "HH:mm" else "h:mm a", locale)
    fun time(ms: Long): String = time.format(Date(ms))
}

@Composable
fun rememberClock(): Clock {
    val context = LocalContext.current
    val locale = ConfigurationCompat.getLocales(LocalConfiguration.current)[0] ?: Locale.getDefault()
    val is24 = DateFormat.is24HourFormat(context)
    return remember(is24, locale) { Clock(is24, locale) }
}

/** «29 dic», «lun 29 dic» y «lun», en el orden de cada idioma. */
class Dates(private val locale: Locale) {
    private fun format(skeleton: String) = SimpleDateFormat(DateFormat.getBestDateTimePattern(locale, skeleton), locale)
    private val long = format("EEEdMMM")
    private val weekday = SimpleDateFormat("EEE", locale)
    private val short = format("dMMM")
    private val dayOfMonth = SimpleDateFormat("d", locale)
    private val month = format("LLLLyyyy")
    fun dayOfMonth(ms: Long): String = dayOfMonth.format(Date(ms))
    fun month(ms: Long): String = month.format(Date(ms))
    fun date(ms: Long): String = short.format(Date(ms))
    fun day(ms: Long): String = long.format(Date(ms))
    fun weekday(ms: Long): String = weekday.format(Date(ms)).trimEnd('.')
}

/** Horas para la gráfica: con varios días a la vista, la hora sola no dice cuál. */
class ChartTimes(private val clock: Clock, private val dates: Dates, val days: Boolean) {
    /** Al pie: la hora, o el día en su medianoche. */
    fun axis(ms: Long): String = if (days) dates.weekday(ms) else clock.time(ms)

    /** La de una lectura señalada. */
    fun moment(ms: Long): String = if (days) "${dates.weekday(ms)} ${clock.time(ms)}" else clock.time(ms)
}

@Composable
fun rememberDates(): Dates {
    val locale = ConfigurationCompat.getLocales(LocalConfiguration.current)[0] ?: Locale.getDefault()
    return remember(locale) { Dates(locale) }
}

@get:StringRes
val EventKind.label: Int
    get() = when (this) {
        EventKind.Carbs -> R.string.nivela_event_carbs
        EventKind.Insulin -> R.string.nivela_event_insulin
        EventKind.Exercise -> R.string.nivela_event_exercise
        EventKind.Fingerstick -> R.string.nivela_event_fingerstick
        EventKind.Note -> R.string.nivela_event_note
    }

fun EventKind.unitLabel(unit: GlucoseUnit): String = when (this) {
    EventKind.Carbs -> "g"
    EventKind.Insulin -> "U"
    EventKind.Exercise -> "min"
    EventKind.Fingerstick -> unit.label
    EventKind.Note -> ""
}

/** 4 y no 4.0; 0.5 tal cual. */
fun plain(value: Double): String = String.format(Locale.US, "%.1f", value).removeSuffix(".0")

/** «Café, 20 g». */
fun Context.eventText(event: DiaryEvent, unit: GlucoseUnit): String {
    val name = event.name ?: getString(event.kind.label)
    val amount = event.amount ?: return name
    val number = if (event.kind == EventKind.Fingerstick) formatGlucose(amount, unit) else plain(amount)
    return getString(R.string.nivela_event_amount, name, "$number ${event.kind.unitLabel(unit)}".trim())
}
