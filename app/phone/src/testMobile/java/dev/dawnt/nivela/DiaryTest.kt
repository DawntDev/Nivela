// SPDX-License-Identifier: GPL-3.0-or-later
package dev.dawnt.nivela

import android.app.Application
import dev.dawnt.nivela.data.Diary
import dev.dawnt.nivela.data.DiaryChanges
import dev.dawnt.nivela.data.EventStore
import dev.dawnt.nivela.data.MeshNode
import dev.dawnt.nivela.data.NivelaServer
import dev.dawnt.nivela.data.Overview
import dev.dawnt.nivela.data.PairCode
import dev.dawnt.nivela.data.Past
import dev.dawnt.nivela.data.ServerConfig
import dev.dawnt.nivela.data.ServerException
import dev.dawnt.nivela.data.ServerProblem
import dev.dawnt.nivela.domain.DiaryEvent
import dev.dawnt.nivela.domain.EventKind
import dev.dawnt.nivela.domain.GlucoseReading
import dev.dawnt.nivela.ui.corrected
import dev.dawnt.nivela.ui.spread
import java.io.File
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [35])
class DiaryTest {
    private class Home : NivelaServer {
        val calls = mutableListOf<String>()
        var problem: ServerProblem? = null
        var changes = DiaryChanges(1_000, emptyList(), emptyList())
        private fun call(what: String) { problem?.let { throw ServerException(it) }; synchronized(calls) { calls += what } }
        override suspend fun pushEvent(server: ServerConfig, event: DiaryEvent) = call("+${event.id} ${event.amount}")
        override suspend fun deleteEvent(server: ServerConfig, id: String) = call("-$id")
        override suspend fun diaryChanges(server: ServerConfig, sinceMs: Long?) = changes.also { call("?$sinceMs") }
        override suspend fun overview(server: ServerConfig, hours: Int): Overview = error("")
        override suspend fun topology(server: ServerConfig): List<MeshNode> = error("")
        override suspend fun history(server: ServerConfig, days: Int): Past = error("")
        override suspend fun readings(server: ServerConfig, fromMs: Long, toMs: Long): List<GlucoseReading> = error("")
        override suspend fun events(server: ServerConfig, fromMs: Long, toMs: Long): List<DiaryEvent> = error("")
        override suspend fun redeem(pair: PairCode, label: String): String = error("")
    }

    private val config = ServerConfig("http://casa", "x")
    private val app = RuntimeEnvironment.getApplication()
    private val home = Home()
    private val served = MutableStateFlow<List<DiaryEvent>>(emptyList())
    private var now = 10_000_000L
    private fun meal(id: String, amount: Double, timeMs: Long = 5_000) = DiaryEvent(id, timeMs, EventKind.Carbs, amount, "Pan")

    private fun diary(test: suspend (Diary, EventStore) -> Unit) = runBlocking {
        val scope = CoroutineScope(Dispatchers.Default + Job())
        val store = EventStore(File(app.filesDir, "diario.json"), scope)
        store.complete()
        test(Diary(app, scope, store, served, { new -> served.value = (new + served.value).distinctBy { it.id } }, home, { config }, { now }), store)
        scope.cancel()
    }

    private suspend fun sent(count: Int) = withTimeout(5_000) { while (synchronized(home.calls) { home.calls.size } < count) delay(5) }.let { home.calls.toList() }

    @Test
    fun `corregir sustituye y borrar no deja que el servidor lo devuelva`() = diary { diary, store ->
        val id = diary.add(EventKind.Carbs, 20.0, "Pan", 5_000).id
        diary.save(meal(id, 30.0, 4_000))
        assertEquals(listOf(meal(id, 30.0, 4_000)), store.events.value)
        served.value = listOf(meal(id, 20.0))
        diary.remove(id)
        assertEquals(emptyList<DiaryEvent>(), diary.events.first())
        // En el mismo orden en que pasó
        assertEquals(listOf("+$id 20.0", "+$id 30.0", "-$id"), sent(3))
        // Deshacer
        diary.save(meal(id, 30.0))
        assertEquals(listOf(meal(id, 30.0)), diary.events.first())
    }

    @Test
    fun `nada se registra en el futuro`() = diary { diary, _ ->
        assertEquals(now, diary.add(EventKind.Insulin, 2.0, null, now + 60_000).timeMs)
        assertEquals(now, diary.add(EventKind.Insulin, 2.0, null, null).timeMs)
        assertEquals(7L, diary.add(EventKind.Insulin, 2.0, null, 7).timeMs)
    }

