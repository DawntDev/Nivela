// SPDX-License-Identifier: GPL-3.0-or-later
package dev.dawnt.nivela

import android.app.Application
import android.graphics.Bitmap
import android.graphics.Canvas
import dev.dawnt.nivela.data.ReportPage
import dev.dawnt.nivela.data.writeReportPdf
import dev.dawnt.nivela.domain.DiaryEvent
import dev.dawnt.nivela.domain.EventKind
import dev.dawnt.nivela.domain.GlucoseReading
import dev.dawnt.nivela.domain.GlucoseUnit
import dev.dawnt.nivela.domain.TargetRange
import dev.dawnt.nivela.domain.between
import dev.dawnt.nivela.domain.computeStats
import dev.dawnt.nivela.domain.coverage
import dev.dawnt.nivela.domain.dayParts
import dev.dawnt.nivela.domain.recentDays
import dev.dawnt.nivela.ui.Report
import dev.dawnt.nivela.ui.reportText
import java.io.ByteArrayOutputStream
import java.io.File
import kotlin.math.PI
import kotlin.math.sin
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

private const val NOW = 1_767_024_000_000L
private const val MIN = 60_000L

@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(application = Application::class, sdk = [35], qualifiers = "es")
class ReportTest {
    private val context = RuntimeEnvironment.getApplication()

    private fun report(dayCount: Int, unit: GlucoseUnit = GlucoseUnit.MgDl): Report {
        val days = recentDays(NOW, dayCount + 1).dropLast(1)
        val from = days.first().fromMs
        val to = days.last().toMs
        val readings = List(((to - from) / (5 * MIN)).toInt()) { i ->
            val x = (i % 288) / 288.0
            GlucoseReading(from + i * 5 * MIN, 138 + 58 * sin(x * 4 * PI) + 34 * sin(i / 61.0) + 8 * sin(i * 1.7))
        }.between(from, to - 1)
        val events = listOf(DiaryEvent("a", from + 60 * MIN, EventKind.Carbs, 45.0, null), DiaryEvent("b", from + 60 * MIN, EventKind.Insulin, 4.0, null))
        return Report(
            if (dayCount == 1) "dom 28 dic" else "últimos $dayCount días", if (dayCount == 1) null else "15 dic – 28 dic", computeStats(readings)!!,
            coverage(readings, from, to), to - from, dayParts(readings), events, unit, TargetRange.Standard, days, readings,
        )
    }

    @Test
    @Config(shadows = [PdfShadow::class])
    fun `el PDF es un documento valido de una pagina`() {
        for (report in listOf(report(1), report(14), report(14, GlucoseUnit.MmolL))) {
            val bytes = ByteArrayOutputStream().also { writeReportPdf(context, report, NOW, it) }.toByteArray()
            val text = String(bytes, Charsets.ISO_8859_1)
            assertTrue(text.take(8), text.startsWith("%PDF-"))
            assertTrue("termina bien", text.trimEnd().endsWith("%%EOF"))
            assertEquals("una página", 1, Regex("/Type\\s*/Page\\b").findAll(text).count())
            assertTrue("A4", text.contains("/MediaBox[0 0 595 842]"))
        }
    }

    @Test
    fun `la pagina se dibuja entera`() {
        for (days in listOf(1, 14)) {
            val bitmap = Bitmap.createBitmap(ReportPage.WIDTH * 2, ReportPage.HEIGHT * 2, Bitmap.Config.ARGB_8888)
            bitmap.eraseColor(-1)
            ReportPage(context, report(days)).draw(Canvas(bitmap).apply { scale(2f, 2f) }, NOW)
            // Cabecera, tarjetas, zonas, curva y pie: ninguna franja queda en blanco
            for ((from, to) in listOf(36 to 60, 134 to 250, 272 to 285, 416 to 618, 652 to 700, 782 to 812)) {
                val painted = (from * 2 until to * 2).any { y -> (80 until 1110 step 3).any { x -> bitmap.getPixel(x, y) != -1 } }
                assertTrue("$from–$to", painted)
            }
            System.getenv("NIVELA_SHOTS")?.let { folder -> File(folder, "report-$days.png").outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 90, it) } }
        }
    }

    @Test
    fun `el resumen lleva las cifras nuevas y el tiempo de cada zona`() {
        val text = context.reportText(report(1))
        for (part in listOf("Mediana: ", "Desviación estándar (SD): ", "Rango intercuartil (IQR): ")) assertTrue("$part\n$text", text.contains(part))
        assertTrue(text, Regex("En rango: \\d+ % \\(\\d+ h( \\d+ min)?\\)").containsMatchIn(text))
    }
}
