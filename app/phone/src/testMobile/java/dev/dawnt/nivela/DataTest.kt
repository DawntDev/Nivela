// SPDX-License-Identifier: GPL-3.0-or-later
package dev.dawnt.nivela

import android.app.Application
import dev.dawnt.nivela.alarm.ToneSynth
import dev.dawnt.nivela.data.GlucoseHub
import dev.dawnt.nivela.data.GlucoseRepository
import dev.dawnt.nivela.data.GlucoseSnapshot
import dev.dawnt.nivela.data.HttpNivelaServer
import dev.dawnt.nivela.data.MeshNode
import dev.dawnt.nivela.data.NodeUpdate
import dev.dawnt.nivela.data.NivelaServer
import dev.dawnt.nivela.data.Origin
import dev.dawnt.nivela.data.Overview
import dev.dawnt.nivela.data.PairCode
import dev.dawnt.nivela.data.Past
import dev.dawnt.nivela.data.SensorReadings
import dev.dawnt.nivela.data.ServerConfig
import dev.dawnt.nivela.data.ServerException
import dev.dawnt.nivela.data.ServerProblem
import dev.dawnt.nivela.data.isNewerVersion
import dev.dawnt.nivela.data.Settings
import dev.dawnt.nivela.data.SettingsStore
import dev.dawnt.nivela.data.ThemeChoice
import dev.dawnt.nivela.data.Tone
import dev.dawnt.nivela.data.choose
import dev.dawnt.nivela.data.decode
import dev.dawnt.nivela.data.encode
import dev.dawnt.nivela.data.hasRecentGap
import dev.dawnt.nivela.data.normalizeServerUrl
import dev.dawnt.nivela.data.ofSensor
import dev.dawnt.nivela.data.parseOverview
import dev.dawnt.nivela.data.parseTopology
import dev.dawnt.nivela.domain.DiaryEvent
import dev.dawnt.nivela.domain.EventKind
import dev.dawnt.nivela.domain.Day
import dev.dawnt.nivela.domain.recentDays
import dev.dawnt.nivela.domain.GlucoseReading
import dev.dawnt.nivela.domain.GlucoseUnit
import dev.dawnt.nivela.domain.TargetRange
import dev.dawnt.nivela.ui.MeshLedState
import dev.dawnt.nivela.ui.meshLedState
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.net.ServerSocket
import kotlin.concurrent.thread
import kotlin.math.abs

private const val NOW = 1_767_024_000_000L
private const val MINUTE = 60_000L

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [35])
class DataTest {
    private fun snapshot(ageMin: Long, mgdl: Double, origin: Origin = Origin.Phone, unit: GlucoseUnit = GlucoseUnit.MgDl) =
        GlucoseSnapshot(listOf(GlucoseReading(NOW - ageMin * MINUTE, mgdl)), unit = unit, origin = origin)

    @Test
    fun `manda el sensor de este telefono mientras este al dia`() {
        val home = snapshot(1, 90.0, Origin.Home)
        val fresh = snapshot(4, 120.0, unit = GlucoseUnit.MmolL)
        assertSame(fresh, choose(fresh, home, NOW))
        val atLimit = snapshot(5, 120.0, unit = GlucoseUnit.MmolL)
        assertSame(atLimit, choose(atLimit, home, NOW))
        val shown = choose(snapshot(6, 120.0, unit = GlucoseUnit.MmolL), home, NOW)!!
        assertEquals(Origin.Home, shown.origin)
        assertEquals("la unidad sigue siendo la de este teléfono", GlucoseUnit.MmolL, shown.unit)
        assertEquals(listOf(120.0, 90.0), shown.readings.map { it.mgdl })
        val old = snapshot(20, 120.0)
        assertSame(old, choose(old, snapshot(40, 90.0, Origin.Home), NOW))
        assertNull(choose(null, home, NOW))
    }

