// SPDX-License-Identifier: GPL-3.0-or-later
package dev.dawnt.nivela

import dev.dawnt.nivela.domain.GlucoseReading
import dev.dawnt.nivela.domain.between
import dev.dawnt.nivela.domain.chartRange
import dev.dawnt.nivela.domain.chartRuns
import dev.dawnt.nivela.domain.hourTicks
import dev.dawnt.nivela.domain.isLate
import dev.dawnt.nivela.domain.mainSensor
import dev.dawnt.nivela.domain.mergeSensors
import dev.dawnt.nivela.domain.monotoneSlopes
import dev.dawnt.nivela.domain.nearestIndex
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.TimeZone

private const val MIN = 60_000L
private const val HOUR = 60 * MIN

class SeriesTest {
    private fun at(minute: Long, mgdl: Double = 100.0) = GlucoseReading(minute * MIN, mgdl)

    @Test
    fun `la lectura mas cercana`() {
        val r = listOf(at(0), at(5), at(10))
        assertEquals(-1, nearestIndex(emptyList(), 0))
        assertEquals(0, nearestIndex(r, -99))
        assertEquals(1, nearestIndex(r, 6 * MIN))
        assertEquals(2, nearestIndex(r, 8 * MIN))
        assertEquals(2, nearestIndex(r, 99 * MIN))
    }

    @Test
    fun `el recorte incluye los dos extremos`() {
        val r = listOf(at(0), at(5), at(10), at(15))
        assertEquals(listOf(at(5), at(10)), r.between(5 * MIN, 10 * MIN))
        assertEquals(emptyList<GlucoseReading>(), r.between(16 * MIN, 20 * MIN))
    }

    @Test
    fun `dos sensores a la vez no se intercalan`() {
        val old = listOf(at(0, 90.0), at(5, 91.0), at(10, 92.0), at(15, 93.0))
        val new = listOf(at(8, 150.0), at(13, 151.0), at(18, 152.0))
        assertEquals(listOf(90.0, 91.0, 150.0, 151.0, 152.0), mergeSensors(listOf(old, emptyList(), new)).map { it.mgdl })
        assertEquals(emptyList<GlucoseReading>(), mergeSensors(emptyList()))
    }

    @Test
    fun `con dos sensores a la vez manda siempre el mismo`() {
        val first = listOf(at(0, 100.0), at(5, 101.0), at(10, 102.0))
        val second = listOf(at(4, 130.0), at(9, 131.0), at(11, 132.0))
        assertEquals(listOf(100.0, 101.0, 102.0), mergeSensors(listOf(first, second), first).map { it.mgdl })
        assertEquals(listOf(100.0, 130.0, 131.0, 132.0), mergeSensors(listOf(first, second), second).map { it.mgdl })

        val now = 60 * MIN
        // Sin elegir, el primero que se puso, aunque el otro acabe de leer
        assertEquals(0, mainSensor(listOf(now - 4 * MIN, now), -1, now))
        assertEquals(1, mainSensor(listOf(now - 4 * MIN, now - 5 * MIN), 1, now))
        // El elegido calla: releva el otro. Uno recién puesto no manda hasta que lee
        assertEquals(1, mainSensor(listOf(now - 16 * MIN, now), 0, now))
        assertEquals(0, mainSensor(listOf(now - MIN, 0), 1, now))
        assertEquals(1, mainSensor(listOf(now - 40 * MIN, now - 20 * MIN), -1, now))
        assertEquals(-1, mainSensor(listOf(0, 0), 0, now))
    }

    @Test
    fun `en vivo dura lo que tarda la siguiente lectura`() {
        val minute = List(20) { at(it.toLong()) }
        val five = List(20) { at(it * 5L) }
        assertEquals(false, isLate(minute, (19 + 3) * MIN))
        assertEquals(true, isLate(minute, (19 + 4) * MIN))
        assertEquals(false, isLate(five, (95 + 7) * MIN))
        assertEquals(true, isLate(five, (95 + 8) * MIN))
        assertEquals(true, isLate(emptyList(), 0))
    }

    @Test
    fun `un hueco corta la curva`() {
        val runs = chartRuns(listOf(at(0), at(5), at(40), at(45)), 3 * HOUR, 300f)
        assertEquals(2, runs.size)
    }

    @Test
    fun `resumir 24 horas conserva el pico y termina en la ultima lectura`() {
        val readings = List(1441) { at(it.toLong(), if (it == 700) 310.0 else 110.0) }
        val runs = chartRuns(readings, 24 * HOUR, 320f)
        val points = runs.flatten()
        assertTrue("${points.size} puntos", points.size < 400)
        assertEquals(310.0, points.maxOf { it.mgdl }, 0.0)
        assertEquals(readings.last(), points.last())
        assertEquals(points.sortedBy { it.timeMs }, points)
    }

    @Test
    fun `la curva suave no se pasa de los datos`() {
        // En un pico la pendiente es cero, así que no hay sobreimpulso
        val slopes = monotoneSlopes(floatArrayOf(0f, 1f, 2f), floatArrayOf(0f, 10f, 0f))
        assertEquals(0f, slopes[1], 0f)
        assertEquals(1, monotoneSlopes(floatArrayOf(0f), floatArrayOf(5f)).size)
    }

    @Test
    fun `las marcas caen en horas redondas y caben`() {
        val utc = TimeZone.getTimeZone("UTC")
        val from = 10 * HOUR + 17 * MIN
        val ticks = hourTicks(from, from + 6 * HOUR, 5f, utc)
        assertEquals(listOf(12 * HOUR, 14 * HOUR, 16 * HOUR), ticks)
    }

    @Test
    fun `la escala siempre muestra el rango objetivo`() {
        assertEquals(54.0..204.0, chartRange(listOf(at(0, 100.0))))
        assertEquals(37.0..322.0, chartRange(listOf(at(0, 45.0), at(5, 310.0))))
    }
}
