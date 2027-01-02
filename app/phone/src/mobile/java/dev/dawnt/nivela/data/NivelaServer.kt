// SPDX-License-Identifier: GPL-3.0-or-later
package dev.dawnt.nivela.data

import android.util.JsonReader
import android.util.JsonToken
import android.util.MalformedJsonException
import dev.dawnt.nivela.domain.DiaryEvent
import dev.dawnt.nivela.domain.EventKind
import dev.dawnt.nivela.domain.GlucoseReading
import dev.dawnt.nivela.domain.arrowRates
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URL

/** Lo que Nivela usa de GET /api/nivela/overview. */
class Overview(
    /** De la más antigua a la más reciente. */
    val readings: List<GlucoseReading>,
    val events: List<DiaryEvent>,
    val mgdlPerMinute: Float?,
    val sensor: String?,
    /** Las mismas lecturas, separadas por sensor: en una casa puede haber varias personas con uno. */
    val sensors: List<SensorReadings> = emptyList(),
)

/** Nunca vacío. [fromNode]: la última la leyó un nodo, no el teléfono que hace de servidor. */
class SensorReadings(val sensor: String, val readings: List<GlucoseReading>, val mgdlPerMinute: Float?, val fromNode: Boolean)

/** Días anteriores guardados en el servidor. */
class Past(val readings: List<GlucoseReading>, val events: List<DiaryEvent>)

enum class Signal { Excellent, Good, Weak, None }

/** Cómo va la última actualización pedida a un nodo. */
enum class NodeUpdate { Waiting, Running, Done, UpToDate, Failed }

data class MeshNode(
    val id: String,
    val name: String,
    val platform: String,
    val online: Boolean,
    val ageSeconds: Long,
    val rssi: Int?,
    /** Tiene la conexión con el sensor; lo decide el servidor. */
    val leader: Boolean,
    val version: String? = null,
    /** Sabe actualizarse solo cuando se lo piden. */
    val canUpdate: Boolean = false,
    val update: NodeUpdate? = null,
    /** Hace cuánto oyó un sensor por última vez; `null` si nunca o si el servidor no lo dice. */
    val sensorAgeSeconds: Long? = null,
    /** Hace cuánto oyó cualquier aparato Bluetooth; `null` si el nodo no lo dice. */
    val bluetoothAgeSeconds: Long? = null,
    /** Sin oír el sensor: no aporta lecturas. Un nodo recién encendido todavía no cuenta. */
    val deaf: Boolean = false,
    /** Oyó el sensor hace poco: está mandando datos. */
    val heard: Boolean = false,
) {
    /** Con aparatos Bluetooth alrededor, no oír ninguno es que la escucha se paró. */
    val bluetoothStopped: Boolean get() = (bluetoothAgeSeconds ?: 0) > BLUETOOTH_SECONDS

    val signal: Signal
        get() = when {
            !online || rssi == null -> Signal.None
            rssi >= -60 -> Signal.Excellent
            rssi >= -75 -> Signal.Good
            else -> Signal.Weak
        }
}

data class PairedDevice(
    val deviceId: String,
    val label: String,
    val role: String,
    val room: String,
    val createdAt: String,
    val lastUsedAt: String?,
    val active: Boolean,
)

data class MeshPairCode(
    val code: String,
    val role: String,
    val label: String,
    val room: String,
    val serverUrl: String,
    val qrUri: String,
    val expiresAt: String,
)

/** Por qué no se pudo hablar con el servidor, en términos que la pantalla puede explicar. */
enum class ServerProblem { Unreachable, Unauthorized, NotNivela, Failed, BadCode }

class ServerException(val problem: ServerProblem, cause: Throwable? = null) : IOException(problem.name, cause)

/** Cliente del servidor de casa. Contrato en back/MESH_API.md y back/src/api/nivela.rs. */
interface NivelaServer {
    suspend fun overview(server: ServerConfig, hours: Int): Overview
    suspend fun topology(server: ServerConfig): List<MeshNode>

    /** Lecturas y registros de los últimos [days] días; [overview] solo llega a 14. */
    suspend fun history(server: ServerConfig, days: Int): Past

    /** Lecturas desde [fromMs] hasta antes de [toMs]. Un mes cabe en una sola petición. */
    suspend fun readings(server: ServerConfig, fromMs: Long, toMs: Long): List<GlucoseReading>

