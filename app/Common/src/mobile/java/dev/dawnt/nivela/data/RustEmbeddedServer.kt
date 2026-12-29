// SPDX-License-Identifier: GPL-3.0-or-later
package dev.dawnt.nivela.data

import dev.dawnt.nivela.domain.GlucoseReading
import dev.dawnt.nivela.domain.TargetRange
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import uniffi.nivela_core.GlucoseReading as CoreReading
import uniffi.nivela_core.embeddedServerSetStatePath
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

    override fun publish(readings: List<GlucoseReading>, sensor: String?) {
        if (readings.isEmpty()) return
        val sensorId = sensor?.takeIf { it.isNotBlank() } ?: "phone-local"
        val mapped = readings.mapIndexed { idx, r ->
            val prev = readings.getOrNull(idx - 1)
            val dtMin = if (prev != null && r.timeMs > prev.timeMs) (r.timeMs - prev.timeMs) / 60_000.0 else 0.0
            val delta = if (prev != null && dtMin in 0.5..10.0) r.mgdl - prev.mgdl else 0.0
            val rate = if (dtMin in 0.5..10.0) delta / dtMin else 0.0
            CoreReading(
                id = "${sensorId}_${r.timeMs}",
                sgvMgdl = r.mgdl.roundToInt(),
                timestampMs = r.timeMs,
                direction = rateToDirection(rate),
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

        private fun rateToDirection(mgdlPerMin: Double): String = when {
            mgdlPerMin >= 3.0 -> "DoubleUp"
            mgdlPerMin >= 2.0 -> "SingleUp"
            mgdlPerMin >= 1.0 -> "FortyFiveUp"
            mgdlPerMin <= -3.0 -> "DoubleDown"
            mgdlPerMin <= -2.0 -> "SingleDown"
            mgdlPerMin <= -1.0 -> "FortyFiveDown"
            else -> "Flat"
        }
    }
}
