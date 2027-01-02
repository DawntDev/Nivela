// SPDX-License-Identifier: GPL-3.0-or-later
package dev.dawnt.nivela.data

import dev.dawnt.nivela.domain.GlucoseReading
import dev.dawnt.nivela.domain.GlucoseUnit
import dev.dawnt.nivela.domain.Trend
import dev.dawnt.nivela.domain.formatGlucose
import dev.dawnt.nivela.domain.latestTrend
import dev.dawnt.nivela.domain.MGDL_PER_MMOL
import dev.dawnt.nivela.domain.mainSensor
import dev.dawnt.nivela.domain.mergeSensors
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import tk.glucodata.NivelaBridge

/** De dónde vienen las lecturas: del sensor de este teléfono, del servidor de casa o de un nodo que las manda a este teléfono. */
enum class Origin { Phone, Home, Mesh }

data class GlucoseSnapshot(
    /** De la más antigua a la más reciente. */
    val readings: List<GlucoseReading> = emptyList(),
    /** El ritmo de ahora mismo: salta con cada bache. Es el de las alarmas; para enseñarlo está [trend]. */
    val mgdlPerMinute: Float? = null,
    val unit: GlucoseUnit = GlucoseUnit.MgDl,
    val sensor: String? = null,
    /** El motor no arrancó: no hay datos ni los habrá hasta resolverlo. */
    val engineFailed: Boolean = false,
    val origin: Origin = Origin.Phone,
    /** Cuál de los sensores de este teléfono da la cifra, con el nombre de su ficha. [sensor] es su clave en el servidor. */
    val main: String? = null,
) {
    /** La flecha que se enseña (NV-T), sin los baches del sensor. */
    val trend: Trend by lazy { latestTrend(readings, mgdlPerMinute) }
}

/** De dónde salen las lecturas. Hoy el motor de Juggluco; más adelante, nivela-core por UniFFI. */
interface GlucoseRepository {
    /** Fría: solo lee mientras alguien la colecta. Emite al empezar y con cada cambio. */
    val snapshots: Flow<GlucoseSnapshot>

    /** Lecturas desde [fromMs], de la más antigua a la más reciente. */
    suspend fun history(fromMs: Long): List<GlucoseReading>
}

/**
 * Lee el historial nativo cuando cambia el número de lecturas. El motor avisa de las que llegan por
 * Bluetooth; además se le pregunta cada pocos segundos, por las que llegan de otro modo.
 *
 * @param mmolFallback unidad elegida en Ajustes, para cuando el motor no arrancó
 * @param chosen el sensor elegido para dar la cifra, si hay varios
 */
class JugglucoRepository(private val mmolFallback: Flow<Boolean>, private val chosen: () -> String?) : GlucoseRepository {
    private val arrivals = Channel<Unit>(Channel.CONFLATED)

    /** Llegó una lectura o cambió la unidad: no esperar al siguiente turno. */
    fun refresh() {
        arrivals.trySend(Unit)
    }

    private data class Version(val sensors: List<Long>, val counts: List<Int>, val calibration: Int, val mmol: Boolean, val chosen: String?)

    /** Lo último que dijo el motor de cada sensor: solo habla del que acaba de leer, que puede no ser el que manda. */
    private val said = mutableMapOf<Long, NivelaBridge.Latest>()

    override val snapshots: Flow<GlucoseSnapshot> = flow {
        if (!NivelaBridge.ready) {
            emitAll(mmolFallback.map { GlucoseSnapshot(engineFailed = true, unit = if (it) GlucoseUnit.MmolL else GlucoseUnit.MgDl) })
            return@flow
        }
        var seen: Version? = null
        while (true) {
            val sensors = withContext(Dispatchers.Main.immediate) { NivelaBridge.activeSensors() }
            val version = Version(sensors.toList(), sensors.map(NivelaBridge::readingCount), NivelaBridge.calibrationMark(sensors), NivelaBridge.usesMmol, chosen())
            if (version != seen) {
                emit(read(sensors, version.mmol))
                seen = version
            }
            withTimeoutOrNull(POLL_MS) { arrivals.receive() }
        }
    }.flowOn(Dispatchers.Default)

    private fun read(sensors: LongArray, mmol: Boolean): GlucoseSnapshot {
        val unit = if (mmol) GlucoseUnit.MmolL else GlucoseUnit.MgDl
        val main = mainOf(sensors)
        val history = historyOf(sensors, main, System.currentTimeMillis() / 1000 - HISTORY_SECONDS)
        NivelaBridge.latest()?.let { new -> sensors.firstOrNull { NivelaBridge.lastReadingMs(it) == new.timeMs }?.let { said[it] = new } }
        val latest = said[main]
        return GlucoseSnapshot(
            readings = withEngineText(history, latest?.timeMs, latest?.text, unit),
            mgdlPerMinute = latest?.mgdlPerMinute?.takeIf { latest.timeMs == history.lastOrNull()?.timeMs },
            unit = unit,
            sensor = latest?.sensor ?: main?.let(NivelaBridge::nameOf),
            main = main?.let(NivelaBridge::nameOf),
        )
    }

    override suspend fun history(fromMs: Long): List<GlucoseReading> {
        if (!NivelaBridge.ready) return emptyList()
        val sensors = withContext(Dispatchers.Main.immediate) { NivelaBridge.activeSensors() }
        return withContext(Dispatchers.Default) { historyOf(sensors, mainOf(sensors), fromMs / 1000) }
    }

    private fun mainOf(sensors: LongArray): Long? {
        // El motor los da del más nuevo al más viejo (Sensoren::bluetoothactive)
        val placed = sensors.reversed()
        val name = chosen()
        val picked = if (name == null) -1 else placed.indexOfFirst { NivelaBridge.nameOf(it) == name }
        return placed.getOrNull(mainSensor(placed.map(NivelaBridge::lastReadingMs), picked, System.currentTimeMillis()))
    }

    private fun historyOf(sensors: LongArray, main: Long?, fromSeconds: Long): List<GlucoseReading> {
        val histories = sensors.map { sensor ->
            val h = NivelaBridge.history(sensor, fromSeconds)
            List(h.timesMs.size) { GlucoseReading(h.timesMs[it], h.mgdl[it].toDouble()) }
                .sortedBy { it.timeMs }
                .distinctBy { it.timeMs }
        }
        return mergeSensors(histories, histories.getOrNull(sensors.indexOfFirst { it == main }))
    }

    private companion object {
        const val POLL_MS = 5_000L
        /** 24 h de gráfica y un margen para que la curva entre por el borde. */
        const val HISTORY_SECONDS = 25 * 3600L
    }
}

/**
 * La última cifra debe ser la misma que en la notificación. El motor calibra "ahora" y "en el historial"
 * con cálculos distintos; si no coinciden, manda el texto de la notificación.
 */
internal fun withEngineText(
    history: List<GlucoseReading>,
    latestMs: Long?,
    text: String?,
    unit: GlucoseUnit,
): List<GlucoseReading> {
    val last = history.lastOrNull() ?: return history
    if (last.timeMs != latestMs || text == null || text == formatGlucose(last.mgdl, unit)) return history
    // Fuera de escala el motor escribe "<40" o ">500": se queda el número del historial
    val shown = text.toDoubleOrNull() ?: return history
    val mgdl = if (unit == GlucoseUnit.MmolL) shown * MGDL_PER_MMOL else shown
    return history.dropLast(1) + last.copy(mgdl = mgdl)
}
