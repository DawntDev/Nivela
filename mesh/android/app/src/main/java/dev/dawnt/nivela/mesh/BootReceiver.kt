package dev.dawnt.nivela.mesh

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent

class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        // Al actualizar la app Android detiene el servicio, igual que al reiniciar
        if (intent.action == Intent.ACTION_BOOT_COMPLETED || intent.action == Intent.ACTION_MY_PACKAGE_REPLACED) {
            val prefs = MeshPrefs(context)
            if (prefs.enabled && prefs.serverUrl.isNotBlank()) {
                context.startForegroundService(Intent(context, MeshNodeService::class.java))
            }
        }
    }
}
