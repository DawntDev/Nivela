// SPDX-License-Identifier: GPL-3.0-or-later
package dev.dawnt.nivela

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import dev.dawnt.nivela.data.Calibration
import dev.dawnt.nivela.data.EmbeddedServerStatus
import dev.dawnt.nivela.data.HttpNivelaServer
import dev.dawnt.nivela.data.PairCode
import dev.dawnt.nivela.data.RustEmbeddedServer
import dev.dawnt.nivela.data.SensorCalibration
import dev.dawnt.nivela.data.ServerConfig
import dev.dawnt.nivela.data.ServerSync
import dev.dawnt.nivela.data.SettingsStore
import dev.dawnt.nivela.data.SharedForecast
import dev.dawnt.nivela.domain.TargetRange
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import java.net.HttpURLConnection
import java.net.URL

/** Con el servidor de verdad del teléfono, en Rust: su contrato es el mismo que el del servidor de casa. */
@RunWith(RobolectricTestRunner::class)
class ServerSyncTest {
    private val context = ApplicationProvider.getApplicationContext<Context>()
    private val embedded = RustEmbeddedServer.createOrFallback()
    private val client = HttpNivelaServer()
    private val settings = SettingsStore(context)

    private val server: ServerConfig by lazy {
        embedded.start(port = 0, secret = "clave", range = TargetRange.Standard)
        ServerConfig("http://127.0.0.1:${(embedded.status.value as EmbeddedServerStatus.Running).port}", "clave")
    }

    @After
    fun stop() = embedded.stop()

    private fun synced(calibrations: List<SensorCalibration> = emptyList(), body: suspend () -> Unit) = runBlocking {
        val sync = ServerSync(client, settings, { calibrations }) { 50 }
        val job = launch(Dispatchers.Default) { sync.run(flowOf(server)) }
        try {
            withTimeout(10_000) { body() }
        } finally {
            job.cancelAndJoin()
        }
    }

    private suspend fun until(condition: suspend () -> Boolean) {
        while (!condition()) delay(20)
    }

    /** Lo que pregunta un teléfono que nunca lo tocó: no cambia nada. */
    private suspend fun kept() = client.shareForecast(server, SharedForecast(false, 0))

    @Test
    fun `turning it on in the phone or in the server changes both`() = synced {
        settings.update { it.copy(personalForecast = true) }
        until { kept().personal }
        assertEquals(settings.settings.value.personalForecastMs, kept().changedMs)

        // Otro equipo lo apaga
        client.shareForecast(server, SharedForecast(false, kept().changedMs + 1))
        until { !settings.settings.value.personalForecast }

        // Y aquí se vuelve a encender, aunque este reloj fuera atrasado
        settings.update { it.copy(personalForecast = true) }
        until { kept().personal }
        assertTrue(settings.settings.value.personalForecast)
    }

    @Test
    fun `turning it on in the server turns on the chart forecast too`() {
        settings.update { it.copy(forecast = false) }
        settings.adopt(SharedForecast(true, 5), instead = SharedForecast(false, 0))
        assertEquals(true to true, settings.settings.value.run { forecast to personalForecast })
    }

    @Test
    fun `a tap while the server answers is not lost`() {
        val asked = SharedForecast(false, 0)
        settings.update { it.copy(personalForecast = true) }
        settings.adopt(SharedForecast(false, 5), instead = asked)
        assertTrue(settings.settings.value.personalForecast)
    }

    @Test
    fun `what a node reads takes the calibration of the phone`() {
        val now = System.currentTimeMillis()
        // El valor que da la cuenta del motor: 2 / (1 + e^(2,3148e-6 · 432000)) = 0,5379 a los cinco días
        val calibration = SensorCalibration("X22000DEMO1", past = false, points = listOf(Calibration(now - 5 * 86_400_000L, 1.2, 10.0)))
        synced(listOf(calibration)) {
            val code = client.createMeshPairCode(server, "pi", "")
            val node = client.redeem(PairCode(server.url, code.code), "pi")
            val body = """{"nodeId":"pi","entries":[{"sgv":100,"date":$now,"sensorId":"x22000DEMO1"}]}"""
            (URL("${server.url}/api/nivela/mesh/ingest").openConnection() as HttpURLConnection).run {
                requestMethod = "POST"
                doOutput = true
                setRequestProperty("api-secret", node)
                outputStream.use { it.write(body.toByteArray()) }
                assertEquals(200, responseCode)
            }
            until { client.overview(server, 1).readings.lastOrNull()?.mgdl == 116.0 }
        }
    }
}