    /** Registros desde [fromMs] hasta antes de [toMs]. */
    suspend fun events(server: ServerConfig, fromMs: Long, toMs: Long): List<DiaryEvent>

    /** Cambia un código de un solo uso por la clave propia de este teléfono. */
    suspend fun redeem(pair: PairCode, label: String): String

    /** Sube lecturas locales del sensor al servidor central (deduplicadas por el backend). */
    suspend fun pushEntries(
        server: ServerConfig,
        readings: List<GlucoseReading>,
        sensor: String?,
        latestMgdlPerMinute: Float? = null,
        contextReadings: List<GlucoseReading> = readings,
    ) = Unit

    /** Sube un evento del diario (comida, insulina, ejercicio, nota o capilar). */
    suspend fun pushEvent(server: ServerConfig, event: DiaryEvent) = Unit

    /** Borra un evento previamente subido (p. ej. al pulsar «Deshacer»). */
    suspend fun deleteEvent(server: ServerConfig, id: String) = Unit

    /** Lo que se cambió en el servidor desde [sinceMs], su hora. Con null, solo la hora desde la que preguntar. */
    suspend fun diaryChanges(server: ServerConfig, sinceMs: Long?): DiaryChanges = throw ServerException(ServerProblem.NotNivela)

    /** Manda el ajuste de este teléfono y devuelve el que queda, que puede ser un cambio posterior hecho en otro equipo. */
    suspend fun shareForecast(server: ServerConfig, mine: SharedForecast): SharedForecast = mine

    /** Sustituye en el servidor las calibraciones de estos sensores. */
    suspend fun pushCalibrations(server: ServerConfig, sensors: List<SensorCalibration>) = Unit

    /** Lista los dispositivos vinculados (requiere clave de administrador). */
    suspend fun listDevices(adminServer: ServerConfig): List<PairedDevice> = emptyList()

    /** Crea un código de un solo uso para vincular un Nodo Mesh (requiere clave de administrador). */
    suspend fun createMeshPairCode(
        adminServer: ServerConfig,
        label: String,
        room: String,
        advertisedServerUrl: String? = null,
    ): MeshPairCode = throw ServerException(ServerProblem.Failed)

    /** Revoca el token de un dispositivo vinculado (requiere clave de administrador). */
    suspend fun revokeDevice(adminServer: ServerConfig, deviceId: String) = Unit

    /** Quita un nodo Mesh del servidor (requiere clave de administrador). */
    suspend fun deleteMeshNode(adminServer: ServerConfig, nodeId: String) = Unit

    /** Pide a un nodo Mesh que se actualice a la última versión publicada. */
    suspend fun updateMeshNode(adminServer: ServerConfig, nodeId: String) = Unit

    /** Guarda un respaldo de esta app en el servidor, que conserva los últimos. */
    suspend fun uploadBackup(server: ServerConfig, file: File) = Unit
}

class HttpNivelaServer : NivelaServer {
    override suspend fun overview(server: ServerConfig, hours: Int) = get(server, "overview?hours=$hours", ::parseOverview)
    override suspend fun topology(server: ServerConfig) = get(server, "mesh/topology", ::parseTopology)

    override suspend fun history(server: ServerConfig, days: Int): Past {
        // El servidor de otro teléfono solo entiende hours, y guarda hasta 14 días
        val readings = request(server, "entries?days=$days&hours=${minOf(days, 14) * 24}&limit=$MAX_ENTRIES", read = ::readEntries)
        val events = try {
            get(server, "treatments?hours=${days * 24}&count=1000") { body -> JSONArray(body).objects().flatMap(::parseEvents) }
        } catch (_: ServerException) {
            // Sin registros, las lecturas siguen sirviendo
            emptyList()
        }
        return Past(readings, events)
    }

    override suspend fun readings(server: ServerConfig, fromMs: Long, toMs: Long): List<GlucoseReading> =
        // El servidor de otro teléfono solo entiende hours, y guarda hasta 14 días
        request(server, "entries?from=$fromMs&to=${toMs - 1}&hours=${hoursSince(fromMs, 14 * 24)}&limit=$MAX_ENTRIES", read = ::readEntries)
            .filter { it.timeMs in fromMs until toMs }

