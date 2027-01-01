// SPDX-License-Identifier: GPL-3.0-or-later
package dev.dawnt.nivela.ui

import androidx.compose.animation.animateColor
import androidx.compose.animation.core.CubicBezierEasing
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.animation.core.updateTransition
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.ReadOnlyComposable
import androidx.compose.runtime.State
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.key
import androidx.compose.runtime.remember
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.Font
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.em
import androidx.compose.ui.unit.sp
import dev.dawnt.nivela.domain.GlucoseZone
import tk.glucodata.R

/** Colores de zona. Nunca se usan como marca. */
class ZoneColors(
    val veryLow: Color,
    val low: Color,
    val inRange: Color,
    val high: Color,
    val veryHigh: Color,
) {
    operator fun get(zone: GlucoseZone) = when (zone) {
        GlucoseZone.VeryLow -> veryLow
        GlucoseZone.Low -> low
        GlucoseZone.InRange -> inRange
        GlucoseZone.High -> high
        GlucoseZone.VeryHigh -> veryHigh
    }
}

enum class HeroState { Ok, VeryHigh, High, Low, VeryLow, Stale }

/** Cabecera: su fondo o su texto cambian cuando la lectura exige atención. */
class HeroColors(
    val background: Color,
    val ink: Color,
    val soft: Color,
    val line: Color,
    val dot: Color,
    val tint: Color,
    val low: Color,
    val high: Color,
    val veryHigh: Color,
    val live: Color,
)

class NivelaColors(
    val dark: Boolean,
    val canvas: Color,
    val surface: Color,
    val surfaceSubtle: Color,
    val ink: Color,
    val muted: Color,
    val border: Color,
    val accent: Color,
    val onAccent: Color,
    val zones: ZoneColors,
    val carbs: Color,
    val okText: Color,
    val okFill: Color,
    val switchOff: Color,
    private val heroes: Map<HeroState, HeroColors>,
) {
    fun hero(state: HeroState) = heroes.getValue(state)

    /** La gráfica dentro de una tarjeta, sobre [surface]. */
    val card = HeroColors(
        background = surface, ink = ink, soft = muted, line = zones.inRange, dot = accent, tint = surfaceSubtle,
        low = zones.low, high = zones.high, veryHigh = zones.veryHigh, live = accent,
    )
}

/** Aviso de que falta algo para que suenen las alarmas. Igual en los dos temas. */
val WarnFill = Color(0xFFFFCB66)
val WarnInk = Color(0xFF0C1452)

/** Zonas sobre fondo oscuro: tema Medianoche, modo mesita. */
val ZonesOnDark = ZoneColors(
    veryLow = Color(0xFF4A83FF),
    low = Color(0xFF6EC6FF),
    inRange = Color(0xFF4BD3A0),
    high = Color(0xFFFFC95C),
    veryHigh = Color(0xFFFF8560),
)

// Los valores son los de web/src/index.css; si cambian allí, cambian aquí.

private val Electric = NivelaColors(
    dark = false,
    canvas = Color(0xFFEEF2FF),
    surface = Color.White,
    surfaceSubtle = Color(0xFFDDE5FF),
    ink = Color(0xFF0C1452),
    muted = Color(0xFF4A5288),
    border = Color(0xFFCBD6FB),
    accent = Color(0xFF1F3BFF),
    onAccent = Color.White,
    zones = ZoneColors(
        veryLow = Color(0xFF1A3FA8),
        low = Color(0xFF1F6FD0),
        inRange = Color(0xFF17805A),
        high = Color(0xFFB36B00),
        veryHigh = Color(0xFFC8401F),
    ),
    carbs = Color(0xFF7A2FD0),
    okText = Color(0xFF0F6344),
    okFill = Color(0x1F17805A),
    switchOff = Color(0xFF7F8ABD),
    heroes = mapOf(
        HeroState.Ok to HeroColors(
            background = Color(0xFF1F3BFF), ink = Color.White, soft = Color(0xFFD6E0FF), line = Color.White,
            dot = Color.White, tint = Color(0x24FFFFFF), low = Color(0xFF8BE0FF), high = Color(0xFFFFD37A),
            veryHigh = Color(0xFFFFA58A), live = Color(0xFFFF453A),
        ),
        HeroState.VeryHigh to HeroColors(
            background = Color(0xFFB83A1B), ink = Color(0xFFFFFFFF), soft = Color(0xFFFFE3DA), line = Color(0xFFFFFFFF),
            dot = Color(0xFFFFFFFF), tint = Color(0x2E000000), low = Color(0xFF8BE0FF), high = Color(0xFFFFD37A),
            veryHigh = Color(0xFFFFB59E), live = Color(0xFFFFFFFF),
        ),
        HeroState.High to HeroColors(
            background = Color(0xFFFFCB66), ink = Color(0xFF0C1452), soft = Color(0xFF2F3463), line = Color(0xFF0C1452),
            dot = Color(0xFF0C1452), tint = Color(0x1A0C1452), low = Color(0xFF1F52D6), high = Color(0xFFB04A00),
            veryHigh = Color(0xFFB3261A), live = Color(0xFFDC2626),
        ),
        HeroState.VeryLow to HeroColors(
            background = Color(0xFF0C1452), ink = Color(0xFFA9E0FB), soft = Color(0xFFB9C9F5), line = Color(0xFFE6F0FF),
            dot = Color(0xFFA9E0FB), tint = Color(0x26A9E0FB), low = Color(0xFF6EC6FF), high = Color(0xFFFFD37A),
            veryHigh = Color(0xFFFFA58A), live = Color(0xFFFF453A),
        ),
        HeroState.Low to HeroColors(
            background = Color(0xFFA9E0FB), ink = Color(0xFF0C1452), soft = Color(0xFF2B3570), line = Color(0xFF0C1452),
            dot = Color(0xFF0C1452), tint = Color(0x1A0C1452), low = Color(0xFF1D4FE0), high = Color(0xFFA34A00),
            veryHigh = Color(0xFFB3261A), live = Color(0xFFDC2626),
        ),
        HeroState.Stale to HeroColors(
            background = Color(0xFF3F4770), ink = Color.White, soft = Color(0xFFDDE3FB), line = Color.White,
            dot = Color(0xFFC3CDF0), tint = Color(0x24FFFFFF), low = Color(0xFF8BE0FF), high = Color(0xFFFFD37A),
            veryHigh = Color(0xFFFFA58A), live = Color(0xFFFF453A),
        ),
    ),
)

