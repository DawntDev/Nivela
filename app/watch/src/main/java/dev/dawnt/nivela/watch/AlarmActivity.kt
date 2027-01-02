// SPDX-License-Identifier: GPL-3.0-or-later
package dev.dawnt.nivela.watch

import android.os.Build
import android.os.Bundle
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.animateColor
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.animation.core.updateTransition
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ColorFilter
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.lifecycleScope
import androidx.wear.compose.material3.ButtonDefaults
import androidx.wear.compose.material3.EdgeButton
import androidx.wear.compose.material3.EdgeButtonSize
import androidx.wear.compose.material3.MaterialTheme
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/** Lo que enseña la pantalla de alarma. */
private sealed interface Scene {
    val alarm: Alarm

    data class Ringing(override val alarm: Alarm) : Scene

    /** @param phone si el teléfono también calló; null mientras contesta */
    data class Silenced(override val alarm: Alarm, val untilMs: Long, val phone: Boolean?) : Scene
}

/** La alarma a pantalla completa, con la misma animación que la del teléfono (ui/Bedside.kt). */
class AlarmActivity : ComponentActivity() {
    private var silenced by mutableStateOf<Scene.Silenced?>(null)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (Build.VERSION.SDK_INT >= 27) {
            setShowWhenLocked(true)
            setTurnScreenOn(true)
        }
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        val store = Store.of(this)
        setContent {
            val ringing by store.alarm.collectAsStateWithLifecycle()
            val scene = ringing?.let(Scene::Ringing) ?: silenced
            LaunchedEffect(scene == null) { if (scene == null) finish() }
            // Otra alarma empezó después de silenciar la anterior
            LaunchedEffect(ringing?.id) { if (ringing != null) silenced = null }
            LaunchedEffect(silenced?.alarm?.id) {
                if (silenced != null) {
                    delay(20_000)
                    finish()
                }
            }
            // Mientras suena, el gesto de volver no hace nada: solo se silencia a propósito
            BackHandler { if (ringing == null) finish() }
            MaterialTheme { scene?.let { AlarmScreen(it, rememberNow(), ::silence, ::finish) } }
        }
    }

    private fun silence(alarm: Alarm) {
        silenced = Scene.Silenced(alarm, System.currentTimeMillis() + alarm.pauseMs, null)
        Ringer.silence(this, alarm)
        lifecycleScope.launch {
            val heard = silenceOnPhone(applicationContext, alarm)
            silenced = silenced?.copy(phone = heard)
        }
    }
}

@Composable
private fun AlarmScreen(scene: Scene, nowMs: Long, onSilence: (Alarm) -> Unit, onDone: () -> Unit) {
    val ringing = scene is Scene.Ringing
    val (fill, light) = Palette.alarm(scene.alarm.kind)
    // Entra desde negro, aunque la pantalla se abra ya con la alarma sonando
    var entered by remember { mutableStateOf(false) }
    LaunchedEffect(Unit) { entered = true }
    val mood = updateTransition(ringing && entered, label = "mood")
    val background by mood.animateColor({ tween(650, easing = Motion.EaseInOut) }, label = "background") { if (it) fill else Color.Black }
    val strength = animateFloatAsState(if (ringing && entered) 1f else 0f, tween(550, easing = Motion.EaseInOut), label = "strength")
    val pulse = rememberInfiniteTransition(label = "pulse")
        .animateFloat(0f, 1f, infiniteRepeatable(tween(1_400, easing = Motion.EaseInOut), RepeatMode.Reverse), label = "pulse")
    Round(
        Modifier.drawBehind {
            drawRect(background)
            if (strength.value > 0.005f) drawRect(
                Brush.radialGradient(
                    listOf(light.copy(alpha = (0.14f + 0.22f * pulse.value) * strength.value), Color.Transparent),
                    Offset(size.width / 2, size.height * 0.46f), size.maxDimension * (0.48f + 0.24f * pulse.value),
                ),
            )
        },
    ) { face ->
        AnimatedContent(
            scene, Modifier.fillMaxSize(), contentKey = { it is Scene.Ringing }, label = "scene",
            transitionSpec = {
                (fadeIn(tween(260)) + slideInVertically(tween(320, easing = Motion.EaseOut)) { it / 14 }) togetherWith
                    (fadeOut(tween(180)) + slideOutVertically(tween(220)) { it / 18 })
            },
        ) { now ->
            Column(Modifier.fillMaxSize(), horizontalAlignment = Alignment.CenterHorizontally) {
                Column(
                    Modifier.weight(1f).padding(top = face.of(28)).widthIn(max = face.of(370)),
                    verticalArrangement = Arrangement.spacedBy(face.of(16), Alignment.CenterVertically),
                    horizontalAlignment = Alignment.CenterHorizontally,
                ) { if (now is Scene.Silenced) Silenced(now, face) else Ringing(now.alarm, nowMs, face) }
                if (now is Scene.Ringing) EdgeButton(
                    onClick = { onSilence(now.alarm) }, buttonSize = EdgeButtonSize.Medium,
                    colors = ButtonDefaults.buttonColors(containerColor = Color.White, contentColor = fill),
                ) { Words(stringResource(R.string.silence), Type.title, fill) }
                else EdgeButton(
                    onClick = onDone, buttonSize = EdgeButtonSize.Medium,
                    colors = ButtonDefaults.buttonColors(containerColor = Palette.subtle, contentColor = Palette.ink),
                ) { Words(stringResource(R.string.done), Type.title, Palette.ink) }
            }
        }
    }
}