    override suspend fun events(server: ServerConfig, fromMs: Long, toMs: Long): List<DiaryEvent> =
        // Un servidor sin actualizar tampoco entiende las fechas: da los últimos 30 días
        get(server, "treatments?from=$fromMs&to=${toMs - 1}&hours=${hoursSince(fromMs, 720)}&count=10000") { body ->
            JSONArray(body).objects().flatMap(::parseEvents)
        }.filter { it.timeMs in fromMs until toMs }

    private fun hoursSince(fromMs: Long, most: Long) = ((System.currentTimeMillis() - fromMs) / 3_600_000 + 1).coerceIn(1, most)

    override suspend fun redeem(pair: PairCode, label: String): String {
        val body = JSONObject().put("code", pair.code).put("label", label).put("room", "").toString()
        return try {
            request(ServerConfig(pair.server, ""), "devices/redeem", body) { parseToken(it.readLimited()) }
        } catch (e: ServerException) {
            // Aquí un 401 habla del código, no de la clave
            throw if (e.problem == ServerProblem.Unauthorized) ServerException(ServerProblem.BadCode, e) else e
        }
    }

    override suspend fun pushEntries(
        server: ServerConfig,
        readings: List<GlucoseReading>,
        sensor: String?,
        latestMgdlPerMinute: Float?,
        contextReadings: List<GlucoseReading>,
    ) {
        if (readings.isEmpty()) return
        val array = buildPushEntriesPayload(readings, sensor, latestMgdlPerMinute, contextReadings)
        request(server, "entries", array.toString()) { it.readLimited() }
    }

    override suspend fun pushEvent(server: ServerConfig, event: DiaryEvent) {
        val obj = JSONObject()
            .put("_id", event.id)
            .put("eventType", eventTypeOf(event.kind))
            .put("timestamp", event.timeMs)
            .put("enteredBy", "Nivela Android")
            .put("source", "android")
        when (event.kind) {
            EventKind.Carbs -> event.amount?.let { obj.put("carbs", it) }
            EventKind.Insulin -> event.amount?.let { obj.put("insulin", it) }
            EventKind.Exercise -> event.amount?.let { obj.put("duration", Math.round(it).toInt()) }
            EventKind.Fingerstick -> event.amount?.let { obj.put("glucose", it) }
            EventKind.Note -> Unit
        }
        event.name?.takeIf { it.isNotBlank() }?.let { obj.put("notes", it) }
        request(server, "treatments", obj.toString()) { it.readLimited() }
    }

    override suspend fun deleteEvent(server: ServerConfig, id: String) {
        request(server, "treatments/${java.net.URLEncoder.encode(id, "UTF-8")}", method = "DELETE") { it.readLimited() }
    }

    override suspend fun diaryChanges(server: ServerConfig, sinceMs: Long?): DiaryChanges =
        get(server, "treatments/changes" + if (sinceMs == null) "" else "?since=$sinceMs") { body ->
            val json = JSONObject(body)
            DiaryChanges(
                json.getLong("now"), json.getJSONArray("changed").objects().flatMap(::parseEvents),
                json.getJSONArray("deleted").let { ids -> List(ids.length(), ids::getString) },
            )
        }

    override suspend fun shareForecast(server: ServerConfig, mine: SharedForecast): SharedForecast {
        val body = JSONObject().put("personalForecast", mine.personal).put("changedMs", mine.changedMs).toString()
        return request(server, "settings", body, method = "PUT") {
            JSONObject(it.readLimited()).run { SharedForecast(getBoolean("personalForecast"), getLong("changedMs")) }
        }
    }

    override suspend fun pushCalibrations(server: ServerConfig, sensors: List<SensorCalibration>) {
        val body = JSONArray(
            sensors.map { s ->
                val points = s.points.map { JSONObject().put("timeMs", it.timeMs).put("a", it.a).put("b", it.b) }
                JSONObject().put("sensorId", s.sensor).put("past", s.past).put("points", JSONArray(points))
            },
        )
        request(server, "calibrations", body.toString(), method = "PUT") { it.readLimited() }
    }

    override suspend fun listDevices(adminServer: ServerConfig): List<PairedDevice> =
        get(adminServer, "devices") { body ->
            JSONArray(body).objects().map {
                PairedDevice(
                    deviceId = it.getString("deviceId"),
                    label = it.optString("label").trim(),
                    role = it.optString("role").trim(),
                    room = it.optString("room").trim(),
                    createdAt = it.optString("createdAt").trim(),
                    lastUsedAt = it.text("lastUsedAt"),
                    active = it.optBoolean("active", true),
                )
            }
        }

