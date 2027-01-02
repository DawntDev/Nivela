// SPDX-License-Identifier: GPL-3.0-or-later
package dev.dawnt.nivela.ui

import android.provider.Settings as AndroidSettings
import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.EnterTransition
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.tween
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.PathMeasure
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import tk.glucodata.R

/**
 * Pantalla de bienvenida animada: dibuja la «n» de Nivela trazo a trazo como una curva de glucosa
 * que sube y vuelve a su nivel, con la misma geometría exacta del icono y de la web.
 *
 * La primera vez ([firstTime]) no se va: la «n» sube y salen los dos caminos para empezar. null es que
 * todavía se están leyendo los datos, y se espera un momento antes de decidir.
 */
@Composable
fun SplashOverlay(dark: Boolean, onDone: () -> Unit, firstTime: Boolean? = false, onPair: () -> Unit = {}, onConnect: () -> Unit = {}, onRestore: () -> Unit = {}) {
    val context = LocalContext.current
    val reduced = remember(context) {
        runCatching {
            AndroidSettings.Global.getFloat(context.contentResolver, AndroidSettings.Global.ANIMATOR_DURATION_SCALE, 1f) == 0f
        }.getOrDefault(false)
    }

    val stemProgress = remember { Animatable(if (reduced) 1f else 0f) }
    val archProgress = remember { Animatable(if (reduced) 1f else 0f) }
    val rippleProgress = remember { Animatable(0f) }
    val wordProgress = remember { Animatable(if (reduced) 1f else 0f) }
    val exitProgress = remember { Animatable(0f) }

    val scope = rememberCoroutineScope()
    val first by rememberUpdatedState(firstTime)
    val done by rememberUpdatedState(onDone)
    var welcome by rememberSaveable { mutableStateOf(false) }

    suspend fun leave() {
        if (!reduced) exitProgress.animateTo(1f, tween(280, easing = Motion.EaseOut))
        done()
    }

    LaunchedEffect(reduced) {
        if (reduced) delay(260) else coroutineScope {
            launch {
                stemProgress.animateTo(1f, tween(270, easing = Motion.EaseOut))
            }
            launch {
                delay(160)
                archProgress.animateTo(1f, tween(680, easing = Motion.EaseOut))
                rippleProgress.animateTo(1f, tween(340, easing = Motion.EaseOut))
            }
            launch {
                delay(620)
                wordProgress.animateTo(1f, tween(280, easing = Motion.EaseOut))
            }
        }
        if (!welcome) welcome = withTimeoutOrNull(READ_MS) { snapshotFlow { first }.filterNotNull().first() } == true
        if (welcome) {
            // Si aparece un sensor o un servidor por su cuenta, ya no hay nada que preguntar
            snapshotFlow { first }.first { it == false }
        } else if (!reduced) delay(120)
        leave()
    }

    BackHandler(welcome) { scope.launch { leave() } }
    fun choose(open: () -> Unit) {
        open()
        scope.launch { leave() }
    }

    val background = if (dark) Color(0xFF0A1238) else Color(0xFF1F3BFF)
    val strokeColor = if (dark) Color(0xFFE6F0FF) else Color.White
    val glowColor = if (dark) Color(0xFF7DB8FF) else Color(0xFF8BE0FF)
    val guideColor = strokeColor.copy(alpha = 0.11f)
    val brandName = stringResource(R.string.nivela_name)

    // Reutilizamos Path y PathMeasure fuera del bloque draw para cero allocs por cuadro
    val stemPath = remember { Path() }
    val archPath = remember { Path() }
    val partialStem = remember { Path() }
    val partialArch = remember { Path() }
    val stemMeasure = remember { PathMeasure() }
    val archMeasure = remember { PathMeasure() }

    Box(
        Modifier
            .fillMaxSize()
            .graphicsLayer {
                val e = exitProgress.value
                alpha = 1f - e
                val s = 1f + 0.035f * e
                scaleX = s
                scaleY = s
            }
            .drawBehind { drawRect(background) }
            // Tocar la adelanta, pero con los botones a la vista un toque fuera de ellos no debe cerrarla
            .then(
                if (welcome) Modifier.pointerInput(Unit) { detectTapGestures { } }
                else Modifier.clickable(remember { MutableInteractionSource() }, indication = null) { if (first == false) done() }
                    .clearAndSetSemantics { contentDescription = brandName },
            ),
    ) {
        Column(Modifier.fillMaxSize().safeDrawingPadding().padding(horizontal = 24.dp), horizontalAlignment = Alignment.CenterHorizontally) {
            Column(
                Modifier.weight(1f).then(if (welcome) Modifier.clearAndSetSemantics { contentDescription = brandName } else Modifier),
                horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.Center,
            ) {
                Canvas(Modifier.size(132.dp)) {
                    val scale = size.minDimension / 256f
                    val strokeWidth = 46f * scale

                    // Bandas sutiles de rango objetivo (y = 80 y y = 176 en el lienzo 256×256)
                    val guideAlpha = archProgress.value.coerceIn(0f, 1f)
                    if (guideAlpha > 0.01f) {
                        val lineStroke = 2.2f * scale
                        val x0 = 14f * scale
                        val x1 = 242f * scale
                        drawLine(guideColor.copy(alpha = guideColor.alpha * guideAlpha), Offset(x0, 80f * scale), Offset(x1, 80f * scale), lineStroke, StrokeCap.Round)
                        drawLine(guideColor.copy(alpha = guideColor.alpha * guideAlpha), Offset(x0, 176f * scale), Offset(x1, 176f * scale), lineStroke, StrokeCap.Round)
                    }

                    // Trazo 1: asta vertical izquierda (47, 57) → (47, 199)
                    stemPath.reset()
                    stemPath.moveTo(47f * scale, 57f * scale)
                    stemPath.lineTo(47f * scale, 199f * scale)
                    stemMeasure.setPath(stemPath, false)

                    val sp = stemProgress.value
                    if (sp > 0f) {
                        partialStem.reset()
                        stemMeasure.getSegment(0f, stemMeasure.length * sp, partialStem, true)
                        drawPath(
                            partialStem,
                            color = strokeColor,
                            style = Stroke(width = strokeWidth, cap = StrokeCap.Round, join = StrokeJoin.Round),
                        )
                    }

                    // Trazo 2: arco «Pico» — curva de glucosa que sube en (101, 57) y vuelve a su nivel en (209, 199)
                    archPath.reset()
                    archPath.moveTo(47f * scale, 129f * scale)
                    archPath.cubicTo(47f * scale, 82f * scale, 70f * scale, 57f * scale, 101f * scale, 57f * scale)
                    archPath.cubicTo(134f * scale, 57f * scale, 153f * scale, 82f * scale, 155f * scale, 124f * scale)
                    archPath.cubicTo(157f * scale, 168f * scale, 171f * scale, 199f * scale, 209f * scale, 199f * scale)
                    archMeasure.setPath(archPath, false)

                    val ap = archProgress.value
                    if (ap > 0f) {
                        partialArch.reset()
                        val dist = archMeasure.length * ap
                        archMeasure.getSegment(0f, dist, partialArch, true)
                        drawPath(
                            partialArch,
                            color = strokeColor,
                            style = Stroke(width = strokeWidth, cap = StrokeCap.Round, join = StrokeJoin.Round),
                        )

                        // Punto luminoso siguiendo la punta viva del trazo
                        val tip = archMeasure.getPosition(dist)
                        val glowAlpha = if (ap < 1f) 0.72f else (1f - rippleProgress.value) * 0.65f
                        if (glowAlpha > 0.01f) {
                            val haloRadius = (34f + 22f * rippleProgress.value) * scale
                            drawCircle(
                                brush = Brush.radialGradient(
                                    colors = listOf(glowColor.copy(alpha = glowAlpha), Color.Transparent),
                                    center = tip,
                                    radius = haloRadius,
                                ),
                                radius = haloRadius,
                                center = tip,
                            )
                        }
                        // Onda suave al aterrizar en el nivel final
                        val rp = rippleProgress.value
                        if (rp in 0.01f..0.99f) {
                            drawCircle(
                                color = glowColor.copy(alpha = (1f - rp) * 0.6f),
                                radius = (23f + 24f * rp) * scale,
                                center = tip,
                                style = Stroke(width = 3.5f * scale),
                            )
                        }
                    }
                }

                Spacer(Modifier.height(18.dp))

                Text(
                    brandName.lowercase(),
                    NivelaType.display.copy(fontSize = 32.sp, lineHeight = 36.sp),
                    strokeColor,
                    Modifier.graphicsLayer {
                        val w = wordProgress.value
                        alpha = w
                        translationY = (1f - w) * 14.dp.toPx()
                    },
                )
            }
            AnimatedVisibility(
                welcome,
                enter = if (reduced) EnterTransition.None else expandVertically(tween(420, easing = Motion.EaseOut)) + fadeIn(tween(320, delayMillis = 120)),
            ) {
                Start(strokeColor, background, { choose(onPair) }, { choose(onConnect) }, { choose(onRestore) })
            }
        }
    }
}

