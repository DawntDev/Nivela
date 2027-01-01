// SPDX-License-Identifier: GPL-3.0-or-later
package dev.dawnt.nivela

import dev.dawnt.nivela.ui.DropRule
import org.junit.Assert.assertEquals
import org.junit.Test

class DropRuleTest {
    private val max = 1_000
    private var hidden = false
    private val rule = DropRule(top = 8f, down = 24f, up = 36f, end = 110f)

    private fun at(value: Int): Boolean = rule.next(value, max, hidden).also { hidden = it }

    @Test
    fun `se mete tras bajar un poco y sale tras subir un poco`() {
        assertEquals(listOf(false, false, true), listOf(0, 20, 30).map(::at))
        assertEquals(listOf(true, false), listOf(10, 9).map { at(it + 200) }.let { listOf(it.last(), at(170)) })
    }

    @Test
    fun `los titubeos no lo mueven`() {
        assertEquals(listOf(false, false, false, false), listOf(300, 315, 300, 318).map(::at))
    }

    @Test
    fun `cerca del final no sale aunque se suba`() {
        at(500)
        assertEquals(listOf(true, true, false), listOf(1_000, 900, 880).map(::at))
    }

    @Test
    fun `arriba del todo siempre esta aunque la pagina no se desplace`() {
        hidden = true
        assertEquals(false, at(0))
        assertEquals(false, DropRule(8f, 24f, 36f, 110f).next(0, 0, true))
    }
}
