// SPDX-License-Identifier: GPL-3.0-or-later
package dev.dawnt.nivela.data

import dev.dawnt.nivela.domain.GlucoseReading
import dev.dawnt.nivela.domain.GlucoseUnit
import dev.dawnt.nivela.domain.formatGlucose
import dev.dawnt.nivela.domain.MGDL_PER_MMOL
import dev.dawnt.nivela.domain.mergeSensors
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.withContext
import tk.glucodata.NivelaBridge

data class GlucoseSnapshot(
    /** De la más antigua a la más reciente. */
    val readings: List<GlucoseReading> = emptyList(),
    val mgdlPerMinute: Float? = null,
    val unit: GlucoseUnit = GlucoseUnit.MgDl,
    val sensor: String? = null,
    /** El motor no arrancó: no hay datos ni los habrá hasta resolverlo. */
    val engineFailed: Boolean = false,
)

/** De dónde salen las lecturas. Hoy el motor de Juggluco; más adelante, nivela-core por UniFFI. */
interface GlucoseRepository {
    /** Fría: solo lee mientras alguien la colecta. Emite al empezar y con cada cambio. */
    val snapshots: Flow<GlucoseSnapshot>
}

/**
 * Lee el historial nativo. El motor no avisa de lecturas nuevas fuera de sus propias pantallas, así que
 * se le pregunta cada pocos segundos si cambió el número de lecturas; solo entonces se lee el historial.
 */
class JugglucoRepository : GlucoseRepository {
    private data class Version(val sensors: List<Long>, val counts: List<Int>, val mmol: Boolean)

    override val snapshots: Flow<GlucoseSnapshot> = flow {
        if (!NivelaBridge.ready) {
            emit(GlucoseSnapshot(engineFailed = true))
            return@flow
        }
        var seen: Version? = null
        while (true) {
            val sensors = withContext(Dispatchers.Main.immediate) { NivelaBridge.activeSensors() }
            val version = Version(sensors.toList(), sensors.map(NivelaBridge::readingCount), NivelaBridge.usesMmol)
            if (version != seen) {
                emit(read(sensors, version.mmol))
                seen = version
            }
            delay(POLL_MS)
        }
    }.flowOn(Dispatchers.Default)

    private fun read(sensors: LongArray, mmol: Boolean): GlucoseSnapshot {
        val unit = if (mmol) GlucoseUnit.MmolL else GlucoseUnit.MgDl
        val from = System.currentTimeMillis() / 1000 - HISTORY_SECONDS
        val history = mergeSensors(
            sensors.map { sensor ->
                val h = NivelaBridge.history(sensor, from)
                List(h.timesMs.size) { GlucoseReading(h.timesMs[it], h.mgdl[it].toDouble()) }
                    .sortedBy { it.timeMs }
                    .distinctBy { it.timeMs }
            }
        )
        val latest = NivelaBridge.latest()
        return GlucoseSnapshot(
            readings = withEngineText(history, latest?.timeMs, latest?.text, unit),
            mgdlPerMinute = latest?.mgdlPerMinute?.takeIf { latest.timeMs == history.lastOrNull()?.timeMs },
            unit = unit,
            sensor = latest?.sensor,
        )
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
