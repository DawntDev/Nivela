package dev.dawnt.nivela.mesh

import android.annotation.SuppressLint
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.bluetooth.BluetoothManager
import android.bluetooth.le.BluetoothLeScanner
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanResult
import android.bluetooth.le.ScanSettings
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import android.os.SystemClock
import android.util.Log
import org.json.JSONArray
import org.json.JSONObject
import java.io.OutputStreamWriter
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.TimeUnit

class MeshNodeService : Service() {
    companion object {
        private const val TAG = "NivelaMeshService"
        private const val CHANNEL_ID = "nivela_mesh_channel"
        private const val NOTIF_ID = 4102

        @Volatile
        var isRunning: Boolean = false
            private set

        @Volatile
        var lastStatus: String = "Detenido"
            private set
    }

    private lateinit var prefs: MeshPrefs
    private var scanner: BluetoothLeScanner? = null
    private var scheduler: ScheduledExecutorService? = null
    private val sightings = ConcurrentHashMap<String, MatchedSensor>()
    private var startedElapsedMs: Long = 0L

    private val scanCallback = object : ScanCallback() {
        @SuppressLint("MissingPermission")
        override fun onScanResult(callbackType: Int, result: ScanResult) {
            val device = result.device ?: return
            val record = result.scanRecord
            val uuids = record?.serviceUuids?.map { it.uuid.toString() } ?: emptyList()
            val name = record?.deviceName ?: runCatching { device.name }.getOrNull()
            val matched = SensorClassifier.classify(
                mac = device.address ?: return,
                rawName = name,
                rssi = result.rssi,
                serviceUuids = uuids,
                watchList = prefs.watchList(),
                nowMs = System.currentTimeMillis(),
            ) ?: return

            sightings[matched.sensorId] = matched
        }

        override fun onScanFailed(errorCode: Int) {
            Log.w(TAG, "BLE passive scan failed with code=$errorCode")
            lastStatus = "Error escáner BLE ($errorCode)"
            updateNotification(lastStatus)
        }
    }

    override fun onCreate() {
        super.onCreate()
        prefs = MeshPrefs(this)
        createNotificationChannel()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        startedElapsedMs = SystemClock.elapsedRealtime()
        isRunning = true
        lastStatus = "Iniciando escaneo pasivo..."

        val notif = buildNotification(lastStatus)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(NOTIF_ID, notif, ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE)
        } else {
            startForeground(NOTIF_ID, notif)
        }

        startPassiveScan()
        startHeartbeatLoop()
        return START_STICKY
    }

    override fun onDestroy() {
        isRunning = false
        stopPassiveScan()
        scheduler?.shutdownNow()
        scheduler = null
        lastStatus = "Detenido"
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    @SuppressLint("MissingPermission")
    private fun startPassiveScan() {
        val btManager = getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager
        val adapter = btManager?.adapter
        if (adapter == null || !adapter.isEnabled) {
            lastStatus = "Bluetooth apagado"
            updateNotification(lastStatus)
            return
        }
        scanner = adapter.bluetoothLeScanner
        val settings = ScanSettings.Builder()
            .setScanMode(ScanSettings.SCAN_MODE_LOW_POWER)
            .build()
        runCatching {
            scanner?.startScan(null, settings, scanCallback)
            Log.i(TAG, "Passive BLE scan started")
        }.onFailure { err ->
            Log.w(TAG, "Failed to start BLE scan", err)
            lastStatus = "Sin permiso BLE: ${err.message}"
            updateNotification(lastStatus)
        }
    }

    @SuppressLint("MissingPermission")
    private fun stopPassiveScan() {
        runCatching { scanner?.stopScan(scanCallback) }
        scanner = null
    }

    private fun startHeartbeatLoop() {
        scheduler?.shutdownNow()
        val exec = Executors.newSingleThreadScheduledExecutor()
        scheduler = exec
        exec.scheduleWithFixedDelay({ sendHeartbeat() }, 2, 12, TimeUnit.SECONDS)
    }

    private fun sendHeartbeat() {
        val now = System.currentTimeMillis()
        // Prune sightings older than 2 minutes
        sightings.entries.removeIf { now - it.value.seenAtMs > 120_000L }

        val arr = JSONArray()
        for (s in sightings.values) {
            arr.put(
                JSONObject()
                    .put("sensorId", s.sensorId)
                    .put("sensorType", s.sensorType)
                    .put("mac", s.mac)
                    .put("name", s.name)
                    .put("rssi", s.rssi)
                    .put("connected", false)
                    .put("seenAtMs", s.seenAtMs),
            )
        }

        val uptimeSecs = (SystemClock.elapsedRealtime() - startedElapsedMs) / 1000L
        val payload = JSONObject()
            .put("nodeId", prefs.nodeId)
            .put("name", prefs.nodeName)
            .put("room", prefs.room)
            .put("platform", "android-ble")
            .put("capabilities", "passive")
            .put("uptimeSecs", uptimeSecs)
            .put("version", "0.1.0")
            .put("sightings", arr)

        val endpoint = "${prefs.serverUrl}/api/nivela/mesh/heartbeat"
        var conn: HttpURLConnection? = null
        try {
            conn = (URL(endpoint).openConnection() as HttpURLConnection).apply {
                requestMethod = "POST"
                connectTimeout = 8000
                readTimeout = 8000
                doOutput = true
                setRequestProperty("Content-Type", "application/json")
                if (prefs.apiSecret.isNotEmpty()) {
                    setRequestProperty("api-secret", prefs.apiSecret)
                }
            }
            OutputStreamWriter(conn.outputStream, Charsets.UTF_8).use { it.write(payload.toString()) }
            val code = conn.responseCode
            val roomLabel = prefs.room.ifBlank { prefs.nodeName }
            lastStatus = if (code in 200..299) {
                "$roomLabel · OK · ${sightings.size} CGM detectados"
            } else {
                "$roomLabel · Error HTTP $code"
            }
        } catch (e: Exception) {
            Log.w(TAG, "Heartbeat failed: ${e.message}")
            lastStatus = "Sin conexión al homelab (${e.javaClass.simpleName})"
        } finally {
            conn?.disconnect()
        }
        updateNotification(lastStatus)
    }

    private fun createNotificationChannel() {
        val channel = NotificationChannel(
            CHANNEL_ID,
            "Nodo Mesh Nivela",
            NotificationManager.IMPORTANCE_LOW,
        ).apply {
            description = "Escaneo BLE pasivo en segundo plano para Nivela Mesh"
        }
        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(channel)
    }

    private fun buildNotification(text: String): Notification {
        val openIntent = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        return Notification.Builder(this, CHANNEL_ID)
            .setContentTitle("Nivela Mesh activo")
            .setContentText(text)
            .setSmallIcon(android.R.drawable.stat_sys_data_bluetooth)
            .setOngoing(true)
            .setContentIntent(openIntent)
            .build()
    }

    private fun updateNotification(text: String) {
        val nm = getSystemService(NotificationManager::class.java)
        nm.notify(NOTIF_ID, buildNotification(text))
    }
}