    @Test
    fun `tras 5 minutos sin datos o al reconectar tras un hueco pide al servidor de casa`() {
        val withGap = listOf(GlucoseReading(NOW - 12 * MINUTE, 130.0), GlucoseReading(NOW - MINUTE, 115.0))
        assertTrue(hasRecentGap(withGap, 5 * MINUTE, NOW - 60 * MINUTE))
        assertFalse(hasRecentGap(listOf(GlucoseReading(NOW - 4 * MINUTE, 120.0), GlucoseReading(NOW - MINUTE, 115.0)), 5 * MINUTE, NOW - 60 * MINUTE))

        val serverReadings = listOf(
            GlucoseReading(NOW - 12 * MINUTE, 130.0),
            GlucoseReading(NOW - 8 * MINUTE, 125.0),
            GlucoseReading(NOW - 6 * MINUTE, 120.0),
            GlucoseReading(NOW - MINUTE, 115.0),
        )
        val localRepo = object : GlucoseRepository {
            override val snapshots = flowOf(GlucoseSnapshot(withGap, sensor = "x22000DEMO1"))
            override suspend fun history(fromMs: Long) = withGap
        }
        runBlocking {
            val scope = CoroutineScope(Dispatchers.Default)
            try {
                withTimeout(10_000) {
                    val hub = GlucoseHub(scope, localRepo, FakeServer { Overview(serverReadings, emptyList(), -0.5f, "x22000DEMO1") }, MutableStateFlow(connected)) { NOW }
                    val shown = hub.snapshots.first { (it?.readings?.size ?: 0) >= 4 }!!
                    assertEquals(Origin.Phone, shown.origin)
                    assertEquals(listOf(130.0, 125.0, 120.0, 115.0), shown.readings.map { it.mgdl })
                }
            } finally {
                scope.cancel()
            }
        }
    }

    private class FakeServer(private val answer: () -> Overview) : NivelaServer {
        override suspend fun overview(server: ServerConfig, hours: Int) = answer()
        override suspend fun topology(server: ServerConfig) = emptyList<MeshNode>()
        override suspend fun history(server: ServerConfig, days: Int) = answer().let { Past(it.readings, it.events) }
        override suspend fun readings(server: ServerConfig, fromMs: Long, toMs: Long) = answer().readings.filter { it.timeMs in fromMs until toMs }.also { asked += fromMs to toMs }
        override suspend fun events(server: ServerConfig, fromMs: Long, toMs: Long) = answer().events
        override suspend fun redeem(pair: PairCode, label: String) = error("no se usa")

        /** Las fechas de lecturas que se pidieron. */
        val asked = mutableListOf<Pair<Long, Long>>()
    }

    private val noSensor = object : GlucoseRepository {
        override val snapshots = flowOf(GlucoseSnapshot())
        override suspend fun history(fromMs: Long) = emptyList<GlucoseReading>()
    }

    private fun <T> withHub(settings: Settings, server: NivelaServer, body: suspend (GlucoseHub) -> T): T = runBlocking {
        val scope = CoroutineScope(Dispatchers.Default)
        try {
            withTimeout(10_000) { body(GlucoseHub(scope, noSensor, server, MutableStateFlow(settings)) { NOW }) }
        } finally {
            scope.cancel()
        }
    }

    private val overview = Overview(listOf(GlucoseReading(NOW - MINUTE, 101.0)), emptyList(), 0f, "Libre 3")
    private val connected = Settings(server = ServerConfig("http://casa.lan", "x"))

    @Test
    fun `sin sensor cerca muestra los datos de casa`() = withHub(connected, FakeServer { overview }) { hub ->
        val shown = hub.snapshots.first { it?.readings?.isNotEmpty() == true }!!
        assertEquals(Origin.Home, shown.origin)
        assertEquals(101.0, shown.readings.last().mgdl, 0.0)
        assertTrue(hub.serverStatus.value.online)
    }

    @Test
    fun `con el espejo apagado no pregunta al servidor`() {
        var asked = false
        withHub(connected.copy(mirror = false), FakeServer { asked = true; overview }) { hub ->
            assertTrue(hub.snapshots.first { it != null }!!.readings.isEmpty())
            assertTrue(hub.history(14).isEmpty())
        }
        assertFalse(asked)
    }

    @Test
    fun `un servidor que falla se cuenta como problema y no como datos`() =
        withHub(connected, FakeServer { throw ServerException(ServerProblem.Unauthorized) }) { hub ->
            val watching = hub.snapshots.first { it != null }
            assertTrue(watching!!.readings.isEmpty())
            assertEquals(ServerProblem.Unauthorized, hub.serverStatus.first { it.problem != null }.problem)
        }

