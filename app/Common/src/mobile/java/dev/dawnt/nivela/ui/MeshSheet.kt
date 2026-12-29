// SPDX-License-Identifier: GPL-3.0-or-later
package dev.dawnt.nivela.ui

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicText
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.LinkAnnotation
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextLinkStyles
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.text.withLink
import androidx.compose.ui.unit.dp
import androidx.core.content.getSystemService
import dev.dawnt.nivela.data.MeshPairCode
import dev.dawnt.nivela.data.PairedDevice
import dev.dawnt.nivela.data.ServerException
import kotlinx.coroutines.launch
import tk.glucodata.NivelaQr
import tk.glucodata.R

private enum class MeshOs(val label: String) { Windows("Windows"), Linux("Linux / Pi"), Mac("macOS") }

private fun installCommand(os: MeshOs, serverUrl: String, code: String): String {
    val srv = serverUrl.trim().trimEnd('/')
    return when (os) {
        MeshOs.Windows ->
            "Invoke-WebRequest -Uri \"https://raw.githubusercontent.com/DawntDev/Nivela/master/mesh/scripts/install-windows.ps1\" -OutFile \"\$env:TEMP\\install-windows.ps1\"; powershell -ExecutionPolicy Bypass -File \"\$env:TEMP\\install-windows.ps1\" -Server \"$srv\" -Code \"$code\""
        MeshOs.Linux ->
            "curl -fsSL https://raw.githubusercontent.com/DawntDev/Nivela/master/mesh/scripts/install-linux.sh | sudo bash -s -- --server \"$srv\" --code \"$code\""
        MeshOs.Mac ->
            "curl -fsSL https://raw.githubusercontent.com/DawntDev/Nivela/master/mesh/scripts/install-macos.sh | bash -s -- --server \"$srv\" --code \"$code\""
    }
}

private fun copyToClipboard(context: Context, label: String, text: String) {
    context.getSystemService<ClipboardManager>()?.setPrimaryClip(ClipData.newPlainText(label, text))
}

/** Dónde se explica qué es el token del servidor y dónde encontrarlo. */
private const val TOKEN_DOCS = "https://github.com/DawntDev/Nivela/blob/master/mesh/README.md#token-del-servidor"

