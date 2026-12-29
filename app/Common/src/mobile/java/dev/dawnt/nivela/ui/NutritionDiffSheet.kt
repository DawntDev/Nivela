// SPDX-License-Identifier: GPL-3.0-or-later
package dev.dawnt.nivela.ui

import androidx.activity.compose.BackHandler
import androidx.annotation.StringRes
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.unit.dp
import dev.dawnt.nivela.domain.FoodField
import dev.dawnt.nivela.domain.NutritionChange
import dev.dawnt.nivela.domain.NutritionDiff
import tk.glucodata.R

@get:StringRes
val FoodField.label: Int
    get() = when (this) {
        FoodField.Serving -> R.string.nivela_food_field_serving
        FoodField.Carbs -> R.string.nivela_food_field_carbs
        FoodField.Sugars -> R.string.nivela_food_field_sugars
        FoodField.Fiber -> R.string.nivela_food_field_fiber
        FoodField.Protein -> R.string.nivela_food_field_protein
        FoodField.Fat -> R.string.nivela_food_field_fat
        FoodField.Energy -> R.string.nivela_food_field_energy
    }

/** [unit] es en lo que se mide el alimento, g o ml: solo cambia la porción. */
fun FoodField.unitLabel(unit: String): String = when (this) {
    FoodField.Energy -> "kcal"
    FoodField.Serving -> unit
    else -> "g"
}

/**
 * Lo que cambia entre el alimento guardado y su etiqueta. Todo viene marcado; la persona quita lo que la cámara
 * leyó mal y nada se cambia hasta que lo acepta.
 */
@Composable
fun NutritionDiffSheet(diff: NutritionDiff, unit: String, nav: Nav, onApply: (Set<FoodField>) -> Unit, onCancel: () -> Unit) {
    val colors = NivelaTheme.colors
    var accepted by remember(diff) { mutableStateOf(diff.changes.map { it.field }.toSet()) }
    BackHandler(onBack = onCancel)
    SheetFrame(stringResource(R.string.nivela_diff_title), nav, onClose = onCancel) {
        if (diff.changes.isEmpty()) {
            Text(stringResource(R.string.nivela_diff_none), NivelaType.body, colors.ink)
            WideButton(stringResource(R.string.nivela_diff_back), onCancel)
            return@SheetFrame
        }
        Text(stringResource(R.string.nivela_diff_note, unit), NivelaType.body, colors.muted)
        for (change in diff.changes) ChangeRow(change, unit, change.field in accepted) { on -> accepted = if (on) accepted + change.field else accepted - change.field }
        if (diff.unchanged.isNotEmpty()) {
            val names = diff.unchanged.map { stringResource(it.label).lowercase() }
            Text(stringResource(R.string.nivela_diff_same, names.joinToString(", ")), NivelaType.small, colors.muted)
        }
        WideButton(stringResource(R.string.nivela_diff_apply), { onApply(accepted) }, enabled = accepted.isNotEmpty())
        WideButton(stringResource(R.string.nivela_diff_cancel), onCancel, primary = false)
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun ChangeRow(change: NutritionChange, unit: String, accepted: Boolean, onChange: (Boolean) -> Unit) {
    val colors = NivelaTheme.colors
    val shape = RoundedCornerShape(18.dp)
    val suffix = change.field.unitLabel(unit)
    val name = stringResource(change.field.label)
    val before = change.before?.let { "${plain(it)} $suffix" }
    val after = "${plain(change.after)} $suffix"
    val spoken = if (before == null) stringResource(R.string.nivela_diff_a11y_new, name, after) else stringResource(R.string.nivela_diff_a11y, name, before, after)
    Row(
        Modifier.fillMaxWidth().clip(shape).background(if (accepted) colors.surfaceSubtle else Color.Transparent)
            .border(1.dp, if (accepted) Color.Transparent else colors.border, shape)
            .toggleable(accepted, role = Role.Checkbox, onValueChange = onChange).heightIn(min = 72.dp).padding(horizontal = 14.dp, vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        CheckMark(accepted)
        Column(Modifier.weight(1f).padding(start = 14.dp).clearAndSetSemantics { contentDescription = spoken }.graphicsLayer { alpha = if (accepted) 1f else 0.6f }) {
            Text(name, NivelaType.small, colors.muted)
            FlowRow(Modifier.fillMaxWidth(), Arrangement.spacedBy(8.dp), itemVerticalAlignment = Alignment.CenterVertically) {
                if (before != null) {
                    Text(before, NivelaType.body.copy(textDecoration = TextDecoration.LineThrough), colors.muted)
                    Text("→", NivelaType.body, colors.muted)
                }
                Text(after, NivelaType.title, colors.ink)
            }
        }
        val delta = change.delta
        val badge = if (delta == null) stringResource(R.string.nivela_diff_new) else "${if (delta > 0) "+" else "−"}${plain(kotlin.math.abs(delta))} $suffix"
        Text(
            badge, NivelaType.smallStrong, if (delta == null) colors.okText else colors.onAccent,
            Modifier.clearAndSetSemantics { }.background(if (delta == null) colors.okFill else colors.accent, CircleShape).padding(horizontal = 12.dp, vertical = 5.dp), maxLines = 1,
        )
    }
}

@Composable
private fun CheckMark(checked: Boolean) {
    val colors = NivelaTheme.colors
    val shape = RoundedCornerShape(8.dp)
    Box(Modifier.size(26.dp).background(if (checked) colors.accent else Color.Transparent, shape).border(2.dp, if (checked) colors.accent else colors.switchOff, shape), Alignment.Center) {
        if (checked) Icon(R.drawable.nivela_ic_check, colors.onAccent, size = 18.dp)
    }
}
