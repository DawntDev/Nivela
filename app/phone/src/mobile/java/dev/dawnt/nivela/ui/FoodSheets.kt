// SPDX-License-Identifier: GPL-3.0-or-later
package dev.dawnt.nivela.ui

import android.Manifest
import android.content.ActivityNotFoundException
import android.content.Context
import android.content.pm.PackageManager
import android.util.Log
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.annotation.StringRes
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.ContextCompat
import androidx.core.os.ConfigurationCompat
import dev.dawnt.nivela.data.FoodLibrary
import dev.dawnt.nivela.data.FoodProblem
import dev.dawnt.nivela.data.FoodStore
import dev.dawnt.nivela.data.LabelOcr
import dev.dawnt.nivela.data.Lookup
import dev.dawnt.nivela.data.PackDownload
import dev.dawnt.nivela.data.Settings
import dev.dawnt.nivela.domain.EventKind
import dev.dawnt.nivela.domain.Facts
import dev.dawnt.nivela.domain.Food
import dev.dawnt.nivela.domain.FoodCountry
import dev.dawnt.nivela.domain.FoodField
import dev.dawnt.nivela.domain.FoodOrigin
import dev.dawnt.nivela.domain.LabelBasis
import dev.dawnt.nivela.domain.NutritionDiff
import dev.dawnt.nivela.domain.apply
import dev.dawnt.nivela.domain.computeNutritionDiff
import dev.dawnt.nivela.domain.limitsOf
import dev.dawnt.nivela.domain.normalizeBarcode
import dev.dawnt.nivela.domain.searchFoods
import java.io.File
import java.util.Locale
import java.util.UUID
import kotlinx.coroutines.launch
import tk.glucodata.NivelaQr
import tk.glucodata.R

@get:StringRes
private val FoodProblem.message: Int
    get() = when (this) {
        FoodProblem.Offline -> R.string.nivela_food_offline
        FoodProblem.Busy -> R.string.nivela_food_busy
    }

@Composable
private fun appLocale(): Locale = ConfigurationCompat.getLocales(LocalConfiguration.current)[0] ?: Locale.getDefault()

/** Abre la cámara para un código de barras; null en las variantes que no traen ZXing, donde se escribe a mano. */
@Composable
private fun rememberBarcodeScanner(onCode: (String) -> Unit): (() -> Unit)? {
    val contract = remember { NivelaQr.barcode() } ?: return null
    val prompt = stringResource(R.string.nivela_food_scan_prompt)
    val launcher = rememberLauncherForActivityResult(contract) { text: String? -> text?.let(::normalizeBarcode)?.let(onCode) }
    return { launcher.launch(prompt) }
}

/**
 * Lo que hace falta para pasar de un código de barras a un alimento: si existe se abre, y si no, el editor sale con
 * el código ya puesto.
 */
private class BarcodeFinder(val scan: (() -> Unit)?, val busy: Boolean, val error: Int?, val find: (String) -> Unit)

@Composable
private fun rememberBarcodeFinder(nav: Nav, actions: NivelaActions): BarcodeFinder {
    val scope = rememberCoroutineScope()
    var busy by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<Int?>(null) }
    val missing = stringResource(R.string.nivela_food_missing_code)
    val find = { code: String ->
        if (!busy) {
            busy = true
            error = null
            scope.launch {
                when (val result = actions.foods.lookup(code)) {
                    is Lookup.Found -> nav.openFood(result.food.id)
                    is Lookup.Missing -> {
                        nav.editFood(FoodDraft(null, result.name.orEmpty(), result.brand.orEmpty(), code, result.facts, result.liquid))
                        nav.toast = Toast(missing)
                    }
                    is Lookup.Failed -> error = result.problem.message
                }
                busy = false
            }
        }
    }
    return BarcodeFinder(rememberBarcodeScanner(find), busy, error, find)
}

