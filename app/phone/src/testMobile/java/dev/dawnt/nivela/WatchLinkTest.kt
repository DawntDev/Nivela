// SPDX-License-Identifier: GPL-3.0-or-later
package dev.dawnt.nivela

import android.app.Application
import dev.dawnt.nivela.alarm.Alarm
import dev.dawnt.nivela.alarm.AlarmState
import dev.dawnt.nivela.data.GlucoseSnapshot
import dev.dawnt.nivela.data.Settings
import dev.dawnt.nivela.data.EventStore
import dev.dawnt.nivela.data.WatchDiary
import dev.dawnt.nivela.data.watchAlarm
import dev.dawnt.nivela.data.watchEvent
import dev.dawnt.nivela.data.watchEvents
import dev.dawnt.nivela.data.watchFoods
import dev.dawnt.nivela.data.watchReading
import dev.dawnt.nivela.domain.AlarmKind
import dev.dawnt.nivela.domain.DiaryEvent
import dev.dawnt.nivela.domain.EventKind
import dev.dawnt.nivela.domain.Facts
import dev.dawnt.nivela.domain.Food
import dev.dawnt.nivela.domain.FoodOrigin
import dev.dawnt.nivela.domain.baseFoods
import dev.dawnt.nivela.domain.FoodCountry
import dev.dawnt.nivela.domain.GlucoseReading
import dev.dawnt.nivela.domain.GlucoseUnit
import dev.dawnt.nivela.domain.TargetRange
import dev.dawnt.nivela.domain.Trend
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File

/** Los ejemplos de app/watch/src/test/resources los leen también las pruebas del reloj: si cambia uno, fallan los dos. */
@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [35])
class WatchLinkTest {
    private val at = 1_767_024_000_000L
    private fun example(name: String) = JSONObject(File("../watch/src/test/resources/$name.json").readText()).toString()

    @Test
    fun `el reloj recibe la lectura, el rango y la curva`() {
        val readings = (40 downTo 0 step 5).map { GlucoseReading(at - it * 60_000L, 120.0 + it) }
        val sent = watchReading(GlucoseSnapshot(readings, -1.0f), Settings(range = TargetRange(75, 170)), at + 30_000)
        assertEquals(example("glucose"), sent)
    }

    @Test
    fun `sin proyeccion en Ajustes tampoco la hay en el reloj, y un dia basta`() {
        val readings = (25 * 60 downTo 0).map { GlucoseReading(at - it * 60_000L, 100.0) }
        val sent = watchReading(GlucoseSnapshot(readings, 0f), Settings(forecast = false), at)!!
        val json = JSONObject(sent)
        assertEquals(0, json.getJSONArray("next").length())
        assertEquals(json.getJSONArray("ago").length(), json.getJSONArray("values").length())
        assertTrue(json.getJSONArray("ago").getInt(0) in 1430..1440)
        assertTrue("${sent.length} bytes", sent.length < 4_000)
        assertNull(watchReading(GlucoseSnapshot(), Settings(), at))
    }

    @Test
    fun `el dia del reloj empieza a medianoche y sus zonas suman cien`() {
        val midnight = dev.dawnt.nivela.domain.recentDays(at, 1).single().fromMs
        // Ayer, todo muy alto; hoy, una hora baja y dos en rango
        val readings = (-60..179 step 5).map { GlucoseReading(midnight + it * 60_000L, if (it < 0) 300.0 else if (it < 60) 60.0 else 120.0) }
        val day = JSONObject(watchReading(GlucoseSnapshot(readings, 0f), Settings(), readings.last().timeMs)!!).getJSONObject("day")
        assertEquals("[0,33,67,0,0]", day.getJSONArray("zones").toString())
        assertEquals(listOf(60, 100, 120), listOf("min", "mean", "max").map(day::getInt))
    }

    @Test
    fun `las marcas de la grafica llevan lo registrado en el ultimo dia`() {
        val hour = 3_600_000L
        val diary = listOf(
            DiaryEvent("viejo", at - 25 * hour, EventKind.Carbs, 30.0), DiaryEvent("7b0c", at - 2 * hour, EventKind.Carbs, 20.0, "Café"),
            DiaryEvent("nota", at - hour, EventKind.Note, null, "Estrés"), DiaryEvent("a1", at - hour, EventKind.Insulin, 4.5, "Insulina rápida"),
            DiaryEvent("b2", at, EventKind.Exercise, null),
        )
        assertEquals(example("events"), watchEvents(diary, at))
    }

