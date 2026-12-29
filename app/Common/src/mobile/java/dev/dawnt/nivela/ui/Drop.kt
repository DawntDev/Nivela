// SPDX-License-Identifier: GPL-3.0-or-later
package dev.dawnt.nivela.ui

import android.content.Context
import android.view.accessibility.AccessibilityManager
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.dp
import androidx.compose.ui.util.lerp
import kotlin.math.PI
import kotlin.math.sign
import kotlin.math.sin

/** El botón +: una gota que se mete en la barra de pestañas al bajar y vuelve a salir al subir. */
@Stable
class Drop {
    var hidden by mutableStateOf(false)
        internal set

    /** Centro del botón, en px desde la izquierda de la pantalla; NaN si no hay botón. */
    internal var x by mutableFloatStateOf(Float.NaN)

    /** 0 afuera, 1 dentro. Todo el dibujo sale de este número, así que se puede interrumpir a medio camino. */
    internal val sunk = Animatable(0f)
    internal val touch = MutableInteractionSource()
    internal val shape = Path()
    internal val surface = Path()

    companion object {
        val Size = 60.dp

        /** Aire entre el botón y la barra. */
        val Gap = 16.dp
    }
}

/**
 * Cuándo se esconde el botón. Arriba del todo siempre está; cerca del final nunca, para que la última tarjeta
 * se lea entera; en medio depende de cuánto se lleve bajando o subiendo sin cambiar de sentido.
 */
class DropRule(private val top: Float, private val down: Float, private val up: Float, private val end: Float) {
    private var last: Int? = null
    private var run = 0f

    fun next(value: Int, max: Int, hidden: Boolean): Boolean {
        val moved = (value - (last ?: value)).toFloat()
        last = value
        if (moved != 0f) run = if (sign(moved) == sign(run)) run + moved else moved
        return when {
            value <= top -> false
            max - value < end || run > down -> true
            -run > up -> false
            else -> hidden
        }
    }
}

@Composable
fun DropOnScroll(drop: Drop, scroll: ScrollState) {
    val density = LocalDensity.current
    val accessibility = LocalContext.current.getSystemService(Context.ACCESSIBILITY_SERVICE) as AccessibilityManager
    LaunchedEffect(drop, scroll, density) {
        val rule = with(density) { DropRule(top = 8.dp.toPx(), down = 24.dp.toPx(), up = 36.dp.toPx(), end = 110.dp.toPx()) }
        snapshotFlow { scroll.value to scroll.maxValue }.collect { (value, max) ->
            // Con TalkBack el botón se busca por orden, no por lo que se ve: no debe desaparecer
            drop.hidden = rule.next(value, max, drop.hidden) && !accessibility.isTouchExplorationEnabled
        }
    }
}

/** El fondo de la barra de pestañas y, detrás de su borde, la gota. */
@Composable
fun Modifier.liquidBar(drop: Drop, here: Boolean): Modifier {
    val colors = NivelaTheme.colors
    val pressed by drop.touch.collectIsPressedAsState()
    val press = animateFloatAsState(if (pressed) 0.95f else 1f, tween(160, easing = Motion.EaseOut), label = "press")
    val shown = animateFloatAsState(if (here) 1f else 0f, tween(if (here) 180 else 90), label = "drop")
    val hidden = drop.hidden
    LaunchedEffect(hidden) {
        // Al meterse no rebota; al salir se pasa un poco, como algo líquido
        drop.sunk.animateTo(if (hidden) 1f else 0f, spring(if (hidden) 1f else 0.72f, stiffness = 153f, visibilityThreshold = 0.002f))
    }
    val shadow = remember(colors) { if (colors.dark) Color.Black.copy(alpha = 0.45f) else colors.ink.copy(alpha = 0.22f) }
    return drawBehind {
        val there = !drop.x.isNaN() && shown.value > 0f
        val sunk = if (there) drop.sunk.value else 0f
        if (there && sunk < 1f) drop(drop, sunk, press.value, shown.value, colors.accent, colors.onAccent, shadow)
        surface(drop, if (there) sunk * shown.value else 0f, colors.surface, colors.border)
    }
}

