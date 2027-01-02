// SPDX-License-Identifier: GPL-3.0-or-later
package dev.dawnt.nivela

import android.app.Application
import dev.dawnt.nivela.data.GlucoseHub
import dev.dawnt.nivela.data.GlucoseRepository
import dev.dawnt.nivela.data.GlucoseSnapshot
import dev.dawnt.nivela.data.HttpNivelaServer
import dev.dawnt.nivela.data.PairCode
import dev.dawnt.nivela.data.PairResult
import dev.dawnt.nivela.data.ServerConfig
import dev.dawnt.nivela.data.ServerProblem
import dev.dawnt.nivela.data.Settings
import dev.dawnt.nivela.data.embeddedConnectUri
import dev.dawnt.nivela.data.normalizePairCode
import dev.dawnt.nivela.data.parseConnectUri
import dev.dawnt.nivela.data.parsePairUri
import dev.dawnt.nivela.data.reportCsv
import dev.dawnt.nivela.data.reportNightscout
import dev.dawnt.nivela.domain.DiaryEvent
import dev.dawnt.nivela.domain.EventKind
import dev.dawnt.nivela.domain.GlucoseReading
import dev.dawnt.nivela.domain.GlucoseUnit
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.net.ServerSocket
import java.util.TimeZone
import kotlin.concurrent.thread

private const val NOW = 1_767_024_000_000L

/** QR, canje del código, historial de 30 días y exportación. */
@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [35])
class PairingTest {
    @Test
    fun `lee el QR que genera la web`() {
        val expected = PairCode("https://nivela.example.com", "ES5XPY")
        assertEquals(expected, parsePairUri("nivela://pair?server=https%3A%2F%2Fnivela.example.com&code=ES5XPY&role=phone"))
        assertEquals("también el de administrador", expected, parsePairUri("nivela://pair?server=https%3A%2F%2Fnivela.example.com&code=ES5XPY&role=phone-admin"))
        assertEquals("url vale como server", expected, parsePairUri(" NIVELA://pair/?code=es5xpy&url=https%3A%2F%2Fnivela.example.com%2F\n"))
        assertEquals(PairCode("http://192.168.1.20:8080", "ABC234"), parsePairUri("nivela://pair?server=http%3A%2F%2F192.168.1.20%3A8080&code=ABC234"))
        assertFalse("el código no se imprime", expected.toString().contains("ES5XPY"))
    }

    @Test
    fun `rechaza lo que no es un QR para telefono`() {
        for (bad in listOf(
            "", "https://nivela.example.com", "nivela://pair", "nivela://pair?code=ES5XPY", "nivela://pair?server=https%3A%2F%2Fa.com",
            "nivela://pair?server=https%3A%2F%2Fa.com&code=ES5", "nivela://pair?server=ftp%3A%2F%2Fa.com&code=ES5XPY",
            "nivela://pair?server=https%3A%2F%2Fu%3Ap%40a.com&code=ES5XPY", "nivela://pair?server=%ZZ&code=ES5XPY",
            "nivela://pair?server=https%3A%2F%2Fa.com&code=ES5XPY&role=mesh-node", "nivela://other?server=https%3A%2F%2Fa.com&code=ES5XPY",
        )) assertNull(bad, parsePairUri(bad))
        assertEquals("ES5XPY", normalizePairCode(" es5-xpy "))
        assertNull(normalizePairCode("ES5XPÑ"))
    }

    @Test
    fun `genera y lee el QR del servidor embebido`() {
        val uri = embeddedConnectUri("http://192.168.1.34:17580", "k9p4x2m7v8q3")
        assertEquals(ServerConfig("http://192.168.1.34:17580", "k9p4x2m7v8q3"), parseConnectUri(uri))
        assertNull(parsePairUri(uri))
        assertNull(parseConnectUri("nivela://pair?server=http%3A%2F%2F192.168.1.34%3A17580&code=ES5XPY"))
    }

    private class Request(val line: String, val headers: String, val body: String)

    /** Un servidor de verdad que contesta en orden a cada petición, y guarda lo que recibió. */
    private fun answering(vararg answers: Pair<Int, String>, block: suspend (String) -> Unit): List<Request> {
        val requests = mutableListOf<Request>()
        ServerSocket(0).use { socket ->
            socket.soTimeout = 5_000
            val worker = thread {
                for ((status, json) in answers) socket.accept().use { client ->
                    val input = client.getInputStream().bufferedReader()
                    val head = generateSequence { input.readLine()?.takeIf(String::isNotEmpty) }.toList()
                    val length = head.firstOrNull { it.startsWith("Content-Length:", true) }?.substringAfter(':')?.trim()?.toInt() ?: 0
                    val body = CharArray(length).also { var n = 0; while (n < length) n += input.read(it, n, length - n) }
                    requests += Request(head.first(), head.drop(1).joinToString("\n"), String(body))
                    client.getOutputStream().write("HTTP/1.1 $status X\r\nContent-Type: application/json\r\nContent-Length: ${json.length}\r\nConnection: close\r\n\r\n$json".toByteArray())
                }
            }
            runBlocking { block("http://127.0.0.1:${socket.localPort}") }
            worker.join(6_000)
        }
        return requests
    }

