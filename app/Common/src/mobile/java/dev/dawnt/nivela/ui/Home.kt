// SPDX-License-Identifier: GPL-3.0-or-later
package dev.dawnt.nivela.ui

import android.content.Intent
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import dev.dawnt.nivela.alarm.title
import dev.dawnt.nivela.data.EmbeddedServerController
import dev.dawnt.nivela.data.EmbeddedServerStatus
import dev.dawnt.nivela.data.MeshNode
import dev.dawnt.nivela.data.ServerConfig
import dev.dawnt.nivela.data.ServerStatus
import dev.dawnt.nivela.data.Settings
import dev.dawnt.nivela.data.lanAddress
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import tk.glucodata.NivelaQr
import tk.glucodata.R

@Composable
fun Home(ui: NivelaUi, state: DashboardState, nav: Nav, actions: NivelaActions) {
    val colors = NivelaTheme.colors
    Page(stringResource(R.string.nivela_tab_home), nav) {
        val server = ui.settings.server
        if (server != null) {
            Nodes(ui)
            RowsCard(
                { ServerRow(server, ui.server, state.nowMs) { nav.show(Sheet.Server) } },
                { MirrorRow(ui.settings, actions) },
                { LinkRow(nav) },
            )
            if (state.fromHome) Text(stringResource(R.string.nivela_mirroring), NivelaType.small, colors.muted, Modifier.padding(horizontal = 4.dp))
        } else Card {
            Text(stringResource(R.string.nivela_no_server), NivelaType.title, colors.ink)
            Text(stringResource(R.string.nivela_no_server_note), NivelaType.body, colors.muted, Modifier.padding(top = 4.dp, bottom = 14.dp))
            WideButton(linkTitle(), { nav.show(Sheet.Link) }, icon = R.drawable.nivela_ic_scan)
            WideButton(stringResource(R.string.nivela_server_connect), { nav.show(Sheet.Server) }, Modifier.padding(top = 10.dp), primary = false)
        }
        EmbeddedCard(ui, actions)
    }
}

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
                        Text(if (node.leader) stringResource(R.string.nivela_node_leader, node.platform) else node.platform, NivelaType.small, colors.muted)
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
fun LinkRow(nav: Nav) = OpenRow(R.drawable.nivela_ic_scan, linkTitle(), stringResource(R.string.nivela_link_note), { nav.show(Sheet.Link) })

@Composable
fun MirrorRow(settings: Settings, actions: NivelaActions) = SwitchRow(
    R.drawable.nivela_ic_mirror, stringResource(R.string.nivela_mirror), stringResource(R.string.nivela_mirror_note),
    settings.mirror, { on -> actions.update { it.copy(mirror = on) } },
)

/** Para quien no tiene un servidor en casa: este teléfono comparte sus lecturas en la red local. */
@Composable
fun EmbeddedCard(ui: NivelaUi, actions: NivelaActions) {
    val colors = NivelaTheme.colors
    val context = LocalContext.current
    val status = ui.embedded
    val available = status != EmbeddedServerStatus.Unavailable
    RowsCard(
        {
            SwitchRow(
                R.drawable.nivela_ic_phone, stringResource(R.string.nivela_embedded),
                stringResource(
                    when (status) {
                        EmbeddedServerStatus.Unavailable -> R.string.nivela_embedded_unavailable
                        EmbeddedServerStatus.Stopped -> R.string.nivela_embedded_note
                        is EmbeddedServerStatus.Running -> R.string.nivela_embedded_running
                        is EmbeddedServerStatus.Failed -> R.string.nivela_embedded_failed
                    },
                ),
                available && ui.settings.embeddedServer, { on -> actions.update { it.copy(embeddedServer = on) } }, enabled = available,
            )
        },
        {
            val port = (status as? EmbeddedServerStatus.Running)?.port ?: EmbeddedServerController.DEFAULT_PORT
            val address = ui.lanAddress?.let { "http://$it:$port" }
            Column(Modifier.padding(vertical = 12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Fact(stringResource(R.string.nivela_embedded_port), "$port")
                if (available) Fact(stringResource(R.string.nivela_embedded_address), address ?: stringResource(R.string.nivela_embedded_no_lan))
                if (status is EmbeddedServerStatus.Running) {
                    Fact(stringResource(R.string.nivela_server_key), ui.settings.embeddedSecret)
                    if (address != null) SmallButton(stringResource(R.string.nivela_embedded_share), {
                        val text = context.getString(R.string.nivela_embedded_share_text, address, ui.settings.embeddedSecret)
                        context.startActivity(Intent.createChooser(Intent(Intent.ACTION_SEND).setType("text/plain").putExtra(Intent.EXTRA_TEXT, text), null))
                    })
                }
                if (status is EmbeddedServerStatus.Failed) Text(status.reason, NivelaType.small, colors.ink)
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
