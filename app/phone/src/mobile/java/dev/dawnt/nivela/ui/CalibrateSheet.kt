// SPDX-License-Identifier: GPL-3.0-or-later
package dev.dawnt.nivela.ui

import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import dev.dawnt.nivela.domain.EventKind
import dev.dawnt.nivela.domain.FingerCalibration
import dev.dawnt.nivela.domain.GlucoseUnit
import dev.dawnt.nivela.domain.MGDL_PER_MMOL
import dev.dawnt.nivela.domain.Trend
import dev.dawnt.nivela.domain.formatGlucose
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import tk.glucodata.R
import java.util.Locale
import kotlin.math.abs

/** Lo que tarda el motor en calcular, en otro hilo, es menos de un segundo. */
private const val CALIBRATION_TRIES = 20
private const val CALIBRATION_WAIT = 250L

/**
 * Calibrar mientras la glucosa cambia rápido compara dos momentos distintos: el sensor va unos minutos atrás.
 * Con [several] lo advierte: el motor calcula el ajuste de cada sensor con la misma medición, no de uno solo.
 */
@Composable
fun CalibrateSheet(state: DashboardState, nav: Nav, actions: NivelaActions, several: Boolean) = SheetFrame(stringResource(R.string.nivela_calibrate), nav, full = true) {
    val sensors = actions.sensors
    val colors = NivelaTheme.colors
    val browser = LocalUriHandler.current
    val keyboard = LocalSoftwareKeyboardController.current
    val scope = rememberCoroutineScope()
    val limits = requireNotNull(amountOf(EventKind.Fingerstick, state.unit))
    var moment by remember { mutableStateOf(Moment()) }
    var text by rememberSaveable { mutableStateOf("") }
    var error by rememberSaveable { mutableStateOf<Int?>(null) }
    var busy by remember { mutableStateOf(false) }
    var changes by remember { mutableIntStateOf(0) }
    var rules by remember { mutableStateOf(sensors.calibrationRules()) }
    var made by remember { mutableStateOf(sensors.calibrations()) }
    var deleting by rememberSaveable { mutableLongStateOf(0) }
    // El motor recalcula por su cuenta unos minutos después de cada medición
    LaunchedEffect(changes) {
        while (true) {
            made = sensors.calibrations()
            rules = sensors.calibrationRules()
            delay(2_000)
        }
    }
    LaunchedEffect(made) { sensors.calibrated() }
    val fast = moment.isNow && state.trend in setOf(Trend.DoubleUp, Trend.Up, Trend.Down, Trend.DoubleDown)
    val old = moment.isNow && (state.stale || state.fromHome)
    val value = decimal(text)?.takeIf { it in limits.limits }
    val done = stringResource(R.string.nivela_calibrated)

    fun calibrate(amount: Double) {
        // El motor guarda segundos
        val at = moment.ms(state.nowMs) / 1000 * 1000
        error = null
        if (!sensors.canCalibrate(at)) {
            error = R.string.nivela_calibrate_unsteady
            return
        }
        busy = true
        keyboard?.hide()
        scope.launch {
            val accepted = sensors.calibrate(amount, at)
            var tries = 0
            while (accepted && tries++ < CALIBRATION_TRIES && sensors.calibrations().none { it.timeMs == at }) delay(CALIBRATION_WAIT)
            busy = false
            changes++
            if (accepted && sensors.calibrations().any { it.timeMs == at }) {
                actions.addEvent(EventKind.Fingerstick, if (state.unit == GlucoseUnit.MmolL) amount * MGDL_PER_MMOL else amount, null, at)
                text = ""
                moment = Moment()
                nav.toast = Toast(done)
            } else {
                if (accepted) sensors.removeCalibration(at)
                error = R.string.nivela_calibrate_failed
            }
        }
    }

    Text(stringResource(if (several) R.string.nivela_calibrate_note_all else R.string.nivela_calibrate_note), NivelaType.body, colors.muted)
    AmountField(EventKind.Fingerstick, state.unit, limits, text) { text = it; error = null }
    val latest = state.latest
    if (moment.isNow && !old && latest != null) Text(stringResource(R.string.nivela_calibrate_sensor, formatGlucose(latest.mgdl, state.unit), state.unit.label), NivelaType.small, colors.muted, Modifier.padding(horizontal = 4.dp))
    MomentPicker(moment, state.nowMs) { moment = it; error = null }
    val problem = error ?: if (old) R.string.nivela_calibrate_old else if (fast) R.string.nivela_calibrate_fast else null
    if (problem != null) Text(stringResource(problem), NivelaType.label, colors.ink, Modifier.semantics { liveRegion = LiveRegionMode.Polite })
    WideButton(stringResource(R.string.nivela_calibrate_now), { value?.let(::calibrate) }, enabled = value != null && !fast && !old && !busy)

    Text(stringResource(R.string.nivela_calibrations), NivelaType.label, colors.ink, Modifier.padding(top = 4.dp).semantics { heading() })
    if (made.any { it.timeMs == deleting }) Ask(stringResource(R.string.nivela_calibration_delete), stringResource(R.string.nivela_calibration_delete_note), stringResource(R.string.nivela_delete), {
        sensors.removeCalibration(deleting)
        deleting = 0
        changes++
    }) { deleting = 0 }
    else if (made.isEmpty()) Text(stringResource(R.string.nivela_calibrations_none), NivelaType.small, colors.muted)
    else RowsCard(*made.map<FingerCalibration, @Composable () -> Unit> { { Made(it, state, several) { deleting = it.timeMs } } }.toTypedArray())
    RowsCard(
        {
            SwitchRow(R.drawable.nivela_ic_ruler, stringResource(R.string.nivela_calibration_on), stringResource(R.string.nivela_calibration_on_note), rules.on, { sensors.setCalibrationRules(rules.copy(on = it)); changes++ })
        },
        {
            SwitchRow(R.drawable.nivela_ic_history, stringResource(R.string.nivela_calibration_past), stringResource(R.string.nivela_calibration_past_note), rules.past, { sensors.setCalibrationRules(rules.copy(past = it)); changes++ }, enabled = rules.on)
        },
        {
            SwitchRow(R.drawable.nivela_ic_curve, stringResource(R.string.nivela_calibration_slope), stringResource(R.string.nivela_calibration_slope_note), rules.slope, { sensors.setCalibrationRules(rules.copy(slope = it)); changes++ }, enabled = rules.on)
        },
    )
    WideButton(stringResource(R.string.nivela_clarity_docs), { runCatching { browser.openUri("$APP_DOCS#calibrar") } }, primary = false)
}

