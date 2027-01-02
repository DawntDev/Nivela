// SPDX-License-Identifier: GPL-3.0-or-later
package dev.dawnt.nivela.ui

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.annotation.StringRes
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.Saver
import androidx.compose.runtime.saveable.listSaver
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.LifecycleResumeEffect
import dev.dawnt.nivela.domain.PairProblem
import dev.dawnt.nivela.domain.PairStep
import dev.dawnt.nivela.domain.SensorFamily
import kotlinx.coroutines.launch
import tk.glucodata.NivelaBridge.Screen
import tk.glucodata.NivelaQr
import tk.glucodata.R

internal val PairStepSaver: Saver<PairStep?, Any> = listSaver({ it?.encode() ?: emptyList() }, PairStep::decode)

/** Abre la cámara para leer el código de una caja. Null si esta versión de la app no trae ningún escáner. */
@Composable
internal fun rememberSensorScanner(sensors: SensorActions, onCode: (String) -> Unit): (() -> Unit)? {
    val code by rememberUpdatedState(onCode)
    val prompt = stringResource(R.string.nivela_pair_scan_prompt)
    val contract = remember { NivelaQr.sensor() } ?: return null
    val launcher = rememberLauncherForActivityResult(contract) { text: String? -> if (text != null) code(text) }
    return { sensors.scan({ text -> if (text != null) code(text) }) { launcher.launch(prompt) } }
}

/** Lo que falta para terminar de emparejar, de una pregunta en una. */
@Composable
internal fun PairSteps(step: PairStep?, nav: Nav, actions: NivelaActions, scan: (() -> Unit)?, reset: Boolean, onReset: (Boolean) -> Unit, onStep: (PairStep?) -> Unit) {
    val sensors = actions.sensors
    // Cerrar la hoja a medias no deja un sensor que nunca se conectará
    DisposableEffect(step?.pending) {
        val name = step?.pending
        val undo = name?.let { { sensors.cancelPairing(it) } }
        nav.leaving = undo
        onDispose { if (nav.leaving === undo) nav.leaving = null }
    }
    SheetFrame(stringResource(R.string.nivela_pair_title), nav) {
        when (step) {
            null, PairStep.Activated -> Touch(step != null, sensors, onStep)
            is PairStep.Model -> Model(step) { onStep(sensors.pairModel(step.name, it)) }
            is PairStep.Transmitter -> Transmitter(reset, onReset, scan)
            is PairStep.Account -> Account(step, sensors, onStep)
            is PairStep.Done -> Done(step, nav)
            is PairStep.Meter -> Meter(step, nav)
            is PairStep.Failed -> Failed(step.problem, nav, actions, scan, onStep)
        }
    }
}

@Composable
private fun Title(text: String, note: String) {
    val colors = NivelaTheme.colors
    Column(Modifier.semantics { liveRegion = LiveRegionMode.Polite }, Arrangement.spacedBy(6.dp)) {
        Text(text, NivelaType.title, colors.ink, Modifier.semantics { heading() })
        Text(note, NivelaType.body, colors.muted)
    }
}

/** Espera a que se acerque el teléfono al sensor. */
@Composable
private fun ColumnScope.Touch(again: Boolean, sensors: SensorActions, onStep: (PairStep?) -> Unit) {
    var state by remember { mutableStateOf(sensors.nfc()) }
    ListenNfc(sensors, onStep) { state = it }
    when (state) {
        NfcState.Ready ->
            if (again) Title(stringResource(R.string.nivela_pair_activated), stringResource(R.string.nivela_pair_activated_note))
            else Title(stringResource(R.string.nivela_pair_touch), stringResource(R.string.nivela_pair_touch_note))
        NfcState.Off -> {
            Title(stringResource(R.string.nivela_pair_nfc_off), stringResource(R.string.nivela_pair_nfc_off_note))
            WideButton(stringResource(R.string.nivela_pair_nfc_turn_on), sensors::nfcSettings)
        }
        NfcState.Missing -> Title(stringResource(R.string.nivela_pair_nfc_missing), stringResource(R.string.nivela_pair_nfc_missing_note))
    }
}

/** Solo escucha con la hoja delante: en otra parte, acercar un sensor sigue abriendo la pantalla de siempre. */
@Composable
private fun ListenNfc(sensors: SensorActions, onStep: (PairStep?) -> Unit, onState: (NfcState) -> Unit = {}) {
    val found by rememberUpdatedState(onStep)
    LifecycleResumeEffect(Unit) {
        onState(sensors.nfc())
        sensors.listenNfc { found(it) }
        onPauseOrDispose { sensors.listenNfc(null) }
    }
}

