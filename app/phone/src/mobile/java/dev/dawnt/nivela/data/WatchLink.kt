// SPDX-License-Identifier: GPL-3.0-or-later
package dev.dawnt.nivela.data

import android.content.Context
import android.util.Log
import com.google.android.gms.wearable.PutDataRequest
import com.google.android.gms.wearable.Wearable
import dev.dawnt.nivela.alarm.AlarmState
import dev.dawnt.nivela.domain.AlarmKind
import dev.dawnt.nivela.domain.DiaryEvent
import dev.dawnt.nivela.domain.EventKind
import dev.dawnt.nivela.domain.Food
import dev.dawnt.nivela.domain.FoodOrigin
import dev.dawnt.nivela.domain.PersonalForecast
import dev.dawnt.nivela.domain.between
import dev.dawnt.nivela.domain.computeStats
import dev.dawnt.nivela.domain.freshForecast
import dev.dawnt.nivela.domain.plainText
import dev.dawnt.nivela.domain.recentDays
import dev.dawnt.nivela.domain.recentDelta
import dev.dawnt.nivela.domain.trendOf
import dev.dawnt.nivela.domain.zoneShares
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.tasks.await
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import kotlin.math.roundToInt

/** Las rutas que entiende app/watch. Si cambian aquí, cambian en su Link.kt. */
object WatchPaths {
    const val GLUCOSE = "/nivela/glucose"
    const val ALARM = "/nivela/alarm"
    const val SILENCE = "/nivela/silence"
    const val FOODS = "/nivela/foods"
    const val EVENTS = "/nivela/events"

    /** Un registro del reloj, uno por ruta; [UNLOG] lo deshace y con [LOGGED] se contesta que ya está. */
    const val LOG = "/nivela/log"
    const val UNLOG = "/nivela/unlog"
    const val LOGGED = "/nivela/ok"
}

/** Un día de curva y de registros: lo que la gráfica del reloj enseña como mucho. */
private const val CHART_MS = 24 * 3_600_000L
private const val STEP_MS = 5 * 60_000L

/**
 * Lo que el reloj necesita para enseñar la última lectura y su gráfica; null si no hay ninguna. La curva va cada
 * 5 minutos, igual que se dibuja en el teléfono: así cada envío pesa unos 3 KB.
 */
internal fun watchReading(snapshot: GlucoseSnapshot, settings: Settings, nowMs: Long, personal: PersonalForecast? = null): String? {
    val last = snapshot.readings.lastOrNull() ?: return null
    val curve = snapshot.readings.asSequence()
        .filter { it !== last && last.timeMs - it.timeMs <= CHART_MS }
        .groupBy { it.timeMs / STEP_MS }.values
        .map { near -> near.map { last.timeMs - it.timeMs }.average() to near.map { it.mgdl }.average() }
    // Desde la medianoche del día de la última lectura, como en la pestaña Hoy
    val today = recentDays(last.timeMs, 1).single()
    val day = computeStats(snapshot.readings.between(today.fromMs, last.timeMs), settings.range)
    return JSONObject()
        .put("at", last.timeMs)
        .put("mgdl", last.mgdl)
        .putOpt("delta", recentDelta(snapshot.readings))
        .put("trend", trendOf(snapshot.mgdlPerMinute).name)
        .put("unit", snapshot.unit.name)
        .put("low", settings.range.low)
        .put("high", settings.range.high)
        .put("ago", JSONArray(curve.map { (it.first / 60_000).roundToInt() }))
        .put("values", JSONArray(curve.map { it.second.roundToInt() }))
        .put("next", JSONArray(if (settings.forecast) freshForecast(snapshot.readings, nowMs, personal).filter { it.line }.map { it.mgdl.roundToInt() } else emptyList<Int>()))
        .putOpt("day", day?.let { d ->
            JSONObject().put("zones", JSONArray(zoneShares(d).map { it.whole }))
                .put("min", d.minMgdl.roundToInt()).put("mean", d.averageMgdl.roundToInt()).put("max", d.maxMgdl.roundToInt())
        })
        .toString()
}

/** Comida, insulina y ejercicio del último día, para las marcas de la gráfica. Con su id: el reloj sabe cuáles registró él. */
internal fun watchEvents(events: List<DiaryEvent>, nowMs: Long): String =
    JSONObject().put("events", JSONArray(
        events.filter { it.kind in WATCH_KINDS && nowMs - it.timeMs < CHART_MS }.takeLast(EVENTS_ON_WATCH).map { e ->
            JSONObject().put("id", e.id).put("time", e.timeMs).put("kind", e.kind.name).putOpt("amount", e.amount).putOpt("name", e.name?.take(80))
        },
    )).toString()

private val WATCH_KINDS = setOf(EventKind.Carbs, EventKind.Insulin, EventKind.Exercise)
private const val EVENTS_ON_WATCH = 60

/** @param id la misma mientras suena la misma alarma: con otra, el reloj vuelve a vibrar */
internal fun watchAlarm(state: AlarmState, id: Long, pauseMinutes: Int = 15): String {
    val alarm = (state as? AlarmState.Ringing)?.alarm ?: return JSONObject().put("ringing", false).toString()
    return JSONObject()
        .put("ringing", true)
        .put("id", id)
        // El reloj no distingue entre alta y muy alta: enseña la cifra
        .put("kind", (if (alarm.kind == AlarmKind.Elevated) AlarmKind.High else alarm.kind).name)
        .put("at", alarm.readingMs)
        .put("mgdl", alarm.mgdl)
        .putOpt("delta", alarm.deltaMgdl)
        .put("trend", alarm.trend.name)
        .put("unit", alarm.unit.name)
        .putOpt("predicted", alarm.predictedMgdl)
        // Solo si al silenciarla no descansa los 15 minutos de siempre
        .putOpt("pause", pauseMinutes.takeIf { alarm.kind == AlarmKind.Elevated })
        .put("test", alarm.test)
        .toString()
}

