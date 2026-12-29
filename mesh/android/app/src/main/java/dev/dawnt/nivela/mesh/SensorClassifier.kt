package dev.dawnt.nivela.mesh

import java.util.Locale

data class MatchedSensor(
    val sensorId: String,
    val sensorType: String,
    val mac: String,
    val name: String,
    val rssi: Int,
    val seenAtMs: Long,
)

/**
 * Multi-sensor CGM BLE advertisement classifier mirroring `mesh/src/sensors.rs`.
 * Recognizes FreeStyle Libre 2/3, Dexcom, AiDEX X / LinX, Accu-Chek SmartGuide,
 * CareSens Air, Sibionics GS1/2/3, generic SIG CGM (0x181f), and user watch-list entries.
 */
object SensorClassifier {
    /** Servicios por los que se reconoce un sensor aunque la pantalla esté apagada. */
    val SERVICE_UUIDS get() = listOf(
        UUID_SIG_CGM, UUID_LIBRE2, UUID_LIBRE3_DATA, UUID_LIBRE3_SEC, UUID_DEXCOM, UUID_SIBIONICS, UUID_CARESENS_AIR, UUID_AIDEX_OTA,
    )

    private const val UUID_SIG_CGM = "0000181f-0000-1000-8000-00805f9b34fb"
    private const val UUID_LIBRE2 = "0000fde3-0000-1000-8000-00805f9b34fb"
    private const val UUID_LIBRE3_DATA = "089810cc-ef89-11e9-81b4-2a2ae2dbcce4"
    private const val UUID_LIBRE3_SEC = "0898203a-ef89-11e9-81b4-2a2ae2dbcce4"
    private const val UUID_DEXCOM = "0000febc-0000-1000-8000-00805f9b34fb"
    private const val UUID_SIBIONICS = "0000ff30-0000-1000-8000-00805f9b34fb"
    private const val UUID_CARESENS_AIR = "c4de9a20-5a9d-11e9-8647-d663bd873d93"
    private const val UUID_AIDEX_OTA = "1d14d6ee-fd63-4fa1-bfa4-8f47b42119f0"

    private fun hasUuid(uuids: List<String>, target: String): Boolean {
        return uuids.any { it.lowercase(Locale.US) == target }
    }

    fun classify(
        mac: String,
        rawName: String?,
        rssi: Int,
        serviceUuids: List<String>,
        watchList: List<String>,
        nowMs: Long,
    ): MatchedSensor? {
        val name = rawName?.trim().orEmpty()
        val upperName = name.uppercase(Locale.US)
        val upperMac = mac.trim().uppercase(Locale.US)

        val matchedWatch = watchList.firstOrNull { raw ->
            val w = raw.trim().uppercase(Locale.US)
            if (w.isEmpty()) return@firstOrNull false
            val norm = w.removePrefix("X")
            upperMac == w || upperName.contains(w) || (norm.length >= 4 && upperName.contains(norm))
        }

        val type = when {
            hasUuid(serviceUuids, UUID_LIBRE2) || upperName.startsWith("ABBOTT") -> "libre2"
            hasUuid(serviceUuids, UUID_LIBRE3_DATA) || hasUuid(serviceUuids, UUID_LIBRE3_SEC) -> "libre3"
            hasUuid(serviceUuids, UUID_DEXCOM) ||
                upperName.startsWith("DXCM") ||
                upperName.startsWith("DX0") ||
                upperName.startsWith("DEXCOM") -> "dexcom"
            hasUuid(serviceUuids, UUID_CARESENS_AIR) || upperName.startsWith("CSAIR ") -> "caresens-air"
            hasUuid(serviceUuids, UUID_SIBIONICS) ||
                upperName.startsWith("SIBIONICS") ||
                upperName.startsWith("SIB-") ||
                upperName.startsWith("GS1-") ||
                upperName.startsWith("GS2-") ||
                upperName.startsWith("GS3-") -> "sibionics"
            upperName.startsWith("AC-") -> "accu-chek"
            hasUuid(serviceUuids, UUID_AIDEX_OTA) ||
                upperName.contains("AIDEX") ||
                upperName.contains("LINX") ||
                upperName.startsWith("AIDX") -> "aidex-x"
            hasUuid(serviceUuids, UUID_SIG_CGM) -> "ble-cgm"
            matchedWatch != null -> "watched-cgm"
            else -> return null
        }

        val sensorId = when (type) {
            "libre2" -> name.removePrefix("ABBOTT").ifEmpty { upperMac }
            "aidex-x" -> {
                val idx = name.lastIndexOf('-')
                if (idx >= 0 && name.length - idx - 1 >= 6) {
                    "x${name.substring(idx + 1).trim()}"
                } else {
                    name.ifEmpty { upperMac }
                }
            }
            "caresens-air" -> "CSAir-${name.removePrefix("CSAir ").trim()}"
            else -> name.ifEmpty { matchedWatch?.trim()?.takeIf { !it.contains(':') } ?: upperMac }
        }

        return MatchedSensor(
            sensorId = sensorId,
            sensorType = type,
            mac = upperMac,
            name = name,
            rssi = rssi,
            seenAtMs = nowMs,
        )
    }
}
