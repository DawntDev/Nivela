// SPDX-License-Identifier: GPL-3.0-or-later
package dev.dawnt.nivela

import android.Manifest
import android.content.ActivityNotFoundException
import android.content.ClipData
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.util.Log
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
import androidx.compose.animation.animateColorAsState
import androidx.compose.foundation.background
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.core.app.ActivityCompat.shouldShowRequestPermissionRationale
import androidx.core.content.ContextCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import dev.dawnt.nivela.alarm.AlarmState
import dev.dawnt.nivela.alarm.NivelaMonitorService
import dev.dawnt.nivela.alarm.Notifications
import dev.dawnt.nivela.data.MeshPairCode
import dev.dawnt.nivela.data.PairCode
import dev.dawnt.nivela.data.PairResult
import dev.dawnt.nivela.data.PairedDevice
import dev.dawnt.nivela.data.Problem
import dev.dawnt.nivela.data.ServerConfig
import dev.dawnt.nivela.data.ServerException
import dev.dawnt.nivela.data.ServerProblem
import dev.dawnt.nivela.data.Settings
import dev.dawnt.nivela.data.EngineSensors
import dev.dawnt.nivela.data.FoodStore
import dev.dawnt.nivela.data.LabelOcr
import dev.dawnt.nivela.domain.Food
import java.io.File
import dev.dawnt.nivela.data.SystemHealth
import dev.dawnt.nivela.data.ThemeChoice
import dev.dawnt.nivela.data.Tone
import dev.dawnt.nivela.data.PeriodData
import dev.dawnt.nivela.data.writeReport
import dev.dawnt.nivela.domain.DiaryEvent
import dev.dawnt.nivela.domain.EventKind
import dev.dawnt.nivela.domain.TargetRange
import dev.dawnt.nivela.ui.FoodActions
import dev.dawnt.nivela.ui.Motion
import dev.dawnt.nivela.ui.NivelaActions
import dev.dawnt.nivela.ui.NivelaScreen
import dev.dawnt.nivela.ui.SensorActions
import dev.dawnt.nivela.ui.Sheet
import dev.dawnt.nivela.ui.SplashOverlay
import dev.dawnt.nivela.ui.firstTime
import dev.dawnt.nivela.ui.Tab
import dev.dawnt.nivela.ui.Today
import dev.dawnt.nivela.ui.colorsFor
import dev.dawnt.nivela.ui.dashboardState
import dev.dawnt.nivela.ui.rememberNav
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import tk.glucodata.NivelaBridge
import tk.glucodata.NivelaBridge.Screen
import tk.glucodata.R

/**
 * La app Nivela. El motor de Juggluco sigue leyendo el sensor; para emparejar, calibrar y lo que aún no
 * tiene pantalla propia se abre MainActivity en su propia tarea.
 */
class NivelaDashboardActivity : ComponentActivity(), NivelaActions {
    private val model by viewModels<NivelaViewModel>()
    private val graph by lazy { Nivela.of(this) }
    private val health by lazy { SystemHealth(this) }
    override val foods: FoodActions by lazy { StoreFoodActions(graph.foods) }

    /** Cuántas veces pidió una alarma ir a la curva o al modo mesita. */
    private var live by mutableIntStateOf(0)
    private var openBedside by mutableIntStateOf(0)
    private var asking: Problem? = null
    private val ask = registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { answers ->
        val problem = asking
        asking = null
        settingsChanged()
        // Negado sin preguntar: Android ya no enseña el diálogo y solo queda su pantalla de ajustes
        if (problem != null && answers.isNotEmpty() && answers.none { (name, granted) -> granted || shouldShowRequestPermissionRationale(this, name) }) openFix(problem)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        // Al recrearse vuelve a llegar el mismo intent, que ya se atendió
        if (savedInstanceState == null) goLive(intent)
        graph.backups.takeRestored()?.let { ok ->
            Toast.makeText(this, if (ok) R.string.nivela_backup_restored else R.string.nivela_backup_not_restored, Toast.LENGTH_LONG).show()
        }
        setContent { Content() }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        goLive(intent)
    }

    private fun goLive(intent: Intent) {
        when (intent.action) {
            LIVE -> live++
            BEDSIDE -> openBedside++
        }
    }

