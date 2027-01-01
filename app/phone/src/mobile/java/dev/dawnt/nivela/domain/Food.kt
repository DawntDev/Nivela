// SPDX-License-Identifier: GPL-3.0-or-later
package dev.dawnt.nivela.domain

import java.text.Normalizer
import java.util.Locale
import kotlin.math.abs
import kotlin.math.roundToLong

private val MARKS = Regex("\\p{M}+")

/** Sin tildes ni mayúsculas, para comparar lo que se escribe con lo que hay. */
fun plainText(text: String): String = Normalizer.normalize(text, Normalizer.Form.NFD).replace(MARKS, "").lowercase(Locale.ROOT)

fun round1(value: Double): Double = (value * 10).roundToLong() / 10.0

/** Los datos de un alimento, en el orden en que se enseñan. */
enum class FoodField { Serving, Carbs, Sugars, Fiber, Protein, Fat, Energy }

/** Por 100 g o ml, menos [serving], que es lo que pesa una porción. null es que no se sabe, no que sea cero. */
data class Facts(
    val serving: Double? = null,
    val kcal: Double? = null,
    val carbs: Double? = null,
    val sugars: Double? = null,
    val fiber: Double? = null,
    val protein: Double? = null,
    val fat: Double? = null,
) {
    operator fun get(field: FoodField): Double? = when (field) {
        FoodField.Serving -> serving
        FoodField.Carbs -> carbs
        FoodField.Sugars -> sugars
        FoodField.Fiber -> fiber
        FoodField.Protein -> protein
        FoodField.Fat -> fat
        FoodField.Energy -> kcal
    }

    fun with(field: FoodField, value: Double?): Facts = when (field) {
        FoodField.Serving -> copy(serving = value)
        FoodField.Carbs -> copy(carbs = value)
        FoodField.Sugars -> copy(sugars = value)
        FoodField.Fiber -> copy(fiber = value)
        FoodField.Protein -> copy(protein = value)
        FoodField.Fat -> copy(fat = value)
        FoodField.Energy -> copy(kcal = value)
    }

    /**
     * Los carbohidratos por sí solos dan bastante más energía de la que se declara: alguna de las dos cifras está
     * mal. El margen deja pasar los polialcoholes, que aportan menos.
     */
    val carbsDoNotFit: Boolean
        get() = carbs != null && kcal != null && (carbs - (fiber ?: 0.0)) * 4 > kcal * 1.5 + 30

    /** Cifras que caben en 100 g. */
    val plausible: Boolean
        get() = carbs != null && FoodField.entries.all { field -> get(field).let { it == null || it in limitsOf(field) } } &&
            carbs + (protein ?: 0.0) + (fat ?: 0.0) <= 105 && !carbsDoNotFit
}

fun limitsOf(field: FoodField): ClosedFloatingPointRange<Double> = when (field) {
    FoodField.Serving -> 1.0..2000.0
    FoodField.Energy -> 0.0..950.0
    else -> 0.0..100.0
}

/** De dónde salió un alimento. */
enum class FoodOrigin { Base, Pack, Online, Mine }

data class Food(
    val id: String,
    val name: String,
    /** Siempre con carbohidratos: un alimento sin ellos no sirve para contar. */
    val facts: Facts,
    val brand: String? = null,
    val barcode: String? = null,
    /** Se mide en ml. */
    val liquid: Boolean = false,
    val favorite: Boolean = false,
    val origin: FoodOrigin = FoodOrigin.Mine,
    /** Lo creó o lo cambió la persona: vive en su propio archivo y manda sobre los catálogos. */
    val custom: Boolean = false,
) {
    init {
        requireNotNull(facts.carbs) { "food without carbs" }
    }

    val unit: String get() = if (liquid) "ml" else "g"

    /** Gramos de carbohidratos en [amount] g o ml. */
    fun carbsIn(amount: Double): Double = round1(facts.carbs!! * amount / 100)

    /** Gramos de carbohidratos en [count] porciones; null si no se sabe cuánto pesa una. */
    fun carbsInServings(count: Double): Double? = facts.serving?.let { carbsIn(it * count) }
}

/** Países con alimentos propios. [tag] es su nombre en Open Food Facts. */
enum class FoodCountry(val tag: String) {
    MX("mexico"), ES("spain"), US("united-states"), CO("colombia"), AR("argentina"), CL("chile"), PE("peru"),
    DE("germany"), FR("france"), GB("united-kingdom"), BR("brazil");

    fun label(locale: Locale): String = Locale("", name).getDisplayCountry(locale)

