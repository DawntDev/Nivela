// SPDX-License-Identifier: GPL-3.0-or-later
package dev.dawnt.nivela.watch

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.media.AudioAttributes
import android.os.Build
import android.os.VibrationAttributes
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.getSystemService

private const val CHANNEL = "nivela.alarm"
private const val ALARM_ID = 1

/** Cada alarma que manda el teléfono: vibra, sale como notificación y abre la pantalla completa. */
object Ringer {
    private val VIBRATION = longArrayOf(0, 700, 200, 700, 400)

    /** La misma, repetida hasta que el teléfono también se rinde: así acaba sola aunque Android congele la app. */
    private val LONG = LongArray((MAX_RING_MS / 2_000).toInt() * 4) { longArrayOf(400, 700, 200, 700)[it % 4] }

    fun onAlarm(context: Context, alarm: Alarm?) {
        val store = Store.of(context)
        val now = System.currentTimeMillis()
        // Pudo llegar tarde, al volver el reloj cerca del teléfono: allí ya no suena
        if (alarm == null || alarm.id == store.silencedId || now - alarm.id > MAX_RING_MS) return stop(context)
        val same = store.alarm.value?.id == alarm.id
        store.ring(alarm)
        if (same) return
        vibrate(context)
        notify(context, alarm)
        open(context)
    }

    fun stop(context: Context) {
        Store.of(context).ring(null)
        hush(context)
        NotificationManagerCompat.from(context).cancel(ALARM_ID)
    }

    /** Silenciar en el reloj: aquí calla ya, aunque el teléfono tarde o no conteste. */
    fun silence(context: Context, alarm: Alarm) {
        Store.of(context).silenced(alarm)
        hush(context)
        NotificationManagerCompat.from(context).cancel(ALARM_ID)
    }

    /** Wear OS no hace vibrar las notificaciones de una app que está a la vista: hay que pedirlo aparte. */
    private fun vibrate(context: Context) {
        val effect = VibrationEffect.createWaveform(LONG, -1)
        val vibrator = vibrator(context) ?: return
        if (Build.VERSION.SDK_INT >= 33) vibrator.vibrate(effect, VibrationAttributes.createForUsage(VibrationAttributes.USAGE_ALARM))
        else @Suppress("DEPRECATION") vibrator.vibrate(effect, AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_ALARM).build())
    }

    private fun hush(context: Context) {
        vibrator(context)?.cancel()
    }

    /** Siempre el de la aplicación: Android solo para una vibración desde el mismo contexto que la empezó. */
    private fun vibrator(context: Context): Vibrator? = context.applicationContext.run {
        if (Build.VERSION.SDK_INT >= 31) getSystemService<VibratorManager>()?.defaultVibrator else getSystemService()
    }

    /** De respaldo, por si la pantalla no se abre: se toca y abre la alarma. */
    private fun notify(context: Context, alarm: Alarm) {
        val manager = NotificationManagerCompat.from(context)
        context.getSystemService<NotificationManager>()?.createNotificationChannel(
            NotificationChannel(CHANNEL, context.getString(R.string.alarms), NotificationManager.IMPORTANCE_HIGH).apply {
                enableVibration(true)
                vibrationPattern = VIBRATION
                // El sonido lo pone el teléfono
                setSound(null, AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_ALARM).build())
                lockscreenVisibility = Notification.VISIBILITY_PUBLIC
            },
        )
        val screen = PendingIntent.getActivity(context, 1, screen(context), PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
        val notification = NotificationCompat.Builder(context, CHANNEL)
            .setSmallIcon(R.drawable.nivela_ic_notification)
            .setContentTitle(context.getString(alarm.kind.title))
            .setContentText(if (alarm.kind == AlarmKind.Lost) null else "${formatGlucose(alarm.mgdl, alarm.unit)} ${alarm.unit.label}")
            .setCategory(NotificationCompat.CATEGORY_ALARM)
            .setPriority(NotificationCompat.PRIORITY_MAX)
            .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
            .setOngoing(true)
            .setTimeoutAfter(MAX_RING_MS)
            .setContentIntent(screen)
            .build()
            .apply { this.flags = this.flags or Notification.FLAG_INSISTENT }
        try {
            manager.notify(ALARM_ID, notification)
        } catch (e: SecurityException) {
            Log.w(TAG, "notifications not allowed", e)
        }
    }

    /**
     * Android no deja abrir pantallas con la app cerrada, salvo mientras Play Services tiene enlazado [LinkService]
     * para entregar un dato. Por eso se llama desde ahí y no más tarde. Si fallara, queda la notificación.
     */
    private fun open(context: Context) {
        runCatching { context.startActivity(screen(context)) }.onFailure { Log.w(TAG, "alarm screen not opened", it) }
    }

    private fun screen(context: Context) = Intent(context, AlarmActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
}

val AlarmKind.title: Int
    get() = when (this) {
        AlarmKind.Urgent -> R.string.alarm_urgent
        AlarmKind.Low -> R.string.alarm_low
        AlarmKind.Forecast -> R.string.alarm_forecast
        AlarmKind.Falling -> R.string.alarm_falling
        AlarmKind.High -> R.string.alarm_high
        AlarmKind.Rising -> R.string.alarm_rising
        AlarmKind.Lost -> R.string.alarm_lost
    }
