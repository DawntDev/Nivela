// SPDX-License-Identifier: GPL-3.0-or-later
package dev.dawnt.nivela.watch

import android.content.Context
import android.net.Uri
import android.util.Log
import androidx.annotation.StringRes
import androidx.compose.ui.graphics.Color
import androidx.core.content.edit
import com.google.android.gms.wearable.PutDataRequest
import com.google.android.gms.wearable.Wearable
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.tasks.await
import org.json.JSONObject
import java.util.UUID

/** Con los nombres de `EventKind` en el teléfono y sus mismos pasos (ui/Sheets.kt). */
enum class LogKind(
    @param:StringRes val title: Int, val short: String, val icon: Int, val color: Color,
    val start: Double, val scale: Scale, val types: List<LogType> = emptyList(),
) {
    Carbs(R.string.log_carbs, "g", R.drawable.nivela_ic_food, Color(0xFFD0B0FF), 15.0, Scale(5.0, 500.0, 100.0)),
    Insulin(R.string.log_insulin, "U", R.drawable.nivela_ic_insulin, Color(0xFF7DB8FF), 4.0, Scale(0.5, 100.0, 20.0), listOf(LogType.Rapid, LogType.Basal)),
    Exercise(R.string.log_exercise, "min", R.drawable.nivela_ic_exercise, Color(0xFF4BD3A0), 20.0, Scale(5.0, 1440.0, 60.0), listOf(LogType.Walk, LogType.Other)),
}

/** [label] es lo que se lee al elegir. [logged] va al diario; el teléfono reconoce la basal por ese nombre (domain/ActiveDoses.kt). */
enum class LogType(@param:StringRes val label: Int, @param:StringRes val logged: Int?, val start: Double) {
    Rapid(R.string.type_rapid, R.string.insulin_rapid, 4.0),
    Basal(R.string.type_basal, R.string.insulin_basal, 10.0),
    Walk(R.string.fav_walk, R.string.fav_walk, 20.0),
    Other(R.string.type_other, null, 20.0),
}

/** Lo último que se registró de cada cosa: la próxima vez se empieza ahí. */
class Habits(context: Context) {
    private val prefs = context.getSharedPreferences("habits", Context.MODE_PRIVATE)

    fun amount(of: String): Double? = prefs.getString("amount:$of", null)?.toDoubleOrNull()
    fun type(kind: LogKind): LogType? = prefs.getString("type:${kind.name}", null)?.let { saved -> kind.types.firstOrNull { it.name == saved } } ?: kind.types.firstOrNull()

    /** Devuelve cómo olvidarlo, por si se deshace. */
    fun keep(of: String, amount: Double, kind: LogKind, type: LogType?): () -> Unit {
        val changes = listOfNotNull("amount:$of" to amount.toString(), type?.let { "type:${kind.name}" to it.name })
        val before = changes.map { (key, _) -> key to prefs.getString(key, null) }
        prefs.edit { for ((key, value) in changes) putString(key, value) }
        return { prefs.edit { for ((key, value) in before) putString(key, value) } } // putString(null) lo quita
    }
}

data class Entry(val kind: LogKind, val amount: Double, val name: String?, val atMs: Long, val id: String = UUID.randomUUID().toString()) {
    fun toJson(): String = JSONObject()
        .put("id", id).put("time", atMs).put("kind", kind.name).put("amount", amount).putOpt("name", name).toString()
}

fun plain(amount: Double): String = if (amount % 1.0 == 0.0) amount.toInt().toString() else amount.toString()

/**
 * Lo que se registra en el reloj. El diario vive en el teléfono: aquí cada registro es un dato que espera hasta que
 * el teléfono contesta que ya lo tiene, así que no se pierde si está lejos.
 */
object Logbook {
    private val got = MutableStateFlow<Set<String>>(emptySet())

    /** Rutas que el teléfono ya confirmó. */
    val confirmed: StateFlow<Set<String>> = got.asStateFlow()

    fun pathOf(entry: Entry) = "${Paths.LOG}/${entry.id}"

    suspend fun add(context: Context, entry: Entry): Boolean {
        Store.of(context).jot(entry.run { Logged(id, atMs, kind, amount, name) })
        return put(context, pathOf(entry), entry.toJson())
    }

    /** Recién registrado o de antes. Si el teléfono aún no lo tenía, no llegará a verlo; si ya lo tenía, lo borra. */
    suspend fun remove(context: Context, id: String): Boolean {
        Store.of(context).strike(id)
        drop(context, "${Paths.LOG}/$id")
        return put(context, "${Paths.UNLOG}/$id", id)
    }

    /** El teléfono ya lo tiene: no hace falta guardarlo aquí. */
    suspend fun confirm(context: Context, path: String) {
        if (!path.startsWith("${Paths.LOG}/") && !path.startsWith("${Paths.UNLOG}/")) return
        got.update { it + path }
        drop(context, path)
    }

    private suspend fun put(context: Context, path: String, text: String) = runCatching {
        Wearable.getDataClient(context).putDataItem(PutDataRequest.create(path).setData(text.toByteArray()).setUrgent()).await()
    }.onFailure { Log.e(TAG, "log not stored", it) }.isSuccess

    private suspend fun drop(context: Context, path: String) = runCatching {
        Wearable.getDataClient(context).deleteDataItems(Uri.Builder().scheme(PutDataRequest.WEAR_URI_SCHEME).path(path).build()).await()
    }.onFailure { Log.w(TAG, "log not dropped: ${it.message}") }
}