    override suspend fun createMeshPairCode(
        adminServer: ServerConfig,
        label: String,
        room: String,
        advertisedServerUrl: String?,
    ): MeshPairCode {
        val obj = JSONObject()
            .put("role", "mesh-node")
            .put("label", label.trim())
            .put("room", room.trim())
            .put("ttlMinutes", 5)
        advertisedServerUrl?.takeIf { it.isNotBlank() }?.let { obj.put("serverUrl", it) }
        return request(adminServer, "devices/pair-code", obj.toString()) { stream ->
            val j = JSONObject(stream.readLimited())
            MeshPairCode(
                code = j.getString("code"),
                role = j.optString("role", "mesh-node"),
                label = j.optString("label"),
                room = j.optString("room"),
                serverUrl = j.optString("serverUrl", advertisedServerUrl ?: adminServer.url),
                qrUri = j.optString("qrUri"),
                expiresAt = j.optString("expiresAt"),
            )
        }
    }

    override suspend fun revokeDevice(adminServer: ServerConfig, deviceId: String) {
        request(adminServer, "devices/${java.net.URLEncoder.encode(deviceId, "UTF-8")}", method = "DELETE") { it.readLimited() }
    }

    override suspend fun deleteMeshNode(adminServer: ServerConfig, nodeId: String) {
        request(adminServer, "mesh/nodes/${java.net.URLEncoder.encode(nodeId, "UTF-8")}", method = "DELETE") { it.readLimited() }
    }

    override suspend fun updateMeshNode(adminServer: ServerConfig, nodeId: String) {
        request(adminServer, "mesh/nodes/${java.net.URLEncoder.encode(nodeId, "UTF-8")}/tasks", """{"type":"update"}""") { it.readLimited() }
    }

    override suspend fun uploadBackup(server: ServerConfig, file: File) {
        runInterruptible(Dispatchers.IO) { fetch(server, "backups", null, null, file) { it.readLimited() } }
    }

    private suspend fun <T> get(server: ServerConfig, path: String, parse: (String) -> T): T = request(server, path) { parse(it.readLimited()) }

    /** Con [body] es un POST; sin él, un GET (o [method] si se indica, p. ej. DELETE). */
    private suspend fun <T> request(server: ServerConfig, path: String, body: String? = null, method: String? = null, read: (InputStream) -> T): T =
        runInterruptible(Dispatchers.IO) { fetch(server, path, body, method, null, read) }

    private fun <T> fetch(server: ServerConfig, path: String, body: String?, method: String?, file: File?, read: (InputStream) -> T): T {
        val connection = try {
            URL("${server.url}/api/nivela/$path").openConnection() as HttpURLConnection
        } catch (e: IOException) {
            throw ServerException(ServerProblem.Unreachable, e)
        }
        try {
            connection.connectTimeout = 8_000
            connection.readTimeout = 15_000
            // Una redirección se llevaría la clave a otro equipo
            connection.instanceFollowRedirects = false
            connection.setRequestProperty("Accept", "application/json")
            if (server.secret.isNotEmpty()) connection.setRequestProperty("api-secret", server.secret)
            if (method != null) connection.requestMethod = method
            if (body != null) {
                connection.requestMethod = method ?: "POST"
                connection.doOutput = true
                connection.setRequestProperty("Content-Type", "application/json")
                connection.outputStream.use { it.write(body.toByteArray()) }
            }
            if (file != null) {
                connection.requestMethod = "POST"
                connection.doOutput = true
                // Sin esto se carga entero en memoria antes de mandarlo
                connection.setFixedLengthStreamingMode(file.length())
                connection.setRequestProperty("Content-Type", "application/zip")
                connection.outputStream.use { out -> file.inputStream().use { it.copyTo(out) } }
            }
            val code = connection.responseCode
            if (code == 401 || code == 403) throw ServerException(ServerProblem.Unauthorized)
            if (code == 404 || code in 300..399) throw ServerException(ServerProblem.NotNivela)
            if (code !in 200..299) throw ServerException(ServerProblem.Failed)
            if (connection.contentType?.contains("json") != true) throw ServerException(ServerProblem.NotNivela)
            return connection.inputStream.use(read)
        } catch (e: ServerException) {
            throw e
        } catch (e: IOException) {
            // Un JSON mal formado leído al vuelo también es IOException
            throw ServerException(if (e is MalformedJsonException) ServerProblem.NotNivela else ServerProblem.Unreachable, e)
        } catch (e: JSONException) {
            throw ServerException(ServerProblem.NotNivela, e)
        } catch (e: IllegalStateException) {
            throw ServerException(ServerProblem.NotNivela, e)
        } catch (e: NumberFormatException) {
            throw ServerException(ServerProblem.NotNivela, e)
        } finally {
            connection.disconnect()
        }
    }

