// SPDX-License-Identifier: GPL-3.0-or-later
package dev.dawnt.nivela.watch

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import androidx.compose.ui.geometry.Offset
import kotlin.math.cos
import kotlin.math.sin

/** Los mismos ejemplos que WatchLinkTest en el teléfono. */
class GlucoseTest {
    private fun example(name: String) = javaClass.getResource("/$name.json")!!.readText()

    @Test
    fun `entiende la lectura que manda el telefono`() {
        val reading = parseReading(example("glucose"))
        assertEquals(listOf(120.0, -5.0, Trend.SlightDown, GlucoseUnit.MgDl, 75, 170), reading.run { listOf(mgdl, delta, trend, unit, low, high) })
        assertEquals(Point(-40, 160) to Point(0, 120), reading.curve.first() to reading.curve.last())
        assertEquals(Point(0, 120) to 30, reading.next.first() to reading.next.last().minute)
        assertEquals(Day(listOf(0, 0, 100, 0, 0), 120, 140, 160), reading.day)
        assertNull("un teléfono sin actualizar", parseReading(example("glucose").replace("\"day\"", "\"x\"")).day)
        assertFalse(reading.stale(reading.atMs + STALE_MS))
        assertTrue(reading.stale(reading.atMs + STALE_MS + 1))
    }

    @Test
    fun `entiende la alarma y cuando calla`() {
        val alarm = parseAlarm(example("alarm"))!!
        assertEquals(listOf(AlarmKind.Urgent, 52.0, -11.0, Trend.Down, false), alarm.run { listOf(kind, mgdl, delta, trend, test) })
        assertNull(parseAlarm("""{"ringing":false}"""))
    }

    @Test
    fun `las zonas usan el rango elegido y los limites fijos`() {
        val reading = parseReading(example("glucose"))
        assertEquals(
            listOf(Zone.VeryLow, Zone.Low, Zone.Low, Zone.InRange, Zone.InRange, Zone.High, Zone.High, Zone.VeryHigh),
            listOf(53.0, 54.0, 74.0, 75.0, 170.0, 171.0, 250.0, 251.0).map(reading::zoneOf),
        )
    }

    @Test
    fun `escribe la cifra y el cambio en las dos unidades`() {
        assertEquals("12.6" to "−11 mg/dL", formatGlucose(226.0, GlucoseUnit.MmolL) to formatDelta(-11.0, GlucoseUnit.MgDl))
        assertNull(formatDelta(0.4, GlucoseUnit.MgDl))
    }

    @Test
    fun `lo registrado sale como lo espera el telefono`() {
        val sent = Entry(LogKind.Carbs, 20.0, "Café", 1_767_024_000_000, "7b0c").toJson()
        val example = javaClass.getResource("/log.json")!!.readText()
        assertEquals(org.json.JSONObject(example).toString(), org.json.JSONObject(sent).toString())
        assertEquals(0.5, LogKind.Insulin.scale.moved(0.5, -1), 0.0)
        assertEquals(listOf("4.5", "20"), listOf(plain(4.5), plain(20.0)))
    }

    @Test
    fun `lo de aqui sale en la grafica sin esperar al telefono, y lo deshecho no`() {
        val phone = parseEvents(example("events"))
        assertEquals(listOf("Café" to 20.0, "Insulina rápida" to 4.5, null to null), phone.map { it.name to it.amount })
        val own = parseLogged(org.json.JSONObject(Entry(LogKind.Insulin, 6.0, null, phone[0].atMs + 1, "c3").toJson()))!!
        assertEquals(listOf("7b0c", "c3", "b2"), merged(phone, listOf(own, phone[0]), setOf("a1")).map { it.id })
        assertEquals("un tipo nuevo no rompe la lista", 2, parseEvents(example("events").replace("Exercise", "Sleep")).size)
    }

    @Test
    fun `dos marcas del mismo minuto no se tapan ni se salen`() {
        assertEquals(listOf(50f, 60f), spread(listOf(50f, 50f), 10f, 0f, 100f))
        assertEquals(listOf(80f, 90f, 100f), spread(listOf(98f, 99f, 100f), 10f, 0f, 100f))
        assertEquals("sin sitio se reparten", listOf(0f, 50f, 100f), spread(listOf(1f, 2f, 3f), 80f, 0f, 100f))
        assertEquals(listOf(1, null), listOf(touched(listOf(20f, 50f), 45f, 10f), touched(listOf(20f, 50f), 80f, 10f)))
    }

