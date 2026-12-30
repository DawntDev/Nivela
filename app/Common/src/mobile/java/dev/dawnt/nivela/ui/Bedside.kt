// SPDX-License-Identifier: GPL-3.0-or-later
package dev.dawnt.nivela.ui

import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.animateColor
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.animation.core.updateTransition
import androidx.compose.animation.expandHorizontally
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkHorizontally
import androidx.compose.animation.shrinkVertically
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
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
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.PlatformTextStyle
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.LineHeightStyle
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
import dev.dawnt.nivela.domain.GlucoseUnit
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

private enum class BedsideMood { Resting, Urgent, Low, High, Lost }

private fun moodOf(alarmState: AlarmState, ringing: Boolean, state: DashboardState): BedsideMood {
    if (alarmState is AlarmState.Ringing) return when (alarmState.alarm.kind) {
        AlarmKind.Urgent -> BedsideMood.Urgent
        AlarmKind.Low, AlarmKind.Forecast, AlarmKind.Falling -> BedsideMood.Low
        AlarmKind.High, AlarmKind.Rising -> BedsideMood.High
        AlarmKind.Lost -> BedsideMood.Lost
    }
    if (!ringing) return BedsideMood.Resting
    if (state.stale) return BedsideMood.Lost
    val zone = state.latest?.let { zoneOf(it.mgdl, state.range) } ?: GlucoseZone.InRange
    return when (zone) {
        GlucoseZone.VeryLow -> BedsideMood.Urgent
        GlucoseZone.Low -> BedsideMood.Low
        GlucoseZone.High, GlucoseZone.VeryHigh -> BedsideMood.High
        GlucoseZone.InRange -> BedsideMood.Urgent
    }
}

private fun BedsideMood.background(): Color = when (this) {
    BedsideMood.Resting -> BedsideBackground
    BedsideMood.Urgent -> Color(0xFF1A3FA8)
    BedsideMood.Low -> Color(0xFF1B5FB4)
    BedsideMood.High -> Color(0xFFB83A1B)
    BedsideMood.Lost -> Color(0xFF3F4770)
}

private fun BedsideMood.glow(): Color = when (this) {
    BedsideMood.Resting -> Color.Transparent
    BedsideMood.Urgent -> Color(0xFF4A83FF)
    BedsideMood.Low -> Color(0xFF6EC6FF)
    BedsideMood.High -> Color(0xFFFF8560)
    BedsideMood.Lost -> Color(0xFF7B88C6)
}