    override fun onStart() {
        super.onStart()
        NivelaBridge.ensureBluetooth(this)
        graph.visibleScreens++
        graph.hub.poke()
        NivelaMonitorService.sync(this)
        if (graph.alarms.state.value is AlarmState.Ringing) {
            openBedside++
        }
    }

    override fun onResume() {
        super.onResume()
        settingsChanged()
    }

    override fun onStop() {
        graph.visibleScreens--
        super.onStop()
        // Si sale sin silenciar la alarma, vuelve a publicar la notificación para regresar a ella con un toque
        if (!isChangingConfigurations && graph.visibleScreens == 0) {
            graph.alarms.remind()
        }
    }

    private fun settingsChanged() {
        graph.notifications.createChannels()
        model.refreshProblems()
    }

    @Composable
    private fun Content() {
        val ui by model.ui.collectAsStateWithLifecycle()
        val now by rememberNow(ui.snapshot)
        val nav = rememberNav(ui.settings.chartHours, bedside = openBedside > 0)
        val dark = when (ui.settings.theme) {
            ThemeChoice.System -> isSystemInDarkTheme()
            ThemeChoice.Electric -> false
            ThemeChoice.Midnight -> true
        }
        var splashDone by rememberSaveable { mutableStateOf(live > 0 || openBedside > 0) }
        val colors = colorsFor(dark)
        val hero = remember(ui.snapshot, now, dark, ui.settings.range) { colors.hero(dashboardState(ui.snapshot, now, 6, ui.settings.range).hero) }
        // Los iconos de la barra de estado cambian a mitad del camino, cuando el fondo nuevo ya los deja leer
        val heroBackground = key(dark) { animateColorAsState(hero.background, Motion.Shift, label = "status bar") }
        val heroLight by remember(heroBackground) { derivedStateOf { heroBackground.value.luminance() > 0.4f } }
        val lightTop = if (nav.tab == Tab.Today) heroLight else !dark
        SystemBars(lightTop = splashDone && nav.sheet == null && lightTop, dark = dark, bedside = nav.bedside)
        BackHandler(nav.bedside) {
            if (ui.alarmState !is AlarmState.Ringing) {
                graph.alarms.dismissed()
                nav.bedside = false
            }
        }
        LaunchedEffect(live) {
            if (live > 0) {
                splashDone = true
                nav.live()
            }
        }
        LaunchedEffect(openBedside) {
            if (openBedside > 0) {
                splashDone = true
                nav.bedside = true
            }
        }
        LaunchedEffect(ui.sensors.isEmpty()) { model.refreshProblems() }
        Box(Modifier.fillMaxSize()) {
            // Con la bienvenida encima, TalkBack no debe recorrer lo que hay detrás
            Box(if (splashDone) Modifier.fillMaxSize() else Modifier.fillMaxSize().clearAndSetSemantics { }) {
                NivelaScreen(ui, now, dark, this@NivelaDashboardActivity, nav)
            }
            if (!splashDone) SplashOverlay(
                dark = dark,
                onDone = {
                    splashDone = true
                    if (ui.snapshot != null) graph.settings.update { it.copy(welcomed = true) }
                },
                firstTime = if (graph.settings.settings.value.welcomed) false else ui.firstTime(),
                onPair = { nav.show(Sheet.Pair) },
                onRestore = { nav.show(Sheet.Backup) },
                onConnect = { nav.show(Sheet.Link) },
            )
        }
    }

    @Composable
    private fun SystemBars(lightTop: Boolean, dark: Boolean, bedside: Boolean) {
        val view = LocalView.current
        val bars = remember(view) { WindowCompat.getInsetsController(window, view) }
        SideEffect {
            bars.isAppearanceLightStatusBars = lightTop && !bedside
            bars.isAppearanceLightNavigationBars = !dark && !bedside
        }
        DisposableEffect(bedside) {
            if (bedside) {
                view.keepScreenOn = true
                bars.systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
                bars.hide(WindowInsetsCompat.Type.systemBars())
            }
            onDispose {
                if (bedside) {
                    view.keepScreenOn = false
                    bars.show(WindowInsetsCompat.Type.systemBars())
                }
            }
        }
    }

    override fun update(change: (Settings) -> Settings) {
        val before = graph.settings.settings.value.monitor
        graph.settings.update(change)
        if (graph.settings.settings.value.monitor != before) NivelaMonitorService.sync(this)
    }

    override fun setMmol(mmol: Boolean) {
        update { it.copy(mmol = mmol) }
        NivelaBridge.setMmol(mmol)
        graph.repository.refresh()
    }

