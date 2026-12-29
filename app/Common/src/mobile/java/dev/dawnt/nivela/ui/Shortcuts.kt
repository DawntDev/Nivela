// SPDX-License-Identifier: GPL-3.0-or-later
package dev.dawnt.nivela.ui

import androidx.annotation.DrawableRes
import androidx.annotation.StringRes
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import tk.glucodata.NivelaBridge.Screen
import tk.glucodata.R

private class Shortcut(val screen: Screen, @param:DrawableRes val icon: Int, @param:StringRes val name: Int, @param:StringRes val note: Int)

private val SHORTCUTS = listOf(
    Shortcut(Screen.Pair, R.drawable.nivela_ic_scan, R.string.nivela_pair, R.string.nivela_pair_note),
    Shortcut(Screen.Sensors, R.drawable.nivela_ic_sensor, R.string.nivela_sensors, R.string.nivela_sensors_note),
    Shortcut(Screen.Nightscout, R.drawable.nivela_ic_upload, R.string.nivela_nightscout, R.string.nivela_nightscout_note),
    Shortcut(Screen.Settings, R.drawable.nivela_ic_sliders, R.string.nivela_settings, R.string.nivela_settings_note),
    Shortcut(Screen.Classic, R.drawable.nivela_ic_curve, R.string.nivela_classic, R.string.nivela_classic_note),
)

/** Accesos a las pantallas de Juggluco que todavía no tienen versión propia. */
@Composable
fun Shortcuts(onOpen: (Screen) -> Unit, modifier: Modifier = Modifier) {
    val colors = NivelaTheme.colors
    Column(modifier.background(colors.surface, PanelShape).padding(vertical = 20.dp, horizontal = 10.dp)) {
        Text(
            stringResource(R.string.nivela_shortcuts), NivelaType.title, colors.ink,
            Modifier.padding(start = 14.dp, end = 14.dp, bottom = 8.dp).semantics { heading() },
        )
        for (shortcut in SHORTCUTS) {
            Pressable(
                { onOpen(shortcut.screen) }, Color.Transparent, colors.ink, Modifier.fillMaxWidth(),
                RoundedCornerShape(20.dp), Alignment.CenterStart,
            ) {
                Row(
                    Modifier.heightIn(min = 64.dp).padding(horizontal = 14.dp, vertical = 10.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Box(Modifier.size(44.dp).background(colors.surfaceSubtle, CircleShape), contentAlignment = Alignment.Center) {
                        Icon(shortcut.icon, colors.ink)
                    }
                    Column(Modifier.weight(1f).padding(horizontal = 14.dp)) {
                        Text(stringResource(shortcut.name), NivelaType.label, colors.ink)
                        Text(stringResource(shortcut.note), NivelaType.small, colors.muted)
                    }
                    // Con letra muy grande, el ancho hace más falta para el nombre
                    if (LocalDensity.current.fontScale <= 1.5f) Icon(R.drawable.nivela_ic_chevron, colors.muted)
                }
            }
        }
    }
}
