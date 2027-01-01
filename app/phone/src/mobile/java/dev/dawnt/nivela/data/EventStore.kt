// SPDX-License-Identifier: GPL-3.0-or-later
package dev.dawnt.nivela.data

import android.util.AtomicFile
import android.util.Log
import dev.dawnt.nivela.domain.DiaryEvent
import dev.dawnt.nivela.domain.EventKind
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.UUID

/** Lo que se registra con el botón +. Vive en este teléfono, en un archivo propio y no en el del motor. */
class EventStore(file: File, private val scope: CoroutineScope) {
    private val file = AtomicFile(file)
    private val state = MutableStateFlow<List<DiaryEvent>>(emptyList())
    private val writing = Mutex()
    private val damaged = File(file.path + ".damaged")
    private val readWell = CompletableDeferred<Boolean>()
    val events: StateFlow<List<DiaryEvent>> = state.asStateFlow()

    init {
        // Bajo el candado: una escritura temprana no puede pisar lo que aún no se ha leído
        scope.launch(Dispatchers.IO) {
            writing.withLock {
                val saved = read()
                state.update { (saved + it).distinctBy(DiaryEvent::id).sortedBy(DiaryEvent::timeMs) }
                readWell.complete(!damaged.exists())
            }
        }
    }

    /** Espera a que se lea lo guardado. Falso si alguna vez se dañó: lo que falte no es que se haya borrado. */
    suspend fun complete(): Boolean = readWell.await()

    fun add(kind: EventKind, amount: Double?, name: String?, timeMs: Long = System.currentTimeMillis()): DiaryEvent =
        DiaryEvent(UUID.randomUUID().toString(), timeMs, kind, amount, name).also(::add)

    fun add(event: DiaryEvent) {
        state.update { (it + event).sortedBy(DiaryEvent::timeMs) }
        save()
    }

    fun remove(id: String) {
        state.update { events -> events.filterNot { it.id == id } }
        save()
    }

    private fun save() {
        scope.launch(Dispatchers.IO) {
            writing.withLock {
                val out = file.startWrite()
                try {
                    out.write(encode(state.value).toByteArray())
                    file.finishWrite(out)
                } catch (e: Exception) {
                    file.failWrite(out)
                    Log.e("Nivela", "events not saved", e)
                }
            }
        }
    }

    private fun read(): List<DiaryEvent> {
        if (!file.baseFile.exists()) return emptyList()
        return try {
            decode(file.readFully().decodeToString())
        } catch (e: Exception) {
            // Se aparta en vez de sobrescribirlo: puede recuperarse a mano
            file.baseFile.renameTo(damaged)
            Log.e("Nivela", "events file is damaged", e)
            emptyList()
        }
    }
}

internal fun encode(events: List<DiaryEvent>): String = JSONArray().apply {
    for (e in events) put(
        JSONObject().put("id", e.id).put("time", e.timeMs).put("kind", e.kind.name).putOpt("amount", e.amount).putOpt("name", e.name),
    )
}.toString()

internal fun decode(text: String): List<DiaryEvent> = JSONArray(text).let { array ->
    List(array.length()) { i ->
        val e = array.getJSONObject(i)
        DiaryEvent(
            e.getString("id"), e.getLong("time"),
            EventKind.entries.firstOrNull { it.name == e.getString("kind") } ?: EventKind.Note,
            if (e.has("amount")) e.getDouble("amount") else null,
            if (e.has("name")) e.getString("name") else null,
        )
    }
}
