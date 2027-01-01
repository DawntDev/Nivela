// SPDX-License-Identifier: GPL-3.0-or-later
package dev.dawnt.nivela.data

import android.Manifest
import android.annotation.SuppressLint
import android.app.NotificationManager
import android.bluetooth.BluetoothManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.media.AudioManager
import android.net.Uri
import android.os.Build
import android.os.PowerManager
import android.provider.Settings
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import androidx.core.content.getSystemService
import dev.dawnt.nivela.alarm.Notifications

/** Lo que puede dejar muda una alarma, de lo que más importa a lo que menos. [Overlay] no la calla: solo impide que se abra sobre otra app. */
enum class Problem { Volume, DndMutesAlarms, Notifications, Dnd, FullScreen, Battery, Bluetooth, Overlay }

/** Pregunta al sistema qué falta. Rápido: se repite cada vez que la pantalla vuelve a verse. */
class SystemHealth(private val context: Context) {
    private val notifications = context.getSystemService<NotificationManager>()
    private val audio = context.getSystemService<AudioManager>()

    fun problems(needsBluetooth: Boolean): Set<Problem> = buildSet {
        if (audio?.getStreamVolume(AudioManager.STREAM_ALARM) == 0) add(Problem.Volume)
        if (alarmsMutedByDnd()) add(Problem.DndMutesAlarms)
        if (!notificationsAllowed()) add(Problem.Notifications)
        if (Build.VERSION.SDK_INT >= 23 && notifications?.isNotificationPolicyAccessGranted == false) add(Problem.Dnd)
        if (Build.VERSION.SDK_INT >= 34 && notifications?.canUseFullScreenIntent() == false) add(Problem.FullScreen)
        if (Build.VERSION.SDK_INT >= 23 && context.getSystemService<PowerManager>()?.isIgnoringBatteryOptimizations(context.packageName) == false) {
            add(Problem.Battery)
        }
        if (needsBluetooth && !bluetoothReady()) add(Problem.Bluetooth)
        if (!canOpenOverApps(context)) add(Problem.Overlay)
    }

    private fun notificationsAllowed(): Boolean {
        val manager = NotificationManagerCompat.from(context)
        if (!manager.areNotificationsEnabled()) return false
        return Build.VERSION.SDK_INT < 26 ||
            manager.getNotificationChannel(Notifications.ALARM_CHANNEL)?.importance != NotificationManager.IMPORTANCE_NONE
    }

    /** No molestar está puesto ahora y no deja pasar ni las alarmas. */
    private fun alarmsMutedByDnd(): Boolean {
        val manager = notifications ?: return false
        if (Build.VERSION.SDK_INT < 23) return false
        return when (manager.currentInterruptionFilter) {
            NotificationManager.INTERRUPTION_FILTER_NONE -> true
            NotificationManager.INTERRUPTION_FILTER_PRIORITY -> Build.VERSION.SDK_INT >= 28 && manager.isNotificationPolicyAccessGranted &&
                manager.notificationPolicy.priorityCategories and NotificationManager.Policy.PRIORITY_CATEGORY_ALARMS == 0
            else -> false
        }
    }

    @SuppressLint("MissingPermission")
    private fun bluetoothReady(): Boolean {
        if (missingBluetoothPermissions().isNotEmpty()) return false
        return context.getSystemService<BluetoothManager>()?.adapter?.isEnabled == true
    }

    fun missingBluetoothPermissions(): List<String> =
        if (Build.VERSION.SDK_INT < 31) emptyList()
        else listOf(Manifest.permission.BLUETOOTH_SCAN, Manifest.permission.BLUETOOTH_CONNECT, Manifest.permission.BLUETOOTH_ADVERTISE).filter {
            ContextCompat.checkSelfPermission(context, it) != PackageManager.PERMISSION_GRANTED
        }

    /** Sube el volumen de alarma a cuatro quintos. false si el teléfono no lo permite. */
    fun raiseAlarmVolume(): Boolean {
        val audio = audio ?: return false
        runCatching { audio.setStreamVolume(AudioManager.STREAM_ALARM, audio.getStreamMaxVolume(AudioManager.STREAM_ALARM) * 4 / 5, 0) }
        return audio.getStreamVolume(AudioManager.STREAM_ALARM) > 0
    }

    /** La pantalla del sistema donde se arregla, de la más directa a la más general. */
    @SuppressLint("BatteryLife", "InlinedApi")
    fun fixes(problem: Problem): List<Intent> {
        val app = Uri.fromParts("package", context.packageName, null)
        val direct = when (problem) {
            Problem.Volume -> Intent(Settings.ACTION_SOUND_SETTINGS)
            Problem.DndMutesAlarms -> Intent(Settings.ACTION_ZEN_MODE_PRIORITY_SETTINGS)
            Problem.Notifications -> Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS).putExtra(Settings.EXTRA_APP_PACKAGE, context.packageName)
            Problem.Dnd -> Intent(Settings.ACTION_NOTIFICATION_POLICY_ACCESS_SETTINGS)
            Problem.FullScreen -> Intent(Settings.ACTION_MANAGE_APP_USE_FULL_SCREEN_INTENT, app)
            Problem.Battery -> Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, app)
            Problem.Bluetooth -> Intent(Settings.ACTION_BLUETOOTH_SETTINGS)
            Problem.Overlay -> Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, app)
        }
        val general = when (problem) {
            Problem.Volume, Problem.DndMutesAlarms, Problem.Dnd -> Intent(Settings.ACTION_SOUND_SETTINGS)
            Problem.Battery -> Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS)
            else -> Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, app)
        }
        return listOf(direct, general, Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, app))
    }
}

/** Con «Mostrar sobre otras apps», Android deja abrir la alarma aunque la persona esté usando otra. Antes de Android 6 no hacía falta. */
fun canOpenOverApps(context: Context): Boolean = Build.VERSION.SDK_INT < 23 || Settings.canDrawOverlays(context)