/** En la hoja de registrar comida: buscar, escanear y los favoritos, sin estorbar a quien solo escribe gramos. */
@Composable
fun FoodShortcuts(library: FoodLibrary, nav: Nav, actions: NivelaActions) {
    val colors = NivelaTheme.colors
    val finder = rememberBarcodeFinder(nav, actions)
    Row(Modifier.fillMaxWidth(), Arrangement.spacedBy(10.dp), Alignment.CenterVertically) {
        Pressable({ nav.show(Sheet.Foods) }, colors.surfaceSubtle, colors.ink, Modifier.weight(1f).heightIn(min = 54.dp), RoundedCornerShape(18.dp), Alignment.CenterStart) {
            Row(Modifier.padding(horizontal = 16.dp, vertical = 12.dp), verticalAlignment = Alignment.CenterVertically) {
                Icon(R.drawable.nivela_ic_search, colors.ink, size = 22.dp)
                Text(stringResource(R.string.nivela_food_find), NivelaType.label, colors.ink, Modifier.padding(start = 12.dp))
            }
        }
        finder.scan?.let { RoundButton(R.drawable.nivela_ic_barcode, stringResource(R.string.nivela_food_scan), colors.ink, it, background = colors.surfaceSubtle) }
    }
    if (finder.busy) Status(R.string.nivela_food_searching)
    finder.error?.let { Failure(it) }
    val favorites = library.foods.filter { it.favorite }.take(3)
    if (favorites.isNotEmpty()) Column { for (food in favorites) FoodRow(food, nav) }
}

@Composable
private fun Status(@StringRes text: Int) = Text(stringResource(text), NivelaType.small, NivelaTheme.colors.muted, Modifier.semantics { liveRegion = LiveRegionMode.Polite })

@Composable
private fun Failure(@StringRes text: Int) = Text(stringResource(text), NivelaType.smallStrong, NivelaTheme.colors.zones.veryHigh, Modifier.semantics { liveRegion = LiveRegionMode.Assertive })

@Composable
private fun FoodRow(food: Food, nav: Nav) {
    val colors = NivelaTheme.colors
    Pressable({ nav.openFood(food.id) }, Color.Transparent, colors.ink, Modifier.fillMaxWidth(), RoundedCornerShape(14.dp), Alignment.CenterStart) {
        Row(Modifier.fillMaxWidth().heightIn(min = 60.dp).padding(horizontal = 4.dp, vertical = 8.dp), verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text(listOfNotNull(food.name, food.brand).joinToString(", "), NivelaType.label, colors.ink, maxLines = 2)
                Text(stringResource(R.string.nivela_food_per_100, plain(food.facts.carbs!!), food.unit), NivelaType.small, colors.muted)
            }
            if (food.favorite) {
                val favorite = stringResource(R.string.nivela_food_favorite)
                Icon(R.drawable.nivela_ic_star, colors.carbs, Modifier.padding(horizontal = 8.dp).semantics { contentDescription = favorite })
            }
            Icon(R.drawable.nivela_ic_chevron, colors.muted)
        }
    }
}

/** Filas que se pintan de una vez; para ver más se escribe. */
private const val ROWS = 40

