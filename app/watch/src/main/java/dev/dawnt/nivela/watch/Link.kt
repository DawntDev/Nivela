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
import kotlin.concurrent.thread

/** Las rutas de `WatchPaths` en el teléfono. */
object Paths {
    const val GLUCOSE = "/nivela/glucose"
    const val ALARM = "/nivela/alarm"
    const val FOODS = "/nivela/foods"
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

    init {
        // Son más de cien: leerlas aquí retrasaría la primera pantalla
        thread {
            val saved = prefs.getString("foods", null)?.let(::foodsOrNull)
            if (saved != null) library.compareAndSet(emptyList(), saved) // Si ya llegó otra lista, esa es la buena
        }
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

    fun ring(alarm: Alarm?) {
        ringing.value = alarm
    }

    fun silenced(alarm: Alarm) {
        silencedId = alarm.id
        prefs.edit { putLong("silenced", alarm.id) }
        ringing.value = null
    }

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