@Composable
private fun Made(calibration: FingerCalibration, state: DashboardState, several: Boolean, onDelete: () -> Unit) {
    val moment = momentText()(calibration.timeMs, state.nowMs)
    val value = calibration.value?.let { "${number(it, state.unit)} ${state.unit.label}" }
    val lines = calibration.adjustments.map {
        val offset = number(abs(it.offset), state.unit)
        val slope = String.format(Locale.US, "%.2f", it.slope)
        val change = listOfNotNull(
            "× $slope".takeIf { slope != "1.00" },
            "${if (it.offset < 0) "−" else "+"} $offset".takeIf { slope == "1.00" || offset.toDouble() != 0.0 },
        ).joinToString(" ")
        if (several) "${it.sensor}: $change" else stringResource(R.string.nivela_calibration_change, change)
    }
    SettingRow(R.drawable.nivela_ic_drop, value ?: moment, (listOfNotNull(moment.takeIf { value != null }) + lines).joinToString("\n")) {
        RoundButton(R.drawable.nivela_ic_trash, "${stringResource(R.string.nivela_delete)}, $moment", NivelaTheme.colors.muted, onDelete)
    }
}

/** Ya viene en la unidad de la pantalla. */
private fun number(value: Double, unit: GlucoseUnit) = String.format(Locale.US, if (unit == GlucoseUnit.MmolL) "%.1f" else "%.0f", value)
