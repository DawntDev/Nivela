// SPDX-License-Identifier: GPL-3.0-or-later
package dev.dawnt.nivela

import dev.dawnt.nivela.domain.DiaryEvent
import dev.dawnt.nivela.domain.EventKind
import dev.dawnt.nivela.domain.FORECAST_FRESH_MS
import dev.dawnt.nivela.domain.GlucoseReading
import dev.dawnt.nivela.domain.activeDoses
import dev.dawnt.nivela.domain.carbsLeft
import dev.dawnt.nivela.domain.forecast
import dev.dawnt.nivela.domain.freshForecast
import dev.dawnt.nivela.domain.insulinLeft
import dev.dawnt.nivela.domain.trendForecast
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

private const val NOW = 1_767_024_000_000L
private const val MIN = 60_000L

class ForecastTest {
    /** Una lectura cada [step] minutos hasta ahora; [value] recibe los minutos, de menos a cero. */
    private fun series(count: Int = 9, step: Int = 5, value: (Int) -> Double) =
        List(count) { i -> ((i - count + 1) * step).let { GlucoseReading(NOW + it * MIN, value(it)) } }

    @Test
    fun `empieza en la ultima lectura y llega a treinta minutos`() {
        val points = forecast(series { 120.0 + it })
        assertEquals(7, points.size)
        assertEquals(NOW, points.first().timeMs)
        assertEquals(120.0, points.first().mgdl, 1e-6)
        assertEquals(points.first().low, points.first().high, 1e-6)
        assertEquals(NOW + 30 * MIN, points.last().timeMs)
    }

    @Test
    fun `sigue la tendencia, cada vez mas despacio`() {
        val down = trendForecast(series { 120.0 - 2 * it })
        assertTrue("$down", down.zipWithNext().all { (a, b) -> b.mgdl < a.mgdl })
        // A 2 mg/dL por minuto en línea recta serían 60; amortiguada baja menos
        assertTrue("${down.last()}", down.last().mgdl in 65.0..90.0)
        // La corregida va en el mismo sentido, pero sin llegar tan lejos
        val corrected = forecast(series { 120.0 - 2 * it })
        assertTrue("$corrected", corrected.zipWithNext().all { (a, b) -> b.mgdl < a.mgdl })
        assertTrue("${corrected.last()}", corrected.last().mgdl > down.last().mgdl + 10)
        val flat = forecast(series { 110.0 })
        assertTrue(flat.all { kotlin.math.abs(it.mgdl - 110) < 0.01 })
    }

    @Test
    fun `el margen crece con el tiempo y encierra la linea`() {
        val points = forecast(series { 140.0 + it + if (it % 10 == 0) 3 else -3 })
        val widths = points.map { it.high - it.low }
        assertTrue("$widths", widths.zipWithNext().all { (a, b) -> b > a })
        assertTrue(points.all { it.mgdl in it.low..it.high })
        assertTrue(widths.last() >= 32)
    }

    @Test
    fun `la curva vuelve hacia el promedio del dia`() {
        // Un día a 200 y la última hora quieta en 120: lo anterior a 24 horas no cuenta
        val day = series(300) { if (it < -1440) 400.0 else if (it < -60) 200.0 else 120.0 }
        val mean = day.filter { NOW - it.timeMs <= 1440 * MIN }.map { it.mgdl }.average()
        val points = forecast(day)
        assertEquals(120 + 0.0468 * (mean - 120), points[3].mgdl, 0.01)
        assertEquals(120 + 0.1182 * (mean - 120), points[6].mgdl, 0.01)
        assertEquals("la alarma no mira el promedio", 120.0, trendForecast(day).last().mgdl, 0.01)
    }

    @Test
    fun `un salto suelto no dispara la proyeccion`() {
        val noisy = series(31, 1) { if (it == 0) 118.0 else 110.0 }
        assertTrue("${forecast(noisy).last()}", forecast(noisy).last().mgdl < 135)
    }

    @Test
    fun `sin tendencia fiable no inventa nada`() {
        assertTrue(forecast(emptyList()).isEmpty())
        assertTrue(forecast(series(2) { 100.0 }).isEmpty())
        assertTrue("tres lecturas en dos minutos", forecast(series(3, 1) { 100.0 }).isEmpty())
        // Tras un corte solo cuentan las lecturas de después
        val cut = series(9) { 100.0 }.filter { NOW - it.timeMs !in 6 * MIN..25 * MIN }
        assertTrue(forecast(cut).isEmpty())
        val readings = series { 100.0 }
        assertEquals(7, freshForecast(readings, NOW + FORECAST_FRESH_MS).size)
        assertTrue(freshForecast(readings, NOW + FORECAST_FRESH_MS + 1).isEmpty())
    }

    @Test
    fun `nunca se sale de lo que mide un sensor`() {
        val low = forecast(series { 45.0 - 4.0 * it })
        assertTrue(low.all { it.low >= 40 })
        val high = forecast(series { 395.0 + 4.0 * it })
        assertTrue(high.all { it.high <= 400 })
    }

    @Test
    fun `la insulina rapida se apaga en cuatro horas y los carbohidratos en tres`() {
        assertEquals(1.0, insulinLeft(0.0), 1e-9)
        assertEquals(0.0, insulinLeft(240.0), 0.0)
        assertEquals("una dosis futura no cuenta", 0.0, insulinLeft(-1.0), 0.0)
        val curve = (0..240 step 5).map { insulinLeft(it.toDouble()) }
        assertTrue(curve.zipWithNext().all { (a, b) -> b < a })
        // Al empezar casi no actúa y lo más fuerte llega cerca de los 75 minutos
        val fastest = (5..235 step 5).maxBy { insulinLeft(it - 5.0) - insulinLeft(it + 5.0) }
        assertTrue("$fastest", fastest in 65..85)
        assertTrue("${insulinLeft(120.0)}", insulinLeft(120.0) in 0.25..0.45)
        assertEquals(0.5, carbsLeft(90.0), 1e-9)
        assertEquals(0.0, carbsLeft(180.0), 0.0)
    }

    private fun event(kind: EventKind, amount: Double?, ago: Int, name: String? = null) = DiaryEvent("$kind$ago", NOW - ago * MIN, kind, amount, name)

    @Test
    fun `suma lo que sigue activo y calla si no queda nada`() {
        val doses = activeDoses(listOf(event(EventKind.Insulin, 4.0, 0), event(EventKind.Insulin, 2.0, 60), event(EventKind.Carbs, 40.0, 45)), NOW)!!
        assertEquals(4 + 2 * insulinLeft(60.0), doses.insulin, 1e-9)
        assertEquals(30.0, doses.carbs, 1e-9)
        assertNull(activeDoses(emptyList(), NOW))
        assertNull(activeDoses(listOf(event(EventKind.Insulin, 6.0, 300), event(EventKind.Carbs, 60.0, 181), event(EventKind.Exercise, 30.0, 5), event(EventKind.Carbs, null, 5)), NOW))
        assertNull("queda menos de una décima", activeDoses(listOf(event(EventKind.Insulin, 1.0, 236)), NOW))
        assertNull("la lenta tiene otra curva", activeDoses(listOf(event(EventKind.Insulin, 18.0, 30, "Tresiba"), event(EventKind.Insulin, 18.0, 30, "Insulina lenta")), NOW))
    }
}
