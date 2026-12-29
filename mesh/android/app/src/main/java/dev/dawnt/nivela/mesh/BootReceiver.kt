package dev.dawnt.nivela.mesh

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent

class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action == Intent.ACTION_BOOT_COMPLETED) {
            val prefs = MeshPrefs(context)
            if (prefs.enabled && prefs.serverUrl.isNotBlank()) {
                context.startForegroundService(Intent(context, MeshNodeService::class.java))
            }
        }
    }
}