    private fun InputStream.readLimited(): String {
        val out = ByteArrayOutputStream()
        val buffer = ByteArray(16 * 1024)
        while (true) {
            val n = read(buffer)
            if (n < 0) return out.toString("UTF-8")
            out.write(buffer, 0, n)
            if (out.size() > MAX_BYTES) throw ServerException(ServerProblem.Failed)
        }
    }

    private companion object {
        /** 14 días a una lectura por minuto son unos 6 MB. */
        const val MAX_BYTES = 24 * 1024 * 1024
        /** El tope del servidor: 30 días de dos sensores a una lectura por minuto. */
        const val MAX_ENTRIES = 100_000
    }
}

private fun JSONArray?.objects(): List<JSONObject> = if (this == null) emptyList() else List(length()) { getJSONObject(it) }
private fun JSONObject.text(key: String): String? = if (isNull(key)) null else optString(key).trim().takeIf(String::isNotEmpty)
private fun JSONObject.number(key: String): Double? = if (isNull(key)) null else optDouble(key).takeIf(Double::isFinite)

/**
 * Lecturas de GET /api/nivela/entries, leídas al vuelo: 30 días son más de 10 MB y como objetos JSON no
 * cabrían en la memoria de un teléfono modesto.
 */
internal fun readEntries(input: InputStream): List<GlucoseReading> {
    val readings = ArrayList<GlucoseReading>()
    var found = false
    val json = JsonReader(input.bufferedReader())
    json.beginObject()
    while (json.hasNext()) {
        if (json.nextName() != "entries") {
            json.skipValue()
            continue
        }
        found = true
        json.beginArray()
        while (json.hasNext()) {
            var time = 0L
            var mgdl = 0.0
            json.beginObject()
            while (json.hasNext()) {
                val name = json.nextName()
                when {
                    json.peek() != JsonToken.NUMBER -> json.skipValue()
                    name == "date" -> time = json.nextLong()
                    name == "sgv" -> mgdl = json.nextDouble()
                    else -> json.skipValue()
                }
            }
            json.endObject()
            if (time > 0 && mgdl > 0) readings += GlucoseReading(time, mgdl)
        }
        json.endArray()
    }
    json.endObject()
    if (!found) throw JSONException("no entries")
    return readings.sortedBy { it.timeMs }.distinctBy { it.timeMs }
}

/** La clave que devuelve POST /api/nivela/devices/redeem. */
internal fun parseToken(body: String): String =
    JSONObject(body).text("deviceToken") ?: throw JSONException("no deviceToken")

internal fun parseOverview(body: String): Overview {
    val json = JSONObject(body)
    // Sin esto, cualquier JSON con otra forma pasaría por un servidor sin lecturas
    val entries = json.getJSONArray("entries").objects()
    val readings = entries
        .map { GlucoseReading(it.getLong("date"), it.getDouble("sgv")) }
        .filter { it.mgdl > 0 && it.timeMs > 0 }
        .sortedBy { it.timeMs }
        .distinctBy { it.timeMs }
    val latest = if (json.isNull("latest")) null else json.getJSONObject("latest")
    return Overview(
        readings = readings,
        events = json.optJSONArray("treatments").objects().flatMap(::parseEvents),
        mgdlPerMinute = latest?.text("direction")?.let(::rateOf),
        sensor = latest?.text("sensorId") ?: latest?.text("device"),
        sensors = entries.filter { it.optString("sensorId").isNotBlank() && it.getDouble("sgv") > 0 && it.getLong("date") > 0 }
            .groupBy { it.getString("sensorId") }
            .map { (sensor, own) ->
                val sorted = own.sortedBy { it.getLong("date") }.distinctBy { it.getLong("date") }
                val last = sorted.last()
                SensorReadings(
                    sensor, sorted.map { GlucoseReading(it.getLong("date"), it.getDouble("sgv")) },
                    last.text("direction")?.let(::rateOf), fromNode = last.text("nodeId") !in listOf(null, "phone", "direct"),
                )
            },
    )
}

