// SPDX-License-Identifier: GPL-3.0-or-later
package dev.dawnt.nivela.alarm

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import dev.dawnt.nivela.Nivela
import tk.glucodata.NivelaBridge

/** El botón «Silenciar» de la notificación, y volver a vigilar tras reiniciar el teléfono o actualizar la app. */
class NivelaReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        when (intent.action) {
            SILENCE -> {
                Nivela.of(context).alarms.run {
                    silence()
                    dismissed()
                }
                NivelaBridge.stopAlarm()
            }
            REPOST -> Nivela.of(context).alarms.remind(silent = true)
            Intent.ACTION_BOOT_COMPLETED, Intent.ACTION_MY_PACKAGE_REPLACED -> NivelaMonitorService.sync(context)
        }
    }

    companion object {
        const val SILENCE = "dev.dawnt.nivela.SILENCE"
        const val REPOST = "dev.dawnt.nivela.REPOST_ALARM"
    }
}
