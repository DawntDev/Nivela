// SPDX-License-Identifier: GPL-3.0-or-later
package dev.dawnt.nivela

import android.app.Application
import android.content.pm.ActivityInfo
import androidx.activity.ComponentActivity
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.performClick
import dev.dawnt.nivela.ui.NivelaTheme
import dev.dawnt.nivela.ui.SplashOverlay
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
}
