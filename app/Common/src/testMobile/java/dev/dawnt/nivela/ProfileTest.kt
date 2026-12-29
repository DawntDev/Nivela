// SPDX-License-Identifier: GPL-3.0-or-later
package dev.dawnt.nivela

import dev.dawnt.nivela.domain.DayPart
import dev.dawnt.nivela.domain.GlucoseReading
import dev.dawnt.nivela.domain.GlucoseZone
import dev.dawnt.nivela.domain.agpRuns
import dev.dawnt.nivela.domain.between
import dev.dawnt.nivela.domain.computeAgp
import dev.dawnt.nivela.domain.dayParts
import dev.dawnt.nivela.domain.hourOfDay
import dev.dawnt.nivela.domain.joinedCoverage
import dev.dawnt.nivela.domain.recentDays
import dev.dawnt.nivela.domain.toggleDay
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Calendar
import java.util.TimeZone

private const val MIN = 60_000L
private const val HOUR = 60 * MIN

/** Franjas, perfil AGP y selección de varios días. */
class ProfileTest {
    private val mexico = TimeZone.getTimeZone("America/Mexico_City")
    private val madrid = TimeZone.getTimeZone("Europe/Madrid")

    private fun at(zone: TimeZone, day: Int, hour: Int, minute: Int = 0, month: Int = Calendar.DECEMBER) =
        Calendar.getInstance(zone).apply { clear(); set(2025, month, day, hour, minute) }.timeInMillis

    @Test
    fun `cada lectura cae en la franja de su reloj local`() {
        val readings = listOf(
            GlucoseReading(at(mexico, 28, 0), 100.0), GlucoseReading(at(mexico, 28, 5, 59), 120.0),
            GlucoseReading(at(mexico, 28, 6), 200.0), GlucoseReading(at(mexico, 28, 17, 59), 60.0),
        )
        val parts = dayParts(readings, zone = mexico)
        assertEquals(DayPart.entries, parts.map { it.part })
        assertEquals(listOf(110.0, 200.0, 60.0), parts.take(3).map { it.stats!!.averageMgdl })
        assertNull("la noche aún no llega", parts[3].stats)
        assertEquals(100.0, parts[2].stats!!.zonePercent[GlucoseZone.Low.ordinal], 0.0)
        assertEquals("en otra zona horaria son otras franjas", 2, dayParts(readings, zone = madrid)[2].stats!!.count)
    }

    @Test
    fun `las franjas juntan la misma hora de dias distintos`() {
        val readings = (1..3).map { GlucoseReading(at(mexico, it, 7), 100.0 * it) }
        assertEquals(200.0, dayParts(readings, zone = mexico)[DayPart.Morning.ordinal].stats!!.averageMgdl, 0.0)
        assertTrue(dayParts(emptyList()).all { it.stats == null })
    }

    @Test
    fun `el cambio de horario no mueve las horas`() {
        // El 30 de marzo de 2025, en Madrid, de la 1:59 se pasa a las 3:00
        val before = at(madrid, 30, 1, 30, Calendar.MARCH)
        assertEquals(1, hourOfDay(before, madrid))
        assertEquals(3, hourOfDay(before + HOUR, madrid))
        assertEquals("también antes de 1970", 23, hourOfDay(-1, TimeZone.getTimeZone("UTC")))
    }

    @Test
    fun `el AGP de varios dias da los percentiles de cada hora`() {
        // Once días; a las 8 la glucosa vale 100, 110… 200, y a las 20 siempre 90
        val readings = (0..10).flatMap { listOf(GlucoseReading(at(mexico, it + 1, 8, 15), 100.0 + 10 * it), GlucoseReading(at(mexico, it + 1, 20), 90.0)) }
        val (morning, evening) = computeAgp(readings.shuffled(), mexico)
        assertEquals(8.5f, morning.hour)
        assertEquals(listOf(110.0, 125.0, 150.0, 175.0, 190.0), with(morning) { listOf(p10, p25, p50, p75, p90) })
        assertEquals(20.5f, evening.hour)
        assertEquals(listOf(90.0, 90.0, 90.0), with(evening) { listOf(p10, p50, p90) })
    }

    @Test
    fun `los percentiles se interpolan como en el servidor`() {
        val point = computeAgp(listOf(100.0, 200.0).map { GlucoseReading(at(mexico, 1, 8), it) }, mexico).single()
        assertEquals(listOf(110.0, 125.0, 150.0, 175.0, 190.0), with(point) { listOf(p10, p25, p50, p75, p90) })
        assertTrue(computeAgp(emptyList()).isEmpty())
    }

    @Test
    fun `el perfil se corta donde no hay datos y une la medianoche`() {
        fun day(hours: Iterable<Int>) = computeAgp(hours.map { GlucoseReading(at(mexico, 1, it), 100.0 + it) }, mexico)
        val whole = agpRuns(day(0..23)).single()
        assertEquals(0f, whole.first().hour)
        assertEquals(24f, whole.last().hour)
        assertEquals(111.5, whole.first().p50, 0.0)
        assertEquals(whole.first().p50, whole.last().p50, 0.0)
        val cut = agpRuns(day(listOf(3, 4, 10)))
        assertEquals(listOf(3f to 5f, 10f to 11f), cut.map { it.first().hour to it.last().hour })
        assertTrue(agpRuns(emptyList()).isEmpty())
    }

    @Test
    fun `juntar dias marca y desmarca sin quedarse nunca vacio`() {
        assertEquals(listOf(0, 3), toggleDay(listOf(0), 3))
        assertEquals(listOf(0, 2, 3), toggleDay(listOf(0, 3), 2))
        assertEquals(listOf(3), toggleDay(listOf(0, 3), 0))
        assertEquals(listOf(3), toggleDay(listOf(3), 3))
    }

    @Test
    fun `la cobertura de varios dias pesa cada dia y de hoy solo lo que ya paso`() {
        val now = at(mexico, 28, 12)
        val days = recentDays(now, 2, mexico)
        // Ayer sin sensor; hoy, medio día completo: 12 de 36 horas
        val today = List(145) { GlucoseReading(days[1].fromMs + it * 5 * MIN, 110.0) }
        val byDay = days.map { today.between(it.fromMs, it.toMs - 1) }
        assertEquals(1.0 / 3, joinedCoverage(days, byDay, now), 0.001)
        assertEquals(1.0, joinedCoverage(days.drop(1), byDay.drop(1), now), 0.001)
    }

    @Test
    fun `un mes de dias es seguido y termina hoy`() {
        val days = recentDays(at(madrid, 10, 9, month = Calendar.APRIL), 30, madrid)
        assertEquals(30, days.size)
        assertTrue(days.zipWithNext().all { (a, b) -> a.toMs == b.fromMs })
        assertEquals("el día del cambio dura 23 horas", 1, days.count { it.toMs - it.fromMs == 23 * HOUR })
    }
}
