// SPDX-License-Identifier: GPL-3.0-or-later
package dev.dawnt.nivela

import dev.dawnt.nivela.data.withEngineText
import dev.dawnt.nivela.domain.GlucoseReading
import dev.dawnt.nivela.domain.GlucoseUnit
import dev.dawnt.nivela.domain.formatGlucose
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Test

class EngineTextTest {
    private val history = listOf(GlucoseReading(1_000, 100.0), GlucoseReading(2_000, 126.0))

    @Test
    fun `si coincide con la notificacion no se toca`() {
        assertSame(history, withEngineText(history, 2_000, "126", GlucoseUnit.MgDl))
        assertSame(history, withEngineText(history, 2_000, "7.0", GlucoseUnit.MmolL))
    }

    @Test
    fun `si difiere manda la notificacion y solo en la ultima`() {
        val fixed = withEngineText(history, 2_000, "128", GlucoseUnit.MgDl)
        assertEquals(listOf(100.0, 128.0), fixed.map { it.mgdl })
        val mmol = withEngineText(history, 2_000, "7.2", GlucoseUnit.MmolL)
        assertEquals("7.2", formatGlucose(mmol.last().mgdl, GlucoseUnit.MmolL))
    }

    @Test
    fun `otra hora, sin texto o fuera de escala conserva el historial`() {
        assertSame(history, withEngineText(history, 1_999, "128", GlucoseUnit.MgDl))
        assertSame(history, withEngineText(history, null, null, GlucoseUnit.MgDl))
        assertSame(history, withEngineText(history, 2_000, ">500", GlucoseUnit.MgDl))
    }
}
