package dev.dawnt.nivela.mesh

import kotlin.math.abs

/** Un minuto de glucosa leído del anuncio de un AiDEX X / LinX. */
data class AidexPoint(val minute: Int, val mgdl: Int, val direction: String)

/** Lectura lista para mandar al servidor. */
data class Reading(
    val sensorId: String,
    val minute: Int,
    val mgdl: Int,
    val timeMs: Long,
    val direction: String,
    val rssi: Int,
)

/**
 * Lee la glucosa que los AiDEX X / LinX publican en su anuncio, sin conectarse al sensor.
 * Es la misma lógica que `mesh/src/aidex_passive.rs`: si cambia una, cambia la otra.
 */
object AidexDecoder {
    const val COMPANY_ID = 0x0059
    private const val MANUFACTURER_DATA = 0xFF
    private val VALID_MGDL = 18..800

    /**
     * Busca el bloque de glucosa en el anuncio completo. No sirve `ScanRecord.getManufacturerSpecificData`: el sensor
     * manda dos bloques con el mismo código y Android solo conserva el último, que es el corto y sin glucosa.
     */
    fun fromAdvertisement(record: ByteArray): List<AidexPoint>? {
        var at = 0
        while (at < record.size) {
            val length = record.u8(at)
            if (length == 0 || at + length >= record.size) return null
            if (record.u8(at + 1) == MANUFACTURER_DATA && length >= 3 && record.u16(at + 2) == COMPANY_ID) {
                decode(record.copyOfRange(at + 4, at + 1 + length))?.let { return it }
            }
            at += length + 1
        }
        return null
    }

    /** `null` si no es un bloque de glucosa íntegro; vacío si el sensor marca el valor como no válido. */
    fun decode(payload: ByteArray): List<AidexPoint>? {
        if (payload.size < 20) return null
        val words = (0 until 16 step 4).sumOf { payload.u32(it) } and 0xFFFFFFFFL
        if (crc32(payload, 16, (words % 0x7FA777).toInt()) != payload.u32(16)) return null

        val minute = payload.u16(0)
        val now = payload.mgdl(5) ?: return emptyList()
        return buildList {
            add(AidexPoint(minute, now, direction(payload[4].toInt())))
            for ((back, at) in listOf(1 to 8, 2 to 11)) {
                if (minute >= back) payload.mgdl(at)?.let { add(AidexPoint(minute - back, it, "NONE")) }
            }
        }
    }

    /** Diagnóstico legible de un payload `0x0059` (CRC-32, minuto, estado, glucosa, validez y bit 15). */
    fun diagnosePayload(payload: ByteArray): String {
        if (payload.size < 20) return "corto(${payload.size}B)"
        val words = (0 until 16 step 4).sumOf { payload.u32(it) } and 0xFFFFFFFFL
        val calc = crc32(payload, 16, (words % 0x7FA777).toInt())
        val given = payload.u32(16)
        if (calc != given) return "CRC_FAIL(calc=%08x given=%08x)".format(calc, given)
        val minute = payload.u16(0)
        val status = payload.u8(2)
        val bits = payload.u16(5)
        val quality = payload.u8(7)
        val mgdl = bits and 0x3FF
        val bit15 = if (bits and 0x8000 != 0) 1 else 0
        val valid = mgdl in VALID_MGDL
        return "CRC_OK min=$minute st=$status mgdl=$mgdl valid=$valid bit15=$bit15 q=$quality"
    }

    /** Extrae todos los bloques `0x0059` de un anuncio BLE crudo con su hex y diagnóstico. */
    fun diagnoseAdvertisement(mac: String, name: String, rssi: Int, record: ByteArray): List<String> {
        val out = ArrayList<String>()
        var at = 0
        while (at < record.size) {
            val length = record.u8(at)
            if (length == 0 || at + length >= record.size) break
            if (record.u8(at + 1) == MANUFACTURER_DATA && length >= 3 && record.u16(at + 2) == COMPANY_ID) {
                val payload = record.copyOfRange(at + 4, at + 1 + length)
                val hex = payload.joinToString("") { "%02x".format(it.toInt() and 0xFF) }
                out += "$mac rssi=$rssi name=$name 0x0059(${payload.size}B)=$hex [${diagnosePayload(payload)}]"
            }
            at += length + 1
        }
        return out
    }