    @Test
    fun `un borrado sin red se repite y no vuelve al reabrir la app`() {
        served.value = listOf(meal("web", 45.0))
        home.problem = ServerProblem.Unreachable
        diary { diary, _ -> diary.remove("web"); delay(100) }
        home.problem = null
        diary { diary, _ ->
            assertTrue(diary.all().isEmpty())
            diary.pull(config)
            diary.pull(config)
            assertEquals("una vez basta", listOf("-web", "?null", "?1000"), home.calls)
        }
    }

    @Test
    fun `lo registrado sin red llega al servidor despues`() {
        home.problem = ServerProblem.Unreachable
        var id = ""
        diary { diary, _ -> id = diary.add(EventKind.Insulin, 3.0, null, null).id; delay(1_200) }
        home.problem = null
        diary { diary, _ ->
            diary.pull(config)
            diary.pull(config)
            assertEquals("una vez basta", listOf("+$id 3.0", "?null", "?1000"), home.calls)
        }
    }

    @Test
    fun `lo que se cambia o se borra en la web llega al telefono`() = diary { diary, store ->
        for (id in listOf("a", "b", "c")) store.add(meal(id, 10.0))
        store.add(DiaryEvent("paseo", 5_000, EventKind.Exercise, 29.6, "Paseo"))
        store.add(meal("cero", 0.0))
        home.changes = DiaryChanges(
            2_000, listOf(meal("a", 25.0), meal("nuevo", 5.0), DiaryEvent("paseo", 5_000, EventKind.Exercise, 30.0, "Paseo"), DiaryEvent("cero", 5_000, EventKind.Note, null, "Pan")),
            listOf("b", "desconocido"),
        )
        diary.pull(config)
        assertEquals(mapOf("a" to 25.0, "c" to 10.0, "paseo" to 29.6, "cero" to 0.0), store.events.value.associate { it.id to it.amount })
        assertTrue("lo de otros se enseña sin guardarlo", diary.all().any { it.id == "nuevo" })
        // Recién tocado aquí: la respuesta puede ser de antes
        now += 60_000
        diary.save(meal("c", 12.0))
        home.changes = DiaryChanges(3_000, listOf(meal("c", 10.0)), listOf("a"))
        diary.pull(config)
        assertEquals(listOf(12.0), store.events.value.filter { it.id == "c" }.map { it.amount })
        assertFalse(store.events.value.any { it.id == "a" })
        // Otro servidor empieza de cero, y el que lleva este teléfono ya enseña este diario
        home.calls.clear()
        diary.pull(ServerConfig("http://127.0.0.1", "y"))
        assertEquals(emptyList<String>(), home.calls)
    }

    @Test
    fun `al reabrir la app se vuelve a pedir la ultima semana`() {
        val now = 1_800_000_000_000
        home.changes = DiaryChanges(now, emptyList(), emptyList())
        diary { diary, _ -> diary.pull(config); diary.pull(config) }
        diary { diary, _ -> diary.pull(config); diary.pull(config) }
        assertEquals(listOf("?null", "?$now", "?${now - 7 * 86_400_000L}", "?$now"), home.calls)
    }

    @Test
    fun `al tocar la comida de un registro doble su insulina no se pierde`() = diary { diary, _ ->
        served.value = listOf(meal("x", 45.0), DiaryEvent("x-insulin", 5_000, EventKind.Insulin, 4.0))
        diary.save(meal("x", 50.0))
        assertEquals(listOf("+x 50.0", "+x-insulin 4.0"), sent(2))
        diary.remove("x")
        assertEquals(listOf("-x", "+x-insulin 4.0"), sent(4).drop(2))
        assertEquals(listOf("x-insulin"), diary.all().map { it.id })
    }

    @Test
    fun `al cambiar los carbohidratos se quita la porcion`() {
        val rice = DiaryEvent("1", 1, EventKind.Carbs, 42.0, "Arroz (integral) (1 × 150 g)")
        assertEquals("Arroz (integral)", rice.corrected(50.0, 1, null).name)
        assertEquals(rice.copy(timeMs = 9), rice.corrected(42.0, 9, null))
        assertEquals("otra", DiaryEvent("2", 1, EventKind.Note, null, "una").corrected(null, 1, "otra").name)
    }

    @Test
    fun `los iconos de la grafica no se tapan`() {
        assertEquals(listOf(10f, 20f, 50f), spread(listOf(10f, 11f, 50f), 10f, 0f, 100f))
        assertEquals(listOf(80f, 90f, 100f), spread(listOf(98f, 99f, 100f), 10f, 0f, 100f))
        assertEquals(listOf(0f, 5f, 10f), spread(listOf(3f, 3f, 3f), 10f, 0f, 10f))
    }
}
