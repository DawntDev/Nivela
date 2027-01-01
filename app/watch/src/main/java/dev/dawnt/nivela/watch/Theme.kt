// SPDX-License-Identifier: GPL-3.0-or-later
package dev.dawnt.nivela.watch

import androidx.compose.animation.core.CubicBezierEasing
import androidx.compose.animation.core.Easing
import androidx.compose.animation.core.spring
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.PlatformTextStyle
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.Font
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.LineBreak
import androidx.compose.ui.text.style.LineHeightStyle
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.em
import androidx.compose.ui.unit.sp
import kotlin.math.ln

/**
 * Los colores son los del tema oscuro del teléfono (`Midnight` en ui/Theme.kt) y los de su pantalla de alarma
 * (ui/Bedside.kt), con el mismo valor. Solo cambia el fondo: Wear OS lo pide negro.
 */
object Palette {
    val ink = Color(0xFFE6F0FF)
    val muted = Color(0xFFA9B9E6)
    val subtle = Color(0xFF1D2D78)
    val row = Color(0xFF101B4F)
    val action = Color(0xFF7DB8FF)
    val onAction = Color(0xFF0A1238)

    /** Cifra que ya no es de ahora, como en el modo mesita. */
    val old = Color(0xFFB9C6F2)

    fun zone(zone: Zone) = when (zone) {
        Zone.VeryLow -> Color(0xFF4A83FF)
        Zone.Low -> Color(0xFF6EC6FF)
        Zone.InRange -> Color(0xFF4BD3A0)
        Zone.High -> Color(0xFFFFC95C)
        Zone.VeryHigh -> Color(0xFFFF8560)
    }

    /** La cifra, y el texto que la acompaña. */
    fun hero(zone: Zone): Pair<Color, Color> = when (zone) {
        Zone.VeryLow -> Color(0xFF6B9AFF) to Color(0xFFA9C2FF)
        Zone.Low -> Color(0xFFB5E6FF) to Color(0xFFA9CFE8)
        Zone.InRange -> ink to muted
        Zone.High -> Color(0xFFFFD37A) to Color(0xFFF3DCAE)
        Zone.VeryHigh -> Color(0xFFFF8560) to Color(0xFFFFC4B0)
    }

    /** Fondo de la alarma y su resplandor. */
    fun alarm(kind: AlarmKind): Pair<Color, Color> = when (kind) {
        AlarmKind.Urgent -> Color(0xFF1A3FA8) to Color(0xFF4A83FF)
        AlarmKind.Low, AlarmKind.Forecast, AlarmKind.Falling -> Color(0xFF1B5FB4) to Color(0xFF6EC6FF)
        AlarmKind.High, AlarmKind.Rising -> Color(0xFFB83A1B) to Color(0xFFFF8560)
        AlarmKind.Lost -> Color(0xFF3F4770) to Color(0xFF7B88C6)
    }
}

/** Las mismas curvas que `Motion` en el teléfono. */
object Motion {
    val EaseOut = CubicBezierEasing(0.23f, 1f, 0.32f, 1f)
    val EaseInOut = CubicBezierEasing(0.77f, 0f, 0.175f, 1f)
    val Count = Easing { t -> ln(1 + 30 * t) / ln(31f) }
    val Turn = spring<Float>(dampingRatio = 0.7f, stiffness = 180f)
}

private val Gabarito = FontFamily(Font(R.font.nivela_gabarito_600, FontWeight.SemiBold), Font(R.font.nivela_gabarito_700, FontWeight.Bold))
private val Figtree = FontFamily(Font(R.font.nivela_figtree_500, FontWeight.Medium), Font(R.font.nivela_figtree_600, FontWeight.SemiBold))

object Type {
    private val base = TextStyle(
        textAlign = TextAlign.Center,
        lineBreak = LineBreak.Heading, // Líneas parejas, sin una palabra sola al final
        platformStyle = PlatformTextStyle(includeFontPadding = false),
        lineHeightStyle = LineHeightStyle(LineHeightStyle.Alignment.Center, LineHeightStyle.Trim.Both),
    )

    /** Cifras tabulares: el número no baila al cambiar. */
    val number = base.copy(fontFamily = Gabarito, fontWeight = FontWeight.Bold, letterSpacing = (-0.045).em, lineHeight = 0.96.em, fontFeatureSettings = "tnum")
    val title = base.copy(fontFamily = Gabarito, fontWeight = FontWeight.SemiBold, fontSize = 17.sp, lineHeight = 1.15.em, letterSpacing = (-0.02).em)
    val body = base.copy(fontFamily = Figtree, fontWeight = FontWeight.Medium, fontSize = 14.sp, lineHeight = 1.3.em)
    val label = body.copy(fontWeight = FontWeight.SemiBold)
    val axis = body.copy(fontSize = 12.sp, lineHeight = 1.1.em, fontFeatureSettings = "tnum")
}
