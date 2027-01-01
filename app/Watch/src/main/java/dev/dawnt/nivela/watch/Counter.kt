// SPDX-License-Identifier: GPL-3.0-or-later
package dev.dawnt.nivela.watch

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.foundation.layout.Spacer
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.clipRect
import androidx.compose.ui.layout.FirstBaseline
import androidx.compose.ui.layout.layout
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.drawText
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.util.lerp
import kotlin.math.floor
import kotlin.math.roundToInt

/** Entre qué dos pasos va el contador ([low] y [low] + 1) y cuánto lleva del camino. */
data class Roll(val low: Int, val part: Float) {
    companion object {
        fun of(steps: Float): Roll {
            val near = steps.roundToInt()
            if (kotlin.math.abs(steps - near) < 0.002f) return Roll(near, 0f)
            val low = floor(steps).toInt()
            return Roll(low, steps - low)
        }
    }
}

/** El dígito en esa posición, contando desde la derecha; null donde no se escribe nada. */
fun digitAt(whole: Int, place: Int): Int? {
    var rest = whole
    repeat(place) { rest /= 10 }
    return if (rest == 0 && place > 0) null else rest % 10
}

/**
 * La cantidad como un contador: cada dígito rueda al siguiente, hacia arriba al sumar y hacia abajo al restar. Solo se
 * vuelve a dibujar, sin recomponer, así que girar rápido no la frena. Lo que se guarda es [amount], no lo que se ve rodar.
 */
@Composable
fun Counter(amount: Double, step: Double, style: TextStyle, color: Color, modifier: Modifier = Modifier) {
    val shown = remember { Animatable((amount / step).toFloat()) }
    val target = (amount / step).toFloat()
    LaunchedEffect(target) { shown.animateTo(target, spring(Spring.DampingRatioNoBouncy, 900f, 0.002f)) }

    val measurer = rememberTextMeasurer(cacheSize = 12)
    val glyph = remember(style) { style.copy(color = color) }
    val digits = remember(glyph) { List(10) { measurer.measure(it.toString(), glyph) } }
    val half = remember(glyph) { measurer.measure(".5", glyph) }
    val halves = step % 1.0 != 0.0

    // Mientras se mueve se guarda el sitio de «.5»: si no, el número bailaría de lado en cada medio paso
    val moving by remember(target) { derivedStateOf { shown.isRunning } }
    val open = halves && (moving || amount % 1.0 != 0.0)
    // Se abre enseguida y se cierra cuando ya lleva un momento quieto
    val room by animateFloatAsState(if (open) 1f else 0f, if (open) tween(90, easing = Motion.EaseOut) else tween(200, 250, Motion.EaseInOut), label = "half")
    val digit = digits[0].size
    fun wholeOf(steps: Int) = if (halves) steps / 2 else (steps * step).roundToInt()
    fun places(whole: Int) = whole.toString().length

    Spacer(
        modifier.layout { measurable, constraints ->
            val roll = Roll.of(shown.value)
            val wide = lerp(places(wholeOf(roll.low)).toFloat(), places(wholeOf(roll.low + 1)).toFloat(), roll.part)
            val width = (wide * digit.width + room * half.size.width).roundToInt()
            val placeable = measurable.measure(constraints.copy(minWidth = width, maxWidth = width, minHeight = digit.height, maxHeight = digit.height))
            layout(width, digit.height, mapOf(FirstBaseline to digits[0].firstBaseline.roundToInt())) { placeable.place(0, 0) }
        }.drawBehind {
            val roll = Roll.of(shown.value)
            val (from, to) = wholeOf(roll.low) to wholeOf(roll.low + 1)
            val tall = size.height
            val up = -roll.part * tall
            val right = size.width - room * half.size.width
            clipRect(left = -digit.width.toFloat(), right = size.width + digit.width) {
                for (place in 0 until maxOf(places(from), places(to))) {
                    val x = right - (place + 1) * digit.width
                    val old = digitAt(from, place)
                    val new = digitAt(to, place)
                    if (old == new) old?.let { drawText(digits[it], topLeft = Offset(x, 0f)) }
                    else {
                        old?.let { drawText(digits[it], topLeft = Offset(x, up), alpha = 1f - roll.part) }
                        new?.let { drawText(digits[it], topLeft = Offset(x, up + tall), alpha = roll.part) }
                    }
                }
                if (halves) {
                    // Un paso lo tiene y el siguiente no. Espera a tener sitio, para no pisar la unidad
                    val odd = roll.low % 2 != 0
                    drawText(half, topLeft = Offset(right, if (odd) up else up + tall), alpha = (if (odd) 1f - roll.part else roll.part) * (room * 2 - 1).coerceIn(0f, 1f))
                }
            }
        },
    )
}
