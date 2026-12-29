// SPDX-License-Identifier: GPL-3.0-or-later
package dev.dawnt.nivela.data

import android.Manifest
import android.annotation.SuppressLint
import android.bluetooth.BluetoothManager
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanResult
import android.bluetooth.le.ScanSettings
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.util.Log
import androidx.core.content.ContextCompat
import dev.dawnt.nivela.domain.SensorFamily
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.launch

/** Sensor CGM detectado por Bluetooth cerca del teléfono. */
data class FoundSensor(
    val deviceName: String,
    val address: String,
    val family: SensorFamily,
    val rssi: Int,
    /** Verdadero si Nivela puede conectarse directo con el nombre BLE, sin escanear QR. */
    val directBle: Boolean,
)

/** Estado del escaneo Bluetooth dentro de la hoja «Emparejar sensor». */
sealed interface SensorScanState {
    data object NeedsBluetooth : SensorScanState
    data class Scanning(val found: List<FoundSensor>, val secondsLeft: Int) : SensorScanState
    data class Finished(val found: List<FoundSensor>) : SensorScanState
}

/**
 * Identifica si un nombre de anuncio Bluetooth pertenece a un CGM conocido.
 * Devuelve (familia, conexiónDirectaBle) o null si no es un sensor de glucosa.
 */
fun classifyBleSensor(deviceName: String?): Pair<SensorFamily, Boolean>? {
    val name = deviceName?.trim().orEmpty()
    if (name.length < 4) return null
    val lower = name.lowercase()
    return when {
        // AiDEX X / LinX / Lumi / Smart: su clave se deriva del número de serie anunciado en BLE
        (name.startsWith("AiDEX X-") || name.startsWith("LinX-") || name.startsWith("Lumi-") || name.startsWith("Smart-")) && name.length >= 10 ->
            SensorFamily.AidexX to true
        name.startsWith("ABBOTT") || lower.startsWith("libre") ->
            SensorFamily.Libre to false
        (name.startsWith("DX") && name.length in 6..12) || lower.startsWith("dexcom") ->
            SensorFamily.Dexcom to false
        lower.startsWith("sibionics") || name.startsWith("GS1") || name.startsWith("GS2") || name.startsWith("GS3") ->
            SensorFamily.Sibionics to false
        lower.startsWith("caresens") ->
            SensorFamily.CareSens to false
        lower.startsWith("smartguide") || lower.startsWith("accu-chek") ->
            SensorFamily.AccuChek to false
        lower.startsWith("ican") || lower.startsWith("sinocare") ->
            SensorFamily.ICan to false
        lower.startsWith("anytime") || lower.startsWith("yuwell") ->
            SensorFamily.Anytime to false
        lower.startsWith("medtrum") ->
            SensorFamily.Medtrum to false
        lower.startsWith("ottai") || lower.startsWith("syai") ->
            SensorFamily.Ottai to false
        else -> null
    }
}

private fun canBleScan(context: Context): Boolean {
    val perms = if (Build.VERSION.SDK_INT >= 31) {
        listOf(Manifest.permission.BLUETOOTH_SCAN, Manifest.permission.BLUETOOTH_CONNECT)
    } else {
        listOf(Manifest.permission.ACCESS_FINE_LOCATION)
    }
    return perms.all { ContextCompat.checkSelfPermission(context, it) == PackageManager.PERMISSION_GRANTED }
}

/**
 * Escanea sensores CGM cercanos por Bluetooth durante [durationMs] milisegundos.
 * Si falta permiso o Bluetooth está apagado, emite [SensorScanState.NeedsBluetooth].
 */
@SuppressLint("MissingPermission")
fun scanNearbySensors(context: Context, durationMs: Long = 10_000L): Flow<SensorScanState> = callbackFlow {
    if (!canBleScan(context)) {
        trySend(SensorScanState.NeedsBluetooth)
        close()
        return@callbackFlow
    }
    val manager = context.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager
    val adapter = manager?.adapter
    val scanner = if (adapter?.isEnabled == true) adapter.bluetoothLeScanner else null
    if (scanner == null) {
        trySend(SensorScanState.NeedsBluetooth)
        close()
        return@callbackFlow
    }

    val seen = LinkedHashMap<String, FoundSensor>()
    var secondsLeft = ((durationMs + 999L) / 1000L).toInt().coerceAtLeast(1)

    // Incluir sensores CGM ya vinculados en el Bluetooth del teléfono (p. ej. al migrar desde otra app)
    try {
        for (device in adapter?.bondedDevices.orEmpty()) {
            val rawName = device.name ?: continue
            val match = classifyBleSensor(rawName) ?: continue
            val address = device.address ?: rawName
            seen[address] = FoundSensor(
                deviceName = rawName.trim(),
                address = address,
                family = match.first,
                rssi = -55,
                directBle = match.second,
            )
        }
    } catch (e: SecurityException) {
        Log.w("Nivela", "Could not read bonded Bluetooth devices", e)
    }

    fun sorted(): List<FoundSensor> = seen.values.sortedWith(
        compareByDescending<FoundSensor> { it.directBle }.thenByDescending { it.rssi },
    )

    fun handle(result: ScanResult) {
        val rawName = try {
            result.scanRecord?.deviceName ?: result.device?.name
        } catch (_: SecurityException) {
            null
        }
        val match = classifyBleSensor(rawName) ?: return
        val name = rawName!!.trim()
        val address = result.device?.address ?: name
        synchronized(seen) {
            seen[address] = FoundSensor(
                deviceName = name,
                address = address,
                family = match.first,
                rssi = result.rssi,
                directBle = match.second,
            )
            trySend(SensorScanState.Scanning(sorted(), secondsLeft))
        }
    }

    val callback = object : ScanCallback() {
        override fun onScanResult(callbackType: Int, result: ScanResult) = handle(result)
        override fun onBatchScanResults(results: MutableList<ScanResult>) {
            for (r in results) handle(r)
        }
        override fun onScanFailed(errorCode: Int) {
            Log.w("Nivela", "BLE sensor scan failed: $errorCode")
        }
    }

    val settings = ScanSettings.Builder()
        .setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY)
        .build()

    trySend(SensorScanState.Scanning(sorted(), secondsLeft))
    val started = try {
        scanner.startScan(null, settings, callback)
        true
    } catch (e: SecurityException) {
        Log.w("Nivela", "BLE scan permission error", e)
        trySend(SensorScanState.NeedsBluetooth)
        close()
        false
    } catch (e: Throwable) {
        Log.w("Nivela", "BLE scan could not start", e)
        trySend(SensorScanState.Finished(emptyList()))
        close()
        false
    }

    if (!started) return@callbackFlow

    val timer = launch {
        while (secondsLeft > 0) {
            delay(1_000L)
            secondsLeft--
            synchronized(seen) {
                if (secondsLeft > 0) {
                    trySend(SensorScanState.Scanning(sorted(), secondsLeft))
                } else {
                    trySend(SensorScanState.Finished(sorted()))
                }
            }
        }
        try {
            scanner.stopScan(callback)
        } catch (_: Throwable) {
        }
        close()
    }

    awaitClose {
        timer.cancel()
        try {
            scanner.stopScan(callback)
        } catch (_: Throwable) {
        }
    }
}
