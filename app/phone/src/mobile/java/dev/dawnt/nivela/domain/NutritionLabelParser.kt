// SPDX-License-Identifier: GPL-3.0-or-later
package dev.dawnt.nivela.domain

import kotlin.math.abs

/** Una línea leída en la foto y dónde está. */
class OcrLine(val text: String, val left: Float, val top: Float, val right: Float, val bottom: Float) {
    val middle: Float get() = (top + bottom) / 2
    val height: Float get() = bottom - top
}

/** El lector separa los nombres de las cifras en columnas sueltas: aquí vuelven a su fila, de izquierda a derecha. */
fun rowsOf(lines: List<OcrLine>): String {
    val rows = mutableListOf<MutableList<OcrLine>>()
    for (line in lines.sortedBy { it.middle }) {
        val row = rows.lastOrNull()?.takeIf { row ->
            val middle = row.map { it.middle }.average()
            val height = minOf(line.height, row.minOf { it.height })
            // Dos textos en el mismo sitio horizontal son dos filas aunque estén muy juntas
            abs(middle - line.middle) < height * 0.6 && row.none { minOf(it.right, line.right) - maxOf(it.left, line.left) > height }
        }
        if (row != null) row += line else rows += mutableListOf(line)
    }
    return rows.joinToString("\n") { row -> row.sortedBy { it.left }.joinToString("\t") { it.text } }
}

/** A qué cantidad se refieren las cifras de la etiqueta. */
enum class LabelBasis {
    Per100, Serving,

    /** No lo dice en lo que se leyó: se toma por 100 g. */
    Unknown,
}

/** Lo que dice una tabla nutrimental, con las cifras tal como vienen impresas. */
class LabelReading(val basis: LabelBasis, val serving: Double?, val liquid: Boolean, val printed: Facts) {
    /** Va por porción y no se sabe cuánto pesa: no hay forma de pasarla a 100 g. */
    fun needsServing(known: Double?): Boolean = basis == LabelBasis.Serving && serving == null && known == null

    /** Todo por 100 g o ml. [known] es la porción que ya se conocía, por si la foto no la trae. */
    fun per100(known: Double? = null): Facts {
        if (basis != LabelBasis.Serving) return clean(printed).copy(serving = serving)
        val size = serving ?: known ?: return Facts()
        val scaled = FoodField.entries.fold(printed) { facts, field -> facts.with(field, printed[field]?.let { round1(it * 100 / size) }) }
        return clean(scaled).copy(serving = serving)
    }

    // Una cifra que no cabe en 100 g se leyó mal: mejor dejar el hueco que rellenarlo con un error
    private fun clean(facts: Facts): Facts =
        FoodField.entries.fold(facts) { all, field -> all.with(field, all[field]?.takeIf { it in limitsOf(field) }) }
}

private enum class Kind(val field: FoodField?) {
    Energy(FoodField.Energy), Carbs(FoodField.Carbs), Sugars(FoodField.Sugars), Fiber(FoodField.Fiber), Protein(FoodField.Protein), Fat(FoodField.Fat),

    /** Otro dato de la tabla: solo marca dónde termina el anterior. */
    Other(null),
}

