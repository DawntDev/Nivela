// SPDX-License-Identifier: GPL-3.0-or-later
package dev.dawnt.nivela.data

import dev.dawnt.nivela.domain.DiaryEvent
import dev.dawnt.nivela.domain.GlucoseReading
import dev.dawnt.nivela.domain.GlucoseUnit
import dev.dawnt.nivela.domain.STALE_MS
import dev.dawnt.nivela.domain.between
import dev.dawnt.nivela.domain.isStale
import dev.dawnt.nivela.domain.mergeSensors
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.channelFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

private const val HOUR = 3_600_000L

/** El servidor se consulta antes de dar por perdido el sensor, para que «sin datos» no suene por una carrera. */
private const val HEAD_START_MS = 5 * 60_000L

/** Lo último que se supo del servidor. */
data class ServerStatus(val lastSyncMs: Long? = null, val problem: ServerProblem? = null) {
    val online: Boolean get() = lastSyncMs != null && problem == null
}

/** Qué copia enseñar: manda el sensor de este teléfono mientras tenga lecturas recientes. */
internal fun choose(local: GlucoseSnapshot?, home: GlucoseSnapshot?, nowMs: Long): GlucoseSnapshot? {
    if (local == null) return null
    val here = local.readings.lastOrNull()
    val there = home?.readings?.lastOrNull() ?: return local
    if (!isStale(here, nowMs)) return local
    return if (here == null || there.timeMs > here.timeMs) home.copy(unit = local.unit) else local
}

/**
 * Une el sensor de este teléfono y el servidor de casa. Es la única fuente de la pantalla y de las alarmas,
 * así que las dos ven siempre lo mismo.
 */