/** El punto medio de cada tramo de direction_from_rate en back/src/model.rs. */
private fun rateOf(direction: String): Float? = when (direction) {
    "DoubleUp" -> 3.5f
    "SingleUp" -> 2.5f
    "FortyFiveUp" -> 1.5f
    "Flat" -> 0f
    "FortyFiveDown" -> -1.5f
    "SingleDown" -> -2.5f
    "DoubleDown" -> -3.5f
    else -> null
}

internal fun directionOf(mgdlPerMin: Double): String = when {
    mgdlPerMin >= 3.0 -> "DoubleUp"
    mgdlPerMin >= 2.0 -> "SingleUp"
    mgdlPerMin >= 1.0 -> "FortyFiveUp"
    mgdlPerMin <= -3.0 -> "DoubleDown"
    mgdlPerMin <= -2.0 -> "SingleDown"
    mgdlPerMin <= -1.0 -> "FortyFiveDown"
    else -> "Flat"
}

/**
 * Calcula flecha y delta coherentes con lo que muestra el teléfono:
 * - La flecha resume la última media hora ([arrowRate], de `arrowRates`).
 * - Mientras no haya lecturas bastantes, la de la última usa el ritmo del motor ([latestMgdlPerMinute]).
 * - Para el delta, y la flecha de las demás, usa la lectura más cercana a 5 min antes (ventana 3–10 min),
 *   igual que `recentDelta`, evitando falsos `DoubleUp`/`DoubleDown` por saltos de 1 minuto.
 * - Si no hay contexto suficiente en el lote, devuelve `"NONE"` para que el servidor lo calcule con su historial.
 */
internal fun readingTrendAndDelta(
    reading: GlucoseReading,
    contextReadings: List<GlucoseReading>,
    latestTimeMs: Long?,
    latestMgdlPerMinute: Float?,
    fallbackDirection: String = "NONE",
    arrowRate: Double? = null,
): Pair<String, Double> {
    val target5m = reading.timeMs - 5 * 60_000L
    var best5m: GlucoseReading? = null
    var best5mDist = Long.MAX_VALUE
    var immediatePrev: GlucoseReading? = null
    // Recorre hacia atrás desde el punto correspondiente; contextReadings viene ordenado por timeMs
    for (i in contextReadings.lastIndex downTo 0) {
        val candidate = contextReadings[i]
        if (candidate.timeMs >= reading.timeMs) continue
        val ageMs = reading.timeMs - candidate.timeMs
        if (ageMs > 10 * 60_000L) break
        if (immediatePrev == null && ageMs >= 30_000L) {
            immediatePrev = candidate
        }
        if (ageMs >= 3 * 60_000L) {
            val dist = kotlin.math.abs(candidate.timeMs - target5m)
            if (dist < best5mDist) {
                best5mDist = dist
                best5m = candidate
            }
        }
    }
    val deltaRef = best5m ?: immediatePrev
    val delta = if (deltaRef != null) Math.round((reading.mgdl - deltaRef.mgdl) * 10.0) / 10.0 else 0.0
    val direction = when {
        arrowRate != null -> directionOf(arrowRate)
        latestTimeMs != null && reading.timeMs == latestTimeMs && latestMgdlPerMinute != null && latestMgdlPerMinute.isFinite() ->
            directionOf(latestMgdlPerMinute.toDouble())
        best5m != null -> {
            val dtMin = (reading.timeMs - best5m.timeMs) / 60_000.0
            if (dtMin > 0.0) directionOf((reading.mgdl - best5m.mgdl) / dtMin) else fallbackDirection
        }
        else -> fallbackDirection
    }
    return direction to delta
}

/**
 * Devuelve las lecturas dentro de la ventana ([cutoffMs]) que aún no se han subido en esta sesión,
 * preservando el orden cronológico para que los huecos recuperados por backfill del sensor nunca se omitan.
 */
internal fun pendingReadingsToUpload(
    readings: List<GlucoseReading>,
    uploadedTimes: Set<Long>,
    cutoffMs: Long,
): List<GlucoseReading> =
    readings.filter { it.timeMs >= cutoffMs && it.timeMs !in uploadedTimes }

