// SPDX-License-Identifier: GPL-3.0-or-later
package dev.dawnt.nivela.domain

import kotlin.math.ceil

/** Cómo empieza a usarse un sensor. */
enum class Pairing { Nfc, Code }

/** Hasta dónde llega la app con una familia de sensores. */
enum class Support {
    /** El motor de este teléfono se conecta y lee la glucosa. */
    Connects,

    /** nivela-core ya la reconoce y entiende sus mensajes, pero la app todavía no se conecta a ella. */
    Protocol,
}

/** Familias conocidas; las tres primeras van destacadas al emparejar. */
enum class SensorFamily(val label: String, val pairing: Pairing, val featured: Boolean = false, val support: Support = Support.Connects) {
    Libre("FreeStyle Libre", Pairing.Nfc, true),
    AidexX("AiDEX X", Pairing.Code, true),
    Sibionics("Sibionics", Pairing.Code, true),
    Dexcom("Dexcom G7 / ONE+", Pairing.Code),
    CareSens("CareSens Air", Pairing.Code),
    AccuChek("Accu-Chek SmartGuide", Pairing.Code),
    ICan("Sinocare iCan", Pairing.Code, support = Support.Protocol),
    Anytime("Yuwell Anytime", Pairing.Code, support = Support.Protocol),
    Medtrum("Medtrum Nano", Pairing.Code, support = Support.Protocol),
    Ottai("Ottai / SyAi", Pairing.Code, support = Support.Protocol),
    GlutecMq("Glutec MQ", Pairing.Code, support = Support.Protocol),
}

/** Códigos de SensorGlucoseData.getSensorgen2 en el motor. */
fun familyOf(generation: Int): SensorFamily = when (generation) {
    0x10, 0x15 -> SensorFamily.Sibionics
    0x20 -> SensorFamily.AccuChek
    0x30 -> SensorFamily.CareSens
    0x40 -> SensorFamily.Dexcom
    0x50 -> SensorFamily.AidexX
    else -> SensorFamily.Libre
}

data class SensorInfo(
    val name: String,
    val family: SensorFamily,
    /** 0 si el motor no lo sabe. */
    val startMs: Long,
    val endMs: Long,
    val rssi: Int?,
    val lastReadingMs: Long,
    /** Última conexión y última desconexión por Bluetooth; 0 si no hubo. */
    val connectedMs: Long = 0,
    val lostMs: Long = 0,
) {
    /** Hay enlace Bluetooth abierto ahora mismo. */
    val linked: Boolean get() = connectedMs > lostMs

    /** Parte de la vida útil ya usada, de 0 a 1; null si el motor no sabe cuándo empezó o termina. */
    fun used(nowMs: Long): Float? =
        if (startMs !in 1 until endMs) null else ((nowMs - startMs).toFloat() / (endMs - startMs)).coerceIn(0f, 1f)

    val totalDays: Int get() = if (startMs in 1 until endMs) Math.round((endMs - startMs) / DAY).toInt() else 0

    /** Días que quedan, contando el actual; 0 si ya terminó y null si no se sabe. */
    fun daysLeft(nowMs: Long): Int? = if (endMs <= 0) null else ceil(maxOf(0L, endMs - nowMs) / DAY).toInt()

    private companion object {
        const val DAY = 86_400_000.0
    }
}

/** Avisos de fin de sensor, en horas restantes, del más urgente al menos. */
private val END_NOTICES = listOf(6, 24)

/**
 * El aviso que toca dar: 24 o 6 horas, o null. Cada uno sale una sola vez por sensor.
 *
 * @param given horas del último aviso que ya se dio para este sensor
 */
fun sensorEndNotice(endMs: Long, nowMs: Long, given: Int?): Int? {
    val left = endMs - nowMs
    if (endMs <= 0 || left <= 0) return null
    return END_NOTICES.firstOrNull { left < it * 3_600_000L }?.takeIf { given == null || it < given }
}

enum class LinkKind { Connected, Reading, Lost }

/** Una línea del registro de conexión: [count] veces lo mismo seguido, entre [sinceMs] y [timeMs]. */
data class LinkEvent(val kind: LinkKind, val sensor: String, val timeMs: Long, val sinceMs: Long = timeMs, val count: Int = 1)

/**
 * Lo último que pasó con el Bluetooth de los sensores. El motor solo recuerda la hora más reciente de cada
 * cosa, así que se le mira a menudo y se apunta lo que cambió. Las lecturas seguidas se juntan en una línea:
 * lo que interesa ver son los cortes. Vive en memoria y guarda [CAPACITY] líneas.
 */
class ConnectionLog {
    private class Seen(val connectedMs: Long, val lostMs: Long, val lastReadingMs: Long)

    private val seen = HashMap<String, Seen>()
    private var events = emptyList<LinkEvent>()

    /** Compara con la vez anterior y devuelve el registro, del más antiguo al más reciente. */
    @Synchronized
    fun observe(sensors: List<SensorInfo>): List<LinkEvent> {
        val new = sensors.flatMap { sensor ->
            val before = seen.put(sensor.name, Seen(sensor.connectedMs, sensor.lostMs, sensor.lastReadingMs))
            listOf(
                Triple(LinkKind.Connected, sensor.connectedMs, before?.connectedMs),
                Triple(LinkKind.Lost, sensor.lostMs, before?.lostMs),
                Triple(LinkKind.Reading, sensor.lastReadingMs, before?.lastReadingMs),
            ).filter { (_, at, old) -> at > (old ?: 0) }.map { (kind, at, _) -> LinkEvent(kind, sensor.name, at) }
        }
        for (event in new.sortedBy { it.timeMs }) add(event)
        return events
    }

    private fun add(event: LinkEvent) {
        val last = events.lastOrNull()
        events = if (last != null && last.kind == event.kind && last.sensor == event.sensor) {
            events.dropLast(1) + last.copy(timeMs = maxOf(last.timeMs, event.timeMs), count = last.count + 1)
        } else (events + event).takeLast(CAPACITY)
    }

    companion object {
        const val CAPACITY = 40
    }
}
