// SPDX-License-Identifier: GPL-3.0-or-later
package dev.dawnt.nivela.data

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.graphics.Typeface
import android.graphics.pdf.PdfDocument
import android.net.Uri
import android.text.TextPaint
import android.text.TextUtils
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path as CurvePath
import androidx.compose.ui.graphics.asAndroidPath
import androidx.compose.ui.graphics.toArgb
import androidx.core.content.ContextCompat
import androidx.core.content.FileProvider
import dev.dawnt.nivela.domain.AgpPoint
import dev.dawnt.nivela.domain.DiaryEvent
import dev.dawnt.nivela.domain.EventKind
import dev.dawnt.nivela.domain.GlucoseReading
import dev.dawnt.nivela.domain.GlucoseUnit
import dev.dawnt.nivela.domain.GlucoseZone
import dev.dawnt.nivela.domain.Standard
import dev.dawnt.nivela.domain.agpRuns
import dev.dawnt.nivela.domain.chartRange
import dev.dawnt.nivela.domain.chartRuns
import dev.dawnt.nivela.domain.computeAgp
import dev.dawnt.nivela.domain.formatGlucose
import dev.dawnt.nivela.domain.zoneMinutes
import dev.dawnt.nivela.domain.zoneShares
import dev.dawnt.nivela.ui.MetricText
import dev.dawnt.nivela.ui.Report
import dev.dawnt.nivela.ui.addBand
import dev.dawnt.nivela.ui.addSmooth
import dev.dawnt.nivela.ui.clinicalMetrics
import dev.dawnt.nivela.ui.colorsFor
import dev.dawnt.nivela.ui.durationText
import dev.dawnt.nivela.ui.eventTotals
import dev.dawnt.nivela.ui.label
import dev.dawnt.nivela.ui.sentence
import dev.dawnt.nivela.ui.typeface
import java.io.File
import java.io.OutputStream
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import kotlin.math.roundToInt
import tk.glucodata.R

/** Proveedor propio: solo presta los reportes que se preparan para compartir. */
class ReportProvider : FileProvider()

/** Guarda el reporte en la caché, sin permisos de almacenamiento, y devuelve con qué compartirlo. */
fun writeReport(context: Context, name: String, write: (OutputStream) -> Unit): Uri {
    val folder = File(context.cacheDir, "nivela-reports").apply { mkdirs() }
    // Los de otros días ya se enviaron; el de hace un momento puede estar leyéndose todavía
    val yesterday = System.currentTimeMillis() - 24 * 3_600_000L
    folder.listFiles()?.filter { it.lastModified() < yesterday }?.forEach(File::delete)
    val file = File(folder, name).apply { outputStream().buffered().use(write) }
    return FileProvider.getUriForFile(context, "${context.packageName}.nivela.reports", file)
}

/**
 * Lecturas y registros en orden, en hora local. Empieza con la marca de UTF-8 para que Excel no estropee
 * los acentos.
 *
 * @param header fecha, hora, tipo, valor, unidad y nota, en el idioma del teléfono
 * @param kinds nombre de cada tipo de fila; con null, el de una lectura del sensor
 */
fun reportCsv(
    readings: List<GlucoseReading>,
    events: List<DiaryEvent>,
    unit: GlucoseUnit,
    header: List<String>,
    kinds: (EventKind?) -> String,
    unitOf: (EventKind) -> String,
    zone: TimeZone = TimeZone.getDefault(),
): String {
    val stamp = SimpleDateFormat("yyyy-MM-dd,HH:mm:ss", Locale.US).apply { timeZone = zone }
    val glucose = kinds(null)
    val rows = readings.map { it.timeMs to listOf(glucose, formatGlucose(it.mgdl, unit), unit.label, "") } +
        events.map { event ->
            val amount = event.amount?.let { if (event.kind == EventKind.Fingerstick) formatGlucose(it, unit) else it.toString().removeSuffix(".0") }
            event.timeMs to listOf(kinds(event.kind), amount.orEmpty(), unitOf(event.kind), event.name.orEmpty())
        }
    return buildString {
        append('\uFEFF').append(header.joinToString(",", transform = ::csvCell)).append("\r\n")
        for ((time, cells) in rows.sortedBy { it.first }) {
            append(stamp.format(Date(time))).append(',').append(cells.joinToString(",", transform = ::csvCell)).append("\r\n")
        }
    }
}

/** Una nota que empiece por = + - @ sería una fórmula en la hoja de cálculo; con un apóstrofo queda en texto. */
private fun csvCell(text: String): String {
    val safe = if (text.isNotEmpty() && text[0] in "=+-@\t\r") "'$text" else text
    return if (safe.any { it in ",\"\r\n" }) "\"${safe.replace("\"", "\"\"")}\"" else safe
}