/** Pantalla de noche y alarma unificada: lectura centrada, hora y transición animada cuando suena una alarma. */
@Composable
fun Bedside(
    state: DashboardState,
    ringing: Boolean,
    onStop: () -> Unit,
    onExit: () -> Unit,
    modifier: Modifier = Modifier,
    alarmState: AlarmState = AlarmState.Quiet,
    onSilencedAction: (() -> Unit)? = null,
    showExit: Boolean = true,
) {
    val activeRinging = ringing || alarmState is AlarmState.Ringing
    val silenced = alarmState as? AlarmState.Silenced
    val mood = moodOf(alarmState, activeRinging, state)

    val moodTransition = updateTransition(targetState = mood, label = "bedsideMood")
    val colorSpec = tween<Color>(durationMillis = 650, easing = Motion.EaseInOut)
    val bgColor = moodTransition.animateColor(transitionSpec = { colorSpec }, label = "bedsideBg") { it.background() }
    val glowColor = moodTransition.animateColor(transitionSpec = { colorSpec }, label = "bedsideGlow") { it.glow() }
    val clockColor by moodTransition.animateColor(transitionSpec = { colorSpec }, label = "bedsideClock") {
        if (it == BedsideMood.Resting) Quiet else Color.White.copy(alpha = 0.84f)
    }
    val secondaryColor by moodTransition.animateColor(transitionSpec = { colorSpec }, label = "bedsideSecondary") {
        if (it == BedsideMood.Resting) Resting else Color.White
    }
    val detailColor by moodTransition.animateColor(transitionSpec = { colorSpec }, label = "bedsideDetail") {
        if (it == BedsideMood.Resting) Quiet else Color.White.copy(alpha = 0.9f)
    }
    val exitBg by moodTransition.animateColor(transitionSpec = { colorSpec }, label = "exitBg") {
        if (it == BedsideMood.Resting) Quiet.copy(alpha = 0.16f) else Color.White.copy(alpha = 0.2f)
    }
    val exitFg by moodTransition.animateColor(transitionSpec = { colorSpec }, label = "exitFg") {
        if (it == BedsideMood.Resting) Resting else Color.White
    }
    val stopBg by moodTransition.animateColor(transitionSpec = { colorSpec }, label = "stopBg") {
        if (it == BedsideMood.Resting) Color(0xFFE6F0FF) else Color.White
    }
    val stopFg by moodTransition.animateColor(transitionSpec = { colorSpec }, label = "stopFg") {
        if (it == BedsideMood.Resting) Color(0xFF0A1238) else it.background()
    }

    // Pulso ambiental suave mientras suena la alarma; se dibuja en drawBehind sin recomponer cada cuadro
    val pulseTransition = rememberInfiniteTransition(label = "bedsidePulse")
    val pulse = pulseTransition.animateFloat(
        initialValue = 0f,
        targetValue = 1f,
        animationSpec = infiniteRepeatable(tween(1_400, easing = Motion.EaseInOut), RepeatMode.Reverse),
        label = "pulse",
    )
    val glowStrength = animateFloatAsState(
        targetValue = if (activeRinging) 1f else 0f,
        animationSpec = tween(550, easing = Motion.EaseInOut),
        label = "glowStrength",
    )

    // Sin tocar la pantalla unos segundos, «Salir» se atenúa
    var touches by remember { mutableIntStateOf(0) }
    var awake by remember { mutableStateOf(true) }
    LaunchedEffect(touches) {
        awake = true
        delay(AWAKE_MS)
        awake = false
    }
    val exitAlpha = animateFloatAsState(
        targetValue = if (awake || activeRinging || silenced != null) 1f else 0.55f,
        animationSpec = tween(600),
        label = "exitAlpha",
    )

    // Desplazamiento mínimo para OLED solo tras permanecer quieto en modo mesita; al abrir o sonar siempre está centrado
    val startMinute = remember { state.nowMs / 60_000 }
    val elapsedMinutes = ((state.nowMs / 60_000) - startMinute).coerceAtLeast(0).toInt()
    val driftStep = if (activeRinging || silenced != null || elapsedMinutes < 2) 0 else ((elapsedMinutes % 5) - 2)
    val driftX by animateDpAsState((driftStep * 2).dp, tween(800, easing = Motion.EaseInOut), label = "driftX")
    val driftY by animateDpAsState((driftStep * 1).dp, tween(800, easing = Motion.EaseInOut), label = "driftY")

    val hasBottomAction = activeRinging || (silenced != null && onSilencedAction != null)

    BoxWithConstraints(
        modifier
            .fillMaxSize()
            .drawBehind {
                drawRect(bgColor.value)
                val strength = glowStrength.value
                if (strength > 0.005f && glowColor.value.alpha > 0f) {
                    val p = pulse.value
                    val maxDim = maxOf(size.width, size.height)
                    val radius = maxDim * (0.48f + 0.24f * p)
                    val alpha = (0.14f + 0.22f * p) * strength
                    drawRect(
                        Brush.radialGradient(
                            colors = listOf(glowColor.value.copy(alpha = alpha), Color.Transparent),
                            center = Offset(size.width / 2f, size.height * 0.46f),
                            radius = radius.coerceAtLeast(1f),
                        ),
                    )
                }
            }
            .pointerInput(Unit) {
                awaitPointerEventScope {
                    while (true) {
                        if (awaitPointerEvent(PointerEventPass.Initial).changes.any { it.pressed && !it.previousPressed }) touches++
                    }
                }
            },
    ) {
        val width = maxWidth
        val height = maxHeight
        val sideways = width > height && height < 520.dp

        val actionButton = @Composable { buttonHeight: Dp, buttonModifier: Modifier ->
            ActionArea(
                alarmState = alarmState,
                ringing = activeRinging,
                stopBg = stopBg,
                stopFg = stopFg,
                minHeight = buttonHeight,
                onStop = onStop,
                onSilencedAction = onSilencedAction,
                modifier = buttonModifier,
            )
        }

        if (sideways) {
            // Teléfono acostado: lectura centrada en toda la pantalla y, si suena, el botón entra al lado
            Row(
                Modifier
                    .fillMaxSize()
                    .padding(horizontal = 32.dp, vertical = 16.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Box(Modifier.weight(1f).fillMaxHeight(), contentAlignment = Alignment.Center) {
                    NightReading(
                        state = state,
                        alarmState = alarmState,
                        ringing = activeRinging,
                        availWidth = if (hasBottomAction) (width - 88.dp) * 0.54f else width - 64.dp,
                        availHeight = height - 32.dp,
                        showAge = !activeRinging,
                        clockColor = clockColor,
                        secondaryColor = secondaryColor,
                        detailColor = detailColor,
                        modifier = Modifier.offset(driftX, driftY),
                    )
                }
                AnimatedVisibility(
                    visible = hasBottomAction,
                    enter = fadeIn(tween(260)) + expandHorizontally(tween(340, easing = Motion.EaseOut)),
                    exit = fadeOut(tween(200)) + shrinkHorizontally(tween(280, easing = Motion.EaseInOut)),
                ) {
                    Box(
                        Modifier
                            .width((width * 0.42f).coerceIn(220.dp, 360.dp))
                            .fillMaxHeight()
                            .safeDrawingPadding()
                            .padding(start = 20.dp),
                        contentAlignment = Alignment.Center,
                    ) {
                        actionButton((height * 0.44f).coerceIn(72.dp, 200.dp), Modifier)
                    }
                }
            }
        } else {
            // Vertical: sin botón ocupa toda la pantalla (centrado exacto); al sonar el botón entra abajo sin desmontar la lectura
            Column(
                Modifier.fillMaxSize(),
                horizontalAlignment = Alignment.CenterHorizontally,
            ) {
                AnimatedVisibility(
                    visible = hasBottomAction && showExit,
                    enter = expandVertically(tween(320, easing = Motion.EaseOut)),
                    exit = shrinkVertically(tween(260, easing = Motion.EaseInOut)),
                ) {
                    Spacer(Modifier.statusBarsPadding().height(56.dp))
                }
                Box(
                    Modifier
                        .weight(1f)
                        .fillMaxWidth()
                        .padding(horizontal = 24.dp),
                    contentAlignment = Alignment.Center,
                ) {
                    NightReading(
                        state = state,
                        alarmState = alarmState,
                        ringing = activeRinging,
                        availWidth = width - 48.dp,
                        availHeight = if (hasBottomAction) height * 0.56f else height - 40.dp,
                        showAge = !activeRinging,
                        clockColor = clockColor,
                        secondaryColor = secondaryColor,
                        detailColor = detailColor,
                        modifier = Modifier.offset(driftX, driftY),
                    )
                }
                AnimatedVisibility(
                    visible = hasBottomAction,
                    enter = fadeIn(tween(260)) + expandVertically(tween(340, easing = Motion.EaseOut)),
                    exit = fadeOut(tween(200)) + shrinkVertically(tween(280, easing = Motion.EaseInOut)),
                ) {
                    val targetHeight = if (activeRinging) (height * 0.22f).coerceIn(96.dp, 208.dp) else 64.dp
                    Box(
                        Modifier
                            .fillMaxWidth()
                            .navigationBarsPadding()
                            .padding(start = 24.dp, end = 24.dp, top = 8.dp, bottom = 20.dp),
                        contentAlignment = Alignment.Center,
                    ) {
                        actionButton(targetHeight, Modifier)
                    }
                }
            }
        }

        // «Salir» flota en la esquina superior derecha para nunca desviar el centro de la lectura
        if (showExit) {
            Box(
                Modifier
                    .fillMaxSize()
                    .safeDrawingPadding()
                    .padding(horizontal = 20.dp, vertical = 12.dp),
                contentAlignment = Alignment.TopEnd,
            ) {
                PillButton(
                    text = stringResource(R.string.nivela_exit),
                    icon = R.drawable.nivela_ic_close,
                    background = exitBg,
                    foreground = exitFg,
                    onClick = onExit,
                    modifier = Modifier.graphicsLayer { alpha = exitAlpha.value },
                )
            }
        }
    }
}

@Composable
private fun ActionArea(
    alarmState: AlarmState,
    ringing: Boolean,
    stopBg: Color,
    stopFg: Color,
    minHeight: Dp,
    onStop: () -> Unit,
    onSilencedAction: (() -> Unit)?,
    modifier: Modifier = Modifier,
) {
    val mode = when {
        alarmState is AlarmState.Ringing -> 1
        ringing -> 2
        alarmState is AlarmState.Silenced && onSilencedAction != null -> 3
        else -> 0
    }
    AnimatedContent(
        targetState = mode,
        modifier = modifier.fillMaxWidth(),
        transitionSpec = {
            (fadeIn(tween(260)) + slideInVertically(tween(320, easing = Motion.EaseOut)) { it / 3 }) togetherWith
                (fadeOut(tween(180)) + slideOutVertically(tween(220)) { it / 4 })
        },
        label = "bedsideAction",
    ) { currentMode ->
        Box(Modifier.fillMaxWidth(), contentAlignment = Alignment.Center) {
            when (currentMode) {
                1 -> {
                    Pressable(
                        onClick = onStop,
                        color = stopBg,
                        focusColor = stopBg,
                        modifier = Modifier.widthIn(max = 640.dp).fillMaxWidth().heightIn(min = minHeight),
                        shape = RoundedCornerShape(36.dp),
                    ) {
                        Text(
                            stringResource(R.string.nivela_silence),
                            NivelaType.headline.sized(42.dp, FontWeight.Bold),
                            stopFg,
                            Modifier.padding(horizontal = 16.dp, vertical = 12.dp),
                        )
                    }
                }
                2 -> {
                    Pressable(
                        onClick = onStop,
                        color = stopBg,
                        focusColor = stopBg,
                        modifier = Modifier.widthIn(max = 640.dp).fillMaxWidth().heightIn(min = minHeight),
                        shape = RoundedCornerShape(36.dp),
                    ) {
                        Text(
                            stringResource(R.string.nivela_stop_alarm),
                            NivelaType.headline.sized(42.dp, FontWeight.Bold),
                            stopFg,
                        )
                    }
                }
                3 -> {
                    val alarm = (alarmState as? AlarmState.Silenced)?.alarm
                    val labelId = if (alarm?.test == true) R.string.nivela_back_settings else R.string.nivela_open_nivela
                    Pressable(
                        onClick = { onSilencedAction?.invoke() },
                        color = Color(0xFF1D2D78),
                        focusColor = Color.White,
                        modifier = Modifier.widthIn(max = 640.dp).fillMaxWidth().heightIn(min = 60.dp),
                        shape = RoundedCornerShape(32.dp),
                    ) {
                        Text(stringResource(labelId), NivelaType.label, Color.White, Modifier.padding(horizontal = 20.dp, vertical = 16.dp))
                    }
                }
                else -> Unit
            }
        }
    }
}

@Composable
private fun NightReading(
    state: DashboardState,
    alarmState: AlarmState,
    ringing: Boolean,
    availWidth: Dp,
    availHeight: Dp,
    showAge: Boolean,
    clockColor: Color,
    secondaryColor: Color,
    detailColor: Color,
    modifier: Modifier = Modifier,
) {
    val activeAlarm: Alarm? = when (alarmState) {
        is AlarmState.Ringing -> alarmState.alarm
        is AlarmState.Silenced -> alarmState.alarm
        AlarmState.Quiet -> null
    }
    val alarmForReading: Alarm? = activeAlarm?.takeIf { alarmState is AlarmState.Ringing || it.test || state.latest == null }

    val unit: GlucoseUnit = alarmForReading?.unit ?: state.unit
    val mgdl: Double? = alarmForReading?.mgdl ?: state.latest?.mgdl
    val trend: Trend = alarmForReading?.trend ?: state.trend
    val delta: Double? = if (alarmForReading != null) alarmForReading.deltaMgdl else state.delta
    val lost: Boolean = if (alarmForReading != null) alarmForReading.kind == AlarmKind.Lost else state.stale
    val zone: GlucoseZone = mgdl?.let { zoneOf(it, state.range) } ?: GlucoseZone.InRange

    val targetNumberColor = when {
        ringing -> Color.White.copy(alpha = if (lost) 0.65f else 1f)
        lost || zone == GlucoseZone.InRange -> Resting
        else -> ZonesOnDark[zone]
    }
    val numberColor by animateColorAsState(targetNumberColor, tween(600, easing = Motion.EaseInOut), label = "zoneColor")

    val clock = rememberClock()
    val context = LocalContext.current
    val formatted = mgdl?.let { formatGlucose(it, unit) } ?: "--"
    val chars = formatted.length.coerceAtLeast(2)
    val maxNumberSize = minOf(
        availWidth / (chars * 0.58f),
        availHeight * (if (ringing) 0.36f else 0.42f),
        196.dp,
    ).coerceAtLeast(56.dp)
    val clockSize = minOf(44.dp, availWidth * 0.11f, availHeight * 0.10f).coerceAtLeast(22.dp)
    val statusSize = minOf(32.dp, availWidth * 0.072f, availHeight * 0.085f).coerceAtLeast(18.dp)

    val alarmHeading: String? = when (alarmState) {
        is AlarmState.Ringing -> {
            val base = stringResource(alarmState.alarm.kind.title)
            if (alarmState.alarm.test) stringResource(R.string.nivela_alarm_test, base) else base
        }
        is AlarmState.Silenced -> stringResource(if (alarmState.alarm.test) R.string.nivela_test_done else R.string.nivela_silenced)
        AlarmState.Quiet -> null
    }

    val silencedNote: String? = (alarmState as? AlarmState.Silenced)?.let { s ->
        val until = clock.time(s.untilMs)
        when {
            s.alarm.test -> stringResource(R.string.nivela_test_note)
            s.alarm.kind == AlarmKind.Urgent || s.alarm.kind == AlarmKind.Low -> stringResource(R.string.nivela_silenced_low, until)
            else -> stringResource(R.string.nivela_silenced_note, until)
        }
    }

    Column(
        modifier
            .fillMaxWidth()
            .verticalScroll(rememberScrollState()),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        // Hora actual
        Text(
            clock.time(state.nowMs),
            NivelaType.display.sized(clockSize, FontWeight.Medium),
            clockColor,
            maxLines = 1,
        )

        // Encabezado animado de alarma o confirmación de silencio
        AnimatedVisibility(
            visible = alarmHeading != null,
            enter = fadeIn(tween(300)) + expandVertically(tween(320, easing = Motion.EaseOut)),
            exit = fadeOut(tween(220)) + shrinkVertically(tween(260)),
        ) {
            alarmHeading?.let { headingText ->
                val pillBg = if (ringing) Color.White.copy(alpha = 0.2f) else Color(0xFF1D2D78)
                Box(
                    Modifier
                        .padding(top = 12.dp)
                        .background(pillBg, CircleShape)
                        .padding(horizontal = 18.dp, vertical = 6.dp),
                    contentAlignment = Alignment.Center,
                ) {
                    Text(
                        headingText,
                        NivelaType.label.sized(minOf(20.dp, availWidth * 0.052f).coerceAtLeast(15.dp), FontWeight.SemiBold),
                        Color.White,
                        Modifier.semantics {
                            heading()
                            liveRegion = if (ringing) LiveRegionMode.Assertive else LiveRegionMode.Polite
                        },
                    )
                }
            }
        }

        // Cifra principal, ópticamente centrada y sin padding vertical desigual de la fuente
        val spoken = mgdl?.let {
            stringResource(R.string.nivela_reading_a11y, formatted, unit.label) +
                if (trend == Trend.None || lost) "" else ", " + stringResource(trend.label)
        }.orEmpty()
        Box(
            Modifier
                .fillMaxWidth()
                .padding(top = 10.dp, bottom = 10.dp)
                .graphicsLayer { alpha = if (!ringing && lost) 0.45f else 1f }
                .clearAndSetSemantics { if (spoken.isNotEmpty()) contentDescription = spoken },
            contentAlignment = Alignment.Center,
        ) {
            val numberStyle = NivelaType.display
                .sized(maxNumberSize, FontWeight.Bold, lineHeightEm = 0.96f)
                .copy(textAlign = TextAlign.Center)
            if (mgdl == null) {
                Text("--", numberStyle, numberColor, maxLines = 1)
            } else {
                Count(mgdl, unit, numberStyle, numberColor)
            }
        }

        // Flecha + estado centrados como bloque
        Row(
            Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(10.dp, Alignment.CenterHorizontally),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            if (!lost && trend != Trend.None) {
                TrendArrow(trend, secondaryColor, statusSize * 1.1f)
            }
            val statusLabel = when {
                mgdl == null -> stringResource(R.string.nivela_waiting)
                lost -> stringResource(R.string.nivela_no_signal)
                else -> stateText(zone, trend)
            }
            Text(
                statusLabel,
                NivelaType.headline.sized(statusSize, FontWeight.SemiBold).copy(textAlign = TextAlign.Center),
                secondaryColor,
                Modifier.semantics { liveRegion = LiveRegionMode.Polite },
            )
        }

        // Cambio en 5 min / predicción / antigüedad
        val detailLine = when {
            activeAlarm != null && alarmState is AlarmState.Ringing -> {
                if (lost) stringResource(R.string.nivela_last_reading_at, clock.time(activeAlarm.readingMs))
                else context.changeText(delta, unit)
            }
            showAge && state.latest != null -> {
                val age = ageText(state.latest.timeMs, state.nowMs)
                if (state.stale) stringResource(R.string.nivela_last_reading, age)
                else stringResource(R.string.nivela_delta_age, deltaText(delta, unit), age)
            }
            else -> null
        }
        if (detailLine != null) {
            Text(
                detailLine,
                NivelaType.body.copy(textAlign = TextAlign.Center),
                detailColor,
                Modifier.fillMaxWidth().padding(top = 8.dp),
            )
        }

        // Predicción (ej. baja en camino en 30 min)
        val prediction = activeAlarm?.takeIf { alarmState is AlarmState.Ringing }?.let { context.predictedText(it) }
        AnimatedVisibility(visible = prediction != null, enter = fadeIn(tween(260)), exit = fadeOut(tween(180))) {
            prediction?.let {
                Text(
                    it,
                    NivelaType.label.copy(textAlign = TextAlign.Center),
                    Color.White,
                    Modifier.fillMaxWidth().padding(top = 4.dp),
                )
            }
        }

        // Nota de silencio o prueba terminada
        AnimatedVisibility(
            visible = silencedNote != null,
            enter = fadeIn(tween(300)) + expandVertically(tween(300)),
            exit = fadeOut(tween(200)) + shrinkVertically(tween(200)),
        ) {
            silencedNote?.let {
                Text(
                    it,
                    NivelaType.body.copy(textAlign = TextAlign.Center),
                    Resting,
                    Modifier.padding(top = 12.dp).widthIn(max = 360.dp),
                )
            }
        }
    }
}

/** Tamaño ligado a la pantalla y sin padding vertical extra para centrar ópticamente cifras gigantes. */
@Composable
private fun TextStyle.sized(size: Dp, weight: FontWeight, lineHeightEm: Float = 1.1f): TextStyle =
    copy(
        fontSize = with(LocalDensity.current) { size.toSp() },
        lineHeight = lineHeightEm.em,
        fontWeight = weight,
        textAlign = TextAlign.Center,
        platformStyle = PlatformTextStyle(includeFontPadding = false),
        lineHeightStyle = LineHeightStyle(
            alignment = LineHeightStyle.Alignment.Center,
            trim = LineHeightStyle.Trim.Both,
        ),
    )
