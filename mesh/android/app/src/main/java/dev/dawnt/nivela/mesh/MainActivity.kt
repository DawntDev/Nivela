package dev.dawnt.nivela.mesh

import android.Manifest
import android.app.Activity
import android.app.AlertDialog
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.text.InputType
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.Executors

class MainActivity : Activity() {
    private lateinit var prefs: MeshPrefs
    private lateinit var statusView: TextView
    private lateinit var pairStatusView: TextView
    private lateinit var toggleBtn: Button
    private lateinit var redeemBtn: Button
    private lateinit var serverInput: EditText
    private lateinit var codeInput: EditText
    private lateinit var tokenInput: EditText
    private lateinit var roomInput: EditText
    private lateinit var nameInput: EditText
    private lateinit var watchInput: EditText

    private val io = Executors.newSingleThreadExecutor()
    private val handler = Handler(Looper.getMainLooper())
    private val refreshTick = object : Runnable {
        override fun run() {
            refreshUi()
            handler.postDelayed(this, 2000)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        prefs = MeshPrefs(this)

        val dp = resources.displayMetrics.density
        val pad = (20 * dp).toInt()
        val gap = (12 * dp).toInt()

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.parseColor("#0B1120"))
            setPadding(pad, (36 * dp).toInt(), pad, pad)
        }

        root.addView(
            TextView(this).apply {
                text = "Nivela Mesh Node"
                textSize = 24f
                setTextColor(Color.WHITE)
            },
        )
        root.addView(
            TextView(this).apply {
                text = "Versión ${appVersion()}\n\nEscanea el QR de Nodo Mesh con la cámara o canjea el código de 6 letras generado por el administrador."
                textSize = 13f
                setTextColor(Color.parseColor("#94A3B8"))
                setPadding(0, (4 * dp).toInt(), 0, (16 * dp).toInt())
            },
        )

        statusView = TextView(this).apply {
            textSize = 14f
            setTextColor(Color.parseColor("#38BDF8"))
            setPadding(0, 0, 0, (8 * dp).toInt())
        }
        root.addView(statusView)

        pairStatusView = TextView(this).apply {
            textSize = 13f
            setTextColor(Color.parseColor("#FBBF24"))
            setPadding(0, 0, 0, (12 * dp).toInt())
        }
        root.addView(pairStatusView)

        serverInput = addField(root, "Servidor Nivela (homelab o teléfono embebido)", prefs.serverUrl, InputType.TYPE_TEXT_VARIATION_URI, gap)
        codeInput = addField(root, "Código de vinculación Mesh (6 letras o URI nivela://pair)", "", InputType.TYPE_CLASS_TEXT, gap)

        redeemBtn = Button(this).apply {
            text = "Canjear código Mesh"
            textSize = 15f
            setTextColor(Color.WHITE)
            setBackgroundColor(Color.parseColor("#2563EB"))
            setPadding(pad, (12 * dp).toInt(), pad, (12 * dp).toInt())
            setOnClickListener { onRedeemCode() }
        }
        root.addView(
            redeemBtn,
            LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply { topMargin = (10 * dp).toInt() },
        )

        tokenInput = addField(root, "Token Nodo Mesh (niv_dev_...)", prefs.apiSecret, InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD, gap)
        roomInput = addField(root, "Habitación (heredada de la web si se configuró)", prefs.room, InputType.TYPE_CLASS_TEXT, gap)
        nameInput = addField(root, "Nombre del nodo", prefs.nodeName, InputType.TYPE_CLASS_TEXT, gap)
        watchInput = addField(root, "Sensores extra a vigilar (opcional, ej. x22000DEMO1)", prefs.watchSensors, InputType.TYPE_CLASS_TEXT, gap)