private enum class SibionicsModel(@param:StringRes val label: Int, @param:StringRes val note: Int) {
    Europe(R.string.nivela_sibionics_europe, R.string.nivela_sibionics_europe_note),
    Hematonix(R.string.nivela_sibionics_hematonix, R.string.nivela_sibionics_hematonix_note),
    China(R.string.nivela_sibionics_china, R.string.nivela_sibionics_china_note),
    TwoParts(R.string.nivela_sibionics_two, R.string.nivela_sibionics_two_note),
}

@Composable
private fun Model(step: PairStep.Model, onPick: (Int) -> Unit) {
    var chosen by rememberSaveable { mutableStateOf(SibionicsModel.entries.getOrElse(step.chosen) { SibionicsModel.Europe }) }
    Title(stringResource(R.string.nivela_sibionics_title), stringResource(R.string.nivela_sibionics_note))
    Options(SibionicsModel.entries, chosen, { stringResource(it.label) }) { chosen = it }
    Text(stringResource(chosen.note), NivelaType.small, NivelaTheme.colors.muted)
    WideButton(stringResource(R.string.nivela_continue), { onPick(chosen.ordinal) })
}

@Composable
private fun Transmitter(reset: Boolean, onReset: (Boolean) -> Unit, scan: (() -> Unit)?) {
    Title(stringResource(R.string.nivela_transmitter_title), stringResource(R.string.nivela_transmitter_note))
    SwitchRow(R.drawable.nivela_ic_history, stringResource(R.string.nivela_transmitter_used), stringResource(R.string.nivela_transmitter_used_note), reset, onReset)
    WideButton(stringResource(R.string.nivela_transmitter_scan), { scan?.invoke() }, icon = R.drawable.nivela_ic_scan)
}

/** El GS3 recuerda con qué cuenta se usó. Si es nuevo, el número da igual. */
@Composable
private fun Account(step: PairStep.Account, sensors: SensorActions, onStep: (PairStep?) -> Unit) {
    val scope = rememberCoroutineScope()
    val colors = NivelaTheme.colors
    var id by rememberSaveable { mutableStateOf(step.id.takeIf { it > 0 }?.toString().orEmpty()) }
    var email by rememberSaveable { mutableStateOf("") }
    // No se guarda si Android cierra la app
    var password by remember { mutableStateOf("") }
    var busy by remember { mutableStateOf(false) }
    var error by rememberSaveable { mutableStateOf<Int?>(null) }
    val number = id.toLongOrNull()
    Title(stringResource(R.string.nivela_gs3_title), stringResource(R.string.nivela_gs3_note))
    Field(stringResource(R.string.nivela_gs3_number), id, { new -> id = new.filter(Char::isDigit).take(19) }, "0", keyboard = KeyboardOptions(keyboardType = KeyboardType.Number))
    WideButton(stringResource(if (number == null || number == 0L) R.string.nivela_gs3_without else R.string.nivela_continue), { onStep(sensors.pairAccount(step.name, number ?: 0)) }, enabled = !busy)
    Text(stringResource(R.string.nivela_gs3_find), NivelaType.label, colors.ink, Modifier.padding(top = 4.dp).semantics { heading() })
    Text(stringResource(R.string.nivela_gs3_find_note), NivelaType.small, colors.muted)
    Field(stringResource(R.string.nivela_gs3_email), email, { email = it.take(255); error = null }, "", keyboard = KeyboardOptions(keyboardType = KeyboardType.Email, autoCorrectEnabled = false, imeAction = ImeAction.Next))
    Field(
        stringResource(R.string.nivela_gs3_password), password, { password = it.take(36); error = null }, "",
        keyboard = KeyboardOptions(keyboardType = KeyboardType.Password, imeAction = ImeAction.Done), transformation = PasswordVisualTransformation(),
    )
    error?.let { Text(stringResource(it), NivelaType.smallStrong, colors.zones.veryHigh, Modifier.semantics { liveRegion = LiveRegionMode.Polite }) }
    WideButton(stringResource(if (busy) R.string.nivela_gs3_busy else R.string.nivela_gs3_get), {
        busy = true
        error = null
        scope.launch {
            val found = sensors.sibionicsAccount(email.trim(), password)
            busy = false
            if (found == null) error = R.string.nivela_gs3_failed else { id = "$found"; password = "" }
        }
    }, primary = false, enabled = !busy && email.length >= 3 && password.length >= 3)
}