internal fun buildPushEntriesPayload(
    readings: List<GlucoseReading>,
    sensor: String?,
    latestMgdlPerMinute: Float?,
    contextReadings: List<GlucoseReading>,
): JSONArray {
    val sensorId = sensor?.takeIf { it.isNotBlank() } ?: "phone-local"
    val latestTimeMs = contextReadings.lastOrNull()?.timeMs ?: readings.lastOrNull()?.timeMs
    val rates = contextReadings.map { it.timeMs }.zip(arrowRates(contextReadings)).toMap()
    val array = JSONArray()
    for (r in readings) {
        val (direction, delta) = readingTrendAndDelta(r, contextReadings, latestTimeMs, latestMgdlPerMinute, fallbackDirection = "NONE", rates[r.timeMs])
        array.put(
            JSONObject()
                .put("_id", "${sensorId}_${r.timeMs}")
                .put("type", "sgv")
                .put("sgv", Math.round(r.mgdl).toInt())
                .put("date", r.timeMs)
                .put("direction", direction)
                .put("delta", delta)
                .put("device", "Nivela Android")
                .put("sensorId", sensorId)
                .put("sensorType", "cgm")
                .put("source", "upload"),
        )
    }
    return array
}

internal fun eventTypeOf(kind: EventKind): String = when (kind) {
    EventKind.Carbs -> "Meal Bolus"
    EventKind.Insulin -> "Correction Bolus"
    EventKind.Exercise -> "Exercise"
    EventKind.Fingerstick -> "BG Check"
    EventKind.Note -> "Note"
}

/** Otras apps guardan la comida y su insulina en un solo registro: aquí son dos. */
private fun parseEvents(json: JSONObject): List<DiaryEvent> {
    val time = json.optLong("timestamp").takeIf { it > 0 } ?: return emptyList()
    val carbs = json.number("carbs")?.takeIf { it > 0 }
    val insulin = json.number("insulin")?.takeIf { it > 0 }
    val minutes = json.number("duration")?.takeIf { it > 0 }
    val glucose = json.number("glucose")?.takeIf { it > 0 }
    val (kind, amount) = when {
        carbs != null -> EventKind.Carbs to carbs
        insulin != null -> EventKind.Insulin to insulin
        glucose != null -> EventKind.Fingerstick to glucose
        minutes != null || json.optString("eventType").contains("exercise", ignoreCase = true) -> EventKind.Exercise to minutes
        else -> EventKind.Note to null
    }
    val event = DiaryEvent(json.text("_id") ?: "server-$time", time, kind, amount, json.text("notes"))
    // La nota se queda en la comida: casi siempre dice qué se comió
    return if (carbs != null && insulin != null) listOf(event, DiaryEvent(event.id + WITH_INSULIN, time, EventKind.Insulin, insulin)) else listOf(event)
}

/** El sensor se anuncia cada minuto: pasados tres sin oírlo, el nodo no aporta lecturas. */
private const val HEARD_SECONDS = 180L
private const val BLUETOOTH_SECONDS = 120L

internal fun parseTopology(body: String): List<MeshNode> {
    val json = JSONObject(body)
    val leaders = json.optJSONArray("sensors").objects().mapNotNull { sensor ->
        val leaseLeader = if (sensor.isNull("activeLease")) null else sensor.getJSONObject("activeLease").text("leaderNodeId")
        leaseLeader ?: sensor.text("recommendedNodeId")
    }.toSet()
    return json.getJSONArray("nodes").objects().map {
        val id = it.getString("nodeId")
        val name = it.text("name") ?: id
        val sensorAge = it.number("sensorAgeSeconds")?.toLong()
        // Un servidor anterior no manda este dato: entonces no se afirma nada
        val silent = it.has("sensorAgeSeconds") && (sensorAge == null || sensorAge > HEARD_SECONDS)
        val bluetoothAge = it.number("bluetoothAgeSeconds")?.toLong()
        val justStarted = it.optLong("uptimeSecs") in 1..HEARD_SECONDS
        MeshNode(
            id = id,
            name = it.text("room") ?: name,
            platform = platformName(it.text("platform")) ?: name,
            online = it.optBoolean("online"),
            ageSeconds = it.optLong("ageSeconds"),
            // La señal es la de la última vez que lo oyó: si ya no lo oye, no dice nada de ahora
            rssi = it.number("lastRssi")?.toInt()?.takeUnless { silent },
            leader = id in leaders,
            version = it.text("version"),
            canUpdate = it.optString("capabilities").split(',').any { cap -> cap.trim() == "update" },
            update = it.optJSONObject("task")?.let(::nodeUpdate),
            sensorAgeSeconds = sensorAge,
            bluetoothAgeSeconds = bluetoothAge,
            // La placa se reinicia al quedarse sin Bluetooth: entonces estar recién encendida no es excusa
            deaf = silent && (!justStarted || (bluetoothAge ?: 0) > BLUETOOTH_SECONDS),
            heard = it.has("sensorAgeSeconds") && !silent,
        )
    }.sortedWith(
        compareByDescending<MeshNode> { it.online }
            .thenByDescending { it.leader }
            .thenByDescending { it.rssi ?: Int.MIN_VALUE }
            .thenBy { it.name },
    )
}

