// SPDX-License-Identifier: GPL-3.0-or-later
package dev.dawnt.nivela.data

import android.text.Html
import android.util.Log
import dev.dawnt.nivela.domain.Facts
import dev.dawnt.nivela.domain.Food
import dev.dawnt.nivela.domain.FoodCountry
import dev.dawnt.nivela.domain.FoodField
import dev.dawnt.nivela.domain.FoodOrigin
import dev.dawnt.nivela.domain.limitsOf
import dev.dawnt.nivela.domain.normalizeBarcode
import dev.dawnt.nivela.domain.parseServing
import dev.dawnt.nivela.domain.round1
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.runInterruptible
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject

/** Por qué no hubo respuesta. [Busy] pasa a ratos y se arregla volviendo a intentar. */
enum class FoodProblem { Offline, Busy }

class FoodException(val problem: FoodProblem, cause: Throwable? = null) : IOException(problem.name, cause)

/** Lo que se sabe de un código de barras. */
sealed interface Lookup {
    data class Found(val food: Food) : Lookup

    /** Nadie lo ha registrado, o le faltan los carbohidratos: lo que haya sirve para empezar a llenarlo. */
    data class Missing(val barcode: String, val name: String? = null, val brand: String? = null, val facts: Facts = Facts(), val liquid: Boolean = false) : Lookup
    data class Failed(val problem: FoodProblem) : Lookup
}

/** Catálogo público de productos. Licencia ODbL: hay que nombrarlo donde se enseñan sus datos. */
interface FoodCatalog {
    /** Una página de los productos más consultados del país, con los que no sirven ya fuera. */
    suspend fun popular(country: FoodCountry, page: Int): PopularPage

    /** Busca por nombre o marca. */
    suspend fun search(country: FoodCountry, query: String, language: String): List<Food>
    suspend fun product(country: FoodCountry, barcode: String): Lookup
}

class PopularPage(val foods: List<Food>, val last: Boolean)

/** [fetch] recibe la dirección y devuelve el cuerpo; se cambia en los tests. */
class OpenFoodFacts(private val fetch: suspend (String) -> String = ::download, private val pause: suspend (Long) -> Unit = { delay(it) }) : FoodCatalog {
    private fun host(country: FoodCountry) = "https://${country.name.lowercase()}.openfoodfacts.org"

    override suspend fun popular(country: FoodCountry, page: Int): PopularPage {
        val query = "/api/v2/search?countries_tags_en=${country.tag}&sort_by=unique_scans_n&page_size=$PAGE_SIZE&page=$page&fields=$FIELDS"
        // El servicio se satura a ratos y responde 503. Admite 10 búsquedas por minuto, así que se insiste poco y despacio
        var problem = FoodException(FoodProblem.Busy)
        for ((i, server) in listOf(host(country), WORLD, host(country)).withIndex()) {
            if (i > 0) pause(RETRY_MS)
            try {
                val json = json(server + query)
                val products = json.getJSONArray("products")
                return PopularPage(parseProducts(products, FoodOrigin.Pack), last = products.length() < PAGE_SIZE)
            } catch (e: FoodException) {
                problem = e
                if (e.problem == FoodProblem.Offline) break
            }
        }
        throw problem
    }

    override suspend fun search(country: FoodCountry, query: String, language: String): List<Food> {
        val words = URLEncoder.encode(query.trim(), "UTF-8")
        return try {
            val json = json("${host(country)}/cgi/search.pl?search_terms=$words&search_simple=1&action=process&json=1&sort_by=unique_scans_n&page_size=$RESULTS&fields=$FIELDS")
            parseProducts(json.getJSONArray("products"), FoodOrigin.Online)
        } catch (e: FoodException) {
            if (e.problem == FoodProblem.Offline) throw e
            // El buscador nuevo aguanta mejor, pero no filtra por país: los del país se ponen primero
            val hits = json("$SEARCH/search?q=$words&langs=$language,en&page_size=$RESULTS&fields=$FIELDS,countries").getJSONArray("hits")
            val here = List(hits.length(), hits::getJSONObject).sortedByDescending { "\"en:${country.tag}\"" in it.optString("countries") }
            parseProducts(JSONArray(here), FoodOrigin.Online)
        }
    }

    override suspend fun product(country: FoodCountry, barcode: String): Lookup = try {
        val json = json("${host(country)}/api/v2/product/$barcode?fields=$FIELDS")
        val product = json.optJSONObject("product")
        if (product == null) Lookup.Missing(barcode) else {
            val food = parseProduct(product, FoodOrigin.Online)
            if (food != null) Lookup.Found(food.copy(id = "off:$barcode", barcode = barcode)) else {
                val serving = parseServing(product.text("serving_size"))
                Lookup.Missing(barcode, product.text("product_name"), product.brand(), facts(product).copy(carbs = null), serving?.second == true)
            }
        }
    } catch (e: FoodException) {
        Lookup.Failed(e.problem)
    }

