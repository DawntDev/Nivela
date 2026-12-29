// SPDX-License-Identifier: GPL-3.0-or-later
package dev.dawnt.nivela.ui

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import dev.dawnt.nivela.data.PairCode
import dev.dawnt.nivela.data.PairResult
import dev.dawnt.nivela.data.ServerConfig
import dev.dawnt.nivela.data.Settings
import dev.dawnt.nivela.data.isHomeHost
import dev.dawnt.nivela.data.normalizePairCode
import dev.dawnt.nivela.data.normalizeServerUrl
import dev.dawnt.nivela.data.parseConnectUri
import dev.dawnt.nivela.data.parsePairUri
import kotlinx.coroutines.launch
import tk.glucodata.NivelaQr
import tk.glucodata.R

/**
 * Vincula el teléfono con el código de un solo uso que enseña la web o con el QR del servidor embebido de
 * otro teléfono. Antes de conectar se enseña el servidor, para que un QR ajeno no lo cambie sin avisar.
 */
@Composable
fun LinkSheet(settings: Settings, nav: Nav, actions: NivelaActions) {
    val colors = NivelaTheme.colors
    val scope = rememberCoroutineScope()
    val keyboard = LocalSoftwareKeyboardController.current
    var url by rememberSaveable { mutableStateOf(settings.server?.url.orEmpty()) }
    var code by rememberSaveable { mutableStateOf("") }
    var directSecret by remember { mutableStateOf<String?>(null) }
    var scanned by rememberSaveable { mutableStateOf(false) }
    var error by rememberSaveable { mutableStateOf<Int?>(null) }
    var busy by remember { mutableStateOf(false) }
    var result by remember { mutableStateOf<PairResult?>(null) }
    val server = normalizeServerUrl(url)

    val contract = remember { NivelaQr.contract() }
    val launcher = contract?.let {
        rememberLauncherForActivityResult(it) { text: String? ->
            if (text == null) return@rememberLauncherForActivityResult
            val pair = parsePairUri(text)
            val direct = if (pair == null) parseConnectUri(text) else null
            error = if (pair == null && direct == null) R.string.nivela_link_bad_qr else null
            if (pair != null) {
                url = pair.server
                code = pair.code
                directSecret = null
                scanned = true
            } else if (direct != null) {
                url = direct.url
                code = ""
                directSecret = direct.secret
                scanned = true
            }
        }
    }

    fun link() {
        if (busy) return
        val secret = directSecret
        if (secret != null) {
            if (server == null) {
                error = R.string.nivela_server_bad_address
                return
            }
            busy = true
            scope.launch {
                val problem = actions.connect(ServerConfig(server, secret))
                busy = false
                if (problem == null) result = PairResult(true, null) else error = problem.message
            }
            return
        }
        val clean = normalizePairCode(code)
        error = when {
            clean == null -> R.string.nivela_link_code_length
            server == null -> R.string.nivela_server_bad_address
            else -> null
        }
        if (clean == null || server == null) return
        busy = true
        scope.launch {
            val done = actions.pair(PairCode(server, clean))
            busy = false
            if (done.paired) result = done else error = done.problem?.message
        }
    }

    SheetFrame(linkTitle(), nav) {
        val host = server?.let { ServerConfig(it, "").host }.orEmpty()
        result?.let { done ->
            Linked(host, done, nav)
            return@SheetFrame
        }
        val prompt = stringResource(R.string.nivela_link_prompt)
        if (scanned) {
            Text(stringResource(R.string.nivela_link_confirm, host), NivelaType.title, colors.ink)
            Text(stringResource(R.string.nivela_link_confirm_note), NivelaType.body, colors.muted)
        } else {
            Text(stringResource(R.string.nivela_link_help), NivelaType.body, colors.ink)
            if (launcher != null) {
                WideButton(stringResource(R.string.nivela_link_scan), { launcher.launch(prompt) }, icon = R.drawable.nivela_ic_scan)
                Text(stringResource(R.string.nivela_link_by_hand), NivelaType.label, colors.ink, Modifier.padding(top = 4.dp).semantics { heading() })
            }
            Field(
                stringResource(R.string.nivela_link_code_field), code, { code = it.take(12).uppercase(); directSecret = null; error = null }, "ES5XPY",
                keyboard = KeyboardOptions(KeyboardCapitalization.Characters, autoCorrectEnabled = false, imeAction = ImeAction.Next),
            )
            Field(
                stringResource(R.string.nivela_server_address), url, { url = it; error = null }, "nivela.example.com",
                keyboard = KeyboardOptions(keyboardType = KeyboardType.Uri, autoCorrectEnabled = false, imeAction = ImeAction.Done),
                onDone = { keyboard?.hide(); link() },
            )
        }
        val old = settings.server
        if (old != null && server != null && old.url != server) Text(stringResource(R.string.nivela_link_replaces, old.host), NivelaType.small, colors.muted)
        if (server != null && server.startsWith("http://") && !isHomeHost(host)) Text(stringResource(R.string.nivela_server_insecure), NivelaType.small, colors.ink)
        error?.let { Text(stringResource(it), NivelaType.smallStrong, colors.zones.veryHigh, Modifier.semantics { liveRegion = LiveRegionMode.Assertive }) }
        WideButton(
            stringResource(if (busy) R.string.nivela_link_busy else R.string.nivela_link_do), { link() },
            primary = scanned || launcher == null, enabled = !busy && url.isNotBlank() && (directSecret != null || code.isNotBlank()),
        )
        if (scanned) WideButton(stringResource(R.string.nivela_link_scan_again), { scanned = false; code = ""; directSecret = null; error = null }, primary = false, enabled = !busy)
        else WideButton(stringResource(R.string.nivela_link_classic), { nav.close(); nav.show(Sheet.Server) }, primary = false, enabled = !busy)
    }
}

@Composable
private fun Linked(host: String, result: PairResult, nav: Nav) {
    val colors = NivelaTheme.colors
    val ok = result.problem == null
    Row(Modifier.semantics(mergeDescendants = true) { liveRegion = LiveRegionMode.Polite }, verticalAlignment = Alignment.CenterVertically) {
        IconTile(if (ok) R.drawable.nivela_ic_check else R.drawable.nivela_ic_warn, if (ok) colors.zones.inRange else colors.zones.high)
        Text(stringResource(R.string.nivela_link_done, host), NivelaType.title, colors.ink, Modifier.weight(1f).padding(start = 14.dp))
    }
    if (result.problem == null) Text(stringResource(R.string.nivela_link_done_note), NivelaType.body, colors.muted)
    else {
        Text(stringResource(R.string.nivela_link_unchecked), NivelaType.body, colors.ink)
        Text(serverProblemText(result.problem), NivelaType.small, colors.muted)
    }
    WideButton(stringResource(R.string.nivela_link_finish), nav::close)
}
