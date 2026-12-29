// SPDX-License-Identifier: GPL-3.0-or-later
package dev.dawnt.nivela

import android.app.Application
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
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
@Config(application = Application::class, sdk = [23, 35], qualifiers = "es-w411dp-h891dp-xhdpi")
class NivelaDashboardActivityTest {
    @get:Rule
    val rule = createAndroidComposeRule<NivelaDashboardActivity>()

    private fun text(id: Int) = rule.activity.getString(id)

    @Test
    fun `sin motor lo explica y lleva a la pantalla clasica`() {
        rule.onNodeWithText(text(R.string.nivela_engine_failed)).assertIsDisplayed()
        rule.onNodeWithText(text(R.string.nivela_settings_note)).assertExists()
        rule.onNodeWithContentDescription(text(R.string.nivela_settings)).performClick()
        val intent = shadowOf(rule.activity).nextStartedActivity
        assertEquals(MainActivity::class.java.name, intent.component?.className)
        assertEquals("settings", intent.getStringExtra("nivela.screen"))
    }

    @Test
    fun `el tema elegido se conserva al recrear`() {
        rule.onNodeWithContentDescription(text(R.string.nivela_theme_dark)).performClick()
        rule.activityRule.scenario.recreate()
        rule.onNodeWithContentDescription(text(R.string.nivela_theme_light)).assertIsDisplayed()
    }
}
