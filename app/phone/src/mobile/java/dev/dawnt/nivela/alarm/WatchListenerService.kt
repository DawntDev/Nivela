// SPDX-License-Identifier: GPL-3.0-or-later
package dev.dawnt.nivela.alarm

import android.os.Handler
import android.os.Looper
import com.google.android.gms.wearable.DataEvent
import com.google.android.gms.wearable.DataEventBuffer
import com.google.android.gms.wearable.MessageEvent
import com.google.android.gms.wearable.WearableListenerService
import dev.dawnt.nivela.Nivela
import dev.dawnt.nivela.data.WatchPaths
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking

/** Lo que se hace desde el reloj: silenciar y registrar. */
class WatchListenerService : WearableListenerService() {
    /** Registros. El servicio puede morir al volver, así que se espera a guardarlos. */
    override fun onDataChanged(changes: DataEventBuffer) {
        val items = changes.filter { it.type == DataEvent.TYPE_CHANGED }.map { it.dataItem.freeze() }
            .filter { it.uri.path.orEmpty().run { startsWith(WatchPaths.LOG + "/") || startsWith(WatchPaths.UNLOG + "/") } }
        if (items.isEmpty()) return
        runBlocking(Dispatchers.Main.immediate) { for (item in items) Nivela.of(this@WatchListenerService).watchDiary.take(item) }
    }

    /** Solo calla la alarma que el reloj estaba enseñando, no otra que empezara después. */
    override fun onMessageReceived(event: MessageEvent) {
        if (event.path != WatchPaths.SILENCE) return
        val kind = event.data.decodeToString()
        // Los mensajes llegan en otro hilo y las alarmas viven en el principal
        Handler(Looper.getMainLooper()).post {
            Nivela.of(this).alarms.run {
                if ((state.value as? AlarmState.Ringing)?.alarm?.kind?.name != kind) return@run
                silence()
                dismissed()
            }
        }
    }
}