    private fun sensor(name: String, ageMin: Long, mgdl: Double, fromNode: Boolean = true) =
        SensorReadings(name, listOf(GlucoseReading(NOW - ageMin * MINUTE, mgdl)), -2.5f, fromNode)

    private fun stored(vararg sensors: SensorReadings) = Overview(emptyList(), emptyList(), null, null, sensors.toList())

    private fun phone(ageMin: Long, history: List<GlucoseReading> = emptyList()) = object : GlucoseRepository {
        override val snapshots = flowOf(snapshot(ageMin, 120.0).copy(sensor = "x22000DEMO1"))
        override suspend fun history(fromMs: Long) = history
    }

    private val self = flowOf<ServerConfig?>(ServerConfig("http://127.0.0.1:1", "x"))

    private fun <T> asServer(local: GlucoseRepository, server: NivelaServer, settings: Settings = Settings(), body: suspend (GlucoseHub) -> T): T = runBlocking {
        val scope = CoroutineScope(Dispatchers.Default)
        try {
            withTimeout(10_000) { body(GlucoseHub(scope, local, server, MutableStateFlow(settings), self) { NOW }) }
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun `como servidor usa las lecturas de los nodos si el telefono deja de leer`() =
        asServer(phone(8), FakeServer { stored(sensor("X22000demo1", 1, 61.0), sensor("xDEOTRO", 0, 250.0)) }) { hub ->
            val shown = hub.snapshots.first { it?.origin == Origin.Mesh }!!
            assertEquals(61.0, shown.readings.last().mgdl, 0.0)
            assertEquals(-2.5f, shown.mgdlPerMinute)
            assertNull("no cuenta como servidor de casa", hub.serverStatus.value.lastSyncMs)
        }

    @Test
    fun `nunca muestra el sensor de otra persona como propio`() {
        val other = stored(sensor("xDEOTRO", 1, 40.0))
        assertNull(ofSensor(other, "x22000DEMO1", null))
        assertEquals("sin sensor propio, el de la casa", 40.0, ofSensor(other, null, null)!!.readings.last().mgdl, 0.0)
        val two = stored(sensor("a", 3, 100.0), sensor("b", 1, 200.0))
        assertEquals("b", ofSensor(two, null, null)!!.sensor)
        assertEquals("no salta de uno a otro", "a", ofSensor(two, null, "a")!!.sensor)
        assertNull("lo que leyó este teléfono no viene de un nodo", ofSensor(stored(sensor("a", 1, 90.0, fromNode = false)), null, null))
    }

    @Test
    fun `con el sensor al dia manda el telefono y el nodo solo tapa huecos`() {
        val nodes = listOf(GlucoseReading(NOW - 30 * MINUTE, 90.0), GlucoseReading(NOW - MINUTE, 61.0))
        asServer(phone(6), FakeServer { stored(SensorReadings("x22000DEMO1", nodes, null, true)) }) { hub ->
            val shown = hub.snapshots.first { (it?.readings?.size ?: 0) > 1 }!!
            assertEquals(Origin.Phone, shown.origin)
            assertEquals(listOf(90.0, 120.0), shown.readings.map { it.mgdl })
            assertEquals("solo publica lo suyo", listOf(120.0), hub.own.first { it != null }!!.readings.map { it.mgdl })
        }
        val node = snapshot(1, 61.0, Origin.Mesh)
        val changed = snapshot(20, 120.0).copy(sensor = "nuevo")
        assertSame("cambió de sensor", changed, choose(changed, node.copy(sensor = "viejo"), NOW))
        assertEquals(Origin.Phone, choose(snapshot(7, 120.0), node, NOW)!!.origin)
        assertEquals(Origin.Mesh, choose(snapshot(8, 120.0), node, NOW)!!.origin)
    }

    @Test
    fun `con un servidor de casa no usa el de este telefono`() =
        asServer(phone(20), FakeServer { overview }, connected) { hub ->
            assertEquals(Origin.Home, hub.snapshots.first { it?.origin != Origin.Phone && it != null }!!.origin)
        }

    @Test
    fun `los nodos tapan los huecos del historial sin cambiar lo que leyo el telefono`() {
        val mine = listOf(GlucoseReading(NOW - 60 * MINUTE, 100.0), GlucoseReading(NOW - 20 * MINUTE, 110.0))
        val nodes = listOf(
            GlucoseReading(NOW - 60 * MINUTE + 10_000, 130.0), GlucoseReading(NOW - 40 * MINUTE, 105.0), GlucoseReading(NOW - 20 * MINUTE - 10_000, 140.0),
        )
        asServer(phone(20, mine), FakeServer { stored(SensorReadings("x22000DEMO1", nodes, null, true)) }) { hub ->
            assertEquals(listOf(100.0, 105.0, 110.0), hub.history(30).map { it.mgdl })
        }
    }

    private val dayMs = 24 * 60 * MINUTE
    private val lastDays = recentDays(NOW, 10)
    private fun every5(days: List<Day>, mgdl: Double) =
        days.flatMap { day -> (day.fromMs until day.toMs step 5 * MINUTE).map { GlucoseReading(it, mgdl) } }.filter { it.timeMs <= NOW }

    private fun holding(readings: List<GlucoseReading>) = object : GlucoseRepository {
        override val snapshots = flowOf(GlucoseSnapshot(readings.takeLast(12)))
        override suspend fun history(fromMs: Long) = readings.filter { it.timeMs >= fromMs }
    }

    private fun <T> reporting(local: GlucoseRepository, server: NivelaServer, settings: Settings = connected, body: suspend (GlucoseHub) -> T): T =
        runBlocking {
            val scope = CoroutineScope(Dispatchers.Default)
            try {
                withTimeout(10_000) { body(GlucoseHub(scope, local, server, MutableStateFlow(settings)) { NOW }) }
            } finally {
                scope.cancel()
            }
        }

    @Test
    fun `un reporte con todo en el telefono no pregunta al servidor`() {
        val server = FakeServer { Overview(every5(lastDays, 200.0), emptyList(), null, null) }
        reporting(holding(every5(lastDays, 100.0)), server) { hub ->
            val data = hub.period(lastDays.first().fromMs, lastDays.last().toMs)
            assertTrue(data.complete && data.readings.all { it.mgdl == 100.0 })
            assertEquals(every5(lastDays, 100.0).size, data.readings.size)
        }
        assertTrue(server.asked.toString(), server.asked.isEmpty())
    }

    @Test
    fun `a un reporte le faltan dias y solo pide esos, una vez`() {
        val meal = DiaryEvent("a", lastDays[1].fromMs, EventKind.Carbs, 45.0)
        val server = FakeServer { Overview(every5(lastDays, 200.0), listOf(meal), null, null) }
        reporting(holding(every5(lastDays.drop(3), 100.0)), server) { hub ->
            repeat(2) {
                val data = hub.period(lastDays.first().fromMs, lastDays.last().toMs)
                assertTrue(data.complete)
                assertEquals(every5(lastDays.take(3), 200.0).size, data.readings.count { it.mgdl == 200.0 })
                assertEquals(every5(lastDays.drop(3), 100.0).size, data.readings.count { it.mgdl == 100.0 })
                assertEquals(listOf(meal), data.events)
            }
        }
        assertEquals(listOf(lastDays[0].fromMs to lastDays[2].toMs), server.asked)
    }

    @Test
    fun `sin nada en el telefono el reporte sale del servidor`() {
        val server = FakeServer { Overview(every5(lastDays, 200.0), emptyList(), null, null) }
        reporting(noSensor, server) { hub -> assertEquals(every5(lastDays, 200.0), hub.period(lastDays.first().fromMs, NOW + 1).readings) }
        assertEquals(1, server.asked.size)
        // 70 días no caben en una petición con un sensor de cada minuto
        reporting(noSensor, server) { hub -> hub.period(NOW - 69 * dayMs, NOW) }
        assertEquals(1 + 3, server.asked.size)
    }

    @Test
    fun `si el servidor no responde el reporte lleva lo del telefono y avisa`() {
        val mine = every5(lastDays.drop(3), 100.0)
        reporting(holding(mine), FakeServer { throw ServerException(ServerProblem.Unreachable) }) { hub ->
            val data = hub.period(lastDays.first().fromMs, lastDays.last().toMs)
            assertFalse(data.complete)
            assertEquals(mine, data.readings)
        }
        reporting(holding(mine), FakeServer { error("no se pregunta") }, Settings()) { hub ->
            assertTrue("sin servidor no falta nada que pedir", hub.period(lastDays.first().fromMs, lastDays.last().toMs).complete)
        }
    }

    @Test
    fun `separa las lecturas de cada sensor`() {
        val parsed = parseOverview(
            """{"entries":[{"date":2000,"sgv":60,"sensorId":"a","nodeId":"pi","direction":"SingleDown"},{"date":1000,"sgv":70,"sensorId":"a","nodeId":"phone"},
            {"date":1500,"sgv":200,"sensorId":"b","nodeId":"phone","direction":"NONE"}],"latest":null}""",
        ).sensors.associateBy { it.sensor }
        assertEquals(listOf(70.0, 60.0), parsed.getValue("a").readings.map { it.mgdl })
        assertEquals(listOf(true, false), listOf("a", "b").map { parsed.getValue(it).fromNode })
        assertTrue(parsed.getValue("a").mgdlPerMinute!! < -2)
        assertNull(parsed.getValue("b").mgdlPerMinute)
    }

    @Test
    fun `lee la respuesta del servidor`() {
        val parsed = parseOverview(
            """{"entries":[{"date":2000,"sgv":120},{"date":1000,"sgv":110},{"date":2000,"sgv":120},{"date":3000,"sgv":0}],
            "latest":{"date":2000,"sgv":120,"direction":"SingleDown","device":"Libre 3"},
            "treatments":[{"_id":"a","timestamp":1500,"eventType":"Meal Bolus","carbs":45,"notes":"Comida"},{"_id":"b"}]}""",
        )
        assertEquals(listOf(110.0, 120.0), parsed.readings.map { it.mgdl })
        assertEquals("Libre 3", parsed.sensor)
        assertTrue(parsed.mgdlPerMinute!! < -2)
        assertEquals(listOf(DiaryEvent("a", 1500, EventKind.Carbs, 45.0, "Comida")), parsed.events)
        assertTrue(runCatching { parseOverview("""{"ok":true}""") }.isFailure)
        assertTrue(parseOverview("""{"entries":[],"latest":null}""").readings.isEmpty())
    }

    @Test
    fun `lee los nodos con el lider y los apagados al final`() {
        val nodes = parseTopology(
            """{"nodes":[{"nodeId":"d","name":"cocina","online":false,"ageSeconds":720,"platform":"esp32"},
            {"nodeId":"b","name":"laptop","room":"Oficina","platform":"windows-x86_64","online":true,"ageSeconds":4,"lastRssi":-70},
            {"nodeId":"a","name":"pi","room":"Recámara","platform":"linux-rpi","online":true,"ageSeconds":3,"lastRssi":-54,
            "version":"0.2.1","capabilities":"passive,update","task":{"id":"t","type":"update","status":"done","detail":"up_to_date"}}],
            "sensors":[{"activeLease":null,"recommendedNodeId":"a"}]}""",
        )
        assertEquals(listOf("Recámara", "Oficina", "cocina"), nodes.map { it.name })
        assertEquals(listOf(true, false, false), nodes.map { it.leader })
        assertEquals(listOf("Raspberry Pi", "Windows", "ESP32"), nodes.map { it.platform })
        assertEquals(listOf("0.2.1", null, null), nodes.map { it.version })
        assertEquals(listOf(true, false, false), nodes.map { it.canUpdate })
        assertEquals(listOf(NodeUpdate.UpToDate, null, null), nodes.map { it.update })
        assertTrue(isNewerVersion("0.2.2", "0.2.1"))
        assertFalse(isNewerVersion("0.2.2", "0.2.2"))
        assertFalse(isNewerVersion("0.2.1", "0.2.2"))
    }

    @Test
    fun `un nodo encendido que no oye el sensor no se hace pasar por uno que manda datos`() {
        fun node(extra: String) =
            parseTopology("""{"nodes":[{"nodeId":"pc","online":true,"ageSeconds":5,"lastRssi":-93$extra}],"sensors":[]}""").single()
        val deaf = node(""","sensorAgeSeconds":148000""")
        assertEquals(MeshLedState.Deaf, meshLedState(deaf))
        assertEquals(null, deaf.rssi)
        assertEquals(148_000L, deaf.sensorAgeSeconds)
        assertEquals(MeshLedState.Deaf, meshLedState(node(""","sensorAgeSeconds":null""")))
        val hearing = node(""","sensorAgeSeconds":60""")
        assertEquals(MeshLedState.Sending, meshLedState(hearing))
        assertEquals(-93, hearing.rssi)
        // Servidor anterior: no dice si oye, así que tampoco se acusa al nodo
        assertEquals(MeshLedState.Online, meshLedState(node("")))
        assertEquals(MeshLedState.Offline, meshLedState(deaf.copy(online = false)))
        // Recién encendido aún no ha tenido tiempo de oírlo
        val fresh = node(""","sensorAgeSeconds":148000,"uptimeSecs":40""")
        assertEquals(MeshLedState.Online, meshLedState(fresh))
        assertEquals(null, fresh.rssi)
        assertEquals(MeshLedState.Deaf, meshLedState(node(""","sensorAgeSeconds":148000,"uptimeSecs":400""")))
        // Una placa que se reinicia porque se quedó sin Bluetooth sigue sorda aunque acabe de encender
        val stopped = node(""","sensorAgeSeconds":148000,"uptimeSecs":40,"bluetoothAgeSeconds":300""")
        assertTrue(stopped.bluetoothStopped)
        assertEquals(MeshLedState.Deaf, meshLedState(stopped))
        assertFalse(node(""","sensorAgeSeconds":148000,"bluetoothAgeSeconds":2""").bluetoothStopped)
        assertFalse(deaf.bluetoothStopped)
    }

    @Test
    fun `una actualizacion fallida no pinta de amarillo a un nodo que manda datos`() {
        val node = parseTopology(
            """{"nodes":[{"nodeId":"pc","online":true,"ageSeconds":5,"lastRssi":-70,"sensorAgeSeconds":7,"uptimeSecs":1392,
            "task":{"id":"t","type":"update","status":"failed","detail":"installer"}}],"sensors":[]}""",
        ).single()
        assertEquals(NodeUpdate.Failed, node.update)
        assertEquals(MeshLedState.Sending, meshLedState(node))
        assertEquals(MeshLedState.Warning, meshLedState(node.copy(ageSeconds = 60)))
    }

    /** Un servidor de verdad, de una sola respuesta. Devuelve la petición que recibió. */
    private fun answering(response: String, body: suspend (ServerConfig) -> Unit): String {
        var request = ""
        ServerSocket(0).use { socket ->
            val worker = thread {
                socket.accept().use { client ->
                    val input = client.getInputStream().bufferedReader()
                    request = generateSequence { input.readLine()?.takeIf(String::isNotEmpty) }.joinToString("\n")
                    client.getOutputStream().write(response.toByteArray())
                }
            }
            runBlocking { body(ServerConfig("http://127.0.0.1:${socket.localPort}", "secreta")) }
            worker.join(5_000)
        }
        return request
    }

    private fun problemOf(response: String): ServerProblem? {
        var problem: ServerProblem? = null
        answering(response) { config ->
            problem = (runCatching { HttpNivelaServer().overview(config, 1) }.exceptionOrNull() as? ServerException)?.problem
        }
        return problem
    }

    @Test
    fun `pide con la clave y distingue cada fallo`() {
        val json = """{"entries":[],"latest":null}"""
        val request = answering("HTTP/1.1 200 OK\r\nContent-Type: application/json\r\nContent-Length: ${json.length}\r\nConnection: close\r\n\r\n$json") {
            assertTrue(HttpNivelaServer().overview(it, 24).readings.isEmpty())
        }
        assertTrue(request.startsWith("GET /api/nivela/overview?hours=24 "))
        assertTrue(request.contains("api-secret: secreta"))
        val end = "Content-Length: 0\r\nConnection: close\r\n\r\n"
        assertEquals(ServerProblem.Unauthorized, problemOf("HTTP/1.1 401 Unauthorized\r\n$end"))
        assertEquals(ServerProblem.NotNivela, problemOf("HTTP/1.1 302 Found\r\nLocation: http://127.0.0.1:1/\r\n$end"))
        assertEquals(ServerProblem.NotNivela, problemOf("HTTP/1.1 200 OK\r\nContent-Type: text/html\r\n$end"))
        assertEquals(ServerProblem.Failed, problemOf("HTTP/1.1 500 Error\r\n$end"))
    }

    @Test
    fun `completa la direccion del servidor sin mandar la clave en claro por internet`() {
        assertEquals("http://192.168.1.20:8080", normalizeServerUrl(" 192.168.1.20:8080/ "))
        assertEquals("http://casa.local", normalizeServerUrl("casa.local"))
        assertEquals("https://nivela.example.com", normalizeServerUrl("nivela.example.com"))
        assertEquals("http://nivela.example.com", normalizeServerUrl("http://nivela.example.com"))
        for (bad in listOf("", "  ", "ftp://casa", "con espacio.com", "http://", "https://u:p@casa.com", "casa.com?x=1")) assertNull(bad, normalizeServerUrl(bad))
    }

    @Test
    fun `los registros sobreviven a guardarse`() {
        val events = listOf(
            DiaryEvent("1", 5, EventKind.Insulin, 4.5, "Rápida"), DiaryEvent("2", 6, EventKind.Note, null, "con \"comillas\""), DiaryEvent("3", 7, EventKind.Carbs, 20.0),
        )
        assertEquals(events, decode(encode(events)))
    }

    @Test
    fun `los ajustes se guardan y se respeta el tema de la version anterior`() {
        val app = RuntimeEnvironment.getApplication()
        app.getSharedPreferences("nivela", 0).edit().putBoolean("dark", true).commit()
        val store = SettingsStore(app)
        assertEquals(ThemeChoice.Midnight, store.settings.value.theme)
        store.update { it.copy(theme = ThemeChoice.System, range = TargetRange(75, 150), tone = Tone.Siren, server = ServerConfig("http://a", "b"), chartHours = 12, welcomed = true) }
        val again = SettingsStore(app).settings.value
        assertEquals(store.settings.value, again)
        assertEquals(12, again.chartHours)
        assertTrue(again.welcomed)
        assertTrue(again.embeddedSecret.length >= 12)
        assertFalse("la clave no se imprime", ServerConfig("http://a", "secreta").toString().contains("secreta"))
        app.getSharedPreferences("nivela", 0).edit().putInt("chart.hours", 99).commit()
        assertEquals(6, SettingsStore(app).settings.value.chartHours)
    }

    @Test
    fun `cada tono suena fuerte y se repite sin chasquidos`() {
        for (tone in Tone.entries) {
            val samples = ToneSynth.loop(tone)
            assertTrue("$tone dura menos de lo previsto", samples.size > ToneSynth.SAMPLE_RATE / 2)
            assertTrue("$tone es muy débil", samples.maxOf { abs(it.toInt()) } > Short.MAX_VALUE / 3)
            assertTrue("$tone hace clic al repetirse", abs(samples.first() - samples.last()) < 600)
        }
    }

    @Test
    fun trustedWifiTurnsOffEmbeddedServerOutsideSafeNetworks() {
        // Sin redes guardadas: no restringe
        assertTrue(dev.dawnt.nivela.data.isWifiTrusted(emptyList(), dev.dawnt.nivela.data.WifiState(onWifi = false, ssid = null)))

        // Con redes seguras configuradas: solo permite coincidencia exacta (sin distinguir mayúsculas)
        val trusted = listOf("Casa-5G", "Oficina")
        assertTrue(dev.dawnt.nivela.data.isWifiTrusted(trusted, dev.dawnt.nivela.data.WifiState(onWifi = true, ssid = "casa-5g")))
        assertTrue(dev.dawnt.nivela.data.isWifiTrusted(trusted, dev.dawnt.nivela.data.WifiState(onWifi = true, ssid = "Oficina")))
        assertFalse(dev.dawnt.nivela.data.isWifiTrusted(trusted, dev.dawnt.nivela.data.WifiState(onWifi = true, ssid = "CafePublico")))
        assertFalse(dev.dawnt.nivela.data.isWifiTrusted(trusted, dev.dawnt.nivela.data.WifiState(onWifi = false, ssid = "Casa-5G")))
        assertFalse(dev.dawnt.nivela.data.isWifiTrusted(trusted, dev.dawnt.nivela.data.WifiState(onWifi = true, ssid = null)))

        // Limpieza de SSID con comillas o desconocido de Android
        assertEquals("Casa-5G", dev.dawnt.nivela.data.sanitizeSsid("\"Casa-5G\""))
        assertNull(dev.dawnt.nivela.data.sanitizeSsid("<unknown ssid>"))
        assertNull(dev.dawnt.nivela.data.sanitizeSsid(""))
    }

    @Test
    fun masterSecretFromOlderVersionsIsErased() {
        val app = RuntimeEnvironment.getApplication()
        SettingsStore(app).update { it.copy(server = ServerConfig("https://a.example.com", "niv_dev_1")) }
        val prefs = app.getSharedPreferences("nivela", android.content.Context.MODE_PRIVATE)
        prefs.edit().putString("server.adminSecret", "maestro").commit()

        assertEquals("niv_dev_1", SettingsStore(app).settings.value.server!!.secret)
        assertEquals(false, prefs.contains("server.adminSecret"))
    }

    @Test
    fun pushEntriesMatchesPhoneTrendInsteadOfOneMinuteJump() {
        val base = 1_798_579_000_000L
        // Sensor 1 min: último salto +5 en 1 min, pero en 5 min subió +7 (+1.4 mg/dL/min -> FortyFiveUp)
        val context = listOf(99.0, 100.0, 101.0, 102.0, 101.0, 106.0).mapIndexed { i, v ->
            GlucoseReading(base + i * 60_000L, v)
        }
        val latestOnly = listOf(context.last())
        val payload = dev.dawnt.nivela.data.buildPushEntriesPayload(
            readings = latestOnly,
            sensor = "x22000DEMO1",
            latestMgdlPerMinute = 1.4f,
            contextReadings = context,
        )
        assertEquals(1, payload.length())
        val item = payload.getJSONObject(0)
        assertEquals("FortyFiveUp", item.getString("direction"))
        assertEquals(7.0, item.getDouble("delta"), 0.01)

        // Sin pendiente del motor ni contexto previo en el lote -> "NONE" para que el backend use su historial
        val solo = dev.dawnt.nivela.data.buildPushEntriesPayload(
            readings = latestOnly,
            sensor = "x22000DEMO1",
            latestMgdlPerMinute = null,
            contextReadings = latestOnly,
        )
        assertEquals("NONE", solo.getJSONObject(0).getString("direction"))
    }

    @Test
    fun `al servidor sube la misma flecha que se ve`() {
        val bump = listOf(258, 258, 258, 258, 257, 257, 255, 252, 246, 244, 246, 256, 262, 264, 264, 264)
            .mapIndexed { i, v -> GlucoseReading(NOW + i * 60_000L, v.toDouble()) }
        val sent = dev.dawnt.nivela.data.buildPushEntriesPayload(bump.takeLast(1), "x22000DEMO1", 3.6f, bump)
        assertEquals("FortyFiveUp", sent.getJSONObject(0).getString("direction"))
    }

    @Test
    fun pendingReadingsIncludesBackfilledGapsAfterNewerPointWasUploaded() {
        val base = 1_798_580_000_000L
        val uploaded = mutableSetOf<Long>()
        // 1) Se suben lecturas antes del corte (min 0 y 1)
        val before = listOf(GlucoseReading(base, 95.0), GlucoseReading(base + 60_000L, 96.0))
        val p1 = dev.dawnt.nivela.data.pendingReadingsToUpload(before, uploaded, base - 3_600_000L)
        assertEquals(2, p1.size)
        uploaded.addAll(p1.map { it.timeMs })

        // 2) Al volver a rango llega primero la lectura en vivo (min 30) y se sube
        val liveOnly = before + GlucoseReading(base + 30 * 60_000L, 163.0)
        val p2 = dev.dawnt.nivela.data.pendingReadingsToUpload(liveOnly, uploaded, base - 3_600_000L)
        assertEquals(listOf(base + 30 * 60_000L), p2.map { it.timeMs })
        uploaded.addAll(p2.map { it.timeMs })

        // 3) Segundos después el sensor descarga el historial faltante (min 15 y 20): deben subirse aunque sean menores a min 30
        val withBackfill = listOf(
            GlucoseReading(base, 95.0),
            GlucoseReading(base + 60_000L, 96.0),
            GlucoseReading(base + 15 * 60_000L, 120.0),
            GlucoseReading(base + 20 * 60_000L, 140.0),
            GlucoseReading(base + 30 * 60_000L, 163.0),
        )
        val p3 = dev.dawnt.nivela.data.pendingReadingsToUpload(withBackfill, uploaded, base - 3_600_000L)
        assertEquals(listOf(base + 15 * 60_000L, base + 20 * 60_000L), p3.map { it.timeMs })
    }
}
