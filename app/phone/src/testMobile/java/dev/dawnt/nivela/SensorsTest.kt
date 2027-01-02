// SPDX-License-Identifier: GPL-3.0-or-later
package dev.dawnt.nivela

import dev.dawnt.nivela.data.GlucoseSnapshot
import dev.dawnt.nivela.domain.AlarmDecider
import dev.dawnt.nivela.domain.AlarmKind
import dev.dawnt.nivela.domain.AlarmSwitches
import dev.dawnt.nivela.domain.ConnectionLog
import dev.dawnt.nivela.domain.GlucoseReading
import dev.dawnt.nivela.domain.LinkKind
import dev.dawnt.nivela.domain.SensorFamily
import dev.dawnt.nivela.domain.SensorInfo
import dev.dawnt.nivela.domain.Trend
import dev.dawnt.nivela.domain.cadenceMinutes
import dev.dawnt.nivela.domain.recentReadings
import dev.dawnt.nivela.domain.sensorEndNotice
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

private const val NOW = 1_767_024_000_000L
private const val MIN = 60_000L
private const val HOUR = 60 * MIN

class SensorsTest {
    private fun sensor(reading: Long = 0, connected: Long = 0, lost: Long = 0, name: String = "A") =
        SensorInfo(name, SensorFamily.Libre, NOW - 24 * HOUR, NOW + 72 * HOUR, null, reading, connected, lost)

    @Test
    fun `avisa una vez a las 24 horas y otra a las 6`() {
        val end = NOW + 30 * HOUR
        assertNull(sensorEndNotice(end, NOW, null))
        assertEquals(24, sensorEndNotice(end, end - 23 * HOUR, null))
        assertNull(sensorEndNotice(end, end - 20 * HOUR, 24))
        assertEquals(6, sensorEndNotice(end, end - 5 * HOUR, 24))
        assertNull(sensorEndNotice(end, end - HOUR, 6))
        assertEquals("si nadie avisó antes, solo el más urgente", 6, sensorEndNotice(end, end - HOUR, null))
        assertNull("ya terminó", sensorEndNotice(end, end, null))
        assertNull("el motor no sabe cuándo termina", sensorEndNotice(0, NOW, null))
    }

    @Test
    fun `la vida util va de cero a uno`() {
        assertEquals(0.25f, sensor().used(NOW)!!, 1e-6f)
        assertEquals(1f, sensor().used(NOW + 100 * HOUR)!!, 0f)
        assertNull(sensor().copy(startMs = 0).used(NOW))
        assertTrue(sensor(connected = NOW, lost = NOW - MIN).linked)
        assertFalse(sensor(connected = NOW - MIN, lost = NOW).linked)
        assertFalse(sensor().linked)
    }

    @Test
    fun `el registro junta las lecturas seguidas y separa los cortes`() {
        val log = ConnectionLog()
        assertTrue(log.observe(listOf(sensor())).isEmpty())
        log.observe(listOf(sensor(NOW + MIN, connected = NOW)))
        log.observe(listOf(sensor(NOW + MIN, connected = NOW)))
        log.observe(listOf(sensor(NOW + 2 * MIN, connected = NOW)))
        val events = log.observe(listOf(sensor(NOW + 6 * MIN, connected = NOW + 5 * MIN, lost = NOW + 3 * MIN)))
        assertEquals(listOf(LinkKind.Connected, LinkKind.Reading, LinkKind.Lost, LinkKind.Connected, LinkKind.Reading), events.map { it.kind })
        assertEquals(2, events[1].count)
        assertEquals(NOW + MIN to NOW + 2 * MIN, events[1].sinceMs to events[1].timeMs)
    }

    @Test
    fun `el registro no crece sin fin`() {
        val log = ConnectionLog()
        var size = 0
        for (i in 1..200L) size = log.observe(listOf(sensor(connected = NOW + 2 * i, lost = NOW + 2 * i + 1))).size
        assertEquals(ConnectionLog.CAPACITY, size)
    }

    @Test
    fun `las ultimas lecturas llevan su cambio y su flecha`() {
        val readings = listOf(100.0, 105.0, 120.0, 136.0).mapIndexed { i, v -> GlucoseReading(NOW + i * 5 * MIN, v) }
        val recent = recentReadings(readings, 3)
        assertEquals(listOf(136.0, 120.0, 105.0), recent.map { it.reading.mgdl })
        assertEquals(listOf(16.0, 15.0, 5.0), recent.map { it.deltaMgdl })
        assertEquals(listOf(Trend.Up, Trend.Up, Trend.SlightUp), recent.map { it.trend })
        assertNull("tras un corte no hay con qué comparar", recentReadings(listOf(readings[0], readings[1].copy(timeMs = NOW + HOUR)), 1).single().deltaMgdl)
        assertEquals(5, cadenceMinutes(readings))
        assertNull(cadenceMinutes(readings.take(2)))
    }

    @Test
    fun `un bache del sensor apenas gira la flecha, pero la alarma ve el ritmo de ahora`() {
        val bump = listOf(258, 258, 258, 258, 257, 257, 255, 252, 246, 244, 246, 256, 262, 264, 264, 264)
            .mapIndexed { i, v -> GlucoseReading(NOW + i * MIN, v.toDouble()) }
        assertEquals(Trend.SlightUp, GlucoseSnapshot(bump, 3.6f).trend)
        assertEquals(Trend.SlightUp, recentReadings(bump, 1).single().trend)
        val rate = AlarmSwitches(high = false, rate = true)
        fun fire(mgdlPerMinute: Double?) = AlarmDecider(null).check(bump, mgdlPerMinute, rate, bump.last().timeMs).fire
        assertEquals("lo que dice el motor", AlarmKind.Rising, fire(3.2))
        assertNull(fire(2.8))
        assertEquals("sin motor, 5 minutos", AlarmKind.Rising, fire(null))
        assertEquals("con pocas lecturas manda el motor", Trend.DoubleUp, GlucoseSnapshot(bump.take(5), 3.6f).trend)
    }
}
