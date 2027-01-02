// SPDX-License-Identifier: GPL-3.0-or-later
package dev.dawnt.nivela

import android.app.Application
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import dev.dawnt.nivela.alarm.AlarmState
import dev.dawnt.nivela.data.EmbeddedServerStatus
import dev.dawnt.nivela.data.Problem
import dev.dawnt.nivela.data.SystemHealth
import dev.dawnt.nivela.data.lanAddress
import dev.dawnt.nivela.domain.GlucoseReading
import dev.dawnt.nivela.domain.SensorInfo
import dev.dawnt.nivela.ui.NivelaUi
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.channelFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import tk.glucodata.NivelaBridge

private const val HISTORY_DAYS = 30

/** Junta todo lo que pinta la pantalla. Deja de preguntar 5 s después de que se oculta; el margen cubre los giros. */
class NivelaViewModel(app: Application) : AndroidViewModel(app) {
    private val graph = Nivela.of(app)
    private val health = SystemHealth(app)
    private val problems = MutableStateFlow(emptySet<Problem>())
    private val visible = SharingStarted.WhileSubscribed(5_000)

    private val history = channelFlow<List<GlucoseReading>?> {
        combine(graph.settings.settings, graph.embeddedServer.status) { settings, embedded ->
            Triple(settings.server, settings.mirror, embedded is EmbeddedServerStatus.Running)
        }.distinctUntilChanged().collectLatest {
            while (true) {
                send(graph.hub.history(HISTORY_DAYS))
                delay(15 * 60_000)
            }
        }
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(10 * 60_000), null)

    private val sensorsChanged = Channel<Unit>(Channel.CONFLATED)

    /** El motor no avisa de los cambios de sensor; los que hace esta pantalla, sí. */
    private val sensors = flow {
        while (true) {
            emit(graph.checkSensors())
            withTimeoutOrNull(15_000) { sensorsChanged.receive() }
        }
    }.distinctUntilChanged()

    private val events = graph.diary.events

    private val base = combine(graph.hub.snapshots, graph.settings.settings, history, events, sensors) { snapshot, settings, history, events, sensors ->
        NivelaUi(snapshot, settings, history, events, sensors)
    }

    private val withAlarm = combine(base, graph.alarms.state, graph.foods.library, graph.personalForecast) { ui, alarmState, foods, personal ->
        ui.copy(
            alarmState = alarmState,
            foods = foods,
            personalForecast = personal,
        )
    }

    private val allNodes = combine(graph.hub.nodes, graph.embeddedNodes, graph.settings.settings) { remote, local, s ->
        if (s.server != null) remote else local
    }

    val ui: StateFlow<NivelaUi> = combine(
        withAlarm,
        problems,
        combine(graph.hub.serverStatus, allNodes, graph.connectionLog, ::Triple),
        graph.embeddedServer.status,
        combine(network(), graph.wifiMonitor.wifi, combine(graph.clarity.state, graph.backups.state, graph.engineTrial.state, ::Triple), ::Triple),
    ) { ui, problems, (server, nodes, links), embedded, (address, wifi, outside) ->
        val (clarity, backup, engine) = outside
        ui.copy(engine = engine, backup = backup, clarity = clarity, problems = problems, server = server, nodes = nodes, links = links, embedded = embedded, lanAddress = address, wifi = wifi)
    }.stateIn(viewModelScope, visible, NivelaUi(settings = graph.settings.settings.value))

    private fun network() = flow {
        while (true) {
            emit(withContext(Dispatchers.IO) { lanAddress() })
            delay(30_000)
        }
    }.distinctUntilChanged()

    /** Al volver a la pantalla: la persona pudo cambiar un permiso en los ajustes del sistema. */
    fun refreshProblems() {
        problems.value = health.problems(needsBluetooth = NivelaBridge.sensors().isNotEmpty())
        graph.wifiMonitor.refresh()
    }

    /** Se agregó, se quitó o se calibró un sensor desde la pantalla. */
    fun sensorsChanged() {
        sensorsChanged.trySend(Unit)
        graph.repository.refresh()
        refreshProblems()
    }
}
