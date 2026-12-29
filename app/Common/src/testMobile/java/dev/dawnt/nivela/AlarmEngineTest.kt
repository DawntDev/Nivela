// SPDX-License-Identifier: GPL-3.0-or-later
package dev.dawnt.nivela

import android.app.Application
import android.os.Looper
import dev.dawnt.nivela.alarm.Alarm
import dev.dawnt.nivela.alarm.AlarmOutput
import dev.dawnt.nivela.alarm.AlarmState
import dev.dawnt.nivela.alarm.NivelaAlarmEngine
import dev.dawnt.nivela.data.GlucoseSnapshot
import dev.dawnt.nivela.data.Settings
import dev.dawnt.nivela.data.Tone
import dev.dawnt.nivela.domain.AlarmSwitches
import dev.dawnt.nivela.domain.GlucoseReading
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.time.Duration

private const val MINUTE = 60_000L

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [35])
class AlarmEngineTest {
    private var now = 1_767_024_000_000L
    private val log = mutableListOf<String>()
    private val settings = MutableStateFlow(Settings())
    private val output = object : AlarmOutput {
        override fun ring(alarm: Alarm, tone: Tone) { log += alarm.kind.name }
        override fun hush() { log += "hush" }
    }

    private fun engine() = NivelaAlarmEngine(RuntimeEnvironment.getApplication(), settings, output) { now }
    private val engine = engine()
    private fun NivelaAlarmEngine.reading(mgdl: Double) = onSnapshot(GlucoseSnapshot(listOf(GlucoseReading(now, mgdl))))

    @Test
    fun `suena una vez y calla sola al recuperarse`() {
        engine.reading(65.0)
        engine.reading(64.0)
        assertEquals(listOf("Low"), log)
        assertEquals(64.0, (engine.state.value as AlarmState.Ringing).alarm.mgdl, 0.0)
        engine.reading(75.0)
        assertEquals(listOf("Low", "hush"), log)
        assertEquals(AlarmState.Quiet, engine.state.value)
    }

    @Test
    fun `una baja que empeora vuelve a sonar como urgente`() {
        engine.reading(60.0)
        engine.reading(52.0)
        assertEquals(listOf("Low", "Urgent"), log)
    }

    @Test
    fun `silenciar pausa quince minutos aunque la app se reinicie`() {
        engine.reading(60.0)
        engine.silence()
        val silenced = engine.state.value as AlarmState.Silenced
        assertEquals(now + 15 * MINUTE, silenced.untilMs)
        log.clear()
        val restarted = engine()
        now += 14 * MINUTE
        restarted.reading(60.0)
        assertTrue(log.isEmpty())
        now += MINUTE
        restarted.reading(60.0)
        assertEquals(listOf("Low"), log)
    }

    @Test
    fun `sin respuesta calla a los diez minutos y vuelve a los quince`() {
        engine.reading(60.0)
        now += 10 * MINUTE
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMinutes(10))
        assertEquals(listOf("Low", "hush"), log)
        engine.reading(60.0)
        assertEquals(2, log.size)
        now += 5 * MINUTE
        engine.reading(60.0)
        assertEquals("Low", log.last())
    }

    @Test
    fun `la prueba no deja pausas ni la corta una lectura normal`() {
        engine.test()
        engine.reading(110.0)
        assertEquals(listOf("Urgent"), log)
        engine.silence()
        log.clear()
        engine.reading(50.0)
        assertEquals(listOf("Urgent"), log)
    }

    @Test
    fun `una alarma real sustituye a la prueba y la prueba no tapa una real`() {
        engine.test()
        engine.reading(50.0)
        assertEquals(false, (engine.state.value as AlarmState.Ringing).alarm.test)
        engine.test()
        assertEquals(false, (engine.state.value as AlarmState.Ringing).alarm.test)
    }

    @Test
    fun `apagar el interruptor la calla`() {
        engine.reading(60.0)
        settings.value = Settings(alarms = AlarmSwitches(low = false))
        engine.evaluate()
        assertEquals(AlarmState.Quiet, engine.state.value)
        assertEquals("hush", log.last())
    }
}