        toggleBtn = Button(this).apply {
            textSize = 16f
            setTextColor(Color.WHITE)
            setPadding(pad, (14 * dp).toInt(), pad, (14 * dp).toInt())
            setOnClickListener { onToggleService() }
        }
        val btnParams = LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT,
            LinearLayout.LayoutParams.WRAP_CONTENT,
        ).apply { topMargin = (20 * dp).toInt() }
        root.addView(toggleBtn, btnParams)

        val diagBtn = Button(this).apply {
            text = "Ver captura BLE (diagnóstico)"
            textSize = 14f
            setTextColor(Color.WHITE)
            setBackgroundColor(Color.parseColor("#334155"))
            setPadding(pad, (12 * dp).toInt(), pad, (12 * dp).toInt())
            setOnClickListener { showBleCaptureDialog() }
        }
        root.addView(
            diagBtn,
            LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply { topMargin = (10 * dp).toInt() },
        )

        val scroll = ScrollView(this).apply {
            setBackgroundColor(Color.parseColor("#0B1120"))
            addView(root)
        }
        setContentView(scroll)
        refreshUi()
        // Al girar la pantalla vuelve el mismo enlace, con un código que ya se usó
        if (savedInstanceState == null) handleIncomingIntent(intent)
    }

    override fun onNewIntent(intent: Intent?) {
        super.onNewIntent(intent)
        if (intent != null) handleIncomingIntent(intent)
    }

    override fun onResume() {
        super.onResume()
        handler.post(refreshTick)
    }

    override fun onPause() {
        super.onPause()
        handler.removeCallbacks(refreshTick)
    }

    private fun handleIncomingIntent(intent: Intent) {
        val data = intent.data ?: return
        if (data.scheme == "nivela" && data.host == "pair") {
            // Cualquier página puede abrir este enlace: sin confirmar, podría desviar el nodo a otro servidor
            AlertDialog.Builder(this)
                .setTitle("¿Vincular este nodo?")
                .setMessage("Enviará lo que detecte a:\n${data.getQueryParameter("server").orEmpty()}")
                .setPositiveButton("Vincular") { _, _ ->
                    applyPairUri(data)
                    onRedeemCode()
                }
                .setNegativeButton("Cancelar", null)
                .show()
        }
    }

    private fun applyPairUri(uri: Uri) {
        uri.getQueryParameter("server")?.takeIf { it.isNotBlank() }?.let { serverInput.setText(it) }
        uri.getQueryParameter("code")?.takeIf { it.isNotBlank() }?.let { codeInput.setText(it.trim().uppercase()) }
    }

    private fun onRedeemCode() {
        val raw = codeInput.text.toString().trim()
        if (raw.startsWith("nivela://pair", ignoreCase = true)) {
            applyPairUri(Uri.parse(raw))
        }
        val server = serverInput.text.toString().trim().trimEnd('/')
        val code = codeInput.text.toString().trim().uppercase()
        if (server.isEmpty() || code.length < 4) {
            pairStatusView.text = "Indica la dirección del servidor y el código de 6 letras."
            return
        }
        redeemBtn.isEnabled = false
        pairStatusView.text = "Canjeando código Mesh..."
        io.execute {
            try {
                val conn = (URL("$server/api/nivela/devices/redeem").openConnection() as HttpURLConnection).apply {
                    requestMethod = "POST"
                    connectTimeout = 8_000
                    readTimeout = 10_000
                    doOutput = true
                    setRequestProperty("Content-Type", "application/json")
                }
                val body = JSONObject().put("code", code).toString()
                conn.outputStream.use { it.write(body.toByteArray()) }
                val status = conn.responseCode
                val respText = (if (status in 200..299) conn.inputStream else conn.errorStream)
                    ?.bufferedReader()?.readText().orEmpty()
                conn.disconnect()
                if (status !in 200..299) {
                    handler.post {
                        redeemBtn.isEnabled = true
                        pairStatusView.text = "Código rechazado (HTTP $status). Genera uno nuevo en el admin."
                    }
                    return@execute
                }
                val j = JSONObject(respText)
                val role = j.optString("role")
                val token = j.optString("deviceToken")
                val room = j.optString("room")
                val label = j.optString("label")
                if (role != "mesh-node" || !token.startsWith("niv_dev_")) {
                    handler.post {
                        redeemBtn.isEnabled = true
                        pairStatusView.text = "Ese código no es de Nodo Mesh (rol: $role)."
                    }
                    return@execute
                }
                handler.post {
                    redeemBtn.isEnabled = true
                    tokenInput.setText(token)
                    if (room.isNotBlank()) roomInput.setText(room)
                    if (label.isNotBlank()) nameInput.setText(label)
                    codeInput.setText("")
                    savePrefs()
                    pairStatusView.text = "Token Mesh vinculado correctamente. Ya puedes iniciar el servicio."
                }
            } catch (e: Exception) {
                handler.post {
                    redeemBtn.isEnabled = true
                    pairStatusView.text = "No se pudo conectar al servidor: ${e.message}"
                }
            }
        }
    }

    private fun addField(parent: LinearLayout, label: String, initial: String, inputType: Int, gap: Int): EditText {
        val tv = TextView(this).apply {
            text = label
            textSize = 12f
            setTextColor(Color.parseColor("#CBD5E1"))
            setPadding(0, gap, 0, gap / 3)
        }
        val et = EditText(this).apply {
            setText(initial)
            this.inputType = inputType
            setTextColor(Color.WHITE)
            setHintTextColor(Color.parseColor("#64748B"))
            setBackgroundColor(Color.parseColor("#1E293B"))
            setPadding(gap, gap, gap, gap)
        }
        parent.addView(tv)
        parent.addView(et)
        return et
    }

    private fun savePrefs() {
        prefs.serverUrl = serverInput.text.toString()
        prefs.apiSecret = tokenInput.text.toString()
        prefs.room = roomInput.text.toString()
        prefs.nodeName = nameInput.text.toString()
        prefs.watchSensors = watchInput.text.toString()
    }

    private fun onToggleService() {
        savePrefs()
        if (MeshNodeService.isRunning) {
            prefs.enabled = false
            stopService(Intent(this, MeshNodeService::class.java))
            refreshUi()
            return
        }
        if (!prefs.apiSecret.trim().startsWith("niv_dev_")) {
            pairStatusView.text = "Se requiere un token Mesh (niv_dev_...). Canjea primero un código de Nodo Mesh."
            return
        }
        val missing = requiredPermissions().filter {
            checkSelfPermission(it) != PackageManager.PERMISSION_GRANTED
        }
        if (missing.isNotEmpty()) {
            requestPermissions(missing.toTypedArray(), 1001)
            return
        }
        prefs.enabled = true
        startForegroundService(Intent(this, MeshNodeService::class.java))
        refreshUi()
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == 1001 && grantResults.all { it == PackageManager.PERMISSION_GRANTED }) {
            prefs.enabled = true
            startForegroundService(Intent(this, MeshNodeService::class.java))
            refreshUi()
        }
    }

    private fun requiredPermissions(): List<String> {
        val list = mutableListOf<String>()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            list += Manifest.permission.BLUETOOTH_SCAN
            list += Manifest.permission.BLUETOOTH_CONNECT
        } else {
            list += Manifest.permission.ACCESS_FINE_LOCATION
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            list += Manifest.permission.POST_NOTIFICATIONS
        }
        return list
    }

    private fun showBleCaptureDialog() {
        val lines = MeshNodeService.recentCaptures()
        val body = if (lines.isEmpty()) {
            "Todavía no hay paquetes 0x0059 capturados.\n\nInicia el servicio Mesh y espera 1–2 minutos cerca del sensor."
        } else {
            lines.joinToString("\n")
        }
        AlertDialog.Builder(this)
            .setTitle("Captura BLE (0x0059)")
            .setMessage(body)
            .setPositiveButton("Copiar") { _, _ ->
                val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                cm.setPrimaryClip(ClipData.newPlainText("Nivela BLE capture", body))
                pairStatusView.text = "Captura BLE copiada al portapapeles."
            }
            .setNeutralButton("Limpiar") { _, _ -> MeshNodeService.clearCaptures() }
            .setNegativeButton("Cerrar", null)
            .show()
    }

    private fun refreshUi() {
        val running = MeshNodeService.isRunning
        statusView.text = "Estado: ${MeshNodeService.lastStatus}"
        toggleBtn.text = if (running) "Detener servicio Mesh" else "Iniciar servicio Mesh"
        toggleBtn.setBackgroundColor(
            Color.parseColor(if (running) "#DC2626" else "#0284C7"),
        )
    }
}
