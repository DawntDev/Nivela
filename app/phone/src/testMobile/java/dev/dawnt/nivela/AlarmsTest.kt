// SPDX-License-Identifier: GPL-3.0-or-later
package dev.dawnt.nivela

import dev.dawnt.nivela.domain.AlarmCheck
import dev.dawnt.nivela.domain.AlarmDecider
import dev.dawnt.nivela.domain.AlarmKind
import dev.dawnt.nivela.domain.AlarmLimits
import dev.dawnt.nivela.domain.AlarmSwitches
import dev.dawnt.nivela.domain.GlucoseReading
import dev.dawnt.nivela.domain.SNOOZE_MS
import dev.dawnt.nivela.domain.STALE_MS
import dev.dawnt.nivela.domain.ValueAlarms
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

private const val MINUTE = 60_000L

/** Las reglas finas se prueban en core/glucose/src/alarms.rs. Aquí, que Rust y el respaldo de Kotlin suenen por lo mismo. */
class AlarmsTest {
    private val now = 1_767_024_000_000L
    private val on = AlarmSwitches()

    /** Lo que suena con una sola lectura: no hay tendencia, así que los dos deben coincidir. */
    private fun due(mgdl: Double, on: AlarmSwitches = this.on, age: Long = 0): AlarmKind? {
        val reading = GlucoseReading(now - age, mgdl)
        val rust = AlarmDecider(null).check(listOf(reading), null, on, now).fire
        assertEquals("el respaldo", rust, ValueAlarms().check(reading, on, now).fire)
        return rust
    }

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
    fun `con una apagada la cubre la siguiente`() {
        assertEquals(AlarmKind.Low, due(45.0, on.copy(urgent = false)))
        assertNull(due(45.0, on.copy(urgent = false, low = false)))
        val high = on.copy(elevated = true)
        assertNull("nace apagada", due(200.0))
        assertNull(due(180.0, high))
        assertEquals(AlarmKind.Elevated, due(181.0, high))
        assertEquals(AlarmKind.High, due(251.0, high))
        assertEquals(AlarmKind.Elevated, due(300.0, high.copy(high = false)))
    }

    @Test
    fun `una lectura vieja no suena por su valor sino por falta de datos`() {
        assertEquals(AlarmKind.Low, due(60.0, age = STALE_MS))
        assertEquals(AlarmKind.Lost, due(60.0, age = STALE_MS + 1))
        assertNull(due(60.0, on.copy(lost = false), age = STALE_MS + 1))
    }

    @Test
    fun `cada limite elegido llega a su alarma`() {
        val mine = on.copy(elevated = true, limits = AlarmLimits(urgent = 60, low = 80, elevated = 200, high = 300))
        assertEquals(AlarmKind.Urgent, due(59.0, mine))
        assertEquals(AlarmKind.Low, due(79.0, mine))
        assertNull(due(200.0, mine))
        assertEquals(AlarmKind.Elevated, due(201.0, mine))
        assertEquals(AlarmKind.Elevated, due(300.0, mine))
        assertEquals(AlarmKind.High, due(301.0, mine))
    }

    @Test
    fun `los limites nunca se cruzan`() {
        val limits = AlarmLimits()
        assertEquals(65, limits.with(AlarmKind.Urgent, 99).urgent)
        assertEquals("la baja no baja de la muy baja", 65, limits.with(AlarmKind.Urgent, 60).with(AlarmKind.Low, 50).low)
        assertEquals(245, limits.with(AlarmKind.Elevated, 400).elevated)
        assertEquals(205, limits.with(AlarmKind.Elevated, 200).with(AlarmKind.High, 100).high)
    }

    @Test
    fun `lo guardado alcanza para seguir donde iba`() {
        val low = listOf(GlucoseReading(now, 60.0))
        val first = AlarmDecider(null)
        assertEquals(AlarmKind.Low, first.check(low, null, on, now).fire)
        assertEquals(now + SNOOZE_MS, first.silence(on, now))
        assertNull("ya no queda ninguna", first.silence(on, now))
        val second = AlarmDecider(first.saved)
        assertNull(second.check(low, null, on, now + 1_000).fire)
        assertEquals(AlarmKind.Low, AlarmDecider("no es JSON").check(low, null, on, now).fire)
    }

    @Test
    fun `el ritmo del sensor llega a la alarma`() {
        val steady = List(31) { GlucoseReading(now - (30 - it) * MINUTE, 120.0) }
        val fast = on.copy(rate = true)
        assertEquals(AlarmKind.Rising, AlarmDecider(null).check(steady, 3.0, fast, now).fire)
        assertNull(AlarmDecider(null).check(steady, 2.9, fast, now).fire)
        assertNull(AlarmDecider(null).check(steady, 3.0, on, now).fire)
    }

    // ---- El respaldo

    private val backup = ValueAlarms()
    private fun later(minutes: Int, mgdl: Double, on: AlarmSwitches = this.on): AlarmCheck =
        (now + minutes * MINUTE).let { backup.check(GlucoseReading(it, mgdl), on, it) }

    @Test
    fun `el respaldo suena diez minutos, descansa cinco y vuelve`() {
        assertEquals(AlarmKind.Low, later(0, 60.0).fire)
        later(9, 60.0).let { assertEquals(null to true, it.fire to it.sounding) }
        later(10, 60.0).let { assertEquals(Triple(null, false, now + 15 * MINUTE), Triple(it.fire, it.sounding, it.againMs)) }
        assertNull(later(14, 60.0).fire)
        assertEquals(AlarmKind.Low, later(15, 60.0).fire)
        assertEquals("roza el límite", AlarmKind.Low, later(16, 74.0).open)
        assertNull(later(17, 75.0).open)
    }

    @Test
    fun `el respaldo silenciado calla quince minutos pero no lo mas grave`() {
        later(0, 60.0)
        assertEquals(now + SNOOZE_MS, backup.silence(on, now))
        assertNull(later(14, 60.0).fire)
        assertEquals(AlarmKind.Urgent, later(14, 50.0).fire)
        backup.silence(on, now + 14 * MINUTE)
        assertNull("al subir no vuelve como baja", later(20, 62.0).fire)
        assertEquals(AlarmKind.Low, later(29, 62.0).fire)
    }

    @Test
    fun `en el respaldo la alta conserva su intervalo`() {
        val high = on.copy(elevated = true)
        assertEquals(AlarmKind.Elevated, later(0, 200.0, high).fire)
        assertEquals(now + 60 * MINUTE, later(10, 200.0, high).againMs)
        assertNull(later(59, 200.0, high).fire)
        assertEquals(AlarmKind.Elevated, later(60, 200.0, high).fire)
    }
}
