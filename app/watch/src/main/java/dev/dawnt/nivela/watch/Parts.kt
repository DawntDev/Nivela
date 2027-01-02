// SPDX-License-Identifier: GPL-3.0-or-later
package dev.dawnt.nivela.watch

import android.content.Context
import android.text.format.DateFormat
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.animate
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Image
import androidx.compose.foundation.gestures.Orientation
import androidx.compose.foundation.gestures.draggable
import androidx.compose.foundation.gestures.rememberDraggableState
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.wrapContentHeight
import androidx.compose.foundation.text.BasicText
import androidx.compose.foundation.text.TextAutoSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ColorFilter
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import kotlinx.coroutines.delay
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.abs

/** Todo se mide sobre un reloj de 480, así que la proporción es la misma en los más pequeños. */
class Face(private val width: Dp) {
    fun of(part: Int): Dp = width * (part / 480f)
}

@Composable
fun Round(modifier: Modifier = Modifier, content: @Composable BoxScope.(Face) -> Unit) =
    BoxWithConstraints(modifier.fillMaxSize(), contentAlignment = Alignment.Center) { content(Face(maxWidth)) }

/**
 * Un gesto hacia la derecha vuelve atrás. La caja de Wear (SwipeToDismissBox 1.6.2) pierde el primer gesto rápido de
 * cada pantalla, que es justo como se hace con el dedo.
 */
@Composable
fun SwipeBack(onBack: () -> Unit, content: @Composable () -> Unit) {
    var shift by remember { mutableFloatStateOf(0f) } // Sin corrutina al arrastrar: al soltar, el último tramo ya cuenta
    var width by remember { mutableIntStateOf(1) }
    val fast = with(LocalDensity.current) { 300.dp.toPx() } // por segundo
    val move: suspend (Float, Int) -> Unit = { to, ms -> animate(shift, to, animationSpec = tween(ms, easing = Motion.EaseOut)) { at, _ -> shift = at } }
    Box(
        Modifier.fillMaxSize().onSizeChanged { width = it.width }.draggable(
            rememberDraggableState { shift = (shift + it).coerceAtLeast(0f) }, Orientation.Horizontal,
            onDragStopped = { speed ->
                if (speed > fast || (shift > width / 6f && speed > -fast)) {
                    move(width.toFloat(), 140)
                    onBack()
                    withFrameNanos { } // Que lo nuevo esté dibujado antes de volver al centro
                    shift = 0f
                } else move(0f, 180)
            },
        ).graphicsLayer { translationX = shift },
    ) { content() }
}

/** La letra más pequeña, con tope: donde no hay sitio para crecer, con la letra del sistema muy grande se cortaría. */
@Composable
fun smallType(face: Face): TextStyle =
    with(LocalDensity.current) { Type.axis.copy(fontSize = minOf(Type.axis.fontSize.toPx(), face.of(26).toPx()).toSp()) }

/** Una o varias líneas; si la letra del sistema es muy grande, encoge en vez de cortarse. */
@Composable
fun Words(text: String, style: TextStyle, color: Color, modifier: Modifier = Modifier, lines: Int = 1) =
    Words(AnnotatedString(text), style, color, modifier, lines)

@Composable
fun Words(text: AnnotatedString, style: TextStyle, color: Color, modifier: Modifier = Modifier, lines: Int = 1) = BasicText(
    text, modifier, style.copy(color = color), overflow = TextOverflow.Ellipsis, maxLines = lines, softWrap = lines > 1,
    autoSize = TextAutoSize.StepBased(minFontSize = 10.sp, maxFontSize = style.fontSize, stepSize = 0.5.sp),
)

/** La cifra cuenta hasta su valor: desde 0 al abrir y desde la anterior con cada lectura, como en el teléfono. */
@Composable
fun Count(mgdl: Double, unit: GlucoseUnit, size: Dp, color: Color, modifier: Modifier = Modifier, fromZero: Boolean = true) {
    val shown = remember { Animatable(if (fromZero) 0f else mgdl.toFloat()) }
    LaunchedEffect(mgdl) {
        shown.animateTo(mgdl.toFloat(), tween((abs(mgdl - shown.value) * 12).toInt().coerceIn(300, 800), easing = Motion.Count))
    }
    val final = formatGlucose(mgdl, unit)
    val text = if (shown.value == mgdl.toFloat()) final else formatGlucose(shown.value.toDouble(), unit)
    val style = Type.number.copy(fontSize = with(LocalDensity.current) { size.toSp() })
    // La letra deja hueco arriba y abajo para tildes que una cifra no tiene: aquí solo cuenta lo que ocupa
    Box(modifier.height(size * 0.76f).wrapContentHeight(unbounded = true), contentAlignment = Alignment.Center) {
        // Reserva el ancho, para que nada se mueva al contar
        BasicText(if (text.length > final.length) text else final, style = style.copy(color = Color.Transparent), maxLines = 1, softWrap = false)
        BasicText(text, style = style.copy(color = color), maxLines = 1, softWrap = false)
    }
}

@Composable
fun Arrow(trend: Trend, color: Color, size: Dp, modifier: Modifier = Modifier) {
    val angle by animateFloatAsState(trend.angle, Motion.Turn, label = "arrow")
    Image(painterResource(R.drawable.nivela_ic_arrow), null, modifier.size(size).rotate(angle), colorFilter = ColorFilter.tint(color))
}

fun Context.clock(ms: Long, short: Boolean = false): String {
    val is24 = DateFormat.is24HourFormat(this)
    return SimpleDateFormat(if (is24) "HH:mm" else if (short) "h:mm" else "h:mm a", Locale.getDefault()).format(Date(ms)).replace(' ', '\u00A0')
}

@Composable
fun clockText(ms: Long, short: Boolean = false): String = LocalContext.current.clock(ms, short)

@Composable
fun ageText(atMs: Long, nowMs: Long): String {
    val minutes = ((nowMs - atMs) / 60_000).coerceAtLeast(0).toInt()
    return when {
        minutes < 1 -> stringResource(R.string.now)
        minutes < 60 -> stringResource(R.string.minutes_ago, minutes)
        minutes < 1440 -> stringResource(R.string.hours_ago, minutes / 60)
        else -> stringResource(R.string.days_ago, minutes / 1440)
    }
}

@Composable
fun deltaText(delta: Double?, unit: GlucoseUnit): String =
    if (delta == null) unit.label else formatDelta(delta, unit) ?: stringResource(R.string.no_change)

/** La hora, puesta al día mientras la pantalla está a la vista. */
@Composable
fun rememberNow(key: Any? = null): Long {
    val owner = LocalLifecycleOwner.current
    val now by produceState(System.currentTimeMillis(), owner, key) {
        owner.repeatOnLifecycle(Lifecycle.State.STARTED) {
            while (true) {
                value = System.currentTimeMillis()
                delay(5_000)
            }
        }
    }
    return now
}

val Zone.label: Int
    get() = when (this) {
        Zone.VeryLow -> R.string.zone_very_low
        Zone.Low -> R.string.zone_low
        Zone.InRange -> R.string.zone_in_range
        Zone.High -> R.string.zone_high
        Zone.VeryHigh -> R.string.zone_very_high
    }
