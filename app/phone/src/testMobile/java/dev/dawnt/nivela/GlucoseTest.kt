// SPDX-License-Identifier: GPL-3.0-or-later
package dev.dawnt.nivela

import dev.dawnt.nivela.domain.GlucoseReading
import dev.dawnt.nivela.domain.GlucoseUnit
import dev.dawnt.nivela.domain.GlucoseZone
import dev.dawnt.nivela.domain.STALE_MS
import dev.dawnt.nivela.domain.Trend
import dev.dawnt.nivela.domain.computeStats
import dev.dawnt.nivela.domain.coverage
import dev.dawnt.nivela.domain.formatDelta
import dev.dawnt.nivela.domain.formatGlucose
import dev.dawnt.nivela.domain.isStale
import dev.dawnt.nivela.domain.recentDelta
import dev.dawnt.nivela.domain.trendOf
import dev.dawnt.nivela.domain.zoneOf
import dev.dawnt.nivela.domain.zoneMinutes
import dev.dawnt.nivela.domain.zoneShares
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

private const val MIN = 60_000L

private fun readings(vararg mgdl: Int) = mgdl.mapIndexed { i, v -> GlucoseReading(i * 5 * MIN, v.toDouble()) }

class GlucoseTest {
    @Test
    fun `los limites de las cinco zonas son los del consenso`() {
        val expected = mapOf(
            53.9 to GlucoseZone.VeryLow, 54.0 to GlucoseZone.Low, 69.9 to GlucoseZone.Low,
            70.0 to GlucoseZone.InRange, 180.0 to GlucoseZone.InRange, 180.1 to GlucoseZone.High,
            250.0 to GlucoseZone.High, 250.1 to GlucoseZone.VeryHigh,
        )
        expected.forEach { (mgdl, zone) -> assertEquals("$mgdl", zone, zoneOf(mgdl)) }
    }

    @Test
    fun `TIR reparte cada lectura en su zona`() {
        val stats = computeStats(readings(50, 60, 100, 110, 120, 130, 140, 200, 240, 300))!!
        assertEquals(listOf(10.0, 10.0, 50.0, 20.0, 10.0), stats.zonePercent)
        assertEquals(50.0, stats.minMgdl, 0.0)
        assertEquals(300.0, stats.maxMgdl, 0.0)
    }

    @Test
    fun `GMI sigue la formula publicada`() {
        // 3.31 + 0.02392 × media. Con 154 mg/dL: 6.99 %
        assertEquals(6.99, computeStats(readings(154, 154, 154))!!.gmiPercent, 0.001)
        assertEquals(5.7, computeStats(readings(100))!!.gmiPercent, 0.001)
    }

    @Test
    fun `CV usa la desviacion poblacional, como la web`() {
        // media 100, desviación 20
        val stats = computeStats(readings(80, 120, 80, 120))!!
        assertEquals(100.0, stats.averageMgdl, 0.0)
        assertEquals(20.0, stats.sdMgdl, 0.0)
        assertEquals(20.0, stats.cvPercent, 0.0)
        assertEquals(0.0, computeStats(readings(100, 100))!!.cvPercent, 0.0)
    }

    @Test
    fun `sin lecturas no hay estadisticas`() {
        assertNull(computeStats(emptyList()))
        assertEquals(List(5) { 0 }, zoneShares(null).map { it.whole })
    }

    @Test
    fun `los porcentajes enteros suman 100 y ninguna zona desaparece`() {
        val stats = computeStats(readings(50, 100, 200))!! // 33.3 % cada una
        assertEquals(100, zoneShares(stats).sumOf { it.whole })

        val rare = computeStats(List(400) { GlucoseReading(it * MIN, if (it == 0) 45.0 else 110.0) })!!
        val veryLow = zoneShares(rare).first()
        assertTrue(veryLow.end - veryLow.start > 0.01f)
        assertEquals(1f, zoneShares(rare).last().end, 0.0001f)
    }