@Composable
private fun Done(step: PairStep.Done, nav: Nav) {
    Title(
        stringResource(R.string.nivela_pair_done, step.family.label),
        listOfNotNull(
            step.name,
            stringResource(
                when (step.family) {
                    SensorFamily.Dexcom -> R.string.nivela_pair_done_dexcom
                    SensorFamily.AccuChek -> R.string.nivela_pair_done_accu
                    else -> R.string.nivela_pair_done_note
                },
            ),
            if (step.waitMinutes > 0) stringResource(R.string.nivela_pair_done_wait, step.waitMinutes) else null,
        ).joinToString("\n"),
    )
    WideButton(stringResource(R.string.nivela_ready), nav::close)
}

@Composable
private fun Meter(step: PairStep.Meter, nav: Nav) {
    Title(stringResource(R.string.nivela_pair_meter), listOf(step.name, stringResource(R.string.nivela_pair_meter_note)).filter(String::isNotEmpty).joinToString("\n"))
    WideButton(stringResource(R.string.nivela_ready), nav::close)
}

/** Lo que falló al acercar el teléfono se vuelve a intentar acercándolo otra vez. */
@Composable
private fun Failed(problem: PairProblem, nav: Nav, actions: NivelaActions, scan: (() -> Unit)?, onStep: (PairStep?) -> Unit) {
    val touched = problem !in setOf(PairProblem.UnknownCode, PairProblem.NotTransmitter, PairProblem.NoRoom, PairProblem.NotAdded, PairProblem.DexcomByCode)
    if (touched) ListenNfc(actions.sensors, onStep)
    Title(stringResource(problem.title), stringResource(problem.note))
    when (problem) {
        PairProblem.Library, PairProblem.NoAccount, PairProblem.WrongAccount ->
            WideButton(stringResource(R.string.nivela_open_classic), { nav.close(); actions.open(Screen.Classic) })
        else -> if (!touched && scan != null) WideButton(stringResource(R.string.nivela_link_scan_again), { onStep(null); scan() }, icon = R.drawable.nivela_ic_scan)
    }
}

@get:StringRes
private val PairProblem.title: Int
    get() = when (this) {
        PairProblem.UnknownCode -> R.string.nivela_pair_unknown_code
        PairProblem.NotTransmitter -> R.string.nivela_pair_not_transmitter
        PairProblem.NoRoom -> R.string.nivela_pair_no_meter
        PairProblem.NotAdded -> R.string.nivela_pair_not_added
        PairProblem.ScanAgain, PairProblem.NotLibre -> R.string.nivela_pair_scan_failed
        PairProblem.Ended -> R.string.nivela_sensor_ended
        PairProblem.Replace -> R.string.nivela_pair_replace
        PairProblem.TryLater -> R.string.nivela_pair_later
        PairProblem.NotActivated -> R.string.nivela_pair_not_activated
        PairProblem.NoAccount, PairProblem.WrongAccount -> R.string.nivela_pair_account
        PairProblem.Unsupported -> R.string.nivela_pair_unsupported
        PairProblem.Library -> R.string.nivela_pair_library
        PairProblem.DexcomByCode -> R.string.nivela_pair_dexcom
    }

@get:StringRes
private val PairProblem.note: Int
    get() = when (this) {
        PairProblem.UnknownCode -> R.string.nivela_pair_unknown_code_note
        PairProblem.NotTransmitter -> R.string.nivela_pair_not_transmitter_note
        PairProblem.NoRoom -> R.string.nivela_pair_no_meter_note
        PairProblem.NotAdded -> R.string.nivela_pair_not_added_note
        PairProblem.ScanAgain -> R.string.nivela_pair_scan_failed_note
        PairProblem.NotLibre -> R.string.nivela_pair_not_libre_note
        PairProblem.Ended -> R.string.nivela_pair_ended_note
        PairProblem.Replace -> R.string.nivela_pair_replace_note
        PairProblem.TryLater -> R.string.nivela_pair_later_note
        PairProblem.NotActivated -> R.string.nivela_pair_scan_failed_note
        PairProblem.NoAccount -> R.string.nivela_pair_no_account_note
        PairProblem.WrongAccount -> R.string.nivela_pair_wrong_account_note
        PairProblem.Unsupported -> R.string.nivela_pair_unsupported_note
        PairProblem.Library -> R.string.nivela_pair_library_note
        PairProblem.DexcomByCode -> R.string.nivela_pair_dexcom_note
    }