@Composable
private fun AdminNote() {
    val colors = NivelaTheme.colors
    val docs = stringResource(R.string.nivela_mesh_admin_docs)
    val note = stringResource(R.string.nivela_mesh_admin_note, docs)
    val at = note.indexOf(docs)
    val text = buildAnnotatedString {
        append(note.substring(0, at))
        withLink(LinkAnnotation.Url(TOKEN_DOCS, TextLinkStyles(SpanStyle(color = colors.accent, textDecoration = TextDecoration.Underline)))) { append(docs) }
        append(note.substring(at + docs.length))
    }
    BasicText(text, style = NivelaType.body, color = { colors.ink })
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun MeshSheet(ui: NivelaUi, nav: Nav, actions: NivelaActions) {
    val colors = NivelaTheme.colors
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val keyboard = LocalSoftwareKeyboardController.current

    val remoteServer = ui.settings.server
    val isRemote = remoteServer != null
    val unlocked = !isRemote || ui.settings.serverAdminSecret.isNotBlank()
    val usingOwnPhoneAdmin = remoteServer != null && ui.settings.serverAdminSecret.isNotBlank() && ui.settings.serverAdminSecret == remoteServer.secret

    var adminInput by remember { mutableStateOf("") }
    var unlockBusy by remember { mutableStateOf(false) }
    var unlockError by remember { mutableStateOf<Int?>(null) }
    var checkingOwnAdmin by remember { mutableStateOf(false) }

    var nodeName by rememberSaveable { mutableStateOf("") }
    var nodeRoom by rememberSaveable { mutableStateOf("") }
    var busy by remember { mutableStateOf(false) }
    var errorMsg by remember { mutableStateOf<String?>(null) }
    var generated by remember { mutableStateOf<MeshPairCode?>(null) }
    var selectedOs by rememberSaveable { mutableStateOf(MeshOs.Windows) }
    var devices by remember { mutableStateOf<List<PairedDevice>>(emptyList()) }
    var hiddenNodeIds by remember { mutableStateOf<Set<String>>(emptySet()) }

    val copiedToast = stringResource(R.string.nivela_mesh_copied)

    // Si este teléfono fue vinculado como «Teléfono (Admin)», desbloquea solo usando su propio token revocable
    LaunchedEffect(ui.settings.server, ui.settings.serverAdminSecret) {
        val srv = ui.settings.server
        if (srv != null && ui.settings.serverAdminSecret.isBlank() && srv.secret.isNotBlank()) {
            checkingOwnAdmin = true
            actions.verifyAdminSecret(srv.secret)
            checkingOwnAdmin = false
        }
    }

    LaunchedEffect(unlocked, ui.settings.server, ui.embedded) {
        if (unlocked) {
            actions.listMeshDevices().onSuccess { list ->
                devices = list.filter { it.active && (it.role == "mesh-node" || it.role == "mesh") }
            }
        } else {
            devices = emptyList()
        }
    }

    fun unlockAdmin() {
        if (unlockBusy || adminInput.isBlank()) return
        unlockBusy = true
        unlockError = null
        scope.launch {
            val prob = actions.verifyAdminSecret(adminInput.trim())
            unlockBusy = false
            if (prob != null) {
                unlockError = prob.message
            } else {
                adminInput = ""
            }
        }
    }

    SheetFrame(stringResource(R.string.nivela_mesh_sheet_title), nav) {
        if (!unlocked) {
            if (checkingOwnAdmin) {
                Text(stringResource(R.string.nivela_server_checking), NivelaType.body, colors.muted)
                return@SheetFrame
            }
            AdminNote()
            Field(
                stringResource(R.string.nivela_mesh_admin_secret),
                adminInput,
                { adminInput = it; unlockError = null },
                stringResource(R.string.nivela_mesh_admin_hint),
                keyboard = KeyboardOptions(keyboardType = KeyboardType.Password, autoCorrectEnabled = false, imeAction = ImeAction.Done),
                transformation = PasswordVisualTransformation(),
                onDone = {
                    keyboard?.hide()
                    unlockAdmin()
                },
            )
            unlockError?.let {
                Text(
                    stringResource(it),
                    NivelaType.smallStrong,
                    colors.zones.veryHigh,
                    Modifier.semantics { liveRegion = LiveRegionMode.Assertive },
                )
            }
            WideButton(
                stringResource(if (unlockBusy) R.string.nivela_server_checking else R.string.nivela_mesh_admin_unlock),
                { unlockAdmin() },
                enabled = !unlockBusy && adminInput.isNotBlank(),
            )
            return@SheetFrame
        }

        if (!isRemote) {
            Text(stringResource(R.string.nivela_mesh_embedded_auto), NivelaType.small, colors.muted)
        }

        Field(
            stringResource(R.string.nivela_mesh_name_label),
            nodeName,
            { nodeName = it },
            "PC Juegos",
            keyboard = KeyboardOptions(imeAction = ImeAction.Next),
        )
        Field(
            stringResource(R.string.nivela_mesh_room_label),
            nodeRoom,
            { nodeRoom = it },
            stringResource(R.string.nivela_mesh_room_hint),
            keyboard = KeyboardOptions(imeAction = ImeAction.Done),
            onDone = { keyboard?.hide() },
        )

        WideButton(
            stringResource(if (busy) R.string.nivela_server_checking else R.string.nivela_mesh_generate),
            {
                if (busy) return@WideButton
                keyboard?.hide()
                busy = true
                errorMsg = null
                scope.launch {
                    val res = actions.createMeshCode(nodeName.trim(), nodeRoom.trim())
                    busy = false
                    res.onSuccess { code ->
                        generated = code
                    }.onFailure { err ->
                        val prob = (err as? ServerException)?.problem
                        errorMsg = if (prob != null) context.getString(prob.message) else (err.message ?: context.getString(R.string.nivela_server_failed))
                    }
                }
            },
            enabled = !busy,
        )

        errorMsg?.let {
            Text(it, NivelaType.smallStrong, colors.zones.veryHigh, Modifier.semantics { liveRegion = LiveRegionMode.Assertive })
        }

        generated?.let { pair ->
            val cmd = remember(selectedOs, pair.serverUrl, pair.code) {
                installCommand(selectedOs, pair.serverUrl, pair.code)
            }
            val qr = remember(pair.qrUri) { NivelaQr.encodeQr(pair.qrUri, 420) }
            Card {
                Column(
                    Modifier.fillMaxWidth(),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    if (qr != null) {
                        Box(Modifier.clip(RoundedCornerShape(16.dp)).background(Color.White).padding(10.dp)) {
                            Image(qr.asImageBitmap(), stringResource(R.string.nivela_mesh_qr_caption), Modifier.size(168.dp))
                        }
                    }
                    Text(pair.code, NivelaType.headline.copy(fontFamily = FontFamily.Monospace), colors.ink)
                    Text(stringResource(R.string.nivela_mesh_qr_caption), NivelaType.small, colors.muted)
                    FlowRow(Modifier.fillMaxWidth(), Arrangement.spacedBy(8.dp), Arrangement.spacedBy(8.dp)) {
                        SmallButton(stringResource(R.string.nivela_mesh_copy_code), onClick = {
                            copyToClipboard(context, "Nivela Mesh", pair.code)
                            nav.toast = Toast(copiedToast)
                        })
                        SmallButton(stringResource(R.string.nivela_mesh_share_cmd), onClick = {
                            actions.shareText(cmd)
                        })
                    }
                    Divider()
                    FlowRow(Modifier.fillMaxWidth(), Arrangement.spacedBy(6.dp), Arrangement.spacedBy(6.dp)) {
                        for (os in MeshOs.entries) {
                            Pressable(
                                { selectedOs = os },
                                if (selectedOs == os) colors.accent else colors.surfaceSubtle,
                                if (selectedOs == os) colors.onAccent else colors.ink,
                                shape = RoundedCornerShape(12.dp),
                            ) {
                                Text(os.label, NivelaType.smallStrong, if (selectedOs == os) colors.onAccent else colors.ink, Modifier.padding(horizontal = 12.dp, vertical = 7.dp))
                            }
                        }
                    }
                    Box(
                        Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(14.dp))
                            .background(colors.canvas)
                            .padding(12.dp),
                    ) {
                        Text(cmd, NivelaType.small.copy(fontFamily = FontFamily.Monospace), colors.ink)
                    }
                    WideButton(stringResource(R.string.nivela_mesh_copy_cmd), {
                        copyToClipboard(context, "Nivela Mesh", cmd)
                        nav.toast = Toast(copiedToast)
                    }, primary = false)
                }
            }
        }

        val activeNodes = ui.nodes.orEmpty().filterNot { it.id in hiddenNodeIds }
        if (activeNodes.isNotEmpty()) {
            Text(stringResource(R.string.nivela_nodes_online, activeNodes.count { it.online }, activeNodes.size), NivelaType.smallStrong, colors.muted)
            RowsCard(
                *activeNodes.map<dev.dawnt.nivela.data.MeshNode, @Composable () -> Unit> { node ->
                    {
                        Row(Modifier.fillMaxWidth().padding(vertical = 10.dp), verticalAlignment = Alignment.CenterVertically) {
                            Column(Modifier.weight(1f).padding(end = 10.dp)) {
                                Text(node.name, NivelaType.label, colors.ink)
                                Text(
                                    listOfNotNull(node.platform.takeIf { it.isNotBlank() }, node.rssi?.let { "$it dBm" }).joinToString(" · "),
                                    NivelaType.small,
                                    colors.muted,
                                )
                            }
                            SmallButton(stringResource(R.string.nivela_mesh_remove_node), onClick = {
                                scope.launch {
                                    if (actions.deleteMeshNode(node.id) == null) {
                                        hiddenNodeIds = hiddenNodeIds + node.id
                                    }
                                }
                            })
                        }
                    }
                }.toTypedArray(),
            )
        }

        if (devices.isNotEmpty()) {
            Text(stringResource(R.string.nivela_mesh_linked_devices), NivelaType.smallStrong, colors.muted)
            RowsCard(
                *devices.map<PairedDevice, @Composable () -> Unit> { dev ->
                    {
                        Row(Modifier.fillMaxWidth().padding(vertical = 10.dp), verticalAlignment = Alignment.CenterVertically) {
                            Column(Modifier.weight(1f).padding(end = 10.dp)) {
                                Text(dev.label.ifBlank { dev.room.ifBlank { "Nodo Mesh" } }, NivelaType.label, colors.ink)
                                if (dev.room.isNotBlank()) Text(dev.room, NivelaType.small, colors.muted)
                            }
                            SmallButton(stringResource(R.string.nivela_mesh_revoke), onClick = {
                                scope.launch {
                                    if (actions.revokeMeshDevice(dev.deviceId) == null) {
                                        devices = devices.filterNot { it.deviceId == dev.deviceId }
                                    }
                                }
                            })
                        }
                    }
                }.toTypedArray(),
            )
        }

        if (isRemote && ui.settings.serverAdminSecret.isNotBlank() && !usingOwnPhoneAdmin) {
            WideButton(stringResource(R.string.nivela_mesh_admin_forget), {
                actions.update { it.copy(serverAdminSecret = "") }
                generated = null
                devices = emptyList()
            }, primary = false)
        }
    }
}