/**
 * El reporte en una hoja A4: cifras, tiempo en cada zona, curva y franjas. Siempre en claro, porque se
 * imprime. Usa PdfDocument de Android, sin bibliotecas; las letras y las curvas quedan como vectores.
 */
fun writeReportPdf(context: Context, report: Report, createdMs: Long, out: OutputStream) {
    val document = PdfDocument()
    try {
        val page = document.startPage(PdfDocument.PageInfo.Builder(ReportPage.WIDTH, ReportPage.HEIGHT, 1).create())
        ReportPage(context, report).draw(page.canvas, createdMs)
        document.finishPage(page)
        document.writeTo(out)
    } finally {
        document.close()
    }
}

/** Una página. Las medidas son puntos de PDF: 72 por pulgada. */
internal class ReportPage(private val context: Context, private val report: Report) {
    private val colors = colorsFor(false)
    private val stats = report.stats
    private val unit = report.unit
    private val display = context.typeface(R.font.nivela_gabarito_600)
    private val body = context.typeface(R.font.nivela_figtree_400)
    private val strong = context.typeface(R.font.nivela_figtree_600)
    private val ink = TextPaint(Paint.ANTI_ALIAS_FLAG)
    private val fill = Paint(Paint.ANTI_ALIAS_FLAG)
    private val line = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
    }

    // Sin argumentos no se formatea: hay textos con un % suelto
    private fun text(id: Int, vararg args: Any) = if (args.isEmpty()) context.getString(id) else context.getString(id, *args)
    private fun fmt(mgdl: Double) = formatGlucose(mgdl, unit)
    private fun percent(value: Any) = text(R.string.nivela_percent, "$value")

    /** Escribe en una sola línea; si no cabe en [width], la corta con puntos suspensivos. */
    private fun Canvas.write(
        text: String, x: Float, y: Float, size: Float, face: Typeface = body, color: Color = colors.ink, align: Paint.Align = Paint.Align.LEFT, width: Float = RIGHT - LEFT,
    ) {
        ink.typeface = face
        ink.textSize = size
        ink.color = color.toArgb()
        ink.textAlign = align
        drawText(TextUtils.ellipsize(text, ink, width, TextUtils.TruncateAt.END).toString(), x, y, ink)
    }

    /** Un poco más pequeña si hace falta para que quepa entera. */
    private fun fitting(text: String, size: Float, width: Float): Float {
        ink.typeface = strong
        ink.textSize = size
        return (size * width / ink.measureText(text)).coerceIn(size * 0.8f, size)
    }

    fun draw(canvas: Canvas, createdMs: Long) = with(canvas) {
        header(createdMs)
        metrics(top = 134f)
        zones(top = 272f)
        val many = report.days.size > 1
        write(text(if (many) R.string.nivela_report_profile else R.string.nivela_report_curve), LEFT, 404f, 12f, display)
        if (many) legend(404f)
        plot(many, RectF(LEFT + 26, 416f, RIGHT, 618f))
        parts(top = 652f)
        events(top = 726f)
        footer()
    }

    private fun Canvas.header(createdMs: Long) {
        ContextCompat.getDrawable(context, R.drawable.nivela_logo)?.mutate()?.apply {
            setTint(colors.accent.toArgb())
            setBounds(LEFT.toInt(), 36, LEFT.toInt() + 97, 60)
            draw(this@header)
        }
        val created = SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.US).format(Date(createdMs))
        write(text(R.string.nivela_report_created, created), RIGHT, 53f, 9f, color = colors.muted, align = Paint.Align.RIGHT, width = 300f)
        fill.color = colors.border.toArgb()
        drawRect(LEFT, 70f, RIGHT, 71f, fill)
        write(report.title.sentence(), LEFT, 97f, 20f, display)
        val target = "${text(R.string.nivela_target)}: ${fmt(report.range.low.toDouble())}–${fmt(report.range.high.toDouble())} ${unit.label}"
        val covered = "${text(R.string.nivela_time_with_sensor)}: ${percent((report.coverage * 100).roundToInt())}"
        write(listOfNotNull(report.period, target, covered).joinToString("   "), LEFT, 116f, 9.5f, color = colors.muted)
    }

    private fun Canvas.metrics(top: Float) {
        val gap = 8f
        val width = (RIGHT - LEFT - 3 * gap) / 4
        val whole = zoneShares(stats)[GlucoseZone.InRange.ordinal].whole
        val inRange = MetricText(text(R.string.nivela_time_in_range), percent(whole), whole.toDouble(), text(R.string.nivela_tir_note))
        (listOf(inRange) + context.clinicalMetrics(stats, unit, report.range)).forEachIndexed { i, metric ->
            val x = LEFT + i % 4 * (width + gap)
            val y = top + i / 4 * 62f
            fill.color = colors.canvas.toArgb()
            drawRoundRect(RectF(x, y, x + width, y + 54), 9f, 9f, fill)
            write(metric.name, x + 10, y + 15, 8.5f, color = colors.muted, width = width - 20)
            write(metric.value, x + 10, y + 33, 16f, display, width = width - 20)
            val note = listOfNotNull(metric.note, metric.goal?.replaceFirstChar(Char::lowercase)).joinToString(", ")
            write(note, x + 10, y + 46, fitting(note, 8f, width - 20), strong, width = width - 20)
        }
    }

    private fun Canvas.zones(top: Float) {
        val shares = zoneShares(stats)
        save()
        clipPath(Path().apply { addRoundRect(RectF(LEFT, top, RIGHT, top + 13), 6.5f, 6.5f, Path.Direction.CW) })
        for (share in shares) {
            fill.color = colors.zones[share.zone].toArgb()
            if (share.end > share.start) drawRect(LEFT + share.start * (RIGHT - LEFT), top, LEFT + share.end * (RIGHT - LEFT) - if (share.end < 0.999f) 1.5f else 0f, top + 13, fill)
        }
        restore()
        val low = fmt(report.range.low.toDouble())
        val high = fmt(report.range.high.toDouble())
        val limits = listOf("<${fmt(Standard.VERY_LOW)}", "${fmt(Standard.VERY_LOW)}–$low", "$low–$high", "$high–${fmt(Standard.VERY_HIGH)}", ">${fmt(Standard.VERY_HIGH)}")
        val minutes = zoneMinutes(stats, report.coveredMs)
        shares.asReversed().forEachIndexed { row, share ->
            val y = top + 32 + row * 15.5f
            val i = share.zone.ordinal
            fill.color = colors.zones[share.zone].toArgb()
            drawCircle(LEFT + 4, y - 3.2f, 4f, fill)
            write(text(share.zone.label), LEFT + 14, y, 10f, strong)
            write("${limits[i]} ${unit.label}", LEFT + 130, y, 10f, color = colors.muted)
            write(context.durationText(minutes[i]), RIGHT - 60, y, 10f, align = Paint.Align.RIGHT)
            write(percent(share.whole), RIGHT, y, 10f, strong, align = Paint.Align.RIGHT)
        }
    }

    private fun Canvas.legend(y: Float) {
        var x = RIGHT
        for ((name, alpha) in listOf(R.string.nivela_agp_most to 0.16f, R.string.nivela_agp_half to 0.46f, R.string.nivela_agp_median to 1f)) {
            write(text(name), x, y, 8.5f, color = colors.muted, align = Paint.Align.RIGHT)
            x -= ink.measureText(text(name)) + 5
            fill.color = colors.accent.copy(alpha = alpha).toArgb()
            drawRect(x - 12, y - 3.5f - (if (alpha == 1f) 1 else 4), x, y - 3.5f + (if (alpha == 1f) 1 else 4), fill)
            x -= 24
        }
    }

    /** Un día es su curva; varios, el perfil de 24 h con todos superpuestos. */
    private fun Canvas.plot(many: Boolean, box: RectF) {
        val profile = if (many) computeAgp(report.readings) else emptyList()
        val scale = if (many) {
            val limits = chartRange(emptyList(), report.range)
            minOf(limits.start, profile.minOf { it.p10 } - 8)..maxOf(limits.endInclusive, profile.maxOf { it.p90 } + 12)
        } else chartRange(report.readings, report.range)
        val day = report.days.first()
        fun y(mgdl: Double) = box.top + (1 - (mgdl - scale.start) / (scale.endInclusive - scale.start)).toFloat() * box.height()
        fun x(part: Double) = box.left + part.toFloat() * box.width()
        val low = report.range.low.toDouble()
        val high = report.range.high.toDouble()

        fill.color = colors.zones.inRange.copy(alpha = 0.10f).toArgb()
        drawRect(box.left, y(high), box.right, y(low), fill)
        val marks = listOf(low, high) + listOf(250.0, 350.0).filter { it < scale.endInclusive && y(high) - y(it) > 14 }
        for (mark in marks) {
            val limit = mark == low || mark == high
            line.shader = null
            line.strokeWidth = if (limit) 0.9f else 0.5f
            line.color = (if (limit) colors.zones.inRange else colors.border).toArgb()
            drawLine(box.left, y(mark), box.right, y(mark), line)
            write(fmt(mark), box.left - 6, y(mark) + 3, 8.5f, if (limit) strong else body, if (limit) colors.ink else colors.muted, Paint.Align.RIGHT)
        }
        for (hour in 0..24 step 3) {
            val at = if (many) hour / 24.0 else hour * 3_600_000.0 / (day.toMs - day.fromMs)
            if (at > 1.0) continue
            val align = if (hour == 0) Paint.Align.LEFT else if (hour == 24) Paint.Align.RIGHT else Paint.Align.CENTER
            write(String.format(Locale.US, "%02d h", hour), x(at), box.bottom + 13, 8.5f, color = colors.muted, align = align)
        }

        if (many) {
            val outer = CurvePath()
            val inner = CurvePath()
            val median = CurvePath()
            for (run in agpRuns(profile)) {
                val xs = FloatArray(run.size) { x(run[it].hour / 24.0) }
                fun ys(value: (AgpPoint) -> Double) = FloatArray(run.size) { y(value(run[it])) }
                outer.addBand(xs, ys(AgpPoint::p90), ys(AgpPoint::p10))
                inner.addBand(xs, ys(AgpPoint::p75), ys(AgpPoint::p25))
                median.addSmooth(xs, ys(AgpPoint::p50))
            }
            fill.color = colors.accent.copy(alpha = 0.16f).toArgb()
            drawPath(outer.asAndroidPath(), fill)
            fill.color = colors.accent.copy(alpha = 0.36f).toArgb()
            drawPath(inner.asAndroidPath(), fill)
            line.color = colors.accent.toArgb()
            line.strokeWidth = 2.2f
            drawPath(median.asAndroidPath(), line)
            return
        }
        val curve = CurvePath()
        val length = (day.toMs - day.fromMs).toDouble()
        for (run in chartRuns(report.readings, day.toMs - day.fromMs, box.width())) {
            curve.addSmooth(FloatArray(run.size) { x((run[it].timeMs - day.fromMs) / length) }, FloatArray(run.size) { y(run[it].mgdl) })
        }
        // Un trazo por zona, recortado a su altura: en papel, un degradado de cortes secos no siempre sale igual
        line.strokeWidth = 2.2f
        val edges = listOf(box.top - 4 to colors.zones.veryHigh, y(Standard.VERY_HIGH) to colors.zones.high, y(high) to colors.zones.inRange, y(low) to colors.zones.low, y(Standard.VERY_LOW) to colors.zones.veryLow)
        edges.forEachIndexed { i, (from, color) ->
            val to = edges.getOrNull(i + 1)?.first ?: (box.bottom + 4)
            if (to <= from) return@forEachIndexed
            save()
            clipRect(box.left - 2, maxOf(from, box.top - 4), box.right + 2, to)
            line.color = color.toArgb()
            drawPath(curve.asAndroidPath(), line)
            restore()
        }
    }

    private fun Canvas.parts(top: Float) {
        write(text(R.string.nivela_pattern), LEFT, top, 12f, display)
        val width = (RIGHT - LEFT) / report.parts.size
        report.parts.forEachIndexed { i, (part, some) ->
            val x = LEFT + i * width
            write("${text(part.label)}, ${part.hours} h", x, top + 17, 9f, color = colors.muted, width = width - 8)
            write(some?.let { "${fmt(it.averageMgdl)} ${unit.label}" } ?: text(R.string.nivela_no_data), x, top + 33, 13f, display, width = width - 8)
            if (some != null) write(text(R.string.nivela_percent_in_range, zoneShares(some)[GlucoseZone.InRange.ordinal].whole), x, top + 46, 9f, width = width - 8)
        }
    }

    private fun Canvas.events(top: Float) {
        val totals = context.eventTotals(report.events, unit)
        if (totals.isEmpty()) return
        write(text(R.string.nivela_report_events), LEFT, top, 12f, display)
        write(totals.joinToString("   ") { (name, total) -> "$name: $total" }, LEFT, top + 16, 9.5f)
    }

    private fun Canvas.footer() {
        fill.color = colors.border.toArgb()
        drawRect(LEFT, 782f, RIGHT, 783f, fill)
        write(text(R.string.nivela_report_note), LEFT, 799f, 9f, color = colors.muted)
        write(text(R.string.nivela_report_method), LEFT, 812f, 8f, color = colors.muted)
    }

    companion object {
        const val WIDTH = 595
        const val HEIGHT = 842
        private const val LEFT = 40f
        private const val RIGHT = WIDTH - 40f
    }
}
