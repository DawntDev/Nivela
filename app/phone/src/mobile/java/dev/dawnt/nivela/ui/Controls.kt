// SPDX-License-Identifier: GPL-3.0-or-later
package dev.dawnt.nivela.ui

import androidx.annotation.DrawableRes
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import tk.glucodata.R

val CardShape = RoundedCornerShape(24.dp)
private val FieldShape = RoundedCornerShape(16.dp)

@Composable
fun Card(modifier: Modifier = Modifier, padding: PaddingValues = PaddingValues(18.dp), content: @Composable ColumnScope.() -> Unit) {
    Column(modifier.fillMaxWidth().background(NivelaTheme.colors.surface, CardShape).padding(padding), content = content)
}

/** Tarjeta de filas separadas por una línea; cada fila trae su propio aire. */
@Composable
fun RowsCard(vararg rows: (@Composable () -> Unit)?, modifier: Modifier = Modifier) {
    Card(modifier, PaddingValues(horizontal = 16.dp, vertical = 4.dp)) {
        rows.filterNotNull().forEachIndexed { i, row ->
            if (i > 0) Divider()
            row()
        }
    }
}

/** Con letra muy grande lo que va a la derecha baja a otra línea, para no partir el nombre. */
@Composable
fun SettingRow(
    @DrawableRes icon: Int,
    title: String,
    note: String?,
    modifier: Modifier = Modifier,
    tint: Color = NivelaTheme.colors.accent,
    trailing: (@Composable () -> Unit)? = null,
) {
    val colors = NivelaTheme.colors
    val stacked = LocalDensity.current.fontScale > 1.5f && trailing != null
    Column(modifier.fillMaxWidth().heightIn(min = 64.dp).padding(vertical = 10.dp), verticalArrangement = Arrangement.Center) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            IconTile(icon, tint)
            Column(Modifier.weight(1f).padding(horizontal = 14.dp)) {
                Text(title, NivelaType.label.copy(lineHeight = NivelaType.small.lineHeight), colors.ink)
                if (note != null) Text(note, NivelaType.small, colors.muted, Modifier.padding(top = 1.dp))
            }
            if (!stacked) trailing?.invoke()
        }
        if (stacked) Box(Modifier.padding(start = 50.dp, top = 8.dp)) { trailing() }
    }
}

/** Fila que lleva a otro sitio; se toca entera. */
@Composable
fun OpenRow(@DrawableRes icon: Int, title: String, note: String?, onClick: () -> Unit, modifier: Modifier = Modifier, tint: Color = NivelaTheme.colors.accent, enabled: Boolean = true) {
    val colors = NivelaTheme.colors
    Pressable(onClick, Color.Transparent, colors.ink, modifier.fillMaxWidth().graphicsLayer { alpha = if (enabled) 1f else 0.55f }, RoundedCornerShape(12.dp), Alignment.CenterStart, enabled = enabled) {
        // Con letra muy grande la flecha caería sola a otra línea
        val chevron = @Composable { Icon(R.drawable.nivela_ic_chevron, colors.muted) }
        SettingRow(icon, title, note, tint = tint, trailing = chevron.takeIf { LocalDensity.current.fontScale <= 1.5f })
    }
}

/** Fila que despliega lo que lleva debajo. Ocupa su propia tarjeta. */
@Composable
fun Fold(
    @DrawableRes icon: Int,
    title: String,
    note: String?,
    open: Boolean,
    onOpen: (Boolean) -> Unit,
    modifier: Modifier = Modifier,
    tint: Color = NivelaTheme.colors.accent,
    content: @Composable ColumnScope.() -> Unit,
) {
    val colors = NivelaTheme.colors
    val turn = animateFloatAsState(if (open) -90f else 90f, tween(200), label = "chevron")
    val spoken = stringResource(if (open) R.string.nivela_expanded else R.string.nivela_collapsed)
    Card(modifier, PaddingValues(horizontal = 16.dp, vertical = 4.dp)) {
        SettingRow(
            icon, title, note,
            Modifier.clickable(remember { MutableInteractionSource() }, null, role = Role.Button) { onOpen(!open) }.semantics { stateDescription = spoken }, tint,
        ) { Icon(R.drawable.nivela_ic_chevron, colors.ink, Modifier.graphicsLayer { rotationZ = turn.value }) }
        AnimatedVisibility(open, enter = expandVertically(tween(260, easing = Motion.EaseOut)) + fadeIn(), exit = shrinkVertically(tween(200, easing = Motion.EaseOut)) + fadeOut()) {
            Column(content = content)
        }
    }
}

