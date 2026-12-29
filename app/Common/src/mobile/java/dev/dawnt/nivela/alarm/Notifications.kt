// SPDX-License-Identifier: GPL-3.0-or-later
package dev.dawnt.nivela.alarm

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.Build
import android.provider.Settings
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.app.PendingIntentCompat
import androidx.core.content.getSystemService
import dev.dawnt.nivela.NivelaDashboardActivity
import dev.dawnt.nivela.data.GlucoseSnapshot
import dev.dawnt.nivela.data.Origin
import dev.dawnt.nivela.data.Tone
import dev.dawnt.nivela.domain.AlarmKind
import dev.dawnt.nivela.domain.GlucoseUnit
import dev.dawnt.nivela.domain.TargetRange
import dev.dawnt.nivela.domain.Trend
import dev.dawnt.nivela.domain.formatDelta
import dev.dawnt.nivela.domain.formatGlucose
import dev.dawnt.nivela.domain.isStale
import dev.dawnt.nivela.domain.recentDelta
import dev.dawnt.nivela.domain.trendOf
import dev.dawnt.nivela.domain.zoneOf
import dev.dawnt.nivela.ui.label
import tk.glucodata.R

val AlarmKind.title: Int
    get() = when (this) {
        AlarmKind.Urgent -> R.string.nivela_alarm_urgent_title
        AlarmKind.Low -> R.string.nivela_alarm_low_title
        AlarmKind.High -> R.string.nivela_alarm_high_title
        AlarmKind.Lost -> R.string.nivela_alarm_lost_title
    }

val Trend.glyph: String
    get() = when (this) {
        Trend.DoubleUp -> "⇈"
        Trend.Up -> "↑"
        Trend.SlightUp -> "↗"
        Trend.Flat -> "→"
        Trend.SlightDown -> "↘"
        Trend.Down -> "↓"
        Trend.DoubleDown -> "⇊"
        Trend.None -> ""
    }

/** «+4 mg/dL en 5 min», «mg/dL, sin cambio» o solo la unidad si no hay con qué comparar. */
fun Context.changeText(deltaMgdl: Double?, unit: GlucoseUnit): String = when (deltaMgdl) {
    null -> unit.label
    else -> formatDelta(deltaMgdl, unit)?.let { getString(R.string.nivela_change_5min, it) }
        ?: getString(R.string.nivela_unit_change, unit.label, getString(R.string.nivela_no_change).lowercase())
}

/** Las dos notificaciones de Nivela: la lectura, siempre a la vista y muda, y la alarma. */
class Notifications(private val context: Context) {
    private val manager = NotificationManagerCompat.from(context)

    /**
     * Se llama también al volver de los ajustes del sistema: Android solo respeta setBypassDnd si el canal se
     * registra teniendo ya acceso a No molestar.
     */
    fun createChannels() {
        if (Build.VERSION.SDK_INT < 26) return
        val system = context.getSystemService<NotificationManager>() ?: return
        system.createNotificationChannel(
            NotificationChannel(READING_CHANNEL, context.getString(R.string.nivela_channel_reading), NotificationManager.IMPORTANCE_LOW).apply {
                description = context.getString(R.string.nivela_channel_reading_note)
                setShowBadge(false)
            },
        )
        system.createNotificationChannel(
            NotificationChannel(ALARM_CHANNEL, context.getString(R.string.nivela_channel_alarm), NotificationManager.IMPORTANCE_HIGH).apply {
                description = context.getString(R.string.nivela_channel_alarm_note)
                setBypassDnd(true)
                lockscreenVisibility = Notification.VISIBILITY_PUBLIC
                // AlarmPlayer suena y vibra: así se repite hasta silenciarla, cosa que un canal no hace
                setSound(null, null)
                enableVibration(false)
                enableLights(true)
            },
        )
    }

