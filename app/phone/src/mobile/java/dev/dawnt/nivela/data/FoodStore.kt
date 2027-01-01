// SPDX-License-Identifier: GPL-3.0-or-later
package dev.dawnt.nivela.data

import android.util.AtomicFile
import android.util.Log
import dev.dawnt.nivela.domain.Facts
import dev.dawnt.nivela.domain.Food
import dev.dawnt.nivela.domain.FoodCountry
import dev.dawnt.nivela.domain.FoodField
import dev.dawnt.nivela.domain.FoodOrigin
import dev.dawnt.nivela.domain.baseFoods
import dev.dawnt.nivela.domain.mergeFoods
import java.io.File
import java.io.IOException
import java.util.Locale
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.json.JSONArray
import org.json.JSONObject

sealed interface PackDownload {
    data object Idle : PackDownload
    data class Running(val page: Int, val pages: Int, val foods: Int) : PackDownload
    data class Done(val foods: Int) : PackDownload

    /** [saved] alimentos llegaron antes del fallo y se quedaron. */
    data class Failed(val problem: FoodProblem, val saved: Int) : PackDownload
}

/** Todo lo que se puede elegir en este teléfono, sin repetidos y con lo de la persona por delante. */
data class FoodLibrary(
    val country: FoodCountry = FoodCountry.US,
    val foods: List<Food> = emptyList(),
    /** Productos del catálogo descargado de [country], y cuándo se bajó; 0 si no se ha bajado. */
    val packSize: Int = 0,
    val packMs: Long = 0,
    val download: PackDownload = PackDownload.Idle,
)

/** Lo que se encontró en línea, ya guardado en la biblioteca. */
class OnlineFoods(val foods: List<Food>, val problem: FoodProblem? = null)

/**
 * La biblioteca de alimentos. Se junta de cuatro sitios, del que manda al que menos: lo que la persona creó o
 * cambió, el catálogo descargado de su país, lo que se encontró en línea y los alimentos base que trae la app.
 */