    private suspend fun json(url: String): JSONObject = try {
        JSONObject(fetch(url))
    } catch (e: JSONException) {
        // Cuando está saturado contesta con una página web
        throw FoodException(FoodProblem.Busy, e)
    }

    private companion object {
        const val WORLD = "https://world.openfoodfacts.org"
        const val SEARCH = "https://search.openfoodfacts.org"
        const val FIELDS = "code,product_name,brands,serving_size,nutriments"
        const val PAGE_SIZE = 100
        const val RESULTS = 24
        const val RETRY_MS = 6_000L
    }
}

private const val USER_AGENT = "Nivela/0.1 (https://github.com/DawntDev/Nivela)"

/** Una página de 100 productos pesa unos 300 KB. */
private const val MAX_CHARS = 8 * 1024 * 1024

private suspend fun download(url: String): String = runInterruptible(Dispatchers.IO) {
    val connection = try {
        URL(url).openConnection() as HttpURLConnection
    } catch (e: IOException) {
        throw FoodException(FoodProblem.Offline, e)
    }
    try {
        connection.connectTimeout = 10_000
        connection.readTimeout = 40_000
        connection.setRequestProperty("User-Agent", USER_AGENT)
        connection.setRequestProperty("Accept", "application/json")
        val code = connection.responseCode
        // Un código que no existe llega como 404 con su JSON
        val body = if (code < 400) connection.inputStream else if (code == 404) connection.errorStream else null
        if (body == null) throw FoodException(FoodProblem.Busy)
        body.bufferedReader().use { reader ->
            val out = StringBuilder()
            val buffer = CharArray(16 * 1024)
            while (true) {
                val n = reader.read(buffer)
                if (n < 0) break
                out.append(buffer, 0, n)
                if (out.length > MAX_CHARS) throw FoodException(FoodProblem.Busy)
            }
            out.toString()
        }
    } catch (e: FoodException) {
        throw e
    } catch (e: IOException) {
        Log.w("Nivela", "food catalog unreachable", e)
        throw FoodException(FoodProblem.Offline, e)
    } finally {
        connection.disconnect()
    }
}

/** Los productos que sirven para contar: con nombre y con cifras que caben en 100 g. */
internal fun parseProducts(products: JSONArray, origin: FoodOrigin): List<Food> =
    List(products.length()) { products.optJSONObject(it) }.mapNotNull { it?.let { product -> parseProduct(product, origin) } }.distinctBy { it.id }

internal fun parseProduct(product: JSONObject, origin: FoodOrigin): Food? {
    val code = normalizeBarcode(product.optString("code")) ?: return null
    val name = product.text("product_name") ?: return null
    val facts = facts(product)
    if (!facts.plausible) return null
    return Food("off:$code", name.take(80), facts, product.brand(), code, parseServing(product.text("serving_size"))?.second == true, origin = origin)
}

private fun facts(product: JSONObject): Facts {
    val nutriments = product.optJSONObject("nutriments") ?: JSONObject()
    fun per100(name: String, field: FoodField): Double? = nutriments.optDouble("${name}_100g").takeIf { it.isFinite() }?.let(::round1)?.takeIf { field == FoodField.Carbs || it in limitsOf(field) }
    return Facts(
        parseServing(product.text("serving_size"))?.first, per100("energy-kcal", FoodField.Energy), per100("carbohydrates", FoodField.Carbs),
        per100("sugars", FoodField.Sugars), per100("fiber", FoodField.Fiber), per100("proteins", FoodField.Protein), per100("fat", FoodField.Fat),
    )
}

/** Quien escribió el producto a veces dejó entidades de HTML. */
private fun JSONObject.text(key: String): String? {
    val text = if (isNull(key)) return null else optString(key)
    @Suppress("DEPRECATION")
    val plain = if ('&' in text) Html.fromHtml(text).toString() else text
    return plain.replace(Regex("\\s+"), " ").trim().takeIf(String::isNotEmpty)
}

/** La primera marca; el buscador nuevo las da en una lista y con un prefijo de idioma. */
private fun JSONObject.brand(): String? = (optJSONArray("brands")?.let { if (it.length() > 0) it.optString(0) else null } ?: if (optJSONArray("brands") == null) text("brands") else null)
    ?.substringBefore(',')?.replace(Regex("^[a-z]{2}:"), "")?.trim()?.take(60)?.takeIf(String::isNotEmpty)
