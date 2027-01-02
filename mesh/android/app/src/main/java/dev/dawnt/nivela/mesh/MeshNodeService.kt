package dev.dawnt.nivela.mesh

import android.annotation.SuppressLint
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothManager
import android.bluetooth.le.BluetoothLeScanner
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanFilter
import android.bluetooth.le.ScanResult
import android.bluetooth.le.ScanSettings
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import android.os.ParcelUuid
import android.os.PowerManager
import android.os.SystemClock
import android.util.Log
import uniffi.nivela_core.MeshNode
import uniffi.nivela_core.MeshNodeConfig
import uniffi.nivela_core.meshScanServiceUuids
import java.io.IOException
import java.io.OutputStreamWriter
import java.net.HttpURLConnection
import java.net.URL
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.TimeUnit

class MeshNodeService : Service() {
    companion object {
        private const val TAG = "NivelaMeshService"
        private const val CHANNEL_ID = "nivela_mesh_channel"
        private const val NOTIF_ID = 4102

        /** Android baja la prioridad de los escaneos que llevan mucho tiempo abiertos, así que se renuevan antes. */
        private const val SCAN_RENEW_MS = 20 * 60_000L

        /** Código Bluetooth que los AiDEX X usan en sus anuncios. */
        private const val AIDEX_COMPANY_ID = 0x0059

        @Volatile
        var isRunning: Boolean = false
            private set

        @Volatile
        var lastStatus: String = "Detenido"
            private set

        /** Lo común con las computadoras, en Rust (`core/src/mesh`). Uno por proceso: guarda la cola en un archivo. */
        @Volatile
        private var node: MeshNode? = null

        fun recentCaptures(): List<String> {
            val time = SimpleDateFormat("HH:mm:ss", Locale.US)
            return node?.captures().orEmpty().map { "${time.format(Date(it.seenAtMs))} ${it.text}" }
        }

        fun clearCaptures() {
            node?.clearCaptures()
        }
    }

    private lateinit var prefs: MeshPrefs
    private lateinit var mesh: MeshNode
    private var scanner: BluetoothLeScanner? = null
    private var scheduler: ScheduledExecutorService? = null
    private var startedElapsedMs: Long = 0L

    private var wakeLock: PowerManager.WakeLock? = null

    /** Cuándo empezó el escaneo actual; 0 si no hay ninguno. */
    @Volatile
    private var scanSinceMs = 0L

    /** Por qué no se está escaneando, para la notificación. */
    @Volatile
    private var scanProblem: String? = null

    /** Con filtros: es el que sigue funcionando con la pantalla apagada. */
    private val filteredScan = NodeScanCallback()

    /** Sin filtros: reconoce sensores que solo se identifican por su nombre. Android lo pausa al apagar la pantalla. */
    private val openScan = NodeScanCallback()

    private inner class NodeScanCallback : ScanCallback() {
        @SuppressLint("MissingPermission")
        override fun onScanResult(callbackType: Int, result: ScanResult) {
            val device = result.device ?: return
            val record = result.scanRecord
            // Android recuerda el nombre aunque este anuncio no lo traiga
            val knownName = if (record?.deviceName == null) runCatching { device.name }.getOrNull() else null
            val hasReadings = mesh.onAdvertisement(
                device.address,
                knownName,
                result.rssi,
                record?.bytes ?: ByteArray(0),
                System.currentTimeMillis(),
            )
            if (hasReadings) runCatching { scheduler?.execute(::deliverReadings) }
        }

        override fun onScanFailed(errorCode: Int) {
            // 1 = ya estaba en marcha
            if (errorCode == SCAN_FAILED_ALREADY_STARTED) return
            Log.w(TAG, "BLE scan failed with code=$errorCode")
            scanSinceMs = 0L
            scanProblem = "El escaneo Bluetooth falló ($errorCode). Reintentando…"
        }
    }