    @Test
    fun `el aro pone cada lectura en su hora y avisa a la esfera lo justo`() {
        val utc = java.util.TimeZone.getTimeZone("UTC")
        // 1 de enero de 2026 a las 15:00 UTC: la última marca, a las 3; la de hace 11 h 30, a las 3 y media
        val at = 1_767_279_600_000
        val r = Reading(at, 60.0, null, Trend.Flat, GlucoseUnit.MgDl, 70, 180, listOf(Point(-720, 100), Point(-690, 200), Point(0, 60)), emptyList())
        val marks = marksOf(r, at, utc)
        assertEquals("sin lecturas nuevas, las viejas se van", listOf(Zone.Low), marksOf(r, at + 60_000, utc).map { it.zone })
        assertEquals(0, marksOf(r, at + RING_MS + 1, utc).size)
        assertEquals(listOf(Zone.High, Zone.Low), marks.map { it.zone })
        assertEquals(Math.PI / 2, marks.last().angle, 1e-9)
        assertEquals(3.5 / 12 * 2 * Math.PI, marks.first().angle, 1e-9)
        assertFalse("nada distinto que enseñar", FaceUpdates.worth(r, at - 60_000, 60.3, Trend.Flat))
        assertTrue("otra cifra", FaceUpdates.worth(r, at - 60_000, 61.0, Trend.Flat))
        assertTrue("otra flecha", FaceUpdates.worth(r, at - 60_000, 60.0, Trend.Down))
        assertTrue("cinco minutos", FaceUpdates.worth(r, at - 300_000, 60.0, Trend.Flat))
        assertFalse("en mmol/L, la misma cifra", FaceUpdates.worth(r.copy(unit = GlucoseUnit.MmolL), at - 60_000, 59.0, Trend.Flat))
    }

    @Test
    fun `la lista de comidas se lee y cuenta los carbohidratos como el telefono`() {
        val (tortilla, _, atole, rice) = parseFoods(javaClass.getResource("/foods.json")!!.readText())
        assertEquals("Tortilla (1.5 × 30 g)", tortilla.logged(1.5))
        assertEquals(18.2, tortilla.carbsIn(1.5), 1e-9)
        assertEquals(listOf(100.0, 12.0), listOf(atole.start, atole.carbsIn(100.0)))
        assertEquals("Atole (110 g)", atole.logged(atole.scale.moved(100.0, 1)))
        assertEquals(listOf(true, false), listOf(tortilla.mine, rice.mine))
        assertEquals("nunca cero", 0.5, rice.scale.moved(0.5, -3), 0.0)
    }

    @Test
    fun `el borde no salta al pasar por las doce ni sale de los limites`() {
        val insulin = LogKind.Insulin.scale
        assertEquals(listOf(6.5, 0.5, 100.0), listOf(insulin.snap(6.6), insulin.snap(-3.0), insulin.snap(140.0)))
        assertEquals(listOf(20f, -20f), listOf(turned(170f, -170f), turned(-170f, 170f)))
    }

    @Test
    fun `el contador rueda entre dos pasos vecinos`() {
        assertEquals(Roll(19, 0.5f), Roll.of(19.5f))
        assertEquals("parado, sin restos", Roll(20, 0f), Roll.of(19.9999f))
        assertEquals(listOf(0, 1, null), List(3) { digitAt(10, it) })
        assertEquals(listOf(0, null), List(2) { digitAt(0, it) })
    }

    @Test
    fun `busca sin acentos, por marca y por varias palabras`() {
        fun food(name: String, brand: String? = null) = Food(name, brand, 10.0, null, "g", false)
        val foods = listOf(food("Pan con plátano"), food("Plátano"), food("Yogur", "La Abuela"))
        assertEquals(listOf("Plátano", "Pan con plátano"), searchFoods(foods, "PLATANO").map { it.name })
        assertEquals(listOf("Yogur"), searchFoods(foods, "abuela yogur").map { it.name })
        assertEquals(0, searchFoods(foods, "pizza").size)
        assertEquals(3, searchFoods(foods, " . ").size)
    }

    @Test
    fun `desde la orilla izquierda, recto vuelve y en curva gira`() {
        fun at(degrees: Double) = Offset((212 * sin(Math.toRadians(degrees))).toFloat(), (-212 * cos(Math.toRadians(degrees))).toFloat())
        fun along(degrees: Double, sign: Int) = Offset((sign * 12 * cos(Math.toRadians(degrees))).toFloat(), (sign * 12 * sin(Math.toRadians(degrees))).toFloat())
        for (degrees in 0..350 step 10) for (sign in listOf(1, -1)) assertEquals("gira en $degrees", true, turns(at(degrees.toDouble()), along(degrees.toDouble(), sign)))
        for (degrees in 240..300 step 10) for (dy in -4..4 step 4) assertEquals("vuelve en $degrees", false, turns(at(degrees.toDouble()), Offset(12f, dy.toFloat())))
        assertEquals("hacia el centro no gira", false, turns(at(0.0), Offset(0f, 12f)))
    }
}
