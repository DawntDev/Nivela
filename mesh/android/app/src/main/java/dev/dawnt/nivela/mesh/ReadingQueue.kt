package dev.dawnt.nivela.mesh

import org.json.JSONObject
import java.io.File
import java.io.IOException

/** Lecturas por entregar. Se guardan en disco para no perderlas si no hay red o el teléfono se reinicia. */
class ReadingQueue(private val file: File) {
    private companion object {
        const val MAX_READINGS = 5_000
        const val BATCH = 100

        /** Rechazos a partir de los cuales una lectura se descarta, si el servidor sí acepta otras. */
        const val MAX_REJECTIONS = 3
    }

    private val pending = LinkedHashMap<String, Reading>()

    /** Veces que el servidor rechazó cada lectura enviada sola. */
    private val rejections = HashMap<String, Int>()

    init {
        val lines = runCatching { file.readLines() }.getOrDefault(emptyList())
        for (line in lines) runCatching { read(line) }.getOrNull()?.let { pending[it.key()] = it }
    }

    val size: Int @Synchronized get() = pending.size

    @Synchronized
    fun add(readings: List<Reading>) {
        if (readings.isEmpty()) return
        for (r in readings) pending[r.key()] = r
        if (pending.size > MAX_READINGS) {
            pending.keys.take(pending.size - MAX_READINGS).forEach(pending::remove)
            save()
        } else {
            quietly { file.appendText(readings.joinToString("") { "${write(it)}\n" }) }
        }
    }

    /**
     * Entrega un lote con [post], que devuelve el código HTTP o -1 si no hubo conexión. Si el servidor rechaza el lote,
     * lo parte por la mitad hasta aislar la lectura que falla, para que una sola no retenga a las demás.
     */
    fun deliver(post: (List<Reading>) -> Int) {
        val batches = ArrayDeque<List<Reading>>()
        batches += synchronized(this) { pending.values.sortedBy { rejections[it.key()] ?: 0 }.take(BATCH) }
        var accepted = false
        val rejected = ArrayList<Reading>()
        while (batches.isNotEmpty()) {
            val batch = batches.removeLast()
            if (batch.isEmpty()) continue
            when (post(batch)) {
                in 200..299 -> {
                    accepted = true
                    remove(batch)
                }
                400, 413, 422, 500 -> if (batch.size > 1) {
                    batches += batch.drop(batch.size / 2)
                    batches += batch.take(batch.size / 2)
                } else {
                    rejected += batch
                    synchronized(this) { rejections.merge(batch[0].key(), 1, Int::plus) }
                    // Si no acepta ninguna, el problema es del servidor: no se insiste ni se descarta nada
                    if (!accepted && rejected.size >= 3) return
                }
                else -> break
            }
        }
        if (accepted) remove(rejected.filter { (rejections[it.key()] ?: 0) >= MAX_REJECTIONS })
    }

    @Synchronized
    private fun remove(readings: List<Reading>) {
        if (readings.isEmpty()) return
        for (r in readings) {
            pending.remove(r.key())
            rejections.remove(r.key())
        }
        save()
    }

    private fun save() = quietly {
        val next = File(file.path + ".new")
        next.writeText(pending.values.joinToString("") { "${write(it)}\n" })
        if (!next.renameTo(file)) throw IOException("rename failed")
    }

    /** Sin espacio en disco la cola sigue en memoria. */
    private fun quietly(block: () -> Unit) {
        try {
            block()
        } catch (_: IOException) {
        }
    }

    private fun Reading.key() = "$sensorId#$minute@${timeMs / 600_000}"

    private fun write(r: Reading) = JSONObject()
        .put("sensorId", r.sensorId).put("minute", r.minute).put("mgdl", r.mgdl)
        .put("timeMs", r.timeMs).put("direction", r.direction).put("rssi", r.rssi)

    private fun read(line: String) = JSONObject(line).run {
        Reading(getString("sensorId"), getInt("minute"), getInt("mgdl"), getLong("timeMs"), getString("direction"), getInt("rssi"))
    }
}
