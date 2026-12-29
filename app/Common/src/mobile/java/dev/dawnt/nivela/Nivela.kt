// SPDX-License-Identifier: GPL-3.0-or-later
package dev.dawnt.nivela

import android.annotation.SuppressLint
import android.content.Context
import android.os.PowerManager
import androidx.annotation.VisibleForTesting
import androidx.core.content.edit
import androidx.core.content.getSystemService
import dev.dawnt.nivela.alarm.AlarmPlayer
import dev.dawnt.nivela.alarm.DeviceAlarmOutput
import dev.dawnt.nivela.alarm.NivelaAlarmEngine
import dev.dawnt.nivela.alarm.Notifications
import dev.dawnt.nivela.data.EmbeddedServerController
import dev.dawnt.nivela.data.EventStore
import dev.dawnt.nivela.data.FoodStore
import dev.dawnt.nivela.data.GlucoseHub
import dev.dawnt.nivela.data.HttpNivelaServer
import dev.dawnt.nivela.data.JugglucoRepository
import dev.dawnt.nivela.data.MissingEmbeddedServer
import dev.dawnt.nivela.data.NivelaServer
import dev.dawnt.nivela.data.Origin
import dev.dawnt.nivela.data.RustEmbeddedServer
import dev.dawnt.nivela.data.SettingsStore
import dev.dawnt.nivela.domain.ConnectionLog
import dev.dawnt.nivela.domain.DiaryEvent
import dev.dawnt.nivela.domain.FoodCountry
import dev.dawnt.nivela.domain.LinkEvent
import dev.dawnt.nivela.domain.SensorInfo
import dev.dawnt.nivela.domain.familyOf
import dev.dawnt.nivela.domain.sensorEndNotice
import dev.dawnt.nivela.widget.Widgets
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import tk.glucodata.NivelaBridge
import java.io.File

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
    val repository = JugglucoRepository(settings.settings.map { it.mmol }.distinctUntilChanged())
    val hub = GlucoseHub(scope, repository, server, settings.settings)
    val events = EventStore(File(context.filesDir, "nivela-events.json"), scope)
    val foods = FoodStore(context.filesDir, scope, settings.settings.map { FoodCountry.of(it.foodCountry) ?: FoodCountry.detect() }.distinctUntilChanged())
    val notifications = Notifications(context)
    val player = AlarmPlayer(context)

    /** Pantallas de Nivela a la vista. */
    var visibleScreens = 0
        set(value) {
            field = value
            hub.watched = value > 0
        }

    val alarms = NivelaAlarmEngine(context, settings.settings, DeviceAlarmOutput(context, player, notifications) { visibleScreens > 0 })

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
            scope.launch { checkSensors() }
        }
        if (embeddedServer !== MissingEmbeddedServer) scope.launch { runEmbeddedServer() }
        scope.launch { runServerPush() }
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

    private suspend fun runServerPush() {
        settings.settings.map { it.server }.distinctUntilChanged().collectLatest { cfg ->
            if (cfg == null) return@collectLatest
            val key = "last.${cfg.url}"
            hub.snapshots.collect { snapshot ->
                // Solo se suben lecturas del sensor local de este teléfono (nunca el espejo de casa)
                if (snapshot == null || snapshot.origin != Origin.Phone || snapshot.readings.isEmpty()) return@collect
                val lastPushed = pushPrefs.getLong(key, 0L)
                val floor = if (lastPushed > 0L) lastPushed else System.currentTimeMillis() - 24 * 3_600_000L
                val pending = snapshot.readings.filter { it.timeMs > floor }
                if (pending.isEmpty()) return@collect
                val ok = withContext(Dispatchers.IO) {
                    runCatching {
                        for (batch in pending.chunked(500)) {
                            serverClient.pushEntries(cfg, batch, snapshot.sensor)
                        }
                        true
                    }.getOrDefault(false)
                }
                if (ok) {
                    pushPrefs.edit { putLong(key, pending.last().timeMs) }
                }
            }
        }
    }

    private suspend fun runEmbeddedServer() {
        settings.settings.map { Triple(it.embeddedServer && it.server == null, it.embeddedSecret, it.range) }.distinctUntilChanged().collectLatest { (on, secret, range) ->
            withContext(Dispatchers.IO) { if (on) embeddedServer.start(secret = secret, range = range) else embeddedServer.stop() }
            if (on) hub.snapshots.collect { snapshot ->
                // Lo que viene del servidor de casa no se vuelve a publicar como propio
                if (snapshot != null && snapshot.origin == Origin.Phone) withContext(Dispatchers.IO) {
                    embeddedServer.publish(snapshot.readings, snapshot.sensor)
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