/** Un dato entre el teléfono y el reloj no puede pasar de 100 KB. */
private const val FOODS_ON_WATCH = 700

/**
 * La lista de comidas del reloj. Por delante, lo que la persona usa: favoritos, los suyos y los que ya registró, del
 * más reciente al más antiguo. Después, todos los alimentos sencillos. Un producto de tienda solo va si se usa: el
 * catálogo descargado puede traer miles.
 */
internal fun watchFoods(foods: List<Food>, events: List<DiaryEvent>): String {
    // En el diario el nombre lleva detrás la cantidad: «Arroz (1 × 150 g)»
    val eaten = HashMap<String, Int>()
    events.asReversed().forEach { e -> if (e.kind == EventKind.Carbs && e.name != null) eaten.putIfAbsent(e.name.substringBeforeLast(" ("), eaten.size) }
    fun rank(f: Food) = if (f.favorite) 0 else if (f.name in eaten) 1 else if (f.custom) 2 else 3
    val sorted = foods.filter { it.origin == FoodOrigin.Base || rank(it) < 3 }.sortedWith(compareBy(::rank, { eaten[it.name] ?: Int.MAX_VALUE }, { plainText(it.name) })).take(FOODS_ON_WATCH)
    return JSONObject().put("foods", JSONArray(sorted.map { f ->
        JSONObject().put("name", f.name).putOpt("brand", f.brand).put("carbs", f.facts.carbs).putOpt("serving", f.facts.serving)
            .putOpt("ml", true.takeIf { f.liquid }).putOpt("mine", true.takeIf { rank(f) < 3 })
    })).toString()
}

/**
 * Manda al reloj la última lectura, la alarma que suena, las comidas y lo registrado. Son datos y no mensajes: si el reloj está lejos, le
 * llega lo último al volver. Sin servicios de Google o sin reloj no pasa nada.
 */
class WatchLink(context: Context, private val scope: CoroutineScope) {
    private val client by lazy { Wearable.getDataClient(context) }

    /** Lo último que se mandó bien, para no repetirlo en cada vuelta del servicio. */
    private var sent: List<Any?>? = null

    fun show(snapshot: GlucoseSnapshot, settings: Settings, personal: PersonalForecast?) {
        val content = listOf(snapshot.readings.lastOrNull(), snapshot.readings.size, snapshot.unit, snapshot.mgdlPerMinute, settings.range, settings.forecast, personal)
        if (content == sent) return
        sent = content
        val text = watchReading(snapshot, settings, System.currentTimeMillis(), personal) ?: return
        scope.launch { if (!put(WatchPaths.GLUCOSE, text) && sent == content) sent = null }
    }

    fun follow(alarms: StateFlow<AlarmState>, settings: StateFlow<Settings>) = scope.launch {
        var last: AlarmState.Ringing? = null
        var id = 0L
        alarms.collectLatest { state ->
            val ringing = state as? AlarmState.Ringing
            if (ringing != null && (last?.alarm?.kind != ringing.alarm.kind || last?.alarm?.test != ringing.alarm.test)) id = System.currentTimeMillis()
            last = ringing
            val text = watchAlarm(state, id, settings.value.alarms.limits.elevatedEvery)
            // Una alarma no se puede perder porque los servicios de Google estuvieran ocupados un momento
            repeat(TRIES) { if (put(WatchPaths.ALARM, text)) return@collectLatest else delay(5_000) }
        }
    }

    fun offer(foods: StateFlow<FoodLibrary>, events: StateFlow<List<DiaryEvent>>) = scope.launch {
        combine(foods, events) { library, diary -> library.foods to diary }.conflate()
            .map { (all, diary) -> withContext(Dispatchers.Default) { if (all.isEmpty()) null else watchFoods(all, diary) } }
            .distinctUntilChanged().collectLatest { text ->
                if (text != null) repeat(TRIES) { if (put(WatchPaths.FOODS, text)) return@collectLatest else delay(5_000) }
            }
    }

    /** Lo registrado en el teléfono, en el reloj o en la web. */
    fun mark(store: EventStore, diary: Flow<List<DiaryEvent>>) = scope.launch {
        store.complete() // Antes de leer el archivo parecería que no hay nada
        diary.map { watchEvents(it, System.currentTimeMillis()) }.distinctUntilChanged().collectLatest { text ->
            repeat(TRIES) { if (put(WatchPaths.EVENTS, text)) return@collectLatest else delay(5_000) }
        }
    }

    private suspend fun put(path: String, text: String): Boolean = try {
        // Urgente: sin esto el sistema puede guardarlo hasta 30 minutos para ahorrar batería
        client.putDataItem(PutDataRequest.create(path).setData(text.toByteArray()).setUrgent()).await()
        true
    } catch (e: kotlinx.coroutines.CancellationException) {
        throw e
    } catch (e: Exception) {
        Log.w("Nivela", "watch not reached: ${e.message}")
        false
    }

    private companion object {
        const val TRIES = 6
    }
}
