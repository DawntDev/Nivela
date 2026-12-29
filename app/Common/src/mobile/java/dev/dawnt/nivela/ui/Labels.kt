// SPDX-License-Identifier: GPL-3.0-or-later
package dev.dawnt.nivela.ui

import android.text.format.DateFormat
import androidx.annotation.StringRes
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.core.os.ConfigurationCompat
import dev.dawnt.nivela.domain.GlucoseUnit
import dev.dawnt.nivela.domain.GlucoseZone
import dev.dawnt.nivela.domain.Trend
import dev.dawnt.nivela.domain.formatDelta
import tk.glucodata.R
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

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
