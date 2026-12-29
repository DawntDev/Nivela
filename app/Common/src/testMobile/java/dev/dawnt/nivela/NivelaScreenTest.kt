// SPDX-License-Identifier: GPL-3.0-or-later
package dev.dawnt.nivela

import android.app.Application
import android.content.pm.ActivityInfo
import android.graphics.Bitmap
import android.graphics.Canvas
import androidx.activity.ComponentActivity
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.click
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.swipe
import dev.dawnt.nivela.data.GlucoseSnapshot
import dev.dawnt.nivela.domain.GlucoseReading
import dev.dawnt.nivela.domain.GlucoseUnit
import dev.dawnt.nivela.ui.NivelaScreen
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.rules.ExternalResource
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import tk.glucodata.NivelaBridge.Screen
import tk.glucodata.R
import java.io.File
import kotlin.math.PI
import kotlin.math.sin

private const val MIN = 60_000L
private const val NOW = 1_767_024_000_000L

/** Un día con comida, bajada nocturna y un hueco de señal; termina en [last]. */
private fun day(last: Double, endMs: Long = NOW - 2 * MIN) = List(288) { i ->
    val x = i / 287.0
    val wave = 128 + 62 * sin(x * 5 * PI) + 28 * sin(x * 13)
    val blend = ((i - 262) / 25.0).coerceIn(0.0, 1.0)
    GlucoseReading(endMs - (287 - i) * 5 * MIN, wave * (1 - blend) + last * blend)
}.filterIndexed { i, _ -> i !in 236..243 }

