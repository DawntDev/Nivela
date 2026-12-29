// SPDX-License-Identifier: GPL-3.0-or-later
package dev.dawnt.nivela.domain

import kotlin.math.ceil

/** Cómo empieza a usarse un sensor. */
enum class Pairing { Nfc, Code }

/** Familias que el motor sabe leer; las tres primeras van destacadas al emparejar. */
enum class SensorFamily(val label: String, val pairing: Pairing, val featured: Boolean = false) {
    Libre("FreeStyle Libre", Pairing.Nfc, true),
    AidexX("AiDEX X", Pairing.Code, true),
    Sibionics("Sibionics", Pairing.Code, true),
    Dexcom("Dexcom G7 / ONE+", Pairing.Code),
    CareSens("CareSens Air", Pairing.Code),
    AccuChek("Accu-Chek SmartGuide", Pairing.Code),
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
) {
    val totalDays: Int get() = if (startMs in 1 until endMs) Math.round((endMs - startMs) / DAY).toInt() else 0

    /** Días que quedan, contando el actual; 0 si ya terminó y null si no se sabe. */
    fun daysLeft(nowMs: Long): Int? = if (endMs <= 0) null else ceil(maxOf(0L, endMs - nowMs) / DAY).toInt()

    private companion object {
        const val DAY = 86_400_000.0
    }
}
