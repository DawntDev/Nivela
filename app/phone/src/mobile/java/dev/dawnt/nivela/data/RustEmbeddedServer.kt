// SPDX-License-Identifier: GPL-3.0-or-later
package dev.dawnt.nivela.data

import android.util.Log
import dev.dawnt.nivela.domain.DiaryEvent
import dev.dawnt.nivela.domain.EventKind
import dev.dawnt.nivela.domain.GlucoseReading
import dev.dawnt.nivela.domain.PersonalForecast
import dev.dawnt.nivela.domain.TargetRange
import dev.dawnt.nivela.domain.arrowRates
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import uniffi.nivela_core.GlucoseReading as CoreReading
import uniffi.nivela_core.DiaryTreatment
import uniffi.nivela_core.embeddedServerSetForecaster
import uniffi.nivela_core.embeddedServerSetStatePath
import uniffi.nivela_core.embeddedServerSetTreatments
import uniffi.nivela_core.embeddedServerStart
import uniffi.nivela_core.embeddedServerStatus
import uniffi.nivela_core.embeddedServerStop
import uniffi.nivela_core.embeddedServerUpsertReadings
import java.util.TimeZone
import kotlin.math.roundToInt

/**
 * Puente entre [EmbeddedServerController] y el servidor HTTP embebido escrito en Rust dentro de
 * `core/src/embedded_server.rs` (`libnivela_core.so` vía UniFFI).
 */
class RustEmbeddedServer private constructor() : EmbeddedServerController {
    private val _status = MutableStateFlow<EmbeddedServerStatus>(EmbeddedServerStatus.Stopped)
    override val status: StateFlow<EmbeddedServerStatus> = _status.asStateFlow()

    override fun start(port: Int, secret: String, range: TargetRange, statePath: String?) {
        val tzOffsetSecs = TimeZone.getDefault().getOffset(System.currentTimeMillis()) / 1000
        _status.value = runCatching {
            if (!statePath.isNullOrBlank()) {
                embeddedServerSetStatePath(statePath)
            }
            embeddedServerStart(
                bindAddr = "0.0.0.0:$port",
                apiSecret = secret,
                lowLimit = range.low,
                highLimit = range.high,
                tzOffsetSecs = tzOffsetSecs,
            ).toUiStatus()
        }.getOrElse { err ->
            EmbeddedServerStatus.Failed(err.message ?: err.javaClass.simpleName)
        }
    }

    override fun stop() {
        _status.value = runCatching {
            embeddedServerStop().toUiStatus()
        }.getOrElse { err ->
            EmbeddedServerStatus.Failed(err.message ?: err.javaClass.simpleName)
        }
    }

    override fun pauseUntrustedWifi(currentSsid: String?) {
        runCatching { embeddedServerStop() }
        _status.value = EmbeddedServerStatus.PausedUntrustedWifi(currentSsid)
    }

    override fun publish(readings: List<GlucoseReading>, sensor: String?, latestMgdlPerMinute: Float?) {
        if (readings.isEmpty()) return
        val sensorId = sensor?.takeIf { it.isNotBlank() } ?: "phone-local"
        val latestTimeMs = readings.lastOrNull()?.timeMs
        val rates = arrowRates(readings)
        val mapped = readings.mapIndexed { i, r ->
            val (direction, delta) = readingTrendAndDelta(r, readings, latestTimeMs, latestMgdlPerMinute, fallbackDirection = "Flat", rates[i])
            CoreReading(
                id = "${sensorId}_${r.timeMs}",
                sgvMgdl = r.mgdl.roundToInt(),
                timestampMs = r.timeMs,
                direction = direction,
                deltaMgdl = delta,
                sensorId = sensorId,
                sensorType = "cgm",
                nodeId = "phone",
                rssi = null,
            )
        }
        runCatching {
            embeddedServerUpsertReadings(mapped)
            _status.value = embeddedServerStatus().toUiStatus()
        }
    }

    override fun shareDiary(events: List<DiaryEvent>) {
        runCatching { embeddedServerSetTreatments(events.map { it.toTreatment() }) }
            .onFailure { Log.e("Nivela", "diary not shared", it) }
    }

    override fun shareForecast(learned: PersonalForecast?) {
        runCatching { embeddedServerSetForecaster(learned?.learned) }
            .onFailure { Log.e("Nivela", "forecast not shared", it) }
    }

    companion object {
        /**
         * Carga `libnivela_core.so` si la arquitectura del proceso la soporta (teléfono Android arm64);
         * en pruebas JVM/Robolectric o si falta la librería nativa vuelve a [MissingEmbeddedServer].
         */
        fun createOrFallback(): EmbeddedServerController = try {
            val current = embeddedServerStatus()
            RustEmbeddedServer().apply { _status.value = current.toUiStatus() }
        } catch (_: Throwable) {
            MissingEmbeddedServer
        }

        private fun uniffi.nivela_core.EmbeddedServerStatus.toUiStatus(): EmbeddedServerStatus = when {
            running -> EmbeddedServerStatus.Running(
                port = port.toInt(),
                storedReadings = storedReadings.toInt(),
            )
            !lastError.isNullOrBlank() -> EmbeddedServerStatus.Failed(lastError!!)
            else -> EmbeddedServerStatus.Stopped
        }
    }
}

/** Con los mismos nombres que [HttpNivelaServer.pushEvent] manda al servidor de casa. */
internal fun DiaryEvent.toTreatment() = DiaryTreatment(
    id = id,
    timestampMs = timeMs,
    eventType = eventTypeOf(kind),
    carbs = amount.takeIf { kind == EventKind.Carbs },
    insulin = amount.takeIf { kind == EventKind.Insulin },
    durationMins = amount.takeIf { kind == EventKind.Exercise }?.roundToInt(),
    glucoseMgdl = amount.takeIf { kind == EventKind.Fingerstick },
    notes = name?.takeIf { it.isNotBlank() },
)
