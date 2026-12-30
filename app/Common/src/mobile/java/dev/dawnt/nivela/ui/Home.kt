// SPDX-License-Identifier: GPL-3.0-or-later
package dev.dawnt.nivela.ui

import android.content.Intent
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
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.unit.dp
import dev.dawnt.nivela.alarm.title
import dev.dawnt.nivela.data.EmbeddedServerController
import dev.dawnt.nivela.data.EmbeddedServerStatus
import dev.dawnt.nivela.data.MeshNode
import dev.dawnt.nivela.data.ServerConfig
import dev.dawnt.nivela.data.ServerStatus
import dev.dawnt.nivela.data.Settings
import dev.dawnt.nivela.data.embeddedConnectUri
import tk.glucodata.NivelaQr
import tk.glucodata.R

@Composable
fun Home(ui: NivelaUi, state: DashboardState, nav: Nav, actions: NivelaActions) {
    val colors = NivelaTheme.colors
    Page(stringResource(R.string.nivela_tab_home), nav) {
        SourceStatusCard(ui, state)
        val server = ui.settings.server
        if (server != null) {
            Nodes(ui)
            RowsCard(
                { ServerRow(server, ui.server, state.nowMs) { nav.show(Sheet.Server) } },
            )
            WideButton(stringResource(R.string.nivela_mesh_manage), { nav.show(Sheet.Mesh) }, primary = false)
            if (state.fromHome) Text(stringResource(R.string.nivela_mirroring), NivelaType.small, colors.muted, Modifier.padding(horizontal = 4.dp))
        } else {
            if (ui.settings.embeddedServer && ui.embedded is EmbeddedServerStatus.Running) {
                Nodes(ui)
            }
            val blocked = ui.settings.embeddedServer
            Card {
                Text(stringResource(R.string.nivela_no_server), NivelaType.title, colors.ink)
                Text(
                    stringResource(if (blocked) R.string.nivela_server_disabled_by_embedded else R.string.nivela_no_server_note),
                    NivelaType.body, colors.muted, Modifier.padding(top = 4.dp, bottom = 14.dp),
                )
                WideButton(linkTitle(), { nav.show(Sheet.Link) }, enabled = !blocked, icon = R.drawable.nivela_ic_scan)
                WideButton(stringResource(R.string.nivela_server_connect), { nav.show(Sheet.Server) }, Modifier.padding(top = 10.dp), primary = false, enabled = !blocked)
            }
        }
        EmbeddedCard(ui, nav, actions)
    }
}

/** Explica en una tarjeta cuál es la fuente de la verdad en este teléfono ahora mismo. */
@Composable
private fun SourceStatusCard(ui: NivelaUi, state: DashboardState) {
    val colors = NivelaTheme.colors
    val server = ui.settings.server
    val (title, note, pill, ok) = when {
        server != null && (state.fromHome || ui.sensors.isEmpty()) -> Quad(
            stringResource(R.string.nivela_source_reading_server, server.host),
            stringResource(R.string.nivela_source_reading_server_note),
            stringResource(if (ui.server.problem == null) R.string.nivela_connected else R.string.nivela_server_offline),
            ui.server.problem == null,
        )
        server != null -> Quad(
            stringResource(R.string.nivela_source_syncing_server, server.host),
            stringResource(R.string.nivela_source_syncing_server_note),
            stringResource(if (ui.server.problem == null) R.string.nivela_connected else R.string.nivela_server_offline),
            ui.server.problem == null,
        )
        ui.settings.embeddedServer && ui.embedded is EmbeddedServerStatus.Running -> Quad(
            stringResource(R.string.nivela_source_embedded),
            stringResource(if (state.fromNode) R.string.nivela_source_embedded_node else R.string.nivela_source_embedded_note),
            stringResource(R.string.nivela_active),
            true,
        )
        ui.settings.embeddedServer && ui.embedded is EmbeddedServerStatus.PausedUntrustedWifi -> Quad(
            stringResource(R.string.nivela_source_embedded),
            ui.embedded.currentSsid?.let { stringResource(R.string.nivela_embedded_paused_wifi_on, it) }
                ?: stringResource(R.string.nivela_embedded_paused_wifi),
            stringResource(R.string.nivela_server_idle),
            false,
        )
        else -> Quad(
            stringResource(R.string.nivela_source_phone_only),
            stringResource(R.string.nivela_source_phone_only_note),
            stringResource(R.string.nivela_source_active),
            true,
        )
    }
    Card {
        Row(Modifier.fillMaxWidth(), Arrangement.SpaceBetween, Alignment.CenterVertically) {
            Text(title, NivelaType.title, colors.ink, Modifier.weight(1f).padding(end = 10.dp))
            Pill(pill, ok = ok)
        }
        Text(note, NivelaType.small, colors.muted, Modifier.padding(top = 6.dp))
    }
}

