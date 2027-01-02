package dev.dawnt.nivela.mesh

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import uniffi.nivela_core.MeshNode
import uniffi.nivela_core.MeshNodeConfig
import uniffi.nivela_core.meshScanServiceUuids
import java.nio.file.Files

/** Que Kotlin y Rust se entienden. La lógica se prueba en `core/src/mesh`, con las mismas capturas. */
class MeshNodeTest {
    private fun hex(s: String) = s.chunked(2).map { it.toInt(16).toByte() }.toByteArray()

    /** Anuncio y respuesta reales de un AiDEX X (`aidexx/crc.cpp` de Juggluco), y el mismo un minuto después. */
    private val first = hex("02010603021F1817FF5900605401001F5C803E54803A4E80360000" + "7EAEDD01" + "08FF590000F4058A36")
    private val second = hex("02010603021F1817FF5900615401001F5C803E54803A4E80360000" + "FCF64713" + "08FF590000F4058A36")

    @Test
    fun `del anuncio crudo a la entrega al servidor`() {
        val dir = Files.createTempDirectory("nivela").toFile()
        try {
            val node = MeshNode(
                MeshNodeConfig("tablet", "Tablet", "Sala", "android-ble", "passive,passive-cgm", "1.0", emptyList()),
                dir.path,
            )
            val t0 = 1_800_000_000_000L
            assertFalse(node.onAdvertisement("AA:11:22:33:44:55", "AiDEX X-22000DEMO1", -60, first, t0))
            assertTrue(node.onAdvertisement("AA:11:22:33:44:55", null, -61, second, t0 + 60_000))
            assertEquals(3, node.captures().size)

            val beat = JSONObject(node.heartbeat(t0 + 61_000, 61))
            assertEquals("android-ble", beat.getString("platform"))
            assertEquals("x22000DEMO1", beat.getJSONArray("sightings").getJSONObject(0).getString("sensorId"))
            assertEquals(1u, node.nearbySensors())

            // Con la pantalla apagada no se sabe si el Bluetooth está parado
            assertFalse(beat.has("bluetoothSilentSecs"))
            node.setHearsAll(true)
            assertEquals(0, JSONObject(node.heartbeat(t0 + 61_000, 61)).getInt("bluetoothSilentSecs"))
            node.setHearsAll(false)
            assertFalse(JSONObject(node.heartbeat(t0 + 61_000, 61)).has("bluetoothSilentSecs"))
            assertFalse(node.takeScanRestart())

            // Sin conexión no se pierde nada
            node.startDelivery()
            assertEquals(4, JSONObject(node.nextDelivery(t0, 61)!!).getJSONArray("entries").length())
            node.deliveryResult(null)
            assertNull(node.nextDelivery(t0, 61))
            assertEquals(4u, node.pendingReadings())

            node.startDelivery()
            val newest = JSONObject(node.nextDelivery(t0, 61)!!).getJSONArray("entries").getJSONObject(3)
            assertEquals("x22000DEMO1#21601", newest.getString("_id"))
            assertEquals(92, newest.getInt("sgv"))
            node.deliveryResult(200u)
            assertEquals(0u, node.pendingReadings())
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun `los servicios para escuchar con la pantalla apagada son validos`() {
        assertTrue(meshScanServiceUuids().size > 5)
        meshScanServiceUuids().forEach { java.util.UUID.fromString(it) }
    }
}
