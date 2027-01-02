// SPDX-License-Identifier: GPL-3.0-or-later
package dev.dawnt.nivela

import android.app.Application
import dev.dawnt.nivela.data.Calibration
import dev.dawnt.nivela.data.EngineSource
import dev.dawnt.nivela.data.EngineTrial
import dev.dawnt.nivela.data.SensorCalibration
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import tk.glucodata.AidexXTap
import uniffi.nivela_core.AidexState
import uniffi.nivela_core.StoredReading
import uniffi.nivela_core.StoredSensor
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder

private const val NAME = "x22000DEMO1"

/** Un motor con un sensor puesto y otro terminado. */
private class FakeEngine : EngineSource {
    val start = System.currentTimeMillis() / 1000 - 6_000
    val values = mutableListOf(0, 100, 101, 102)
    var bias = 0
    var tap: AidexXTap? = null
    override var ready = true

    override fun active() = listOf(1L)
    override fun all() = listOf(1L, 2L)
    override fun stored(sensor: Long) = StoredSensor(if (sensor == 1L) NAME else "x22000DEMO0", 0x50, start)
    override fun count(sensor: Long) = values.size
    override fun raw(sensor: Long, from: Int): ByteArray {
        val buffer = ByteBuffer.allocate(20 * maxOf(values.size - from, 0)).order(ByteOrder.LITTLE_ENDIAN)
        for (i in from until values.size) buffer.putInt((start + i * 60).toInt()).putInt(i).putInt(values[i]).putInt(3).putFloat(0.5f)
        return buffer.array()
    }
    override fun calibrations(sensors: List<Long>) =
        sensors.map { SensorCalibration(stored(it).name, false, if (it == 1L) listOf(Calibration((start + 90) * 1000, 1.0, 20.0)) else emptyList()) }
    override fun history(sensor: Long) =
        values.indices.filter { values[it] > 0 }.map { StoredReading(start + it * 60, values[it] + bias + if (it * 60 > 90) 20 else 0) }
    override fun aidexState(sensor: Long) =
        AidexState(NAME, ByteArray(16) { 7 }, start, 0, 0, true, values.size - 1, values.size - 1, values.size, emptyList())
    override fun listen(tap: AidexXTap?) { this.tap = tap }
}

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [35])
class EngineTrialTest {
    @get:Rule val folder = TemporaryFolder()
    private val scope = CoroutineScope(Job() + Dispatchers.Main.immediate)
    private val on = MutableStateFlow(true)
    private val engine = FakeEngine()
    private lateinit var trial: EngineTrial

    @Before fun start() { trial = EngineTrial(File(folder.root, "readings.db"), scope, on, engine) }
    @After fun stop() = scope.cancel()

    private fun until(what: String, condition: () -> Boolean) {
        val limit = System.currentTimeMillis() + 10_000
        while (!condition()) {
            assertTrue(what, System.currentTimeMillis() < limit)
            shadowOf(android.os.Looper.getMainLooper()).idle()
            Thread.sleep(5)
        }
    }

    private fun checked(what: String, condition: () -> Boolean) = until(what) { trial.check(); condition() }

    @Test
    fun `copia todos los sensores y salen igual que en el motor`() {
        checked("la copia") { trial.state.value.copied == 6 }
        assertEquals(3 to 0, trial.state.value.run { copySame to copyDifferent })
        engine.values += 110
        trial.poke()
        checked("la lectura nueva") { trial.state.value.copySame == 4 }
        engine.bias = 1
        checked("la diferencia") { trial.state.value.copyDifferent == 4 }
        assertNull(trial.state.value.trial)
    }

    @Test
    fun `oye la conexion y cuenta lo que no coincide`() {
        until("el oido") { engine.tap != null }
        engine.tap!!.connected(NAME, 1, true)
        // Una clave ilegible: los dos cierran la conexion
        engine.tap!!.sessionKey(NAME, ByteArray(17), null)
        checked("la primera respuesta") { trial.state.value.trial?.answersSame == 1u }
        engine.tap!!.connected(NAME, 1, true)
        engine.tap!!.sessionKey(NAME, ByteArray(17), ByteArray(4))
        // El nuevo olvido su clave y el motor no: las dos cosas cuentan
        checked("las diferencias") { trial.state.value.trial?.answersDifferent == 2u }
    }

    @Test
    fun `al apagarlo deja de oir y al encenderlo cuenta desde cero`() {
        until("el oido") { engine.tap != null }
        engine.tap!!.connected(NAME, 1, true)
        checked("la cuenta") { trial.state.value.trial != null }
        on.value = false
        until("apagado") { engine.tap == null }
        on.value = true
        until("encendido") { engine.tap != null }
        checked("desde cero") { trial.state.value.run { trial == null && copied == 6 } }
        assertNotNull(engine.tap)
    }
}
