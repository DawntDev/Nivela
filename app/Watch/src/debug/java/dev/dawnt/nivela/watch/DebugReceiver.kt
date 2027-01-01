// SPDX-License-Identifier: GPL-3.0-or-later
package dev.dawnt.nivela.watch

import android.app.AlarmManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.SystemClock
import android.util.Base64
import androidx.core.content.getSystemService
import com.google.android.gms.wearable.PutDataRequest
import com.google.android.gms.wearable.Wearable
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.tasks.await
import kotlin.concurrent.thread

/**
 * Solo en la versión de pruebas: hace de teléfono en un emulador sin emparejar. El dato entra por Play Services y
 * llega a [LinkService] como el de verdad. Con `--el wait` (ms) llega más tarde y sin los permisos de adb.
 *
 * `adb shell am broadcast -n com.dawnt.nivela/dev.dawnt.nivela.watch.DebugReceiver --es path /nivela/glucose --es b64 …`
 */
class DebugReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        // `--ez ok true`: contesta como el teléfono a todo lo registrado
        if (intent.getBooleanExtra("ok", false)) {
            val hold = goAsync()
            thread {
                runBlocking {
                    val items = Wearable.getDataClient(context).dataItems.await()
                    val paths = items.mapNotNull { it.uri.path }
                    items.release()
                    for (path in paths) Logbook.confirm(context, path)
                }
                hold.finish()
            }
            return
        }
        val path = intent.getStringExtra("path") ?: return
        val data = Base64.decode(intent.getStringExtra("b64") ?: return, Base64.DEFAULT)
        val wait = intent.getLongExtra("wait", 0)
        if (wait > 0) {
            // Lo que adb lanza puede abrir pantallas; lo que lanza la propia app, no. Por eso se vuelve a llamar sola
            val again = PendingIntent.getBroadcast(
                context, 9, Intent(intent).putExtra("wait", 0L), PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
            )
            context.getSystemService<AlarmManager>()?.setAndAllowWhileIdle(AlarmManager.ELAPSED_REALTIME_WAKEUP, SystemClock.elapsedRealtime() + wait, again)
            return
        }
        val hold = goAsync()
        thread {
            Wearable.getDataClient(context).putDataItem(PutDataRequest.create(path).setData(data).setUrgent())
                .addOnCompleteListener { hold.finish() }
        }
    }
}