/** La biblioteca: buscar en el teléfono y en línea, escanear, crear y elegir el país. */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun FoodsSheet(ui: NivelaUi, nav: Nav, actions: NivelaActions) = SheetFrame(stringResource(R.string.nivela_foods), nav, full = true) {
    val colors = NivelaTheme.colors
    val library = ui.foods
    val scope = rememberCoroutineScope()
    val keyboard = LocalSoftwareKeyboardController.current
    val finder = rememberBarcodeFinder(nav, actions)
    var query by rememberSaveable { mutableStateOf("") }
    /** Ids de lo último que se encontró en línea; null si no se ha buscado lo que está escrito. */
    var online by rememberSaveable { mutableStateOf<List<String>?>(null) }
    var busy by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<Int?>(null) }
    val found = remember(library.foods, query) { searchFoods(library.foods, query) }

    fun searchOnline() {
        val text = query.trim()
        if (busy || text.length < 2) return
        keyboard?.hide()
        error = null
        normalizeBarcode(text)?.let { return finder.find(it) }
        busy = true
        scope.launch {
            val result = actions.foods.search(text)
            busy = false
            if (query.trim() != text) return@launch
            error = result.problem?.message
            online = if (result.problem == null) result.foods.map { it.id } else null
        }
    }

    SearchField(query, { query = it; online = null; error = null }, label = stringResource(R.string.nivela_food_search))
    FlowRow(Modifier.fillMaxWidth(), Arrangement.spacedBy(8.dp), Arrangement.spacedBy(8.dp)) {
        finder.scan?.let { PillButton(stringResource(R.string.nivela_food_scan), R.drawable.nivela_ic_barcode, colors.surface, colors.ink, it) }
        PillButton(stringResource(R.string.nivela_food_new), R.drawable.nivela_ic_plus, colors.surface, colors.ink, { nav.editFood(newDraft(query)) })
    }
    if (finder.busy) Status(R.string.nivela_food_searching)
    finder.error?.let { Failure(it) }

    val results = online
    if (results != null) {
        val foods = results.mapNotNull { id -> library.foods.firstOrNull { it.id == id } }
        if (foods.isEmpty()) Text(stringResource(R.string.nivela_food_none_online, query.trim()), NivelaType.body, colors.muted, Modifier.semantics { liveRegion = LiveRegionMode.Polite })
        else {
            SectionHeader(stringResource(R.string.nivela_food_online_results), null, Modifier.semantics { liveRegion = LiveRegionMode.Polite })
            FoodList(foods, nav)
        }
    }
    val local = if (results == null) found else found.filter { it.id !in results }
    if (local.isEmpty() && query.isNotBlank() && results == null) Text(stringResource(R.string.nivela_food_none, query.trim()), NivelaType.body, colors.muted)
    if (local.isNotEmpty()) {
        if (results != null) SectionHeader(stringResource(R.string.nivela_foods_saved), null)
        FoodList(local.take(ROWS), nav)
    }
    if (local.size > ROWS) Text(stringResource(R.string.nivela_food_more, count(R.plurals.nivela_foods_count, local.size)), NivelaType.small, colors.muted)
    if (results == null) WideButton(
        stringResource(if (busy) R.string.nivela_food_searching else R.string.nivela_food_search_online), { searchOnline() },
        primary = local.isEmpty(), enabled = !busy && query.trim().length >= 2, icon = R.drawable.nivela_ic_search,
    )
    error?.let { Failure(it) }
    if (query.isBlank()) FoodCatalog(ui, actions)
}

private fun newDraft(query: String): FoodDraft = normalizeBarcode(query)?.let { FoodDraft(barcode = it) } ?: FoodDraft(name = query.trim())

@Composable
private fun FoodList(foods: List<Food>, nav: Nav) = Card(padding = androidx.compose.foundation.layout.PaddingValues(horizontal = 14.dp, vertical = 4.dp)) {
    foods.forEachIndexed { i, food ->
        if (i > 0) Divider()
        FoodRow(food, nav)
    }
}

@Composable
private fun count(plural: Int, count: Int): String = pluralStringResource(plural, count, String.format(appLocale(), "%,d", count))