/** Los nombres en español e inglés, y en los idiomas de los demás países de la lista. Lo más concreto va antes. */
private val NAMES = listOf(
    Kind.Other to "calor[il]\\w* (?:from|de la) (?:fat|grasa)" +
        "|(?:acidos )?(?:gras[ao]s?|gorduras?|lipidos)(?: acidas?)? (?:saturad\\w+|trans\\w*|mono\\w+|pol[il]\\w+)|(?:saturated|trans|mono\\w*|poly\\w*)[ -]?(?:fat|fett)\\w*|saturates|gesattigte\\w*|satur[ae]d\\w*|satures" +
        "|(?:incluye|includes)|azucares (?:anad\\w+|libres|agreg\\w+)|acucares ad\\w+|added sugars?|sugar a[il]coho[il]s?|po[il]\\w*a[il]coho\\w+|po[il]yo[il]s|almidon|starch|amido" +
        "|fibra (?:in)?so[il]ub[il]e|(?:in)?so[il]ub[il]e fib(?:er|re)|co[il]estero[il]|cho[il]estero[il]|sodio|sodium|\\bsa[il]\\b|\\bsa[il]t\\b|sa[il]z|\\bse[il]\\b" +
        "|potas\\w+|ca[il]cio|ca[il]cium|hierro|\\biron\\b|ferro|vitam\\w+|ingred\\w+",
    Kind.Energy to "contenido energetico|va[il]or (?:energetico|ca[il]orico)|energia|energ(?:y|ie)|brennwert|ca[il]or(?:[il]as|ies)",
    Kind.Carbs to "carboh[il]dratos?(?: (?:disponib[il]es|tota[il]es))?|h[il]dratos? de carbono(?: disponib[il]es)?|\\bh(?:\\.|idr\\.?)? ?de ?c(?:arb\\w*)?\\b\\.?(?: disp\\w*\\.?)?|tota[il] carb\\w*|carbohydrates?|\\bcarbs?\\b\\.?" +
        "|koh[il]en ?hydrate|g[il]uc[il]des|carbo[il]dratos?",
    Kind.Sugars to "azucar(?:es)?(?: tota[il]es)?|(?:tota[il] )?sugars?|zucker|sucres?|acucares(?: tota[il]s)?",
    Kind.Fiber to "fibra(?: dietet[il]ca| a[il][il]mentar(?:[il]a)?)?|(?:dietary |tota[il] )?fib(?:er|re)s?(?: a[il]imentaires)?|ba[il][il]aststoffe",
    Kind.Protein to "prote[il]n(?:as?|es?|s)?|e[il]we[il](?:ss|ß)",
    Kind.Fat to "grasas?(?: tota[il](?:es)?)?|[il]ip[il]dos(?: tota[il]es)?|(?:tota[il] )?fat\\b|fett\\b|mat[il]eres grasses|gorduras?(?: tota[il]s)?",
)
private val NAME = Regex(NAMES.joinToString("|") { (_, pattern) -> "($pattern)" })

private const val PER = "\\b(?:por|per|pour|pro|par|je|cada|each)\\b"
private const val PORTION = "(?:porcion|racion|serving|portion|porcao)"
private const val WEIGHT = "(\\d+(?:\\.\\d+)?) ?(g|gr|gramos|grams|ml|mililitros)\\b"

/** Cuántas porciones trae y la energía del envase entero: hablan «por envase» sin ser una columna. */
private val PACKAGE = Regex("(?:porciones|raciones|porcoes|portions|servings) (?:por|per|par) \\w+|(?:energetico|energia|ca[il]or[il]\\w*)(?: tota[il])? (?:por|per) (?:envase|paquete|container|package)[^\\n]*")
private val NET = Regex("(?:cont\\w*\\.? ?net\\w*\\.?|peso neto|net w\\w*\\.?) ?:?[^\\n]{0,8}?\\d+(?:\\.\\d+)? ?\\w+")
private val SIZE = Regex("(?:tamano|medida|taille|tamanho)[^\\n]{0,8}? (?:porcion|racion|portion|porcao)|serv(?:ing|\\.)? ?size|portionsgro\\w+|$PORTION(?= ?[=(:]| (?:de )?\\d)")
private val PER_WEIGHT = Regex("$PER ?$WEIGHT")
private val PER_100 = Regex("(?<![\\d.])100 ?(?:g|gr|ml)\\b")
private val PER_SERVING = Regex("$PER (?:1 )?$PORTION|amount ?/ ?serving|(?<=100g\\t)$PORTION|(?<=100ml\\t)$PORTION|$PORTION(?=\\t(?:$PER )?100 ?(?:g|ml))")
private val PER_CONTAINER = Regex("$PER (?:envase|paquete|empaque|container|package|botella|lata|can|bottle)\\b")
private val NUMBER = Regex("(?<![\\d.])(\\d+(?:\\.\\d+)?) ?(kcal|kj|cal|mg|mcg|ug|ml|gr|g|%)?(?![a-z\\d])")

private class Value(val number: Double, val unit: String?, val digits: String)

