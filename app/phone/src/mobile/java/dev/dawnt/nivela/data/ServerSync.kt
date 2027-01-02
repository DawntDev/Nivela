// SPDX-License-Identifier: GPL-3.0-or-later
package dev.dawnt.nivela.data

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

/** `valor · a + b`, en mg/dL, desde [timeMs]. */
data class Calibration(val timeMs: Long, val a: Double, val b: Double)

/** Lo calibrado en un sensor, para que el servidor se lo aplique a lo que leen los nodos. [past]: vale también para lo anterior. */
data class SensorCalibration(val sensor: String, val past: Boolean, val points: List<Calibration>)

/** El ajuste que es el mismo en el teléfono y en su servidor, y cuándo se cambió. */
data class SharedForecast(val personal: Boolean, val changedMs: Long)

/**
 * Mantiene iguales el teléfono y su servidor, sea el de casa o el que lleva él mismo. Qué cambio gana lo decide el
 * servidor, en core/glucose/src/settings.rs. Uno anterior a esto responde que no lo conoce y se sigue como siempre.
 */
class ServerSync(
    private val server: NivelaServer,
    private val settings: SettingsStore,
    private val calibrations: suspend () -> List<SensorCalibration>,
    /** Trae del servidor lo que cambió en el diario. */
    private val diary: suspend (ServerConfig) -> Unit = {},
    /** Cada cuánto se pregunta si nadie avisa antes. */
    private val every: (ServerConfig) -> Long,
) {
    private val wake = Channel<Unit>(Channel.CONFLATED)

    fun poke() {
        wake.trySend(Unit)
    }

    suspend fun run(target: Flow<ServerConfig?>): Unit = coroutineScope {
        launch { settings.settings.map { it.personalForecastMs }.distinctUntilChanged().collect { poke() } }
        target.distinctUntilChanged().collectLatest { config ->
            var sent = emptyList<SensorCalibration>()
            while (config != null) {
                quietly {
                    val mine = settings.settings.value.run { SharedForecast(personalForecast, personalForecastMs) }
                    settings.adopt(server.shareForecast(config, mine), instead = mine)
                }
                quietly {
                    val now = calibrations()
                    if (now != sent && now.isNotEmpty()) server.pushCalibrations(config, now)
                    sent = now
                }
                quietly { diary(config) }
                withTimeoutOrNull(every(config)) { wake.receive() }
            }
        }
    }

    private suspend fun quietly(request: suspend () -> Unit) = try {
        request()
    } catch (e: CancellationException) {
        throw e
    } catch (_: Exception) {
        // Sin red se intenta a la vuelta siguiente
    }
}