private val Midnight = NivelaColors(
    dark = true,
    canvas = Color(0xFF0A1238),
    surface = Color(0xFF101B4F),
    surfaceSubtle = Color(0xFF1D2D78),
    ink = Color(0xFFE6F0FF),
    muted = Color(0xFFA9B9E6),
    border = Color(0xFF2A3E9A),
    accent = Color(0xFF7DB8FF),
    onAccent = Color(0xFF0A1238),
    zones = ZonesOnDark,
    carbs = Color(0xFFD0B0FF),
    okText = Color(0xFF6FE0B6),
    okFill = Color(0x244BD3A0),
    switchOff = Color(0xFF5A6CC0),
    heroes = mapOf(
        HeroState.Ok to HeroColors(
            background = Color(0xFF0A1238), ink = Color(0xFFE6F0FF), soft = Color(0xFFA9B9E6), line = Color(0xFFE6F0FF),
            dot = Color(0xFFE6F0FF), tint = Color(0x24FFFFFF), low = Color(0xFF6CC8FF), high = Color(0xFFFFC95C),
            veryHigh = Color(0xFFFF8560), live = Color(0xFFFF453A),
        ),
        HeroState.VeryHigh to HeroColors(
            background = Color(0xFF0A1238), ink = Color(0xFFFF8560), soft = Color(0xFFFFC4B0), line = Color(0xFFE6F0FF),
            dot = Color(0xFFFF8560), tint = Color(0x26FF8560), low = Color(0xFF6CC8FF), high = Color(0xFFFFC95C),
            veryHigh = Color(0xFFFF8560), live = Color(0xFFFF453A),
        ),
        HeroState.High to HeroColors(
            background = Color(0xFF0A1238), ink = Color(0xFFFFD37A), soft = Color(0xFFF3DCAE), line = Color(0xFFE6F0FF),
            dot = Color(0xFFFFD37A), tint = Color(0x26FFD37A), low = Color(0xFF6CC8FF), high = Color(0xFFFFC95C),
            veryHigh = Color(0xFFFF8560), live = Color(0xFFFF453A),
        ),
        HeroState.VeryLow to HeroColors(
            background = Color(0xFF0A1238), ink = Color(0xFF6B9AFF), soft = Color(0xFFA9C2FF), line = Color(0xFFE6F0FF),
            dot = Color(0xFF6B9AFF), tint = Color(0x266B9AFF), low = Color(0xFF5CC4FF), high = Color(0xFFFFC95C),
            veryHigh = Color(0xFFFF8560), live = Color(0xFFFF453A),
        ),
        HeroState.Low to HeroColors(
            background = Color(0xFF0A1238), ink = Color(0xFFB5E6FF), soft = Color(0xFFA9CFE8), line = Color(0xFFE6F0FF),
            dot = Color(0xFFB5E6FF), tint = Color(0x26B5E6FF), low = Color(0xFF5CC4FF), high = Color(0xFFFFC95C),
            veryHigh = Color(0xFFFF8560), live = Color(0xFFFF453A),
        ),
        HeroState.Stale to HeroColors(
            background = Color(0xFF1A2145), ink = Color(0xFFE6F0FF), soft = Color(0xFFC3CDF0), line = Color(0xFFC3CDF0),
            dot = Color(0xFFC3CDF0), tint = Color(0x24FFFFFF), low = Color(0xFF6CC8FF), high = Color(0xFFFFC95C),
            veryHigh = Color(0xFFFF8560), live = Color(0xFFFF453A),
        ),
    ),
)

