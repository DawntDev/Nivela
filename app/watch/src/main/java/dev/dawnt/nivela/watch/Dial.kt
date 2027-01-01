// SPDX-License-Identifier: GPL-3.0-or-later
package dev.dawnt.nivela.watch

import android.view.ViewConfiguration
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.focusable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.drag
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.GenericShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.MotionDurationScale
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.RoundRect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.PathOperation
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.rotate
import androidx.compose.ui.graphics.drawscope.scale
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.rotary.onRotaryScrollEvent
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.ProgressBarRangeInfo
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.progressBarRangeInfo
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.setProgress
import androidx.compose.ui.unit.dp
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.roundToInt
import kotlinx.coroutines.delay

/** Lo que se ajusta con el aro: de [step] en [step] hasta [most], y [turn] es lo que suma una vuelta. */
data class Scale(val step: Double, val most: Double, val turn: Double) {
    /** El paso más cercano, sin llegar a cero. */
    fun snap(raw: Double): Double = ((raw / step).roundToInt() * step).coerceIn(step, most)
    fun moved(from: Double, steps: Int): Double = snap(from + steps * step)
}

/** Cuánto giró el dedo, por el lado corto: pasar por las doce no cuenta como una vuelta atrás. */
fun turned(from: Float, to: Float): Float = ((to - from + 540f) % 360f) - 180f

/**
 * Si el dedo, que empezó en [from] (respecto al centro, sobre 480), sigue la curva del borde. Desde la izquierda y
 * casi recto hacia la derecha es el gesto de volver, que en un reloj empieza justo en esa orilla.
 */
fun turns(from: Offset, by: Offset): Boolean {
    if (from.x < -110f && by.x > abs(by.y) * 1.6f) return false
    val length = from.getDistance()
    val along = abs(from.x * by.y - from.y * by.x) / length
    val across = abs(from.x * by.x + from.y * by.y) / length
    return along > across
}

private const val BAND = 12
private const val EDGE = 10
private const val INSIDE = 158 // Más al centro ya no es el borde: ahí el gesto hacia la derecha vuelve atrás
private const val START = 7f // Grados que hay que girar para empezar: un roce no mueve una dosis

/** La cantidad, con el borde del reloj como mando: se gira con el dedo desde cualquier punto, o con la corona. */
@Composable
fun Dial(
    amount: Double, scale: Scale, color: Color, unit: String, face: Face,
    type: String, onType: () -> Unit, typeLabel: String, note: String?, onChange: (Double) -> Unit, save: () -> Unit,
) {
    val now by rememberUpdatedState(amount)
    val rules by rememberUpdatedState(scale)
    val change by rememberUpdatedState(onChange)
    val haptics = LocalHapticFeedback.current
    val set = { next: Double ->
        if (next != now) {
            haptics.performHapticFeedback(HapticFeedbackType.SegmentTick)
            change(next)
        }
    }
    val focus = remember { FocusRequester() }
    var crown by remember { mutableFloatStateOf(0f) }
    var untouched by remember { mutableStateOf(true) } // Cada vez que se abre, hasta que se gira
    val notch = LocalContext.current.let { ViewConfiguration.get(it).getScaledVerticalScrollFactor() }
    LaunchedEffect(Unit) { focus.requestFocus() }
    val spoken = "${plain(amount)} $unit, $type"
    Box(
        Modifier.fillMaxSize().onRotaryScrollEvent {
            crown += it.verticalScrollPixels
            val steps = (crown / notch).toInt()
            crown -= steps * notch
            if (steps != 0) {
                untouched = false
                set(rules.moved(now, steps))
            }
            true
        }.focusRequester(focus).focusable().pointerInput(Unit) {
            val px = size.width / 480f
            val center = Offset(size.width / 2f, size.height / 2f)
            fun angle(at: Offset) = atan2(at.y - center.y, at.x - center.x) * 180f / PI.toFloat()
            awaitEachGesture {
                val down = awaitFirstDown()
                if ((down.position - center).getDistance() < INSIDE * px) return@awaitEachGesture
                // Primero, hacia dónde va. Hasta saberlo no se toca el gesto, para que el de volver lo pueda tomar
                while (true) {
                    val move = awaitPointerEvent().changes.firstOrNull { it.id == down.id } ?: return@awaitEachGesture
                    if (!move.pressed) return@awaitEachGesture
                    val by = move.position - down.position
                    if (by.getDistance() < viewConfiguration.touchSlop * 0.6f) continue
                    if (!turns((down.position - center) / px, by)) return@awaitEachGesture
                    move.consume()
                    break
                }
                var last = angle(down.position)
                var raw = now
                var going = false
                drag(down.id) {
                    it.consume()
                    val next = angle(it.position)
                    val by = turned(last, next)
                    if (!going && abs(by) < START) return@drag
                    if (going) raw += by / 360f * rules.turn
                    untouched = false
                    going = true // Cuenta desde aquí: lo girado antes no hace saltar la cantidad
                    last = next
                    set(rules.snap(raw))
                }
            }
        }.semantics {
            contentDescription = spoken
            progressBarRangeInfo = ProgressBarRangeInfo(amount.toFloat(), scale.step.toFloat()..scale.most.toFloat())
            setProgress { set(scale.snap(it.toDouble())); true }
        },
    ) {
        Canvas(Modifier.fillMaxSize()) {
            val px = size.width / 480f
            drawCircle(Palette.row, (240 - EDGE - BAND / 2) * px, style = Stroke(BAND * px))
        }
        TurnHint(untouched)
        Column(
            Modifier.align(Alignment.TopCenter).padding(top = face.of(36)).height(face.of(206)),
            Arrangement.Center, Alignment.CenterHorizontally,
        ) {
            val text = plain(amount)
            val wide = text.length + unit.length > 5
            Row(Modifier.padding(horizontal = face.of(60)), Arrangement.spacedBy(face.of(10))) {
                val size = with(LocalDensity.current) { face.of(if (wide) 96 else 122).toSp() }
                Counter(amount, scale.step, Type.number.copy(fontSize = size), Palette.ink, Modifier.alignByBaseline())
                Words(unit, Type.title.copy(fontSize = size * 0.38f), Palette.muted, Modifier.alignByBaseline())
            }
            if (note != null) Words(note, Type.label, color, Modifier.padding(bottom = face.of(4)).widthIn(max = face.of(350)))
        }
        // El tipo, o la comida: lo que se toca es más alto que lo que se ve
        Box(
            Modifier.align(Alignment.TopCenter).padding(top = face.of(232)).height(maxOf(48.dp, face.of(100))).widthIn(min = face.of(160), max = face.of(372))
                .clip(CircleShape).clickable(onClickLabel = typeLabel, role = Role.Button, onClick = onType),
            Alignment.Center,
        ) {
            Row(
                Modifier.clip(CircleShape).background(Palette.row).padding(horizontal = face.of(28), vertical = face.of(15)),
                Arrangement.spacedBy(face.of(10)), Alignment.CenterVertically,
            ) {
                Words(type, Type.title, color, Modifier.weight(1f, fill = false))
                Icon(R.drawable.nivela_ic_swap, Palette.muted, face.of(30))
            }
        }
        Box(
            Modifier.align(Alignment.BottomCenter).fillMaxWidth().height(face.of(480 - SAVE_TOP)).clip(SaveShape).background(Palette.action)
                .clickable(role = Role.Button, onClick = save),
            Alignment.TopCenter,
        ) { Words(stringResource(R.string.save), Type.title, Palette.onAction, Modifier.padding(top = face.of(24)).width(face.of(190))) }
    }
}

