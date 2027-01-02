// SPDX-License-Identifier: GPL-3.0-or-later
package dev.dawnt.nivela.data

import android.content.Context
import android.content.SharedPreferences
import androidx.core.content.edit
import dev.dawnt.nivela.domain.AlarmKind
import dev.dawnt.nivela.domain.AlarmLimits
import dev.dawnt.nivela.domain.AlarmSwitches
import dev.dawnt.nivela.domain.TargetRange
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.net.URI
import java.security.SecureRandom
import tk.glucodata.BuildConfig

enum class ThemeChoice { System, Electric, Midnight }

enum class Tone { Pico, Bell, Siren, Soft }

/** Dirección sin barra final y clave de lectura y escritura; vacía si el servidor no la pide. */
data class ServerConfig(val url: String, val secret: String) {
    val host: String get() = runCatching { URI(url).host }.getOrNull() ?: url

    /** Sin la clave, para que nunca acabe en un registro. */
    override fun toString() = "ServerConfig($url)"
}

data class Settings(
    val theme: ThemeChoice = ThemeChoice.System,
    val alarms: AlarmSwitches = AlarmSwitches(),
    val tone: Tone = Tone.Pico,
    /** Vibra un momento antes de sonar, por si basta con eso. */
    val vibrateFirst: Boolean = false,
    /** Dice la lectura en voz alta mientras suena. */
    val speak: Boolean = false,
    /** La alarma se pone delante de cualquier otra app. Además hace falta el permiso de mostrarse sobre otras. */
    val openAppOnAlarm: Boolean = true,
    /** La curva punteada de la próxima media hora. No se apaga mientras esté [personalForecast]: ver [learning]. */
    val forecast: Boolean = true,
    /** La curva punteada sale de lo que se aprende del historial de la persona y llega más lejos. */
    val personalForecast: Boolean = false,
    /** Cuándo se cambió, para ponerse de acuerdo con el servidor; 0 si nadie lo ha tocado. */
    val personalForecastMs: Long = 0,
    val range: TargetRange = TargetRange.Standard,
    /** Solo se usa si el motor no arrancó; si no, manda la unidad del motor. */
    val mmol: Boolean = false,
    /** Vigilar con la app cerrada, con la lectura siempre en las notificaciones. */
    val monitor: Boolean = true,
    val mirror: Boolean = true,
    val server: ServerConfig? = null,
    /** Clave maestra de administrador del servidor remoto (para gestionar nodos Mesh); se guarda una sola vez. */
    val embeddedServer: Boolean = false,
    /** Clave del servidor embebido. Se crea sola: sin ella, cualquiera en el Wi-Fi leería la glucosa. */
    val embeddedSecret: String = "",
    /** Redes Wi-Fi seguras donde el servidor embebido puede encenderse. Vacío = cualquier Wi-Fi. */
    val trustedWifiSsids: List<String> = emptyList(),
    /** De dónde son los alimentos (ISO 3166); null para usar el país del teléfono. */
    val foodCountry: String? = null,
    /** Último rango elegido en la gráfica principal (1, 3, 6, 12, 24 o 72 h). */
    val chartHours: Int = 6,
    /** Con varios sensores puestos, el que da la cifra; null para seguir con el primero que se puso. */
    val mainSensor: String? = null,
    /** Ya pasó por la bienvenida, donde se elige entre emparejar un sensor y conectar un servidor. */
    val welcomed: Boolean = false,
    /** Subir las lecturas a la cuenta de Dexcom Clarity, y también lo registrado a mano. */
    val clarity: Boolean = false,
    val clarityDiary: Boolean = false,
    /** Desde cuándo se suben. Se fija la primera vez que se enciende y ya no se mueve. */
    val claritySinceMs: Long = 0,
    /** El motor nuevo trabaja a la vez que el de Juggluco y se comparan. Ver [EngineTrial]. */
    val engineTrial: Boolean = BuildConfig.DEBUG,
) {
    /** Enciende o apaga la predicción con el historial. Al encenderla, se enciende también la de la gráfica. */
    fun learning(on: Boolean) = copy(personalForecast = on, forecast = forecast || on)
}

/** Único lugar donde viven los ajustes de Nivela. Los lee también el servicio, aunque no haya pantalla. */
class SettingsStore(context: Context) {
    private val prefs: SharedPreferences = context.getSharedPreferences("nivela", Context.MODE_PRIVATE)
    private val state = MutableStateFlow(read())
    val settings: StateFlow<Settings> = state.asStateFlow()

    init {
        // Las versiones anteriores guardaban aquí el secreto maestro del servidor; ahora basta el token del teléfono
        if (prefs.contains("server.adminSecret")) prefs.edit { remove("server.adminSecret") }
    }

