// SPDX-License-Identifier: GPL-3.0-or-later
package dev.dawnt.nivela.watch

import android.app.RemoteInput
import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.view.ViewConfiguration
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.focusable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableDoubleStateOf
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ColorFilter
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.rotary.onRotaryScrollEvent
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.lifecycleScope
import androidx.wear.compose.foundation.lazy.ScalingLazyColumn
import androidx.wear.compose.foundation.lazy.ScalingLazyListState
import androidx.wear.compose.foundation.lazy.items
import androidx.wear.compose.foundation.lazy.rememberScalingLazyListState
import androidx.wear.compose.material3.ButtonDefaults
import androidx.wear.compose.material3.EdgeButton
import androidx.wear.compose.material3.EdgeButtonSize
import androidx.wear.compose.material3.MaterialTheme
import androidx.wear.compose.material3.ScreenScaffold
import androidx.wear.input.RemoteInputIntentHelper
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

private sealed interface Step {
    data object Foods : Step
    data class Amount(val kind: LogKind) : Step
    data class Portion(val food: Food) : Step
    data class Saved(val entry: Entry) : Step
}

/** Lo que sigue a [LogMenu]: cuál o cuánto, y guardado. Un gesto hacia la derecha vuelve al paso anterior. */
class LogActivity : ComponentActivity() {
    private val habits by lazy { Habits(this) }
    private var forget: () -> Unit = {}
    private lateinit var current: MutableState<Step>
    private var step: Step
        get() = current.value
        set(value) { current.value = value }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val kind = LogKind.entries.firstOrNull { it.name == intent.getStringExtra(KIND) } ?: return finish()
        current = mutableStateOf(if (kind == LogKind.Carbs) Step.Foods else Step.Amount(kind))
        setContent {
            MaterialTheme {
                BackHandler(onBack = ::back)
                val list = rememberScalingLazyListState()
                var query by rememberSaveable { mutableStateOf<String?>(null) }
                SwipeBack(::back) { Steps(step, list, habits, query, { query = it }, { step = it }, ::save, ::undo, ::finish) }
            }
        }
    }

    private fun back() {
        when (val now = step) {
            is Step.Amount -> if (now.kind == LogKind.Carbs) step = Step.Foods else finish()
            is Step.Portion -> step = Step.Foods
            else -> finish()
        }
    }

    private fun save(kind: LogKind, amount: Double, name: String?, keep: (() -> () -> Unit)?) {
        forget = keep?.invoke() ?: {}
        val entry = Entry(kind, amount, name, System.currentTimeMillis())
        step = Step.Saved(entry)
        setResult(RESULT_OK)
        lifecycleScope.launch { Logbook.add(applicationContext, entry) }
    }

    private fun undo(entry: Entry) {
        forget()
        // Aunque la pantalla se cierre, la orden tiene que salir
        kotlinx.coroutines.MainScope().launch { Logbook.remove(applicationContext, entry.id) }
        finish()
    }

    companion object {
        private const val KIND = "kind"
        fun of(context: Context, kind: LogKind): Intent = Intent(context, LogActivity::class.java).putExtra(KIND, kind.name)
    }
}

/** Qué se registra. Es una página de [WatchActivity], a la derecha de la cifra. */
@Composable
fun LogMenu(onPick: (LogKind) -> Unit) = Round { face ->
    Choices(stringResource(R.string.log), face) {
        for (kind in LogKind.entries) Choice({ onPick(kind) }, face) {
            Icon(kind.icon, kind.color, face.of(42))
            Words(stringResource(kind.title), Type.title, Palette.ink)
        }
    }
}

