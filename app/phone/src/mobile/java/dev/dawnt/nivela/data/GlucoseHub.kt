// SPDX-License-Identifier: GPL-3.0-or-later
package dev.dawnt.nivela.data

import dev.dawnt.nivela.domain.DiaryEvent
import dev.dawnt.nivela.domain.GlucoseReading
import dev.dawnt.nivela.domain.GlucoseUnit
import dev.dawnt.nivela.domain.between
import dev.dawnt.nivela.domain.fillGaps
import dev.dawnt.nivela.domain.fillHoles
import dev.dawnt.nivela.domain.holes
import dev.dawnt.nivela.domain.mergeSensors
import dev.dawnt.nivela.domain.missingDays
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
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

private const val HOUR = 3_600_000L

/**
 * Sin lecturas propias durante este tiempo, se consultan y muestran las del servidor de casa (p. ej. nodos Mesh)
 * y, al reconectar tras un hueco mayor a este tiempo, se pide una vez al servidor para rellenarlo.
 */
const val HOME_AFTER_MS = 5 * 60_000L

/**
 * Sin lecturas propias durante este tiempo, valen las que un nodo mandó a este teléfono. Es menos que con el
 * servidor de casa porque preguntar aquí no gasta red, y cubre un sensor que lee cada 5 minutos y falla una vez.
 */
const val MESH_AFTER_MS = 7 * 60_000L

/** Lo último que se supo del servidor. */
data class ServerStatus(val lastSyncMs: Long? = null, val problem: ServerProblem? = null) {
    val online: Boolean get() = lastSyncMs != null && problem == null
}

/** Lo que se pudo juntar de unas fechas. Sin [complete], el servidor no respondió y puede faltar algo. */
class PeriodData(val readings: List<GlucoseReading>, val events: List<DiaryEvent>, val complete: Boolean = true)

/** Qué copia enseñar: manda el sensor de este teléfono mientras tenga lecturas recientes. */
internal fun choose(local: GlucoseSnapshot?, home: GlucoseSnapshot?, nowMs: Long): GlucoseSnapshot? {
    if (local == null) return null
    val here = local.readings.lastOrNull()
    val there = home?.readings?.lastOrNull() ?: return local
    if (home.origin == Origin.Mesh) return withNode(local, home, nowMs)
    val hereAt = here?.timeMs ?: 0L
    if (here != null && nowMs - hereAt <= HOME_AFTER_MS) {
        val filled = fillGaps(local.readings, home.readings.takeWhile { it.timeMs < hereAt })
        return if (filled === local.readings) local else local.copy(readings = filled)
    }
    return if (there.timeMs > hereAt) home.copy(readings = fillGaps(local.readings, home.readings), unit = local.unit) else local
}

/** Cierto si entre lecturas recientes del propio teléfono quedó un hueco mayor a [thresholdMs]. */
internal fun hasRecentGap(readings: List<GlucoseReading>, thresholdMs: Long, sinceMs: Long): Boolean {
    var prev = 0L
    for (r in readings) {
        if (r.timeMs < sinceMs) continue
        if (prev > 0L && r.timeMs - prev > thresholdMs) return true
        prev = r.timeMs
    }
    return false
}

/** Lo que leyó un nodo tapa los huecos de este teléfono y, cuando este calla, da también la cifra. */
private fun withNode(local: GlucoseSnapshot, node: GlucoseSnapshot, nowMs: Long): GlucoseSnapshot {
    if (local.sensor != null && !local.sensor.equals(node.sensor, ignoreCase = true)) return local
    val here = local.readings.lastOrNull()?.timeMs ?: 0
    if (nowMs - here <= MESH_AFTER_MS || node.readings.last().timeMs <= here) {
        return local.copy(readings = fillGaps(local.readings, node.readings.takeWhile { it.timeMs < here }))
    }
    return node.copy(readings = fillGaps(local.readings, node.readings), unit = local.unit)
}

/**
 * Las lecturas de nodos que valen para este teléfono. Un nodo oye también los sensores de otras personas, así que
 * con uno puesto aquí solo cuentan las de ese mismo; sin ninguno, se sigue el que ya se veía o el último que leyó.
 */
