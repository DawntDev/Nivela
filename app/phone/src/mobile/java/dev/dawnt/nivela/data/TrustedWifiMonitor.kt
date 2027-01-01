// SPDX-License-Identifier: GPL-3.0-or-later
package dev.dawnt.nivela.data

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.net.wifi.WifiInfo
import android.net.wifi.WifiManager
import android.os.Build
import androidx.core.content.ContextCompat
import androidx.core.content.getSystemService
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/** Estado actual del Wi-Fi para decidir si el servidor embebido puede permanecer encendido. */
data class WifiState(
    val onWifi: Boolean = false,
    val ssid: String? = null,
    val needsLocationPermission: Boolean = false,
)

/**
 * Decide si la red actual permite encender el servidor embebido.
 * - Lista vacía: sin restricción (siempre permitido cuando el interruptor está activo).
 * - Lista con redes seguras: exige estar en Wi-Fi y coincidir exactamente (sin distinguir mayúsculas) con una red guardada.
 */
fun isWifiTrusted(trustedSsids: List<String>, wifi: WifiState): Boolean {
    val clean = trustedSsids.map { it.trim() }.filter { it.isNotEmpty() }
    if (clean.isEmpty()) return true
    if (!wifi.onWifi) return false
    val current = wifi.ssid?.trim()?.takeIf { it.isNotEmpty() } ?: return false
    return clean.any { it.equals(current, ignoreCase = true) }
}

internal fun sanitizeSsid(raw: String?): String? {
    val s = raw?.trim()?.removePrefix("\"")?.removeSuffix("\"")?.trim() ?: return null
    if (s.isEmpty() || s.equals("<unknown ssid>", ignoreCase = true) || s.equals("0x", ignoreCase = true)) {
        return null
    }
    return s
}

/**
 * Observa el Wi-Fi para encender o apagar el servidor embebido al entrar o salir de las redes seguras.
 *
 * Android solo deja leer el nombre del Wi-Fi con la app a la vista. Por eso se recuerda el de cada conexión:
 * mientras el teléfono siga en la misma, su nombre no cambia aunque Android lo oculte en segundo plano.
 */
class TrustedWifiMonitor(context: Context) {
    private val appContext = context.applicationContext
    private val connectivity = appContext.getSystemService<ConnectivityManager>()
    private val wifiManager = appContext.getSystemService<WifiManager>()

    /** Conexiones Wi-Fi abiertas y su nombre, o null si Android todavía no lo ha dejado leer. */
    private val networks = LinkedHashMap<Network, String?>()
    private val _wifi = MutableStateFlow(WifiState())
    val wifi: StateFlow<WifiState> = _wifi.asStateFlow()

    init {
        val cm = connectivity
        val active = cm?.activeNetwork
        if (active != null && cm.getNetworkCapabilities(active)?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) == true) {
            networks[active] = null
        }
        refresh()
        registerCallback()
    }

    /** Al volver a la pantalla: ahora sí se puede leer el nombre, o la persona acaba de dar el permiso. */
    @Synchronized
    fun refresh() {
        networks.keys.lastOrNull()?.let { networks[it] = systemSsid() ?: networks[it] }
        publish()
    }

    @Synchronized
    private fun seen(network: Network, caps: NetworkCapabilities?) {
        networks[network] = ssidOf(caps) ?: networks[network] ?: systemSsid()
        publish()
    }

    @Synchronized
    private fun lost(network: Network) {
        networks.remove(network)
        publish()
    }

    private fun publish() {
        val ssid = networks.values.lastOrNull()
        val hasLocation = ContextCompat.checkSelfPermission(appContext, Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED
        _wifi.value = WifiState(onWifi = networks.isNotEmpty(), ssid = ssid, needsLocationPermission = ssid == null && !hasLocation)
    }

    private fun registerCallback() {
        val cm = connectivity ?: return
        val request = NetworkRequest.Builder().addTransportType(NetworkCapabilities.TRANSPORT_WIFI).build()
        val callback = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            object : ConnectivityManager.NetworkCallback(FLAG_INCLUDE_LOCATION_INFO) {
                override fun onAvailable(network: Network) = seen(network, null)
                override fun onCapabilitiesChanged(network: Network, caps: NetworkCapabilities) = seen(network, caps)
                override fun onLost(network: Network) = lost(network)
            }
        } else {
            object : ConnectivityManager.NetworkCallback() {
                override fun onAvailable(network: Network) = seen(network, null)
                override fun onCapabilitiesChanged(network: Network, caps: NetworkCapabilities) = seen(network, caps)
                override fun onLost(network: Network) = lost(network)
            }
        }
        runCatching { cm.registerNetworkCallback(request, callback) }
    }

    private fun ssidOf(caps: NetworkCapabilities?): String? =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) sanitizeSsid((caps?.transportInfo as? WifiInfo)?.ssid) else null

    @Suppress("DEPRECATION")
    private fun systemSsid(): String? = runCatching { sanitizeSsid(wifiManager?.connectionInfo?.ssid) }.getOrNull()
}
