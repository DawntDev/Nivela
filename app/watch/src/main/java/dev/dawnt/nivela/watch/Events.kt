// SPDX-License-Identifier: GPL-3.0-or-later
package dev.dawnt.nivela.watch

import org.json.JSONObject
import kotlin.math.abs

/** Algo registrado, aquí o en el teléfono. */
data class Logged(val id: String, val atMs: Long, val kind: LogKind, val amount: Double?, val name: String?)

/** Lo mismo que escriben [Entry] y `watchEvents` en el teléfono; null si es de un tipo que este reloj no conoce. */
fun parseLogged(e: JSONObject): Logged? {
    val kind = LogKind.entries.firstOrNull { it.name == e.optString("kind") } ?: return null
    return Logged(e.getString("id"), e.getLong("time"), kind, if (e.has("amount")) e.getDouble("amount") else null, e.optString("name").ifBlank { null })
}

/** Lo que escribe `watchEvents` en el teléfono, del más antiguo al último. */
fun parseEvents(text: String): List<Logged> = JSONObject(text).getJSONArray("events").run { List(length()) { parseLogged(getJSONObject(it)) }.filterNotNull() }

/**
 * Lo que dice el teléfono más lo que aún no le llega: así lo que se registra aquí sale en la gráfica sin esperarlo.
 * @param undone lo deshecho aquí, que el teléfono todavía puede tener
 */
fun merged(phone: List<Logged>, mine: List<Logged>, undone: Set<String>): List<Logged> =
    (phone + mine).distinctBy { it.id }.filter { it.id !in undone }.sortedBy { it.atMs }

/** Dónde va cada marca para que no se tapen: la comida y su insulina suelen ser del mismo minuto. [at] va en orden. */
fun spread(at: List<Float>, step: Float, from: Float, to: Float): List<Float> {
    if (at.size < 2) return at.map { it.coerceIn(from, to) }
    val gap = minOf(step, (to - from) / (at.size - 1)) // Si no caben, se montan un poco
    val places = at.toMutableList()
    places[0] = maxOf(places[0], from)
    for (i in 1..places.lastIndex) places[i] = maxOf(places[i], places[i - 1] + gap)
    places[places.lastIndex] = minOf(places.last(), to)
    for (i in places.lastIndex - 1 downTo 0) places[i] = minOf(places[i], places[i + 1] - gap)
    return places
}

/** La marca que se tocó, si alguna queda a menos de [reach]. */
fun touched(places: List<Float>, x: Float, reach: Float): Int? = places.indices.minByOrNull { abs(places[it] - x) }?.takeIf { abs(places[it] - x) <= reach }
