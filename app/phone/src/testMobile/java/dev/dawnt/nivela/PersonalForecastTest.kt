// SPDX-License-Identifier: GPL-3.0-or-later
package dev.dawnt.nivela

import dev.dawnt.nivela.data.GlucoseSnapshot
import dev.dawnt.nivela.data.Settings
import dev.dawnt.nivela.data.watchReading
import dev.dawnt.nivela.domain.GlucoseReading
import dev.dawnt.nivela.domain.PersonalForecast
import dev.dawnt.nivela.domain.between
import dev.dawnt.nivela.domain.forecast
import dev.dawnt.nivela.domain.freshForecast
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import java.util.TimeZone
import kotlin.math.sin

private const val MIN = 60_000L
private const val DAY = 1440 * MIN

/** Una medianoche UTC. */
private const val START = 1_766_966_400_000L
private val UTC = TimeZone.getTimeZone("UTC")

@RunWith(RobolectricTestRunner::class)
class PersonalForecastTest {
    /** 110 todo el día, salvo un desayuno: de 8:00 a 9:00 sube 90 y a las 11:00 ya volvió. */
    private fun breakfast(minuteOfDay: Int) = 110.0 + when (minuteOfDay) {
        in 480..540 -> (minuteOfDay - 480) * 1.5
        in 540..660 -> (660 - minuteOfDay) * 0.75
        else -> 0.0
    }

    /** Cada 5 minutos hasta [until] minutos después de [START]. */
    private fun life(until: Int, value: (Int) -> Double = ::breakfast) =
        (0..until step 5).map { GlucoseReading(START + it * MIN, value(it % 1440) + sin(it / 17.0)) }

    private fun List<GlucoseReading>.lastDay() = between(last().timeMs - DAY, last().timeMs)

    @Test
    fun `aprende lo que pasa cada dia a la misma hora`() {
        val history = life(20 * 1440 + 475)
        val points = PersonalForecast.learn(history, UTC)!!.forecast(history.lastDay())!!
        val hour = points.single { it.timeMs - points.first().timeMs == 60 * MIN }
        assertTrue("a las 7:55 ya espera el desayuno: $hour", hour.mgdl > 150)
        assertTrue("la de siempre no lo sabe", forecast(history.lastDay()).last().mgdl < 115)
        // A media tarde no pasa nada
        val calm = life(20 * 1440 + 960)
        assertEquals(110.0, PersonalForecast.learn(calm, UTC)!!.forecast(calm.lastDay())!!.single { it.timeMs - calm.last().timeMs == 60 * MIN }.mgdl, 8.0)
    }

    @Test
    fun `la linea llega a una hora y el margen a dos`() {
        val history = life(10 * 1440)
        val points = PersonalForecast.learn(history, UTC)!!.forecast(history.lastDay())!!
        assertEquals((0..120 step 5).toList(), points.map { ((it.timeMs - history.last().timeMs) / MIN).toInt() })
        assertEquals(13, points.count { it.line })
        assertTrue(points.take(13).all { it.line })
        assertEquals("continúa la curva sin salto", history.last().mgdl, points.first().mgdl, 1e-9)
        assertTrue(points.all { it.mgdl in it.low..it.high && it.low >= 40 && it.high <= 400 })
    }

    @Test
    fun `sirve desde el primer dia y calla sin tendencia`() {
        val hours = life(180)
        val points = PersonalForecast.learn(hours, UTC)!!.forecast(hours)!!
        assertEquals(25, points.size)
        assertTrue("$points", points.all { it.mgdl in 100.0..120.0 })
        assertNull(PersonalForecast.learn(emptyList(), UTC))
        assertNull("dos lecturas", PersonalForecast.learn(hours, UTC)!!.forecast(hours.take(2)))
        assertTrue("lectura vieja", freshForecast(hours, hours.last().timeMs + 11 * MIN, PersonalForecast.learn(hours, UTC)).isEmpty())
    }

    @Test
    fun `los cortes no inventan valores`() {
        val history = life(12 * 1440).filter { (it.timeMs - START) / MIN % 1440 !in 200..420 }
        val points = PersonalForecast.learn(history, UTC)!!.forecast(history.lastDay())!!
        assertTrue("$points", points.all { it.mgdl.isFinite() && it.low.isFinite() && it.high.isFinite() })
    }

    @Test
    fun `el reloj recibe solo la linea`() {
        val history = life(10 * 1440)
        val snapshot = GlucoseSnapshot(history.lastDay(), 0f)
        fun next(personal: PersonalForecast?) = JSONObject(watchReading(snapshot, Settings(), history.last().timeMs, personal)!!).getJSONArray("next").length()
        assertEquals(7, next(null))
        assertEquals(13, next(PersonalForecast.learn(history, UTC)))
    }
}