private fun part(value: Float, from: Float, to: Float) = ((value - from) / (to - from)).coerceIn(0f, 1f)

private fun smooth(t: Float) = t * t * (3 - 2 * t)

private fun arch(t: Float) = sin(PI * t).toFloat()

private fun DrawScope.drop(drop: Drop, sunk: Float, press: Float, alpha: Float, color: Color, ink: Color, shadow: Color) {
    val x = drop.x
    val over = minOf(sunk, 0f) * 40
    val y = (lerp(-46f, 42f, smooth(part(sunk, 0f, 1.02f)) * 0.35f + sunk.coerceIn(0f, 1f) * 0.65f) + over).dp.toPx()
    val r = lerp(30f, 18f, smooth(part(sunk, 0f, 0.8f))).dp.toPx() * press
    val tail = (26 * arch(part(sunk, 0.12f, 1f))).dp.toPx()
    // De círculo (0.552 es la curva que lo imita) a gota con punta
    val pointed = part(tail, 0f, 13.dp.toPx())
    val side = r * lerp(0.552f, 0.35f, pointed)
    val shoulder = r * lerp(0.552f, 0.45f, pointed)
    val top = y - r - tail

    val height = 1 - part(sunk, 0f, 0.45f)
    if (height > 0f) {
        val center = Offset(x, y + 4.dp.toPx())
        val reach = r * 1.3f
        val soft = Brush.radialGradient(0.62f to shadow, 0.78f to shadow.copy(alpha = shadow.alpha * 0.35f), 0.94f to shadow.copy(alpha = 0f), center = center, radius = reach)
        // Un poco menor que el degradado: justo en su borde algunas GPU pintan puntos sueltos
        drawCircle(soft, reach * 0.96f, center, alpha * height)
    }
    drop.shape.apply {
        rewind()
        moveTo(x, top)
        cubicTo(x + side, top + tail * 0.55f, x + r, y - shoulder, x + r, y)
        cubicTo(x + r, y + r * 0.552f, x + r * 0.552f, y + r, x, y + r)
        cubicTo(x - r * 0.552f, y + r, x - r, y + r * 0.552f, x - r, y)
        cubicTo(x - r, y - shoulder, x - side, top + tail * 0.55f, x, top)
        close()
    }
    drawPath(drop.shape, color, alpha)
    val plus = alpha * (1 - part(sunk, 0f, 0.3f))
    if (plus > 0f) {
        val arm = 8.75.dp.toPx() * press
        val width = 2.75.dp.toPx()
        drawLine(ink, Offset(x - arm, y), Offset(x + arm, y), width, StrokeCap.Round, alpha = plus)
        drawLine(ink, Offset(x, y - arm), Offset(x, y + arm), width, StrokeCap.Round, alpha = plus)
    }
}

/** La barra se levanta para recibir la gota y vuelve a quedar plana. */
private fun DrawScope.surface(drop: Drop, sunk: Float, color: Color, line: Color) {
    val rise = (20 * arch(part(sunk, 0.3f, 1f))).dp.toPx()
    if (rise < 0.5f) {
        drawRect(color)
        drawLine(line, Offset(0f, 0f), Offset(size.width, 0f), 1.dp.toPx())
        return
    }
    val x = drop.x
    val (near, mid, far) = listOf(26.dp.toPx(), 34.dp.toPx(), 62.dp.toPx())
    fun Path.edge() {
        rewind()
        moveTo(0f, 0f)
        lineTo(x - far, 0f)
        cubicTo(x - mid, 0f, x - near, -rise, x, -rise)
        cubicTo(x + near, -rise, x + mid, 0f, x + far, 0f)
        lineTo(maxOf(size.width, x + far), 0f)
    }
    drop.surface.apply {
        edge()
        lineTo(size.width, size.height)
        lineTo(0f, size.height)
        close()
    }
    drawPath(drop.surface, color)
    drop.surface.edge()
    drawPath(drop.surface, line, style = Stroke(1.dp.toPx()))
}