    @Synchronized
    fun update(change: (Settings) -> Settings) {
        val now = state.value
        var next = change(now)
        if (next == now) return
        if (next.personalForecast != now.personalForecast && next.personalForecastMs == now.personalForecastMs) {
            // Siempre después del último cambio, aunque el reloj de este teléfono vaya atrasado
            next = next.copy(personalForecastMs = maxOf(System.currentTimeMillis(), now.personalForecastMs + 1))
        }
        write(next)
        state.value = next
    }

    /** Acepta lo que dice el servidor, salvo que aquí se haya tocado mientras respondía. */
    fun adopt(theirs: SharedForecast, instead: SharedForecast) = update {
        if (it.personalForecastMs != instead.changedMs) it else it.learning(theirs.personal).copy(personalForecastMs = theirs.changedMs)
    }

    private fun read(): Settings {
        val default = Settings()
        return Settings(
            // "dark" es la clave de la primera versión, que solo distinguía claro y oscuro
            theme = enum("theme", if (!prefs.contains("dark")) default.theme else if (prefs.getBoolean("dark", false)) ThemeChoice.Midnight else ThemeChoice.Electric),
            alarms = AlarmSwitches(
                urgent = prefs.getBoolean("alarm.urgent", true),
                low = prefs.getBoolean("alarm.low", true),
                high = prefs.getBoolean("alarm.high", true),
                elevated = prefs.getBoolean("alarm.elevated", default.alarms.elevated),
                lost = prefs.getBoolean("alarm.lost", true),
                rate = prefs.getBoolean("alarm.rate", default.alarms.rate),
                forecast = prefs.getBoolean("alarm.forecast", default.alarms.forecast),
                sensorEnd = prefs.getBoolean("alarm.sensorEnd", default.alarms.sensorEnd),
                limits = default.alarms.limits.let { limits ->
                    val saved = { kind: AlarmKind -> prefs.getInt("alarm.limit.$kind", limits[kind]) }
                    AlarmLimits(
                        saved(AlarmKind.Urgent), saved(AlarmKind.Low), saved(AlarmKind.Elevated), saved(AlarmKind.High),
                        prefs.getInt("alarm.every", limits.elevatedEvery).takeIf { it in AlarmLimits.EVERY } ?: limits.elevatedEvery,
                    )
                },
            ),
            tone = enum("tone", default.tone),
            vibrateFirst = prefs.getBoolean("alarm.vibrateFirst", default.vibrateFirst),
            speak = prefs.getBoolean("alarm.speak", default.speak),
            openAppOnAlarm = prefs.getBoolean("alarm.openApp", default.openAppOnAlarm),
            forecast = prefs.getBoolean("forecast", default.forecast) || prefs.getBoolean("forecast.personal", default.personalForecast),
            personalForecast = prefs.getBoolean("forecast.personal", default.personalForecast),
            personalForecastMs = prefs.getLong("forecast.personalAt", default.personalForecastMs),
            range = TargetRange(
                prefs.getInt("range.low", default.range.low).coerceIn(TargetRange.LOW_LIMITS),
                prefs.getInt("range.high", default.range.high).coerceIn(TargetRange.HIGH_LIMITS),
            ),
            mmol = prefs.getBoolean("mmol", default.mmol),
            monitor = prefs.getBoolean("monitor", default.monitor),
            mirror = prefs.getBoolean("mirror", default.mirror),
            server = prefs.getString("server.url", null)?.let { ServerConfig(it, prefs.getString("server.secret", "").orEmpty()) },
            embeddedServer = prefs.getBoolean("embedded", default.embeddedServer),
            embeddedSecret = prefs.getString("embedded.secret", null) ?: newSecret().also { prefs.edit { putString("embedded.secret", it) } },
            trustedWifiSsids = prefs.getString("embedded.trustedWifi", "").orEmpty()
                .split('\n')
                .map { it.trim() }
                .filter { it.isNotEmpty() }
                .distinct(),
            foodCountry = prefs.getString("food.country", null),
            chartHours = prefs.getInt("chart.hours", default.chartHours).takeIf { it in CHART_HOURS } ?: default.chartHours,
            mainSensor = prefs.getString("sensor.main", null),
            welcomed = prefs.getBoolean("welcomed", default.welcomed),
            clarity = prefs.getBoolean("clarity", default.clarity),
            clarityDiary = prefs.getBoolean("clarity.diary", default.clarityDiary),
            claritySinceMs = prefs.getLong("clarity.since", default.claritySinceMs),
            engineTrial = prefs.getBoolean("engine.trial", default.engineTrial),
        )
    }