class GlucoseHub(
    private val scope: CoroutineScope,
    private val local: GlucoseRepository,
    private val server: NivelaServer,
    private val settings: StateFlow<Settings>,
    private val clock: () -> Long = System::currentTimeMillis,
) {
    private val status = MutableStateFlow(ServerStatus())
    val serverStatus: StateFlow<ServerStatus> = status.asStateFlow()

    /** Con la pantalla abierta se pregunta más seguido. */
    @Volatile
    var watched = false

    private val wake = Channel<Unit>(Channel.CONFLATED)

    /** Pregunta ya al servidor si hace falta. Las esperas no avanzan mientras el teléfono duerme. */
    fun poke() {
        wake.trySend(Unit)
    }

    private val here = local.snapshots.map<GlucoseSnapshot, GlucoseSnapshot?> { it }
        .stateIn(scope, SharingStarted.WhileSubscribed(5_000), null)

    private val events = MutableStateFlow<List<DiaryEvent>>(emptyList())
    val serverEvents: StateFlow<List<DiaryEvent>> = events.asStateFlow()

    private val ticks = flow {
        while (true) {
            emit(Unit)
            delay(15_000)
        }
    }

    /** Copia del servidor; null si no hay o si el espejo está apagado. */
    private val home: Flow<GlucoseSnapshot?> = channelFlow {
        settings.map { it.server.takeIf { _ -> it.mirror } }.distinctUntilChanged().collectLatest { config ->
            send(null)
            if (config == null) return@collectLatest
            var readings = emptyList<GlucoseReading>()
            while (true) {
                val mine = here.value
                // Con el sensor de este teléfono al día no hace falta gastar red
                val mineAt = mine?.readings?.lastOrNull()?.timeMs ?: 0
                if (mine != null && clock() - mineAt > STALE_MS - HEAD_START_MS) {
                    val from = clock() - 25 * HOUR
                    // Tras la primera carga basta con la última hora, salvo que haya habido un corte largo
                    val gap = (readings.lastOrNull()?.timeMs ?: 0).let { clock() - it }
                    val overview = sync { server.overview(config, if (gap < HOUR / 2) 1 else 25) }
                    if (overview != null) {
                        readings = merge(readings, overview.readings).dropWhile { it.timeMs < from }
                        remember(overview.events)
                        send(GlucoseSnapshot(readings, overview.mgdlPerMinute, sensor = overview.sensor, origin = Origin.Home))
                    }
                }
                withTimeoutOrNull(if (mine == null) 1_000 else if (watched) 20_000 else 60_000) { wake.receive() }
            }
        }
    }

    val snapshots: StateFlow<GlucoseSnapshot?> = combine(here, home, ticks) { local, home, _ -> choose(local, home, clock()) }
        .stateIn(scope, SharingStarted.WhileSubscribed(5_000), null)

    /** Nodos de la casa mientras alguien los mire; null hasta la primera respuesta. */
    val nodes: Flow<List<MeshNode>?> = channelFlow {
        settings.map { it.server }.distinctUntilChanged().collectLatest { config ->
            send(null)
            while (config != null) {
                sync { server.topology(config) }?.let { send(it) }
                delay(15_000)
            }
        }
    }

    init {
        // El estado de un servidor no vale para el siguiente
        scope.launch {
            settings.map { it.server }.distinctUntilChanged().collectLatest {
                status.value = ServerStatus()
                events.value = emptyList()
            }
        }
    }

    /**
     * Historial largo. El del motor solo cubre los sensores activos, así que el servidor, si lo hay, completa
     * los días anteriores.
     */
    suspend fun history(days: Int): List<GlucoseReading> {
        val from = clock() - days * 24 * HOUR
        val mine = local.history(from)
        val config = settings.value.server?.takeIf { settings.value.mirror } ?: return mine
        if (mine.isNotEmpty() && mine.first().timeMs < from + 12 * HOUR) return mine
        val kept = past?.takeIf { it.config == config && it.days >= days && clock() - it.atMs in 0 until HOUR }
        val old = kept?.past ?: sync { server.history(config, days) }?.also { past = Kept(config, days, clock(), it) } ?: return mine
        remember(old.events)
        return mergeSensors(listOf(mine, old.readings.between(from, Long.MAX_VALUE - 1)))
    }

    /**
     * Un mes son más de 10 MB: no se vuelve a descargar cada vez que se abre la app. Lo que llega mientras
     * tanto está en [snapshots], que cubre 25 horas.
     */
    private class Kept(val config: ServerConfig, val days: Int, val atMs: Long, val past: Past)

    @Volatile
    private var past: Kept? = null

    /**
     * Canjea el código del QR. Solo sirve una vez, así que la clave se guarda con [save] antes de comprobar
     * nada más: si la comprobación falla por la red, el teléfono sigue vinculado.
     */
    suspend fun pair(code: PairCode, label: String, save: (ServerConfig) -> Unit): PairResult {
        val config = try {
            ServerConfig(code.server, server.redeem(code, label))
        } catch (e: ServerException) {
            return PairResult(false, e.problem)
        }
        save(config)
        return try {
            check(config)
            PairResult(true, null)
        } catch (e: ServerException) {
            PairResult(true, e.problem)
        }
    }

    /** Comprueba una dirección antes de guardarla. Lanza [ServerException] si no sirve. */
    suspend fun check(config: ServerConfig) {
        server.overview(config, 1)
    }

    private fun remember(new: List<DiaryEvent>) {
        events.value = (new + events.value).distinctBy { it.id }.sortedBy { it.timeMs }
    }

    private suspend fun <T> sync(request: suspend () -> T): T? = try {
        request().also { status.value = ServerStatus(clock()) }
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        status.value = status.value.copy(problem = (e as? ServerException)?.problem ?: ServerProblem.Failed)
        null
    }

    private fun merge(old: List<GlucoseReading>, new: List<GlucoseReading>): List<GlucoseReading> {
        val start = new.firstOrNull()?.timeMs ?: return old
        return old.takeWhile { it.timeMs < start } + new
    }
}
