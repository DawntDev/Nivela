// SPDX-License-Identifier: GPL-3.0-or-later
package dev.dawnt.nivela

import android.app.Application
import android.os.Looper
import dev.dawnt.nivela.alarm.Alarm
import dev.dawnt.nivela.alarm.AlarmOutput
import dev.dawnt.nivela.alarm.AlarmState
import dev.dawnt.nivela.alarm.NivelaAlarmEngine
import dev.dawnt.nivela.alarm.OpenAlarm
import dev.dawnt.nivela.data.GlucoseSnapshot
import dev.dawnt.nivela.data.Settings
import dev.dawnt.nivela.domain.AlarmKind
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
    private var settled: OpenAlarm? = null
    private val settings = MutableStateFlow(Settings())
    private val output = object : AlarmOutput {
        override fun ring(alarm: Alarm, settings: Settings) { log += alarm.kind.name }
        override fun remind(alarm: Alarm, silent: Boolean) { log += if (silent) "remind-silent:${alarm.kind.name}" else "remind:${alarm.kind.name}" }
        override fun settle(open: OpenAlarm) {
            settled = open
            log += "settle"
        }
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
        assertEquals(listOf("Low", "settle"), log)
        assertEquals(AlarmState.Quiet, engine.state.value)
        assertEquals(now to 75.0, settled?.endMs to settled?.endMgdl)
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
        assertEquals(listOf("Low", "settle"), log)
        assertEquals(now + 5 * MINUTE, settled?.againMs)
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

    /** Una lectura cada 5 minutos hasta ahora, bajando [rate] mg/dL por minuto. */
    private fun falling(last: Double, rate: Double) = GlucoseSnapshot(List(9) { GlucoseReading(now - (8 - it) * 5 * MINUTE, last + (8 - it) * 5 * rate) }, -rate.toFloat())

    /** Una lectura por minuto: cada valor se suma a los anteriores. */
    private val history = mutableListOf<GlucoseReading>()
    private fun minute(mgdl: Double) {
        now += MINUTE
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMinutes(1))
        history += GlucoseReading(now, mgdl)
        engine.onSnapshot(GlucoseSnapshot(history.toList()))
    }

    private fun steady(mgdl: Double, minutes: Int) = repeat(minutes) { minute(mgdl) }
    private fun move(from: Double, perMinute: Double, minutes: Int) = repeat(minutes) { minute(from + perMinute * (it + 1)) }
    private fun rings() = log.filter { it != "settle" && it != "hush" }

    @Test
    fun `una baja en camino suena antes, dice a donde va y cede ante la baja de verdad`() {
        settings.value = Settings(alarms = AlarmSwitches(forecast = true))
        engine.onSnapshot(falling(110.0, 0.6))
        assertEquals("baja despacio", emptyList<String>(), log)
        engine.onSnapshot(falling(90.0, 1.5))
        assertEquals(listOf("Forecast"), log)
        assertTrue((engine.state.value as AlarmState.Ringing).alarm.predictedMgdl!! < 70)
        engine.silence()
        now += 5 * MINUTE
        engine.onSnapshot(falling(66.0, 1.5))
        assertEquals("silenciar la previa no calla la real", "Low", log.last())
        assertEquals(null, (engine.state.value as AlarmState.Ringing).alarm.predictedMgdl)
    }

    @Test
    fun `sin respuesta la baja en camino se repite cada vez mas seguido`() {
        settings.value = Settings(alarms = AlarmSwitches(forecast = true))
        steady(130.0, 20)
        val at = mutableListOf<Double>()
        for (i in 1..58) {
            val before = rings().count { it == "Forecast" }
            minute(130.0 - i)
            if (rings().count { it == "Forecast" } > before) at += 130.0 - i
        }
        assertTrue(at.toString(), at.size >= 3)
        val gaps = at.zipWithNext { a, b -> a - b }
        assertEquals("$at", gaps.sortedDescending(), gaps)
    }

    @Test
    fun `silenciar son quince minutos aunque el ritmo pida menos`() {
        settings.value = Settings(alarms = AlarmSwitches(forecast = true))
        steady(130.0, 20)
        var mgdl = 130.0
        while (rings().isEmpty()) minute(mgdl--)
        engine.silence()
        log.clear()
        repeat(14) { mgdl -= 1.0; minute(mgdl) }
        assertEquals(emptyList<String>(), rings())
        repeat(2) { mgdl -= 1.0; minute(mgdl) }
        assertEquals(1, rings().size)
    }

    @Test
    fun `una baja estable suena una vez y la muy baja se recuerda cada media hora`() {
        steady(65.0, 90)
        assertEquals(listOf("Low"), rings())
        log.clear()
        steady(50.0, 20)
        engine.silence()
        log.clear()
        steady(50.0, 29)
        assertEquals(emptyList<String>(), rings())
        steady(50.0, 1)
        assertEquals(listOf("Urgent"), rings())
    }

    @Test
    fun `si ya va subiendo deja de insistir`() {
        steady(80.0, 15)
        move(80.0, -1.0, 16)
        engine.silence()
        log.clear()
        move(64.0, 1.0, 5)
        repeat(20) { minute(64.0 + minOf(5.0, it * 0.6)) }
        assertEquals(emptyList<String>(), rings())
    }

    @Test
    fun `la muy alta estable se recuerda a las dos horas y subiendo cada hora`() {
        steady(200.0, 15)
        move(200.0, 2.0, 28)
        assertEquals(listOf("High"), rings())
        engine.silence()
        log.clear()
        steady(256.0, 119)
        assertEquals(emptyList<String>(), rings())
        steady(256.0, 2)
        assertEquals(listOf("High"), rings())
        move(256.0, -1.5, 60)
        assertEquals("ya va bajando", 1, rings().size)
    }

    @Test
    fun `una tendencia que va y viene no suena cada minuto`() {
        settings.value = Settings(alarms = AlarmSwitches(rate = true))
        engine.onSnapshot(falling(140.0, 3.2))
        engine.onSnapshot(falling(140.0, 1.0))
        assertEquals(listOf("Falling", "settle"), log)
        now += MINUTE
        engine.onSnapshot(falling(136.0, 3.2))
        assertEquals(2, log.size)
        now += 15 * MINUTE
        engine.onSnapshot(falling(130.0, 3.2))
        assertEquals("Falling", log.last())
    }

    @Test
    fun `la notificacion se queda hasta que alguien la detiene`() {
        engine.reading(60.0)
        engine.reading(90.0)
        engine.reading(95.0)
        assertEquals("no se repite con cada lectura", listOf("Low", "settle"), log)
        engine.remind(silent = true)
        assertEquals("al deslizarla vuelve", listOf("Low", "settle", "settle"), log)
        engine.silence()
        assertEquals("hush", log.last())
        assertEquals("ya no habia nada que pausar", AlarmState.Quiet, engine.state.value)
        engine.remind(silent = true)
        assertEquals(4, log.size)
        engine.reading(60.0)
        assertEquals("darla por atendida no calla la siguiente", "Low", log.last())
    }

    @Test
    fun `atender la que nadie contesto la pausa quince minutos`() {
        engine.reading(60.0)
        now += 10 * MINUTE
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMinutes(10))
        engine.silence()
        assertEquals(now + 15 * MINUTE, (engine.state.value as AlarmState.Silenced).untilMs)
        now += 6 * MINUTE
        engine.reading(60.0)
        assertEquals("hush", log.last())
    }

    @Test
    fun `si nadie la detuvo sobrevive a que Android cierre la app`() {
        engine.reading(60.0)
        log.clear()
        // Muere sonando y, al volver, la glucosa ya se recupero
        val restarted = engine()
        restarted.reading(100.0)
        assertEquals(listOf("settle"), log)
        assertEquals(AlarmKind.Low, settled?.alarm?.kind)
        // Otro reinicio con la notificacion ya perdida: se vuelve a poner una sola vez
        val again = engine()
        again.reading(101.0)
        again.reading(102.0)
        assertEquals(listOf("settle", "settle"), log)
        assertEquals(100.0, settled?.endMgdl)
        again.silence()
        log.clear()
        engine().reading(103.0)
        assertTrue(log.isEmpty())
    }

    @Test
    fun `apagar su interruptor quita tambien la notificacion que quedaba`() {
        engine.reading(60.0)
        engine.reading(90.0)
        settings.value = Settings(alarms = AlarmSwitches(low = false))
        engine.evaluate()
        assertEquals(listOf("Low", "settle", "hush"), log)
    }

    @Test
    fun `probar la alarma no borra la que quedaba pendiente`() {
        engine.reading(60.0)
        engine.reading(90.0)
        engine.test()
        engine.silence()
        assertEquals("settle", log.last())
        assertEquals(AlarmKind.Low, settled?.alarm?.kind)
        engine.silence()
        assertEquals("hush", log.last())
    }

    @Test
    fun `si desaparecen los datos deja de sonar y la notificacion se queda`() {
        engine.reading(60.0)
        engine.onSnapshot(GlucoseSnapshot(emptyList(), 0f))
        assertEquals(listOf("Low", "settle"), log)
        assertEquals(AlarmState.Quiet, engine.state.value)
    }

    @Test
    fun `cada interruptor apagado deja muda su alarma`() {
        settings.value = Settings(alarms = AlarmSwitches(urgent = false, low = false, high = false, lost = false, rate = false, forecast = false))
        engine.reading(45.0)
        engine.reading(320.0)
        engine.onSnapshot(falling(95.0, 4.0))
        now += 40 * MINUTE
        engine.evaluate()
        assertTrue(log.toString(), log.isEmpty())
    }

    @Test
    fun `remind vuelve a publicar solo mientras la alarma sigue sonando`() {
        engine.remind()
        assertTrue(log.isEmpty())
        engine.reading(60.0)
        engine.remind()
        engine.remind(silent = true)
        assertEquals(listOf("Low", "remind:Low", "remind-silent:Low"), log)
        engine.silence()
        engine.remind()
        assertEquals(listOf("Low", "remind:Low", "remind-silent:Low", "hush"), log)
    }

    @Test
    fun `ir y volver por el limite es una sola baja`() {
        for (mgdl in listOf(69.0, 70.0, 69.0, 72.0, 68.0)) { engine.reading(mgdl); now += MINUTE }
        assertEquals(listOf("Low"), log)
        engine.reading(75.0)
        assertEquals("settle", log.last())
        engine.reading(69.0)
        assertEquals("ya es otra", listOf("Low", "settle", "Low"), log)
    }

    @Test
    fun `la alta suena al pasar de 180 y repite cada hora si sigue`() {
        settings.value = Settings(alarms = AlarmSwitches(elevated = true))
        engine.reading(185.0)
        assertEquals(listOf("Elevated"), log)
        engine.silence()
        assertEquals(now + 60 * MINUTE, (engine.state.value as AlarmState.Silenced).untilMs)
        now += 59 * MINUTE
        engine.reading(210.0)
        assertEquals("hush", log.last())
        now += MINUTE
        engine.onSnapshot(falling(210.0, 1.5))
        assertEquals("ya va bajando", "hush", log.last())
        now += 5 * MINUTE
        engine.reading(205.0)
        assertEquals("Elevated", log.last())
        // Nadie contesta: la hora cuenta desde que empezó a sonar
        now += 10 * MINUTE
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMinutes(10))
        assertEquals(now + 50 * MINUTE, settled?.againMs)
    }

    @Test
    fun `la muy alta no espera a la alta y al bajar de ella no suena otra vez`() {
        settings.value = Settings(alarms = AlarmSwitches(elevated = true))
        engine.reading(185.0)
        engine.silence()
        now += 10 * MINUTE
        engine.reading(255.0)
        assertEquals("High", log.last())
        engine.silence()
        now += 20 * MINUTE
        engine.reading(240.0)
        assertEquals("hush", log.last())
        now += 40 * MINUTE
        engine.reading(240.0)
        assertEquals("Elevated", log.last())
    }

    @Test
    fun `de vuelta en rango la siguiente alta no espera`() {
        settings.value = Settings(alarms = AlarmSwitches(elevated = true))
        engine.reading(185.0)
        engine.silence()
        now += 10 * MINUTE
        engine.reading(178.0)
        engine.reading(182.0)
        assertEquals("rozar el limite no es volver", "hush", log.last())
        engine.reading(175.0)
        now += 10 * MINUTE
        engine.reading(182.0)
        assertEquals("Elevated", log.last())
    }
}
