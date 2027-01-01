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
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.text.withLink
import androidx.compose.ui.unit.dp
import androidx.core.content.getSystemService
import dev.dawnt.nivela.data.EmbeddedServerStatus
import dev.dawnt.nivela.data.MeshNode
import dev.dawnt.nivela.data.MeshPairCode
import dev.dawnt.nivela.data.NodeUpdate
import dev.dawnt.nivela.data.PairedDevice
import dev.dawnt.nivela.data.ServerException
import dev.dawnt.nivela.data.ServerProblem
import dev.dawnt.nivela.data.fetchLatestMeshVersion
import dev.dawnt.nivela.data.isNewerVersion
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import tk.glucodata.NivelaQr
import tk.glucodata.R

private enum class MeshOs(val label: String) { Windows("Windows"), Linux("Linux / Pi"), Mac("macOS") }

private fun installCommand(os: MeshOs, serverUrl: String, code: String): String {
    val srv = serverUrl.trim().trimEnd('/')
    return when (os) {
        MeshOs.Windows ->
            "Set-ExecutionPolicy -Scope Process -ExecutionPolicy RemoteSigned -Force; irm \"https://raw.githubusercontent.com/DawntDev/Nivela/master/mesh/scripts/install-windows.ps1\" -OutFile \"\$env:TEMP\\install-windows.ps1\"; & \"\$env:TEMP\\install-windows.ps1\" -Server \"$srv\" -Code \"$code\""
        MeshOs.Linux ->
            "curl -fsSL https://raw.githubusercontent.com/DawntDev/Nivela/master/mesh/scripts/install-linux.sh | sudo bash -s -- --server \"$srv\" --code \"$code\""
        MeshOs.Mac ->
            "curl -fsSL https://raw.githubusercontent.com/DawntDev/Nivela/master/mesh/scripts/install-macos.sh | bash -s -- --server \"$srv\" --code \"$code\""
    }
}

private fun copyToClipboard(context: Context, label: String, text: String) {
    context.getSystemService<ClipboardManager>()?.setPrimaryClip(ClipData.newPlainText(label, text))
}

/** Dónde se explica cómo dar permisos de administrador a un teléfono. */
private const val ACCESS_DOCS = "https://github.com/DawntDev/Nivela/blob/master/mesh/README.md#permisos-para-gestionar-nodos"

@Composable
private fun NoAccessNote() {
    val colors = NivelaTheme.colors
    val docs = stringResource(R.string.nivela_mesh_admin_docs)
    val note = stringResource(R.string.nivela_mesh_no_access, docs)
    val at = note.indexOf(docs)
    val text = buildAnnotatedString {
        append(note.substring(0, at))
        withLink(LinkAnnotation.Url(ACCESS_DOCS, TextLinkStyles(SpanStyle(color = colors.accent, textDecoration = TextDecoration.Underline)))) { append(docs) }
        append(note.substring(at + docs.length))
    }
    BasicText(text, style = NivelaType.body, color = { colors.ink })
}

