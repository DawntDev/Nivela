// SPDX-License-Identifier: GPL-3.0-or-later
package dev.dawnt.nivela

import android.app.Application
import android.content.pm.ActivityInfo
import androidx.activity.ComponentActivity
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import dev.dawnt.nivela.data.GlucoseSnapshot
import dev.dawnt.nivela.data.ServerConfig
import dev.dawnt.nivela.data.Settings
import dev.dawnt.nivela.ui.NivelaTheme
import dev.dawnt.nivela.ui.NivelaUi
import dev.dawnt.nivela.ui.SplashOverlay
import dev.dawnt.nivela.ui.firstTime
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.ExternalResource
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import tk.glucodata.R

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [35])
class SplashOverlayTest {
    @get:Rule(order = 0)
    val hostActivity = object : ExternalResource() {
        override fun before() {
            val app = RuntimeEnvironment.getApplication()
            shadowOf(app.packageManager).addOrUpdateActivity(
                ActivityInfo().apply {
                    packageName = app.packageName
                    name = ComponentActivity::class.java.name
                    theme = R.style.Theme_Nivela
                },
            )
        }
    }

    @get:Rule(order = 1)
    val rule = createAndroidComposeRule<ComponentActivity>()

    @Test
    fun splashFinishesOnTapAndRendersBrand() {
        var done = false
        rule.setContent {
            NivelaTheme(dark = false) {
                SplashOverlay(dark = false, onDone = { done = true })
            }
        }
        val brand = rule.activity.getString(R.string.nivela_name)
        rule.onNodeWithContentDescription(brand).performClick()
        assertTrue(done)
    }

    @Test
    fun firstTimeStaysAndOffersBothWays() {
        var done = false
        var opened = ""
        rule.setContent {
            NivelaTheme(dark = false) {
                SplashOverlay(dark = false, onDone = { done = true }, firstTime = true, onPair = { opened = "pair" }, onConnect = { opened = "connect" }, onRestore = { opened = "restore" })
            }
        }
        rule.mainClock.advanceTimeBy(5_000)
        assertFalse(done)
        rule.onNodeWithText(rule.activity.getString(R.string.nivela_pair)).assertExists()
        rule.onNodeWithText(rule.activity.getString(R.string.nivela_backup_restore)).performClick()
        assertEquals("restore", opened)
        rule.onNodeWithText(rule.activity.getString(R.string.nivela_server_connect)).performClick()
        rule.mainClock.advanceTimeBy(1_000)
        assertEquals("connect", opened)
        assertTrue(done)
    }

    @Test
    fun backLeavesTheWelcome() {
        var done = false
        rule.setContent { NivelaTheme(dark = false) { SplashOverlay(dark = false, onDone = { done = true }, firstTime = true) } }
        rule.mainClock.advanceTimeBy(5_000)
        rule.runOnUiThread { rule.activity.onBackPressedDispatcher.onBackPressed() }
        rule.mainClock.advanceTimeBy(1_000)
        assertTrue(done)
    }

    @Test
    fun othersGoStraightToToday() {
        var done = false
        rule.setContent { NivelaTheme(dark = false) { SplashOverlay(dark = false, onDone = { done = true }, firstTime = false) } }
        rule.mainClock.advanceTimeBy(5_000)
        assertTrue(done)
    }

    @Test
    fun firstTimeOnlyWithNothingConnected() {
        val empty = NivelaUi(snapshot = GlucoseSnapshot(), history = emptyList())
        assertEquals(true, empty.firstTime())
        assertNull("todavía leyendo", NivelaUi().firstTime())
        assertNull("falta el historial", empty.copy(history = null).firstTime())
        assertEquals(false, empty.copy(snapshot = GlucoseSnapshot(engineFailed = true)).firstTime())
        assertEquals(false, empty.copy(settings = Settings(welcomed = true)).firstTime())
        assertEquals(false, empty.copy(settings = Settings(server = ServerConfig("http://a", "b"))).firstTime())
        assertEquals(false, empty.copy(settings = Settings(embeddedServer = true)).firstTime())
    }
}
