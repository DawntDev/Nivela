// SPDX-License-Identifier: GPL-3.0-or-later
package dev.dawnt.nivela

import dev.dawnt.nivela.data.ReportPeriod
import dev.dawnt.nivela.data.reportInput
import dev.dawnt.nivela.domain.Day
import dev.dawnt.nivela.domain.DiaryEvent
import dev.dawnt.nivela.domain.EventKind
import dev.dawnt.nivela.domain.GlucoseReading
import dev.dawnt.nivela.domain.GlucoseUnit
import dev.dawnt.nivela.domain.TargetRange
import dev.dawnt.nivela.domain.daysFrom
import dev.dawnt.nivela.domain.fillHoles
import dev.dawnt.nivela.domain.holes
import dev.dawnt.nivela.domain.missingDays
import java.io.File
import java.util.TimeZone
import kotlin.math.PI
import kotlin.math.sin
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import uniffi.nivela_core.ReportProblem
import uniffi.nivela_core.reportPdf
import uniffi.nivela_core.reportText

private const val NOW = 1_767_024_000_000L
private const val MIN = 60_000L
private const val DAY = 24 * 60 * MIN

/** El reporte lo arma nivela-core, el mismo motor de la web: aquí se prueba lo que la app le da y lo que recibe. */
class ReportTest {
    private val before = TimeZone.getDefault()

    // Con cambio de hora dentro del periodo largo
    @Before fun zone() = TimeZone.setDefault(TimeZone.getTimeZone("America/New_York"))
    @After fun restore() = TimeZone.setDefault(before)

    private fun period(days: Int): ReportPeriod = daysFrom(NOW - days * DAY, NOW - DAY + 1).let { ReportPeriod(it.first(), it.last()) }

    private fun readings(period: ReportPeriod) = List(((period.toMs - period.comparesFromMs()) / (5 * MIN)).toInt()) { i ->
        val x = (i % 288) / 288.0
        GlucoseReading(period.comparesFromMs() + i * 5 * MIN, 138 + 58 * sin(x * 4 * PI) + 34 * sin(i / 61.0) + 8 * sin(i * 1.7))
    }

    private fun input(days: Int, unit: GlucoseUnit = GlucoseUnit.MgDl, full: Boolean = true, spanish: Boolean = true) = period(days).let { period ->
        val events = listOf(DiaryEvent("a", period.fromMs + 60 * MIN, EventKind.Carbs, 45.0, null), DiaryEvent("b", period.fromMs + 60 * MIN, EventKind.Insulin, 4.0, null))
        reportInput(period, readings(period), events, unit, TargetRange.Standard, full, spanish, NOW)
    }

    @Test
    fun `el PDF tiene las paginas que tocan`() {
        for ((given, pages) in listOf(input(1) to 1, input(14) to 3, input(14, full = false) to 1, input(14, GlucoseUnit.MmolL, spanish = false) to 3, input(90) to 9)) {
            val bytes = reportPdf(given)
            val text = String(bytes, Charsets.ISO_8859_1)
            assertTrue(text.take(8), text.startsWith("%PDF-"))
            assertTrue("termina bien", text.trimEnd().endsWith("%%EOF"))
            assertEquals("${given.from} a ${given.to}", pages, Regex("/Type\\s*/Page\\b").findAll(text).count())
            System.getenv("NIVELA_SHOTS")?.let { File(it, "report-${given.from}-$pages-${given.spanish}.pdf").writeBytes(bytes) }
        }
    }

    @Test
    fun `el texto lleva las cifras, las franjas y los registros, en los dos idiomas`() {
        val text = reportText(input(14))
        for (part in listOf("En rango: ", "Mediana: ", "GMI: ", "Madrugada (00–06 h): ", "Carbohidratos: 1 (45 g)", "Insulina: 1 (4 U)")) assertTrue("$part\n$text", text.contains(part))
        assertTrue(reportText(input(14, spanish = false)).contains("In range: "))
    }