/** Los dos caminos para empezar, y el de quien ya usaba la app. Acostado van lado a lado: apilados no dejarían sitio a la «n». */
@Composable
private fun Start(ink: Color, background: Color, onPair: () -> Unit, onConnect: () -> Unit, onRestore: () -> Unit) {
    val sideways = LocalConfiguration.current.run { screenWidthDp > screenHeightDp && screenHeightDp < 520 }
    val pair = @Composable { modifier: Modifier ->
        WideButton(stringResource(R.string.nivela_pair), onPair, modifier, icon = R.drawable.nivela_ic_sensor, background = ink, ink = background)
    }
    val connect = @Composable { modifier: Modifier ->
        WideButton(stringResource(R.string.nivela_server_connect), onConnect, modifier, icon = R.drawable.nivela_ic_home, background = ink.copy(alpha = 0.14f), ink = ink)
    }
    val restore = @Composable { modifier: Modifier ->
        WideButton(stringResource(R.string.nivela_backup_restore), onRestore, modifier, background = Color.Transparent, ink = ink)
    }
    Column(Modifier.widthIn(max = 560.dp).padding(bottom = 20.dp), horizontalAlignment = Alignment.CenterHorizontally) {
        Text(
            stringResource(R.string.nivela_welcome), NivelaType.title, ink,
            Modifier.padding(bottom = 16.dp).semantics { heading(); liveRegion = LiveRegionMode.Polite },
        )
        if (sideways) Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            pair(Modifier.weight(1f))
            connect(Modifier.weight(1f))
            restore(Modifier.weight(1f))
        } else Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
            pair(Modifier)
            connect(Modifier)
            restore(Modifier)
        }
    }
}

/** Lo que se espera a los datos antes de seguir sin saber si es la primera vez. */
private const val READ_MS = 2_500L