@Composable
private fun updateText(update: NodeUpdate?, node: MeshNode): String? = when (update) {
    null -> null
    NodeUpdate.Waiting if !node.online -> stringResource(R.string.nivela_mesh_update_waiting)
    NodeUpdate.Waiting, NodeUpdate.Running -> stringResource(R.string.nivela_mesh_updating)
    NodeUpdate.Done -> stringResource(R.string.nivela_mesh_updated, node.version.orEmpty())
    NodeUpdate.UpToDate -> stringResource(R.string.nivela_mesh_up_to_date)
    NodeUpdate.Failed -> stringResource(R.string.nivela_mesh_update_failed)
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun MeshSheet(ui: NivelaUi, nav: Nav, actions: NivelaActions) {
    val colors = NivelaTheme.colors
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val keyboard = LocalSoftwareKeyboardController.current

    val server = ui.settings.server
    val isRemote = server != null
    val running = ui.embedded is EmbeddedServerStatus.Running

    // Lo que este teléfono puede hacer lo dice el servidor al ver su token: nada se guarda ni se pregunta aquí
    var checking by remember(server) { mutableStateOf(true) }
    var blocked by remember(server) { mutableStateOf<ServerProblem?>(null) }
    var attempt by remember { mutableStateOf(0) }

    var nodeName by rememberSaveable { mutableStateOf("") }
    var nodeRoom by rememberSaveable { mutableStateOf("") }
    var busy by remember { mutableStateOf(false) }
    var errorMsg by remember { mutableStateOf<String?>(null) }
    var generated by remember { mutableStateOf<MeshPairCode?>(null) }
    var selectedOs by rememberSaveable { mutableStateOf(MeshOs.Windows) }
    var devices by remember { mutableStateOf<List<PairedDevice>>(emptyList()) }
    var hiddenNodeIds by remember { mutableStateOf<Set<String>>(emptySet()) }

    // La lista se relee cada pocos segundos; hasta entonces, el nodo recién tocado ya se muestra actualizándose
    var asked by remember { mutableStateOf<Map<String, MeshNode>>(emptyMap()) }
    var latestMeshVersion by remember { mutableStateOf<String?>(null) }

    val copiedToast = stringResource(R.string.nivela_mesh_copied)

    LaunchedEffect(Unit) {
        latestMeshVersion = fetchLatestMeshVersion()
    }

    LaunchedEffect(server, running, attempt) {
        actions.listMeshDevices().onSuccess { list ->
            devices = list.filter { it.active && (it.role == "mesh-node" || it.role == "mesh") }
            blocked = null
        }.onFailure { err ->
            if (err is CancellationException) throw err
            blocked = (err as? ServerException)?.problem ?: ServerProblem.Failed
        }
        checking = false
    }

    SheetFrame(stringResource(R.string.nivela_mesh_sheet_title), nav) {
        if (checking) {
            Text(stringResource(R.string.nivela_server_checking), NivelaType.body, colors.muted)
            return@SheetFrame
        }
        blocked?.let { problem ->
            if (problem == ServerProblem.Unauthorized) {
                NoAccessNote()
                WideButton(linkTitle(), { nav.close(); nav.show(Sheet.Link) }, icon = R.drawable.nivela_ic_scan)
            } else {
                Text(serverProblemText(problem), NivelaType.body, colors.ink)
                WideButton(stringResource(R.string.nivela_mesh_retry), { checking = true; attempt++ })
            }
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
                        if (prob == ServerProblem.Unauthorized) blocked = prob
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
                *activeNodes.map<MeshNode, @Composable () -> Unit> { node ->
                    {
                        val state = meshLedState(node)
                        val update = if (asked[node.id] == node) NodeUpdate.Running else node.update
                        Row(Modifier.fillMaxWidth().padding(vertical = 10.dp), verticalAlignment = Alignment.CenterVertically) {
                            MeshLed(state)
                            Column(Modifier.weight(1f).padding(horizontal = 10.dp)) {
                                FlowRow(
                                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                                    verticalArrangement = Arrangement.spacedBy(2.dp),
                                    itemVerticalAlignment = Alignment.CenterVertically,
                                ) {
                                    Text(node.name, NivelaType.label, colors.ink)
                                    WifiSignal(node.signal, warning = state == MeshLedState.Warning)
                                    if (node.online && node.rssi != null) {
                                        Text("${node.rssi} dBm", NivelaType.small.copy(fontFeatureSettings = "tnum"), colors.muted)
                                    }
                                }
                                Text(
                                    listOfNotNull(node.platform.takeIf { it.isNotBlank() }, node.version?.let { "v$it" }).joinToString(" · "),
                                    NivelaType.small,
                                    colors.muted,
                                )
                                deafText(node)?.let { Text(it, NivelaType.smallStrong, colors.ink, Modifier.padding(top = 2.dp)) }
                                updateText(update, node)?.let {
                                    Text(it, NivelaType.smallStrong, colors.ink, Modifier.padding(top = 2.dp).semantics { liveRegion = LiveRegionMode.Polite })
                                }
                                val alreadyLatest = update == NodeUpdate.UpToDate ||
                                    update == NodeUpdate.Done ||
                                    (latestMeshVersion != null && node.version != null && !isNewerVersion(latestMeshVersion!!, node.version))
                                if (node.canUpdate && node.online && !alreadyLatest && update != NodeUpdate.Waiting && update != NodeUpdate.Running) {
                                    SmallButton(stringResource(R.string.nivela_mesh_update), modifier = Modifier.padding(top = 8.dp), onClick = {
                                        scope.launch {
                                            when (val problem = actions.updateMeshNode(node.id)) {
                                                null -> asked = asked + (node.id to node)
                                                ServerProblem.Unauthorized -> blocked = problem
                                                else -> nav.toast = Toast(context.getString(problem.message))
                                            }
                                        }
                                    })
                                }
                            }
                            SmallButton(stringResource(R.string.nivela_mesh_remove_node), onClick = {
                                scope.launch {
                                    when (val problem = actions.deleteMeshNode(node.id)) {
                                        null -> hiddenNodeIds = hiddenNodeIds + node.id
                                        ServerProblem.Unauthorized -> blocked = problem
                                        else -> nav.toast = Toast(context.getString(problem.message))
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
                                    when (val problem = actions.revokeMeshDevice(dev.deviceId)) {
                                        null -> devices = devices.filterNot { it.deviceId == dev.deviceId }
                                        ServerProblem.Unauthorized -> blocked = problem
                                        else -> nav.toast = Toast(context.getString(problem.message))
                                    }
                                }
                            })
                        }
                    }
                }.toTypedArray(),
            )
        }
    }
}