    private val noSensor = object : GlucoseRepository {
        override val snapshots = flowOf(GlucoseSnapshot())
        override suspend fun history(fromMs: Long) = emptyList<GlucoseReading>()
    }

    private suspend fun <T> hub(settings: Settings = Settings(), body: suspend (GlucoseHub) -> T): T {
        val scope = CoroutineScope(Dispatchers.Default)
        return try {
            body(GlucoseHub(scope, noSensor, HttpNivelaServer(), MutableStateFlow(settings)) { NOW })
        } finally {
            scope.cancel()
        }
    }

    private val redeemed = """{"ok":true,"deviceId":"dev_1","deviceToken":"niv_dev_abc","label":"Pixel 9","role":"phone","room":"","createdAt":"2025-12-29T00:00:00Z"}"""
    private val empty = """{"entries":[],"latest":null}"""

    @Test
    fun `canjea el codigo, guarda la clave y comprueba la conexion con ella`() {
        var saved: ServerConfig? = null
        var result: PairResult? = null
        var url = ""
        val (redeem, check) = answering(200 to redeemed, 200 to empty) {
            url = it
            result = hub { hub -> hub.pair(PairCode(it, "ES5XPY"), "Pixel 9") { config -> saved = config } }
        }
        assertEquals("POST /api/nivela/devices/redeem HTTP/1.1", redeem.line)
        val body = JSONObject(redeem.body)
        assertEquals(listOf("ES5XPY", "Pixel 9", ""), listOf("code", "label", "room").map(body::getString))
        assertFalse("todavía no hay clave que mandar", redeem.headers.contains("api-secret"))
        assertTrue(check.line.startsWith("GET /api/nivela/overview?hours=1 "))
        assertTrue(check.headers.contains("api-secret: niv_dev_abc"))
        assertEquals(ServerConfig(url, "niv_dev_abc"), saved)
        assertTrue(result!!.paired)
        assertNull(result!!.problem)
    }

    @Test
    fun `un codigo caducado no guarda nada`() {
        var saved: ServerConfig? = null
        for ((answer, problem) in listOf(
            (401 to """{"error":"invalid, used, or expired pair code"}""") to ServerProblem.BadCode,
            (200 to """{"ok":true}""") to ServerProblem.NotNivela,
            (404 to "{}") to ServerProblem.NotNivela,
        )) answering(answer) {
            val result = hub { hub -> hub.pair(PairCode(it, "ES5XPY"), "x") { config -> saved = config } }
            assertFalse(result.paired)
            assertEquals(problem, result.problem)
        }
        assertNull(saved)
    }

    @Test
    fun `si falla la comprobacion la clave ya canjeada no se pierde`() {
        var saved: ServerConfig? = null
        answering(200 to redeemed, 500 to "{}") {
            val result = hub { hub -> hub.pair(PairCode(it, "ES5XPY"), "x") { config -> saved = config } }
            assertTrue(result.paired)
            assertEquals(ServerProblem.Failed, result.problem)
        }
        assertEquals("niv_dev_abc", saved!!.secret)
    }

    @Test
    fun `pide 30 dias de lecturas y registros, y no los vuelve a descargar enseguida`() {
        val day = 24 * 3_600_000L
        val entries = """{"fromMs":1,"entries":[{"date":${NOW - 29 * day},"sgv":120,"device":null,"rssi":-50},{"date":${NOW - day},"sgv":98.5,"extra":{"a":[1]}},{"date":5,"sgv":0}],"count":3}"""
        val treatments = """[{"_id":"a","timestamp":${NOW - 20 * day},"carbs":45}]"""
        val (first, second) = answering(200 to entries, 200 to treatments) { url ->
            hub(Settings(server = ServerConfig(url, "x"))) { hub ->
                repeat(2) { assertEquals(listOf(120.0, 98.5), hub.history(30).map { it.mgdl }) }
                assertEquals(45.0, hub.serverEvents.value.single().amount!!, 0.0)
            }
        }
        assertTrue(first.line, first.line.contains("/entries?days=30&hours=336&limit=100000 "))
        assertTrue(second.line, second.line.contains("/treatments?hours=720&count=1000 "))
    }