    @Test
    fun `solo una alarma que suena hace vibrar el reloj`() {
        val alarm = Alarm(AlarmKind.Urgent, 52.0, at, -11.0, Trend.Down, GlucoseUnit.MgDl)
        assertEquals(example("alarm"), watchAlarm(AlarmState.Ringing(alarm), at + 1))
        assertEquals("""{"ringing":false}""", watchAlarm(AlarmState.Silenced(alarm, at), at + 1))
        assertEquals("""{"ringing":false}""", watchAlarm(AlarmState.Quiet, 0))
        val high = org.json.JSONObject(watchAlarm(AlarmState.Ringing(alarm.copy(kind = AlarmKind.Elevated, mgdl = 190.0)), at, 90))
        assertEquals("un reloj sin actualizar no conoce «Alta»", "High" to 90, high.getString("kind") to high.getInt("pause"))
    }

    @Test
    fun `un registro del reloj entra una sola vez y se puede deshacer, en cualquier orden`() = runBlocking {
        val app = org.robolectric.RuntimeEnvironment.getApplication()
        val events = EventStore(File(app.filesDir, "reloj.json"), CoroutineScope(Dispatchers.Unconfined))
        val sent = mutableListOf<String>()
        val diary = WatchDiary(app, events, { events.add(it); sent += "+${it.id}" }, { events.remove(it); sent += "-$it" })
        val text = example("log")
        assertTrue(diary.take("/nivela/log/7b0c", text, at + 5_000))
        assertTrue("repetido: se contesta igual", diary.take("/nivela/log/7b0c", text, at + 9_000))
        assertEquals(listOf(DiaryEvent("7b0c", at, EventKind.Carbs, 20.0, "Café")), events.events.value)
        assertTrue(diary.take("/nivela/unlog/7b0c", "7b0c"))
        assertTrue(events.events.value.isEmpty())
        assertTrue(diary.take("/nivela/log/7b0c", text))
        // Deshecho antes de que llegue el registro
        assertTrue(diary.take("/nivela/unlog/9f", "9f"))
        assertTrue(diary.take("/nivela/log/9f", text.replace("7b0c", "9f")))
        assertTrue("nada vuelve", events.events.value.isEmpty())
        assertEquals(listOf("+7b0c", "-7b0c", "-9f"), sent)
        assertEquals(false, diary.take("/nivela/glucose", "{}"))
    }

    @Test
    fun `las comidas llegan con las de la persona por delante`() {
        fun food(name: String, carbs: Double, serving: Double?, custom: Boolean = false, favorite: Boolean = false, liquid: Boolean = false, brand: String? = null) =
            Food(name, name, Facts(serving, carbs = carbs), brand, liquid = liquid, favorite = favorite, origin = FoodOrigin.Base, custom = custom)
        val foods = listOf(
            food("Arroz", 28.0, 150.0), food("Atole", 12.0, null, custom = true, brand = "Casa"),
            food("Café de olla", 4.0, 240.0, liquid = true), food("Tortilla", 40.5, 30.0, favorite = true),
        )
        val diary = listOf(DiaryEvent("1", at, EventKind.Carbs, 9.6, "Café de olla (1 × 240 ml)"), DiaryEvent("2", at, EventKind.Insulin, 4.0, "Arroz"))
        assertEquals(example("foods"), watchFoods(foods, diary))
        // Todos los sencillos y los productos que se usan; del catálogo de tienda, nada más
        val base = baseFoods(FoodCountry.MX, true)
        val packs = List(3_000) { food("Producto $it", 10.0, 30.0, favorite = it < 5).copy(origin = FoodOrigin.Pack) }
        assertEquals(base.size + 5, JSONObject(watchFoods(base + packs, emptyList())).getJSONArray("foods").length())
        val most = watchFoods(packs.map { it.copy(custom = true, name = it.name + " con un nombre bastante largo", brand = "Una marca") }, emptyList())
        assertTrue("${most.length}", most.toByteArray().size < 100_000)
    }

    @Test
    fun `un registro raro no entra al diario`() {
        assertEquals("nunca en el futuro", at - 1, watchEvent(example("log"), at - 1)!!.timeMs)
        for (bad in listOf("", "{}", example("log").replace("20", "-4"), example("log").replace("20", "9000"), example("log").replace("Carbs", "Note")))
            assertNull(bad, watchEvent(bad, at))
    }
}
