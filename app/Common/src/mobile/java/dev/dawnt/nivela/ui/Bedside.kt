// SPDX-License-Identifier: GPL-3.0-or-later
package dev.dawnt.nivela.ui

import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.em
import dev.dawnt.nivela.domain.GlucoseZone
import dev.dawnt.nivela.domain.Trend
import dev.dawnt.nivela.domain.formatGlucose
import dev.dawnt.nivela.domain.zoneOf
import kotlinx.coroutines.delay
import tk.glucodata.R

val BedsideBackground = Color(0xFF02040F)
private val Resting = Color(0xFFB9C6F2)
private val Quiet = Color(0xFF8593C4)
private const val AWAKE_MS = 5_000L

/** Pantalla de noche: la lectura, la hora y, si suena la alarma, un botón que se acierta medio dormido. */
@Composable
fun Bedside(state: DashboardState, ringing: Boolean, onStop: () -> Unit, onExit: () -> Unit, modifier: Modifier = Modifier) {
    // Sin tocar la pantalla unos segundos, «Salir» se atenúa
    var touches by remember { mutableIntStateOf(0) }
    var awake by remember { mutableStateOf(true) }
    LaunchedEffect(touches) {
        awake = true
        delay(AWAKE_MS)
        awake = false
    }
    val exitAlpha = animateFloatAsState(if (awake || ringing) 1f else 0.55f, tween(600), label = "exit")

    BoxWithConstraints(
        modifier
            .fillMaxSize()
            .background(BedsideBackground)
            .pointerInput(Unit) {
                awaitPointerEventScope {
                    while (true) if (awaitPointerEvent(PointerEventPass.Initial).changes.any { it.pressed && !it.previousPressed }) touches++
                }
            }
            .safeDrawingPadding()
            .padding(horizontal = 20.dp, vertical = 12.dp),
    ) {
        val width = maxWidth
        val height = maxHeight
        val sideways = width > height && height < 520.dp
        val exit = @Composable { m: Modifier ->
            PillButton(
                stringResource(R.string.nivela_exit), R.drawable.nivela_ic_close, Quiet.copy(alpha = 0.16f), Resting, onExit,
                m.graphicsLayer { alpha = exitAlpha.value },
            )
        }
        val reading = when {
            ringing && sideways -> minOf(width * 0.24f, height * 0.4f)
            ringing -> minOf(width * 0.46f, height * 0.28f)
            sideways -> minOf(width * 0.46f, height * 0.4f)
            else -> minOf(width * 0.46f, height * 0.44f)
        }
        // Teléfono acostado y sonando: el botón va al lado, para no encoger la lectura
        if (ringing && sideways) {
            Row(Modifier.fillMaxSize(), horizontalArrangement = Arrangement.spacedBy(24.dp)) {
                Box(Modifier.weight(1f).fillMaxHeight(), Alignment.Center) { NightReading(state, reading, width / 2, height, false) }
                Column(Modifier.weight(1f).fillMaxHeight(), horizontalAlignment = Alignment.End) {
                    exit(Modifier)
                    Box(Modifier.weight(1f), Alignment.Center) { StopButton(onStop, height * 0.4f) }
                }
            }
        } else {
            Column(Modifier.fillMaxSize()) {
                if (!sideways) exit(Modifier.align(Alignment.End))
                Box(Modifier.weight(1f).fillMaxWidth(), Alignment.Center) {
                    NightReading(state, reading, width, height, !ringing)
                }
                if (ringing) StopButton(onStop, (height * 0.24f).coerceIn(80.dp, 208.dp), Modifier.align(Alignment.CenterHorizontally))
            }
            if (sideways) exit(Modifier.align(Alignment.TopEnd))
        }
    }
}

@Composable
private fun NightReading(state: DashboardState, size: Dp, width: Dp, height: Dp, showAge: Boolean) {
    val latest = state.latest
    val zone = latest?.let { zoneOf(it.mgdl, state.range) } ?: GlucoseZone.InRange
    val color by animateColorAsState(
        if (state.stale || zone == GlucoseZone.InRange) Resting else ZonesOnDark[zone], tween(600), label = "zone",
    )
    val clock = rememberClock()
    // Se mueve unos píxeles cada minuto para no marcar una pantalla OLED
    val step = ((state.nowMs / 60_000) % 5).toInt() - 2

    Column(
        Modifier.verticalScroll(rememberScrollState()).offset((step * 3).dp, (step * 2).dp),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Text(clock.time(state.nowMs), NivelaType.display.sized(minOf(48.dp, width * 0.12f, height * 0.11f), FontWeight.Medium), Quiet)
        val spoken = latest?.let { stringResource(R.string.nivela_reading_a11y, formatGlucose(it.mgdl, state.unit), state.unit.label) }.orEmpty()
        Box(Modifier.padding(vertical = 8.dp).graphicsLayer { alpha = if (state.stale) 0.45f else 1f }.semantics { contentDescription = spoken }) {
            val style = NivelaType.display.sized(size, FontWeight.Bold).copy(lineHeight = 0.95.em)
            if (latest == null) Text("--", style, color) else Count(latest.mgdl, state.unit, style, color)
        }
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            val textSize = minOf(36.dp, width * 0.075f, height * 0.09f)
            if (!state.stale && state.trend != Trend.None) {
                val angle = animateFloatAsState(state.trend.angle, Motion.Turn, label = "trend")
                Icon(R.drawable.nivela_ic_arrow, Resting, Modifier.graphicsLayer { rotationZ = angle.value }, textSize * 1.25f)
            }
            Text(
                when {
                    latest == null -> stringResource(R.string.nivela_waiting)
                    state.stale -> stringResource(R.string.nivela_no_signal)
                    else -> stateText(zone, state.trend)
                },
                NivelaType.headline.sized(textSize, FontWeight.SemiBold).copy(textAlign = TextAlign.Center), Resting,
                Modifier.weight(1f, fill = false).semantics { liveRegion = LiveRegionMode.Polite },
            )
        }
        if (showAge && latest != null) {
            val age = ageText(latest.timeMs, state.nowMs)
            Text(
                if (state.stale) stringResource(R.string.nivela_last_reading, age)
                else stringResource(R.string.nivela_delta_age, deltaText(state.delta, state.unit), age),
                NivelaType.body.copy(textAlign = TextAlign.Center), Quiet, Modifier.padding(top = 8.dp),
            )
        }
    }
}

@Composable
private fun StopButton(onStop: () -> Unit, minHeight: Dp, modifier: Modifier = Modifier) {
    Pressable(
        onStop, Color(0xFFE6F0FF), Resting,
        modifier.widthIn(max = 640.dp).fillMaxWidth().heightIn(min = minHeight), RoundedCornerShape(36.dp),
    ) {
        Text(stringResource(R.string.nivela_stop_alarm), NivelaType.headline.sized(44.dp, FontWeight.Bold), Color(0xFF0A1238))
    }
}

/** Tamaño ligado a la pantalla: aquí todo se dimensiona para caber, no según la letra del sistema. */
@Composable
private fun TextStyle.sized(size: Dp, weight: FontWeight): TextStyle =
    copy(fontSize = with(LocalDensity.current) { size.toSp() }, lineHeight = 1.15.em, fontWeight = weight)