private data class Quad(val title: String, val note: String, val pill: String, val ok: Boolean)

@Composable
private fun Nodes(ui: NivelaUi) {
    val colors = NivelaTheme.colors
    val nodes = ui.nodes
    if (nodes == null) {
        if (ui.server.problem == null) Text(stringResource(R.string.nivela_nodes_loading), NivelaType.small, colors.muted, Modifier.padding(horizontal = 4.dp))
        return
    }
    if (nodes.isEmpty()) {
        Text(stringResource(R.string.nivela_nodes_none), NivelaType.small, colors.muted, Modifier.padding(horizontal = 4.dp))
        return
    }
    Text(stringResource(R.string.nivela_nodes_online, nodes.count { it.online }, nodes.size), NivelaType.small, colors.muted, Modifier.padding(horizontal = 4.dp))
    RowsCard(
        *nodes.map<MeshNode, @Composable () -> Unit> { node ->
            {
                Row(Modifier.fillMaxWidth().padding(vertical = 12.dp).semantics(mergeDescendants = true) { }, verticalAlignment = Alignment.CenterVertically) {
                    Bars(node.signal)
                    Column(Modifier.weight(1f).padding(horizontal = 14.dp)) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Text(node.name, NivelaType.label, colors.ink, Modifier.weight(1f, fill = false))
                            if (node.leader) Icon(R.drawable.nivela_ic_star, colors.accent, Modifier.padding(start = 6.dp), 17.dp)
                        }
                        val kind = if (node.leader) stringResource(R.string.nivela_node_leader, node.platform) else node.platform
                        Text(listOfNotNull(kind, node.version?.let { "v$it" }).joinToString(" · "), NivelaType.small, colors.muted)
                    }
                    Column(horizontalAlignment = Alignment.End) {
                        val unmeasured = node.online && node.rssi == null
                        Text(stringResource(if (unmeasured) R.string.nivela_online else node.signal.label), NivelaType.smallStrong, colors.ink)
                        val note = when {
                            !node.online -> ageText(0, node.ageSeconds * 1000)
                            node.rssi != null -> "${node.rssi} dBm"
                            else -> stringResource(R.string.nivela_no_sensor_near)
                        }
                        Text(note, NivelaType.small, colors.muted)
                    }
                }
            }
        }.toTypedArray(),
    )
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun ServerRow(server: ServerConfig, status: ServerStatus, nowMs: Long, onEdit: () -> Unit) {
    val colors = NivelaTheme.colors
    Column(Modifier.padding(vertical = 12.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            IconTile(R.drawable.nivela_ic_server, if (status.problem == null) colors.zones.inRange else colors.zones.high)
            Column(Modifier.weight(1f).padding(horizontal = 14.dp)) {
                Text(server.host, NivelaType.label, colors.ink)
                FlowRow(Modifier.padding(top = 4.dp), Arrangement.spacedBy(8.dp), Arrangement.spacedBy(4.dp), itemVerticalAlignment = Alignment.CenterVertically) {
                    when {
                        status.online -> Pill(stringResource(R.string.nivela_connected))
                        status.problem == null -> Pill(stringResource(R.string.nivela_server_idle), ok = false)
                        else -> Pill(stringResource(R.string.nivela_server_offline), ok = false)
                    }
                    status.lastSyncMs?.let { Text(ageText(it, nowMs), NivelaType.small, colors.muted) }
                }
            }
            SmallButton(stringResource(R.string.nivela_change), onEdit)
        }
        status.problem?.let { Text(serverProblemText(it), NivelaType.small, colors.ink, Modifier.padding(top = 8.dp)) }
    }
}