/** País, lo que hay guardado y la descarga del catálogo. Se usa en Ajustes y al pie de la biblioteca. */
@Composable
fun FoodCatalog(ui: NivelaUi, actions: NivelaActions, shown: Set<Setting> = Setting.entries.toSet(), onManage: (() -> Unit)? = null) {
    val library = ui.foods
    val locale = appLocale()
    val country = library.country.label(locale)
    val running = library.download as? PackDownload.Running
    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
        val rows = listOf<(@Composable () -> Unit)?>(
            if (Setting.FoodCountry !in shown) null else { { CountryRow(ui.settings, library.country, locale, actions, enabled = running == null) } },
            if (Setting.FoodPack !in shown) null else {
                {
                    val pack = if (library.packSize == 0) stringResource(R.string.nivela_foods_pack_none)
                    else stringResource(R.string.nivela_foods_pack_have, count(R.plurals.nivela_food_products, library.packSize), rememberDates().date(library.packMs))
                    SettingRow(R.drawable.nivela_ic_layers, stringResource(R.string.nivela_foods_saved), "${count(R.plurals.nivela_foods_count, library.foods.size)}. $pack")
                }
            },
        )
        if (rows.any { it != null }) RowsCard(*rows.toTypedArray())
        if (Setting.FoodPack in shown) {
            WideButton(
                if (running != null) stringResource(R.string.nivela_foods_downloading, running.page, running.pages)
                else stringResource(if (library.packSize > 0) R.string.nivela_foods_update else R.string.nivela_foods_download, country),
                actions.foods::download, enabled = running == null, icon = R.drawable.nivela_ic_download,
            )
            DownloadStatus(library.download)
        }
        if (onManage != null && Setting.FoodLibrary in shown) WideButton(stringResource(R.string.nivela_foods_manage), onManage, primary = false, icon = R.drawable.nivela_ic_food)
        Text(stringResource(R.string.nivela_foods_license), NivelaType.small, NivelaTheme.colors.muted, Modifier.padding(horizontal = 4.dp))
    }
}