class FoodStore(
    private val folder: File,
    private val scope: CoroutineScope,
    countries: Flow<FoodCountry>,
    private val catalog: FoodCatalog = OpenFoodFacts(),
    private val language: () -> String = { Locale.getDefault().language },
    private val clock: () -> Long = System::currentTimeMillis,
) {
    private class Pack(val foods: List<Food> = emptyList(), val timeMs: Long = 0)
    private data class Content(
        val country: FoodCountry? = null, val custom: List<Food> = emptyList(), val hidden: Set<String> = emptySet(),
        val pack: Pack = Pack(), val online: List<Food> = emptyList(), val download: PackDownload = PackDownload.Idle,
    )

    private val content = MutableStateFlow(Content())
    private val state = MutableStateFlow(FoodLibrary())
    val library: StateFlow<FoodLibrary> = state.asStateFlow()

    private val writing = Mutex()
    private var downloading: Job? = null
    private val customFile = File(folder, "nivela-foods-custom.json")
    private val onlineFile = File(folder, "nivela-foods-cache.json")
    private fun packFile(country: FoodCountry) = File(folder, "nivela-foods-pack-${country.name}.json")

    init {
        scope.launch(Dispatchers.IO) {
            writing.withLock {
                val saved = read(customFile) { json ->
                    foods(json.getJSONArray("foods"), FoodOrigin.Mine, custom = true) to json.optJSONArray("hidden").strings().toSet()
                }
                val online = read(onlineFile) { foods(it.getJSONArray("foods"), FoodOrigin.Online) }.orEmpty()
                // Lo que se guardó mientras se leía va antes que lo del archivo
                change { now -> now.copy(custom = (now.custom + saved?.first.orEmpty()).distinctBy(Food::id), hidden = now.hidden + saved?.second.orEmpty() - now.custom.map(Food::id).toSet(), online = now.online + online) }
            }
            countries.collect { country ->
                val pack = read(packFile(country), ::pack) ?: Pack()
                change { it.copy(country = country, pack = pack, download = if (it.download is PackDownload.Running) it.download else PackDownload.Idle) }
            }
        }
    }

    private inline fun change(update: (Content) -> Content) = synchronized(this) {
        val next = update(content.value)
        content.value = next
        val country = next.country ?: return@synchronized
        state.value = FoodLibrary(
            country, mergeFoods(listOf(next.custom, next.pack.foods, next.online, baseFoods(country, language() == "es")), next.hidden),
            next.pack.foods.size, next.pack.timeMs, next.download,
        )
    }

    fun byBarcode(code: String): Food? = state.value.foods.firstOrNull { it.barcode == code }

    /** Crea un alimento o cambia uno. Si venía de un catálogo, la copia de la persona manda desde ahora. */
    fun save(food: Food) {
        val mine = food.copy(custom = true)
        // Un código de barras solo puede ser de un alimento propio
        change { now -> now.copy(custom = listOf(mine) + now.custom.filterNot { it.id == mine.id || (mine.barcode != null && it.barcode == mine.barcode) }, hidden = now.hidden - mine.id) }
        saveCustom()
    }

    /** Lo quita de la biblioteca. Los de un catálogo no se pueden borrar de él, así que se recuerdan como ocultos. */
    fun remove(food: Food) {
        change { now ->
            val own = food.id.startsWith(OWN)
            // Al quitar uno propio con código, el del catálogo que tapaba no debe reaparecer
            val twins = if (food.barcode == null) emptySet() else setOf("off:${food.barcode}")
            now.copy(custom = now.custom.filterNot { it.id == food.id }, hidden = now.hidden + twins + (if (own) emptySet() else setOf(food.id)))
        }
        saveCustom()
    }

    /** Deshace [remove]. */
    fun restore(food: Food) {
        change { now ->
            now.copy(custom = if (food.custom) listOf(food) + now.custom.filterNot { it.id == food.id } else now.custom, hidden = now.hidden - food.id - "off:${food.barcode}")
        }
        saveCustom()
    }

    private fun saveCustom() = write(customFile) {
        JSONObject().put("version", 1).put("foods", encodeFoods(content.value.custom)).put("hidden", JSONArray(content.value.hidden.toList()))
    }

    /** Baja los productos más consultados del país. Sigue aunque se cierre la pantalla y guarda página a página. */
    fun download() {
        if (downloading?.isActive == true) return
        downloading = scope.launch {
            val country = content.first { it.country != null }.country!!
            val old = content.value.pack.foods
            var got = emptyList<Food>()
            show(PackDownload.Running(1, PAGES, 0))
            try {
                for (page in 1..PAGES) {
                    show(PackDownload.Running(page, PAGES, got.size))
                    val result = catalog.popular(country, page)
                    got = (got + result.foods).distinctBy(Food::id)
                    if (result.last) break
                    // Una descarga a medias no puede dejar menos de lo que ya había
                    keep(country, (got + old).distinctBy(Food::id))
                }
                if (got.isEmpty()) throw FoodException(FoodProblem.Busy)
                keep(country, got)
                show(PackDownload.Done(got.size))
            } catch (e: FoodException) {
                Log.w("Nivela", "food pack incomplete", e)
                show(PackDownload.Failed(e.problem, got.size))
            }
        }
    }

    private fun show(download: PackDownload) = change { it.copy(download = download) }

    private fun keep(country: FoodCountry, foods: List<Food>) {
        val pack = Pack(foods, clock())
        // Si mientras tanto se eligió otro país, el catálogo se guarda pero no se enseña
        change { if (it.country == country) it.copy(pack = pack) else it }
        write(packFile(country)) { JSONObject().put("version", 1).put("time", pack.timeMs).put("foods", encodeFoods(foods)) }
    }

    /** Busca en Open Food Facts y guarda lo encontrado, para tenerlo después sin conexión. */
    suspend fun searchOnline(query: String): OnlineFoods = try {
        val found = catalog.search(state.value.country, query, language())
        remember(found)
        OnlineFoods(found.mapNotNull { food -> state.value.foods.firstOrNull { it.id == food.id || (it.barcode != null && it.barcode == food.barcode) } })
    } catch (e: FoodException) {
        OnlineFoods(emptyList(), e.problem)
    }

    /** Primero en este teléfono y luego en línea. */
    suspend fun lookup(barcode: String): Lookup {
        byBarcode(barcode)?.let { return Lookup.Found(it) }
        val result = catalog.product(state.value.country, barcode)
        if (result is Lookup.Found) {
            // La persona lo quitó y ahora lo vuelve a escanear: lo quiere de vuelta
            change { it.copy(hidden = it.hidden - result.food.id) }
            remember(listOf(result.food))
        }
        return result
    }

    private fun remember(foods: List<Food>) {
        if (foods.isEmpty()) return
        change { it.copy(online = (foods + it.online).distinctBy(Food::id).take(MAX_ONLINE)) }
        write(onlineFile) { JSONObject().put("version", 1).put("foods", encodeFoods(content.value.online)) }
    }

    private fun pack(json: JSONObject) = Pack(foods(json.getJSONArray("foods"), FoodOrigin.Pack), json.optLong("time"))

    /** [json] se arma al escribir, con lo último que haya. */
    private fun write(file: File, json: () -> JSONObject) {
        scope.launch(Dispatchers.IO) {
            writing.withLock {
                val target = AtomicFile(file)
                val out = try {
                    target.startWrite()
                } catch (e: IOException) {
                    Log.e("Nivela", "foods not saved", e)
                    return@withLock
                }
                try {
                    out.write(json().toString().toByteArray())
                    target.finishWrite(out)
                } catch (e: Exception) {
                    target.failWrite(out)
                    Log.e("Nivela", "foods not saved", e)
                }
            }
        }
    }

    private fun <T> read(file: File, parse: (JSONObject) -> T): T? {
        if (!file.exists()) return null
        return try {
            parse(JSONObject(AtomicFile(file).readFully().decodeToString()))
        } catch (e: Exception) {
            // Se aparta en vez de sobrescribirlo: lo que la persona escribió puede recuperarse a mano
            file.renameTo(File(file.path + ".damaged"))
            Log.e("Nivela", "foods file is damaged", e)
            null
        }
    }

    companion object {
        /** Unos 300 productos. Para bajar más, Open Food Facts pide usar sus archivos completos. */
        const val PAGES = 3
        private const val MAX_ONLINE = 300

        /** Empieza así el id de lo que creó la persona. */
        const val OWN = "own:"
    }
}

