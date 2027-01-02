// SPDX-License-Identifier: GPL-3.0-or-later
package dev.dawnt.nivela.ui

import androidx.annotation.StringRes
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.unit.dp
import dev.dawnt.nivela.domain.plainText
import tk.glucodata.R

enum class SettingGroup(@param:StringRes val title: Int) {
    Alarms(R.string.nivela_alarms),
    Foods(R.string.nivela_foods),
    Units(R.string.nivela_units),
    Appearance(R.string.nivela_appearance),
    Permissions(R.string.nivela_permissions),
    Server(R.string.nivela_server),
    Advanced(R.string.nivela_advanced),
}

/** Cada ajuste que se puede encontrar, con los textos en los que se busca: su nombre y su explicación. */
enum class Setting(val group: SettingGroup, @param:StringRes vararg val texts: Int) {
    Urgent(SettingGroup.Alarms, R.string.nivela_alarm_urgent, R.string.nivela_alarm_urgent_title),
    Low(SettingGroup.Alarms, R.string.nivela_alarm_low, R.string.nivela_alarm_low_title),
    High(SettingGroup.Alarms, R.string.nivela_alarm_high, R.string.nivela_alarm_high_title),
    Elevated(SettingGroup.Alarms, R.string.nivela_alarm_elevated, R.string.nivela_alarm_elevated_title, R.string.nivela_alarm_again_every),
    Rate(SettingGroup.Alarms, R.string.nivela_alarm_rate, R.string.nivela_alarm_rate_note),
    Forecast(SettingGroup.Alarms, R.string.nivela_alarm_forecast, R.string.nivela_alarm_forecast_note),
    Lost(SettingGroup.Alarms, R.string.nivela_alarm_lost, R.string.nivela_alarm_lost_note),
    SensorEnd(SettingGroup.Alarms, R.string.nivela_alarm_sensor, R.string.nivela_alarm_sensor_note),
    Tone(SettingGroup.Alarms, R.string.nivela_tone, R.string.nivela_tone_pico, R.string.nivela_tone_bell, R.string.nivela_tone_siren, R.string.nivela_tone_soft),
    VibrateFirst(SettingGroup.Alarms, R.string.nivela_vibrate_first, R.string.nivela_vibrate_first_note),
    Speak(SettingGroup.Alarms, R.string.nivela_speak, R.string.nivela_speak_note),
    OpenAppOnAlarm(SettingGroup.Alarms, R.string.nivela_alarm_open, R.string.nivela_alarm_open_note),
    Volume(SettingGroup.Alarms, R.string.nivela_volume),
    AlarmDnd(SettingGroup.Alarms, R.string.nivela_dnd_permission),
    Test(SettingGroup.Alarms, R.string.nivela_test_alarm),
    FoodCountry(SettingGroup.Foods, R.string.nivela_foods_country, R.string.nivela_foods_note),
    FoodPack(SettingGroup.Foods, R.string.nivela_foods_saved, R.string.nivela_foods_download, R.string.nivela_foods_license),
    FoodLibrary(SettingGroup.Foods, R.string.nivela_foods_manage, R.string.nivela_food_search),
    Range(SettingGroup.Units, R.string.nivela_unit, R.string.nivela_target, R.string.nivela_range_standard, R.string.nivela_range_tight, R.string.nivela_limit_low, R.string.nivela_limit_high),
    Theme(SettingGroup.Appearance, R.string.nivela_appearance_note, R.string.nivela_theme_system, R.string.nivela_theme_electric, R.string.nivela_theme_midnight),
    ChartForecast(SettingGroup.Appearance, R.string.nivela_chart_forecast, R.string.nivela_chart_forecast_note),
    Monitor(SettingGroup.Permissions, R.string.nivela_monitor, R.string.nivela_monitor_note),
    Notifications(SettingGroup.Permissions, R.string.nivela_notifications, R.string.nivela_notifications_note),
    Dnd(SettingGroup.Permissions, R.string.nivela_dnd, R.string.nivela_dnd_cross),
    FullScreen(SettingGroup.Permissions, R.string.nivela_full_screen, R.string.nivela_full_screen_note),
    Battery(SettingGroup.Permissions, R.string.nivela_battery, R.string.nivela_battery_note),
    Bluetooth(SettingGroup.Permissions, R.string.nivela_bluetooth_off, R.string.nivela_bluetooth_note),
    Connection(SettingGroup.Server, R.string.nivela_server_connect, R.string.nivela_server_address, R.string.nivela_server_key),
    Mirror(SettingGroup.Server, R.string.nivela_mirror, R.string.nivela_mirror_note),
    Link(SettingGroup.Server, R.string.nivela_link_qr, R.string.nivela_link_code),
    Embedded(SettingGroup.Server, R.string.nivela_embedded, R.string.nivela_embedded_note, R.string.nivela_embedded_port),
    PersonalForecast(SettingGroup.Advanced, R.string.nivela_personal_forecast, R.string.nivela_personal_forecast_note),
    Backup(SettingGroup.Advanced, R.string.nivela_backup, R.string.nivela_backup_note, R.string.nivela_backup_restore),
    Compat(SettingGroup.Advanced, R.string.nivela_compat, R.string.nivela_compat_note),
    Clarity(SettingGroup.Advanced, R.string.nivela_clarity, R.string.nivela_clarity_note, R.string.nivela_clarity_intro),
    Engine(SettingGroup.Advanced, R.string.nivela_engine, R.string.nivela_engine_note, R.string.nivela_engine_compare),
    Classic(SettingGroup.Advanced, R.string.nivela_classic, R.string.nivela_classic_note),
    Credits(SettingGroup.Advanced, R.string.nivela_credits, R.string.nivela_credits_note, R.string.nivela_medical_note),
}

