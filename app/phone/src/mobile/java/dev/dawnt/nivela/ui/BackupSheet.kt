// SPDX-License-Identifier: GPL-3.0-or-later
package dev.dawnt.nivela.ui

import android.content.ActivityNotFoundException
import android.text.format.DateUtils
import android.util.Log
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.ActivityResultLauncher
import androidx.activity.result.contract.ActivityResultContracts
import androidx.annotation.StringRes
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import dev.dawnt.nivela.data.BackupInfo
import dev.dawnt.nivela.data.BackupPlace
import dev.dawnt.nivela.data.BackupProblem
import tk.glucodata.R

private const val BACKUP_DOCS = "$APP_DOCS#respaldo"

private val BackupProblem.message: Int
    @StringRes get() = when (this) {
        BackupProblem.Folder -> R.string.nivela_backup_bad_folder
        BackupProblem.Offline -> R.string.nivela_backup_offline
        BackupProblem.OldServer -> R.string.nivela_backup_old_server
        BackupProblem.Unauthorized -> R.string.nivela_backup_unauthorized
        BackupProblem.Failed -> R.string.nivela_backup_failed
        BackupProblem.NotABackup -> R.string.nivela_backup_not_one
        BackupProblem.NewerApp -> R.string.nivela_backup_newer
    }

/** Dónde se guarda el respaldo diario, y cómo recuperar uno. */
@Composable
fun BackupSheet(ui: NivelaUi, nowMs: Long, nav: Nav, actions: NivelaActions) = SheetFrame(stringResource(R.string.nivela_backup), nav) {
    val colors = NivelaTheme.colors
    val state = ui.backup
    val browser = LocalUriHandler.current
    val folder = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocumentTree()) { tree -> tree?.let(actions::backupFolder) }
    val file = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { chosen -> chosen?.let(actions::openBackup) }

    Text(stringResource(R.string.nivela_backup_intro), NivelaType.body, colors.ink)
    RowsCard(
        {
            SettingRow(
                R.drawable.nivela_ic_phone, if (state.folderName == null) stringResource(R.string.nivela_backup_folder) else stringResource(R.string.nivela_backup_folder_named, state.folderName),
                placeNote(state.folder, R.string.nivela_backup_folder_note, nowMs),
            ) {
                SmallButton(stringResource(if (state.folder.on) R.string.nivela_change else R.string.nivela_backup_choose), { folder.open(null) })
            }
        },
        if (!state.folder.on) null else ({
            SettingRow(R.drawable.nivela_ic_close, stringResource(R.string.nivela_backup_stop), stringResource(R.string.nivela_backup_stop_note), tint = colors.muted) {
                SmallButton(stringResource(R.string.nivela_backup_stop_button), { actions.backupFolder(null) })
            }
        }),
        if (ui.settings.server == null) null else ({
            SwitchRow(
                R.drawable.nivela_ic_server, stringResource(R.string.nivela_backup_server), placeNote(state.server, R.string.nivela_backup_server_note, nowMs),
                state.server.on, actions::backupServer,
            )
        }),
    )
    for (problem in listOfNotNull(state.folder.problem.takeIf { state.folder.on || state.folder.problem == BackupProblem.Folder }, state.server.problem).distinct()) Problem(problem)
    if (state.folder.on || (state.server.on && ui.settings.server != null)) WideButton(
        stringResource(if (state.working) R.string.nivela_backup_working else R.string.nivela_backup_now), actions::backupNow, enabled = !state.working,
    )
    Text(stringResource(R.string.nivela_backup_private), NivelaType.small, colors.muted, Modifier.padding(horizontal = 4.dp))

    val found = state.found
    if (found != null) Confirm(found, actions) else {
        WideButton(stringResource(R.string.nivela_backup_restore), { file.open(arrayOf("application/zip", "application/octet-stream")) }, primary = false, enabled = !state.working)
        state.restoreProblem?.let { Problem(it) }
    }
    WideButton(stringResource(R.string.nivela_clarity_docs), { runCatching { browser.openUri(BACKUP_DOCS) } }, primary = false)
}

@Composable
private fun Problem(problem: BackupProblem) =
    Text(stringResource(problem.message), NivelaType.smallStrong, NivelaTheme.colors.zones.veryHigh, Modifier.padding(horizontal = 4.dp).semantics { liveRegion = LiveRegionMode.Polite })

/** Lo que se pierde, antes de perderlo. */
@Composable
private fun Confirm(found: BackupInfo, actions: NivelaActions) {
    val date = DateUtils.formatDateTime(LocalContext.current, found.timeMs, DateUtils.FORMAT_SHOW_DATE or DateUtils.FORMAT_SHOW_YEAR or DateUtils.FORMAT_SHOW_TIME)
    Column(
        Modifier.fillMaxWidth().background(WarnFill, CardShape).padding(18.dp).semantics { liveRegion = LiveRegionMode.Polite },
        Arrangement.spacedBy(10.dp),
    ) {
        Text(stringResource(R.string.nivela_backup_found, date), NivelaType.title, WarnInk, Modifier.semantics { heading() })
        Text(stringResource(R.string.nivela_backup_replaces), NivelaType.small, WarnInk)
        WideButton(stringResource(R.string.nivela_backup_restore_now), actions::restoreBackup, background = WarnInk, ink = WarnFill)
        WideButton(stringResource(R.string.nivela_backup_cancel), actions::cancelRestore, background = WarnInk.copy(alpha = 0.12f), ink = WarnInk)
    }
}

@Composable
private fun placeNote(place: BackupPlace, @StringRes off: Int, nowMs: Long): String = when {
    !place.on -> stringResource(off)
    place.lastMs == 0L -> stringResource(R.string.nivela_backup_never)
    else -> stringResource(R.string.nivela_backup_last, ageText(place.lastMs, nowMs))
}

/** Algunos teléfonos recortados no traen el selector de archivos. */
private fun <T> ActivityResultLauncher<T>.open(input: T) = try {
    launch(input)
} catch (e: ActivityNotFoundException) {
    Log.w("Nivela", "no file picker", e)
    Unit
}