    @Test
    fun `pide las lecturas y los registros de unas fechas y descarta lo de fuera`() {
        // Un servidor sin actualizar no entiende las fechas de los registros y manda los últimos 30 días
        val (first, second) = answering(
            200 to """{"entries":[{"date":999,"sgv":90},{"date":1000,"sgv":100},{"date":2000,"sgv":110}]}""",
            200 to """[{"_id":"a","timestamp":1500,"carbs":45},{"_id":"b","timestamp":2500,"carbs":10}]""",
        ) { url ->
            val server = ServerConfig(url, "")
            assertEquals(listOf(100.0), HttpNivelaServer().readings(server, 1000, 2000).map { it.mgdl })
            assertEquals(listOf("a"), HttpNivelaServer().events(server, 1000, 2000).map { it.id })
        }
        assertTrue(first.line, first.line.contains("/entries?from=1000&to=1999&hours=336&limit=100000 "))
        assertTrue(second.line, second.line.contains("/treatments?from=1000&to=1999&hours=720&count=10000 "))
    }

    @Test
    fun `una comida con su insulina en un solo registro cuenta como dos`() {
        val both = """{"_id":"a","timestamp":1500,"carbs":45,"insulin":4.5,"notes":"Pan"}"""
        val rest = """{"_id":"b","timestamp":1600,"carbs":0,"insulin":2},{"_id":"c","timestamp":1700,"carbs":10,"insulin":0}"""
        val expected = listOf(
            DiaryEvent("a", 1500, EventKind.Carbs, 45.0, "Pan"), DiaryEvent("a-insulin", 1500, EventKind.Insulin, 4.5),
            DiaryEvent("b", 1600, EventKind.Insulin, 2.0), DiaryEvent("c", 1700, EventKind.Carbs, 10.0),
        )
        answering(200 to "[$both,$rest]", 200 to """{"entries":[],"treatments":[$both,$rest]}""") { url ->
            val server = ServerConfig(url, "")
            assertEquals(expected, HttpNivelaServer().events(server, 1000, 2000))
            assertEquals(expected, HttpNivelaServer().overview(server, 1).events)
        }
    }

    @Test
    fun `sin registros o con una respuesta ajena`() {
        answering(200 to """{"entries":[{"date":5,"sgv":90}]}""", 404 to "{}") { url ->
            val past = HttpNivelaServer().history(ServerConfig(url, ""), 30)
            assertEquals(1, past.readings.size)
            assertTrue(past.events.isEmpty())
        }
        for (body in listOf("""{"ok":true}""", "[]", "hola", """{"entries":[{"date":5,""")) answering(200 to body) { url ->
            val failure = runCatching { HttpNivelaServer().history(ServerConfig(url, ""), 30) }.exceptionOrNull()
            assertTrue("$body: $failure", failure is dev.dawnt.nivela.data.ServerException)
        }
    }

    @Test
    fun `el CSV va en orden, en hora local y sin formulas`() {
        val csv = reportCsv(
            listOf(GlucoseReading(0, 120.0), GlucoseReading(600_000, 180.2)),
            listOf(
                DiaryEvent("1", 300_000, EventKind.Carbs, 20.0, "Pan, \"dulce\""), DiaryEvent("2", 900_000, EventKind.Note, null, "=HYPERLINK(1)"),
                DiaryEvent("3", 960_000, EventKind.Fingerstick, 180.182),
            ),
            GlucoseUnit.MmolL, listOf("Fecha", "Hora", "Tipo", "Valor", "Unidad", "Nota"), { it?.name ?: "Sensor" }, { if (it == EventKind.Carbs) "g" else "" },
            TimeZone.getTimeZone("UTC"),
        )
        assertEquals(
            listOf(
                "\uFEFFFecha,Hora,Tipo,Valor,Unidad,Nota", "1970-01-01,00:00:00,Sensor,6.7,mmol/L,", "1970-01-01,00:05:00,Carbs,20,g,\"Pan, \"\"dulce\"\"\"",
                "1970-01-01,00:10:00,Sensor,10.0,mmol/L,", "1970-01-01,00:15:00,Note,,,'=HYPERLINK(1)", "1970-01-01,00:16:00,Fingerstick,10.0,,", "",
            ),
            csv.split("\r\n"),
        )
    }

    @Test
    fun `el archivo de Nightscout lleva las lecturas y el diario`() {
        val file = JSONObject(reportNightscout(
            listOf(GlucoseReading(600_000, 120.4), GlucoseReading(900_000, 180.6)),
            listOf(DiaryEvent("2", 900_000, EventKind.Fingerstick, 110.0), DiaryEvent("1", 300_000, EventKind.Carbs, 20.0, "Pan")), 1_000_000,
        ))
        val entries = file.getJSONArray("entries")
        assertEquals(listOf(120, 181), List(entries.length()) { entries.getJSONObject(it).getInt("sgv") })
        assertEquals("1970-01-01T00:10:00.000Z", entries.getJSONObject(0).getString("dateString"))
        val (carbs, finger) = file.getJSONArray("treatments").let { it.getJSONObject(0) to it.getJSONObject(1) }
        assertEquals(20.0, carbs.getDouble("carbs"), 0.0)
        assertEquals("Pan", carbs.getString("notes"))
        assertEquals("BG Check", finger.getString("eventType"))
        assertEquals(110.0, finger.getDouble("glucose"), 0.0)
    }
}