    private val bluetoothReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            when (intent.getIntExtra(BluetoothAdapter.EXTRA_STATE, -1)) {
                BluetoothAdapter.STATE_ON -> startPassiveScan()
                BluetoothAdapter.STATE_TURNING_OFF, BluetoothAdapter.STATE_OFF -> {
                    scanSinceMs = 0L
                    scanProblem = "Bluetooth apagado"
                }
            }
        }
    }

    override fun onCreate() {
        super.onCreate()
        prefs = MeshPrefs(this)
        mesh = node?.also { it.configure(nodeConfig()) } ?: MeshNode(nodeConfig(), filesDir.path).also { node = it }
        // Lo que llevara en silencio con el servicio detenido no cuenta
        mesh.setHearsAll(false)
        createNotificationChannel()
        registerReceiver(bluetoothReceiver, IntentFilter(BluetoothAdapter.ACTION_STATE_CHANGED))
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val alreadyRunning = scheduler != null
        if (!alreadyRunning) lastStatus = "Iniciando escaneo…"
        val notif = buildNotification(lastStatus)
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                startForeground(NOTIF_ID, notif, ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE)
            } else {
                startForeground(NOTIF_ID, notif)
            }
        } catch (e: SecurityException) {
            Log.w(TAG, "Bluetooth permission missing", e)
            lastStatus = "Falta el permiso de Bluetooth. Ábrela y vuelve a iniciar el servicio."
            stopSelf()
            return START_NOT_STICKY
        }
        if (alreadyRunning) return START_STICKY

        startedElapsedMs = SystemClock.elapsedRealtime()
        isRunning = true
        holdWakeLock()
        startPassiveScan()
        startHeartbeatLoop()
        return START_STICKY
    }

    override fun onDestroy() {
        isRunning = false
        unregisterReceiver(bluetoothReceiver)
        stopPassiveScan()
        scheduler?.shutdownNow()
        // Si no llegó a arrancar, se conserva el motivo en pantalla
        if (scheduler != null) lastStatus = "Detenido"
        scheduler = null
        wakeLock?.takeIf { it.isHeld }?.release()
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    /** Sin esto el teléfono se duerme con la pantalla apagada y deja de mandar datos. */
    @SuppressLint("WakelockTimeout")
    private fun holdWakeLock() {
        val power = getSystemService(PowerManager::class.java)
        wakeLock = power.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "nivela:mesh").apply { acquire() }
    }

    @SuppressLint("MissingPermission")
    @Synchronized
    private fun startPassiveScan() {
        val adapter = (getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager)?.adapter
        if (adapter == null || !adapter.isEnabled) {
            scanProblem = "Bluetooth apagado"
            return
        }
        stopPassiveScan()
        val next = adapter.bluetoothLeScanner ?: return
        runCatching {
            next.startScan(scanFilters(), scanSettings(ScanSettings.SCAN_MODE_BALANCED), filteredScan)
            next.startScan(null, scanSettings(ScanSettings.SCAN_MODE_LOW_POWER), openScan)
            scanner = next
            scanSinceMs = SystemClock.elapsedRealtime()
            scanProblem = null
            mesh.scanStarted()
            Log.i(TAG, "BLE scan started")
        }.onFailure { err ->
            Log.w(TAG, "Failed to start BLE scan", err)
            scanProblem = if (err is SecurityException) "Falta el permiso de Bluetooth" else "No se pudo escanear. Reintentando…"
        }
    }

    private fun scanSettings(mode: Int) = ScanSettings.Builder().setScanMode(mode).build()

    private fun scanFilters(): List<ScanFilter> = buildList {
        for (uuid in meshScanServiceUuids()) add(ScanFilter.Builder().setServiceUuid(ParcelUuid.fromString(uuid)).build())
        add(ScanFilter.Builder().setManufacturerData(AIDEX_COMPANY_ID, byteArrayOf()).build())
        for (watched in prefs.watchList()) {
            val upper = watched.uppercase()
            add(
                if (BluetoothAdapter.checkBluetoothAddress(upper)) ScanFilter.Builder().setDeviceAddress(upper).build()
                else ScanFilter.Builder().setDeviceName(watched).build(),
            )
        }
    }

    @SuppressLint("MissingPermission")
    @Synchronized
    private fun stopPassiveScan() {
        runCatching { scanner?.stopScan(filteredScan) }
        runCatching { scanner?.stopScan(openScan) }
        scanner = null
        scanSinceMs = 0L
    }

    /** Vuelve a escanear si se cortó o se quedó mudo, y renueva el escaneo antes de que Android le baje la prioridad. */
    private fun keepScanning() {
        // `openScan` se pausa con la pantalla apagada
        mesh.setHearsAll(getSystemService(PowerManager::class.java).isInteractive)
        val since = scanSinceMs
        if (since == 0L || SystemClock.elapsedRealtime() - since > SCAN_RENEW_MS) {
            startPassiveScan()
        } else if (mesh.takeScanRestart()) {
            Log.w(TAG, "No Bluetooth signal at all; restarting the scan")
            startPassiveScan()
        }
    }

    private fun startHeartbeatLoop() {
        scheduler?.shutdownNow()
        val exec = Executors.newSingleThreadScheduledExecutor()
        scheduler = exec
        exec.scheduleWithFixedDelay({
            // Una excepción aquí cancelaría el ciclo para siempre
            runCatching {
                keepScanning()
                sendHeartbeat()
                deliverReadings()
            }.onFailure { Log.w(TAG, "Mesh cycle failed", it) }
        }, 2, 12, TimeUnit.SECONDS)
    }

    private fun sendHeartbeat() {
        val code = post("heartbeat", mesh.heartbeat(System.currentTimeMillis(), uptimeSecs()))
        val roomLabel = prefs.room.ifBlank { prefs.nodeName }
        lastStatus = when {
            code == null -> "$roomLabel · Sin conexión con el servidor"
            code == 401 || code == 403 -> "$roomLabel · El servidor no reconoce este nodo. Vincúlalo otra vez."
            code !in 200..299 -> "$roomLabel · Error HTTP $code"
            else -> "$roomLabel · ${scanProblem ?: "Conectado · Sensores cerca: ${mesh.nearbySensors()}"}"
        }
        updateNotification(lastStatus)
    }

    private fun deliverReadings() {
        mesh.startDelivery()
        while (true) {
            val body = mesh.nextDelivery(System.currentTimeMillis(), uptimeSecs()) ?: return
            mesh.deliveryResult(post("ingest", body)?.toUShort())
        }
    }

    private fun uptimeSecs() = (SystemClock.elapsedRealtime() - startedElapsedMs) / 1000L

    private fun nodeConfig() = MeshNodeConfig(
        nodeId = prefs.nodeId,
        name = prefs.nodeName,
        room = prefs.room,
        platform = "android-ble",
        capabilities = "passive,passive-cgm",
        version = appVersion(),
        watchList = prefs.watchList(),
    )

    /** Código HTTP de la respuesta, o null si no hubo conexión. */
    private fun post(path: String, body: String): Int? {
        var conn: HttpURLConnection? = null
        return try {
            conn = (URL("${prefs.serverUrl}/api/nivela/mesh/$path").openConnection() as HttpURLConnection).apply {
                requestMethod = "POST"
                connectTimeout = 8000
                readTimeout = 8000
                doOutput = true
                setRequestProperty("Content-Type", "application/json")
                if (prefs.apiSecret.isNotEmpty()) {
                    setRequestProperty("api-secret", prefs.apiSecret)
                }
            }
            OutputStreamWriter(conn.outputStream, Charsets.UTF_8).use { it.write(body) }
            conn.responseCode.takeIf { it > 0 }
        } catch (e: IOException) {
            Log.w(TAG, "$path failed: ${e.message}")
            null
        } finally {
            conn?.disconnect()
        }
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
