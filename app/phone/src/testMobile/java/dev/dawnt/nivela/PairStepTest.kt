// SPDX-License-Identifier: GPL-3.0-or-later
package dev.dawnt.nivela

import dev.dawnt.nivela.domain.PairProblem
import dev.dawnt.nivela.domain.PairStep
import dev.dawnt.nivela.domain.SensorFamily
import dev.dawnt.nivela.domain.libreProblem
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class PairStepTest {
    @Test
    fun `cada paso vuelve igual despues de que la camara cierre la app`() {
        val steps = listOf(
            PairStep.Model("S1", 2), PairStep.Transmitter("S1"), PairStep.Account("S1", 9_000_000_000L), PairStep.Done("S1", SensorFamily.Libre, 42),
            PairStep.Activated, PairStep.Meter("Contour"), PairStep.Meter(""),
        ) + PairProblem.entries.map(PairStep::Failed)
        for (step in steps) assertEquals(step, PairStep.decode(step.encode()))
        assertNull(PairStep.decode(emptyList()))
    }

    @Test
    fun `solo lo que falta por contestar se deshace al cerrar`() {
        assertEquals("S1", PairStep.Model("S1", 0).pending)
        assertEquals("S1", PairStep.Transmitter("S1").pending)
        assertEquals("S1", PairStep.Account("S1", 0).pending)
        assertNull(PairStep.Done("S1", SensorFamily.Libre).pending)
        assertNull(PairStep.Failed(PairProblem.NotTransmitter).pending)
    }

    @Test
    fun `los minutos que acompanan al codigo del Libre no lo cambian`() {
        assertEquals(PairProblem.Ended, libreProblem(4))
        assertEquals(PairProblem.Ended, libreProblem((30 shl 8) or 4))
        assertEquals(PairProblem.NoAccount, libreProblem(0xF8))
        assertEquals(PairProblem.WrongAccount, libreProblem(0xFB))
        assertEquals(PairProblem.ScanAgain, libreProblem(0xFA))
        assertEquals(PairProblem.ScanAgain, libreProblem(0))
    }
}