private const val TAIL = 38f
private const val REACH = 46f
private const val LEAD = 20f

/** Un trazo que recorre el borde derecho, de ida y de vuelta: por ahí se gira. Se va con la primera girada. */
@Composable
private fun TurnHint(visible: Boolean) {
    val shown by animateFloatAsState(if (visible) 1f else 0f, tween(200, easing = Motion.EaseOut), label = "hint")
    val pass = remember { Animatable(0f) }
    var back by remember { mutableStateOf(false) }
    LaunchedEffect(visible) {
        if (!visible) return@LaunchedEffect
        // Con las animaciones quitadas en el reloj, el trazo se queda quieto
        if (coroutineContext[MotionDurationScale]?.scaleFactor == 0f) {
            pass.snapTo(0.5f)
            return@LaunchedEffect
        }
        delay(400)
        while (true) {
            pass.snapTo(0f)
            pass.animateTo(1f, tween(1300, easing = LinearEasing))
            back = !back
            delay(500)
        }
    }
    // El degradado empieza en [LEAD] y no en cero: justo en su costura se escapa un punto de color
    val stroke = remember {
        val clear = Palette.muted.copy(alpha = 0f)
        Brush.sweepGradient(LEAD / 360f to clear, (LEAD + TAIL) / 360f to Palette.muted, (LEAD + TAIL + 10f) / 360f to Palette.muted, (LEAD + TAIL + 11f) / 360f to clear)
    }
    Canvas(Modifier.fillMaxSize().graphicsLayer { alpha = shown }) {
        val at = pass.value
        val ink = minOf(at / 0.2f, (1f - at) / 0.25f, 1f)
        if (ink <= 0f) return@Canvas
        val inset = (EDGE + BAND / 2f) * size.width / 480f
        val head = -REACH + TAIL / 2 + 2 * REACH * Motion.EaseInOut.transform(at)
        scale(1f, if (back) -1f else 1f) {
            rotate(head - TAIL - LEAD) {
                drawArc(stroke, LEAD, TAIL, false, Offset(inset, inset), Size(size.width - 2 * inset, size.height - 2 * inset), ink, Stroke(BAND * size.width / 480f, cap = StrokeCap.Round))
            }
        }
    }
}

private const val SAVE_TOP = 344

/** «Guardar» sigue por abajo la curva del aro, sin taparlo. */
private val SaveShape = GenericShape { size, _ ->
    val px = size.width / 480f
    val inside = Path().apply { addOval(Rect(Offset(240 * px, (240 - SAVE_TOP) * px), (240 - EDGE - BAND - 14) * px)) }
    val corner = CornerRadius(40 * px)
    val block = Path().apply { addRoundRect(RoundRect(Rect(118 * px, 0f, 362 * px, size.height), corner, corner, corner, corner)) }
    op(inside, block, PathOperation.Intersect)
}