    @Test
    fun `la tendencia sigue los umbrales de la web`() {
        val expected = mapOf(
            3f to Trend.DoubleUp, 2.9f to Trend.Up, 2f to Trend.Up, 1f to Trend.SlightUp, 0.9f to Trend.Flat,
            -0.9f to Trend.Flat, -1f to Trend.SlightDown, -2f to Trend.Down, -3f to Trend.DoubleDown,
            Float.NaN to Trend.None,
        )
        expected.forEach { (rate, trend) -> assertEquals("$rate", trend, trendOf(rate)) }
        assertEquals(Trend.None, trendOf(null))
    }

    @Test
    fun `formato en las dos unidades`() {
        assertEquals("100", formatGlucose(99.6, GlucoseUnit.MgDl))
        assertEquals("5.6", formatGlucose(100.0, GlucoseUnit.MmolL))
        assertEquals("--", formatGlucose(Double.NaN, GlucoseUnit.MgDl))
        assertEquals("+4 mg/dL", formatDelta(4.0, GlucoseUnit.MgDl))
        assertEquals("-0.6 mmol/L", formatDelta(-10.0, GlucoseUnit.MmolL))
        assertNull(formatDelta(0.3, GlucoseUnit.MgDl))
    }

    @Test
    fun `una lectura de mas de 15 minutos es antigua`() {
        val reading = GlucoseReading(0, 100.0)
        assertFalse(isStale(reading, STALE_MS))
        assertTrue(isStale(reading, STALE_MS + 1))
        assertTrue(isStale(null, 0))
    }

    @Test
    fun `el cambio compara con hace 5 minutos aunque el sensor envie cada minuto`() {
        val everyMinute = List(11) { GlucoseReading(it * MIN, 100.0 + it) }
        assertEquals(5.0, recentDelta(everyMinute)!!, 0.0)
        assertEquals(-20.0, recentDelta(readings(120, 100))!!, 0.0)
        assertNull(recentDelta(listOf(GlucoseReading(0, 100.0), GlucoseReading(30 * MIN, 120.0))))
        assertNull(recentDelta(readings(100)))
    }

    @Test
    fun `la cobertura descuenta los huecos`() {
        val hour = 60 * MIN
        val full = List(13) { GlucoseReading(it * 5 * MIN, 100.0) }
        assertEquals(1.0, coverage(full, 0, hour), 0.0)
        assertEquals(0.5, coverage(full, 0, 2 * hour), 0.001)
        assertEquals(0.0, coverage(emptyList(), 0, hour), 0.0)
    }

    @Test
    fun `mediana, cuartiles y desviacion`() {
        val stats = computeStats(listOf(200.0, 100.0, 140.0, 120.0, 160.0).mapIndexed { i, v -> GlucoseReading(i * 300_000L, v) })!!
        assertEquals(140.0, stats.medianMgdl, 1e-9)
        assertEquals(120.0 to 160.0, stats.q1Mgdl to stats.q3Mgdl)
        assertEquals(40.0, stats.iqrMgdl, 1e-9)
        assertEquals("√1184", 34.4, stats.sdMgdl, 1e-9)
        val even = computeStats(listOf(100.0, 110.0, 130.0, 200.0).mapIndexed { i, v -> GlucoseReading(i * 300_000L, v) })!!
        assertEquals("entre las dos de en medio", 120.0, even.medianMgdl, 1e-9)
        assertEquals(0.0, computeStats(listOf(GlucoseReading(0, 99.0)))!!.iqrMgdl, 0.0)
    }

    @Test
    fun `el tiempo de las cinco zonas suma el tiempo con sensor`() {
        val stats = computeStats(List(288) { GlucoseReading(it * 300_000L, if (it < 3) 50.0 else if (it < 11) 65.0 else if (it < 274) 120.0 else if (it < 287) 200.0 else 260.0) })!!
        assertEquals(listOf(15, 40, 1315, 65, 5), zoneMinutes(stats, 24 * 3_600_000L))
        for (covered in listOf(0L, 61_000L, 7 * 60_000L, 1_234 * 60_000L)) assertEquals((covered / 60_000).toInt(), zoneMinutes(stats, covered).sum())
    }
}
