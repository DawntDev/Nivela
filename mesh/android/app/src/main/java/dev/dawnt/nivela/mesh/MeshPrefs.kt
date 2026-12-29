package dev.dawnt.nivela.mesh

import android.content.Context
import android.os.Build
import java.util.Locale

class MeshPrefs(context: Context) {
    private val prefs = context.getSharedPreferences("nivela_mesh_node", Context.MODE_PRIVATE)

    var serverUrl: String
        get() = prefs.getString("server_url", "https://nivela.dawnt-lab.dev") ?: "https://nivela.dawnt-lab.dev"
        set(value) = prefs.edit().putString("server_url", value.trim().trimEnd('/')).apply()

    var apiSecret: String
        get() = prefs.getString("api_secret", "") ?: ""
        set(value) = prefs.edit().putString("api_secret", value.trim()).apply()

    var nodeId: String
        get() = prefs.getString("node_id", defaultNodeId()) ?: defaultNodeId()
        set(value) = prefs.edit().putString("node_id", sanitize(value.ifBlank { defaultNodeId() })).apply()

    var nodeName: String
        get() = prefs.getString("node_name", Build.MODEL ?: "Android Mesh") ?: "Android Mesh"
        set(value) = prefs.edit().putString("node_name", value.trim().ifBlank { Build.MODEL ?: "Android Mesh" }).apply()

    var room: String
        get() = prefs.getString("room", "") ?: ""
        set(value) = prefs.edit().putString("room", value.trim()).apply()

    var watchSensors: String
        get() = prefs.getString("watch_sensors", "") ?: ""
        set(value) = prefs.edit().putString("watch_sensors", value.trim()).apply()

    var enabled: Boolean
        get() = prefs.getBoolean("enabled", false)
        set(value) = prefs.edit().putBoolean("enabled", value).apply()

    fun watchList(): List<String> =
        watchSensors.split(',').map { it.trim() }.filter { it.isNotEmpty() }

    private fun defaultNodeId(): String = sanitize("android-${Build.MODEL}")

    private fun sanitize(raw: String): String =
        raw.lowercase(Locale.US).replace(Regex("[^a-z0-9\\-_]"), "-").replace(Regex("-+"), "-").trim('-')
}