/** Sin cámara o sin escáner en esta variante, no se promete un QR. */
@Composable
fun linkTitle() = stringResource(if (NivelaQr.contract() != null) R.string.nivela_link_qr else R.string.nivela_link_code)

@Composable
fun LinkRow(nav: Nav, enabled: Boolean = true, note: String = stringResource(R.string.nivela_link_note)) =
    OpenRow(R.drawable.nivela_ic_scan, linkTitle(), note, { nav.show(Sheet.Link) }, enabled = enabled)

@Composable
fun MirrorRow(settings: Settings, actions: NivelaActions) = SwitchRow(
    R.drawable.nivela_ic_mirror, stringResource(R.string.nivela_mirror), stringResource(R.string.nivela_mirror_note),
    settings.mirror, { on -> actions.update { it.copy(mirror = on) } },
)

/** Para quien no tiene un servidor en casa: este teléfono comparte sus lecturas en la red local. */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun EmbeddedCard(ui: NivelaUi, nav: Nav, actions: NivelaActions) {
    val colors = NivelaTheme.colors
    val context = LocalContext.current
    val status = ui.embedded
    val remote = ui.settings.server
    val available = status != EmbeddedServerStatus.Unavailable
    val enabled = available && remote == null
    var manualSsid by rememberSaveable { mutableStateOf("") }
    val note = when {
        remote != null -> stringResource(R.string.nivela_embedded_disabled_by_server, remote.host)
        status == EmbeddedServerStatus.Unavailable -> stringResource(R.string.nivela_embedded_unavailable)
        status is EmbeddedServerStatus.PausedUntrustedWifi ->
            status.currentSsid?.let { stringResource(R.string.nivela_embedded_paused_wifi_on, it) }
                ?: stringResource(R.string.nivela_embedded_paused_wifi)
        status == EmbeddedServerStatus.Stopped -> stringResource(R.string.nivela_embedded_note)
        status is EmbeddedServerStatus.Running -> stringResource(R.string.nivela_embedded_running)
        else -> stringResource(R.string.nivela_embedded_failed)
    }

    fun addSsid(raw: String) {
        val clean = raw.trim()
        if (clean.isEmpty()) return
        actions.update { s ->
            if (s.trustedWifiSsids.any { it.equals(clean, ignoreCase = true) }) s
            else s.copy(trustedWifiSsids = s.trustedWifiSsids + clean)
        }
    }

    RowsCard(
        {
            SwitchRow(
                R.drawable.nivela_ic_phone,
                stringResource(R.string.nivela_embedded),
                note,
                enabled && ui.settings.embeddedServer,
                { on -> actions.update { it.copy(embeddedServer = on) } },
                enabled = enabled,
            )
        },
        if (remote != null) null else {
            {
                val port = (status as? EmbeddedServerStatus.Running)?.port ?: EmbeddedServerController.DEFAULT_PORT
                val address = ui.lanAddress?.let { "http://$it:$port" }
                Column(Modifier.padding(vertical = 12.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Fact(stringResource(R.string.nivela_embedded_port), "$port")
                    if (available) Fact(stringResource(R.string.nivela_embedded_address), address ?: stringResource(R.string.nivela_embedded_no_lan))
                    if (status is EmbeddedServerStatus.Running) {
                        Fact(stringResource(R.string.nivela_server_key), ui.settings.embeddedSecret)
                        if (address != null) {
                            val qr = remember(address, ui.settings.embeddedSecret) {
                                NivelaQr.encodeQr(embeddedConnectUri(address, ui.settings.embeddedSecret), 420)
                            }
                            if (qr != null) {
                                Column(
                                    Modifier.fillMaxWidth().padding(top = 6.dp),
                                    horizontalAlignment = Alignment.CenterHorizontally,
                                    verticalArrangement = Arrangement.spacedBy(6.dp),
                                ) {
                                    Box(Modifier.clip(RoundedCornerShape(16.dp)).background(Color.White).padding(10.dp)) {
                                        Image(qr.asImageBitmap(), stringResource(R.string.nivela_embedded_qr_note), Modifier.size(164.dp))
                                    }
                                    Text(stringResource(R.string.nivela_embedded_qr_note), NivelaType.small, colors.muted)
                                }
                            }
                            FlowRow(Modifier.fillMaxWidth(), Arrangement.spacedBy(8.dp), Arrangement.spacedBy(8.dp)) {
                                SmallButton(stringResource(R.string.nivela_embedded_share), {
                                    val text = context.getString(R.string.nivela_embedded_share_text, address, ui.settings.embeddedSecret)
                                    context.startActivity(Intent.createChooser(Intent(Intent.ACTION_SEND).setType("text/plain").putExtra(Intent.EXTRA_TEXT, text), null))
                                })
                                SmallButton(stringResource(R.string.nivela_mesh_manage), { nav.show(Sheet.Mesh) })
                            }
                        } else {
                            SmallButton(stringResource(R.string.nivela_mesh_manage), { nav.show(Sheet.Mesh) })
                        }
                    }
                    if (status is EmbeddedServerStatus.Failed) Text(status.reason, NivelaType.small, colors.ink)

                    Divider()
                    Text(stringResource(R.string.nivela_trusted_wifi_title), NivelaType.label, colors.ink)
                    Text(stringResource(R.string.nivela_trusted_wifi_note), NivelaType.small, colors.muted)

                    val currentSsid = ui.wifi.ssid
                    if (currentSsid != null) {
                        val alreadySaved = ui.settings.trustedWifiSsids.any { it.equals(currentSsid, ignoreCase = true) }
                        Row(Modifier.fillMaxWidth(), Arrangement.SpaceBetween, Alignment.CenterVertically) {
                            Text(stringResource(R.string.nivela_trusted_wifi_current, currentSsid), NivelaType.smallStrong, colors.ink, Modifier.weight(1f).padding(end = 8.dp))
                            if (!alreadySaved) {
                                SmallButton(stringResource(R.string.nivela_trusted_wifi_add_current, currentSsid), onClick = {
                                    addSsid(currentSsid)
                                })
                            }
                        }
                    } else if (ui.wifi.needsLocationPermission) {
                        Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                            Text(stringResource(R.string.nivela_trusted_wifi_permission), NivelaType.small, colors.muted)
                            SmallButton(stringResource(R.string.nivela_trusted_wifi_grant), onClick = {
                                actions.requestWifiLocationPermission()
                            })
                        }
                    }

                    if (ui.settings.trustedWifiSsids.isEmpty()) {
                        Text(stringResource(R.string.nivela_trusted_wifi_empty), NivelaType.small, colors.muted)
                    } else {
                        Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                            for (ssid in ui.settings.trustedWifiSsids) {
                                Row(
                                    Modifier.fillMaxWidth().clip(RoundedCornerShape(12.dp)).background(colors.canvas).padding(horizontal = 12.dp, vertical = 8.dp),
                                    Arrangement.SpaceBetween,
                                    Alignment.CenterVertically,
                                ) {
                                    Text(ssid, NivelaType.smallStrong, colors.ink, Modifier.weight(1f).padding(end = 8.dp))
                                    SmallButton(stringResource(R.string.nivela_trusted_wifi_remove), onClick = {
                                        actions.update { s -> s.copy(trustedWifiSsids = s.trustedWifiSsids.filterNot { it == ssid }) }
                                    })
                                }
                            }
                        }
                    }

                    Row(Modifier.fillMaxWidth(), Arrangement.spacedBy(8.dp), Alignment.Bottom) {
                        Box(Modifier.weight(1f)) {
                            Field(
                                stringResource(R.string.nivela_trusted_wifi_manual_hint),
                                manualSsid,
                                { manualSsid = it },
                                "Casa-5G",
                                keyboard = KeyboardOptions(imeAction = ImeAction.Done),
                                onDone = {
                                    addSsid(manualSsid)
                                    manualSsid = ""
                                },
                            )
                        }
                        SmallButton(stringResource(R.string.nivela_trusted_wifi_add), onClick = {
                            addSsid(manualSsid)
                            manualSsid = ""
                        })
                    }
                }
            }
        },
    )
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun Fact(name: String, value: String) {
    val colors = NivelaTheme.colors
    FlowRow(Modifier.fillMaxWidth().semantics(mergeDescendants = true) { }, Arrangement.SpaceBetween) {
        Text(name, NivelaType.small, colors.muted, Modifier.padding(end = 12.dp))
        Text(value, NivelaType.smallStrong.copy(fontFeatureSettings = "tnum"), colors.ink)
    }
}