/** Corrige lo que la cámara suele confundir en las cifras: O y 0, l y 1, q y g, comas y puntos. */
private fun normalize(text: String): String = plainText(text)
    .replace('\u00a0', ' ').replace('|', ' ').replace(Regex("[ ]{2,}"), " ")
    .replace(Regex("(?<=\\d),(?=\\d{3}(?!\\d))"), "").replace(Regex("(?<=\\d) ?, ?(?=\\d)"), ".")
    .replace(Regex("(?<=[a-z])0(?=[a-z])"), "o").replace(Regex("(?<=[a-z])1(?=[a-z])"), "i")
    .replace(Regex("(?<=\\d)o|(?<![a-z])o(?=\\.?\\d)"), "0").replace(Regex("(?<![a-z\\d])o(?= ?(?:g|mg|kcal)\\b)"), "0")
    .replace(Regex("(?<=\\d)[li](?=\\d| ?(?:g|mg|kcal)\\b)|(?<![a-z])[li](?=\\.?\\d| ?(?:g|mg)\\b)"), "1")
    .replace(Regex("(?<=\\d) ?q\\b"), "g").replace(Regex("(?<=\\d) (?=(?:g|mg|ml|kcal|kj|%)(?![a-z]))"), "")

/**
 * Lee una tabla nutrimental: NOM-051 de México, las de España y la Unión Europea, y la de la FDA. [text] trae una fila por
 * línea ([rowsOf]). null si no hay ningún dato que se reconozca.
 */
fun parseNutritionLabel(text: String): LabelReading? {
    val all = normalize(text).replace(PACKAGE, " ").replace(NET, " ")
    val size = servingOf(all)
    // Fuera el tamaño de la porción: sus «100 g» no son el encabezado de una columna
    val table = size?.range?.let { all.replaceRange(it, " ") } ?: all
    val names = NAME.findAll(table).map { match -> NAMES[(1..NAMES.size).first { match.groups[it] != null } - 1].first to match }.toList()
    val carbsAt = names.firstOrNull { it.first == Kind.Carbs }?.second?.range?.first ?: table.length
    val columns = columnsOf(table.take(carbsAt))
    val glued = Regex("\\d ?g\\b").findAll(table).count() >= 2

    val found = HashMap<FoodField, Double>()
    names.forEachIndexed { i, (kind, match) ->
        val field = kind.field ?: return@forEachIndexed
        val end = names.getOrNull(i + 1)?.second?.range?.first ?: table.length
        val value = pick(valuesAfter(table.substring(match.range.last + 1, end), kind, glued, columns.size), columns, size?.grams) ?: return@forEachIndexed
        // Con los totales y los disponibles en la misma tabla, cuentan los disponibles
        if (field !in found || (kind == Kind.Carbs && "dispon" in match.value)) found[field] = value
    }
    if (found.isEmpty()) return null
    val basis = when {
        Column.Per100 in columns -> LabelBasis.Per100
        Column.Serving in columns || size != null -> LabelBasis.Serving
        else -> LabelBasis.Unknown
    }
    val printed = found.entries.fold(Facts()) { facts, (field, value) -> facts.with(field, value) }
    val liquid = size?.liquid ?: Regex("(?<![\\d.])100 ?ml\\b").containsMatchIn(table.take(carbsAt))
    return LabelReading(basis, size?.grams, liquid, printed)
}

private class ServingSize(val grams: Double, val liquid: Boolean, val range: IntRange?)

private fun servingOf(text: String): ServingSize? {
    for (phrase in SIZE.findAll(text)) {
        val rest = text.drop(phrase.range.last + 1).take(70).split(Regex("$PER|cantidad|amount|\\n[^\\n]*\\n")).first()
        // «(559)» es «(55g)»: dentro del paréntesis siempre va el peso
        val fixed = rest.replace(Regex("\\((\\d+)9\\)"), "($1g)")
        val weight = Regex(WEIGHT).find(fixed) ?: continue
        val grams = weight.groupValues[1].toDouble().takeIf { it in limitsOf(FoodField.Serving) } ?: continue
        // «Por porción (30 g)» sí es el encabezado de una columna y se queda
        val heading = Regex("$PER (?:1 )?$").containsMatchIn(text.take(phrase.range.first))
        return ServingSize(grams, weight.groupValues[2].startsWith("m"), if (heading) null else phrase.range.first..minOf(phrase.range.last + 1 + weight.range.last, text.lastIndex))
    }
    val per = PER_WEIGHT.findAll(text).firstOrNull { it.groupValues[1].toDouble().let { grams -> grams != 100.0 && grams in limitsOf(FoodField.Serving) } } ?: return null
    return ServingSize(per.groupValues[1].toDouble(), per.groupValues[2].startsWith("m"), null)
}