private val PLACEHOLDER = Regex("%\\d\\$[ds]")
private val SPACES = Regex("\\s+")

/**
 * Los ajustes en los que aparecen todas las palabras de [query], sin importar tildes ni mayúsculas. Cuenta el
 * nombre del grupo: «alarmas» enseña todas y «alarma vibrar» solo una. Sin nada escrito, están todos.
 */
fun searchSettings(query: String, text: (Int) -> String): Set<Setting> {
    val words = plainText(query).trim().split(SPACES).filter { it.isNotEmpty() }
    return Setting.entries.filterTo(LinkedHashSet()) { setting ->
        val where = plainText((listOf(setting.group.title) + setting.texts.toList()).joinToString(" ") { text(it).replace(PLACEHOLDER, " ") })
        words.all { it in where }
    }
}

@Composable
fun SearchField(query: String, onChange: (String) -> Unit, modifier: Modifier = Modifier, label: String = stringResource(R.string.nivela_search)) {
    val colors = NivelaTheme.colors
    val keyboard = LocalSoftwareKeyboardController.current
    Row(
        modifier.fillMaxWidth().background(colors.surface, RoundedCornerShape(18.dp)).heightIn(min = 54.dp).padding(start = 16.dp, end = 3.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(R.drawable.nivela_ic_search, colors.muted, size = 22.dp)
        BasicTextField(
            query, onChange, Modifier.weight(1f).padding(horizontal = 12.dp, vertical = 14.dp).semantics { contentDescription = label },
            textStyle = NivelaType.body.copy(color = colors.ink), singleLine = true, cursorBrush = SolidColor(colors.accent),
            keyboardOptions = KeyboardOptions(autoCorrectEnabled = false, imeAction = ImeAction.Search), keyboardActions = KeyboardActions(onSearch = { keyboard?.hide() }),
        ) { input ->
            Box(contentAlignment = Alignment.CenterStart) {
                if (query.isEmpty()) Text(label, NivelaType.body, colors.muted)
                input()
            }
        }
        if (query.isNotEmpty()) RoundButton(R.drawable.nivela_ic_close, stringResource(R.string.nivela_search_clear), colors.ink, { onChange("") })
    }
}
