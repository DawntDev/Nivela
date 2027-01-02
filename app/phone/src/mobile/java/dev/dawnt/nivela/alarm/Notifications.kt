// SPDX-License-Identifier: GPL-3.0-or-later
package dev.dawnt.nivela.alarm

import android.app.KeyguardManager
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.text.format.DateFormat
import android.util.Log
import android.view.View
import android.widget.RemoteViews
import androidx.compose.ui.graphics.Color
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.app.PendingIntentCompat
import androidx.core.content.getSystemService
import androidx.core.graphics.drawable.IconCompat
import androidx.core.os.ConfigurationCompat
import dev.dawnt.nivela.NivelaDashboardActivity
import dev.dawnt.nivela.data.GlucoseSnapshot
import dev.dawnt.nivela.data.Origin
import dev.dawnt.nivela.data.Settings as NivelaSettings
import dev.dawnt.nivela.data.canOpenOverApps
import dev.dawnt.nivela.domain.AlarmKind
import dev.dawnt.nivela.domain.FORECAST_MINUTES
import dev.dawnt.nivela.domain.GlucoseUnit
import dev.dawnt.nivela.domain.TargetRange
import dev.dawnt.nivela.domain.Trend
import dev.dawnt.nivela.domain.formatDelta
import dev.dawnt.nivela.domain.formatGlucose
import dev.dawnt.nivela.domain.isLate
import dev.dawnt.nivela.domain.isStale
import dev.dawnt.nivela.domain.recentDelta
import dev.dawnt.nivela.domain.trendOf
import dev.dawnt.nivela.domain.zoneOf
import dev.dawnt.nivela.ui.Clock
import dev.dawnt.nivela.ui.Dates
import dev.dawnt.nivela.ui.MiniChart
import dev.dawnt.nivela.ui.colorsFor
import dev.dawnt.nivela.ui.dashboardState
import dev.dawnt.nivela.ui.label
import dev.dawnt.nivela.ui.trendBitmap
import java.util.Locale
import tk.glucodata.R