private val NAMES = mapOf(
    FoodField.Serving to "serving", FoodField.Energy to "kcal", FoodField.Carbs to "carbs", FoodField.Sugars to "sugars",
    FoodField.Fiber to "fiber", FoodField.Protein to "protein", FoodField.Fat to "fat",
)

internal fun encodeFacts(facts: Facts): JSONObject = JSONObject().apply { for ((field, name) in NAMES) putOpt(name, facts[field]) }

internal fun decodeFacts(json: JSONObject): Facts =
    NAMES.entries.fold(Facts()) { facts, (field, name) -> facts.with(field, if (json.has(name)) json.getDouble(name) else null) }

internal fun encodeFoods(foods: List<Food>): JSONArray = JSONArray().apply {
    for (f in foods) put(
        encodeFacts(f.facts).put("id", f.id).put("name", f.name).putOpt("brand", f.brand).putOpt("barcode", f.barcode)
            .putOpt("ml", true.takeIf { f.liquid }).putOpt("favorite", true.takeIf { f.favorite }),
    )
}

private fun foods(array: JSONArray, origin: FoodOrigin, custom: Boolean = false): List<Food> = List(array.length(), array::getJSONObject).mapNotNull { f ->
    val facts = decodeFacts(f)
    if (facts.carbs == null) null else Food(
        f.getString("id"), f.getString("name"), facts, if (f.has("brand")) f.getString("brand") else null, if (f.has("barcode")) f.getString("barcode") else null,
        f.optBoolean("ml"), f.optBoolean("favorite"), origin, custom,
    )
}

private fun JSONArray?.strings(): List<String> = if (this == null) emptyList() else List(length(), ::getString)
