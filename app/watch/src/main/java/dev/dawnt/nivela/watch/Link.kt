// SPDX-License-Identifier: GPL-3.0-or-later
package dev.dawnt.nivela.watch

import android.annotation.SuppressLint
import android.content.Context
import android.util.Log
import androidx.core.content.edit
import com.google.android.gms.wearable.DataEvent
import com.google.android.gms.wearable.DataEventBuffer
import com.google.android.gms.wearable.MessageEvent
import com.google.android.gms.wearable.Wearable
import com.google.android.gms.wearable.WearableListenerService
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.tasks.await
import org.json.JSONObject
import kotlin.concurrent.thread

/** Las rutas de `WatchPaths` en el teléfono. */
object Paths {
    const val GLUCOSE = "/nivela/glucose"
    const val ALARM = "/nivela/alarm"
    const val FOODS = "/nivela/foods"
    const val EVENTS = "/nivela/events"
    const val SILENCE = "/nivela/silence"
    const val LOG = "/nivela/log"
    const val UNLOG = "/nivela/unlog"
    const val LOGGED = "/nivela/ok"
}

/** Lo último que llegó del teléfono. Se guarda en disco: al abrir la app se ve sin esperar. */
class Store private constructor(context: Context) {
    private val prefs = context.getSharedPreferences("nivela", Context.MODE_PRIVATE)
    private val last = MutableStateFlow(prefs.getString("reading", null)?.let(::readingOrNull))
    val reading: StateFlow<Reading?> = last.asStateFlow()

    private val library = MutableStateFlow(emptyList<Food>())

    /** Lo que se puede comer: primero lo de la persona. */
    val foods: StateFlow<List<Food>> = library.asStateFlow()

    // Lo registrado: lo que dice el teléfono, lo de aquí que aún no tiene y lo deshecho aquí
    private var onPhone = prefs.getString("events", null)?.let(::eventsOrNull).orEmpty()
    private var mine = emptyList<Logged>()
    private var undone = emptySet<String>()
    private val all = MutableStateFlow(onPhone)
    val logged: StateFlow<List<Logged>> = all.asStateFlow()

    init {
        // Son más de cien: leerlas aquí retrasaría la primera pantalla
        thread {
            val saved = prefs.getString("foods", null)?.let(::foodsOrNull)
            if (saved != null) library.compareAndSet(emptyList(), saved) // Si ya llegó otra lista, esa es la buena
        }
    }

    // Cada sitio de una esfera que enseña el aro, por su número
    private var slots = prefs.getStringSet("ring_slots", null).orEmpty().toSet()
    private val worn = MutableStateFlow(slots.isNotEmpty())

    /** Cierto si la esfera puesta enseña el aro. */
    val ringWorn: StateFlow<Boolean> = worn.asStateFlow()

    @Synchronized
    fun wear(slot: Int, on: Boolean) {
        val new = if (on) slots + slot.toString() else slots - slot.toString()
        if (new == slots) return
        slots = new
        prefs.edit { putStringSet("ring_slots", new) }
        worn.value = new.isNotEmpty()
    }

    private val ringing = MutableStateFlow<Alarm?>(null)
    val alarm: StateFlow<Alarm?> = ringing.asStateFlow()

    /** La última que se silenció desde aquí: si el teléfono tarda en enterarse, no vuelve a vibrar. */
    var silencedId: Long = prefs.getLong("silenced", 0)
        private set

    fun take(text: String) {
        val new = readingOrNull(text) ?: return
        prefs.edit { putString("reading", text) }
        last.value = new
    }

    fun takeFoods(text: String) {
        library.value = foodsOrNull(text) ?: return
        prefs.edit { putString("foods", text) }
    }

    @Synchronized
    fun takeEvents(text: String) {
        onPhone = eventsOrNull(text) ?: return
        mine = mine.filter { own -> onPhone.none { it.id == own.id } }
        prefs.edit { putString("events", text) }
        all.value = merged(onPhone, mine, undone)
    }

