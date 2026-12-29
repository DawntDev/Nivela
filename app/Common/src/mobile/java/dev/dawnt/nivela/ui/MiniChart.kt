// SPDX-License-Identifier: GPL-3.0-or-later
package dev.dawnt.nivela.ui

import android.content.Context
import android.content.res.Configuration
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.DashPathEffect
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.Typeface
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.asAndroidPath
import androidx.compose.ui.graphics.toArgb
import androidx.core.content.ContextCompat
import androidx.core.content.res.ResourcesCompat
import dev.dawnt.nivela.data.GlucoseSnapshot
import dev.dawnt.nivela.data.ThemeChoice
import dev.dawnt.nivela.domain.GlucoseReading
import dev.dawnt.nivela.domain.GlucoseUnit
import dev.dawnt.nivela.domain.Standard
import dev.dawnt.nivela.domain.TargetRange
import dev.dawnt.nivela.domain.Trend
import dev.dawnt.nivela.domain.between
import dev.dawnt.nivela.domain.chartRange
import dev.dawnt.nivela.domain.chartRuns
import dev.dawnt.nivela.domain.formatGlucose
import kotlin.math.roundToInt
import tk.glucodata.R

const val MINI_CHART_MS = 3 * 3_600_000L

/** Para lo que se dibuja fuera de la app: notificación y widgets. */
fun ThemeChoice.isDark(context: Context): Boolean = when (this) {
    ThemeChoice.System -> context.resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK == Configuration.UI_MODE_NIGHT_YES
    ThemeChoice.Electric -> false
    ThemeChoice.Midnight -> true
}

internal fun Context.typeface(font: Int): Typeface = runCatching { ResourcesCompat.getFont(this, font) }.getOrNull() ?: Typeface.DEFAULT_BOLD

/** La flecha de la cabecera, girada, para sitios que solo aceptan imágenes. */
fun trendBitmap(context: Context, trend: Trend, color: Color, size: Int): Bitmap {
    val bitmap = Bitmap.createBitmap(if (trend.double) size * 9 / 5 else size, size, Bitmap.Config.ARGB_8888)
    val arrow = ContextCompat.getDrawable(context, R.drawable.nivela_ic_arrow)!!.mutate().apply {
        setTint(color.toArgb())
        setBounds(0, 0, size, size)
    }
    val canvas = Canvas(bitmap)
    for (x in if (trend.double) listOf(0, size * 4 / 5) else listOf(0)) {
        canvas.save()
        canvas.translate(x.toFloat(), 0f)
        canvas.rotate(trend.angle, size / 2f, size / 2f)
        arrow.draw(canvas)
        canvas.restore()
    }
    return bitmap
}

/**
 * Las últimas 3 h en pequeño, con los colores de la cabecera. Pinta sobre un Canvas de Android porque ni la
 * notificación ni los widgets admiten Compose. Conserva sus objetos de una vez a otra: se usa con cada
 * lectura, siempre en el hilo principal.
 */
