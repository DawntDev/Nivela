// SPDX-License-Identifier: GPL-3.0-or-later
package dev.dawnt.nivela

import android.app.Application
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import tk.glucodata.MainActivity
import tk.glucodata.R

/** La actividad del manifiesto, con su tema. Sin Applic el motor no arranca, y debe decirlo sin cerrarse. */
@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [26, 35], qualifiers = "es-w411dp-h891dp-xhdpi")
class NivelaDashboardActivityTest {
    @get:Rule
    val rule = createAndroidComposeRule<NivelaDashboardActivity>()

    @After
    fun forget() = Nivela.replace(null)

    private fun text(id: Int) = rule.activity.getString(id)

    @Test
    fun `sin motor lo explica y lleva a la pantalla clasica`() {
        rule.mainClock.advanceTimeBy(1_600)
        rule.waitUntil(5_000) { runCatching { rule.onNodeWithText(text(R.string.nivela_engine_failed)).assertIsDisplayed() }.isSuccess }
        // El servicio también arranca al abrir la app; aquí interesa la pantalla
        rule.onNodeWithText(text(R.string.nivela_classic)).performClick()
        val intent = shadowOf(rule.activity).nextStartedActivity
        assertEquals(MainActivity::class.java.name, intent.component?.className)
    }

    @Test
    fun `el tema elegido y la hoja abierta se conservan al recrear`() {
        rule.mainClock.advanceTimeBy(1_600)
        rule.waitForIdle()
        rule.onNodeWithContentDescription(text(R.string.nivela_settings)).performClick()
        rule.onNodeWithText(text(R.string.nivela_theme_midnight)).performScrollTo().performClick()
        rule.activityRule.scenario.recreate()
        rule.onNodeWithText(text(R.string.nivela_theme_midnight)).performScrollTo().assertIsSelected()
    }
}