    companion object {
        /** El del teléfono; si no está en la lista, uno que hable su idioma. */
        fun detect(locale: Locale = Locale.getDefault()): FoodCountry = of(locale.country) ?: when (locale.language) {
            "es" -> MX
            "pt" -> BR
            "de" -> DE
            "fr" -> FR
            else -> US
        }

        fun of(code: String?): FoodCountry? = entries.firstOrNull { it.name.equals(code, ignoreCase = true) }
    }
}

/** Solo las cifras, y los códigos UPC de 12 como EAN de 13, que es como los guarda Open Food Facts. */
fun normalizeBarcode(text: String): String? {
    val digits = text.filterNot { it.isWhitespace() || it == '-' }
    return when {
        digits.isEmpty() || !digits.all { it in '0'..'9' } -> null
        digits.length == 12 -> "0$digits"
        digits.length == 8 || digits.length == 13 || digits.length == 14 -> digits
        else -> null
    }
}

private val AMOUNT = Regex("(\\d+(?:[.,]\\d+)?)\\s*(kg|gramos|grams|gr|g|ml|cl|dl|l)\\b", RegexOption.IGNORE_CASE)

/** «1 taza (240 ml)» son 240 ml. null si solo habla de piezas u onzas. */
fun parseServing(text: String?): Pair<Double, Boolean>? {
    val match = AMOUNT.find(text ?: return null) ?: return null
    val number = match.groupValues[1].replace(',', '.').toDoubleOrNull() ?: return null
    val (factor, liquid) = when (match.groupValues[2].lowercase(Locale.ROOT)) {
        "kg" -> 1000.0 to false
        "ml" -> 1.0 to true
        "cl" -> 10.0 to true
        "dl" -> 100.0 to true
        "l" -> 1000.0 to true
        else -> 1.0 to false
    }
    return (number * factor).takeIf { it in limitsOf(FoodField.Serving) }?.let { it to liquid }
}

/** Junta los orígenes, del que manda al que menos: el primero que trae un id o un código de barras se queda. */
fun mergeFoods(sources: List<List<Food>>, hidden: Set<String>): List<Food> {
    val ids = HashSet<String>()
    val codes = HashSet<String>()
    return sources.flatten().filter { food ->
        food.id !in hidden && food.id !in ids && (food.barcode == null || food.barcode !in codes) && ids.add(food.id) && (food.barcode == null || codes.add(food.barcode))
    }
}

/**
 * Los alimentos con todas las palabras de [query] en su nombre o su marca, o con ese código de barras. Primero los
 * favoritos y los propios, y después los que empiezan por lo escrito.
 */
fun searchFoods(foods: List<Food>, query: String): List<Food> {
    val text = plainText(query).trim()
    val mine = compareBy<Food>({ !it.favorite }, { !it.custom })
    if (text.isEmpty()) return foods.sortedWith(mine)
    normalizeBarcode(text)?.let { code ->
        val exact = foods.filter { it.barcode == code }
        if (exact.isNotEmpty()) return exact
    }
    val words = text.split(' ').filter { it.isNotEmpty() }
    return foods.mapNotNull { food ->
        val name = plainText(food.name)
        val all = "$name ${plainText(food.brand.orEmpty())}"
        if (words.all { it in all }) food to (if (name.startsWith(text)) 0 else if (" $text" in all) 1 else 2) else null
    }.sortedWith(compareBy(mine) { it: Pair<Food, Int> -> it.first }.thenBy { it.second }.thenBy { it.first.name.length }).map { it.first }
}

/** Un dato que la etiqueta trae distinto; [before] es null si antes no se sabía. */
data class NutritionChange(val field: FoodField, val before: Double?, val after: Double) {
    val delta: Double? get() = before?.let { round1(after - it) }
}

class NutritionDiff(val changes: List<NutritionChange>, val unchanged: List<FoodField>)

/** Compara lo guardado con lo que se leyó. Lo que la etiqueta no dice no cuenta como cambio ni borra nada. */
fun computeNutritionDiff(before: Facts, read: Facts): NutritionDiff {
    val (same, changed) = FoodField.entries.mapNotNull { field -> read[field]?.let { NutritionChange(field, before[field], it) } }
        .partition { it.before != null && abs(it.before - it.after) < 0.05 }
    return NutritionDiff(changed, same.map { it.field })
}

/** Solo los cambios que la persona dejó marcados. */
fun Facts.apply(diff: NutritionDiff, accepted: Set<FoodField>): Facts =
    diff.changes.filter { it.field in accepted }.fold(this) { facts, change -> facts.with(change.field, change.after) }