    /** [trend] viene en décimas de mg/dL por minuto. */
    private fun direction(trend: Int) = when {
        trend >= 30 -> "DoubleUp"
        trend >= 20 -> "SingleUp"
        trend >= 10 -> "FortyFiveUp"
        trend <= -30 -> "DoubleDown"
        trend <= -20 -> "SingleDown"
        trend <= -10 -> "FortyFiveDown"
        else -> "Flat"
    }

    internal fun crc32(data: ByteArray, length: Int, seed: Int): Long {
        var crc = seed
        for (i in 0 until length) {
            crc = crc xor (data.u8(i) shl 24)
            repeat(8) { crc = if (crc < 0) (crc shl 1) xor 0x04C11DB7 else crc shl 1 }
        }
        return crc.toLong() and 0xFFFFFFFFL
    }

    private fun ByteArray.u8(i: Int) = this[i].toInt() and 0xFF
    private fun ByteArray.u16(i: Int) = u8(i) or (u8(i + 1) shl 8)
    private fun ByteArray.u32(i: Int) = u16(i).toLong() or (u16(i + 2).toLong() shl 16)
    private fun ByteArray.mgdl(i: Int): Int? {
        // Las revisiones recientes de AiDEX X (3.0V) dejan el bit 15 en 0 en lecturas válidas;
        // igual que Juggluco, validamos el CRC-32 y el rango 18..800 (los errores vienen en 0 o 1023).
        val bits = u16(i)
        return (bits and 0x3FF).takeIf { it in VALID_MGDL }
    }
}

/** Pone hora a cada minuto del sensor y descarta los repetidos y los de la primera hora. */
class AidexTracker {
    private companion object {
        /** Durante la primera hora el sensor se está asentando y sus valores no son fiables. */
        const val WARMUP_MINUTES = 60
        const val CLOCK_WINDOW_MINUTES = 30

        /** Un anuncio se repite como mucho durante un minuto. Un desfase mayor es un salto de reloj de este teléfono. */
        const val CLOCK_JUMP_MS = 90_000L
        const val REMEMBERED_MINUTES = 1_440
    }

    private class Clock {
        /** Por cada minuto nuevo: minuto y desfase. Un anuncio nunca llega antes de medirse, así que el menor es el bueno. */
        val anchors = ArrayDeque<Pair<Int, Long>>()
        var highest = -1
        val sent = HashSet<Int>()

        /** Lecturas del primer minuto oído: esperan al segundo, porque con uno solo la hora puede fallar casi un minuto. */
        val held = ArrayList<AidexPoint>()

        fun start(): Long? = anchors.minOfOrNull { it.second }
    }

    private val clocks = HashMap<String, Clock>()

    fun onPoints(sensorId: String, points: List<AidexPoint>, seenAtMs: Long, rssi: Int): List<Reading> {
        val minute = points.firstOrNull()?.minute ?: return emptyList()
        var clock = clocks.getOrPut(sensorId, ::Clock)
        if (minute + 5 < clock.highest) {
            // El contador volvió a empezar: es un sensor nuevo
            clock = Clock()
            clocks[sensorId] = clock
        } else if (minute <= clock.highest) {
            return emptyList()
        }
        clock.highest = minute
        if (minute < WARMUP_MINUTES) return emptyList()

        val offset = seenAtMs - minute * 60_000L
        if (clock.start()?.let { abs(offset - it) > CLOCK_JUMP_MS } == true) clock.anchors.clear()
        clock.anchors.addLast(minute to offset)
        clock.anchors.removeAll { it.first + CLOCK_WINDOW_MINUTES < minute }
        clock.held += points
        val start = clock.start()
        if (clock.anchors.size < 2 || start == null) return emptyList()

        val ready = clock.held.sortedBy { it.minute }.filter { it.minute >= WARMUP_MINUTES && clock.sent.add(it.minute) }
        clock.held.clear()
        clock.sent.removeAll { it < minute - REMEMBERED_MINUTES }
        return ready.map {
            Reading(sensorId, it.minute, it.mgdl, minOf(start + it.minute * 60_000L, seenAtMs), it.direction, rssi)
        }
    }
}