val AlarmKind.title: Int
    get() = when (this) {
        AlarmKind.Urgent -> R.string.nivela_alarm_urgent_title
        AlarmKind.Low -> R.string.nivela_alarm_low_title
        AlarmKind.High -> R.string.nivela_alarm_high_title
        AlarmKind.Elevated -> R.string.nivela_alarm_elevated_title
        AlarmKind.Forecast -> R.string.nivela_alarm_forecast_title
        AlarmKind.Falling -> R.string.nivela_alarm_falling_title
        AlarmKind.Rising -> R.string.nivela_alarm_rising_title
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

/** «Cerca de 62 mg/dL en 30 min», para una baja que todavía no llega. */
fun Context.predictedText(alarm: Alarm): String? = alarm.predictedMgdl?.let {
    getString(R.string.nivela_predicted, "${formatGlucose(it, alarm.unit)} ${alarm.unit.label}", FORECAST_MINUTES)
}

/** Las notificaciones de Nivela: la lectura, siempre a la vista y muda; la alarma, y el aviso de fin de sensor. */
class Notifications(private val context: Context) {
    private val manager = NotificationManagerCompat.from(context)
    private val chart by lazy { MiniChart(context) }

    /**
     * Se llama también al volver de los ajustes del sistema: Android solo respeta setBypassDnd si el canal se
     * registra teniendo ya acceso a No molestar.
     */
    fun createChannels() {
        if (Build.VERSION.SDK_INT < 26) return
        val system = context.getSystemService<NotificationManager>() ?: return
        // El canal de antes era de los silenciosos, que Android manda al fondo. A uno ya creado no se le sube la importancia
        system.deleteNotificationChannel("nivela.reading")
        system.createNotificationChannel(
            NotificationChannel(READING_CHANNEL, context.getString(R.string.nivela_channel_reading), NotificationManager.IMPORTANCE_DEFAULT).apply {
                description = context.getString(R.string.nivela_channel_reading_note)
                setSound(null, null)
                enableVibration(false)
                lockscreenVisibility = Notification.VISIBILITY_PUBLIC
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
        system.createNotificationChannel(
            NotificationChannel(SENSOR_CHANNEL, context.getString(R.string.nivela_channel_sensor), NotificationManager.IMPORTANCE_DEFAULT).apply {
                description = context.getString(R.string.nivela_channel_sensor_note)
            },
        )
    }

    /**
     * La cifra, siempre a la vista: en el icono de la barra de estado y en la notificación plegada. Al
     * desplegarla salen las últimas 3 horas; [dark] elige los colores de esa curva.
     */
    fun reading(snapshot: GlucoseSnapshot?, range: TargetRange, nowMs: Long, dark: Boolean = false): Notification {
        val latest = snapshot?.readings?.lastOrNull()
        val builder = NotificationCompat.Builder(context, READING_CHANNEL)
            .setSmallIcon(R.drawable.nivela_ic_notification)
            .setColor(0xFF1F3BFF.toInt())
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
            .setCategory(NotificationCompat.CATEGORY_STATUS)
            .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE)
            .setContentIntent(open())
        if (snapshot == null || latest == null) {
            return builder.setContentTitle(context.getString(R.string.nivela_waiting)).setShowWhen(false).build()
        }
        val value = formatGlucose(latest.mgdl, snapshot.unit)
        // El sistema escribe «hace 3 min» a partir de esta hora y lo mantiene al día sin despertar la app
        builder.setWhen(latest.timeMs).setShowWhen(true)
        when (snapshot.origin) {
            Origin.Phone -> Unit
            Origin.Home -> builder.setSubText(context.getString(R.string.nivela_from_home))
            Origin.Mesh -> builder.setSubText(context.getString(R.string.nivela_from_node))
        }
        return if (isStale(latest, nowMs)) {
            builder.setContentTitle(context.getString(R.string.nivela_no_recent_data))
                .setContentText(context.getString(R.string.nivela_last_value, "$value ${snapshot.unit.label}"))
                .build()
        } else {
            val zone = context.getString(zoneOf(latest.mgdl, range).label)
            // Plegada no enseña la hora: si la lectura se atrasa hay que decirlo, y la flecha ya no vale
            val late = isLate(snapshot.readings, nowMs)
            val trend = if (late) Trend.None else trendOf(snapshot.mgdlPerMinute)
            val change = if (late) context.getString(R.string.nivela_last_reading, clock().time(latest.timeMs))
            else context.changeText(recentDelta(snapshot.readings), snapshot.unit)
            // El reloj y la pantalla de bloqueo de algunos teléfonos solo usan estos textos
            builder.setContentTitle("$value ${trend.glyph}".trim() + "  $zone").setContentText(change)
            if (Build.VERSION.SDK_INT >= 23) builder.setSmallIcon(IconCompat.createWithBitmap(chart.figure(value)))
            val spoken = listOfNotNull(
                context.getString(R.string.nivela_reading_a11y, value, snapshot.unit.label),
                if (trend == Trend.None) null else context.getString(trend.label),
            ).joinToString(", ")
            fun views(layout: Int) = RemoteViews(context.packageName, layout).apply {
                setTextViewText(R.id.nivela_notification_value, value)
                setContentDescription(R.id.nivela_notification_value, spoken)
                setTextViewText(R.id.nivela_notification_zone, zone)
                setTextViewText(R.id.nivela_notification_change, change)
                setViewVisibility(R.id.nivela_notification_arrow, if (trend == Trend.None) View.GONE else View.VISIBLE)
                if (trend != Trend.None) setImageViewBitmap(R.id.nivela_notification_arrow, trendBitmap(context, trend, Color.White, (24 * context.resources.displayMetrics.density).toInt()))
            }
            builder.setStyle(NotificationCompat.DecoratedCustomViewStyle()).setCustomContentView(views(R.layout.nivela_notification))
            val colors = colorsFor(dark).hero(dashboardState(snapshot, nowMs, 3, range).hero)
            val picture = runCatching { chart.notification(snapshot, range, colors) }.onFailure { Log.w("Nivela", "no chart", it) }.getOrNull()
            if (picture != null) builder.setCustomBigContentView(
                views(R.layout.nivela_notification_chart).apply { setImageViewBitmap(R.id.nivela_notification_picture, picture) },
            )
            builder.build()
        }
    }

    fun showReading(notification: Notification) = post(READING_ID, notification)

    fun showAlarm(alarm: Alarm, fullScreen: Boolean = true, silent: Boolean = false, replace: Boolean = true) {
        val screen = PendingIntentCompat.getActivity(context, 1, alarmScreen(context), PendingIntent.FLAG_UPDATE_CURRENT, false)
        val title = context.getString(alarm.kind.title).let { if (alarm.test) context.getString(R.string.nivela_alarm_test, it) else it }
        val value = "${formatGlucose(alarm.mgdl, alarm.unit)} ${alarm.unit.label}"
        val builder = NotificationCompat.Builder(context, ALARM_CHANNEL)
            .setSmallIcon(R.drawable.nivela_ic_notification)
            .setColor(0xFF1F3BFF.toInt())
            .setContentTitle(title)
            .setContentText(
                if (alarm.kind == AlarmKind.Lost) context.getString(R.string.nivela_last_value, value)
                else listOfNotNull("$value ${alarm.trend.glyph}".trim(), context.predictedText(alarm)).joinToString(". "),
            )
            .setWhen(alarm.readingMs)
            .setCategory(NotificationCompat.CATEGORY_ALARM)
            .setPriority(NotificationCompat.PRIORITY_MAX)
            .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
            .setOngoing(true)
            .setSilent(silent)
            .setContentIntent(screen)
            .setDeleteIntent(broadcast(6, NivelaReceiver.REPOST))
            .addAction(0, context.getString(R.string.nivela_silence_open), silenceAndOpen())
            .addAction(0, context.getString(R.string.nivela_silence), broadcast(2, NivelaReceiver.SILENCE))
        if (fullScreen) builder.setFullScreenIntent(screen, true)
        val notification = builder.build()
        // Quitarla antes hace que vuelva a asomarse (o que una alarma más grave vuelva a encender la pantalla)
        if (replace) manager.cancel(ALARM_ID)
        post(ALARM_ID, notification)
    }

    /** La alarma que nadie detuvo, ya sin sonido. Tocarla o usar su botón la da por atendida. */
    fun showOpen(open: OpenAlarm) {
        val alarm = open.alarm
        val attend = silenceAndOpen()
        val text = when {
            open.endMs != null && open.endMgdl != null ->
                context.getString(R.string.nivela_alarm_ended_with, clock().time(open.endMs), "${formatGlucose(open.endMgdl, alarm.unit)} ${alarm.unit.label}")
            open.endMs != null -> context.getString(R.string.nivela_alarm_ended, clock().time(open.endMs))
            open.againMs != null -> context.getString(R.string.nivela_alarm_again, clock().time(open.againMs))
            else -> context.getString(R.string.nivela_last_value, "${formatGlucose(alarm.mgdl, alarm.unit)} ${alarm.unit.label}")
        }
        val builder = NotificationCompat.Builder(context, ALARM_CHANNEL)
            .setSmallIcon(R.drawable.nivela_ic_notification)
            .setColor(0xFF1F3BFF.toInt())
            .setContentTitle(context.getString(alarm.kind.title))
            .setContentText(text)
            .setWhen(alarm.readingMs)
            .setCategory(NotificationCompat.CATEGORY_ALARM)
            .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
            .setOngoing(true)
            .setSilent(true)
            .setContentIntent(attend)
            .setDeleteIntent(broadcast(6, NivelaReceiver.REPOST))
        if (open.endMs == null) builder.addAction(0, context.getString(R.string.nivela_silence_open), attend)
        builder.addAction(0, context.getString(if (open.endMs == null) R.string.nivela_silence else R.string.nivela_alarm_attended), broadcast(2, NivelaReceiver.SILENCE))
        post(ALARM_ID, builder.build())
    }

    private fun broadcast(code: Int, action: String) = PendingIntent.getBroadcast(
        context, code, Intent(context, NivelaReceiver::class.java).setAction(action),
        PendingIntent.FLAG_UPDATE_CURRENT or (if (Build.VERSION.SDK_INT >= 23) PendingIntent.FLAG_IMMUTABLE else 0),
    )

    /** Por la actividad y no por el receptor: Android no deja que un receptor abra pantallas. */
    private fun silenceAndOpen() = PendingIntentCompat.getActivity(
        context, 5, alarmScreen(context).setAction(NivelaAlarmActivity.SILENCE), PendingIntent.FLAG_UPDATE_CURRENT, false,
    )

    fun hideAlarm() = manager.cancel(ALARM_ID)

    /** Un aviso normal, con el sonido de cualquier notificación: que a un sensor le quede un día no despierta a nadie. */
    fun showSensorEnd(hours: Int, endMs: Long) {
        val locale = ConfigurationCompat.getLocales(context.resources.configuration)[0] ?: Locale.getDefault()
        val at = context.getString(R.string.nivela_sensor_ends, Dates(locale).day(endMs), clock().time(endMs))
        post(
            SENSOR_ID,
            NotificationCompat.Builder(context, SENSOR_CHANNEL)
                .setSmallIcon(R.drawable.nivela_ic_notification)
                .setColor(0xFF1F3BFF.toInt())
                .setContentTitle(context.getString(R.string.nivela_sensor_end_title, hours))
                .setContentText(at)
                .setCategory(NotificationCompat.CATEGORY_REMINDER)
                .setAutoCancel(true)
                .setContentIntent(open())
                .build(),
        )
    }

    private fun clock() =
        Clock(DateFormat.is24HourFormat(context), ConfigurationCompat.getLocales(context.resources.configuration)[0] ?: Locale.getDefault())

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
        const val ALARM_ID = 41_002
        private const val SENSOR_ID = 41_003
        private const val SENSOR_CHANNEL = "nivela.sensor"
        private const val READING_CHANNEL = "nivela.glucose"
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
    private var current: Alarm? = null
    private val fallback = Handler(Looper.getMainLooper())

    override fun ring(alarm: Alarm, settings: NivelaSettings) {
        current = alarm
        // La voz repite la lectura más nueva, no la que había al empezar a sonar
        player.start(settings.tone, alarm.kind, settings.vibrateFirst, if (settings.speak) ({ context.spokenAlarm(current ?: alarm) }) else null)
        val locked = context.getSystemService<KeyguardManager>()?.isKeyguardLocked == true
        // Encima de otra app solo se abre con el permiso de mostrarse sobre otras. Sin él queda la notificación, que
        // con el teléfono bloqueado o la pantalla apagada también abre la mesita: eso lo decide Android con otro permiso
        val muted = !NotificationManagerCompat.from(context).areNotificationsEnabled()
        val opens = visible() || ((settings.openAppOnAlarm || muted) && canOpenOverApps(context))
        // Con la mesita delante, el aviso flotante sobra: mientras se retira, Android se queda con los toques de toda la
        // pantalla y el primer «Silenciar» se perdía. Si la mesita no llega a verse, el aviso sale igual
        val quietly = opens && !locked
        fallback.removeCallbacksAndMessages(null)
        notifications.showAlarm(alarm, fullScreen = !quietly, silent = quietly)
        if (quietly) fallback.postDelayed({ if (!visible()) notifications.showAlarm(current ?: alarm) }, OPEN_WAIT_MS)
        // Con Nivela delante, la propia pantalla pasa al modo mesita
        if (opens && !(visible() && !locked)) runCatching { context.startActivity(Notifications.alarmScreen(context)) }
    }

    override fun settle(open: OpenAlarm) {
        fallback.removeCallbacksAndMessages(null)
        player.stop()
        notifications.showOpen(open)
    }

    override fun update(alarm: Alarm) {
        current = alarm
        notifications.showAlarm(alarm, fullScreen = false, silent = true, replace = false)
    }

    override fun remind(alarm: Alarm, silent: Boolean) {
        current = alarm
        val locked = context.getSystemService<KeyguardManager>()?.isKeyguardLocked == true
        val interactive = context.getSystemService<PowerManager>()?.isInteractive != false
        // Con pantalla encendida y desbloqueada, setFullScreenIntent muestra un aviso emergente prioritario
        // sin robar el foco; con pantalla apagada o bloqueada no la volvemos a encender en bucle.
        notifications.showAlarm(alarm, fullScreen = !silent && interactive && !locked, silent = silent, replace = !silent)
    }

    override fun hush() {
        fallback.removeCallbacksAndMessages(null)
        player.stop()
        notifications.hideAlarm()
    }

    private companion object {
        /** Lo que se espera a que la mesita se vea antes de sacar el aviso flotante. */
        const val OPEN_WAIT_MS = 3_000L
    }
}
