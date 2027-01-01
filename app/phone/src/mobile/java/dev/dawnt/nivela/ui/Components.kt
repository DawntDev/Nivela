// SPDX-License-Identifier: GPL-3.0-or-later
package dev.dawnt.nivela.ui

import androidx.annotation.DrawableRes
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.Easing
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsFocusedAsState
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.text.BasicText
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ColorFilter
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import dev.dawnt.nivela.domain.GlucoseUnit
import dev.dawnt.nivela.domain.formatGlucose
import kotlin.math.abs
import kotlin.math.ln

@Composable
fun Text(text: String, style: TextStyle, color: Color, modifier: Modifier = Modifier, maxLines: Int = Int.MAX_VALUE) {
    BasicText(text, modifier, style, maxLines = maxLines, color = { color })
}

@Composable
fun Icon(@DrawableRes icon: Int, color: Color, modifier: Modifier = Modifier, size: Dp = 20.dp) {
    Image(painterResource(icon), null, modifier.size(size), colorFilter = ColorFilter.tint(color))
}

/** Superficie que se puede tocar: se encoge apenas al presionarla y enseña el foco del teclado. */
@Composable
fun Pressable(
    onClick: () -> Unit,
    color: Color,
    focusColor: Color,
    modifier: Modifier = Modifier,
    shape: Shape = CircleShape,
    contentAlignment: Alignment = Alignment.Center,
    enabled: Boolean = true,
    content: @Composable () -> Unit,
) {
    val interaction = remember { MutableInteractionSource() }
    val pressed by interaction.collectIsPressedAsState()
    val focused by interaction.collectIsFocusedAsState()
    val scale = animateFloatAsState(if (pressed) 0.97f else 1f, tween(160, easing = Motion.EaseOut), label = "press")
    Box(
        modifier
            .graphicsLayer { scaleX = scale.value; scaleY = scale.value }
            .then(if (focused) Modifier.border(3.dp, focusColor, shape) else Modifier)
            .clip(shape)
            .background(color)
            .clickable(interaction, indication = null, enabled = enabled, role = Role.Button, onClick = onClick),
        contentAlignment = contentAlignment,
    ) { content() }
}

@Composable
fun RoundButton(
    @DrawableRes icon: Int,
    label: String,
    color: Color,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    background: Color = Color.Transparent,
) {
    Pressable(onClick, background, color, modifier.size(48.dp).semantics { contentDescription = label }) {
        Icon(icon, color, size = 22.dp)
    }
}

@Composable
fun PillButton(
    text: String,
    @DrawableRes icon: Int,
    background: Color,
    foreground: Color,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Pressable(onClick, background, foreground, modifier.heightIn(min = 48.dp)) {
        Row(Modifier.padding(start = 14.dp, end = 18.dp, top = 8.dp, bottom = 8.dp), verticalAlignment = Alignment.CenterVertically) {
            Icon(icon, foreground)
            Spacer(Modifier.width(8.dp))
            Text(text, NivelaType.smallStrong, foreground)
        }
    }
}

private val Logarithmic = Easing { t -> ln(1 + 30 * t) / ln(31f) }

/**
 * Lectura que cuenta: desde 0 al abrir y desde la anterior cuando llega una nueva. TalkBack recibe
 * siempre la final. La cifra más larga reserva el ancho, para que la flecha no se mueva al contar.
 */
@Composable
fun Count(mgdl: Double, unit: GlucoseUnit, style: TextStyle, color: Color, modifier: Modifier = Modifier) {
    val shown = remember { Animatable(0f) }
    LaunchedEffect(mgdl) {
        val ms = (abs(mgdl - shown.value) * 12).toInt().coerceIn(300, 800)
        shown.animateTo(mgdl.toFloat(), tween(ms, easing = Logarithmic))
    }
    val final = formatGlucose(mgdl, unit)
    // Al terminar se escribe la lectura exacta, no su paso por Float
    val text = if (shown.value == mgdl.toFloat()) final else formatGlucose(shown.value.toDouble(), unit)
    Box(modifier.clearAndSetSemantics { }, contentAlignment = Alignment.Center) {
        Text(if (text.length > final.length) text else final, style, Color.Transparent, maxLines = 1)
        Text(text, style, color, maxLines = 1)
    }
}

/**
 * Cifra que entra desde abajo si subió y desde arriba si bajó. No enseña valores intermedios: contar de
 * 112 a 180 mostraría estadísticas que no existieron.
 */
@Composable
fun Roll(text: String, value: Double, style: TextStyle, color: Color, modifier: Modifier = Modifier) {
    AnimatedContent(
        targetState = text to value,
        modifier = modifier,
        transitionSpec = {
            val direction = if (targetState.second >= initialState.second) 1 else -1
            (slideInVertically(tween(280, easing = Motion.EaseOut)) { direction * it / 3 } + fadeIn(tween(200))) togetherWith
                (slideOutVertically(tween(280, easing = Motion.EaseOut)) { -direction * it / 3 } + fadeOut(tween(120)))
        },
        contentKey = { it.first },
        label = "roll",
    ) { (shown, _) -> Text(shown, style, color) }
}
