// SPDX-License-Identifier: GPL-3.0-or-later
package dev.dawnt.nivela

import dev.dawnt.nivela.domain.AlarmKind
import dev.dawnt.nivela.domain.AlarmSwitches
import dev.dawnt.nivela.domain.GlucoseReading
import dev.dawnt.nivela.domain.LOST_GIVE_UP_MS
import dev.dawnt.nivela.domain.Outlook
import dev.dawnt.nivela.domain.SNOOZE_MS
import dev.dawnt.nivela.domain.STALE_MS
import dev.dawnt.nivela.domain.Snooze
import dev.dawnt.nivela.domain.dueAlarm
import dev.dawnt.nivela.domain.nextCheck
import dev.dawnt.nivela.domain.outlook
import dev.dawnt.nivela.domain.snoozed
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class AlarmsTest {
    private val now = 1_767_024_000_000L
    private val on = AlarmSwitches()
    private fun due(mgdl: Double, on: AlarmSwitches = this.on, snoozes: Map<AlarmKind, Snooze> = emptyMap(), age: Long = 0) =
        dueAlarm(GlucoseReading(now - age, mgdl), now, on, snoozes)

    @Test
    fun `cada nivel empieza justo pasado su limite`() {
        assertEquals(AlarmKind.Urgent, due(53.0))
        assertEquals(AlarmKind.Low, due(54.0))
        assertEquals(AlarmKind.Low, due(69.0))
        assertNull(due(70.0))
        assertNull(due(250.0))
        assertEquals(AlarmKind.High, due(251.0))
    }

    @Test
    fun `con la urgente apagada una muy baja suena como baja`() {
        assertEquals(AlarmKind.Low, due(45.0, on.copy(urgent = false)))
        assertNull(due(45.0, on.copy(urgent = false, low = false)))
    }

    @Test
    fun `una lectura vieja no suena por su valor sino por falta de datos`() {
        assertEquals(AlarmKind.Low, due(60.0, age = STALE_MS))
        assertEquals(AlarmKind.Lost, due(60.0, age = STALE_MS + 1))
        assertNull(due(60.0, on.copy(lost = false), age = STALE_MS + 1))
        assertNull(due(60.0, age = LOST_GIVE_UP_MS + 1))
        assertNull(dueAlarm(null, now, on, emptyMap()))
    }

    @Test
    fun `silenciada calla quince minutos salvo que siga bajando`() {
        val pause = snoozed(emptyMap(), AlarmKind.Urgent, 50.0, now + SNOOZE_MS)
        assertNull(due(50.0, snoozes = pause))
        assertNull(due(46.0, snoozes = pause))
        assertEquals(AlarmKind.Urgent, due(45.0, snoozes = pause))
        assertEquals(AlarmKind.Urgent, dueAlarm(GlucoseReading(now + SNOOZE_MS, 50.0), now + SNOOZE_MS, on, pause))
    }

    @Test
    fun `silenciar la urgente calla la baja pero nunca al reves`() {
        assertNull(due(56.0, snoozes = snoozed(emptyMap(), AlarmKind.Urgent, 53.0, now + SNOOZE_MS)))
        assertEquals(AlarmKind.Urgent, due(53.0, snoozes = snoozed(emptyMap(), AlarmKind.Low, 60.0, now + SNOOZE_MS)))
        assertEquals(AlarmKind.High, due(300.0, snoozes = snoozed(emptyMap(), AlarmKind.Urgent, 53.0, now + SNOOZE_MS)))
    }

    @Test
    fun `despierta al cumplirse los quince minutos y al acabar la pausa`() {
        val fresh = GlucoseReading(now, 110.0)
        assertEquals(now + STALE_MS + 1_000, nextCheck(fresh, now, on, emptyMap()))
        assertNull(nextCheck(fresh, now, on.copy(lost = false), emptyMap()))
        val old = GlucoseReading(now - 20 * 60_000, 110.0)
        assertEquals(now + 5, nextCheck(old, now, on, mapOf(AlarmKind.Lost to Snooze(now + 5, 110.0))))
        assertNull(nextCheck(GlucoseReading(now - LOST_GIVE_UP_MS - 1, 110.0), now, on, emptyMap()))
    }

    private fun ahead(mgdl: Double, rate: Double? = null, predicted: Double? = null, on: AlarmSwitches = this.on.copy(rate = true, forecast = true), snoozes: Map<AlarmKind, Snooze> = emptyMap()) =
        dueAlarm(GlucoseReading(now, mgdl), now, on, snoozes, Outlook(rate, predicted))

    @Test
    fun `la subida o bajada rapida empieza en 3 por minuto`() {
        assertEquals(AlarmKind.Falling, ahead(150.0, -3.0))
        assertEquals(AlarmKind.Rising, ahead(150.0, 3.0))
        assertNull(ahead(150.0, 2.9))
        assertNull(ahead(150.0, -2.9))
        assertNull("apagada", ahead(150.0, -4.0, on = on))
        assertEquals("una baja real va antes", AlarmKind.Low, ahead(65.0, -4.0))
        assertEquals("y una alta también antes que la subida", AlarmKind.High, ahead(260.0, 4.0))
    }

    @Test
    fun `la predictiva avisa si la proyeccion baja de 70`() {
        assertEquals(AlarmKind.Forecast, ahead(90.0, predicted = 69.0))
        assertNull(ahead(90.0, predicted = 70.0))
        assertNull("rozar el límite sin moverse no es bajar", ahead(71.0, predicted = 69.0))
        assertNull("apagada", ahead(90.0, predicted = 60.0, on = on))
        assertEquals("con las dos, gana la que dice más", AlarmKind.Forecast, ahead(90.0, -3.5, 50.0))
        val pause = snoozed(emptyMap(), AlarmKind.Forecast, 90.0, now + SNOOZE_MS)
        assertNull("silenciarla calla también la bajada rápida", ahead(88.0, -3.5, 50.0, snoozes = pause))
        assertEquals("pero no la baja de verdad", AlarmKind.Low, ahead(66.0, -3.5, 50.0, snoozes = pause))
    }

    @Test
    fun `con lecturas viejas no hay ni velocidad ni prediccion`() {
        val readings = List(9) { GlucoseReading(now - (8 - it) * 300_000L, 90.0 + (8 - it) * 10) }
        val fresh = outlook(readings, -2f, now)
        assertEquals(-2.0, fresh.mgdlPerMinute!!, 0.0)
        assertEquals(true, fresh.predictedMgdl!! < 70)
        assertEquals("sin dato del motor se calcula", -2.0, outlook(readings, null, now).mgdlPerMinute!!, 1e-9)
        assertEquals(Outlook(), outlook(readings, -2f, now + 11 * 60_000L))
    }
}