private val Gabarito = FontFamily(
    Font(R.font.nivela_gabarito_500, FontWeight.Medium),
    Font(R.font.nivela_gabarito_600, FontWeight.SemiBold),
    Font(R.font.nivela_gabarito_700, FontWeight.Bold),
)

private val Figtree = FontFamily(
    Font(R.font.nivela_figtree_400, FontWeight.Normal),
    Font(R.font.nivela_figtree_500, FontWeight.Medium),
    Font(R.font.nivela_figtree_600, FontWeight.SemiBold),
    Font(R.font.nivela_figtree_700, FontWeight.Bold),
)

object NivelaType {
    /** Cifras tabulares: el número no baila al cambiar. */
    private const val TABULAR = "tnum"

    val display = TextStyle(
        fontFamily = Gabarito, fontWeight = FontWeight.Bold, letterSpacing = (-0.045).em, fontFeatureSettings = TABULAR,
    )
    val headline = TextStyle(
        fontFamily = Gabarito, fontWeight = FontWeight.SemiBold, fontSize = 28.sp, lineHeight = 33.sp, letterSpacing = (-0.02).em,
    )
    val title = headline.copy(fontSize = 24.sp, lineHeight = 29.sp)
    val metric = headline.copy(fontSize = 26.sp, lineHeight = 31.sp, fontFeatureSettings = TABULAR)
    val body = TextStyle(fontFamily = Figtree, fontSize = 17.sp, lineHeight = 24.sp)
    val label = body.copy(fontWeight = FontWeight.SemiBold)
    val small = body.copy(fontSize = 15.sp, lineHeight = 21.sp)
    val smallStrong = small.copy(fontWeight = FontWeight.SemiBold)
    val axis = body.copy(fontSize = 13.sp, lineHeight = 16.sp, fontFeatureSettings = TABULAR)
}

object Motion {
    /** Las mismas curvas que --ease-out y --ease-in-out en la web. */
    val EaseOut = CubicBezierEasing(0.23f, 1f, 0.32f, 1f)
    val EaseInOut = CubicBezierEasing(0.77f, 0f, 0.175f, 1f)

    /** Giro de la flecha: se pasa un poco y vuelve. Es el único movimiento con rebote. */
    val Turn = spring<Float>(dampingRatio = 0.7f, stiffness = 180f)

    /** Todo lo demás llega sin rebote. */
    val Settle = spring<Float>(dampingRatio = Spring.DampingRatioNoBouncy, stiffness = 500f)

    /** Cambio de color al cruzar de zona o sonar una alarma. Igual que --hero-shift en la web. */
    val Shift = tween<Color>(durationMillis = 650, easing = EaseInOut)
}

/**
 * La cabecera pasa de un estado a otro con todos sus colores a la vez: si el texto se adelanta al fondo,
 * deja de leerse. Al cambiar de tema no se anima, porque el resto de la pantalla tampoco lo hace.
 */
@Composable
fun animateHero(state: HeroState): State<HeroColors> {
    val colors = NivelaTheme.colors
    return key(colors) {
        val shift = updateTransition(state, label = "hero")

        @Composable
        fun color(name: String, pick: (HeroColors) -> Color) =
            shift.animateColor(transitionSpec = { Motion.Shift }, label = name) { pick(colors.hero(it)) }

        val background = color("background") { it.background }
        val ink = color("ink") { it.ink }
        val soft = color("soft") { it.soft }
        val line = color("line") { it.line }
        val dot = color("dot") { it.dot }
        val tint = color("tint") { it.tint }
        val low = color("low") { it.low }
        val high = color("high") { it.high }
        val veryHigh = color("veryHigh") { it.veryHigh }
        val live = color("live") { it.live }
        remember {
            derivedStateOf {
                HeroColors(
                    background = background.value, ink = ink.value, soft = soft.value, line = line.value, dot = dot.value,
                    tint = tint.value, low = low.value, high = high.value, veryHigh = veryHigh.value, live = live.value,
                )
            }
        }
    }
}

fun colorsFor(dark: Boolean): NivelaColors = if (dark) Midnight else Electric

private val LocalNivelaColors = staticCompositionLocalOf { Electric }

object NivelaTheme {
    val colors: NivelaColors
        @Composable @ReadOnlyComposable get() = LocalNivelaColors.current
}

@Composable
fun NivelaTheme(dark: Boolean, content: @Composable () -> Unit) {
    CompositionLocalProvider(LocalNivelaColors provides colorsFor(dark), content = content)
}
