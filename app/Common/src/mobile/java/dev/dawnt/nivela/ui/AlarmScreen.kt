// SPDX-License-Identifier: GPL-3.0-or-later
package dev.dawnt.nivela.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.em
import dev.dawnt.nivela.alarm.Alarm
import dev.dawnt.nivela.alarm.AlarmState
import dev.dawnt.nivela.alarm.changeText
import dev.dawnt.nivela.alarm.predictedText
import dev.dawnt.nivela.alarm.title
import dev.dawnt.nivela.domain.AlarmKind
import dev.dawnt.nivela.domain.Trend
import dev.dawnt.nivela.domain.formatGlucose
import tk.glucodata.R

private val Night = Color(0xFF050B28)

private fun colorOf(kind: AlarmKind) = when (kind) {
    AlarmKind.Urgent -> Color(0xFF1A3FA8)
    AlarmKind.Low, AlarmKind.Forecast, AlarmKind.Falling -> Color(0xFF1B5FB4)
    AlarmKind.High, AlarmKind.Rising -> Color(0xFFB83A1B)
    AlarmKind.Lost -> Color(0xFF3F4770)
}

/** Se lee desde la cama y sin lentes: una cifra, una flecha y un solo botón. */
@Composable
fun AlarmScreen(state: AlarmState, onSilence: () -> Unit, onDone: (openNivela: Boolean) -> Unit) {
    when (state) {
        AlarmState.Quiet -> Box(Modifier.fillMaxSize().background(Night))
        is AlarmState.Ringing -> Frame(state.alarm, colorOf(state.alarm.kind), true, titleOf(state.alarm), null) { height ->
            Pressable(onSilence, Color.White, Color.White, Modifier.widthIn(max = 640.dp).fillMaxWidth().height(height), RoundedCornerShape(40.dp)) {
                Column(horizontalAlignment = Alignment.CenterHorizontally) {
                    Text(stringResource(R.string.nivela_silence), NivelaType.headline.fixed(42.dp), colorOf(state.alarm.kind))
                    // La prueba no: esa vuelve a Ajustes
                    if (!state.alarm.test) Text(stringResource(R.string.nivela_silence_opens), NivelaType.label.fixed(19.dp), colorOf(state.alarm.kind))
                }
            }
        }
        is AlarmState.Silenced -> {
            val alarm = state.alarm
            val until = rememberClock().time(state.untilMs)
            val note = when {
                alarm.test -> stringResource(R.string.nivela_test_note)
                alarm.kind == AlarmKind.Urgent || alarm.kind == AlarmKind.Low -> stringResource(R.string.nivela_silenced_low, until)
                else -> stringResource(R.string.nivela_silenced_note, until)
            }
            Frame(alarm, Night, false, stringResource(if (alarm.test) R.string.nivela_test_done else R.string.nivela_silenced), note) {
                Pressable({ onDone(!alarm.test) }, Color(0xFF1D2D78), Color.White, Modifier.widthIn(max = 640.dp).fillMaxWidth().heightIn(min = 60.dp)) {
                    Text(stringResource(if (alarm.test) R.string.nivela_back_settings else R.string.nivela_open_nivela), NivelaType.label, Color.White, Modifier.padding(16.dp))
                }
            }
        }
    }
}

@Composable
private fun titleOf(alarm: Alarm): String = stringResource(alarm.kind.title).let { if (alarm.test) stringResource(R.string.nivela_alarm_test, it) else it }

@Composable
private fun Frame(alarm: Alarm, background: Color, ringing: Boolean, title: String, note: String?, button: @Composable (height: Dp) -> Unit) {
    BoxWithConstraints(Modifier.fillMaxSize().background(background).safeDrawingPadding().padding(20.dp)) {
        val width = maxWidth
        val height = maxHeight
        val sideways = width > height && height < 520.dp
        val body = @Composable { modifier: Modifier, room: Dp -> Message(alarm, title, note, ringing, room, height, modifier) }
        if (sideways) Row(Modifier.fillMaxSize(), Arrangement.spacedBy(24.dp), Alignment.CenterVertically) {
            body(Modifier.weight(1f), width / 2)
            Box(Modifier.weight(1f), Alignment.Center) { button(height * 0.6f) }
        } else Column(Modifier.fillMaxSize(), horizontalAlignment = Alignment.CenterHorizontally) {
            Box(Modifier.weight(1f).fillMaxWidth(), Alignment.Center) { body(Modifier, width) }
            button((height * 0.24f).coerceIn(120.dp, 220.dp))
        }
    }
}

@Composable
private fun Message(alarm: Alarm, title: String, note: String?, ringing: Boolean, width: Dp, height: Dp, modifier: Modifier) {
    val value = formatGlucose(alarm.mgdl, alarm.unit)
    val lost = alarm.kind == AlarmKind.Lost
    val arrow = if (alarm.trend.double) 0.9f else 0.6f
    val size = minOf(width / (value.length.coerceAtLeast(2) * 0.56f + arrow), height * 0.34f, 190.dp) * if (ringing) 1f else 0.7f
    Column(modifier.verticalScroll(rememberScrollState()), horizontalAlignment = Alignment.CenterHorizontally) {
        Text(title, NivelaType.headline.fixed(minOf(32.dp, width * 0.085f)), Color.White, Modifier.semantics { heading(); liveRegion = LiveRegionMode.Assertive })
        val spoken = stringResource(R.string.nivela_reading_a11y, value, alarm.unit.label) + if (alarm.trend == Trend.None || lost) "" else ", " + stringResource(alarm.trend.label)
        Row(Modifier.padding(vertical = 10.dp).clearAndSetSemantics { contentDescription = spoken }, Arrangement.spacedBy(12.dp), Alignment.CenterVertically) {
            Text(value, NivelaType.display.fixed(size).copy(lineHeight = 0.95.em), Color.White.copy(alpha = if (lost) 0.6f else 1f), maxLines = 1)
            if (!lost && alarm.trend != Trend.None) TrendArrow(alarm.trend, Color.White, size * 0.36f)
        }
        val detail = if (lost) stringResource(R.string.nivela_last_reading_at, rememberClock().time(alarm.readingMs))
        else LocalContext.current.changeText(alarm.deltaMgdl, alarm.unit)
        Text(detail, NivelaType.body.copy(textAlign = TextAlign.Center), Color.White)
        LocalContext.current.predictedText(alarm)?.let { Text(it, NivelaType.label.copy(textAlign = TextAlign.Center), Color.White, Modifier.padding(top = 4.dp)) }
        if (note != null) Text(note, NivelaType.body.copy(textAlign = TextAlign.Center), Color(0xFFB9C6F2), Modifier.padding(top = 14.dp).widthIn(max = 360.dp))
    }
}

/** Ligado a la pantalla y no a la letra del sistema: aquí todo ya es enorme y tiene que caber. */
@Composable
private fun TextStyle.fixed(size: Dp): TextStyle = copy(fontSize = with(LocalDensity.current) { size.toSp() }, lineHeight = 1.15.em, textAlign = TextAlign.Center)
