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

    /** El motor no avisa de los cambios de sensor ni de cuándo empieza o termina de sonar. */
    private class Engine(val sensors: List<SensorInfo> = emptyList(), val ringing: Boolean = false)

    private val engine = flow {
        var sensors = emptyList<SensorInfo>()
        var ticks = 0
        while (true) {
            if (ticks++ % 15 == 0) sensors = graph.checkSensors()
            emit(Engine(sensors, NivelaBridge.alarmRinging))
            delay(1_000)
        }
    }.distinctUntilChanged { a, b -> a.sensors == b.sensors && a.ringing == b.ringing }

    private val events = combine(graph.events.events, graph.hub.serverEvents) { mine, home ->
        (mine + home).distinctBy { it.id }.sortedBy { it.timeMs }
    }

    private val base = combine(graph.hub.snapshots, graph.settings.settings, history, events, engine) { snapshot, settings, history, events, engine ->
        NivelaUi(snapshot, settings, history, events, engine.sensors, alarmRinging = engine.ringing)
    }

    private val withAlarm = combine(base, graph.alarms.state, graph.foods.library) { ui, alarmState, foods ->
        ui.copy(
            alarmRinging = ui.alarmRinging || alarmState is AlarmState.Ringing,
            alarmState = alarmState,
            foods = foods,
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
        combine(network(), graph.wifiMonitor.wifi, ::Pair),
    ) { ui, problems, (server, nodes, links), embedded, (address, wifi) ->
        ui.copy(problems = problems, server = server, nodes = nodes, links = links, embedded = embedded, lanAddress = address, wifi = wifi)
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
}
