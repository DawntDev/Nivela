// SPDX-License-Identifier: GPL-3.0-or-later
package dev.dawnt.nivela

import dev.dawnt.nivela.data.PeriodData
import dev.dawnt.nivela.data.ClarityProblem
import dev.dawnt.nivela.data.ClarityState
import dev.dawnt.nivela.data.EngineTrialState
import uniffi.nivela_core.TrialReport
import org.junit.Assert.assertFalse
import android.app.Activity
import android.app.Application
import android.content.Intent
import android.content.pm.ActivityInfo
import android.graphics.Bitmap
import android.graphics.Canvas
import androidx.activity.ComponentActivity
import androidx.compose.runtime.State
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsNotSelected
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.click
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.hasTextExactly
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.longClick
import androidx.compose.ui.test.onAllNodesWithContentDescription
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onFirst
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.hasContentDescriptionExactly
import androidx.compose.ui.test.isToggleable
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performSemanticsAction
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
import dev.dawnt.nivela.data.Lookup
import dev.dawnt.nivela.data.MeshNode
import dev.dawnt.nivela.data.NodeUpdate
import dev.dawnt.nivela.data.OnlineFoods
import dev.dawnt.nivela.data.Origin
import dev.dawnt.nivela.data.PairCode
import dev.dawnt.nivela.data.PairResult
import dev.dawnt.nivela.data.Problem
import dev.dawnt.nivela.data.ServerConfig
import dev.dawnt.nivela.data.PairedDevice
import dev.dawnt.nivela.data.ServerException
import dev.dawnt.nivela.data.ServerProblem
import dev.dawnt.nivela.data.ServerStatus
import dev.dawnt.nivela.data.Settings
import dev.dawnt.nivela.data.Tone
import dev.dawnt.nivela.domain.AlarmKind
import dev.dawnt.nivela.domain.Food
import dev.dawnt.nivela.domain.LabelReading
import dev.dawnt.nivela.ui.FoodActions
import dev.dawnt.nivela.domain.DiaryEvent
import dev.dawnt.nivela.domain.EventKind
import dev.dawnt.nivela.domain.PersonalForecast
import dev.dawnt.nivela.domain.GlucoseReading
import dev.dawnt.nivela.domain.GlucoseUnit
import dev.dawnt.nivela.domain.LinkEvent
import dev.dawnt.nivela.domain.LinkKind
import dev.dawnt.nivela.domain.FingerCalibration
import dev.dawnt.nivela.domain.LinkStep
import dev.dawnt.nivela.domain.PairProblem
import dev.dawnt.nivela.domain.PairStep
import dev.dawnt.nivela.domain.PastSensor
import dev.dawnt.nivela.domain.SensorAdjustment
import dev.dawnt.nivela.domain.SensorDetail
import dev.dawnt.nivela.domain.SensorTask
import dev.dawnt.nivela.ui.NfcState
import dev.dawnt.nivela.ui.SensorActions
import dev.dawnt.nivela.domain.SensorFamily
import dev.dawnt.nivela.domain.SensorInfo
import dev.dawnt.nivela.domain.TargetRange
import dev.dawnt.nivela.domain.Trend
import dev.dawnt.nivela.ui.AlarmScreen
import dev.dawnt.nivela.ui.Dates
import dev.dawnt.nivela.ui.HeroColors
import dev.dawnt.nivela.ui.HeroState
import dev.dawnt.nivela.ui.animateHero
import dev.dawnt.nivela.ui.colorsFor
import dev.dawnt.nivela.ui.Nav
import dev.dawnt.nivela.ui.NivelaActions
import dev.dawnt.nivela.ui.NivelaScreen
import dev.dawnt.nivela.ui.NivelaTheme
import dev.dawnt.nivela.ui.NivelaUi
import dev.dawnt.nivela.ui.Sheet
import dev.dawnt.nivela.ui.Tab
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.OutputStream
import java.util.Locale
import kotlin.math.PI
import kotlin.math.sin
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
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
private const val DAY = 24 * 60 * MIN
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
    private var alarmReminders = 0

    private val actions = object : NivelaActions {
        override val foods = object : FoodActions {
            override fun save(food: Food) { ui = ui.copy(foods = ui.foods.copy(foods = listOf(food) + ui.foods.foods.filterNot { it.id == food.id })) }
            override fun remove(food: Food) { ui = ui.copy(foods = ui.foods.copy(foods = ui.foods.foods.filterNot { it.id == food.id })) }
            override fun restore(food: Food) = save(food)
            override fun download() = Unit
            override suspend fun search(query: String) = OnlineFoods(emptyList())
            override suspend fun lookup(barcode: String) = Lookup.Missing(barcode)
            override suspend fun readLabel(photo: java.io.File): LabelReading? = null
        }
        override val sensors get() = engine
        override fun update(change: (Settings) -> Settings) { ui = ui.copy(settings = change(ui.settings)) }
        override fun setMmol(mmol: Boolean) { ui = ui.copy(snapshot = ui.snapshot?.copy(unit = if (mmol) GlucoseUnit.MmolL else GlucoseUnit.MgDl)) }
        override fun setRange(range: TargetRange) = update { it.copy(range = range) }
        override fun preview(tone: Tone) = Unit
        override fun testAlarm() { tests++ }
        override fun stopAlarm() {
            val ringing = (ui.alarmState as? AlarmState.Ringing)?.alarm
            ui = ui.copy(
                alarmState = if (ringing != null) AlarmState.Silenced(ringing, NOW + 15 * MIN) else AlarmState.Quiet,
            )
        }
        override fun dismissAlarm() {
            if (ui.alarmState is AlarmState.Silenced) ui = ui.copy(alarmState = AlarmState.Quiet)
        }
        override fun remindAlarm() { alarmReminders++ }
        override fun fix(problem: Problem) { fixed += problem }
        override fun addEvent(kind: EventKind, amount: Double?, name: String?, timeMs: Long?): String {
            ui = ui.copy(events = ui.events + DiaryEvent("nuevo", timeMs ?: (NOW - MIN), kind, amount, name))
            return "nuevo"
        }
        override fun saveEvent(event: DiaryEvent) { ui = ui.copy(events = ui.events.filterNot { it.id == event.id } + event) }
        override fun removeEvent(id: String) { ui = ui.copy(events = ui.events.filterNot { it.id == id }) }
        override fun open(screen: Screen) { opened += screen }
        override suspend fun connect(config: ServerConfig): ServerProblem? {
            if (config.secret != "buena") return ServerProblem.Unauthorized
            update { it.copy(server = config, embeddedServer = false) }
            return null
        }
        override suspend fun pair(code: PairCode): PairResult {
            pairs += code
            if (code.code == "CADUCO") return PairResult(false, ServerProblem.BadCode)
            update { it.copy(server = ServerConfig(code.server, "niv_dev_1"), embeddedServer = false) }
            return PairResult(true, null)
        }
        override suspend fun listMeshDevices(): Result<List<PairedDevice>> =
            meshProblem?.let { Result.failure(ServerException(it)) } ?: Result.success(listOf(PairedDevice("dev_1", "Laptop", "mesh-node", "Juegos", "", null, true)))
        override suspend fun revokeMeshDevice(deviceId: String) = meshProblem
        override suspend fun updateMeshNode(nodeId: String) = meshProblem.also { updatedNodes += nodeId }
        override fun clarityLogin() { clarityLogins++ }
        override fun shareText(text: String) { shared += text }
        override suspend fun period(fromMs: Long, toMs: Long) = askedPeriods.add(fromMs to toMs).let {
            PeriodData(ui.allReadings().filter { it.timeMs in fromMs until toMs }, ui.events.filter { it.timeMs in fromMs until toMs }, serverAnswers)
        }
        override fun shareFile(name: String, type: String, write: (OutputStream) -> Unit) {
            shared += "$name\n${ByteArrayOutputStream().also(write).toString("UTF-8")}"
        }
    }
    /** Un motor de mentira: apunta lo que se le pide y contesta al momento. */
    private inner class FakeSensors : SensorActions {
        val calls = mutableListOf<String>()
        var detail: SensorDetail? = null
        var steady = true
        var works = true
        var made = emptyList<FingerCalibration>()
        var nfc = NfcState.Ready
        var touched: ((PairStep) -> Unit)? = null
        override fun detail(name: String) = detail
        override fun setWarmup(name: String, minutes: Int) { detail = detail?.copy(warmup = minutes) }
        override fun searchAgain(name: String) { calls += "search" }
        override fun finish(name: String) { calls += "finish $name" }
        override fun useAgain(name: String) { calls += "use $name" }
        override fun past() = listOf(PastSensor("3MH0OLD", SensorFamily.Libre, NOW - 20 * DAY, NOW - 6 * DAY))
        override fun restart(name: String, report: (SensorTask) -> Unit) { calls += "restart"; report(SensorTask("Sent", done = true, ok = true)) }
        override fun calibrations() = made
        override fun canCalibrate(timeMs: Long) = steady
        override fun calibrate(value: Double, timeMs: Long): Boolean {
            if (works) made = listOf(FingerCalibration(timeMs, value, listOf(SensorAdjustment(libre.name, 1.0, -7.0)))) + made
            return true
        }
        override fun removeCalibration(timeMs: Long) { calls += "remove"; made = made.filterNot { it.timeMs == timeMs } }
        override fun cancelPairing(name: String) { calls += "cancel $name" }
        override fun pairModel(name: String, type: Int) = if (type == 3) PairStep.Transmitter(name) else PairStep.Done(name, SensorFamily.Sibionics)
        override fun pairAccount(name: String, id: Long) = PairStep.Done(name, SensorFamily.Sibionics).also { calls += "account $id" }
        override fun nfc() = nfc
        override fun listenNfc(found: ((PairStep) -> Unit)?) { touched = found }
    }
    private val engine = FakeSensors()
    private val askedPeriods = mutableListOf<Pair<Long, Long>>()
    private var serverAnswers = true
    private var clarityLogins = 0
    private var meshProblem: ServerProblem? = null
    private val updatedNodes = mutableListOf<String>()
    private val pairs = mutableListOf<PairCode>()
    private val shared = mutableListOf<String>()

    private fun text(id: Int, vararg args: Any) = rule.activity.getString(id, *args)
    private val chart get() = rule.onNode(SemanticsMatcher.keyIsDefined(SemanticsActions.SetProgress))
    private val hint get() = rule.onNodeWithText(text(R.string.nivela_chart_hint))
    private fun tap(id: Int) { rule.onNodeWithText(text(id)).performClick(); settle() }
    private fun scrollAndTap(id: Int) { rule.onNodeWithText(text(id)).performScrollTo().performClick(); settle() }
    private fun openShare() { rule.onNodeWithContentDescription(text(R.string.nivela_share_title)).performClick(); settle() }
    private fun openSettings() { rule.onNodeWithContentDescription(text(R.string.nivela_settings)).performClick(); settle() }

    private fun openAlarms() { openSettings(); scrollAndTap(R.string.nivela_alarms_setup) }
    private fun scrollAndSwitch(id: Int) { rule.onNode(hasContentDescriptionExactly(text(id)) and isToggleable()).performScrollTo().performClick(); settle() }

    private fun show() {
        rule.setContent { NivelaScreen(ui, NOW, dark, actions, nav) }
        settle()
    }

    private fun settle() = rule.waitForIdle()

    /** Elige un sensor en la hoja de emparejar; las marcas salen solas si no hay Bluetooth. */
    private fun pickFamily(family: SensorFamily) {
        val show = rule.onAllNodesWithText(text(R.string.nivela_pair_show_methods))
        if (show.fetchSemanticsNodes().isNotEmpty()) { show.onFirst().performClick(); settle() }
        rule.onAllNodes(hasText(family.label) and hasClickAction()).onFirst().performScrollTo().performClick()
        settle()
    }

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
    fun `al cambiar de zona el texto y el fondo de la cabecera cambian juntos`() {
        var zone by mutableStateOf(HeroState.High)
        lateinit var shown: State<HeroColors>
        rule.setContent { NivelaTheme(dark = false) { shown = animateHero(zone) } }
        settle()
        val from = shown.value
        val to = colorsFor(false).hero(HeroState.Ok)
        rule.mainClock.autoAdvance = false
        zone = HeroState.Ok
        settle()
        rule.mainClock.advanceTimeByFrame()
        rule.mainClock.advanceTimeByFrame()
        assertEquals("el texto no debe adelantarse al fondo", from.ink, shown.value.ink)
        rule.mainClock.advanceTimeBy(300)
        for (pick in listOf(HeroColors::background, HeroColors::ink, HeroColors::line, HeroColors::tint)) {
            assertTrue(pick.name, pick(shown.value) != pick(from) && pick(shown.value) != pick(to))
        }
        rule.mainClock.advanceTimeBy(600)
        assertEquals(to.background, shown.value.background)
        assertEquals(to.ink, shown.value.ink)
    }

    @Test
    fun `las cinco zonas y la falta de senal se distinguen por el color`() {
        for (night in listOf(false, true)) {
            val looks = HeroState.entries.map { colorsFor(night).hero(it).run { background to ink } }
            assertEquals("oscuro: $night", looks.size, looks.toSet().size)
        }
    }

    @Test
    fun `cada zona con su cabecera y el paso de una a otra`() {
        fun at(mgdl: Double) { ui = ui.copy(snapshot = GlucoseSnapshot(day(mgdl), 1.2f, sensor = "3MH00ABCDEF"), history = day(mgdl)) }
        show()
        for (night in listOf(false, true)) {
            dark = night
            val theme = if (night) "dark" else "light"
            for ((name, mgdl, label) in listOf(
                Triple("very-high", 268.0, R.string.nivela_zone_very_high), Triple("high", 196.0, R.string.nivela_zone_high),
                Triple("in-range", 118.0, R.string.nivela_zone_in_range), Triple("low", 64.0, R.string.nivela_zone_low),
                Triple("very-low", 48.0, R.string.nivela_zone_very_low),
            )) {
                at(mgdl)
                settle()
                rule.onNodeWithText(text(label)).assertIsDisplayed()
                shoot("zone-$theme-$name")
            }
            at(183.0)
            settle()
            rule.mainClock.autoAdvance = false
            at(178.0)
            settle()
            for (ms in 0..700 step 100) {
                shoot("shift-$theme-$ms")
                rule.mainClock.advanceTimeBy(100)
            }
            rule.mainClock.autoAdvance = true
            settle()
        }
    }

    @Test
    fun `una lectura atrasada no dice en vivo`() {
        show()
        rule.onNodeWithText("En vivo", substring = true).assertExists()
        ui = ui.copy(snapshot = ui.snapshot!!.let { it.copy(readings = it.readings.map { r -> r.copy(timeMs = r.timeMs - 8 * MIN) }) })
        settle()
        rule.onNodeWithText("En vivo", substring = true).assertDoesNotExist()
        rule.onNodeWithText("Última lectura hace 10 min").assertExists()
        shoot("late")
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
        rule.onNodeWithText(text(R.string.nivela_classic)).assertExists()
        rule.onAllNodesWithText(text(R.string.nivela_open)).onFirst().performScrollTo().performClick()
        settle()
        assertEquals(listOf(Screen.Classic), opened)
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
    fun `se registra con la hora en que fue`() {
        show()
        rule.onNodeWithContentDescription(text(R.string.nivela_log)).performClick()
        settle()
        rule.onNodeWithText("Hace 30 min").performClick()
        settle()
        shoot("registrar-hace-30")
        rule.onNodeWithText("Café, 20 g").performClick()
        settle()
        assertEquals(NOW - 30 * MIN, ui.events.single().timeMs)
        // Cada vez se empieza en ahora
        rule.onNodeWithContentDescription(text(R.string.nivela_log)).performClick()
        settle()
        assertTrue(nav.moment.isNow)
        rule.onNodeWithText(text(R.string.nivela_when_other)).performClick()
        settle()
        rule.onNodeWithContentDescription(text(R.string.nivela_wheel_day)).performSemanticsAction(SemanticsActions.SetProgress) { it(28f) }
        settle()
        shoot("registrar-otra-hora")
        assertEquals(NOW - 2 * DAY, nav.moment.atMs)
        rule.onNodeWithContentDescription(text(R.string.nivela_wheel_day)).performSemanticsAction(SemanticsActions.SetProgress) { it(30f) }
        rule.onNodeWithContentDescription(text(R.string.nivela_wheel_hour)).performSemanticsAction(SemanticsActions.SetProgress) { it(23f) }
        settle()
        assertEquals("nunca en el futuro", NOW, nav.moment.atMs)
    }

    @Test
    fun `un registro se abre, se corrige, se borra y se recupera`() {
        ui = ui.copy(events = listOf(DiaryEvent("a", NOW - 40 * MIN, EventKind.Insulin, 4.0, "Insulina rápida"), DiaryEvent("b", NOW - 90 * MIN, EventKind.Exercise, 30.0, "Caminata")))
        show()
        shoot("hoy-con-registros")
        rule.onNodeWithText("Caminata, 30 min").performScrollTo().performClick()
        settle()
        shoot("registro")
        rule.onNodeWithText(text(R.string.nivela_save)).assertIsNotEnabled()
        rule.onNodeWithContentDescription(text(R.string.nivela_more)).performClick()
        tap(R.string.nivela_save)
        assertEquals(DiaryEvent("b", NOW - 90 * MIN, EventKind.Exercise, 35.0, "Caminata"), ui.events.single { it.id == "b" })
        tap(R.string.nivela_undo)
        assertEquals(30.0, ui.events.single { it.id == "b" }.amount!!, 0.0)
        rule.onNodeWithText("Insulina rápida, 4 U").performScrollTo().performClick()
        settle()
        tap(R.string.nivela_food_delete)
        assertEquals(listOf("b"), ui.events.map { it.id })
        tap(R.string.nivela_undo)
        assertEquals(setOf("a", "b"), ui.events.map { it.id }.toSet())
    }

    @Test
    fun `apagar la alarma urgente avisa y se puede deshacer`() {
        show()
        openAlarms()
        scrollAndSwitch(R.string.nivela_alarm_urgent)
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
        rule.onAllNodesWithText(text(R.string.nivela_from_home)).onFirst().assertIsDisplayed()
        nav.tab = Tab.Sensor
        settle()
        rule.onNodeWithContentDescription(text(R.string.nivela_calibrate)).performClick()
        settle()
        rule.onNodeWithText(text(R.string.nivela_calibrate_old)).assertIsDisplayed()
        rule.onNodeWithText(text(R.string.nivela_calibrate_now)).assertIsNotEnabled()
    }

    @Test
    fun `el servidor embebido no finge funcionar y al arrancar ensena su direccion y desactiva otro servidor`() {
        nav.tab = Tab.Home
        show()
        rule.onNodeWithText(text(R.string.nivela_source_phone_only)).assertIsDisplayed()
        rule.onNodeWithText(text(R.string.nivela_embedded)).performScrollTo().assertIsNotEnabled()
        ui = ui.copy(embedded = EmbeddedServerStatus.Stopped, lanAddress = "192.168.1.34")
        settle()
        scrollAndTap(R.string.nivela_embedded)
        assertEquals(true, ui.settings.embeddedServer)
        ui = ui.copy(embedded = EmbeddedServerStatus.Running(17580))
        settle()
        rule.onNodeWithText(text(R.string.nivela_source_embedded)).performScrollTo().assertIsDisplayed()
        rule.onNodeWithText(text(R.string.nivela_server_disabled_by_embedded)).performScrollTo().assertIsDisplayed()
        rule.onNodeWithText(text(R.string.nivela_server_connect)).performScrollTo().assertIsNotEnabled()
        rule.onNodeWithText("http://192.168.1.34:17580", substring = true).performScrollTo().assertExists()
    }

    @Test
    fun `con homelab conectado desactiva el servidor embebido con aviso y oculta el QR suelto`() {
        nav.tab = Tab.Home
        ui = ui.copy(
            sensors = listOf(libre),
            embedded = EmbeddedServerStatus.Stopped,
            settings = ui.settings.copy(server = ServerConfig("https://nivela.example.com", "tok")),
        )
        show()
        rule.onAllNodesWithText("nivela.example.com").assertCountEquals(1)
        rule.onNodeWithText(text(R.string.nivela_flow_receiving)).assertIsDisplayed()
        rule.onNodeWithText(text(R.string.nivela_flow_phone)).assertIsDisplayed()
        rule.onNodeWithText(text(R.string.nivela_link_qr)).assertDoesNotExist()
        rule.onNodeWithText(text(R.string.nivela_embedded)).performScrollTo().assertIsNotEnabled()
        rule.onNodeWithText(text(R.string.nivela_embedded_disabled_by_server, "nivela.example.com")).performScrollTo().assertIsDisplayed()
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
        ui = NivelaUi(GlucoseSnapshot(day(58.0), -2.4f), alarmState = AlarmState.Ringing(Alarm(AlarmKind.Low, 58.0, NOW, -12.0, Trend.Down, GlucoseUnit.MgDl)))
        show()
        shoot("night-ringing")
        tap(R.string.nivela_silence)
        assertTrue(ui.alarmState is AlarmState.Silenced)
        shoot("night")
        tap(R.string.nivela_exit)
        assertEquals(false, nav.bedside)
    }

    /** Un mes de datos, con el día 5 hacia atrás sin sensor y comidas repartidas. */
    private fun month() {
        val readings = List(30 * 96) { i ->
            val x = (i % 96) / 96.0
            GlucoseReading(NOW - 2 * MIN - (30 * 96 - 1 - i) * 15 * MIN, 132 + 48 * sin(x * 4 * PI) + 34 * sin(i / 37.0) + 12 * sin(i * 1.7))
        }.filter { NOW - it.timeMs !in 5 * DAY..6 * DAY }
        ui = ui.copy(
            snapshot = ui.snapshot!!.copy(readings = readings.filter { it.timeMs > NOW - 25 * 60 * MIN }), history = readings, sensors = listOf(libre),
            events = List(12) { DiaryEvent("e$it", NOW - (12 - it) * 14 * 60 * MIN, if (it % 2 == 0) EventKind.Carbs else EventKind.Insulin, 10.0 + it) },
        )
    }

    private fun day(ago: Int) = rule.onNode(
        // La gráfica también nombra el día; solo los de la tira se pueden elegir
        hasContentDescription(Dates(Locale("es")).day(NOW - ago * DAY), substring = true) and SemanticsMatcher.keyIsDefined(SemanticsProperties.Role),
    )

    @Test
    fun `Hoy ensena el resumen, las franjas y lo anotado, sin repetir el boton mas ni el modo mesita`() {
        month()
        ui = ui.copy(events = ui.events + DiaryEvent("hoy", NOW - 60 * MIN, EventKind.Insulin, 4.0))
        show()
        for (id in listOf(
            R.string.nivela_average_today, R.string.nivela_min_today, R.string.nivela_max_today, R.string.nivela_parts_today, R.string.nivela_part_dawn,
            R.string.nivela_part_night,
        )) rule.onNodeWithText(text(id)).performScrollTo().assertIsDisplayed()
        rule.onNodeWithText("Insulina, 4", substring = true).performScrollTo().assertIsDisplayed()
        for (id in listOf(R.string.nivela_event_exercise, R.string.nivela_bedside, R.string.nivela_alarms_off, R.string.nivela_sensor_ended)) rule.onNodeWithText(text(id)).assertDoesNotExist()
        shoot("today-rich")
        rule.onNodeWithContentDescription(text(R.string.nivela_bedside)).performScrollTo().performClick()
        settle()
        assertEquals(true, nav.bedside)
    }

    @Test
    fun `Hoy solo avisa si las alarmas estan apagadas o el sensor termino`() {
        ui = ui.copy(sensors = listOf(libre.copy(endMs = NOW - DAY)), settings = ui.settings.copy(monitor = false))
        show()
        shoot("today-warnings")
        scrollAndTap(R.string.nivela_alarms_off)
        assertEquals(Sheet.Settings, nav.sheet)
        nav.close()
        settle()
        scrollAndTap(R.string.nivela_sensor_ended)
        assertEquals(Tab.Sensor, nav.tab)
        nav.tab = Tab.Today
        ui = ui.copy(sensors = listOf(libre), settings = ui.settings.copy(monitor = true))
        settle()
        rule.onNodeWithText(text(R.string.nivela_alarms_off)).assertDoesNotExist()
        rule.onNodeWithText(text(R.string.nivela_sensor_ended)).assertDoesNotExist()
    }

    @Test
    fun `lo registrado con el boton mas aparece en Hoy`() {
        show()
        rule.onNodeWithContentDescription(text(R.string.nivela_log)).performClick()
        settle()
        assertEquals("el botón + no elige por nadie", null, nav.logKind)
        nav.close()
        nav.log(EventKind.Carbs)
        settle()
        scrollAndTap(R.string.nivela_save)
        assertEquals(15.0, ui.events.single().amount!!, 0.0)
        rule.onNodeWithText("Carbohidratos, 15 g").performScrollTo().assertIsDisplayed()
    }

    @Test
    fun `el boton mas se mete en la barra al bajar y sale al subir`() {
        month()
        show()
        val plus = { rule.onAllNodesWithContentDescription(text(R.string.nivela_log)) }
        val page = rule.onAllNodes(SemanticsMatcher.keyIsDefined(SemanticsActions.ScrollBy)).onFirst()
        fun by(px: Float) { page.performSemanticsAction(SemanticsActions.ScrollBy) { it(0f, px) }; settle() }
        plus().assertCountEquals(1)
        shoot("drop-out")
        by(300f)
        plus().assertCountEquals(0)
        shoot("drop-in")
        by(-120f)
        plus().assertCountEquals(1)
        by(9_000f)
        plus().assertCountEquals(0)
        shoot("drop-end")
        by(-100f)
        plus().assertCountEquals(0)
        by(-9_000f)
        plus().assertCountEquals(1)
    }

    @Test
    fun `Historial elige un dia, arma un rango con toque largo y vuelve a uno`() {
        month()
        nav.tab = Tab.History
        show()
        rule.onNodeWithText(text(R.string.nivela_parts_day)).assertExists()
        rule.onNodeWithText(text(R.string.nivela_pattern)).assertDoesNotExist()
        shoot("history-day")
        day(2).performClick()
        settle()
        day(2).assertIsSelected()
        rule.onNodeWithText(text(R.string.nivela_range_hint)).assertExists()
        day(5).performTouchInput { longClick() }
        settle()
        for (ago in 2..5) day(ago).assertIsSelected()
        day(1).assertIsNotSelected()
        rule.onNodeWithText(text(R.string.nivela_range_clear, 4)).assertExists()
        for (id in listOf(R.string.nivela_agp_median, R.string.nivela_pattern, R.string.nivela_time_in_range, R.string.nivela_time_with_sensor)) rule.onAllNodesWithText(text(id)).onFirst().assertExists()
        rule.onNodeWithText(text(R.string.nivela_parts_day)).assertDoesNotExist()
        shoot("history-range")
        // Sin soltar, el rango sigue al dedo; al soltar no queda un solo día
        day(4).performTouchInput { down(center); advanceEventTime(1_000); moveBy(Offset(width.toFloat(), 0f)); moveBy(Offset(width.toFloat(), 0f)); up() }
        settle()
        for (ago in 2..2) day(ago).assertIsSelected()
        day(3).assertIsNotSelected()
        // El día de partida se conserva al cambiar de semana
        rule.onNodeWithContentDescription(text(R.string.nivela_week_before)).performClick()
        settle()
        day(9).performTouchInput { longClick() }
        settle()
        rule.onNodeWithText(text(R.string.nivela_range_clear, 8)).assertExists()
        day(8).performClick()
        settle()
        day(9).assertIsNotSelected()
        rule.onNodeWithContentDescription(text(R.string.nivela_week_after)).performClick()
        settle()
        day(1).performClick()
        settle()
        rule.onNodeWithText(text(R.string.nivela_parts_day)).assertExists()
    }

    @Test
    fun `los periodos rapidos juntan sus dias y se llega hasta 30 dias atras`() {
        month()
        nav.tab = Tab.History
        show()
        rule.onNodeWithContentDescription(text(R.string.nivela_last_days, 14)).performClick()
        settle()
        rule.onNodeWithText(text(R.string.nivela_last_days, 14)).assertExists()
        rule.onNodeWithText(text(R.string.nivela_all_events, 12)).assertExists()
        chart.performScrollTo().performTouchInput { click(center) }
        settle()
        rule.onNodeWithText("mediana", substring = true).assertExists()
        shoot("history-14")
        rule.onNodeWithContentDescription(text(R.string.nivela_week_after)).performScrollTo().assertIsNotEnabled()
        repeat(4) { rule.onNodeWithContentDescription(text(R.string.nivela_week_before)).performClick(); settle() }
        rule.onNodeWithContentDescription(text(R.string.nivela_week_before)).assertIsNotEnabled()
        day(29).performClick()
        settle()
        day(29).assertIsSelected()
        shoot("history-oldest")
    }

    @Test
    fun `comparte el resumen, el CSV y el JSON de lo elegido`() {
        month()
        nav.tab = Tab.History
        show()
        rule.onNodeWithContentDescription(text(R.string.nivela_last_days, 7)).performClick()
        settle()
        openShare()
        shoot("share")
        scrollAndTap(R.string.nivela_share_summary)
        rule.waitUntil(20_000) { shared.size == 1 }
        assertEquals(null, nav.sheet)
        openShare()
        scrollAndTap(R.string.nivela_share_csv)
        rule.waitUntil(20_000) { shared.size == 2 }
        openShare()
        scrollAndTap(R.string.nivela_share_nightscout)
        rule.waitUntil(20_000) { shared.size == 3 }
        val (summary, csv, json) = shared
        assertTrue(json.take(80), json.lineSequence().first().endsWith(".json") && json.contains("\"entries\""))
        for (part in listOf("Últimos 7 días", "En rango: ", "GMI: ", "Madrugada (00–06 h): ", "Carbohidratos: ")) assertTrue("$part\n$summary", summary.contains(part))
        assertTrue(csv.lineSequence().first(), csv.startsWith("nivela-") && csv.lineSequence().first().endsWith(".csv"))
        assertTrue(csv.lineSequence().count() > 500)
        System.getenv("NIVELA_SHOTS")?.let { File(it, "summary.txt").writeText(summary) }
    }

    @Test
    fun `elige otras fechas en el calendario para el reporte`() {
        month()
        nav.tab = Tab.History
        show()
        openShare()
        // Un solo día no tiene patrones: no hay nada que elegir
        rule.onNodeWithText(text(R.string.nivela_report_full)).assertDoesNotExist()
        fun inCalendar(ago: Int) = rule.onNode(
            hasContentDescription(Dates(Locale("es")).day(NOW - ago * DAY)) and SemanticsMatcher.expectValue(SemanticsProperties.Role, Role.Button),
        )
        scrollAndTap(R.string.nivela_report_from)
        shoot("share-calendar")
        // El 29 de diciembre de 2025: el 12 y el 3, tocados al revés
        inCalendar(17).performScrollTo().performClick()
        settle()
        inCalendar(26).performScrollTo().performClick()
        settle()
        for (ago in listOf(26, 20, 17)) inCalendar(ago).assertIsSelected()
        for (ago in listOf(27, 16)) inCalendar(ago).assertIsNotSelected()
        rule.onNodeWithText(text(R.string.nivela_report_full)).assertExists()
        shoot("share-range")
        serverAnswers = false
        scrollAndTap(R.string.nivela_share_pdf)
        rule.waitUntil(20_000) { shared.isNotEmpty() }
        assertTrue(shared.single().take(60), shared.single().startsWith("nivela-2025-12-03_2025-12-12.pdf\n%PDF-"))
        assertEquals("y otros tantos días para comparar", 20L, askedPeriods.single().let { (from, to) -> (to - from) / DAY })
        assertEquals(text(R.string.nivela_report_phone_only), nav.toast?.text)

        // Dos meses antes no hay nada, y la hoja lo dice sin cerrarse
        openShare()
        scrollAndTap(R.string.nivela_report_to)
        repeat(2) { rule.onNodeWithContentDescription(text(R.string.nivela_month_before)).performScrollTo().performClick(); settle() }
        inCalendar(70).performScrollTo().performClick()
        settle()
        // Sin respuesta no se sabe si el servidor tiene esos días
        scrollAndTap(R.string.nivela_share_pdf)
        rule.waitUntil(20_000) { rule.onAllNodesWithText(text(R.string.nivela_server_unreachable)).fetchSemanticsNodes().isNotEmpty() }
        serverAnswers = true
        scrollAndTap(R.string.nivela_share_pdf)
        rule.waitUntil(20_000) { rule.onAllNodesWithText(text(R.string.nivela_report_empty)).fetchSemanticsNodes().isNotEmpty() }
        assertEquals(Sheet.Share, nav.sheet)
        assertEquals(1, shared.size)
    }

    @Test
    fun `sin lecturas ese dia Historial no ofrece compartir`() {
        ui = NivelaUi(GlucoseSnapshot(), history = emptyList())
        nav.tab = Tab.History
        show()
        rule.onNodeWithContentDescription(text(R.string.nivela_share_title)).assertDoesNotExist()
        rule.onNodeWithContentDescription(text(R.string.nivela_last_days, 30)).performClick()
        settle()
        rule.onNodeWithText(text(R.string.nivela_last_days, 30)).assertExists()
        rule.onNodeWithText(text(R.string.nivela_pattern)).assertDoesNotExist()
    }

    @Test
    fun `Hogar dice de un vistazo si llegan lecturas y nombra el servidor una sola vez`() {
        val all = ui.snapshot!!
        fun ending(minutesAgo: Int) = (NOW - minutesAgo * MIN - all.readings.last().timeMs).let { shift -> all.copy(readings = all.readings.map { it.copy(timeMs = it.timeMs + shift) }) }
        ui = ui.copy(
            sensors = listOf(libre),
            settings = ui.settings.copy(server = ServerConfig("https://nivela.example.com", "tok")),
            server = ServerStatus(lastSyncMs = NOW),
            snapshot = ending(0).copy(origin = Origin.Home),
        )
        nav.tab = Tab.Home
        show()
        rule.onNodeWithText(text(R.string.nivela_flow_receiving)).assertIsDisplayed()
        rule.onNodeWithText(text(R.string.nivela_flow_server_unheard)).assertIsDisplayed()
        rule.onAllNodesWithText("nivela.example.com").assertCountEquals(1)
        shoot("home-receiving")

        ui = ui.copy(snapshot = ending(9))
        settle()
        rule.onNodeWithText(text(R.string.nivela_flow_waiting)).assertIsDisplayed()
        shoot("home-waiting")

        ui = ui.copy(snapshot = ending(40))
        settle()
        rule.onNodeWithText(text(R.string.nivela_flow_silent)).assertIsDisplayed()
        rule.onNodeWithText(text(R.string.nivela_flow_closer), substring = true).assertIsDisplayed()
        shoot("home-silent")

        ui = ui.copy(server = ServerStatus(lastSyncMs = NOW - 10 * MIN, problem = ServerProblem.Unreachable))
        settle()
        rule.onNodeWithText(text(R.string.nivela_server_offline)).assertIsDisplayed()
        rule.onNodeWithText(text(R.string.nivela_flow_closer), substring = true).assertDoesNotExist()
        shoot("home-offline")
    }

    private fun scan(content: String?) {
        tap(R.string.nivela_link_scan)
        val request = shadowOf(rule.activity).nextStartedActivityForResult
        assertEquals("tk.glucodata.MyCaptureActivity", request.intent.component!!.className)
        rule.runOnUiThread {
            shadowOf(rule.activity).receiveResult(request.intent, if (content == null) Activity.RESULT_CANCELED else Activity.RESULT_OK, Intent().putExtra("SCAN_RESULT", content))
        }
        settle()
    }

    @Test
    fun `vincular con QR ensena el servidor antes de canjear`() {
        nav.tab = Tab.Home
        show()
        tap(R.string.nivela_link_qr)
        shoot("link")
        scan("https://example.com")
        rule.onNodeWithText(text(R.string.nivela_link_bad_qr)).assertExists()
        scan("nivela://pair?server=https%3A%2F%2Fnivela.example.com&code=ES5XPY&role=phone")
        rule.onNodeWithText(text(R.string.nivela_link_confirm, "nivela.example.com")).assertIsDisplayed()
        assertEquals("nada se canjea sin confirmar", emptyList<PairCode>(), pairs)
        shoot("link-confirm")
        tap(R.string.nivela_link_do)
        assertEquals(listOf(PairCode("https://nivela.example.com", "ES5XPY")), pairs)
        assertEquals("niv_dev_1", ui.settings.server!!.secret)
        rule.onNodeWithText(text(R.string.nivela_link_done, "nivela.example.com")).assertIsDisplayed()
        shoot("link-done")
        tap(R.string.nivela_link_finish)
        assertEquals(null, nav.sheet)
    }

    @Test
    fun `sin camara se escribe el codigo, y si caduco se dice`() {
        nav.show(Sheet.Link)
        show()
        scan(null)
        val code = rule.onNodeWithContentDescription(text(R.string.nivela_link_code_field))
        code.performTextInput("es5")
        rule.onNodeWithContentDescription(text(R.string.nivela_server_address)).performTextInput("nivela.example.com")
        scrollAndTap(R.string.nivela_link_do)
        rule.onNodeWithText(text(R.string.nivela_link_code_length)).assertExists()
        code.performTextReplacement("caduco")
        scrollAndTap(R.string.nivela_link_do)
        rule.onNodeWithText(text(R.string.nivela_link_bad_code)).assertExists()
        assertEquals(null, ui.settings.server)
        code.performTextReplacement("es5-xpy")
        scrollAndTap(R.string.nivela_link_do)
        assertEquals("ES5XPY", pairs.last().code)
        rule.onNodeWithText(text(R.string.nivela_link_done, "nivela.example.com")).assertExists()
    }

    @Test
    @Config(qualifiers = "+w320dp-h3400dp")
    fun `pantalla estrecha con letra al doble`() {
        RuntimeEnvironment.setFontScale(2f)
        month()
        ui = ui.copy(problems = setOf(Problem.Battery, Problem.Dnd))
        show()
        shoot("large-today")
        for (tab in Tab.entries.drop(1)) {
            nav.tab = tab
            shoot("large-${tab.name.lowercase()}")
        }
        openSettings()
        shoot("large-settings")
        scrollAndTap(R.string.nivela_alarms_setup)
        shoot("large-alarms")
        rule.onNodeWithText(text(R.string.nivela_test_alarm)).performScrollTo().assertIsDisplayed()
        shoot("large-settings-2")
    }

    @Test
    @Config(qualifiers = "+w891dp-h411dp-land")
    fun `telefono acostado`() {
        show()
        shoot("land")
        nav.bedside = true
        ui = ui.copy(alarmState = AlarmState.Ringing(Alarm(AlarmKind.Low, 58.0, NOW, -12.0, Trend.Down, GlucoseUnit.MgDl)))
        settle()
        shoot("land-night-ringing")
        rule.onNodeWithText(text(R.string.nivela_silence)).assertIsDisplayed()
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
    fun `tres dias usan el historial y una hora ensena la prediccion`() {
        month()
        show()
        rule.onNodeWithContentDescription("en 30 min", substring = true).assertExists()
        rule.onNodeWithText(text(R.string.nivela_days_short, 3)).performClick()
        settle()
        assertEquals(72, nav.hours)
        rule.onNodeWithContentDescription("en 30 min", substring = true).assertDoesNotExist()
        chart.performTouchInput { click(centerLeft.copy(x = width * 0.3f)) }
        settle()
        hint.assertDoesNotExist()
        shoot("chart-3d")
        ui = ui.copy(snapshot = GlucoseSnapshot(day(142.0), 1.2f), history = day(142.0))
        rule.onNodeWithText(text(R.string.nivela_hours, 1)).performClick()
        settle()
        shoot("chart-1h")
        actions.update { it.copy(forecast = false) }
        settle()
        rule.onNodeWithContentDescription("en 30 min", substring = true).assertDoesNotExist()
    }

    @Test
    fun `la prediccion con el historial se enciende en Avanzado y llega a una hora`() {
        month()
        show()
        openSettings()
        scrollAndTap(R.string.nivela_advanced)
        rule.onNodeWithText(text(R.string.nivela_personal_forecast_note)).performScrollTo().assertIsDisplayed()
        shoot("settings-personal")
        scrollAndTap(R.string.nivela_personal_forecast)
        assertTrue(ui.settings.personalForecast)
        nav.closeAll()
        settle()
        rule.onNodeWithContentDescription("en 30 min", substring = true).assertExists()
        ui = ui.copy(personalForecast = PersonalForecast.learn(ui.history!!))
        settle()
        rule.onNodeWithContentDescription("en 60 min", substring = true).assertExists()
        shoot("chart-personal-6h")
        rule.onNodeWithText(text(R.string.nivela_hours, 1)).performClick()
        settle()
        shoot("chart-personal-1h")
    }

    @Test
    fun `la prediccion con el historial enciende la de la grafica y no deja apagarla`() {
        actions.update { it.copy(forecast = false) }
        show()
        openSettings()
        scrollAndTap(R.string.nivela_advanced)
        scrollAndTap(R.string.nivela_personal_forecast)
        assertEquals(true to true, ui.settings.forecast to ui.settings.personalForecast)
        rule.onNodeWithText(text(R.string.nivela_chart_forecast_locked)).performScrollTo()
        shoot("settings-forecast-locked")
        scrollAndTap(R.string.nivela_chart_forecast)
        assertTrue("en gris no se puede tocar", ui.settings.forecast)
        scrollAndTap(R.string.nivela_personal_forecast)
        assertEquals("apagar la avanzada no apaga la otra", true to false, ui.settings.forecast to ui.settings.personalForecast)
        scrollAndTap(R.string.nivela_chart_forecast)
        assertFalse(ui.settings.forecast)
    }

    @Test
    fun `la linea punteada tambien se puede senalar y dice lo que estima`() {
        month()
        show()
        rule.onNodeWithText(text(R.string.nivela_hours, 1)).performClick()
        settle()
        chart.performTouchInput { click(centerRight.copy(x = width * 0.8f)) }
        settle()
        rule.onNodeWithText("mg/dL, entre ", substring = true).assertExists()
        shoot("cursor-forecast")
        chart.performTouchInput { click(centerLeft.copy(x = width * 0.5f)) }
        settle()
        rule.onNodeWithText("entre", substring = true).assertDoesNotExist()
        // Con lector de pantalla, el final del recorrido es el final de la línea
        chart.performSemanticsAction(SemanticsActions.SetProgress) { it(10_000f) }
        settle()
        rule.onNodeWithText("En 30 min: cerca de", substring = true).assertExists()
    }

    @Test
    fun `lo activo solo se ve si queda algo, y las ultimas lecturas se despliegan`() {
        show()
        rule.onNodeWithContentDescription("Insulina activa", substring = true).assertDoesNotExist()
        ui = ui.copy(events = listOf(DiaryEvent("i", NOW - 60 * MIN, EventKind.Insulin, 4.0), DiaryEvent("c", NOW - 45 * MIN, EventKind.Carbs, 40.0)))
        settle()
        rule.onNodeWithContentDescription("Insulina activa", substring = true).assertIsDisplayed()
        rule.onNodeWithContentDescription("30 gramos", substring = true).assertIsDisplayed()
        shoot("today-active")
        rule.onAllNodesWithContentDescription("142 mg/dL, ", substring = true).assertCountEquals(0)
        scrollAndTap(R.string.nivela_recent)
        rule.onAllNodesWithContentDescription("142 mg/dL, ", substring = true).onFirst().performScrollTo().assertIsDisplayed()
        shoot("recent")
    }

    @Test
    fun `Sensor ensena su vida, su ultima lectura y el registro`() {
        nav.tab = Tab.Sensor
        ui = ui.copy(
            sensors = listOf(libre.copy(connectedMs = NOW - 50 * MIN, lostMs = NOW - 55 * MIN)),
            links = listOf(
                LinkEvent(LinkKind.Connected, "3MH00ABCDEF", NOW - 180 * MIN), LinkEvent(LinkKind.Reading, "3MH00ABCDEF", NOW - 60 * MIN, NOW - 179 * MIN, 24),
                LinkEvent(LinkKind.Lost, "3MH00ABCDEF", NOW - 55 * MIN), LinkEvent(LinkKind.Connected, "3MH00ABCDEF", NOW - 50 * MIN),
                LinkEvent(LinkKind.Reading, "3MH00ABCDEF", NOW - 2 * MIN, NOW - 49 * MIN, 10),
            ),
        )
        show()
        rule.onNodeWithText("Lleva 5 d 0 h").assertIsDisplayed()
        rule.onNodeWithText("Le quedan 9 d 0 h").assertIsDisplayed()
        rule.onNodeWithText("conectado desde", substring = true).assertExists()
        rule.onNodeWithText("24 lecturas").assertDoesNotExist()
        shoot("sensor")
        scrollAndTap(R.string.nivela_connection_log)
        rule.onNodeWithText("24 lecturas").performScrollTo().assertIsDisplayed()
        rule.onNodeWithText(text(R.string.nivela_connection_lost)).assertExists()
        shoot("sensor-log")
    }

    @Test
    fun `los nodos se gestionan segun lo que permite el token del telefono`() {
        ui = ui.copy(settings = ui.settings.copy(server = ServerConfig("https://casa.example", "niv_dev_1")))
        nav.tab = Tab.Home
        meshProblem = ServerProblem.Unauthorized
        show()
        scrollAndTap(R.string.nivela_mesh_manage)
        rule.onNodeWithText("no permite gestionar nodos", substring = true).assertIsDisplayed()
        rule.onNodeWithText(text(R.string.nivela_mesh_generate)).assertDoesNotExist()
        shoot("mesh-no-access")
        rule.onAllNodesWithText(text(R.string.nivela_link_qr)).onFirst().performClick()
        settle()
        assertEquals(Sheet.Link, nav.sheet)
        nav.close()
        settle()

        // Sin red no se confunde con falta de permiso, y se puede reintentar
        meshProblem = ServerProblem.Unreachable
        scrollAndTap(R.string.nivela_mesh_manage)
        rule.onNodeWithText("no permite gestionar nodos", substring = true).assertDoesNotExist()
        shoot("mesh-offline")
        meshProblem = null
        tap(R.string.nivela_mesh_retry)
        rule.onNodeWithText(text(R.string.nivela_mesh_generate)).performScrollTo().assertIsDisplayed()
        shoot("mesh-admin")

        // Si le quitan el permiso con la hoja abierta, deja de ofrecerlo
        meshProblem = ServerProblem.Unauthorized
        scrollAndTap(R.string.nivela_mesh_revoke)
        rule.onNodeWithText(text(R.string.nivela_mesh_generate)).assertDoesNotExist()
        rule.onNodeWithText("no permite gestionar nodos", substring = true).assertIsDisplayed()
    }

    @Test
    fun `cada nodo muestra su version y se puede actualizar`() {
        val pc = MeshNode("pc", "Oficina", "Linux", true, 3, -58, true, "0.2.1", canUpdate = true)
        val nodes = listOf(pc, pc.copy(id = "tel", name = "Recámara", platform = "Android", rssi = -74, leader = false, canUpdate = false))
        ui = ui.copy(settings = ui.settings.copy(server = ServerConfig("https://casa.example", "niv_dev_1")), nodes = nodes)
        nav.tab = Tab.Home
        show()
        rule.onNodeWithText("Linux · v0.2.1").performScrollTo().assertIsDisplayed()
        rule.onNodeWithText("-58 dBm").assertIsDisplayed()
        shoot("mesh-home-version")
        scrollAndTap(R.string.nivela_mesh_manage)
        rule.onAllNodesWithText("Linux · v0.2.1").onFirst().assertExists()
        rule.onAllNodesWithText("-58 dBm").onFirst().assertExists()
        shoot("mesh-version")
        // Solo el nodo que sabe actualizarse ofrece el botón
        rule.onAllNodesWithText(text(R.string.nivela_mesh_update)).assertCountEquals(1)
        scrollAndTap(R.string.nivela_mesh_update)
        assertEquals(listOf("pc"), updatedNodes)
        rule.onNodeWithText(text(R.string.nivela_mesh_updating)).assertExists()
        rule.onNodeWithText(text(R.string.nivela_mesh_update)).assertDoesNotExist()

        ui = ui.copy(nodes = listOf(pc.copy(version = "0.2.2", update = NodeUpdate.Done), nodes[1]))
        settle()
        rule.onNodeWithText("Actualizado a la v0.2.2.").assertExists()
        shoot("mesh-updated")
    }

    @Test
    fun `un nodo que no oye el sensor lo dice en Hogar y en la hoja`() {
        val pc = MeshNode("pc", "Oficina", "Windows", true, 3, null, false, "0.2.4", sensorAgeSeconds = 41 * 3600, deaf = true)
        val nodes = listOf(
            pc.copy(id = "sala", name = "Sala", rssi = -58, leader = true, sensorAgeSeconds = 20, deaf = false),
            pc,
            pc.copy(id = "pi", name = "Cocina", platform = "Raspberry Pi", sensorAgeSeconds = null),
            pc.copy(id = "off", name = "Bodega", online = false, ageSeconds = 90_000),
        )
        ui = ui.copy(settings = ui.settings.copy(server = ServerConfig("https://casa.example", "niv_dev_1")), nodes = nodes)
        nav.tab = Tab.Home
        show()
        val since = text(R.string.nivela_node_deaf_since, text(R.string.nivela_days_ago, 1))
        rule.onNodeWithText(since).performScrollTo().assertIsDisplayed()
        rule.onNodeWithText(text(R.string.nivela_node_deaf_never)).performScrollTo().assertIsDisplayed()
        rule.onAllNodesWithContentDescription(text(R.string.nivela_node_state_deaf), substring = true).assertCountEquals(2)
        shoot("mesh-home-deaf")
        scrollAndTap(R.string.nivela_mesh_manage)
        rule.onAllNodesWithText(since).onFirst().assertExists()
        shoot("mesh-deaf")
    }

    @Test
    fun `se agrega otro sensor y se elige cual da la cifra`() {
        nav.tab = Tab.Sensor
        val other = libre.copy(name = "3MH00ZZZZZZ", startMs = NOW - 60 * MIN, endMs = NOW + 14 * DAY, lastReadingMs = NOW - MIN)
        ui = ui.copy(sensors = listOf(libre))
        show()
        rule.onNodeWithText(text(R.string.nivela_sensor_in_use)).assertDoesNotExist()
        shoot("sensor-add")
        scrollAndTap(R.string.nivela_add_sensor)
        assertEquals(Sheet.Pair, nav.sheet)
        nav.close()
        ui = ui.copy(sensors = listOf(libre, other), snapshot = ui.snapshot!!.copy(main = libre.name))
        settle()
        rule.onNodeWithText(text(R.string.nivela_sensor_in_use)).performScrollTo().assertIsDisplayed()
        shoot("sensor-two")
        // Cada ficha lleva a calibrar, y la hoja dice que la medición vale para todos
        rule.onAllNodesWithContentDescription(text(R.string.nivela_calibrate)).assertCountEquals(2).onFirst().performScrollTo().performClick()
        settle()
        rule.onNodeWithText(text(R.string.nivela_calibrate_note_all)).assertIsDisplayed()
        shoot("sensor-calibrate")
        nav.close()
        settle()
        // La cifra solo sale en la ficha del que manda
        rule.onAllNodesWithText("142 mg/dL", substring = true).assertCountEquals(1)
        scrollAndTap(R.string.nivela_sensor_use)
        assertEquals(other.name, ui.settings.mainSensor)
    }

    @Test
    fun `una medicion del dedo calibra, queda en el diario y se puede borrar`() {
        ui = ui.copy(sensors = listOf(libre))
        show()
        nav.show(Sheet.Calibrate)
        settle()
        rule.onNodeWithText(text(R.string.nivela_calibrate_now)).assertIsNotEnabled()
        rule.onNode(hasSetTextAction()).performTextInput("135")
        settle()
        shoot("calibrate-value")
        // Si la glucosa cambiaba rápido no se guarda nada
        engine.steady = false
        scrollAndTap(R.string.nivela_calibrate_now)
        rule.onNodeWithText(text(R.string.nivela_calibrate_unsteady)).assertExists()
        assertTrue(ui.events.none { it.kind == EventKind.Fingerstick })
        engine.steady = true
        scrollAndTap(R.string.nivela_calibrate_now)
        assertEquals(listOf(135.0), ui.events.filter { it.kind == EventKind.Fingerstick }.map { it.amount })
        rule.onNodeWithText("135 mg/dL", substring = true).assertExists()
        rule.onNodeWithText(text(R.string.nivela_calibration_change, "− 7"), substring = true).assertExists()
        shoot("calibrate-done")
        rule.onNodeWithContentDescription(text(R.string.nivela_delete), substring = true).performScrollTo().performClick()
        settle()
        scrollAndTap(R.string.nivela_delete)
        assertEquals(listOf("remove"), engine.calls)
        rule.onNodeWithText(text(R.string.nivela_calibrations_none)).assertExists()
    }

    @Test
    fun `los detalles dicen donde se corta y preguntan antes de dejar el sensor`() {
        engine.detail = SensorDetail(
            libre.name, SensorFamily.AidexX, "AA:BB:CC:DD:EE:FF", -71, link = LinkStep(NOW - MIN), key = LinkStep(NOW - 60 * MIN, NOW - 2 * MIN, "status=133"),
            warmup = 60, warmupFloor = 60, facts = "Start: 1", canUnpair = true,
        )
        ui = ui.copy(sensors = listOf(libre))
        nav.tab = Tab.Sensor
        show()
        rule.onNodeWithContentDescription(text(R.string.nivela_sensor_details)).performScrollTo().performClick()
        settle()
        assertEquals(Sheet.Sensor, nav.sheet)
        rule.onNodeWithText("status=133", substring = true).assertExists()
        shoot("sensor-details")
        scrollAndTap(R.string.nivela_sensor_search_again)
        rule.onNodeWithContentDescription(text(R.string.nivela_sensor_restart)).performScrollTo().performClick()
        settle()
        assertEquals(listOf("search"), engine.calls)
        rule.onNodeWithText(text(R.string.nivela_sensor_restart_note), substring = true).assertExists()
        shoot("sensor-restart")
        rule.onNodeWithText(text(R.string.nivela_cancel)).performScrollTo().performClick()
        settle()
        rule.onNodeWithContentDescription(text(R.string.nivela_sensor_finish)).performScrollTo().performClick()
        settle()
        assertEquals(listOf("search"), engine.calls)
        rule.onNode(hasTextExactly(text(R.string.nivela_sensor_finish)) and hasClickAction()).performScrollTo().performClick()
        settle()
        assertEquals(listOf("search", "finish ${libre.name}"), engine.calls)
        assertEquals(null, nav.sheet)
    }

    @Test
    fun `un Libre se empareja acercando el telefono y los fallos se repiten igual`() {
        ui = ui.copy(sensors = emptyList())
        show()
        nav.show(Sheet.Pair)
        settle()
        pickFamily(SensorFamily.Libre)
        rule.onNodeWithText(text(R.string.nivela_pair_touch)).assertIsDisplayed()
        shoot("pair-touch")
        for (problem in PairProblem.entries.filter { it !in setOf(PairProblem.UnknownCode, PairProblem.NotTransmitter, PairProblem.NoRoom, PairProblem.NotAdded, PairProblem.DexcomByCode) }) {
            rule.runOnIdle { requireNotNull(engine.touched) { "$problem" }(PairStep.Failed(problem)) }
            settle()
        }
        shoot("pair-failed")
        rule.runOnIdle { engine.touched!!(PairStep.Activated) }
        settle()
        rule.onNodeWithText(text(R.string.nivela_pair_activated)).assertIsDisplayed()
        rule.runOnIdle { engine.touched!!(PairStep.Done("3MH1", SensorFamily.Libre, 58)) }
        settle()
        rule.onNodeWithText(text(R.string.nivela_pair_done_wait, 58), substring = true).assertIsDisplayed()
        shoot("pair-done")
        assertEquals(null, engine.touched)
        rule.onNodeWithText(text(R.string.nivela_ready)).performClick()
        settle()
        assertEquals(null, nav.sheet)
        assertEquals(emptyList<String>(), engine.calls)
        assertEquals(emptyList<Screen>(), opened)
    }

    @Test
    fun `cerrar a medias quita el sensor que no se iba a conectar`() {
        show()
        nav.show(Sheet.Pair)
        settle()
        pickFamily(SensorFamily.Libre)
        rule.runOnIdle { engine.touched!!(PairStep.Account("GS3-1", 0)) }
        settle()
        shoot("pair-account")
        rule.runOnIdle { nav.close() }
        settle()
        assertEquals(listOf("cancel GS3-1"), engine.calls)
        nav.show(Sheet.Pair)
        settle()
        pickFamily(SensorFamily.Libre)
        rule.runOnIdle { engine.touched!!(PairStep.Model("SIB-1", 0)) }
        settle()
        shoot("pair-model")
        rule.onNodeWithText(text(R.string.nivela_sibionics_two)).performClick()
        rule.onNodeWithText(text(R.string.nivela_continue)).performScrollTo().performClick()
        settle()
        rule.onNodeWithText(text(R.string.nivela_transmitter_title)).assertIsDisplayed()
        shoot("pair-transmitter")
        assertEquals(listOf("cancel GS3-1"), engine.calls)
    }

    @Test
    fun `Clarity pide las claves y la cuenta antes de poder subir`() {
        ui = ui.copy(clarity = ClarityState(available = true))
        show()
        nav.show(Sheet.Clarity)
        settle()
        val upload = rule.onNodeWithText(text(R.string.nivela_clarity_upload))
        upload.performScrollTo().assertIsNotEnabled()
        tap(R.string.nivela_clarity_sign_in)
        assertEquals(1, clarityLogins)
        ui = ui.copy(clarity = ClarityState(available = true, hasKeys = true, signedIn = true))
        settle()
        upload.performScrollTo().performClick()
        settle()
        assertTrue(ui.settings.clarity && ui.settings.claritySinceMs > 0)
        // Dexcom retiró el permiso: se explica y se puede apagar
        ui = ui.copy(clarity = ClarityState(available = true, hasKeys = true, problem = ClarityProblem.SignedOut))
        settle()
        rule.onNodeWithText(text(R.string.nivela_clarity_signed_out)).assertIsDisplayed()
        upload.performScrollTo().performClick()
        settle()
        assertFalse(ui.settings.clarity)
    }

    @Test
    fun `con las claves dentro de la app Clarity solo pide la cuenta`() {
        ui = ui.copy(clarity = ClarityState(available = true, hasKeys = true, bundledKeys = true))
        show()
        nav.show(Sheet.Clarity)
        settle()
        rule.onNodeWithText(text(R.string.nivela_clarity_keys)).assertDoesNotExist()
        tap(R.string.nivela_clarity_sign_in)
        assertEquals(1, clarityLogins)
    }

    @Test
    fun `el motor nuevo se enciende y dice en que coincide`() {
        ui = ui.copy(settings = ui.settings.copy(engineTrial = false))
        show()
        nav.show(Sheet.Engine)
        settle()
        rule.onNodeWithText(text(R.string.nivela_engine_copy)).assertDoesNotExist()
        rule.onNodeWithText(text(R.string.nivela_engine_compare)).performScrollTo().performClick()
        settle()
        assertTrue(ui.settings.engineTrial)
        rule.onNodeWithText(text(R.string.nivela_engine_waiting)).assertIsDisplayed()
        ui = ui.copy(engine = EngineTrialState(copied = 9000, copySame = 800, trial = TrialReport(ui.sensors.size.toLong(), 42u, 1u, 2u, 0u, 7u, 0u)))
        settle()
        rule.onNodeWithText(rule.activity.resources.getQuantityString(R.plurals.nivela_engine_same, 42, "42") + " · " + rule.activity.resources.getQuantityString(R.plurals.nivela_engine_different, 3, "3")).assertIsDisplayed()
        rule.onNodeWithText(rule.activity.resources.getQuantityString(R.plurals.nivela_engine_same, 7, "7")).assertIsDisplayed()
    }

    @Test
    fun `el buscador de Ajustes filtra al instante y encuentra lo plegado`() {
        show()
        openSettings()
        shoot("settings")
        val field = rule.onNodeWithContentDescription(text(R.string.nivela_search))
        field.performTextInput("vibrar")
        settle()
        rule.onNodeWithText(text(R.string.nivela_vibrate_first)).assertIsDisplayed().performClick()
        settle()
        assertEquals(true, ui.settings.vibrateFirst)
        rule.onNodeWithText(text(R.string.nivela_alarm_urgent)).assertDoesNotExist()
        rule.onNodeWithText(text(R.string.nivela_units)).assertDoesNotExist()
        shoot("settings-search")
        field.performTextReplacement("creditos")
        settle()
        rule.onNodeWithText(text(R.string.nivela_credits)).assertIsDisplayed()
        shoot("settings-credits")
        rule.onNodeWithText(text(R.string.nivela_credits)).performClick()
        assertEquals("https://dawntdev.github.io/nivela/app/", shadowOf(rule.activity).nextStartedActivity.dataString)
        field.performTextReplacement("zzz")
        settle()
        rule.onNodeWithText(text(R.string.nivela_search_none, "zzz")).assertIsDisplayed()
        shoot("settings-none")
        rule.onNodeWithContentDescription(text(R.string.nivela_search_clear)).performClick()
        settle()
        rule.onNodeWithText(text(R.string.nivela_units)).assertExists()
        scrollAndTap(R.string.nivela_alarms_setup)
        scrollAndTap(R.string.nivela_alarm_forecast)
        scrollAndTap(R.string.nivela_alarm_rate)
        assertEquals(true to true, ui.settings.alarms.forecast to ui.settings.alarms.rate)
        shoot("settings-alarms")
    }

    @Test
    fun `el bloque amarillo solo sale si algo impide que suenen`() {
        show()
        openSettings()
        rule.onNodeWithText(text(R.string.nivela_alarms_ready)).assertExists()
        ui = ui.copy(problems = setOf(Problem.Battery))
        settle()
        rule.onNodeWithText(text(R.string.nivela_warn_battery)).assertExists()
        rule.onNodeWithText(text(R.string.nivela_fix_now)).assertDoesNotExist()
        ui = ui.copy(problems = setOf(Problem.Volume))
        settle()
        rule.onNodeWithText(text(R.string.nivela_raise_volume)).assertIsDisplayed()
        rule.onNodeWithText(text(R.string.nivela_warn_volume)).assertExists() // una sola vez: con dos, falla
        shoot("settings-blocked")
    }

    @Test
    @Config(qualifiers = "+w411dp-h1900dp")
    fun `el menu de alarmas cambia limites e intervalo`() {
        show()
        openAlarms()
        shoot("alarms")
        scrollAndSwitch(R.string.nivela_alarm_elevated)
        assertEquals(true, ui.settings.alarms.elevated)
        scrollAndTap(R.string.nivela_every_hour_half)
        rule.onNodeWithContentDescription(text(R.string.nivela_more) + ". " + text(R.string.nivela_alarm_limit, text(R.string.nivela_alarm_elevated))).performClick()
        settle()
        assertEquals(185 to 90, ui.settings.alarms.limits.run { elevated to elevatedEvery })
        shoot("alarms-open")
        rule.onNodeWithText(text(R.string.nivela_alarm_low)).performClick()
        settle()
        rule.onNodeWithContentDescription(text(R.string.nivela_alarm_limit, text(R.string.nivela_alarm_low))).performSemanticsAction(androidx.compose.ui.semantics.SemanticsActions.SetProgress) { it(80f) }
        settle()
        assertEquals(80, ui.settings.alarms.limits.low)
        dark = true
        settle()
        shoot("alarms-dark")
    }

    @Test
    fun `exporta el PDF de lo elegido`() {
        month()
        nav.tab = Tab.History
        show()
        openShare()
        scrollAndTap(R.string.nivela_share_pdf)
        rule.waitUntil(20_000) { shared.isNotEmpty() }
        assertTrue(shared.single().take(60), Regex("nivela-\\d{4}-\\d{2}-\\d{2}\\.pdf\n%PDF-").containsMatchIn(shared.single()))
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

    @Test
    fun `una alarma lleva automaticamente al modo mesita y confirma al silenciarla`() {
        show()
        assertEquals(false, nav.bedside)
        val alarm = Alarm(AlarmKind.High, 265.0, NOW, 12.0, Trend.DoubleUp, GlucoseUnit.MgDl)
        ui = ui.copy(alarmState = AlarmState.Ringing(alarm))
        settle()
        assertEquals(true, nav.bedside)
        rule.onNodeWithText(text(R.string.nivela_alarm_high_title)).assertIsDisplayed()
        tap(R.string.nivela_silence)
        rule.onNodeWithText(text(R.string.nivela_silenced)).assertIsDisplayed()
        assertEquals(true, nav.bedside)
        tap(R.string.nivela_exit)
        assertEquals(false, nav.bedside)
        assertEquals(AlarmState.Quiet, ui.alarmState)
        assertEquals(0, alarmReminders)
    }

    @Test
    fun `salir de mesita sin silenciar vuelve a lanzar la notificacion de alarma`() {
        show()
        val alarm = Alarm(AlarmKind.Low, 63.0, NOW, -7.0, Trend.Down, GlucoseUnit.MgDl)
        ui = ui.copy(alarmState = AlarmState.Ringing(alarm))
        settle()
        assertEquals(true, nav.bedside)
        tap(R.string.nivela_exit)
        assertEquals(false, nav.bedside)
        assertEquals(1, alarmReminders)
        assertTrue(ui.alarmState is AlarmState.Ringing)
    }
}

private val libre = SensorInfo("3MH00ABCDEF", SensorFamily.Libre, NOW - 5 * 24 * 60 * MIN, NOW + 9 * 24 * 60 * MIN, -54, NOW - 2 * MIN)
