// SPDX-License-Identifier: GPL-3.0-or-later
package dev.dawnt.nivela.watch

import org.json.JSONObject
import java.text.Normalizer
import java.util.Locale
import kotlin.math.roundToLong

/** Un alimento de la biblioteca del teléfono. [carbs] van por 100 g o ml, como allí. */
data class Food(val name: String, val brand: String?, val carbs: Double, val serving: Double?, val unit: String, val mine: Boolean) {
    /** Por porciones si se sabe cuánto pesa una; si no, por peso. Los mismos pasos que en el teléfono (ui/FoodSheets.kt). */
    val start: Double get() = if (serving != null) 1.0 else 100.0
    val scale: Scale get() = if (serving != null) Scale(0.5, 50.0, 5.0) else Scale(10.0, 5_000.0, 300.0)

    /** Con la que se recuerda su última cantidad. En porciones y en gramos no vale la misma. */
    val key: String get() = "food:$name:${brand.orEmpty()}:${serving ?: unit}"

    fun carbsIn(amount: Double): Double = (carbs * amount * (serving ?: 1.0) / 100 * 10).roundToLong() / 10.0

    /** El nombre ya dice cuánto fue, igual que lo escribe el teléfono. */
    fun logged(amount: Double): String =
        "$name (" + (if (serving != null) "${plain(amount)} × ${plain(serving)} $unit" else "${plain(amount)} $unit") + ")"
}

/** Lo que escribe `watchFoods` en el teléfono (WatchLink.kt). */
fun parseFoods(text: String): List<Food> = JSONObject(text).getJSONArray("foods").let { all ->
    List(all.length()) { i ->
        val f = all.getJSONObject(i)
        Food(
            f.getString("name"), f.optString("brand").ifEmpty { null }, f.getDouble("carbs"), if (f.has("serving")) f.getDouble("serving") else null,
            if (f.optBoolean("ml")) "ml" else "g", f.optBoolean("mine"),
        )
    }
}

private val MARKS = Regex("\\p{Mn}+")
private fun bare(text: String) = Normalizer.normalize(text, Normalizer.Form.NFD).replace(MARKS, "").lowercase(Locale.ROOT)

/** Con todas las palabras en el nombre o la marca, sin contar acentos ni mayúsculas. Antes, las que empiezan así. */
fun searchFoods(foods: List<Food>, query: String): List<Food> {
    val words = bare(query).split(Regex("[^\\p{L}\\p{N}]+")).filter { it.isNotEmpty() }
    if (words.isEmpty()) return foods
    return foods.filter { food -> bare("${food.name} ${food.brand.orEmpty()}").let { text -> words.all { it in text } } }
        .sortedBy { !bare(it.name).startsWith(words.first()) }
}