@Composable
private fun Steps(
    step: Step, list: ScalingLazyListState, habits: Habits, query: String?, onQuery: (String?) -> Unit, go: (Step) -> Unit, save: (LogKind, Double, String?, (() -> () -> Unit)?) -> Unit, undo: (Entry) -> Unit, close: () -> Unit,
) = Round { face ->
    val foods by Store.of(LocalContext.current).foods.collectAsStateWithLifecycle()
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val find = { text: String? ->
        onQuery(text)
        scope.launch { list.scrollToItem(if (text == null) 1 else 2) }
        Unit
    }
    val search = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        // Si se cierra sin escribir, se queda como estaba
        RemoteInput.getResultsFromIntent(result.data ?: return@rememberLauncherForActivityResult)?.getCharSequence(QUERY)?.toString()?.trim()
            ?.ifEmpty { null }?.let(find)
    }
    AnimatedContent(
        step, Modifier.fillMaxSize(), label = "step",
        transitionSpec = {
            (fadeIn(tween(260)) + slideInVertically(tween(320, easing = Motion.EaseOut)) { it / 14 }) togetherWith
                (fadeOut(tween(180)) + slideOutVertically(tween(220)) { it / 18 })
        },
    ) { now ->
        when (now) {
            is Step.Foods -> ScreenScaffold(list) { ScalingLazyColumn(Modifier.fillMaxSize(), list, verticalArrangement = Arrangement.spacedBy(face.of(10)), horizontalAlignment = Alignment.CenterHorizontally) {
                val color = LogKind.Carbs.color
                item { Words(stringResource(R.string.log_carbs), Type.label, Palette.muted, Modifier.padding(bottom = face.of(4))) }
                item {
                    Choice({ search.launch(searchIntent(context)) }, face) {
                        Icon(R.drawable.nivela_ic_search, color, face.of(38))
                        Words(query ?: stringResource(R.string.search), Type.title, Palette.ink, Modifier.weight(1f, fill = false))
                    }
                }
                val found = query?.let { searchFoods(foods, it) }
                if (found != null) {
                    item { Choice({ find(null) }, face) { Icon(R.drawable.nivela_ic_close, Palette.muted, face.of(38)); Words(stringResource(R.string.search_clear), Type.title, Palette.ink) } }
                    if (found.isEmpty()) item { Words(stringResource(R.string.search_none), Type.body, Palette.muted, Modifier.padding(top = face.of(12)).widthIn(max = face.of(340)), lines = 3) }
                    items(found) { FoodRow(it, habits, face, go) }
                } else {
                    item { Choice({ go(Step.Amount(LogKind.Carbs)) }, face) { Words(stringResource(R.string.log_other), Type.title, Palette.ink) } }
                    for ((title, group) in listOf(R.string.foods_mine to foods.filter { it.mine }, R.string.foods_more to foods.filterNot { it.mine })) {
                        if (group.isEmpty()) continue
                        item { Words(stringResource(title), Type.label, Palette.muted, Modifier.padding(top = face.of(18), bottom = face.of(4))) }
                        items(group) { FoodRow(it, habits, face, go) }
                    }
                }
            } }
            is Step.Amount -> KindDial(now.kind, habits, face, { go(Step.Foods) }, save)
            is Step.Portion -> now.food.run {
                var amount by remember { mutableDoubleStateOf(habits.amount(key) ?: start) }
                Dial(
                    amount, scale, LogKind.Carbs.color, if (serving == null) unit else "× ${plain(serving)} $unit", face,
                    name, { go(Step.Foods) }, stringResource(R.string.change_food),
                    stringResource(R.string.carbs_total, plain(carbsIn(amount))), { amount = it },
                ) { amount.let { save(LogKind.Carbs, carbsIn(it), logged(it)) { habits.keep(key, it, LogKind.Carbs, null) } } }
            }
            is Step.Saved -> SavedStep(now.entry, face, { undo(now.entry) }, close)
        }
    }
}

private const val QUERY = "query"

/** El teclado del reloj, que también deja dictar. */
private fun searchIntent(context: Context): Intent = RemoteInputIntentHelper.createActionRemoteInputIntent().also {
    RemoteInputIntentHelper.putTitleExtra(it, context.getString(R.string.search_hint))
    RemoteInputIntentHelper.putRemoteInputsExtra(it, listOf(RemoteInput.Builder(QUERY).setLabel(context.getString(R.string.search_hint)).build()))
}

@Composable
private fun FoodRow(food: Food, habits: Habits, face: Face, go: (Step) -> Unit) = Choice({ go(Step.Portion(food)) }, face) {
    Pair(listOfNotNull(food.name, food.brand).joinToString(", "), "${plain(food.carbsIn(habits.amount(food.key) ?: food.start))} g", LogKind.Carbs.color)
}

@Composable
private fun Choices(title: String, face: Face, rows: @Composable () -> Unit) = Column(
    Modifier.fillMaxSize().padding(top = face.of(38), bottom = face.of(38)),
    verticalArrangement = Arrangement.spacedBy(face.of(10), Alignment.CenterVertically),
    horizontalAlignment = Alignment.CenterHorizontally,
) {
    Words(title, Type.label, Palette.muted, Modifier.widthIn(max = face.of(240)))
    rows()
}