    private fun write(s: Settings) = prefs.edit {
        remove("dark")
        putString("theme", s.theme.name)
        putBoolean("alarm.urgent", s.alarms.urgent)
        putBoolean("alarm.low", s.alarms.low)
        putBoolean("alarm.high", s.alarms.high)
        putBoolean("alarm.elevated", s.alarms.elevated)
        for (kind in AlarmLimits.KINDS) putInt("alarm.limit.$kind", s.alarms.limits[kind])
        putInt("alarm.every", s.alarms.limits.elevatedEvery)
        putBoolean("alarm.lost", s.alarms.lost)
        putBoolean("alarm.rate", s.alarms.rate)
        putBoolean("alarm.forecast", s.alarms.forecast)
        putBoolean("alarm.sensorEnd", s.alarms.sensorEnd)
        putString("tone", s.tone.name)
        putBoolean("alarm.vibrateFirst", s.vibrateFirst)
        putBoolean("alarm.speak", s.speak)
        putBoolean("alarm.openApp", s.openAppOnAlarm)
        putBoolean("forecast", s.forecast)
        putBoolean("forecast.personal", s.personalForecast)
        putLong("forecast.personalAt", s.personalForecastMs)
        putInt("range.low", s.range.low)
        putInt("range.high", s.range.high)
        putBoolean("mmol", s.mmol)
        putBoolean("monitor", s.monitor)
        putBoolean("mirror", s.mirror)
        putBoolean("embedded", s.embeddedServer)
        putString(
            "embedded.trustedWifi",
            s.trustedWifiSsids.map { it.trim() }.filter { it.isNotEmpty() }.distinct().joinToString("\n"),
        )
        putString("food.country", s.foodCountry)
        putInt("chart.hours", s.chartHours)
        putString("sensor.main", s.mainSensor)
        putBoolean("welcomed", s.welcomed)
        putBoolean("clarity", s.clarity)
        putBoolean("clarity.diary", s.clarityDiary)
        putLong("clarity.since", s.claritySinceMs)
        putBoolean("engine.trial", s.engineTrial)
        if (s.server == null) {
            remove("server.url")
            remove("server.secret")
        } else {
            putString("server.url", s.server.url)
            putString("server.secret", s.server.secret)
        }
    }

    /** Unos 59 bits, sin caracteres que se confundan al copiarla a mano. */
    private fun newSecret(): String {
        val random = SecureRandom()
        return String(CharArray(12) { ALPHABET[random.nextInt(ALPHABET.length)] })
    }

    private companion object {
        const val ALPHABET = "abcdefghjkmnpqrstuvwxyz23456789"
        val CHART_HOURS = setOf(1, 3, 6, 12, 24, 72)
    }

    private inline fun <reified T : Enum<T>> enum(key: String, default: T): T =
        prefs.getString(key, null)?.let { name -> enumValues<T>().firstOrNull { it.name == name } } ?: default
}

/**
 * Convierte lo que se escribió en una dirección válida, o null. Sin protocolo se usa http para equipos de
 * casa y https para lo demás: la clave no debe cruzar internet sin cifrar por un descuido.
 */
fun normalizeServerUrl(input: String): String? {
    val text = input.trim().trimEnd('/')
    // Los dos puntos al final son un protocolo o un puerto a medio escribir
    if (text.isEmpty() || text.endsWith(':') || text.any(Char::isWhitespace)) return null
    val scheme = Regex("^([a-zA-Z][a-zA-Z0-9+.-]*)://").find(text)?.groupValues?.get(1)?.lowercase()
    if (scheme != null && scheme != "http" && scheme != "https") return null
    val rest = text.substringAfter("://")
    val uri = runCatching { URI("${scheme ?: "https"}://$rest") }.getOrNull() ?: return null
    val host = uri.host ?: return null
    if (uri.userInfo != null || uri.query != null || uri.fragment != null) return null
    return "${scheme ?: if (isHomeHost(host)) "http" else "https"}://$rest"
}

/** Direcciones privadas (RFC 1918), del propio equipo y nombres que solo existen en la red de casa. */
fun isHomeHost(host: String): Boolean {
    val name = host.lowercase()
    if (name == "localhost" || name.endsWith(".local") || name.endsWith(".lan") || name.endsWith(".home.arpa")) return true
    if (name.startsWith("[")) return name.startsWith("[fe80") || name.startsWith("[fc") || name.startsWith("[fd") || name == "[::1]"
    val parts = name.split('.').map { it.toIntOrNull() ?: return '.' !in name }
    if (parts.size != 4) return '.' !in name
    return parts[0] == 10 || parts[0] == 127 || (parts[0] == 192 && parts[1] == 168) || (parts[0] == 172 && parts[1] in 16..31) ||
        (parts[0] == 169 && parts[1] == 254) || (parts[0] == 100 && parts[1] in 64..127)
}