    override fun setRange(range: TargetRange) {
        update { it.copy(range = range) }
        NivelaBridge.setTargetRange(range.low, range.high)
    }

    override fun preview(tone: Tone) {
        // La muestra no puede cortar una alarma de verdad
        if (graph.alarms.state.value !is AlarmState.Ringing) graph.player.preview(tone)
    }

    override fun testAlarm() = graph.alarms.test()

    override fun stopAlarm() = graph.alarms.silence()

    override fun dismissAlarm() = graph.alarms.dismissed()

    override fun remindAlarm() = graph.alarms.remind()

    override fun fix(problem: Problem) {
        val wanted = when (problem) {
            Problem.Volume -> if (health.raiseAlarmVolume()) return settingsChanged() else emptyList()
            Problem.Bluetooth -> health.missingBluetoothPermissions()
            Problem.Notifications -> if (Build.VERSION.SDK_INT >= 33 && !granted(Manifest.permission.POST_NOTIFICATIONS)) listOf(Manifest.permission.POST_NOTIFICATIONS) else emptyList()
            else -> emptyList()
        }
        if (wanted.isEmpty()) return openFix(problem)
        asking = problem
        ask.launch(wanted.toTypedArray())
    }

    private fun granted(permission: String) = ContextCompat.checkSelfPermission(this, permission) == PackageManager.PERMISSION_GRANTED

    private fun openFix(problem: Problem) {
        // Algunos fabricantes quitan pantallas de ajustes: se prueba la siguiente
        for (intent in health.fixes(problem)) {
            try {
                return startActivity(intent)
            } catch (e: ActivityNotFoundException) {
                Log.w("Nivela", "no settings screen for $problem", e)
            } catch (e: SecurityException) {
                Log.w("Nivela", "settings screen not allowed for $problem", e)
            }
        }
    }

    override fun addEvent(kind: EventKind, amount: Double?, name: String?, timeMs: Long?): String = graph.diary.add(kind, amount, name, timeMs).id
    override fun saveEvent(event: DiaryEvent) = graph.diary.save(event)
    override fun removeEvent(id: String) = graph.diary.remove(id)
    override fun open(screen: Screen) = NivelaBridge.open(this, screen)
    override val sensors: SensorActions by lazy {
        EngineSensors(this, model::sensorsChanged)
    }

    override fun pairBleSensor(deviceName: String, address: String?): String? {
        val name = NivelaBridge.pairBleSensor(this, deviceName, address)
        if (name != null) graph.repository.refresh()
        return name
    }

    override fun useSensor(name: String) {
        super.useSensor(name)
        graph.repository.refresh()
    }

    override suspend fun connect(config: ServerConfig): ServerProblem? = try {
        graph.hub.check(config)
        update { it.copy(server = config, embeddedServer = false) }
        null
    } catch (e: ServerException) {
        e.problem
    }

    // En el ámbito del proceso: cerrar la hoja a medio canje perdería una clave que ya no se puede volver a pedir
    override suspend fun pair(code: PairCode): PairResult =
        graph.scope.async { graph.hub.pair(code, Build.MODEL) { config -> graph.settings.update { it.copy(server = config, embeddedServer = false) } } }.await()

    override fun shareText(text: String) = share(Intent(Intent.ACTION_SEND).setType("text/plain").putExtra(Intent.EXTRA_TEXT, text))

    override suspend fun period(fromMs: Long, toMs: Long): PeriodData {
        val found = graph.hub.period(fromMs, toMs)
        val events = (graph.diary.all() + found.events.filterNot { graph.diary.isGone(it.id) }).distinctBy { it.id }
        return PeriodData(found.readings, events.filter { it.timeMs in fromMs until toMs }.sortedBy { it.timeMs }, found.complete)
    }

    override suspend fun createMeshCode(label: String, room: String): Result<MeshPairCode> =
        graph.createMeshPairCode(label, room)

    override suspend fun listMeshDevices(): Result<List<PairedDevice>> =
        graph.listMeshDevices()

    override suspend fun revokeMeshDevice(deviceId: String): ServerProblem? =
        graph.revokeMeshDevice(deviceId)

    override suspend fun deleteMeshNode(nodeId: String): ServerProblem? =
        graph.deleteMeshNode(nodeId)

    override suspend fun updateMeshNode(nodeId: String): ServerProblem? =
        graph.updateMeshNode(nodeId)

