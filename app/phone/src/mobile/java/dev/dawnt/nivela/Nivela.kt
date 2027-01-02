// SPDX-License-Identifier: GPL-3.0-or-later
package dev.dawnt.nivela

import android.annotation.SuppressLint
import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.os.Build
import android.os.PowerManager
import androidx.annotation.VisibleForTesting
import androidx.core.content.edit
import androidx.core.content.getSystemService
import dev.dawnt.nivela.alarm.AlarmPlayer
import dev.dawnt.nivela.alarm.DeviceAlarmOutput
import dev.dawnt.nivela.alarm.NivelaAlarmEngine
import dev.dawnt.nivela.alarm.Notifications
import dev.dawnt.nivela.data.Backups
import dev.dawnt.nivela.data.ClarityUploader
import dev.dawnt.nivela.data.EmbeddedServerController
import dev.dawnt.nivela.data.EmbeddedServerStatus
import dev.dawnt.nivela.data.EventStore
import dev.dawnt.nivela.data.FoodStore
import dev.dawnt.nivela.data.GlucoseHub
import dev.dawnt.nivela.data.HttpNivelaServer
import dev.dawnt.nivela.data.JugglucoRepository
import dev.dawnt.nivela.data.MeshNode
import dev.dawnt.nivela.data.MeshPairCode
import dev.dawnt.nivela.data.MissingEmbeddedServer
import dev.dawnt.nivela.data.NivelaServer
import dev.dawnt.nivela.data.Origin
import dev.dawnt.nivela.data.PairedDevice
import dev.dawnt.nivela.data.RustEmbeddedServer
import dev.dawnt.nivela.data.ServerConfig
import dev.dawnt.nivela.data.ServerException
import dev.dawnt.nivela.data.ServerProblem
import dev.dawnt.nivela.data.ServerSync
import dev.dawnt.nivela.data.SettingsStore
import dev.dawnt.nivela.data.TrustedWifiMonitor
import dev.dawnt.nivela.data.WatchDiary
import dev.dawnt.nivela.data.WatchLink
import dev.dawnt.nivela.data.isWifiTrusted
import dev.dawnt.nivela.data.lanAddress
import dev.dawnt.nivela.data.pendingReadingsToUpload
import dev.dawnt.nivela.domain.ConnectionLog
import dev.dawnt.nivela.domain.DiaryEvent
import dev.dawnt.nivela.domain.FoodCountry
import dev.dawnt.nivela.domain.LinkEvent
import dev.dawnt.nivela.domain.PERSONAL_DAYS
import dev.dawnt.nivela.domain.PersonalForecast
import dev.dawnt.nivela.domain.SensorFamily
import dev.dawnt.nivela.domain.SensorInfo
import dev.dawnt.nivela.domain.familyOf
import dev.dawnt.nivela.domain.sensorEndNotice
import dev.dawnt.nivela.ui.label
import dev.dawnt.nivela.widget.Widgets
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.channelFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import tk.glucodata.BuildConfig
import tk.glucodata.NivelaBridge
import uniffi.nivela_core.ClarityReading
import uniffi.nivela_core.ClaritySensor
import java.io.File

private const val LEARN_AGAIN_MS = 6 * 3_600_000L
private const val LEARN_RETRY_MS = 5 * 60_000L

