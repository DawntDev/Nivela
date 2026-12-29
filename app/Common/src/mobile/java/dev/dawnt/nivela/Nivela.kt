// SPDX-License-Identifier: GPL-3.0-or-later
package dev.dawnt.nivela

import android.annotation.SuppressLint
import android.content.Context
import android.os.PowerManager
import androidx.annotation.VisibleForTesting
import androidx.core.content.getSystemService
import dev.dawnt.nivela.alarm.AlarmPlayer
import dev.dawnt.nivela.alarm.DeviceAlarmOutput
import dev.dawnt.nivela.alarm.NivelaAlarmEngine
import dev.dawnt.nivela.alarm.Notifications
import dev.dawnt.nivela.data.EmbeddedServerController
import dev.dawnt.nivela.data.EventStore
import dev.dawnt.nivela.data.GlucoseHub
import dev.dawnt.nivela.data.HttpNivelaServer
import dev.dawnt.nivela.data.JugglucoRepository
import dev.dawnt.nivela.data.MissingEmbeddedServer
import dev.dawnt.nivela.data.NivelaServer
import dev.dawnt.nivela.data.Origin
import dev.dawnt.nivela.data.RustEmbeddedServer
import dev.dawnt.nivela.data.SettingsStore
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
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
    val settings = SettingsStore(context)
    val repository = JugglucoRepository(settings.settings.map { it.mmol }.distinctUntilChanged())
    val hub = GlucoseHub(scope, repository, server, settings.settings)
    val events = EventStore(File(context.filesDir, "nivela-events.json"), scope)
    val notifications = Notifications(context)
    val player = AlarmPlayer(context)

    /** Pantallas de Nivela a la vista. */
    var visibleScreens = 0
        set(value) {
            field = value
            hub.watched = value > 0
        }

    val alarms = NivelaAlarmEngine(context, settings.settings, DeviceAlarmOutput(context, player, notifications) { visibleScreens > 0 })

    init {
        // Al volver del hilo de Bluetooth el teléfono puede dormirse antes de evaluar la lectura
        val lock = context.getSystemService<PowerManager>()?.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "Nivela:reading")
            ?.apply { setReferenceCounted(false) }
        NivelaBridge.onReading {
            lock?.acquire(5_000)
            repository.refresh()
        }
        if (embeddedServer !== MissingEmbeddedServer) scope.launch { runEmbeddedServer() }
    }

    private suspend fun runEmbeddedServer() {
        settings.settings.map { Triple(it.embeddedServer, it.embeddedSecret, it.range) }.distinctUntilChanged().collectLatest { (on, secret, range) ->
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