    override fun clarityLogin() = startActivity(Intent(this, ClarityLoginActivity::class.java))

    override fun clarityLogout() {
        update { it.copy(clarity = false) }
        graph.scope.launch { graph.clarity.signOut() }
    }

    override fun clarityKeys(file: Uri) {
        graph.scope.launch {
            // Un archivo de claves pesa 3 kB: de uno enorme elegido por error basta el principio para rechazarlo
            val bytes = withContext(Dispatchers.IO) {
                runCatching { contentResolver.openInputStream(file)?.use { input -> ByteArray(64 * 1024).let { it.copyOf(maxOf(0, input.readFully(it))) } } }.getOrNull()
            }
            graph.clarity.importKeys(bytes ?: ByteArray(0))
        }
    }

    override fun checkEngine() = graph.engineTrial.check()

    override fun backupFolder(tree: Uri?) = graph.backups.useFolder(tree)
    override fun backupServer(on: Boolean) = graph.backups.useServer(on)
    override fun backupNow() = graph.backups.now()
    override fun openBackup(file: Uri) = graph.backups.open(file)
    override fun cancelRestore() = graph.backups.cancelRestore()

    override fun restoreBackup() {
        if (!graph.backups.confirmRestore()) return
        // El respaldo se pone al arrancar, antes de que el motor abra sus archivos
        startActivity(Intent.makeRestartActivityTask(componentName))
        Runtime.getRuntime().exit(0)
    }

    override fun requestWifiLocationPermission() {
        asking = null
        ask.launch(arrayOf(Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_COARSE_LOCATION))
    }

    override fun shareFile(name: String, type: String, write: (OutputStream) -> Unit) {
        lifecycleScope.launch {
            val uri = try {
                withContext(Dispatchers.IO) { writeReport(this@NivelaDashboardActivity, name, write) }
            } catch (e: IOException) {
                Log.e("Nivela", "report not written", e)
                Toast.makeText(this@NivelaDashboardActivity, R.string.nivela_report_failed, Toast.LENGTH_LONG).show()
                return@launch
            }
            share(
                Intent(Intent.ACTION_SEND).setType(type).putExtra(Intent.EXTRA_STREAM, uri).putExtra(Intent.EXTRA_SUBJECT, name)
                    .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION).apply { clipData = ClipData.newRawUri(name, uri) },
            )
        }
    }

    private fun share(intent: Intent) = startActivity(Intent.createChooser(intent, null))

    companion object {
        private const val LIVE = "dev.dawnt.nivela.LIVE"
        private const val BEDSIDE = "dev.dawnt.nivela.BEDSIDE"

        /** Abre Nivela en la curva, sin hojas ni modo mesita por medio. */
        fun live(context: Context): Intent = Intent(context, NivelaDashboardActivity::class.java).setAction(LIVE).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)

        /** Abre Nivela directo en el modo mesita (usado por todas las alarmas). */
        fun bedside(context: Context): Intent = Intent(context, NivelaDashboardActivity::class.java).setAction(BEDSIDE).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
    }
}

/** Llena [into] hasta donde alcance y dice cuánto leyó. */
private fun InputStream.readFully(into: ByteArray): Int {
    var size = 0
    while (size < into.size) {
        val n = read(into, size, into.size - size)
        if (n < 0) break
        size += n
    }
    return size
}

/** Lo que la pantalla pide, con la cámara de verdad detrás de [readLabel]. */
private class StoreFoodActions(private val store: FoodStore) : FoodActions {
    override fun save(food: Food) = store.save(food)
    override fun remove(food: Food) = store.remove(food)
    override fun restore(food: Food) = store.restore(food)
    override fun download() = store.download()
    override suspend fun search(query: String) = store.searchOnline(query)
    override suspend fun lookup(barcode: String) = store.lookup(barcode)
    override suspend fun readLabel(photo: File) = LabelOcr.read(photo)
}

/** Hora actual: cada 15 s, al volver a la pantalla y con cada lectura. Con ella envejece la última. */
@Composable
private fun rememberNow(reading: Any?) = LocalLifecycleOwner.current.let { owner ->
    produceState(System.currentTimeMillis(), owner, reading) {
        owner.repeatOnLifecycle(Lifecycle.State.STARTED) {
            while (true) {
                value = System.currentTimeMillis()
                delay(15_000)
            }
        }
    }
}