@Composable
private fun Choice(onClick: () -> Unit, face: Face, content: @Composable RowScope.() -> Unit) = Row(
    Modifier.width(face.of(364)).height(maxOf(48.dp, face.of(100))).clip(CircleShape).background(Palette.row)
        .clickable(role = Role.Button, onClick = onClick).padding(horizontal = face.of(32)),
    verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(face.of(18)), content = content,
)

@Composable
fun Icon(id: Int, color: Color, size: androidx.compose.ui.unit.Dp) =
    Image(painterResource(id), null, Modifier.size(size), colorFilter = ColorFilter.tint(color))

/** «(1.5 × 30 g)» no se parte en dos líneas. */
private fun String.tied() = lastIndexOf(" (").let { if (it < 0) this else take(it + 1) + drop(it + 1).replace(' ', '\u00A0') }

/** El nombre, hasta en dos líneas, y a la derecha lo que suma. */
@Composable
private fun RowScope.Pair(name: String, amount: String, color: Color) {
    Words(name, Type.title.copy(textAlign = TextAlign.Start, fontSize = 15.sp), Palette.ink, Modifier.weight(1f), lines = 2)
    Words(amount, Type.title, color)
}

/** Insulina, ejercicio o carbohidratos sueltos. Cada tipo lleva su cantidad, también mientras se cambia de uno a otro. */
@Composable
private fun KindDial(kind: LogKind, habits: Habits, face: Face, toFoods: () -> Unit, save: (LogKind, Double, String?, (() -> () -> Unit)?) -> Unit) {
    var type by remember { mutableStateOf(habits.type(kind)) }
    val amounts = remember { mutableStateMapOf<LogType?, Double>() }
    val key = type?.name ?: kind.name
    val amount = amounts[type] ?: habits.amount(key) ?: type?.start ?: kind.start
    val name = type?.logged?.let { stringResource(it) }
    Dial(
        amount, kind.scale, kind.color, kind.short, face,
        stringResource(type?.label ?: kind.title), { type?.let { type = kind.types[(kind.types.indexOf(it) + 1) % kind.types.size] } ?: toFoods() },
        stringResource(if (type == null) R.string.change_food else R.string.change_type),
        if (type == null) stringResource(R.string.log_carbs_unit) else null, { amounts[type] = it },
    ) { save(kind, amount, name) { habits.keep(key, amount, kind, type) } }
}

@Composable
private fun SavedStep(entry: Entry, face: Face, undo: () -> Unit, close: () -> Unit) {
    val confirmed by Logbook.confirmed.collectAsStateWithLifecycle()
    val there = Logbook.pathOf(entry) in confirmed
    var late by remember { mutableStateOf(false) }
    val haptics = LocalHapticFeedback.current
    LaunchedEffect(Unit) {
        haptics.performHapticFeedback(HapticFeedbackType.Confirm)
        delay(3_000)
        late = true
        delay(4_000)
        close()
    }
    val context = LocalContext.current
    Column(Modifier.fillMaxSize(), horizontalAlignment = Alignment.CenterHorizontally) {
        Column(
            Modifier.weight(1f).padding(top = face.of(34)).widthIn(max = face.of(360)),
            verticalArrangement = Arrangement.spacedBy(face.of(8), Alignment.CenterVertically),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            Icon(R.drawable.nivela_ic_check, Palette.zone(Zone.InRange), face.of(64))
            Words(stringResource(R.string.logged), Type.label, Palette.muted)
            Words("${entry.name?.tied() ?: stringResource(entry.kind.title)}, ${plain(entry.amount)}\u00A0${entry.kind.short}", Type.title, entry.kind.color, lines = 3)
            // Solo se avisa si el teléfono tarda: lo normal es que conteste enseguida
            Words(
                if (late && !there) stringResource(R.string.log_waiting) else stringResource(R.string.logged_at, context.clock(entry.atMs)),
                Type.body, Palette.muted, lines = 2,
            )
        }
        EdgeButton(
            onClick = undo, buttonSize = EdgeButtonSize.Medium,
            colors = ButtonDefaults.buttonColors(containerColor = Palette.subtle, contentColor = Palette.ink),
        ) { Words(stringResource(R.string.undo), Type.title, Palette.ink) }
    }
}