@Composable
private fun DownloadStatus(download: PackDownload) {
    val colors = NivelaTheme.colors
    when (download) {
        PackDownload.Idle -> Unit
        is PackDownload.Running -> {
            // Cada página cuenta desde que empieza: la primera puede tardar 10 s y la barra no debe parecer parada
            val part = (download.page - 0.5f) / download.pages
            Box(
                Modifier.fillMaxWidth().height(8.dp).clip(CircleShape).drawBehind {
                    drawRect(colors.surfaceSubtle)
                    drawRoundRect(colors.accent, size = Size(size.width * part, size.height), cornerRadius = CornerRadius(size.height / 2))
                },
            )
        }
        is PackDownload.Done -> Text(
            stringResource(R.string.nivela_foods_download_done, count(R.plurals.nivela_food_products, download.foods)), NivelaType.smallStrong, colors.okText,
            Modifier.padding(horizontal = 4.dp).semantics { liveRegion = LiveRegionMode.Polite },
        )
        is PackDownload.Failed -> {
            val why = stringResource(download.problem.message)
            Text(
                if (download.saved == 0) stringResource(R.string.nivela_foods_download_failed, why)
                else stringResource(R.string.nivela_foods_download_partial, count(R.plurals.nivela_food_products, download.saved), why),
                NivelaType.smallStrong, colors.zones.veryHigh, Modifier.padding(horizontal = 4.dp).semantics { liveRegion = LiveRegionMode.Polite },
            )
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun CountryRow(settings: Settings, country: FoodCountry, locale: Locale, actions: NivelaActions, enabled: Boolean) {
    val colors = NivelaTheme.colors
    var choosing by rememberSaveable { mutableStateOf(false) }
    val name = country.label(locale)
    Column {
        SettingRow(R.drawable.nivela_ic_pin, stringResource(R.string.nivela_foods_country), if (settings.foodCountry == null) stringResource(R.string.nivela_foods_country_auto, name) else name) {
            SmallButton(stringResource(if (choosing) R.string.nivela_close else R.string.nivela_foods_change), { choosing = !choosing })
        }
        if (choosing) FlowRow(Modifier.selectableGroup().padding(bottom = 14.dp), Arrangement.spacedBy(8.dp), Arrangement.spacedBy(8.dp)) {
            for (option in FoodCountry.entries) Choice(option.label(locale), option == country, enabled) {
                actions.update { it.copy(foodCountry = option.name.takeIf { option != FoodCountry.detect() }) }
                choosing = false
            }
        }
    }
}

/** Una opción de varias, como las de tipo de registro. */
@Composable
fun Choice(text: String, selected: Boolean, enabled: Boolean = true, onClick: () -> Unit) {
    val colors = NivelaTheme.colors
    Box(
        Modifier.clip(CircleShape).background(if (selected) colors.accent else colors.surfaceSubtle)
            .selectable(selected, enabled, Role.RadioButton, onClick).heightIn(min = 48.dp).padding(horizontal = 16.dp, vertical = 12.dp),
        Alignment.Center,
    ) { Text(text, NivelaType.smallStrong, if (selected) colors.onAccent else colors.ink) }
}

internal fun decimal(text: String) = text.replace(',', '.').toDoubleOrNull()
private fun digits(text: String, length: Int = 6) = text.filter { it.isDigit() || it == '.' || it == ',' }.take(length)

/** Cuánto se comió: por porciones o por peso, con los carbohidratos calculados al momento. */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun FoodSheet(ui: NivelaUi, state: DashboardState, nav: Nav, actions: NivelaActions) {
    val colors = NivelaTheme.colors
    // Al eliminarlo desaparece antes de que la hoja termine de bajar
    val current = ui.foods.foods.firstOrNull { it.id == nav.food }
    var last by remember(nav.food) { mutableStateOf(current) }
    if (current != null && current != last) last = current
    val food = last ?: return SheetFrame(stringResource(R.string.nivela_foods), nav) { }
    val serving = food.facts.serving
    var byServing by rememberSaveable(food.id, serving == null) { mutableStateOf(serving != null) }
    var text by rememberSaveable(food.id, byServing) { mutableStateOf(if (byServing) "1" else plain(serving ?: 100.0)) }
    val amount = decimal(text)?.takeIf { it > 0 && it <= if (byServing) 50.0 else 5_000.0 }
    val weight = if (byServing) amount?.times(serving ?: 0.0) else amount
    val carbs = weight?.let(food::carbsIn)
    val step = if (byServing) 0.5 else 10.0
    val change = { by: Double -> text = plain(((decimal(text) ?: 0.0) + by).coerceIn(step, if (byServing) 50.0 else 5_000.0)) }
    val measure = stringResource(if (food.liquid) R.string.nivela_food_milliliters else R.string.nivela_food_grams)
    val logged = stringResource(R.string.nivela_logged)
    val deleted = stringResource(R.string.nivela_food_deleted, food.name)
    val context = LocalContext.current
    val describe = momentText()

    SheetFrame(food.name, nav) {
        food.brand?.let { Text(it, NivelaType.body, colors.muted) }
        if (serving != null) Segmented(
            listOf(true to stringResource(R.string.nivela_food_servings), false to measure), byServing, { byServing = it }, measure,
        )
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            RoundButton(R.drawable.nivela_ic_minus, stringResource(R.string.nivela_less), colors.ink, { change(-step) }, background = colors.surfaceSubtle)
            Field(
                if (byServing) stringResource(R.string.nivela_food_servings) else "$measure (${food.unit})", text, { text = digits(it) }, "0", Modifier.weight(1f),
                KeyboardOptions(keyboardType = KeyboardType.Decimal),
            )
            RoundButton(R.drawable.nivela_ic_plus, stringResource(R.string.nivela_more), colors.ink, { change(step) }, background = colors.surfaceSubtle)
        }
        if (byServing) Text(stringResource(R.string.nivela_food_serving_of, "${plain(serving!!)} ${food.unit}"), NivelaType.small, colors.muted)
        val total = carbs?.let { plain(it) } ?: "--"
        Text(stringResource(R.string.nivela_food_carbs_total, total), NivelaType.metric.copy(fontSize = 30.sp, lineHeight = 36.sp), colors.carbs, Modifier.semantics { liveRegion = LiveRegionMode.Polite })
        MomentPicker(nav.moment, state.nowMs) { nav.moment = it }
        WideButton(stringResource(R.string.nivela_food_log, total), {
            // El nombre ya dice cuánto fue: en el diario se lee sin abrir el alimento
            val how = if (byServing) "${plain(amount!!)} × ${plain(serving!!)} ${food.unit}" else "${plain(weight!!)} ${food.unit}"
            val name = "${food.name} ($how)"
            val at = nav.moment.takeUnless { it.isNow }?.ms(state.nowMs)
            val id = actions.addEvent(EventKind.Carbs, carbs, name, at)
            nav.closeAll()
            nav.toast = Toast(logged.format(listOfNotNull(context.getString(R.string.nivela_event_amount, name, "$total g"), at?.let { describe(it, state.nowMs) }).joinToString(", "))) { actions.removeEvent(id) }
        }, enabled = carbs != null)
        FactsTable(food)
        Text(stringResource(sourceOf(food, ui.foods.country)), NivelaType.small, colors.muted)
        FlowRow(Modifier.fillMaxWidth(), Arrangement.spacedBy(8.dp), Arrangement.spacedBy(8.dp)) {
            val on = stringResource(if (food.favorite) R.string.nivela_active else R.string.nivela_no)
            PillButton(
                stringResource(R.string.nivela_food_favorite), if (food.favorite) R.drawable.nivela_ic_star else R.drawable.nivela_ic_star_outline, colors.surfaceSubtle,
                if (food.favorite) colors.carbs else colors.ink, { actions.foods.save(food.copy(favorite = !food.favorite)) }, Modifier.semantics { stateDescription = on },
            )
            PillButton(stringResource(R.string.nivela_food_edit), R.drawable.nivela_ic_edit, colors.surfaceSubtle, colors.ink, { nav.editFood(FoodDraft.of(food)) })
            PillButton(stringResource(R.string.nivela_food_delete), R.drawable.nivela_ic_trash, colors.surfaceSubtle, colors.ink, {
                actions.foods.remove(food)
                nav.close()
                nav.toast = Toast(deleted) { actions.foods.restore(food) }
            })
        }
    }
}

@StringRes
private fun sourceOf(food: Food, country: FoodCountry): Int = when {
    food.custom -> R.string.nivela_food_from_mine
    food.origin == FoodOrigin.Base -> if (country == FoodCountry.US) R.string.nivela_food_from_base else R.string.nivela_food_from_base_net
    else -> R.string.nivela_food_from_off
}

@Composable
private fun FactsTable(food: Food) {
    val colors = NivelaTheme.colors
    Column(Modifier.fillMaxWidth().background(colors.surfaceSubtle, RoundedCornerShape(18.dp)).padding(horizontal = 16.dp, vertical = 10.dp)) {
        Text(stringResource(R.string.nivela_food_values, food.unit), NivelaType.smallStrong, colors.ink, Modifier.padding(vertical = 4.dp).semantics { heading() })
        for (field in FoodField.entries) {
            val value = food.facts[field]
            if (field != FoodField.Serving && value != null) Row(Modifier.fillMaxWidth().padding(vertical = 3.dp).semantics(mergeDescendants = true) { }) {
                Text(stringResource(field.label), NivelaType.small, colors.ink, Modifier.weight(1f))
                Text("${plain(value)} ${field.unitLabel(food.unit)}", NivelaType.small, colors.ink)
            }
        }
    }
}

/** Toma la foto de una etiqueta con la app de cámara del teléfono, a resolución completa. */
@Composable
private fun rememberLabelCamera(onPhoto: (File) -> Unit, onProblem: (Int) -> Unit): () -> Unit {
    val context = LocalContext.current
    // Con poca memoria, Android puede cerrar Nivela mientras la cámara está abierta
    var path by rememberSaveable { mutableStateOf<String?>(null) }
    val take = rememberLauncherForActivityResult(ActivityResultContracts.TakePicture()) { taken -> path?.takeIf { taken }?.let { onPhoto(File(it)) } }
    val start = {
        val photo = LabelOcr.newPhoto(context)
        path = photo.path
        try {
            take.launch(LabelOcr.uriOf(context, photo))
        } catch (e: ActivityNotFoundException) {
            Log.w("Nivela", "no camera app", e)
            onProblem(R.string.nivela_food_photo_no_app)
        }
    }
    val ask = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted -> if (granted) start() else onProblem(R.string.nivela_food_photo_camera) }
    return { if (cameraNeedsPermission(context)) ask.launch(Manifest.permission.CAMERA) else start() }
}

/** Abrir la app de cámara no pide permiso, salvo si el manifiesto lo declara; lo hacen las variantes con ZXing. */
private fun cameraNeedsPermission(context: Context): Boolean {
    if (ContextCompat.checkSelfPermission(context, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED) return false
    @Suppress("DEPRECATION")
    val declared = context.packageManager.getPackageInfo(context.packageName, PackageManager.GET_PERMISSIONS).requestedPermissions
    return declared != null && Manifest.permission.CAMERA in declared
}

/** Los campos del editor tal como se escriben, en el orden de [FoodField]. */
private fun textsOf(facts: Facts): List<String> = FoodField.entries.map { field -> facts[field]?.let(::plain).orEmpty() }

private fun factsOf(texts: List<String>): Facts = FoodField.entries.foldIndexed(Facts()) { i, facts, field -> facts.with(field, decimal(texts[i])) }

/**
 * Crea o cambia un alimento. En uno que ya tiene cifras, la foto de la etiqueta nunca escribe encima: enseña antes
 * qué cambiaría.
 */
@Composable
fun FoodEditSheet(nav: Nav, actions: NivelaActions) {
    val draft = nav.draft ?: FoodDraft()
    val colors = NivelaTheme.colors
    val scope = rememberCoroutineScope()
    val key = draft.encode()
    var name by rememberSaveable(key) { mutableStateOf(draft.name) }
    var brand by rememberSaveable(key) { mutableStateOf(draft.brand) }
    var barcode by rememberSaveable(key) { mutableStateOf(draft.barcode) }
    var liquid by rememberSaveable(key) { mutableStateOf(draft.liquid) }
    var texts by rememberSaveable(key) { mutableStateOf(ArrayList(textsOf(draft.facts)) as List<String>) }
    var note by rememberSaveable(key) { mutableStateOf<Int?>(null) }
    var failed by rememberSaveable(key) { mutableStateOf(false) }
    var reading by remember { mutableStateOf(false) }
    var diff by remember { mutableStateOf<NutritionDiff?>(null) }
    val unit = if (liquid) "ml" else "g"
    val facts = factsOf(texts)

    fun say(text: Int, bad: Boolean) {
        note = text
        failed = bad
    }

    val camera = rememberLabelCamera({ photo ->
        reading = true
        note = null
        scope.launch {
            val label = try {
                actions.foods.readLabel(photo)
            } catch (e: Exception) {
                if (e is kotlinx.coroutines.CancellationException) throw e
                Log.e("Nivela", "label not read", e)
                null
            } finally {
                reading = false
            }
            // Las cifras de ahora: se pudo escribir mientras la cámara estaba abierta
            val now = factsOf(texts)
            when {
                label == null -> say(R.string.nivela_food_photo_none, bad = true)
                label.needsServing(now.serving) -> say(R.string.nivela_food_photo_serving, bad = true)
                else -> {
                    val changes = computeNutritionDiff(now, label.per100(now.serving))
                    val doubt = if (label.basis == LabelBasis.Unknown) R.string.nivela_food_photo_filled_unknown else R.string.nivela_food_photo_filled
                    if (changes.changes.isEmpty() && changes.unchanged.isEmpty()) say(R.string.nivela_food_photo_none, bad = true)
                    else {
                        if (draft.id == null && FoodField.entries.all { now[it] == null }) liquid = label.liquid
                        say(doubt, bad = label.basis == LabelBasis.Unknown)
                        if (draft.id != null || changes.changes.any { it.before != null }) diff = changes
                        else texts = textsOf(now.apply(changes, FoodField.entries.toSet()))
                    }
                }
            }
        }
    }, { say(it, bad = true) })

    diff?.let { changes ->
        NutritionDiffSheet(changes, unit, nav, { accepted ->
            texts = textsOf(factsOf(texts).apply(changes, accepted))
            diff = null
        }, {
            diff = null
            note = null
        })
        return
    }

    val code = normalizeBarcode(barcode)
    val wrong = FoodField.entries.filterIndexed { i, field -> texts[i].isNotEmpty() && facts[field].let { it == null || it !in limitsOf(field) } }
    val codeWrong = barcode.isNotBlank() && code == null
    val saved = stringResource(R.string.nivela_food_saved, name.trim())
    SheetFrame(stringResource(if (draft.id == null) R.string.nivela_food_new else R.string.nivela_food_edit_title), nav, full = true) {
        if (LabelOcr.supported) {
            WideButton(
                stringResource(if (reading) R.string.nivela_food_photo_reading else if (draft.id == null) R.string.nivela_food_photo else R.string.nivela_food_photo_update),
                camera, enabled = !reading, icon = R.drawable.nivela_ic_camera,
            )
            val shown = note
            if (shown == null) Text(stringResource(R.string.nivela_food_photo_note), NivelaType.small, colors.muted)
            else if (failed) Failure(shown) else Text(stringResource(shown), NivelaType.smallStrong, colors.okText, Modifier.semantics { liveRegion = LiveRegionMode.Polite })
        }
        Card {
            val hint = stringResource(R.string.nivela_food_optional)
            val words = KeyboardOptions(KeyboardCapitalization.Sentences)
            Column(verticalArrangement = Arrangement.spacedBy(14.dp)) {
                Field(stringResource(R.string.nivela_food_name), name, { name = it.take(80) }, stringResource(R.string.nivela_food_name_hint), keyboard = words)
                Field(stringResource(R.string.nivela_food_brand), brand, { brand = it.take(60) }, hint, keyboard = words)
                Field(stringResource(R.string.nivela_food_barcode), barcode, { barcode = it.filter(Char::isDigit).take(14) }, hint, keyboard = KeyboardOptions(keyboardType = KeyboardType.Number))
                if (codeWrong) Failure(R.string.nivela_food_bad_number, stringResource(R.string.nivela_food_barcode).lowercase())
            }
        }
        Card {
            Column(verticalArrangement = Arrangement.spacedBy(14.dp)) {
                Text(stringResource(R.string.nivela_food_values, unit), NivelaType.label, colors.ink, Modifier.semantics { heading() })
                Segmented(listOf(false to "g", true to "ml"), liquid, { liquid = it }, stringResource(R.string.nivela_food_measured))
                val perRow = if (LocalDensity.current.fontScale > 1.3f) 1 else 2
                // Primero lo que hace falta para contar
                val order = listOf(FoodField.Carbs, FoodField.Serving, FoodField.Sugars, FoodField.Fiber, FoodField.Protein, FoodField.Fat, FoodField.Energy)
                for (row in order.chunked(perRow)) Row(Modifier.fillMaxWidth(), Arrangement.spacedBy(12.dp)) {
                    for (field in row) Field(
                        "${stringResource(field.label)} (${field.unitLabel(unit)})", texts[field.ordinal],
                        { new -> texts = ArrayList(texts).also { it[field.ordinal] = digits(new) } }, if (field == FoodField.Carbs) "0" else "--",
                        Modifier.weight(1f), KeyboardOptions(keyboardType = KeyboardType.Decimal),
                    )
                    if (row.size < perRow) Box(Modifier.weight(1f))
                }
                if (wrong.isNotEmpty()) Failure(R.string.nivela_food_bad_number, wrong.map { stringResource(it.label).lowercase() }.joinToString(", "))
                else if (facts.carbsDoNotFit) Failure(R.string.nivela_food_does_not_fit)
            }
        }
        WideButton(stringResource(R.string.nivela_save), {
            val food = Food(
                draft.id ?: "${FoodStore.OWN}${UUID.randomUUID()}", name.trim(), facts, brand.trim().ifEmpty { null }, code, liquid, draft.favorite, custom = true,
            )
            actions.foods.save(food)
            // Queda abierto el alimento, listo para registrarlo
            nav.close()
            nav.openFood(food.id)
            nav.toast = Toast(saved)
        }, enabled = !reading && name.isNotBlank() && facts.carbs != null && wrong.isEmpty() && !codeWrong)
    }
}

@Composable
private fun Failure(@StringRes text: Int, detail: String) =
    Text(stringResource(text, detail), NivelaType.smallStrong, NivelaTheme.colors.zones.veryHigh, Modifier.semantics { liveRegion = LiveRegionMode.Polite })