@Composable
private fun Ringing(alarm: Alarm, nowMs: Long, face: Face) {
    val title = stringResource(alarm.kind.title)
    val value = formatGlucose(alarm.mgdl, alarm.unit)
    Words(if (alarm.test) "${stringResource(R.string.alarm_test)}: $title" else title, Type.title, Color.White, Modifier.widthIn(max = face.of(300)), lines = if (alarm.kind == AlarmKind.Lost) 2 else 1)
    if (alarm.kind == AlarmKind.Lost) return Words(stringResource(R.string.last_value, value, ageText(alarm.atMs, nowMs)), Type.body, Color.White, lines = 2)
    Count(alarm.mgdl, alarm.unit, face.of(140), Color.White, fromZero = false)
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(face.of(14))) {
        if (alarm.trend != Trend.None) Arrow(alarm.trend, Color.White, face.of(44))
        val ahead = alarm.predicted
        if (ahead != null) Words(stringResource(R.string.predicted, formatGlucose(ahead, alarm.unit), 30), Type.label, Color.White, Modifier.weight(1f, fill = false))
        else Words(deltaText(alarm.delta, alarm.unit), Type.label, Color.White)
    }
}

@Composable
private fun Silenced(scene: Scene.Silenced, face: Face) {
    val alone = scene.phone == false
    if (!alone) Image(
        painterResource(R.drawable.nivela_ic_check), null, Modifier.size(face.of(60)),
        colorFilter = ColorFilter.tint(Palette.zone(Zone.InRange)),
    )
    val until = clockText(scene.untilMs)
    Words(
        stringResource(if (alone) R.string.silenced_here else if (scene.alarm.test) R.string.test_done else if (scene.alarm.pauseMs != SNOOZE_MS) R.string.silenced_plain else R.string.silenced),
        Type.title, Palette.ink, Modifier.widthIn(max = face.of(300)), lines = 2,
    )
    // El teléfono manda «Alta» como High, con su propia pausa: esa sí dice a qué hora vuelve
    val plain = scene.alarm.kind == AlarmKind.Urgent || scene.alarm.kind == AlarmKind.High && scene.alarm.pauseMs == SNOOZE_MS
    if (alone || !scene.alarm.test && !plain) Words(
        when {
            alone -> stringResource(R.string.silenced_here_note)
            scene.alarm.kind == AlarmKind.Low || scene.alarm.kind == AlarmKind.Forecast -> stringResource(R.string.silenced_low, until)
            else -> stringResource(R.string.silenced_note, until)
        },
        Type.body, Palette.muted, lines = 3,
    )
}
