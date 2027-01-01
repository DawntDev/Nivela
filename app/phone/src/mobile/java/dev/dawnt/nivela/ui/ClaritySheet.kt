// SPDX-License-Identifier: GPL-3.0-or-later
package dev.dawnt.nivela.ui

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import dev.dawnt.nivela.data.CLARITY_BACKFILL_MS
import dev.dawnt.nivela.data.ClarityProblem
import dev.dawnt.nivela.data.ClarityState
import dev.dawnt.nivela.data.Settings
import tk.glucodata.R

/** De dónde sale el archivo de claves y qué llega a Clarity. */
private const val CLARITY_DOCS = "https://dawntdev.github.io/nivela/app/#clarity"

private val ClarityProblem.message: Int
    get() = when (this) {
        ClarityProblem.MissingKeys -> R.string.nivela_clarity_no_keys
        ClarityProblem.BadKeys -> R.string.nivela_clarity_bad_keys
        ClarityProblem.SignedOut -> R.string.nivela_clarity_signed_out
        ClarityProblem.Login -> R.string.nivela_clarity_login_failed
        ClarityProblem.Offline -> R.string.nivela_clarity_offline
        ClarityProblem.Rejected -> R.string.nivela_clarity_rejected
        ClarityProblem.Changed -> R.string.nivela_clarity_changed
        ClarityProblem.Storage -> R.string.nivela_clarity_storage
    }

/** La primera vez fija desde cuándo se sube; apagar y encender no vuelve a mandar nada ni deja huecos. */
internal fun Settings.withClarity(on: Boolean, nowMs: Long): Settings =
    copy(clarity = on, claritySinceMs = if (on && claritySinceMs == 0L) nowMs - CLARITY_BACKFILL_MS else claritySinceMs)

/** Subir las lecturas a la cuenta de Dexcom Clarity. Hace falta la cuenta y, si la app se compiló sin claves, también el archivo. */
@Composable
fun ClaritySheet(ui: NivelaUi, nowMs: Long, nav: Nav, actions: NivelaActions) = SheetFrame(stringResource(R.string.nivela_clarity), nav) {
    val colors = NivelaTheme.colors
    val state = ui.clarity
    val ready = state.hasKeys && state.signedIn
    val browser = LocalUriHandler.current
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { file -> file?.let(actions::clarityKeys) }
    val choose = { picker.launch(arrayOf("*/*")) }

    Text(stringResource(if (state.bundledKeys) R.string.nivela_clarity_intro_ready else R.string.nivela_clarity_intro), NivelaType.body, colors.ink)
    val keys: @Composable () -> Unit = {
        SettingRow(R.drawable.nivela_ic_link, stringResource(R.string.nivela_clarity_keys), stringResource(if (state.hasKeys) R.string.nivela_clarity_keys_ok else R.string.nivela_clarity_keys_note)) {
            SmallButton(stringResource(if (state.hasKeys) R.string.nivela_change else R.string.nivela_clarity_choose), choose)
        }
    }
    RowsCard(
        *(if (state.bundledKeys) emptyArray() else arrayOf(keys)),
        {
            SettingRow(R.drawable.nivela_ic_phone, stringResource(R.string.nivela_clarity_account), stringResource(if (state.signedIn) R.string.nivela_connected else R.string.nivela_clarity_account_note)) {
                if (state.signedIn) SmallButton(stringResource(R.string.nivela_clarity_sign_out), actions::clarityLogout)
                else SmallButton(stringResource(R.string.nivela_clarity_sign_in), actions::clarityLogin)
            }
        },
        {
            SwitchRow(
                R.drawable.nivela_ic_up, stringResource(R.string.nivela_clarity_upload), uploadNote(state, ui.settings.clarity, nowMs),
                ui.settings.clarity, { on -> actions.update { it.withClarity(on, System.currentTimeMillis()) } },
                // Si dejó de estar lista con la subida encendida, tiene que poder apagarse
                enabled = ready || ui.settings.clarity,
            )
        },
        {
            SwitchRow(
                R.drawable.nivela_ic_note, stringResource(R.string.nivela_clarity_diary), stringResource(R.string.nivela_clarity_diary_note),
                ui.settings.clarityDiary, { on -> actions.update { it.copy(clarityDiary = on) } }, enabled = ui.settings.clarity,
            )
        },
    )
    state.problem?.let {
        val text = listOfNotNull(stringResource(it.message), state.detail?.let { said -> stringResource(R.string.nivela_clarity_said, said) }).joinToString(" ")
        Text(text, NivelaType.smallStrong, colors.zones.veryHigh, Modifier.padding(horizontal = 4.dp).semantics { liveRegion = LiveRegionMode.Polite })
    }
    Text(stringResource(R.string.nivela_clarity_warning), NivelaType.small, colors.muted, Modifier.padding(horizontal = 4.dp))
    WideButton(stringResource(R.string.nivela_clarity_docs), { runCatching { browser.openUri(CLARITY_DOCS) } }, primary = false)
}

@Composable
private fun uploadNote(state: ClarityState, on: Boolean, nowMs: Long): String {
    val sent = if (state.sent == 0) null else pluralStringResource(R.plurals.nivela_clarity_sent, state.sent, state.sent)
    val last = state.lastUploadMs?.let { ageText(it, nowMs) }
    return when {
        on && state.uploading -> listOfNotNull(stringResource(R.string.nivela_clarity_uploading), sent).joinToString(" · ")
        sent != null -> listOfNotNull(sent, last).joinToString(" · ")
        else -> stringResource(R.string.nivela_clarity_upload_note)
    }
}
