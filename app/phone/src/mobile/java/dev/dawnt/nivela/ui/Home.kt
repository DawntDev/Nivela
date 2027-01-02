// SPDX-License-Identifier: GPL-3.0-or-later
package dev.dawnt.nivela.ui

import android.content.Intent
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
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
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.unit.dp
import dev.dawnt.nivela.alarm.title
import dev.dawnt.nivela.data.ESP32
import dev.dawnt.nivela.data.EmbeddedServerController
import dev.dawnt.nivela.data.EmbeddedServerStatus
import dev.dawnt.nivela.data.MeshNode
import dev.dawnt.nivela.data.ServerConfig
import dev.dawnt.nivela.data.ServerStatus
import dev.dawnt.nivela.data.Settings
import dev.dawnt.nivela.data.Signal
import dev.dawnt.nivela.data.embeddedConnectUri
import tk.glucodata.NivelaQr
import tk.glucodata.R

@Composable
fun Home(ui: NivelaUi, state: DashboardState, nav: Nav, actions: NivelaActions) {
    val colors = NivelaTheme.colors
    Page(stringResource(R.string.nivela_tab_home), nav) {
        val server = ui.settings.server
        if (server != null) {
            StatusCard(server, ui, state) { nav.show(Sheet.Server) }
            Nodes(ui)
            WideButton(stringResource(R.string.nivela_mesh_manage), { nav.show(Sheet.Mesh) }, primary = false)
        } else {
            SourceStatusCard(ui, state)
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

internal enum class Arrival { Receiving, Waiting, Silent }

/** Lo primero que se quiere saber: si están llegando lecturas ahora. [DashboardState.late] avisa antes que [DashboardState.stale]. */
internal fun arrivalOf(state: DashboardState): Arrival = when {
    state.stale -> Arrival.Silent
    state.late -> Arrival.Waiting
    else -> Arrival.Receiving
}

/** Con servidor, una sola tarjeta: arriba si llegan lecturas y de dónde; abajo, el servidor. */
@Composable
private fun StatusCard(server: ServerConfig, ui: NivelaUi, state: DashboardState, onEdit: () -> Unit) {
    val colors = NivelaTheme.colors
    val arrival = arrivalOf(state)
    val last = state.latest?.let { stringResource(R.string.nivela_flow_last, ageText(it.timeMs, state.nowMs)) }
    val note = when {
        state.loading -> null
        arrival == Arrival.Receiving -> stringResource(
            when {
                !state.fromHome -> R.string.nivela_flow_phone
                ui.sensors.isEmpty() -> R.string.nivela_flow_server
                else -> R.string.nivela_flow_server_unheard
            },
        )
        // Un sensor guardado que no se oye casi siempre está lejos; sin conexión, el problema puede ser la red
        arrival == Arrival.Silent && ui.sensors.isNotEmpty() && ui.server.problem == null -> listOfNotNull(last, stringResource(R.string.nivela_flow_closer)).joinToString(" ")
        else -> last ?: stringResource(R.string.nivela_flow_none)
    }
    RowsCard(
        {
            Row(Modifier.fillMaxWidth().padding(vertical = 14.dp).semantics(mergeDescendants = true) { }, verticalAlignment = Alignment.CenterVertically) {
                val (icon, title) = when {
                    state.loading -> R.drawable.nivela_ic_clock to R.string.nivela_flow_loading
                    arrival == Arrival.Receiving -> R.drawable.nivela_ic_check to R.string.nivela_flow_receiving
                    arrival == Arrival.Waiting -> R.drawable.nivela_ic_clock to R.string.nivela_flow_waiting
                    else -> R.drawable.nivela_ic_warn to R.string.nivela_flow_silent
                }
                IconTile(icon, if (state.loading) colors.muted else if (arrival == Arrival.Receiving) colors.zones.inRange else colors.zones.high)
                Column(Modifier.weight(1f).padding(start = 14.dp)) {
                    Text(stringResource(title), NivelaType.title, colors.ink)
                    note?.let { Text(it, NivelaType.small, colors.muted, Modifier.padding(top = 2.dp)) }
                }
            }
        },
        { ServerRow(server, ui.server, state.nowMs, tile = false, onEdit = onEdit) },
    )
}

/** Sin servidor: cuál es la fuente de la verdad en este teléfono ahora mismo. */
@Composable
private fun SourceStatusCard(ui: NivelaUi, state: DashboardState) {
    val colors = NivelaTheme.colors
    val (title, note, pill, ok) = when {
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

internal enum class MeshLedState { Sending, Online, Deaf, Warning, Offline }

/** Gris: apagado. Verde que parpadea: oye el sensor y manda datos. Verde fijo: encendido. Amarillo: no llega señal. */
internal fun meshLedState(node: MeshNode): MeshLedState = when {
    !node.online -> MeshLedState.Offline
    node.ageSeconds > 45 -> MeshLedState.Warning
    node.deaf -> MeshLedState.Deaf
    node.leader || node.heard -> MeshLedState.Sending
    else -> MeshLedState.Online
}

/** Desde cuándo un nodo encendido no oye el sensor, o `null` si lo oye. */
@Composable
internal fun deafText(node: MeshNode): String? = when {
    !node.online || !node.deaf -> null
    node.bluetoothStopped -> stringResource(
        if (node.platform == ESP32) R.string.nivela_node_bluetooth_stopped_board else R.string.nivela_node_bluetooth_stopped,
        ageText(0, (node.bluetoothAgeSeconds ?: 0) * 1000),
    )
    node.sensorAgeSeconds == null -> stringResource(R.string.nivela_node_deaf_never)
    // Solo se culpa a la distancia si se sabe que el Bluetooth funciona
    node.bluetoothAgeSeconds != null -> stringResource(R.string.nivela_node_far_since, ageText(0, node.sensorAgeSeconds * 1000))
    else -> stringResource(R.string.nivela_node_deaf_since, ageText(0, node.sensorAgeSeconds * 1000))
}

@Composable
internal fun MeshLed(state: MeshLedState, modifier: Modifier = Modifier) {
    val colors = NivelaTheme.colors
    val label = stringResource(
        when (state) {
            MeshLedState.Sending -> R.string.nivela_node_state_sending
            MeshLedState.Online -> R.string.nivela_node_state_online
            MeshLedState.Deaf -> R.string.nivela_node_state_deaf
            MeshLedState.Warning -> R.string.nivela_node_state_warning
            MeshLedState.Offline -> R.string.nivela_node_state_offline
        },
    )
    val dotColor by animateColorAsState(
        targetValue = when (state) {
            MeshLedState.Sending, MeshLedState.Online -> colors.zones.inRange
            MeshLedState.Deaf, MeshLedState.Warning -> colors.zones.high
            MeshLedState.Offline -> colors.muted.copy(alpha = 0.45f)
        },
        animationSpec = tween(200, easing = Motion.EaseOut),
        label = "meshLedColor",
    )
    val pulse = if (state == MeshLedState.Sending) {
        rememberInfiniteTransition(label = "meshPulse").animateFloat(
            initialValue = 0f,
            targetValue = 1f,
            animationSpec = infiniteRepeatable(tween(1400, easing = Motion.EaseInOut), RepeatMode.Restart),
            label = "meshPulsePhase",
        )
    } else null

    Box(
        modifier
            .size(18.dp)
            .semantics { contentDescription = label }
            .drawBehind {
                val r = 5.dp.toPx()
                val c = center
                if (pulse != null) {
                    val p = pulse.value
                    drawCircle(
                        color = dotColor.copy(alpha = (1f - p) * 0.55f),
                        radius = r + (r * 1.15f * p),
                        center = c,
                    )
                }
                drawCircle(color = dotColor, radius = r, center = c)
            },
    )
}

/** Icono Wi-Fi de 3 arcos que refleja el nivel de señal del nodo. */
@Composable
internal fun WifiSignal(signal: Signal, warning: Boolean = false, modifier: Modifier = Modifier) {
    val colors = NivelaTheme.colors
    val level = when (signal) {
        Signal.Excellent -> 3
        Signal.Good -> 2
        Signal.Weak -> 1
        Signal.None -> 0
    }
    val activeColor by animateColorAsState(
        targetValue = if (warning || level == 1) colors.zones.high else colors.zones.inRange,
        animationSpec = tween(220, easing = Motion.EaseOut),
        label = "wifiColor",
    )
    val offColor = colors.muted
    val a1 = animateFloatAsState(if (level >= 1) 1f else 0.22f, tween(220, easing = Motion.EaseOut), label = "wifiArc1")
    val a2 = animateFloatAsState(if (level >= 2) 1f else 0.22f, tween(220, easing = Motion.EaseOut), label = "wifiArc2")
    val a3 = animateFloatAsState(if (level >= 3) 1f else 0.22f, tween(220, easing = Motion.EaseOut), label = "wifiArc3")
    val dotAlpha = animateFloatAsState(if (level > 0) 1f else 0.35f, tween(220, easing = Motion.EaseOut), label = "wifiDot")

    Canvas(modifier.size(20.dp)) {
        val w = size.width
        val h = size.height
        val stroke = Stroke(width = 2.dp.toPx(), cap = StrokeCap.Round)
        val cx = w * 0.5f
        val cy = h * 0.78f

        fun arc(radius: Float, lit: Boolean, alpha: Float) {
            drawArc(
                color = (if (lit) activeColor else offColor).copy(alpha = alpha),
                startAngle = -135f,
                sweepAngle = 90f,
                useCenter = false,
                topLeft = Offset(cx - radius, cy - radius),
                size = Size(radius * 2f, radius * 2f),
                style = stroke,
            )
        }

        arc(w * 0.56f, level >= 3, a3.value)
        arc(w * 0.38f, level >= 2, a2.value)
        arc(w * 0.20f, level >= 1, a1.value)
        drawCircle(
            color = (if (level > 0) activeColor else offColor).copy(alpha = dotAlpha.value),
            radius = 1.4.dp.toPx(),
            center = Offset(cx, cy),
        )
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
                val state = meshLedState(node)
                Row(
                    Modifier.fillMaxWidth().padding(vertical = 12.dp).semantics(mergeDescendants = true) { },
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    MeshLed(state)
                    Column(Modifier.weight(1f).padding(horizontal = 12.dp)) {
                        Text(node.name, NivelaType.label, colors.ink, maxLines = 1)
                        val detail = listOfNotNull(
                            node.platform.takeIf { it.isNotBlank() },
                            node.version?.let { "v$it" },
                        ).joinToString(" · ")
                        if (detail.isNotEmpty()) Text(detail, NivelaType.small, colors.muted, maxLines = 1)
                        deafText(node)?.let { Text(it, NivelaType.smallStrong, colors.ink, Modifier.padding(top = 2.dp)) }
                    }
                    Column(horizontalAlignment = Alignment.End) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(5.dp),
                        ) {
                            WifiSignal(node.signal, warning = state == MeshLedState.Warning)
                            val primary = when {
                                !node.online -> stringResource(R.string.nivela_node_state_offline)
                                node.rssi != null -> "${node.rssi} dBm"
                                else -> stringResource(R.string.nivela_online)
                            }
                            Text(primary, NivelaType.smallStrong.copy(fontFeatureSettings = "tnum"), colors.ink)
                        }
                        val secondary = when {
                            !node.online -> ageText(0, node.ageSeconds * 1000)
                            node.rssi != null -> stringResource(node.signal.label)
                            else -> stringResource(R.string.nivela_no_sensor_near)
                        }
                        Text(secondary, NivelaType.small, colors.muted)
                    }
                }
            }
        }.toTypedArray(),
    )
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun ServerRow(server: ServerConfig, status: ServerStatus, nowMs: Long, tile: Boolean = true, onEdit: () -> Unit) {
    val colors = NivelaTheme.colors
    Column(Modifier.padding(vertical = 12.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            if (tile) IconTile(R.drawable.nivela_ic_server, if (status.problem == null) colors.zones.inRange else colors.zones.high)
            Column(Modifier.weight(1f).padding(start = if (tile) 14.dp else 0.dp, end = 14.dp)) {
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