@Composable
fun Divider() = Box(Modifier.fillMaxWidth().height(1.dp).background(NivelaTheme.colors.border))

@Composable
fun IconTile(@DrawableRes icon: Int, tint: Color, modifier: Modifier = Modifier) {
    val onTint = if (NivelaTheme.colors.dark) Color(0xFF0A1238) else Color.White
    Box(modifier.size(36.dp).background(tint, RoundedCornerShape(11.dp)), Alignment.Center) { Icon(icon, onTint, size = 21.dp) }
}

@Composable
fun SwitchRow(
    @DrawableRes icon: Int,
    title: String,
    note: String,
    checked: Boolean,
    onChange: (Boolean) -> Unit,
    modifier: Modifier = Modifier,
    tint: Color = NivelaTheme.colors.accent,
    enabled: Boolean = true,
) {
    SettingRow(
        icon, title, note,
        modifier
            .toggleable(checked, remember { MutableInteractionSource() }, null, enabled, Role.Switch, onChange)
            .graphicsLayer { alpha = if (enabled) 1f else 0.6f },
        tint,
    ) { SwitchMark(checked) }
}

@Composable
fun SwitchMark(checked: Boolean, modifier: Modifier = Modifier) {
    val colors = NivelaTheme.colors
    val track by animateColorAsState(if (checked) colors.accent else colors.switchOff, tween(200), label = "track")
    val thumb by animateColorAsState(if (checked) colors.onAccent else Color.White, tween(200), label = "thumb")
    val position = animateFloatAsState(if (checked) 1f else 0f, tween(200, easing = Motion.EaseOut), label = "position")
    Box(
        modifier.size(52.dp, 32.dp).drawBehind {
            drawRoundRect(track, cornerRadius = CornerRadius(size.height / 2))
            val radius = 12.dp.toPx()
            val from = size.height / 2
            drawCircle(thumb, radius, Offset(from + (size.width - size.height) * position.value, from))
        },
    )
}

