// SPDX-License-Identifier: GPL-3.0-or-later
package dev.dawnt.nivela.watch

import android.content.ComponentName
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Typeface
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toArgb
import androidx.core.content.ContextCompat
import androidx.core.content.edit
import androidx.core.content.res.ResourcesCompat
import androidx.core.graphics.createBitmap
import androidx.wear.watchface.complications.datasource.ComplicationDataSourceUpdateRequester
import java.util.Calendar
import java.util.TimeZone
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.sin

/** Una marca del aro: dónde va, en radianes desde las 12, y de qué zona es. */
data class Mark(val angle: Double, val zone: Zone)

private fun angleAt(ms: Long, zone: TimeZone): Double {
    val c = Calendar.getInstance(zone).apply { timeInMillis = ms }
    return ((c.get(Calendar.HOUR_OF_DAY) % 12) * 60 + c.get(Calendar.MINUTE)) / 720.0 * 2 * PI
}

/** Cada lectura en la hora del reloj a la que llegó. Se deja un hueco delante de la última: si no, el aro no tendría principio. */
fun marksOf(reading: Reading, zone: TimeZone = TimeZone.getDefault()): List<Mark> =
    reading.curve.filter { it.minute >= -690 }.map { Mark(angleAt(reading.atMs + it.minute * 60_000L, zone), reading.zoneOf(it.mgdl.toDouble())) }

/** El aro de 12 horas, la cifra, la flecha y el estado. La hora y la fecha las pone la esfera (app/face), que no lleva código. */
class Ring(private val context: Context) {
    private val number = font(R.font.nivela_gabarito_700)
    private val label = font(R.font.nivela_figtree_600)

    private fun font(id: Int) = ResourcesCompat.getFont(context, id) ?: Typeface.DEFAULT_BOLD

    /**
     * @param reading null si no hay ninguna o es antigua: el aro se queda, sin cifra
     * @param dim para la pantalla siempre encendida: pocos puntos y apagados, para gastar menos y no marcar la pantalla
     */
    fun draw(reading: Reading?, stale: Boolean, dim: Boolean): Bitmap {
        val bitmap = createBitmap(SIZE, SIZE)
        val canvas = Canvas(bitmap)
        val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply { strokeCap = Paint.Cap.ROUND }
        if (reading != null) {
            paint.strokeWidth = if (dim) 4f else 5f
            for ((angle, zone) in marksOf(reading)) {
                val (from, to) = REACH.getValue(zone)
                paint.color = Palette.zone(zone).copy(alpha = if (dim) 0.7f else 1f).toArgb()
                if (dim) canvas.drawPoint(x(angle, from + 4), y(angle, from + 4), paint)
                else canvas.drawLine(x(angle, from), y(angle, from), x(angle, to), y(angle, to), paint)
            }
            val now = angleAt(reading.atMs, TimeZone.getDefault()) + 12 / 720.0 * 2 * PI // Un poco por delante: no tapa la última marca
            paint.color = (if (dim || stale) Palette.muted else Palette.ink).toArgb()
            canvas.drawCircle(x(now, 214f), y(now, 214f), 8f, paint)
        }
        val fresh = reading?.takeUnless { stale }
        val ink = if (dim || fresh == null) Palette.muted else Palette.hero(fresh.zone).first
        val value = fresh?.let { formatGlucose(it.mgdl, it.unit) } ?: "--"
        paint.typeface = number
        paint.textSize = 84f
        paint.letterSpacing = if (fresh == null) 0.06f else -0.045f // Los dos guiones, separados
        paint.fontFeatureSettings = "tnum"
        paint.color = ink.toArgb()
        val arrow = fresh != null && fresh.trend != Trend.None
        val width = paint.measureText(value)
        var left = (SIZE - width - if (arrow) 62 else 0) / 2
        if (arrow) {
            arrow(canvas, fresh.trend, ink, left)
            left += 62
        }
        canvas.drawText(value, left, 288 + paint.capHeight(), paint)
        paint.typeface = label
        paint.textSize = 26f
        paint.letterSpacing = 0f
        paint.textAlign = Paint.Align.CENTER
        paint.color = (if (dim || fresh == null) Palette.muted else Palette.zone(fresh.zone)).toArgb()
        canvas.drawText(context.getString(fresh?.zone?.label ?: R.string.no_data_short), SIZE / 2f, 347 + paint.capHeight(), paint)
        return bitmap
    }

    private fun arrow(canvas: Canvas, trend: Trend, color: Color, left: Float) {
        val icon = ContextCompat.getDrawable(context, R.drawable.nivela_ic_arrow)?.mutate() ?: return
        icon.setTint(color.toArgb())
        icon.setBounds(-25, -25, 25, 25)
        canvas.save()
        canvas.translate(left + 25, 288f)
        canvas.rotate(trend.angle)
        icon.draw(canvas)
        canvas.restore()
    }

    /** Media altura de las cifras, para centrarlas de verdad. */
    private fun Paint.capHeight(): Float = android.graphics.Rect().also { getTextBounds("0", 0, 1, it) }.height() / 2f

    private fun x(angle: Double, r: Number) = (SIZE / 2 + r.toFloat() * sin(angle)).toFloat()
    private fun y(angle: Double, r: Number) = (SIZE / 2 - r.toFloat() * cos(angle)).toFloat()

    companion object {
        const val SIZE = 480

        /** Además del color, lo alto sale hacia fuera y lo bajo hacia dentro: se distingue sin ver los colores. */
        private val REACH = mapOf(
            Zone.VeryLow to (186f to 219f), Zone.Low to (197f to 219f), Zone.InRange to (209f to 219f),
            Zone.High to (209f to 227f), Zone.VeryHigh to (209f to 234f),
        )
    }
}

/** Cuándo avisar a la esfera. Wear OS pide no hacerlo más de una vez cada 5 minutos de media. */
object FaceUpdates {
    private const val EVERY_MS = 5 * 60_000L

    /** Un cambio que se nota no espera: otra zona, o 10 mg/dL. */
    fun worth(new: Reading, shownAt: Long, shownMgdl: Double): Boolean =
        new.atMs - shownAt >= EVERY_MS || new.atMs < shownAt || new.zone != new.zoneOf(shownMgdl) || abs(new.mgdl - shownMgdl) >= 10

    fun onReading(context: Context, new: Reading) {
        val prefs = context.getSharedPreferences("face", Context.MODE_PRIVATE)
        if (!worth(new, prefs.getLong("at", 0), prefs.getFloat("mgdl", 0f).toDouble())) return
        prefs.edit { putLong("at", new.atMs).putFloat("mgdl", new.mgdl.toFloat()) }
        for (source in listOf(RingSource::class.java, NumberSource::class.java))
            ComplicationDataSourceUpdateRequester.create(context, ComponentName(context, source)).requestUpdateAll()
    }
}