/**
 * Pantalla real con datos fijos. Application en vez de Applic: así no se carga la biblioteca nativa.
 * Con NIVELA_SHOTS=<carpeta> guarda capturas para revisarlas a ojo; sin ella no escribe nada.
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(application = Application::class, sdk = [35], qualifiers = "es-w411dp-h891dp-xhdpi")
class NivelaScreenTest {
    // La actividad vacía de las pruebas se registra aquí para no añadirla al manifiesto de la app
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

    private var snapshot by mutableStateOf<GlucoseSnapshot?>(GlucoseSnapshot(day(142.0), 1.2f, sensor = "3MH00ABCDEF"))
    private var hours by mutableIntStateOf(6)
    private var dark by mutableStateOf(false)
    private var night by mutableStateOf(false)
    private var ringing by mutableStateOf(false)
    private val opened = mutableListOf<Screen>()

    private fun text(id: Int, vararg args: Any) = rule.activity.getString(id, *args)
    private val chart get() = rule.onNode(SemanticsMatcher.keyIsDefined(SemanticsActions.SetProgress))
    private val clear get() = hasContentDescription(text(R.string.nivela_clear))

    private fun show() {
        rule.setContent {
            NivelaScreen(
                snapshot, NOW, hours, dark, night, ringing,
                onHours = { hours = it }, onToggleTheme = { dark = !dark }, onBedside = { night = it },
                onStopAlarm = { ringing = false }, onOpen = { opened += it },
            )
        }
        settle()
    }

    private fun settle() = rule.waitForIdle()

    private fun shoot(name: String) {
        val folder = System.getenv("NIVELA_SHOTS") ?: return
        settle()
        rule.runOnUiThread {
            val view = rule.activity.window.decorView
            val bitmap = Bitmap.createBitmap(view.width, view.height, Bitmap.Config.ARGB_8888)
            view.draw(Canvas(bitmap))
            File(folder, "$name.png").outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 90, it) }
        }
    }

    @Test
    fun `tocar la curva senala una lectura y quitarla la suelta`() {
        show()
        chart.performTouchInput { click(center) }
        settle()
        rule.onNode(clear).assertIsDisplayed()
        shoot("cursor")
        rule.onNode(clear).performClick()
        settle()
        rule.onNode(clear).assertDoesNotExist()
    }

    @Test
    fun `arrastrar en horizontal senala y en vertical desplaza la pagina`() {
        show()
        chart.performTouchInput { swipe(center, center.copy(y = center.y - 300f)) }
        settle()
        rule.onNode(clear).assertDoesNotExist()
        chart.performScrollTo()
        chart.performTouchInput { swipe(centerLeft.copy(x = 200f), center) }
        settle()
        rule.onNode(clear).assertExists()
    }

    @Test
    fun `con lector de pantalla se recorre lectura a lectura`() {
        show()
        chart.performSemanticsAction(SemanticsActions.SetProgress) { it(0f) }
        settle()
        rule.onNode(clear).assertExists()
    }

    @Test
    fun `cambia de periodo`() {
        show()
        rule.onNodeWithText(text(R.string.nivela_hours, 24)).performClick()
        settle()
        assertEquals(24, hours)
        rule.onNodeWithText(text(R.string.nivela_hours, 24)).assertIsSelected()
    }

    @Test
    fun `cada acceso abre su pantalla clasica`() {
        show()
        for (name in listOf(R.string.nivela_pair, R.string.nivela_sensors, R.string.nivela_nightscout, R.string.nivela_classic)) {
            rule.onNodeWithText(text(name)).performScrollTo().performClick()
            settle()
        }
        assertEquals(listOf(Screen.Pair, Screen.Sensors, Screen.Nightscout, Screen.Classic), opened)
    }

    @Test
    fun `sin datos, cargando o sin motor no inventa cifras`() {
        snapshot = null
        show()
        rule.onNodeWithText(text(R.string.nivela_loading)).assertIsDisplayed()
        snapshot = GlucoseSnapshot()
        settle()
        rule.onNodeWithText(text(R.string.nivela_waiting)).assertIsDisplayed()
        rule.onNodeWithText(text(R.string.nivela_no_data)).assertExists()
        shoot("empty")
        snapshot = GlucoseSnapshot(engineFailed = true)
        settle()
        rule.onNodeWithText(text(R.string.nivela_engine_failed)).assertIsDisplayed()
    }

    @Test
    fun `una lectura de hace 40 minutos se marca como antigua`() {
        snapshot = GlucoseSnapshot(day(142.0, NOW - 40 * MIN), 1.2f)
        show()
        rule.onNodeWithText(text(R.string.nivela_stale)).assertIsDisplayed()
        shoot("stale")
    }

    @Test
    fun `en modo mesita la alarma se detiene con un boton`() {
        night = true
        ringing = true
        snapshot = GlucoseSnapshot(day(58.0), -2.4f)
        show()
        shoot("night-ringing")
        rule.onNodeWithText(text(R.string.nivela_stop_alarm)).assertIsDisplayed().performClick()
        settle()
        assertEquals(false, ringing)
        shoot("night")
        rule.onNodeWithText(text(R.string.nivela_exit)).performClick()
        settle()
        rule.onNodeWithContentDescription(text(R.string.nivela_name)).assertIsDisplayed()
    }

    @Test
    @Config(qualifiers = "+h2300dp")
    fun `pagina completa en los dos temas`() {
        show()
        shoot("full-light")
        dark = true
        snapshot = GlucoseSnapshot(day(214.0), 3.4f, GlucoseUnit.MmolL, "3MH00ABCDEF")
        hours = 24
        settle()
        shoot("full-dark")
        dark = false
        settle()
        shoot("full-high-light")
        snapshot = GlucoseSnapshot(day(61.0), -1.4f, sensor = "3MH00ABCDEF")
        settle()
        shoot("full-low-light")
        rule.onNodeWithText(text(R.string.nivela_footer)).assertIsDisplayed()
    }

    @Test
    @Config(qualifiers = "+w320dp-h3400dp")
    fun `pantalla estrecha con letra al doble`() {
        RuntimeEnvironment.setFontScale(2f)
        show()
        shoot("large-text")
        rule.onNodeWithText(text(R.string.nivela_bedside)).assertIsDisplayed()
    }

    @Test
    @Config(qualifiers = "+w891dp-h411dp-land")
    fun `telefono acostado`() {
        show()
        shoot("land")
        night = true
        ringing = true
        settle()
        shoot("land-night-ringing")
        rule.onNodeWithText(text(R.string.nivela_stop_alarm)).assertIsDisplayed()
        rule.onNodeWithText(text(R.string.nivela_exit)).assertIsDisplayed()
    }

    @Test
    @Config(qualifiers = "+w1000dp-h1700dp")
    fun `ventana ancha`() {
        show()
        shoot("wide")
        rule.onNodeWithText(text(R.string.nivela_shortcuts)).assertIsDisplayed()
    }
}