internal fun ofSensor(overview: Overview, mine: String?, shown: String?): SensorReadings? =
    if (mine != null) overview.sensors.firstOrNull { it.sensor.equals(mine, ignoreCase = true) }
    else overview.sensors.filter { it.fromNode }.let { nodes -> nodes.firstOrNull { it.sensor == shown } ?: nodes.maxByOrNull { it.readings.last().timeMs } }

/**
 * Une el sensor de este teléfono con el servidor de casa o, si el servidor es este teléfono, con sus nodos. Es la única fuente de la pantalla y de las alarmas,
 * así que las dos ven siempre lo mismo.
 */
class GlucoseHub(
    private val scope: CoroutineScope,
    private val local: GlucoseRepository,
    private val server: NivelaServer,
    private val settings: StateFlow<Settings>,
    /** El servidor de este mismo teléfono mientras está en marcha: ahí dejan sus lecturas los nodos. */
    private val embedded: Flow<ServerConfig?> = flowOf(null),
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

    /** Solo lo que leyó este teléfono: es lo único que publica como suyo. */
    val own: Flow<GlucoseSnapshot?> get() = here

    private val events = MutableStateFlow<List<DiaryEvent>>(emptyList())
    val serverEvents: StateFlow<List<DiaryEvent>> = events.asStateFlow()

    private val ticks = flow {
        while (true) {
            emit(Unit)
            delay(15_000)
        }
    }

    private data class Source(val config: ServerConfig, val origin: Origin)

    /** El servidor de casa manda. null si no hay ninguno o si el espejo está apagado. */
    private val source: Flow<Source?> = combine(settings, embedded) { settings, embedded ->
        if (settings.server != null) settings.server.takeIf { settings.mirror }?.let { Source(it, Origin.Home) }
        else embedded?.let { Source(it, Origin.Mesh) }
    }.distinctUntilChanged()

    /** Copia del servidor; null si no hay. */
    private val home: Flow<GlucoseSnapshot?> = channelFlow {
        source.collectLatest { source ->
            send(null)
            val (config, origin) = source ?: return@collectLatest
            val mesh = origin == Origin.Mesh
            var readings = emptyList<GlucoseReading>()
            var sensor: String? = null
            // De un nodo se mira una vez aunque el teléfono esté al día, por los huecos de las últimas horas
            var looked = false
            // Hasta qué lectura local ya se pidió al servidor de casa tapar un hueco > 5 min
            var backfilledUpTo = 0L
            while (true) {
                val mine = here.value
                // Con el sensor de este teléfono al día no hace falta gastar red, salvo para tapar un hueco > 5 min
                val mineAt = mine?.readings?.lastOrNull()?.timeMs ?: 0
                val late = clock() - mineAt > if (mesh) MESH_AFTER_MS else HOME_AFTER_MS
                val needGapFill = !mesh && mine != null && mineAt > backfilledUpTo &&
                    hasRecentGap(mine.readings, HOME_AFTER_MS, clock() - 2 * HOUR)
                if (mine != null && (late || needGapFill || mesh && !looked)) {
                    val from = clock() - 25 * HOUR
                    // Tras la primera carga basta con la última hora, salvo que haya habido un corte largo
                    val gap = (readings.lastOrNull()?.timeMs ?: 0).let { clock() - it }
                    val hours = if (gap < HOUR / 2) 1 else 25
                    if (mesh) {
                        looked = true
                        val found = quietly { server.overview(config, hours) }?.let { ofSensor(it, mine.sensor, sensor) }
                        if (found != null) {
                            readings = (if (found.sensor == sensor) merge(readings, found.readings) else found.readings).dropWhile { it.timeMs < from }
                            sensor = found.sensor
                            send(GlucoseSnapshot(readings, found.mgdlPerMinute, sensor = sensor, origin = origin))
                        }
                    } else sync { server.overview(config, hours) }?.let { overview ->
                        if (!late) backfilledUpTo = mineAt
                        readings = merge(readings, overview.readings).dropWhile { it.timeMs < from }
                        remember(overview.events)
                        send(GlucoseSnapshot(readings, overview.mgdlPerMinute, sensor = overview.sensor, origin = origin))
                    }
                }
                withTimeoutOrNull(if (mine == null) 1_000 else if (watched || mesh) 20_000 else 60_000) { wake.receive() }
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
        val (config, origin) = source.first() ?: return mine
        if (origin == Origin.Mesh) return withNodes(mine, config, from, days)
        if (mine.isNotEmpty() && mine.first().timeMs < from + 12 * HOUR) return mine
        val kept = past?.takeIf { it.config == config && it.days >= days && clock() - it.atMs in 0 until HOUR }
        val old = kept?.past ?: sync { server.history(config, days) }?.also { past = Kept(config, days, clock(), it) } ?: return mine
        remember(old.events)
        return mergeSensors(listOf(mine, old.readings.between(from, Long.MAX_VALUE - 1)))
    }

    /**
     * Lecturas de unas fechas, para un reporte. Primero lo que ya está en este teléfono; al servidor solo se le piden
     * los días a los que les falta algo.
     */
    suspend fun period(fromMs: Long, toMs: Long): PeriodData {
        val until = minOf(toMs, clock() + 1)
        val source = source.first()
        val recent = snapshots.value?.readings.orEmpty()
        var readings = local.history(fromMs)
        // Como en la pantalla: las últimas horas son las que se ven en la curva
        recent.firstOrNull()?.let { first -> readings = readings.takeWhile { it.timeMs < first.timeMs } + recent }
        val kept = past?.takeIf { it.config == source?.config }?.past
        val before = asked?.takeIf { it.config == source?.config && clock() - it.atMs in 0 until HOUR }
        for (saved in listOfNotNull(kept?.readings, before?.data?.readings)) readings = fillHoles(readings, saved, holes(readings, fromMs, until))
        readings = readings.between(fromMs, until - 1)
        val events = (kept?.events.orEmpty() + before?.data?.events.orEmpty()).distinctBy { it.id }

        val holes = holes(readings, fromMs, until)
        if (source == null || holes.isEmpty() || before != null && before.fromMs <= fromMs && before.toMs >= toMs) return PeriodData(readings, events)
        if (source.origin == Origin.Mesh) {
            // Los nodos dejan sus lecturas en este mismo teléfono, que guarda 14 días
            val hours = ((clock() - fromMs) / HOUR + 1).coerceIn(1, 14 * 24)
            val sensor = here.value?.sensor ?: local.snapshots.first().sensor
            val found = quietly { server.overview(source.config, hours.toInt()) }?.let { ofSensor(it, sensor, null) }
            return PeriodData(fillHoles(readings, found?.readings.orEmpty(), holes), events)
        }
        val found = mutableListOf<GlucoseReading>()
        for (days in missingDays(holes, fromMs, until)) {
            // Si no responde, insistir con cada tramo solo alarga la espera
            found += sync { server.readings(source.config, days.fromMs, days.toMs) } ?: return PeriodData(readings, events, complete = false)
        }
        val logged = sync { server.events(source.config, fromMs, until) }
        val data = PeriodData(fillHoles(readings, found, holes), (logged.orEmpty() + events).distinctBy { it.id }, complete = logged != null)
        if (data.complete) asked = Asked(source.config, fromMs, toMs, clock(), data)
        return data
    }

    /** Lo último que se pidió para un reporte: cambiar de Resumen a Completo no lo vuelve a descargar. */
    private class Asked(val config: ServerConfig, val fromMs: Long, val toMs: Long, val atMs: Long, val data: PeriodData)

    @Volatile
    private var asked: Asked? = null

    /** Los nodos tapan los huecos de este teléfono, pero solo con lecturas del mismo sensor. */
    private suspend fun withNodes(mine: List<GlucoseReading>, config: ServerConfig, from: Long, days: Int): List<GlucoseReading> {
        val sensor = here.value?.sensor ?: local.snapshots.first().sensor
        val found = quietly { server.overview(config, days * 24) }?.let { ofSensor(it, sensor, null) } ?: return mine
        return fillGaps(mine, found.readings.between(from, Long.MAX_VALUE - 1))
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

    /** Registros que llegaron del servidor por otro lado. */
    fun learn(new: List<DiaryEvent>) = remember(new)

    @Synchronized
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

    /** Preguntar a este mismo teléfono: si falla no hay nada que contar, porque su estado ya se ve en Casa. */
    private suspend fun <T> quietly(request: suspend () -> T): T? = try {
        request()
    } catch (e: CancellationException) {
        throw e
    } catch (_: Exception) {
        null
    }

    private fun merge(old: List<GlucoseReading>, new: List<GlucoseReading>): List<GlucoseReading> {
        val start = new.firstOrNull()?.timeMs ?: return old
        return old.takeWhile { it.timeMs < start } + new
    }
}
