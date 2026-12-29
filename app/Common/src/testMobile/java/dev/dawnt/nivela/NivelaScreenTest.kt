// SPDX-License-Identifier: GPL-3.0-or-later
package dev.dawnt.nivela

import android.app.Application
import android.content.pm.ActivityInfo
import android.graphics.Bitmap
import android.graphics.Canvas
import androidx.activity.ComponentActivity
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.click
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onFirst
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.swipe
import dev.dawnt.nivela.alarm.Alarm
import dev.dawnt.nivela.alarm.AlarmState
import dev.dawnt.nivela.data.EmbeddedServerStatus
import dev.dawnt.nivela.data.GlucoseSnapshot
import dev.dawnt.nivela.data.Origin
import dev.dawnt.nivela.data.Problem
import dev.dawnt.nivela.data.ServerConfig
import dev.dawnt.nivela.data.ServerProblem
import dev.dawnt.nivela.data.Settings
import dev.dawnt.nivela.data.Tone
import dev.dawnt.nivela.domain.AlarmKind
import dev.dawnt.nivela.domain.DiaryEvent
import dev.dawnt.nivela.domain.EventKind
import dev.dawnt.nivela.domain.GlucoseReading
import dev.dawnt.nivela.domain.GlucoseUnit
import dev.dawnt.nivela.domain.SensorFamily
import dev.dawnt.nivela.domain.SensorInfo
import dev.dawnt.nivela.domain.TargetRange
import dev.dawnt.nivela.domain.Trend
import dev.dawnt.nivela.ui.AlarmScreen
import dev.dawnt.nivela.ui.Nav
import dev.dawnt.nivela.ui.NivelaActions
import dev.dawnt.nivela.ui.NivelaScreen
import dev.dawnt.nivela.ui.NivelaTheme
import dev.dawnt.nivela.ui.NivelaUi
import dev.dawnt.nivela.ui.Tab
import java.io.File
import kotlin.math.PI
import kotlin.math.sin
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

    private var ui by mutableStateOf(NivelaUi(GlucoseSnapshot(day(142.0), 1.2f, sensor = "3MH00ABCDEF"), history = day(142.0)))
    private var dark by mutableStateOf(false)
    private val nav = Nav()
    private val opened = mutableListOf<Screen>()
    private val fixed = mutableListOf<Problem>()
    private var tests = 0

    private val actions = object : NivelaActions {
        override fun update(change: (Settings) -> Settings) { ui = ui.copy(settings = change(ui.settings)) }
        override fun setMmol(mmol: Boolean) { ui = ui.copy(snapshot = ui.snapshot?.copy(unit = if (mmol) GlucoseUnit.MmolL else GlucoseUnit.MgDl)) }
        override fun setRange(range: TargetRange) = update { it.copy(range = range) }
        override fun preview(tone: Tone) = Unit
        override fun testAlarm() { tests++ }
        override fun stopAlarm() { ui = ui.copy(alarmRinging = false) }
        override fun fix(problem: Problem) { fixed += problem }
        override fun addEvent(kind: EventKind, amount: Double?, name: String?): String {
            ui = ui.copy(events = ui.events + DiaryEvent("nuevo", NOW - MIN, kind, amount, name))
            return "nuevo"
        }
        override fun removeEvent(id: String) { ui = ui.copy(events = ui.events.filterNot { it.id == id }) }
        override fun open(screen: Screen) { opened += screen }
        override suspend fun connect(config: ServerConfig): ServerProblem? {
            if (config.secret != "buena") return ServerProblem.Unauthorized
            update { it.copy(server = config) }
            return null
        }
    }

    private fun text(id: Int, vararg args: Any) = rule.activity.getString(id, *args)
    private val chart get() = rule.onNode(SemanticsMatcher.keyIsDefined(SemanticsActions.SetProgress))
    private val hint get() = rule.onNodeWithText(text(R.string.nivela_chart_hint))
    private fun tap(id: Int) { rule.onNodeWithText(text(id)).performClick(); settle() }
    private fun scrollAndTap(id: Int) { rule.onNodeWithText(text(id)).performScrollTo().performClick(); settle() }
    private fun openSettings() { rule.onNodeWithContentDescription(text(R.string.nivela_settings)).performClick(); settle() }

    private fun show() {
        rule.setContent { NivelaScreen(ui, NOW, dark, actions, nav) }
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
    fun `tocar la curva senala una lectura`() {
        show()
        hint.assertExists()
        chart.performTouchInput { click(center) }
        settle()
        hint.assertDoesNotExist()
        shoot("cursor")
    }

    @Test
    fun `arrastrar en horizontal senala y en vertical desplaza la pagina`() {
        show()
        chart.performTouchInput { swipe(center, center.copy(y = center.y - 300f)) }
        settle()
        hint.assertExists()
        chart.performScrollTo()
        chart.performTouchInput { swipe(centerLeft.copy(x = 200f), center) }
        settle()
        hint.assertDoesNotExist()
    }

    @Test
    fun `con lector de pantalla se recorre lectura a lectura`() {
        show()
        chart.performSemanticsAction(SemanticsActions.SetProgress) { it(0f) }
        settle()
        hint.assertDoesNotExist()
    }

    @Test
    fun `cambia de periodo`() {
        show()
        rule.onNodeWithText(text(R.string.nivela_hours, 24)).performClick()
        settle()
        assertEquals(24, nav.hours)
        rule.onNodeWithText(text(R.string.nivela_hours, 24)).assertIsSelected()
    }

    @Test
    fun `los cuatro destinos se abren y ninguno menciona Nightscout`() {
        ui = ui.copy(sensors = listOf(libre))
        show()
        for (tab in listOf(R.string.nivela_tab_history, R.string.nivela_tab_sensor, R.string.nivela_tab_home, R.string.nivela_tab_today)) {
            rule.onNode(hasText(text(tab)) and SemanticsMatcher.expectValue(SemanticsProperties.Role, Role.Tab)).performClick()
            settle()
            rule.onAllNodesWithText("Nightscout", substring = true, ignoreCase = true).assertCountEquals(0)
        }
        openSettings()
        rule.onAllNodesWithText("Nightscout", substring = true, ignoreCase = true).assertCountEquals(0)
        scrollAndTap(R.string.nivela_advanced)
        rule.onNodeWithText(text(R.string.nivela_compat)).assertExists()
        rule.onAllNodesWithText(text(R.string.nivela_open)).onFirst().performScrollTo().performClick()
        settle()
        assertEquals(listOf(Screen.Compat), opened)
    }

    @Test
    fun `registrar se puede deshacer`() {
        show()
        rule.onNodeWithContentDescription(text(R.string.nivela_log)).performClick()
        settle()
        rule.onNodeWithText("Café, 20 g").performClick()
        settle()
        assertEquals(EventKind.Carbs, ui.events.single().kind)
        tap(R.string.nivela_undo)
        assertEquals(emptyList<DiaryEvent>(), ui.events)
    }

    @Test
    fun `apagar la alarma urgente avisa y se puede deshacer`() {
        show()
        openSettings()
        scrollAndTap(R.string.nivela_alarm_urgent)
        assertEquals(false, ui.settings.alarms.urgent)
        tap(R.string.nivela_undo)
        assertEquals(true, ui.settings.alarms.urgent)
        scrollAndTap(R.string.nivela_test_alarm)
        assertEquals(1, tests)
    }

    @Test
    fun `el aviso ofrece corregir lo mas grave`() {
        ui = ui.copy(problems = setOf(Problem.Battery, Problem.Volume))
        show()
        rule.onNodeWithText(text(R.string.nivela_muted_title)).performScrollTo().performClick()
        settle()
        tap(R.string.nivela_raise_volume)
        assertEquals(listOf(Problem.Volume), fixed)
    }

    @Test
    fun `el rango estricto cambia el objetivo y la unidad se cambia al momento`() {
        show()
        openSettings()
        scrollAndTap(R.string.nivela_range_tight)
        assertEquals(TargetRange.Tight, ui.settings.range)
        rule.onNodeWithText("mmol/L").performScrollTo().performClick()
        settle()
        rule.onAllNodesWithText("3.9–7.8").onFirst().assertExists()
        rule.onNodeWithContentDescription(text(R.string.nivela_limit_low)).performSemanticsAction(SemanticsActions.SetProgress) { it(88f) }
        settle()
        assertEquals(TargetRange(90, 140), ui.settings.range)
    }

    @Test
    fun `el servidor solo se guarda si responde`() {
        show()
        rule.onNode(hasText(text(R.string.nivela_tab_home))).performClick()
        settle()
        tap(R.string.nivela_server_connect)
        rule.onNodeWithContentDescription(text(R.string.nivela_server_address)).performTextInput("casa.local:8080")
        rule.onNodeWithContentDescription(text(R.string.nivela_server_key)).performTextInput("mala")
        tap(R.string.nivela_server_do_connect)
        rule.onNodeWithText(text(R.string.nivela_server_unauthorized)).assertExists()
        assertEquals(null, ui.settings.server)
        rule.onNodeWithContentDescription(text(R.string.nivela_server_key)).performTextReplacement("buena")
        tap(R.string.nivela_server_do_connect)
        assertEquals(ServerConfig("http://casa.local:8080", "buena"), ui.settings.server)
        assertEquals(null, nav.sheet)
    }

    @Test
    fun `las lecturas de casa llevan su distintivo y no se calibran`() {
        ui = ui.copy(snapshot = ui.snapshot!!.copy(origin = Origin.Home), sensors = listOf(libre))
        show()
        rule.onNodeWithText(text(R.string.nivela_from_home)).assertIsDisplayed()
        nav.tab = Tab.Sensor
        settle()
        rule.onNodeWithText(text(R.string.nivela_calibrate_now)).performScrollTo().assertIsNotEnabled()
    }

    @Test
    fun `el servidor embebido no finge funcionar y al arrancar ensena su direccion`() {
        nav.tab = Tab.Home
        show()
        rule.onNodeWithText(text(R.string.nivela_embedded)).assertIsNotEnabled()
        ui = ui.copy(embedded = EmbeddedServerStatus.Stopped, lanAddress = "192.168.1.34")
        settle()
        scrollAndTap(R.string.nivela_embedded)
        assertEquals(true, ui.settings.embeddedServer)
        ui = ui.copy(embedded = EmbeddedServerStatus.Running(17580))
        settle()
        rule.onNodeWithText("http://192.168.1.34:17580", substring = true).assertExists()
    }

    @Test
    fun `sin datos, cargando o sin motor no inventa cifras`() {
        ui = NivelaUi()
        show()
        rule.onNodeWithText(text(R.string.nivela_loading)).assertIsDisplayed()
        ui = NivelaUi(GlucoseSnapshot())
        settle()
        rule.onNodeWithText(text(R.string.nivela_waiting)).assertIsDisplayed()
        shoot("empty")
        ui = NivelaUi(GlucoseSnapshot(engineFailed = true))
        settle()
        rule.onNodeWithText(text(R.string.nivela_engine_failed)).assertIsDisplayed()
    }

    @Test
    fun `una lectura de hace 40 minutos se marca como antigua`() {
        ui = NivelaUi(GlucoseSnapshot(day(142.0, NOW - 40 * MIN), 1.2f))
        show()
        rule.onNodeWithText(text(R.string.nivela_no_data_since, text(R.string.nivela_minutes_ago, 40))).assertIsDisplayed()
        shoot("stale")
    }

    @Test
    fun `en modo mesita la alarma se detiene con un boton`() {
        nav.bedside = true
        ui = NivelaUi(GlucoseSnapshot(day(58.0), -2.4f), alarmRinging = true)
        show()
        shoot("night-ringing")
        tap(R.string.nivela_stop_alarm)
        assertEquals(false, ui.alarmRinging)
        shoot("night")
        tap(R.string.nivela_exit)
        assertEquals(false, nav.bedside)
    }

    @Test
    @Config(qualifiers = "+w320dp-h3400dp")
    fun `pantalla estrecha con letra al doble`() {
        RuntimeEnvironment.setFontScale(2f)
        ui = ui.copy(sensors = listOf(libre), problems = setOf(Problem.Battery, Problem.Dnd))
        show()
        shoot("large-today")
        for (tab in Tab.entries.drop(1)) {
            nav.tab = tab
            shoot("large-${tab.name.lowercase()}")
        }
        openSettings()
        shoot("large-settings")
        rule.onNodeWithText(text(R.string.nivela_test_alarm)).assertIsDisplayed()
    }

    @Test
    @Config(qualifiers = "+w891dp-h411dp-land")
    fun `telefono acostado`() {
        show()
        shoot("land")
        nav.bedside = true
        ui = ui.copy(alarmRinging = true)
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
        openSettings()
        shoot("wide-settings")
        rule.onNodeWithText(text(R.string.nivela_alarms)).assertIsDisplayed()
    }

    @Test
    fun `la pantalla de alarma tiene un solo boton y confirma hasta cuando calla`() {
        val alarm = Alarm(AlarmKind.Urgent, 48.0, NOW, -9.0, Trend.Down, GlucoseUnit.MgDl)
        var state by mutableStateOf<AlarmState>(AlarmState.Ringing(alarm))
        rule.setContent { NivelaTheme(true) { AlarmScreen(state, { state = AlarmState.Silenced(alarm, NOW + 15 * MIN) }, { state = AlarmState.Quiet }) } }
        settle()
        rule.onNodeWithText(text(R.string.nivela_alarm_urgent_title)).assertIsDisplayed()
        shoot("alarm")
        tap(R.string.nivela_silence)
        rule.onNodeWithText(text(R.string.nivela_silenced)).assertIsDisplayed()
        tap(R.string.nivela_open_nivela)
        assertEquals(AlarmState.Quiet, state)
    }
}

private val libre = SensorInfo("3MH00ABCDEF", SensorFamily.Libre, NOW - 5 * 24 * 60 * MIN, NOW + 9 * 24 * 60 * MIN, -54, NOW - 2 * MIN)
