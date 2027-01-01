// SPDX-License-Identifier: GPL-3.0-or-later
package dev.dawnt.nivela.data

import dev.dawnt.nivela.domain.DiaryEvent
import dev.dawnt.nivela.domain.GlucoseReading
import dev.dawnt.nivela.domain.PersonalForecast
import dev.dawnt.nivela.domain.TargetRange
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import java.net.Inet4Address
import java.net.NetworkInterface

sealed interface EmbeddedServerStatus {
    /** Esta versión de la app no trae nivela-core. */
    data object Unavailable : EmbeddedServerStatus
    data object Stopped : EmbeddedServerStatus
    /** Activado por el usuario, pero pausado automáticamente por estar fuera de las redes Wi-Fi seguras. */
    data class PausedUntrustedWifi(val currentSsid: String?) : EmbeddedServerStatus
    data class Running(val port: Int, val storedReadings: Int = 0) : EmbeddedServerStatus
    data class Failed(val reason: String) : EmbeddedServerStatus
}

/**
 * El servidor Rust que corre en este teléfono cuando no hay uno en casa. Cada función corresponde a una de
 * core/src/embedded_server.rs: [start] a `embedded_server_start`, [stop] a `embedded_server_stop`,
 * [publish] a `embedded_server_upsert_readings`, [shareDiary] a `embedded_server_set_treatments` y [shareForecast] a
 * `embedded_server_set_forecaster`.
 *
 * Las llamadas pueden bloquear un instante (abren un puerto o esperan a que termine un hilo): se hacen fuera
 * del hilo principal.
 */
interface EmbeddedServerController {
    val status: StateFlow<EmbeddedServerStatus>

    /** Escucha en todas las redes del teléfono. Si ya estaba en marcha, se reinicia con estos valores. */
    fun start(port: Int = DEFAULT_PORT, secret: String, range: TargetRange, statePath: String? = null)

    fun stop()

    /** Detiene el servidor y muestra estado pausado porque la red Wi-Fi actual no está en la lista segura. */
    fun pauseUntrustedWifi(currentSsid: String?) = stop()

    /** Añade o corrige lecturas; repetir una ya enviada no la duplica. */
    fun publish(readings: List<GlucoseReading>, sensor: String?, latestMgdlPerMinute: Float? = null)

    /** El diario completo, para las apps que leen este teléfono como un Nightscout. Lo que falte se da por borrado. */
    fun shareDiary(events: List<DiaryEvent>)

    /** Lo aprendido del historial, para que este servidor prediga igual que la app; null si está apagado. */
    fun shareForecast(learned: PersonalForecast?)

    companion object {
        const val DEFAULT_PORT = 17580
    }
}

/** Hasta que la app incluya nivela-core. No finge funcionar: la pantalla dice que aún no está disponible. */
object MissingEmbeddedServer : EmbeddedServerController {
    override val status = MutableStateFlow<EmbeddedServerStatus>(EmbeddedServerStatus.Unavailable)
    override fun start(port: Int, secret: String, range: TargetRange, statePath: String?) = Unit
    override fun stop() = Unit
    override fun pauseUntrustedWifi(currentSsid: String?) = Unit
    override fun publish(readings: List<GlucoseReading>, sensor: String?, latestMgdlPerMinute: Float?) = Unit
    override fun shareDiary(events: List<DiaryEvent>) = Unit
    override fun shareForecast(learned: PersonalForecast?) = Unit
}

/** Dirección de este teléfono en la red de casa, o null sin Wi-Fi ni cable. */
fun lanAddress(): String? = runCatching {
    NetworkInterface.getNetworkInterfaces().asSequence()
        .filter { it.isUp && !it.isLoopback && !it.isPointToPoint }
        // El Wi-Fi primero: es la red que comparten los demás equipos
        .sortedByDescending { it.name.startsWith("wlan") }
        .flatMap { it.inetAddresses.asSequence() }
        .filterIsInstance<Inet4Address>()
        .firstOrNull { it.isSiteLocalAddress }?.hostAddress
}.getOrNull()