    @Test
    fun `cada lectura cae en su dia aunque cambie la hora`() {
        // El 2 de noviembre de 2025 duró 25 horas en Nueva York: 300 lecturas de 5 minutos
        val day = daysFrom(1_762_056_000_000, 1_762_056_000_001).single()
        assertEquals(25 * 60 * MIN, day.toMs - day.fromMs)
        val period = ReportPeriod(day, day)
        assertEquals("2025-11-02", period.fromDate)
        val all = List(300) { GlucoseReading(day.fromMs + it * 5 * MIN, 120.0) } + GlucoseReading(day.toMs, 300.0)
        val text = reportText(reportInput(period, all, emptyList(), GlucoseUnit.MgDl, TargetRange.Standard, false, true, NOW))
        assertTrue(text, text.contains("En rango: 100 %") && text.contains("Tiempo con sensor: 100 %"))
    }

    @Test
    fun `un periodo sabe desde cuando compara, como se llama y hasta donde llega`() {
        val two = period(14)
        assertEquals(14, two.days)
        assertEquals("nivela-${two.fromDate}_${two.toDate}", two.fileName)
        assertEquals("nivela-${period(1).fromDate}", period(1).fileName)
        assertEquals(daysFrom(two.fromMs - 14 * DAY + 12 * 60 * MIN, two.fromMs).first().fromMs, two.comparesFromMs())
        // 200 días con un cambio de hora en medio: se queda en 90 desde el que se tocó primero
        val long = period(200)
        assertEquals(listOf(90, 90), listOf(long.capped(long.first), long.capped(long.last)).map { it.days })
        assertEquals(long.first, long.capped(long.first).first)
        assertEquals(long.last, long.capped(long.last).last)
    }

    @Test
    fun `sin lecturas en esas fechas lo dice`() {
        val period = period(7)
        val outside = listOf(GlucoseReading(period.fromMs - DAY, 120.0))
        val failure = runCatching { reportPdf(reportInput(period, outside, emptyList(), GlucoseUnit.MgDl, TargetRange.Standard, true, true, NOW)) }.exceptionOrNull()
        assertTrue("$failure", failure is ReportProblem.Empty)
    }

    @Test
    fun `solo faltan los dias con huecos de mas de una hora`() {
        val days = daysFrom(NOW - 9 * DAY, NOW)
        val (from, to) = days.first().fromMs to days.last().toMs
        fun every5(day: Day) = (day.fromMs until day.toMs step 5 * MIN).map { GlucoseReading(it, 100.0) }
        // Faltan enteros el 2.º, el 3.º y el último; el 6.º tiene un hueco de 2 h y el 8.º uno de 40 min
        val some = days.flatMapIndexed { i, day ->
            when (i) {
                1, 2, days.lastIndex -> emptyList()
                5 -> every5(day).filter { it.timeMs - day.fromMs !in 3 * 60 * MIN..5 * 60 * MIN }
                7 -> every5(day).filter { it.timeMs - day.fromMs !in 3 * 60 * MIN..3 * 60 * MIN + 35 * MIN }
                else -> every5(day)
            }
        }
        val holes = holes(some, from, to)
        assertEquals(3, holes.size)
        assertEquals(listOf(Day(days[1].fromMs, days[2].toMs), days[5], days.last()), missingDays(holes, from, to))
        assertEquals(listOf(days[1], days[2], days[5], days.last()), missingDays(holes, from, to, most = 1))
        assertTrue(holes(days.flatMap(::every5), from, to).isEmpty())
        // Del servidor solo entra lo que cae en los huecos: lo demás ya está, quizá con otro sensor
        val server = days.flatMap(::every5).map { it.copy(timeMs = it.timeMs + 2 * MIN, mgdl = 200.0) }
        val filled = fillHoles(some, server, holes)
        assertEquals(some.size, filled.count { it.mgdl == 100.0 })
        assertTrue(filled.filter { it.mgdl == 200.0 }.all { r -> holes.any { r.timeMs in it } })
        assertTrue(holes(filled, from, to).isEmpty())
    }
}