/** «Permitido», «Conectado»: algo que ya está en orden, u [ok] = false para un estado neutro. */
@Composable
fun Pill(text: String, modifier: Modifier = Modifier, ok: Boolean = true) {
    val colors = NivelaTheme.colors
    val ink = if (ok) colors.okText else colors.muted
    Row(
        modifier.background(if (ok) colors.okFill else colors.surfaceSubtle, CircleShape).padding(start = if (ok) 8.dp else 11.dp, end = 11.dp, top = 5.dp, bottom = 5.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (ok) {
            Icon(R.drawable.nivela_ic_check, ink, size = 15.dp)
            Spacer(Modifier.width(5.dp))
        }
        Text(text, NivelaType.axis.copy(fontWeight = NivelaType.label.fontWeight), ink)
    }
}

/** Botón pequeño al final de una fila. Con [warn], en el amarillo de los avisos. */
@Composable
fun SmallButton(text: String, onClick: () -> Unit, modifier: Modifier = Modifier, warn: Boolean = false, description: String? = null, enabled: Boolean = true) {
    val colors = NivelaTheme.colors
    val ink = if (warn) WarnInk else colors.ink
    Pressable(
        onClick, if (warn) WarnFill else colors.surfaceSubtle, ink,
        modifier.heightIn(min = 48.dp).graphicsLayer { alpha = if (enabled) 1f else 0.55f }.then(if (description == null) Modifier else Modifier.semantics { contentDescription = description }),
        enabled = enabled,
    ) {
        Row(Modifier.padding(horizontal = 15.dp, vertical = 8.dp), verticalAlignment = Alignment.CenterVertically) {
            if (warn) {
                Icon(R.drawable.nivela_ic_warn, ink, size = 17.dp)
                Spacer(Modifier.width(6.dp))
            }
            Text(text, NivelaType.smallStrong, ink)
        }
    }
}

/** Botón a todo el ancho. */
@Composable
fun WideButton(
    text: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    primary: Boolean = true,
    enabled: Boolean = true,
    @DrawableRes icon: Int? = null,
    background: Color = if (primary) NivelaTheme.colors.accent else NivelaTheme.colors.surfaceSubtle,
    ink: Color = if (primary) NivelaTheme.colors.onAccent else NivelaTheme.colors.ink,
) {
    Pressable(onClick, background, ink, modifier.fillMaxWidth().heightIn(min = 54.dp).graphicsLayer { alpha = if (enabled) 1f else 0.55f }, enabled = enabled) {
        Row(Modifier.padding(horizontal = 20.dp, vertical = 12.dp), verticalAlignment = Alignment.CenterVertically) {
            if (icon != null) {
                Icon(icon, ink)
                Spacer(Modifier.width(8.dp))
            }
            Text(text, NivelaType.label.copy(textAlign = TextAlign.Center), ink)
        }
    }
}

/** Opciones excluyentes; la marca se desliza de una a otra. */
@Composable
fun <T> Segmented(
    options: List<Pair<T, String>>,
    selected: T,
    onSelect: (T) -> Unit,
    label: String,
    modifier: Modifier = Modifier,
    track: Color = NivelaTheme.colors.surfaceSubtle,
    mark: Color = NivelaTheme.colors.accent,
    ink: Color = NivelaTheme.colors.ink,
    onMark: Color = NivelaTheme.colors.onAccent,
) {
    val position = animateFloatAsState(options.indexOfFirst { it.first == selected }.coerceAtLeast(0).toFloat(), Motion.Settle, label = "segment")
    Row(
        modifier
            .fillMaxWidth()
            .clip(FieldShape)
            .background(track)
            .padding(4.dp)
            .drawBehind {
                val slot = size.width / options.size
                drawRoundRect(mark, Offset(slot * position.value, 0f), Size(slot, size.height), CornerRadius(12.dp.toPx()))
            }
            .selectableGroup()
            .semantics { contentDescription = label },
    ) {
        for ((value, text) in options) {
            val color by animateColorAsState(if (value == selected) onMark else ink, tween(160), label = "segment text")
            Box(
                Modifier.weight(1f).heightIn(min = 48.dp).clip(RoundedCornerShape(12.dp))
                    .selectable(value == selected, role = Role.RadioButton) { onSelect(value) },
                Alignment.Center,
            ) { Text(text, NivelaType.smallStrong.copy(textAlign = TextAlign.Center), color) }
        }
    }
}

@Composable
fun SectionHeader(title: String, note: String?, modifier: Modifier = Modifier) {
    Column(modifier.padding(horizontal = 4.dp)) {
        Text(title, NivelaType.title.copy(fontSize = NivelaType.title.fontSize * 0.92f), NivelaTheme.colors.ink, Modifier.semantics { heading() })
        if (note != null) Text(note, NivelaType.small, NivelaTheme.colors.muted, Modifier.padding(top = 2.dp))
    }
}

@Composable
fun Field(
    label: String,
    value: String,
    onChange: (String) -> Unit,
    placeholder: String,
    modifier: Modifier = Modifier,
    keyboard: KeyboardOptions = KeyboardOptions.Default,
    transformation: VisualTransformation = VisualTransformation.None,
    onDone: (() -> Unit)? = null,
) {
    val colors = NivelaTheme.colors
    Column(modifier) {
        Text(label, NivelaType.smallStrong, colors.ink, Modifier.padding(start = 4.dp, bottom = 6.dp))
        BasicTextField(
            value, onChange, Modifier.fillMaxWidth().semantics { contentDescription = label },
            textStyle = NivelaType.body.copy(color = colors.ink), keyboardOptions = keyboard, singleLine = true,
            keyboardActions = if (onDone == null) KeyboardActions.Default else KeyboardActions(onDone = { onDone() }),
            visualTransformation = transformation, cursorBrush = SolidColor(colors.accent),
        ) { input ->
            Box(Modifier.background(colors.surfaceSubtle, FieldShape).heightIn(min = 54.dp).padding(horizontal = 16.dp, vertical = 14.dp), Alignment.CenterStart) {
                if (value.isEmpty()) Text(placeholder, NivelaType.body, colors.muted, maxLines = 1)
                input()
            }
        }
    }
}

/** Atrapa los toques que caen fuera de los controles, para que no lleguen a lo que hay debajo. */
@Composable
fun Modifier.blockTouches(onTap: () -> Unit = {}): Modifier = clickable(remember { MutableInteractionSource() }, null, onClick = onTap)
