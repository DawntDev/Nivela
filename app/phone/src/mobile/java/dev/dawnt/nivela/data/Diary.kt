// SPDX-License-Identifier: GPL-3.0-or-later
package dev.dawnt.nivela.data

import android.content.Context
import androidx.core.content.edit
import dev.dawnt.nivela.domain.DiaryEvent
import dev.dawnt.nivela.domain.EventKind
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

/** Lo que cambió en el servidor. [nowMs] es su hora: desde ahí se pregunta la próxima vez. */
class DiaryChanges(val nowMs: Long, val changed: List<DiaryEvent>, val deleted: List<String>)

/** Lo de este teléfono manda sobre la copia del servidor; lo borrado no vuelve aunque el servidor aún lo tenga. */
internal fun diaryOf(mine: List<DiaryEvent>, home: List<DiaryEvent>, gone: Set<String>): List<DiaryEvent> =
    (mine + home).distinctBy { it.id }.filter { it.id !in gone }.sortedBy { it.timeMs }

/**
 * El diario: lo que guarda este teléfono y lo que solo tiene el servidor de casa. Todo lo que la persona registra,
 * corrige o borra pasa por aquí y se manda al servidor en el mismo orden.
 */
class Diary(
    context: Context,
    private val scope: CoroutineScope,
    private val store: EventStore,
    /** Los registros que trae el servidor. */
    private val home: StateFlow<List<DiaryEvent>>,
    /** Para enseñar lo registrado en otro sitio. */
    private val learn: (List<DiaryEvent>) -> Unit,
    private val server: NivelaServer,
    private val config: () -> ServerConfig?,
    private val clock: () -> Long = System::currentTimeMillis,
) {
    private val prefs = context.getSharedPreferences("nivela.diary", Context.MODE_PRIVATE)
    private val gone = MutableStateFlow(read("gone"))

    /** Borrados que el servidor aún no sabe. */
    private val unsent = MutableStateFlow(read("unsent"))

    /** Guardados que el servidor aún no tiene. */
    private val unsaved = MutableStateFlow(read("unsaved"))

    /** Cuándo se tocó aquí cada registro: una respuesta del servidor pedida antes no puede pisarlo. */
    private val touched = ConcurrentHashMap<String, Long>()
    /** Lo de otros sitios no se guarda aquí: al abrir la app se vuelve a pedir lo de la última semana. */
    @Volatile
    private var caughtUp = false
    private val outbox = Channel<suspend (ServerConfig) -> Unit>(Channel.UNLIMITED)

    val events: Flow<List<DiaryEvent>> = combine(store.events, home, gone, ::diaryOf)
    fun all(): List<DiaryEvent> = diaryOf(store.events.value, home.value, gone.value)
    fun isGone(id: String) = id in gone.value

    init {
        scope.launch(Dispatchers.IO) { for (send in outbox) config()?.let { runCatching { send(it) } } }
    }

    fun add(kind: EventKind, amount: Double?, name: String?, timeMs: Long?): DiaryEvent =
        DiaryEvent(UUID.randomUUID().toString(), minOf(timeMs ?: clock(), clock()), kind, amount, name).also(::save)

    /** Uno nuevo, uno corregido o uno borrado que se recupera. */
    fun save(event: DiaryEvent) {
        val partner = partnerOf(event.id)
        touch(event.id)
        gone.update { it - event.id }
        unsent.update { it - event.id }
        // Sin servidor no hay a quién debérselo
        if (config() != null) unsaved.update { it + event.id }
        keep()
        store.add(event)
        outbox.trySend {
            push(it, event)
            if (partner != null) server.pushEvent(it, partner)
            touch(event.id)
        }
    }

    fun remove(id: String) {
        val partner = partnerOf(id)
        touch(id)
        gone.update { (it + id).toList().takeLast(REMEMBERED).toSet() }
        unsent.update { it + id }
        unsaved.update { it - id }
        keep()
        store.remove(id)
        outbox.trySend {
            erase(it, id)
            if (partner != null) server.pushEvent(it, partner)
        }
    }

    /** Lo que se cambió o se borró en la web o en otro teléfono. Solo toca lo que este teléfono también tiene. */
    suspend fun pull(from: ServerConfig) {
        if (from != config()) return // El servidor de este mismo teléfono ya enseña este diario
        store.complete()
        for (id in unsent.value) erase(from, id)
        for (id in unsaved.value) store.events.value.firstOrNull { it.id == id }?.let { push(from, it) }
        val since = prefs.getLong("since", 0).takeIf { it > 0 && prefs.getString("server", null) == from.url }
            ?.let { if (caughtUp) it else maxOf(1, it - WEEK_MS) }
        val asked = clock()
        val news = server.diaryChanges(from, since)
        fun settled(id: String) = (touched[id] ?: 0) < asked - SETTLE_MS && id !in unsent.value && id !in unsaved.value
        val mine = store.events.value.associateBy { it.id }
        for (event in news.changed) {
            val old = mine[event.id]
            if (old != null && settled(event.id) && !old.same(event)) store.add(event)
        }
        learn(news.changed.filter { settled(it.id) })
        val deleted = news.deleted.filter(::settled)
        if (deleted.isNotEmpty()) {
            gone.update { (it + deleted).toList().takeLast(REMEMBERED).toSet() }
            deleted.filter(mine::containsKey).forEach(store::remove)
        }
        // Recuperado en otro sitio después de borrarlo
        gone.update { it - news.changed.map(DiaryEvent::id).filter(::settled).toSet() }
        keep()
        caughtUp = true
        prefs.edit { putLong("since", news.nowMs).putString("server", from.url) }
    }

    private suspend fun push(to: ServerConfig, event: DiaryEvent) {
        server.pushEvent(to, event)
        unsaved.update { it - event.id }
        keep()
    }

    private suspend fun erase(from: ServerConfig, id: String) {
        try {
            server.deleteEvent(from, id)
        } catch (e: ServerException) {
            if (e.problem != ServerProblem.NotNivela) return // 404: allí no estaba
        }
        unsent.update { it - id }
        keep()
    }

    /**
     * Otras apps guardan la comida y su insulina juntas, y aquí son dos (`parseEvents`). Al tocar una, la otra se manda
     * aparte para que no se pierda con ella.
     */
    private fun partnerOf(id: String): DiaryEvent? {
        val other = if (id.endsWith(WITH_INSULIN)) id.removeSuffix(WITH_INSULIN) else id + WITH_INSULIN
        return all().firstOrNull { it.id == other }
    }

    private fun touch(id: String) {
        touched[id] = clock()
    }

    private fun read(key: String): Set<String> = prefs.getString(key, null)?.split('\n')?.filter(String::isNotEmpty)?.toSet().orEmpty()
    private fun keep() = prefs.edit { putString("gone", gone.value.joinToString("\n"))
        .putString("unsent", unsent.value.joinToString("\n")).putString("unsaved", unsaved.value.joinToString("\n")) }

    private companion object {
        const val REMEMBERED = 500
        const val WEEK_MS = 7 * 86_400_000L
        const val SETTLE_MS = 30_000L
    }
}

/** El segundo registro de los que traen comida e insulina juntas. */
internal const val WITH_INSULIN = "-insulin"

/** El servidor guarda los minutos enteros y las notas sin espacios: eso no es un cambio. */
private fun DiaryEvent.same(other: DiaryEvent) = kind == other.kind && timeMs == other.timeMs && name?.trim().orEmpty() == other.name.orEmpty() &&
    (amount == other.amount || amount != null && other.amount != null && Math.abs(amount - other.amount) < if (kind == EventKind.Exercise) 1.0 else 0.001) ||
    // Sin carbohidratos, el servidor lo devuelve como una nota
    amount == 0.0 && other.kind == EventKind.Note