/** Lo que comparten la pantalla, el servicio y las alarmas. Una sola copia por proceso, creada al usarla. */
class NivelaGraph(
    context: Context,
    server: NivelaServer = HttpNivelaServer(),
    /** Aquí se conecta nivela-core: basta con pasar otra implementación de [EmbeddedServerController]. */
    val embeddedServer: EmbeddedServerController = MissingEmbeddedServer,
) {
    val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val serverClient = server
    val settings = SettingsStore(context)
    val repository = JugglucoRepository(settings.settings.map { it.mmol }.distinctUntilChanged()) { settings.settings.value.mainSensor }

    /** Cómo se pregunta a sí mismo este teléfono cuando hace de servidor; null si está parado. */
    private val embeddedConfig: Flow<ServerConfig?> =
        combine(embeddedServer.status, settings.settings.map { it.embeddedSecret }.distinctUntilChanged()) { st, secret ->
            (st as? EmbeddedServerStatus.Running)?.port?.let { port -> ServerConfig("http://127.0.0.1:$port", secret) }
        }.distinctUntilChanged()
    val hub = GlucoseHub(scope, repository, server, settings.settings, embeddedConfig)

    /**
     * Lo aprendido del historial para la curva punteada; null si está apagado o aún no termina. Se repasa varias veces
     * al día: lo que pasó a esta hora en los días anteriores tiene que estar dentro.
     */
    val personalForecast: StateFlow<PersonalForecast?> = channelFlow {
        settings.settings.map { s -> if (s.personalForecast) Triple(s.server, s.mirror, s.mainSensor) else null }.distinctUntilChanged().collectLatest { on ->
            send(null)
            while (on != null) {
                val learned = withContext(Dispatchers.Default) { PersonalForecast.learn(hub.history(PERSONAL_DAYS)) }
                if (learned != null) send(learned)
                delay(if (learned == null) LEARN_RETRY_MS else LEARN_AGAIN_MS)
            }
        }
    }.stateIn(scope, SharingStarted.WhileSubscribed(10 * 60_000), null)

    private val sync = ServerSync(server, settings, { withContext(Dispatchers.Main.immediate) { NivelaBridge.calibrations() } }) { config ->
        // Preguntarse a sí mismo no gasta red
        if (visibleScreens > 0 || config != settings.settings.value.server) 60_000 else 15 * 60_000
    }
    val events = EventStore(File(context.filesDir, "nivela-events.json"), scope)
    val foods = FoodStore(context.filesDir, scope, settings.settings.map { FoodCountry.of(it.foodCountry) ?: FoodCountry.detect() }.distinctUntilChanged())
    val wifiMonitor = TrustedWifiMonitor(context)
    val clarity = ClarityUploader(
        File(context.noBackupFilesDir, "clarity"), scope, settings, events,
        bundledKeys = { runCatching { context.assets.open("clarity.mat").use { it.readBytes() } }.getOrNull() },
        label = { context.getString(it.label) }, sensors = ::sensorsForClarity,
    )
    val backups = Backups(context, scope, server, { settings.settings.value.server }, BuildConfig.VERSION_NAME, BuildConfig.VERSION_CODE)
    private val embeddedStateFile = File(context.filesDir, "nivela-embedded-mesh.json")
    val notifications = Notifications(context)
    val player = AlarmPlayer(context)

    /** Nodos Mesh reportados al servidor embebido cuando este teléfono actúa como servidor local. */
    val embeddedNodes: Flow<List<MeshNode>?> = channelFlow {
        embeddedConfig.collectLatest { cfg ->
            if (cfg == null) {
                send(null)
                return@collectLatest
            }
            while (true) {
                val list = withContext(Dispatchers.IO) { runCatching { serverClient.topology(cfg) }.getOrNull() }
                if (list != null) send(list)
                delay(10_000)
            }
        }
    }

    /** Pantallas de Nivela a la vista. */
    var visibleScreens = 0
        set(value) {
            val reopened = field == 0 && value > 0
            field = value
            hub.watched = value > 0
            if (reopened) {
                hub.poke()
                sync.poke()
            }
        }

    val alarms = NivelaAlarmEngine(context, settings.settings, DeviceAlarmOutput(context, player, notifications) { visibleScreens > 0 })

    /** El reloj. Las lecturas se las pasa el servicio, que es quien las vigila con la app cerrada. */
    val watch = WatchLink(context, scope)
    val watchDiary = WatchDiary(context, events, ::pushEventToServer, ::deleteEventFromServer)

    val widgets = Widgets(context, scope, hub.snapshots, settings.settings)

    private val log = ConnectionLog()
    private val links = MutableStateFlow<List<LinkEvent>>(emptyList())

    /** Conexiones, cortes y lecturas de los sensores de este teléfono, del más antiguo al más reciente. */
    val connectionLog: StateFlow<List<LinkEvent>> = links.asStateFlow()
    private val notices = context.getSharedPreferences("nivela.sensor", Context.MODE_PRIVATE)
    private val pushPrefs = context.getSharedPreferences("nivela.push", Context.MODE_PRIVATE)

    /** Los sensores del motor. De paso apunta lo que cambió y avisa si a uno le queda poco. Hilo principal. */
    fun checkSensors(): List<SensorInfo> {
        val sensors = NivelaBridge.sensors().map {
            SensorInfo(it.name, familyOf(it.generation), it.startMs, it.endMs, it.rssi, it.lastReadingMs, it.connectedMs, it.lostMs)
        }
        links.value = log.observe(sensors)
        warnSensorEnd(sensors, System.currentTimeMillis())
        return sensors
    }

    /** Los que no saben cuándo empezaron se quedan fuera: Clarity ordena las lecturas por su sensor. */
    private suspend fun sensorsForClarity(fromMs: Long): List<ClaritySensor> {
        if (!NivelaBridge.ready) return emptyList()
        val (pointers, sensors) = withContext(Dispatchers.Main.immediate) {
            NivelaBridge.activeSensors().filter { it != 0L }.associateBy(NivelaBridge::nameOf) to NivelaBridge.sensors()
        }
        return sensors.filter { it.startMs > 0 }.mapNotNull { s ->
            val history = NivelaBridge.history(pointers[s.name] ?: return@mapNotNull null, fromMs / 1000)
            ClaritySensor(
                name = s.name,
                start = s.startMs / 1000,
                length = if (s.endMs > s.startMs) (s.endMs - s.startMs) / 1000 else 10 * 86_400L,
                warmup = if (familyOf(s.generation) == SensorFamily.Dexcom) 1800 else 3600,
                readings = history.timesMs.zip(history.mgdl.asIterable()) { time, mgdl -> ClarityReading(time / 1000, mgdl) },
            )
        }
    }

    /** Con dos sensores puestos solo importa el que dura más: el otro ya tiene relevo. */
    @VisibleForTesting
    fun warnSensorEnd(sensors: List<SensorInfo>, nowMs: Long) {
        if (!settings.settings.value.run { alarms.sensorEnd && monitor }) return
        val sensor = sensors.maxByOrNull { it.endMs } ?: return
        val given = notices.getInt("hours", 0).takeIf { notices.getString("sensor", null) == sensor.name }
        val hours = sensorEndNotice(sensor.endMs, nowMs, given) ?: return
        notices.edit { putString("sensor", sensor.name).putInt("hours", hours) }
        notifications.showSensorEnd(hours, sensor.endMs)
    }

    init {
        // Al volver del hilo de Bluetooth el teléfono puede dormirse antes de evaluar la lectura
        val lock = context.getSystemService<PowerManager>()?.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "Nivela:reading")
            ?.apply { setReferenceCounted(false) }
        NivelaBridge.onReading {
            lock?.acquire(5_000)
            repository.refresh()
            hub.poke()
            clarity.poke()
            scope.launch { checkSensors() }
            backups.poke()
        }
        // Al recuperar la red, si el sensor lleva >5 min sin datos (o dejó un hueco), se piden enseguida al servidor
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
            runCatching {
                context.applicationContext.getSystemService<ConnectivityManager>()?.registerDefaultNetworkCallback(
                    object : ConnectivityManager.NetworkCallback() {
                        override fun onAvailable(network: Network) {
                            hub.poke()
                            sync.poke()
                        }
                    },
                )
            }
        }
        if (embeddedServer !== MissingEmbeddedServer) scope.launch { runEmbeddedServer() }
        scope.launch { runServerPush() }
        scope.launch { sync.run(combine(settings.settings.map { it.server }, embeddedConfig) { home, own -> home ?: own }) }
        watch.follow(alarms.state, settings.settings)
        watch.offer(foods.library, events.events)
        scope.launch { watchDiary.catchUp() }
        backups.start()
    }

    /** Sube un evento nuevo al servidor de casa si está configurado; en silencio si no hay red. */
    fun pushEventToServer(event: DiaryEvent) {
        val cfg = settings.settings.value.server ?: return
        scope.launch(Dispatchers.IO) {
            runCatching { serverClient.pushEvent(cfg, event) }
        }
    }

    /** Borra en el servidor un evento que la persona deshizo. */
    fun deleteEventFromServer(id: String) {
        val cfg = settings.settings.value.server ?: return
        scope.launch(Dispatchers.IO) {
            runCatching { serverClient.deleteEvent(cfg, id) }
        }
    }

    /**
     * Servidor que se administra y su URL pública. Siempre con el token de este teléfono (o la clave propia si el
     * servidor es él mismo): lo que puede hacer lo decide el servidor según el rol de ese token.
     */
    private fun adminTarget(): Pair<ServerConfig, String>? {
        val s = settings.settings.value
        s.server?.let { return it to it.url }
        val running = embeddedServer.status.value as? EmbeddedServerStatus.Running ?: return null
        val advertised = lanAddress()?.let { "http://$it:${running.port}" } ?: "http://127.0.0.1:${running.port}"
        return ServerConfig("http://127.0.0.1:${running.port}", s.embeddedSecret) to advertised
    }

    suspend fun createMeshPairCode(label: String, room: String): Result<MeshPairCode> {
        val (target, advertised) = adminTarget() ?: return Result.failure(ServerException(ServerProblem.Unreachable))
        return runCatching { serverClient.createMeshPairCode(target, label, room, advertised) }
    }

    suspend fun listMeshDevices(): Result<List<PairedDevice>> {
        val (target, _) = adminTarget() ?: return Result.failure(ServerException(ServerProblem.Unreachable))
        return runCatching { serverClient.listDevices(target) }
    }

    suspend fun revokeMeshDevice(deviceId: String): ServerProblem? {
        val (target, _) = adminTarget() ?: return ServerProblem.Unreachable
        return try {
            serverClient.revokeDevice(target, deviceId)
            null
        } catch (e: ServerException) {
            e.problem
        }
    }

    suspend fun deleteMeshNode(nodeId: String): ServerProblem? {
        val (target, _) = adminTarget() ?: return ServerProblem.Unreachable
        return try {
            serverClient.deleteMeshNode(target, nodeId)
            null
        } catch (e: ServerException) {
            e.problem
        }
    }

    suspend fun updateMeshNode(nodeId: String): ServerProblem? {
        val (target, _) = adminTarget() ?: return ServerProblem.Unreachable
        return try {
            serverClient.updateMeshNode(target, nodeId)
            null
        } catch (e: ServerException) {
            e.problem
        }
    }

    private suspend fun runServerPush() {
        settings.settings.map { it.server }.distinctUntilChanged().collectLatest { cfg ->
            if (cfg == null) return@collectLatest
            val key = "last.${cfg.url}"
            // Seguimiento por timestamp (no solo marca máxima) para subir siempre el historial que
            // el sensor recupera al reconectarse aunque la lectura más reciente ya haya salido antes.
            val uploaded = HashSet<Long>()
            hub.snapshots.collect { snapshot ->
                // Solo se suben lecturas del sensor local de este teléfono (nunca el espejo de casa)
                if (snapshot == null || snapshot.origin != Origin.Phone || snapshot.readings.isEmpty()) return@collect
                val cutoff = System.currentTimeMillis() - 24 * 3_600_000L
                uploaded.removeAll { it < cutoff - 3_600_000L }
                val pending = pendingReadingsToUpload(snapshot.readings, uploaded, cutoff)
                if (pending.isEmpty()) return@collect
                val ok = withContext(Dispatchers.IO) {
                    runCatching {
                        for (batch in pending.chunked(500)) {
                            serverClient.pushEntries(cfg, batch, snapshot.sensor, snapshot.mgdlPerMinute, snapshot.readings)
                        }
                        true
                    }.getOrDefault(false)
                }
                if (ok) {
                    for (r in pending) uploaded.add(r.timeMs)
                    val latest = maxOf(pushPrefs.getLong(key, 0L), pending.last().timeMs)
                    pushPrefs.edit { putLong(key, latest) }
                }
            }
        }
    }

    private data class EmbeddedRunKey(
        val enabled: Boolean,
        val secret: String,
        val range: dev.dawnt.nivela.domain.TargetRange,
        val trusted: Boolean,
        val ssid: String?,
    )

    private suspend fun runEmbeddedServer() {
        combine(
            settings.settings.map { Triple(it.embeddedServer && it.server == null, it.embeddedSecret to it.range, it.trustedWifiSsids) }.distinctUntilChanged(),
            wifiMonitor.wifi,
        ) { (enabled, secretAndRange, trustedList), wifi ->
            val trusted = isWifiTrusted(trustedList, wifi)
            EmbeddedRunKey(
                enabled = enabled,
                secret = secretAndRange.first,
                range = secretAndRange.second,
                trusted = trusted,
                // Solo interesa al pausar: con el servidor en marcha, leer el nombre no debe reiniciarlo
                ssid = wifi.ssid.takeUnless { trusted },
            )
        }.distinctUntilChanged().collectLatest { key ->
            withContext(Dispatchers.IO) {
                when {
                    !key.enabled -> embeddedServer.stop()
                    !key.trusted -> embeddedServer.pauseUntrustedWifi(key.ssid)
                    else -> embeddedServer.start(
                        secret = key.secret,
                        range = key.range,
                        statePath = embeddedStateFile.absolutePath,
                    )
                }
            }
            if (key.enabled && key.trusted) coroutineScope {
                launch(Dispatchers.IO) { events.events.collect(embeddedServer::shareDiary) }
                launch(Dispatchers.IO) { personalForecast.collect(embeddedServer::shareForecast) }
                // Lo que leyó un nodo no se vuelve a publicar como propio
                hub.own.collect { snapshot ->
                    if (snapshot != null) withContext(Dispatchers.IO) {
                        embeddedServer.publish(snapshot.readings, snapshot.sensor, snapshot.mgdlPerMinute)
                    }
                }
            }
        }
    }
}

object Nivela {
    // Guarda el contexto de la aplicación, que vive lo mismo que el proceso
    @SuppressLint("StaticFieldLeak")
    private var graph: NivelaGraph? = null

    fun of(context: Context): NivelaGraph = synchronized(this) {
        graph ?: NivelaGraph(
            context = context.applicationContext,
            embeddedServer = RustEmbeddedServer.createOrFallback(),
        ).also { graph = it }
    }

    @VisibleForTesting
    fun replace(new: NivelaGraph?) = synchronized(this) { graph = new }
}