    /** Recién registrado aquí, o esperando al teléfono desde antes. */
    @Synchronized
    fun jot(new: Logged) {
        if (onPhone.none { it.id == new.id }) mine = mine.filter { it.id != new.id } + new
        all.value = merged(onPhone, mine, undone)
    }

    @Synchronized
    fun strike(id: String) {
        undone = undone + id
        all.value = merged(onPhone, mine, undone)
    }

    fun ring(alarm: Alarm?) {
        ringing.value = alarm
    }

    fun silenced(alarm: Alarm) {
        silencedId = alarm.id
        prefs.edit { putLong("silenced", alarm.id) }
        ringing.value = null
    }

    private fun eventsOrNull(text: String) = runCatching { parseEvents(text) }.onFailure { Log.e(TAG, "events not understood", it) }.getOrNull()
    private fun foodsOrNull(text: String) = runCatching { parseFoods(text) }.onFailure { Log.e(TAG, "foods not understood", it) }.getOrNull()
    private fun readingOrNull(text: String) = runCatching { parseReading(text) }.onFailure { Log.e(TAG, "reading not understood", it) }.getOrNull()

    companion object {
        @SuppressLint("StaticFieldLeak") // El contexto de la aplicación
        private var one: Store? = null
        fun of(context: Context): Store = synchronized(this) { one ?: Store(context.applicationContext).also { one = it } }
    }
}

const val TAG = "NivelaWatch"

/** Recibe del teléfono con la app cerrada. Lo llama Play Services. */
class LinkService : WearableListenerService() {
    /** El teléfono ya guardó un registro. Llega en un hilo aparte y el servicio puede morir al volver: se espera. */
    override fun onMessageReceived(event: MessageEvent) {
        if (event.path == Paths.LOGGED) runBlocking { Logbook.confirm(applicationContext, event.data.decodeToString()) }
    }

    override fun onDataChanged(events: DataEventBuffer) {
        for (event in events) {
            if (event.type != DataEvent.TYPE_CHANGED) continue
            val text = event.dataItem.data?.decodeToString() ?: continue
            when (event.dataItem.uri.path) {
                Paths.GLUCOSE -> Store.of(this).run {
                    take(text)
                    reading.value?.let { FaceUpdates.onReading(applicationContext, it) }
                }
                Paths.FOODS -> Store.of(this).takeFoods(text)
                Paths.EVENTS -> Store.of(this).takeEvents(text)
                Paths.ALARM -> runCatching { parseAlarm(text) }
                    .onSuccess { Ringer.onAlarm(this, it) }
                    .onFailure { Log.e(TAG, "alarm not understood", it) }
            }
        }
    }
}

/** Busca lo último que mandó el teléfono, por si llegó antes de instalar la app. */
suspend fun catchUp(context: Context) = runCatching {
    val items = Wearable.getDataClient(context).dataItems.await()
    try {
        items.firstOrNull { it.uri.path == Paths.GLUCOSE }?.data?.decodeToString()?.let(Store.of(context)::take)
        items.firstOrNull { it.uri.path == Paths.FOODS }?.data?.decodeToString()?.let(Store.of(context)::takeFoods)
        items.firstOrNull { it.uri.path == Paths.EVENTS }?.data?.decodeToString()?.let(Store.of(context)::takeEvents)
        // Lo de aquí que el teléfono aún no contestó
        for (item in items) {
            val path = item.uri.path.orEmpty()
            val text = item.data?.decodeToString() ?: continue
            if (path.startsWith("${Paths.LOG}/")) parseLogged(JSONObject(text))?.let(Store.of(context)::jot)
            if (path.startsWith("${Paths.UNLOG}/")) Store.of(context).strike(text)
        }
    } finally {
        items.release()
    }
}.onFailure { Log.w(TAG, "nothing from the phone: ${it.message}") }

/** Cierto si el teléfono recibió la orden. */
suspend fun silenceOnPhone(context: Context, alarm: Alarm): Boolean = runCatching {
    Wearable.getNodeClient(context).connectedNodes.await().count { node ->
        runCatching { Wearable.getMessageClient(context).sendMessage(node.id, Paths.SILENCE, alarm.kind.name.toByteArray()).await() }.isSuccess
    } > 0
}.getOrDefault(false)
