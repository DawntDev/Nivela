package dev.dawnt.nivela.mesh

import android.Manifest
import android.app.Activity
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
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

class MainActivity : Activity() {
    private lateinit var prefs: MeshPrefs
    private lateinit var statusView: TextView
    private lateinit var toggleBtn: Button
    private lateinit var serverInput: EditText
    private lateinit var secretInput: EditText
    private lateinit var roomInput: EditText
    private lateinit var nameInput: EditText
    private lateinit var watchInput: EditText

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
                text = "Servicio pasivo BLE en segundo plano (sin competir con tu teléfono principal)."
                textSize = 13f
                setTextColor(Color.parseColor("#94A3B8"))
                setPadding(0, (4 * dp).toInt(), 0, (16 * dp).toInt())
            },
        )

        statusView = TextView(this).apply {
            textSize = 14f
            setTextColor(Color.parseColor("#38BDF8"))
            setPadding(0, 0, 0, (16 * dp).toInt())
        }
        root.addView(statusView)

        serverInput = addField(root, "Servidor Nivela", prefs.serverUrl, InputType.TYPE_TEXT_VARIATION_URI, gap)
        secretInput = addField(root, "API Secret", prefs.apiSecret, InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD, gap)
        roomInput = addField(root, "Habitación (ej. Sala, Recámara)", prefs.room, InputType.TYPE_CLASS_TEXT, gap)
        nameInput = addField(root, "Nombre del nodo", prefs.nodeName, InputType.TYPE_CLASS_TEXT, gap)
        watchInput = addField(root, "Sensores extra a vigilar (opcional, ej. x22222PKYVE)", prefs.watchSensors, InputType.TYPE_CLASS_TEXT, gap)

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

        val scroll = ScrollView(this).apply {
            setBackgroundColor(Color.parseColor("#0B1120"))
            addView(root)
        }
        setContentView(scroll)
        refreshUi()
    }

    override fun onResume() {
        super.onResume()
        handler.post(refreshTick)
    }

    override fun onPause() {
        super.onPause()
        handler.removeCallbacks(refreshTick)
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
        prefs.apiSecret = secretInput.text.toString()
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

    private fun refreshUi() {
        val running = MeshNodeService.isRunning
        statusView.text = "Estado: ${MeshNodeService.lastStatus}"
        toggleBtn.text = if (running) "Detener servicio Mesh" else "Iniciar servicio Mesh"
        toggleBtn.setBackgroundColor(
            Color.parseColor(if (running) "#DC2626" else "#0284C7"),
        )
    }
}