private enum class Column { Per100, Serving, Container }

/** Las columnas de cifras, de izquierda a derecha. */
private fun columnsOf(header: String): List<Column> = buildList {
    PER_100.findAll(header).forEach { add(it.range.first to Column.Per100) }
    PER_SERVING.findAll(header).forEach { add(it.range.first to Column.Serving) }
    PER_WEIGHT.findAll(header).filter { it.groupValues[1].toDouble() != 100.0 }.forEach { add(it.range.first to Column.Serving) }
    PER_CONTAINER.findAll(header).forEach { add(it.range.first to Column.Container) }
}.sortedBy { it.first }.map { it.second }.distinct()

/** Las cifras de una fila, en gramos o en kcal, sin porcentajes. Si el nombre va solo, valen las de la fila siguiente. */
private fun valuesAfter(segment: String, kind: Kind, glued: Boolean, columns: Int): List<Double> {
    val lines = segment.split('\n')
    val line = (if (kind == Kind.Energy) lines.take(2).firstOrNull { Regex("\\d ?kcal").containsMatchIn(it) } else null)
        ?: lines.first().takeIf { it.any(Char::isDigit) } ?: lines.drop(1).firstOrNull { it.isNotBlank() } ?: return emptyList()
    val values = NUMBER.findAll(line).mapNotNull { match ->
        val unit = match.groupValues[2].ifEmpty { null }
        if (unit == "%") null else Value(match.groupValues[1].toDouble(), unit, match.groupValues[1])
    }.toList()
    if (kind == Kind.Energy) return energies(values)
    val grams = values.filter { it.unit == "g" || it.unit == "gr" || it.unit == "mg" }
    val loose = values.filter { it.unit == null }
    // Con unidades en el resto de la tabla, una cifra suelta que acaba en 9 es una g mal leída: «379» son «37g»
    val misread = glued && !Regex("^ ?\\(?g\\b").containsMatchIn(line)
    val used = if (grams.isEmpty() || (grams.size < columns && values.size >= columns)) grams + loose else grams
    return values.filter { it in used }.map {
        when {
            it.unit == "mg" -> it.number / 1000
            it.unit == null && misread && it.digits.length > 1 && it.digits.endsWith('9') -> it.digits.dropLast(1).trimEnd('.').toDouble()
            else -> it.number
        }
    }
}

private const val KJ = 4.184

private fun energies(values: List<Value>): List<Double> {
    values.filter { it.unit == "kcal" || it.unit == "cal" }.takeIf { it.isNotEmpty() }?.let { found -> return found.map { it.number } }
    val loose = values.filter { it.unit == null }.map { it.number }
    if (loose.isEmpty()) return values.filter { it.unit == "kj" }.map { round1(it.number / KJ) }
    // Sin unidades, «140 586» son kcal y kJ de lo mismo
    val out = mutableListOf<Double>()
    var i = 0
    while (i < loose.size) {
        val pair = loose.getOrNull(i + 1)?.let { next -> minOf(loose[i], next) to maxOf(loose[i], next) }
        if (pair != null && pair.first > 0 && pair.second / pair.first in 4.0..4.4) {
            out += pair.first
            i += 2
        } else out += loose[i++]
    }
    return out
}

/** La cifra de la columna que interesa. Si falta alguna columna no se adivina cuál es cuál. */
private fun pick(values: List<Double>, columns: List<Column>, serving: Double?): Double? {
    if (values.isEmpty()) return null
    val at = columns.indexOf(Column.Per100).takeIf { it >= 0 } ?: columns.indexOf(Column.Serving).coerceAtLeast(0)
    if (values.size >= columns.size) return values[at]
    return if (serving == 100.0) values[0] else null
}
