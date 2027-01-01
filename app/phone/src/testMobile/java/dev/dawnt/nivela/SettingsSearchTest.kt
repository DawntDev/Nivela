// SPDX-License-Identifier: GPL-3.0-or-later
package dev.dawnt.nivela

import android.app.Application
import dev.dawnt.nivela.ui.Setting
import dev.dawnt.nivela.ui.SettingGroup
import dev.dawnt.nivela.ui.searchSettings
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [35], qualifiers = "es")
class SettingsSearchTest {
    private fun search(query: String) = searchSettings(query) { RuntimeEnvironment.getApplication().getString(it) }

    @Test
    fun `sin nada escrito estan todos`() {
        assertEquals(Setting.entries.toSet(), search(""))
        assertEquals(Setting.entries.toSet(), search("   "))
    }

    @Test
    fun `no importan tildes ni mayusculas`() {
        assertEquals(setOf(Setting.Battery), search("BATERIA"))
        assertEquals(search("batería"), search("bateria"))
        assertTrue(Setting.Theme in search("electrico"))
    }

    @Test
    fun `el nombre de un grupo trae todos sus ajustes`() {
        assertTrue(search("alarmas").containsAll(Setting.entries.filter { it.group == SettingGroup.Alarms }))
        assertEquals(Setting.entries.filter { it.group == SettingGroup.Units }.toSet(), search("unidades y rango"))
    }

    @Test
    fun `con varias palabras tienen que estar todas`() {
        assertEquals(setOf(Setting.VibrateFirst), search("alarma vibrar"))
        assertEquals(setOf(Setting.Speak), search("voz  alta"))
        assertTrue(search("vibrar batería").isEmpty())
        assertTrue(search("xyz").isEmpty())
    }

    @Test
    fun `el hueco de una cifra no cuenta como texto`() {
        assertTrue(search("%1\$s").isEmpty())
        assertTrue(search("\$").isEmpty())
    }
}
