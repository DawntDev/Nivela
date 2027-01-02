// SPDX-License-Identifier: GPL-3.0-or-later
package dev.dawnt.nivela.ui

import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import tk.glucodata.R
import java.text.NumberFormat

private const val ENGINE_DOCS = "$APP_DOCS#motor"

/** El motor nuevo en modo sombra: encenderlo y ver en qué coincide con el de siempre. */
@Composable
fun EngineSheet(ui: NivelaUi, nowMs: Long, nav: Nav, actions: NivelaActions) = SheetFrame(stringResource(R.string.nivela_engine), nav) {
    val colors = NivelaTheme.colors
    val on = ui.settings.engineTrial
    val state = ui.engine
    val browser = LocalUriHandler.current
    LaunchedEffect(on, ui.snapshot?.readings?.lastOrNull()?.timeMs) { if (on) actions.checkEngine() }

    Text(stringResource(R.string.nivela_engine_intro), NivelaType.body, colors.ink)
    RowsCard({
        SwitchRow(
            R.drawable.nivela_ic_sensor, stringResource(R.string.nivela_engine_compare), stringResource(R.string.nivela_engine_compare_note),
            on, { v -> actions.update { it.copy(engineTrial = v) } },
        )
    })
    if (on) {
        val trial = state.trial
        RowsCard(
            {
                SettingRow(
                    R.drawable.nivela_ic_download, stringResource(R.string.nivela_engine_copy),
                    listOf(stringResource(R.string.nivela_engine_copy_count, number(state.copied)), matches(state.copySame, state.copyDifferent)).joinToString(" · "),
                )
            },
            {
                SettingRow(
                    R.drawable.nivela_ic_curve, stringResource(R.string.nivela_engine_readings),
                    if (trial == null) stringResource(R.string.nivela_engine_waiting)
                    else matches(trial.readingsSame.toInt(), (trial.readingsDifferent + trial.readingsAbsent + trial.readingsExtra).toInt()),
                )
            },
            if (trial == null) null else ({
                SettingRow(R.drawable.nivela_ic_bluetooth, stringResource(R.string.nivela_engine_answers), matches(trial.answersSame.toInt(), trial.answersDifferent.toInt()))
            }),
        )
        if (trial != null) Text(stringResource(R.string.nivela_engine_since, ageText(trial.since * 1000, nowMs)), NivelaType.small, colors.muted, Modifier.padding(horizontal = 4.dp))
        if (state.failed) Text(stringResource(R.string.nivela_engine_copy_failed), NivelaType.smallStrong, colors.zones.veryHigh, Modifier.padding(horizontal = 4.dp))
    }
    WideButton(stringResource(R.string.nivela_clarity_docs), { runCatching { browser.openUri(ENGINE_DOCS) } }, primary = false)
}

private fun number(n: Int): String = NumberFormat.getIntegerInstance().format(n)

@Composable
private fun matches(same: Int, different: Int): String = listOfNotNull(
    pluralStringResource(R.plurals.nivela_engine_same, same, number(same)),
    if (different > 0) pluralStringResource(R.plurals.nivela_engine_different, different, number(different)) else null,
).joinToString(" · ")
