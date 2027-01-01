// SPDX-License-Identifier: GPL-3.0-or-later
package dev.dawnt.nivela.data

import android.content.Context
import android.util.Log
import androidx.core.content.edit
import com.google.android.gms.wearable.DataItem
import com.google.android.gms.wearable.Wearable
import dev.dawnt.nivela.domain.DiaryEvent
import dev.dawnt.nivela.domain.EventKind
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.tasks.await
import org.json.JSONObject

/** Un registro del reloj, o null si no se entiende. Sin cantidad no hay registro: el reloj siempre la manda. */
internal fun watchEvent(text: String, nowMs: Long): DiaryEvent? = runCatching {
    val e = JSONObject(text)
    val kind = EventKind.entries.first { it.name == e.getString("kind") }
    val amount = e.getDouble("amount")
    require(kind in setOf(EventKind.Carbs, EventKind.Insulin, EventKind.Exercise) && amount in 0.0..5_000.0) // Un alimento puede no tener carbohidratos
    // Con la hora del reloj adelantada, el registro caería en el futuro
    DiaryEvent(e.getString("id").also { require(it.isNotBlank()) }, minOf(e.getLong("time"), nowMs), kind, amount, e.optString("name").ifBlank { null })
}.getOrNull()

/**
 * Lo que se registra o se deshace en el reloj. Cada registro espera allí hasta que este teléfono contesta que lo
 * tiene; si la respuesta se pierde, vuelve a llegar, y por eso se recuerda cuáles ya se atendieron.
 */
class WatchDiary(
    private val context: Context,
    private val events: EventStore,
    private val onAdd: (DiaryEvent) -> Unit,
    private val onRemove: (String) -> Unit,
) {
    private val prefs = context.getSharedPreferences("nivela.watch", Context.MODE_PRIVATE)
    private val one = Mutex()

    /** Cierto si ya está atendido y el reloj puede olvidarlo. */
    suspend fun take(path: String, text: String, nowMs: Long = System.currentTimeMillis()): Boolean = one.withLock {
        events.complete() // Antes de leer el archivo no se sabe qué hay que borrar
        val done = prefs.getString("done", "").orEmpty().split(' ').filter { it.isNotEmpty() }
        val id = when {
            path.startsWith(WatchPaths.LOG + "/") -> {
                val event = watchEvent(text, nowMs)
                if (event == null) Log.e("Nivela", "log from the watch not understood")
                else if (event.id !in done) {
                    events.add(event)
                    onAdd(event)
                }
                event?.id
            }
            path.startsWith(WatchPaths.UNLOG + "/") -> text.also {
                events.remove(it)
                onRemove(it)
            }
            else -> return false
        }
        if (id != null && id !in done) prefs.edit(commit = true) { putString("done", (done + id).takeLast(REMEMBERED).joinToString(" ")) }
        true
    }

    suspend fun take(item: DataItem) {
        val path = item.uri.path ?: return
        val node = item.uri.host ?: return
        if (!take(path, item.data?.decodeToString().orEmpty())) return
        runCatching { Wearable.getMessageClient(context).sendMessage(node, WatchPaths.LOGGED, path.toByteArray()).await() }
            .onFailure { Log.w("Nivela", "the watch does not know its log arrived: ${it.message}") }
    }

    /** Los que llegaron mientras la app no estaba, o cuya respuesta se perdió. */
    suspend fun catchUp() {
        runCatching {
            val buffer = Wearable.getDataClient(context).dataItems.await()
            val items = try { buffer.map { it.freeze() } } finally { buffer.release() }
            // Primero los registros: deshacer uno que aún no está no haría nada
            for (item in items.sortedBy { it.uri.path }) take(item)
        }.onFailure { Log.w("Nivela", "watch not reached: ${it.message}") }
    }

    private companion object {
        const val REMEMBERED = 200
    }
}