    fun reading(snapshot: GlucoseSnapshot?, range: TargetRange, nowMs: Long): Notification {
        val latest = snapshot?.readings?.lastOrNull()
        val builder = NotificationCompat.Builder(context, READING_CHANNEL)
            .setSmallIcon(R.drawable.nivela_ic_notification)
            .setColor(0xFF1F3BFF.toInt())
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setSilent(true)
            .setCategory(NotificationCompat.CATEGORY_STATUS)
            .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE)
            .setContentIntent(open())
        if (snapshot == null || latest == null) {
            return builder.setContentTitle(context.getString(R.string.nivela_waiting)).setShowWhen(false).build()
        }
        val value = formatGlucose(latest.mgdl, snapshot.unit)
        // El sistema escribe «hace 3 min» a partir de esta hora y lo mantiene al día sin despertar la app
        builder.setWhen(latest.timeMs).setShowWhen(true)
        if (snapshot.origin == Origin.Home) builder.setSubText(context.getString(R.string.nivela_from_home))
        return if (isStale(latest, nowMs)) {
            builder.setContentTitle(context.getString(R.string.nivela_no_recent_data))
                .setContentText(context.getString(R.string.nivela_last_value, "$value ${snapshot.unit.label}"))
                .build()
        } else {
            val zone = context.getString(zoneOf(latest.mgdl, range).label)
            builder.setContentTitle("$value ${trendOf(snapshot.mgdlPerMinute).glyph}".trim() + "  $zone")
                .setContentText(context.changeText(recentDelta(snapshot.readings), snapshot.unit))
                .build()
        }
    }

    fun showReading(notification: Notification) = post(READING_ID, notification)

    fun showAlarm(alarm: Alarm) {
        val screen = PendingIntentCompat.getActivity(context, 1, alarmScreen(context), PendingIntent.FLAG_UPDATE_CURRENT, false)
        val silence = PendingIntent.getBroadcast(
            context, 2, Intent(context, NivelaReceiver::class.java).setAction(NivelaReceiver.SILENCE),
            PendingIntent.FLAG_UPDATE_CURRENT or (if (Build.VERSION.SDK_INT >= 23) PendingIntent.FLAG_IMMUTABLE else 0),
        )
        val title = context.getString(alarm.kind.title).let { if (alarm.test) context.getString(R.string.nivela_alarm_test, it) else it }
        val value = "${formatGlucose(alarm.mgdl, alarm.unit)} ${alarm.unit.label}"
        val notification = NotificationCompat.Builder(context, ALARM_CHANNEL)
            .setSmallIcon(R.drawable.nivela_ic_notification)
            .setColor(0xFF1F3BFF.toInt())
            .setContentTitle(title)
            .setContentText(if (alarm.kind == AlarmKind.Lost) context.getString(R.string.nivela_last_value, value) else "$value ${alarm.trend.glyph}".trim())
            .setWhen(alarm.readingMs)
            .setCategory(NotificationCompat.CATEGORY_ALARM)
            .setPriority(NotificationCompat.PRIORITY_MAX)
            .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
            .setOngoing(true)
            .setContentIntent(screen)
            .setFullScreenIntent(screen, true)
            .addAction(0, context.getString(R.string.nivela_silence), silence)
            .build()
        // Quitarla antes hace que una alarma más grave vuelva a encender la pantalla
        manager.cancel(ALARM_ID)
        post(ALARM_ID, notification)
    }

    fun hideAlarm() = manager.cancel(ALARM_ID)

    private fun post(id: Int, notification: Notification) {
        try {
            manager.notify(id, notification)
        } catch (e: SecurityException) {
            // Sin permiso de notificaciones siguen el sonido y la vibración; Ajustes lo advierte
            Log.w("Nivela", "notifications not allowed", e)
        }
    }

    private fun open() = PendingIntentCompat.getActivity(
        context, 0, Intent(context, NivelaDashboardActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
        PendingIntent.FLAG_UPDATE_CURRENT, false,
    )

    companion object {
        const val READING_ID = 41_001
        private const val ALARM_ID = 41_002
        private const val READING_CHANNEL = "nivela.reading"
        const val ALARM_CHANNEL = "nivela.alarm"

        fun alarmScreen(context: Context): Intent =
            Intent(context, NivelaAlarmActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_NO_USER_ACTION)
    }
}

/** La salida real de [NivelaAlarmEngine]. */
class DeviceAlarmOutput(
    private val context: Context,
    private val player: AlarmPlayer,
    private val notifications: Notifications,
    /** Hay una pantalla de Nivela a la vista. */
    private val visible: () -> Boolean,
) : AlarmOutput {
    override fun ring(alarm: Alarm, tone: Tone) {
        player.start(tone, alarm.kind)
        notifications.showAlarm(alarm)
        // Con el teléfono bloqueado la abre la notificación. A la vista de la persona solo saldría un aviso
        // pequeño, así que se abre desde aquí cuando Android lo permite
        val muted = !NotificationManagerCompat.from(context).areNotificationsEnabled()
        if (visible() || (muted && Build.VERSION.SDK_INT >= 23 && Settings.canDrawOverlays(context))) {
            runCatching { context.startActivity(Notifications.alarmScreen(context)) }
        }
    }

    override fun hush() {
        player.stop()
        notifications.hideAlarm()
    }
}