class MiniChart(private val context: Context) {
    private val curve = Path()
    private val line = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
    }
    private val limit = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }
    private val fill = Paint(Paint.ANTI_ALIAS_FLAG)
    private val text = Paint(Paint.ANTI_ALIAS_FLAG)
    private val display by lazy { context.typeface(R.font.nivela_gabarito_700) }
    private val body by lazy { context.typeface(R.font.nivela_figtree_600) }
    private var picture: Bitmap? = null

    /** Banda objetivo, curva y último punto dentro de [box]. [dp] son los píxeles de un dp en ese lienzo. */
    fun draw(canvas: Canvas, box: RectF, readings: List<GlucoseReading>, unit: GlucoseUnit, range: TargetRange, colors: HeroColors, dp: Float) {
        val last = readings.lastOrNull() ?: return
        val from = last.timeMs - MINI_CHART_MS
        val visible = readings.between(from, last.timeMs)
        val scale = chartRange(visible, range)
        text.typeface = body
        text.textSize = 11 * dp
        text.color = colors.soft.toArgb()
        text.textAlign = Paint.Align.RIGHT
        val limits = listOf(range.low.toDouble(), range.high.toDouble())
        val labels = limits.map { formatGlucose(it, unit) }
        val left = box.left + labels.maxOf(text::measureText) + 6 * dp
        // Sitio para el punto y para el grosor de la curva
        val right = box.right - 7 * dp
        val top = box.top + 4 * dp
        val bottom = box.bottom - 4 * dp
        fun x(timeMs: Long) = left + (timeMs - from).toFloat() / MINI_CHART_MS * (right - left)
        fun y(mgdl: Double) = top + (1 - (mgdl - scale.start) / (scale.endInclusive - scale.start)).toFloat() * (bottom - top)

        fill.color = colors.ink.copy(alpha = 0.09f).toArgb()
        canvas.drawRect(left, y(limits[1]), right, y(limits[0]), fill)
        limit.color = colors.ink.copy(alpha = 0.5f).toArgb()
        limit.strokeWidth = dp
        limit.pathEffect = DashPathEffect(floatArrayOf(2 * dp, 4 * dp), 0f)
        limits.forEachIndexed { i, mgdl ->
            canvas.drawLine(left, y(mgdl), right, y(mgdl), limit)
            canvas.drawText(labels[i], left - 5 * dp, y(mgdl) + 4 * dp, text)
        }

        curve.reset()
        for (run in chartRuns(visible, MINI_CHART_MS, (right - left) / dp)) {
            curve.addSmooth(FloatArray(run.size) { x(run[it].timeMs) }, FloatArray(run.size) { y(run[it].mgdl) })
        }
        val stops = listOf(Standard.VERY_HIGH to colors.veryHigh, limits[1] to colors.high, limits[1] to colors.line, limits[0] to colors.line, limits[0] to colors.low)
        line.shader = LinearGradient(
            0f, top, 0f, bottom, stops.map { it.second.toArgb() }.toIntArray(),
            stops.map { ((y(it.first) - top) / (bottom - top)).coerceIn(0f, 1f) }.toFloatArray(), Shader.TileMode.CLAMP,
        )
        line.strokeWidth = 3.5f * dp
        canvas.drawPath(curve.asAndroidPath(), line)
        fill.color = colors.dot.toArgb()
        canvas.drawCircle(x(last.timeMs), y(last.mgdl), 5.5f * dp, fill)
    }

    /**
     * La curva de la notificación desplegada; la cifra va encima, como texto. Siempre es el mismo Bitmap: el
     * sistema se queda con su propia copia al publicarla.
     */
    fun notification(snapshot: GlucoseSnapshot, range: TargetRange, colors: HeroColors): Bitmap? {
        if (snapshot.readings.isEmpty()) return null
        val bitmap = picture ?: Bitmap.createBitmap(WIDTH, HEIGHT, Bitmap.Config.ARGB_8888).also { picture = it }
        val dp = WIDTH / 340f
        bitmap.eraseColor(0)
        val canvas = Canvas(bitmap)
        fill.color = colors.background.toArgb()
        canvas.drawRoundRect(RectF(0f, 0f, WIDTH.toFloat(), HEIGHT.toFloat()), 18 * dp, 18 * dp, fill)
        draw(canvas, RectF(12 * dp, 10 * dp, WIDTH - 10 * dp, HEIGHT - 10 * dp), snapshot.readings, snapshot.unit, range, colors, dp)
        return bitmap
    }

    /** La cifra tan grande como quepa en el icono de la barra de estado. Android le pone el color. */
    fun figure(value: String): Bitmap {
        val size = (24 * context.resources.displayMetrics.density).roundToInt().coerceAtLeast(48)
        val bitmap = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
        text.typeface = display
        text.color = android.graphics.Color.WHITE
        text.textAlign = Paint.Align.LEFT
        text.textSize = size.toFloat()
        val bounds = Rect()
        text.getTextBounds(value, 0, value.length, bounds)
        text.textSize = size * (size - 1f) / maxOf(bounds.width(), bounds.height())
        text.getTextBounds(value, 0, value.length, bounds)
        Canvas(bitmap).drawText(value, size / 2f - bounds.exactCenterX(), size / 2f - bounds.exactCenterY(), text)
        return bitmap
    }

    private companion object {
        const val WIDTH = 800
        const val HEIGHT = 330
    }
}