private fun nodeUpdate(task: JSONObject): NodeUpdate? = when (task.optString("status")) {
    "pending" -> NodeUpdate.Waiting
    "running" -> NodeUpdate.Running
    "done" -> if (task.optString("detail") == "up_to_date") NodeUpdate.UpToDate else NodeUpdate.Done
    "failed" -> NodeUpdate.Failed
    else -> null
}

/** La placa se reinicia entera al quedarse sin Bluetooth; los demás nodos, solo la escucha. */
internal const val ESP32 = "ESP32"

private fun platformName(platform: String?): String? = when {
    platform == null -> null
    platform.contains("esp32", true) -> ESP32
    platform.contains("rpi", true) || platform.contains("raspberry", true) -> "Raspberry Pi"
    platform.contains("android", true) -> "Android"
    platform.contains("win", true) -> "Windows"
    platform.contains("mac", true) || platform.contains("darwin", true) -> "macOS"
    platform.contains("linux", true) -> "Linux"
    else -> platform
}

/** Compara versiones numéricas tipo `0.2.2` vs `0.2.1`. Devuelve true si [candidate] es más reciente que [current]. */
internal fun isNewerVersion(candidate: String, current: String): Boolean {
    fun parts(v: String) = v.removePrefix("mesh-v").removePrefix("v").split('.').map { it.toIntOrNull() ?: 0 }
    val a = parts(candidate)
    val b = parts(current)
    val len = maxOf(a.size, b.size, 3)
    for (i in 0 until len) {
        val diff = a.getOrElse(i) { 0 } - b.getOrElse(i) { 0 }
        if (diff != 0) return diff > 0
    }
    return false
}

private object LatestMeshReleaseCache {
    @Volatile var version: String? = null
    @Volatile var fetchedAtMs: Long = 0L
}

/** Consulta la última versión publicada de la Mesh en GitHub Releases (caché en memoria de 10 min). */
suspend fun fetchLatestMeshVersion(): String? = withContext(Dispatchers.IO) {
    val now = System.currentTimeMillis()
    if (LatestMeshReleaseCache.version != null && now - LatestMeshReleaseCache.fetchedAtMs < 10 * 60_000L) {
        return@withContext LatestMeshReleaseCache.version
    }
    runCatching {
        val conn = (URL("https://api.github.com/repos/DawntDev/Nivela/releases?per_page=15").openConnection() as HttpURLConnection).apply {
            connectTimeout = 4_000
            readTimeout = 4_000
            setRequestProperty("Accept", "application/vnd.github+json")
            setRequestProperty("User-Agent", "nivela-android")
        }
        try {
            if (conn.responseCode !in 200..299) return@runCatching LatestMeshReleaseCache.version
            val body = conn.inputStream.bufferedReader().use { it.readText() }
            val arr = JSONArray(body)
            for (i in 0 until arr.length()) {
                val obj = arr.optJSONObject(i) ?: continue
                if (obj.optBoolean("draft") || obj.optBoolean("prerelease")) continue
                val tag = obj.optString("tag_name", "")
                if (tag.startsWith("mesh-v")) {
                    val v = tag.removePrefix("mesh-v")
                    LatestMeshReleaseCache.version = v
                    LatestMeshReleaseCache.fetchedAtMs = now
                    return@runCatching v
                }
            }
            LatestMeshReleaseCache.version
        } finally {
            conn.disconnect()
        }
    }.getOrNull() ?: LatestMeshReleaseCache.version
}
