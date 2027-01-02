// SPDX-License-Identifier: GPL-3.0-or-later
package dev.dawnt.nivela

import android.app.Application
import android.app.KeyguardManager
import android.app.Notification
import android.app.NotificationManager
import android.appwidget.AppWidgetManager
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.drawable.Icon
import android.os.Looper
import android.os.PowerManager
import android.view.View
import android.widget.FrameLayout
import android.widget.Chronometer
import android.widget.ImageView
import android.widget.TextView
import androidx.core.content.getSystemService
import dev.dawnt.nivela.alarm.Alarm
import dev.dawnt.nivela.alarm.AlarmPlayer
import dev.dawnt.nivela.alarm.DeviceAlarmOutput
import dev.dawnt.nivela.alarm.NivelaAlarmActivity
import dev.dawnt.nivela.alarm.NivelaReceiver
import dev.dawnt.nivela.alarm.Notifications
import dev.dawnt.nivela.alarm.OpenAlarm
import dev.dawnt.nivela.alarm.spokenAlarm
import dev.dawnt.nivela.data.GlucoseSnapshot
import dev.dawnt.nivela.data.Settings
import dev.dawnt.nivela.data.SettingsStore
import dev.dawnt.nivela.data.ThemeChoice
import dev.dawnt.nivela.domain.AlarmKind
import dev.dawnt.nivela.domain.AlarmLimits
import dev.dawnt.nivela.domain.AlarmSwitches
import dev.dawnt.nivela.domain.GlucoseReading
import dev.dawnt.nivela.domain.GlucoseUnit
import dev.dawnt.nivela.domain.TargetRange
import dev.dawnt.nivela.domain.Trend
import dev.dawnt.nivela.ui.MiniChart
import dev.dawnt.nivela.widget.CompactWidget
import dev.dawnt.nivela.widget.CurveWidget
import dev.dawnt.nivela.widget.Widgets
import java.io.File
import kotlin.math.sin
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.Duration
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.shadows.ShadowSettings
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import tk.glucodata.R

private const val NOW = 1_767_024_000_000L
private const val MIN = 60_000L

/** Lo que se ve fuera de la app: notificación, widgets y voz. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(application = Application::class, sdk = [35], qualifiers = "es-w411dp-h891dp-xhdpi")
class SurfaceTest {
    private val app = RuntimeEnvironment.getApplication()
    private val scope = CoroutineScope(Dispatchers.Unconfined)
    private val snapshots = MutableStateFlow<GlucoseSnapshot?>(null)
    private val settings = MutableStateFlow(Settings(theme = ThemeChoice.Electric))
    private var now = NOW

    private fun snapshot(last: Double, ageMin: Int = 2, rate: Float = 1.2f) = GlucoseSnapshot(
        List(60) { i -> GlucoseReading(NOW - (59 - i) * 5 * MIN - ageMin * MIN, (last + 30 * sin((59 - i) / 7.0)).let { if (i == 59) last else it }) }, rate,
    )

    @After
    fun stop() = scope.cancel()

    private fun shoot(view: View, name: String, width: Int, height: Int): Bitmap {
        val d = app.resources.displayMetrics.density
        val w = (width * d).toInt()
        val h = (height * d).toInt()
        view.measure(View.MeasureSpec.makeMeasureSpec(w, View.MeasureSpec.EXACTLY), View.MeasureSpec.makeMeasureSpec(h, View.MeasureSpec.EXACTLY))
        view.layout(0, 0, w, h)
        return Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888).also {
            view.draw(Canvas(it))
            save(it, name)
        }
    }

    private fun save(bitmap: Bitmap, name: String) {
        val folder = System.getenv("NIVELA_SHOTS") ?: return
        File(folder, "$name.png").outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 90, it) }
    }

    @Test
    fun `los widgets colocados siguen cada lectura y no pasan por reciente una vieja`() {
        val manager = shadowOf(AppWidgetManager.getInstance(app))
        val small = manager.createWidget(CompactWidget::class.java, R.layout.nivela_widget_compact)
        val large = manager.createWidget(CurveWidget::class.java, R.layout.nivela_widget_curve)
        val widgets = Widgets(app, scope, snapshots, settings) { now }
        widgets.refreshPlaced()
        fun text(id: Int, view: Int) = manager.getViewFor(id).findViewById<TextView>(view).text.toString()

        snapshots.value = snapshot(142.0)
        for (id in listOf(small, large)) {
            assertEquals("142", text(id, R.id.nivela_widget_value))
            assertEquals(View.VISIBLE, manager.getViewFor(id).findViewById<View>(R.id.nivela_widget_arrow).visibility)
            assertTrue(text(id, R.id.nivela_widget_change), Regex("[+-]\\d+|±0").matches(text(id, R.id.nivela_widget_change)))
            assertTrue(manager.getViewFor(id).findViewById<View>(R.id.nivela_widget_age) is Chronometer)
        }
        assertNotNull(manager.getViewFor(large).findViewById<ImageView>(R.id.nivela_widget_chart).drawable)
        shoot(manager.getViewFor(small), "widget-compact", 150, 66)
        shoot(manager.getViewFor(large), "widget-curve", 320, 150)

        snapshots.value = snapshot(61.0, rate = -3.4f)
        assertEquals("61", text(small, R.id.nivela_widget_value))
        shoot(manager.getViewFor(small), "widget-compact-low", 150, 66)
        shoot(manager.getViewFor(large), "widget-curve-low", 320, 150)
        settings.value = Settings(theme = ThemeChoice.Midnight)
        snapshots.value = snapshot(214.0)
        shoot(manager.getViewFor(large), "widget-curve-dark", 320, 150)

        snapshots.value = snapshot(120.0, ageMin = 40)
        assertEquals(app.getString(R.string.nivela_stale), text(large, R.id.nivela_widget_change))
        assertEquals(View.GONE, manager.getViewFor(small).findViewById<View>(R.id.nivela_widget_change).visibility)
        assertTrue(manager.getViewFor(small).findViewById<View>(R.id.nivela_widget_value).contentDescription.contains("antiguo"))
        assertEquals(View.GONE, manager.getViewFor(small).findViewById<View>(R.id.nivela_widget_arrow).visibility)
        shoot(manager.getViewFor(small), "widget-compact-stale", 150, 66)
        snapshots.value = GlucoseSnapshot()
        assertEquals("--", text(small, R.id.nivela_widget_value))
        shoot(manager.getViewFor(large), "widget-curve-empty", 320, 150)
    }

    @Test
    fun `la notificacion fija ensena siempre la cifra y al desplegarla la curva`() {
        val notifications = Notifications(app)
        @Suppress("DEPRECATION")
        fun check(notification: Notification, value: String, name: String) {
            val small = notification.contentView.apply(app, FrameLayout(app))
            val large = notification.bigContentView.apply(app, FrameLayout(app))
            for (view in listOf(small, large)) {
                assertEquals(value, view.findViewById<TextView>(R.id.nivela_notification_value).text.toString())
                assertTrue(view.findViewById<TextView>(R.id.nivela_notification_change).text.contains("mg/dL"))
            }
            assertNull(small.findViewById<View>(R.id.nivela_notification_picture))
            assertNotNull(large.findViewById<ImageView>(R.id.nivela_notification_picture).drawable)
            shoot(small, name, 340, 48)
            shoot(large, "$name-open", 340, 200)
            // La barra de estado enseña la cifra, no el logo
            assertEquals(Icon.TYPE_BITMAP, notification.smallIcon.type)
        }
        check(notifications.reading(snapshot(142.0), TargetRange.Standard, NOW), "142", "notification")
        check(notifications.reading(snapshot(61.0, rate = -3.4f), TargetRange.Standard, NOW, dark = true), "61", "notification-dark-low")
        for (text in listOf("142", "61", "5.6", "14.2")) save(MiniChart(app).figure(text), "status-$text")
        // Atrasada: sigue la cifra, pero dice de cuándo es y sin flecha
        @Suppress("DEPRECATION")
        val late = notifications.reading(snapshot(89.0, ageMin = 10), TargetRange.Standard, NOW).contentView.apply(app, FrameLayout(app))
        assertEquals("89", late.findViewById<TextView>(R.id.nivela_notification_value).text.toString())
        assertTrue(late.findViewById<TextView>(R.id.nivela_notification_change).text.startsWith("Última lectura"))
        assertEquals(View.GONE, late.findViewById<View>(R.id.nivela_notification_arrow).visibility)
        // Una lectura vieja nunca pasa por actual
        @Suppress("DEPRECATION")
        for (old in listOf(snapshot(142.0, ageMin = 40), null)) notifications.reading(old, TargetRange.Standard, NOW).let {
            assertNull(it.contentView)
            assertNull(it.bigContentView)
            assertEquals(Icon.TYPE_RESOURCE, it.smallIcon.type)
        }
    }

    @Test
    fun `el fin del sensor es un aviso normal, no una alarma`() {
        val notifications = Notifications(app)
        notifications.createChannels()
        notifications.showSensorEnd(6, NOW + 5 * 60 * MIN)
        val posted = shadowOf(app.getSystemService<NotificationManager>()).allNotifications.single()
        assertEquals(app.getString(R.string.nivela_sensor_end_title, 6), posted.extras.getString(Notification.EXTRA_TITLE))
        assertNull(posted.fullScreenIntent)
        assertTrue(posted.channelId != Notifications.ALARM_CHANNEL)
    }

    @Test
    fun `salir sin silenciar vuelve a mostrar la notificacion apuntando a la alarma y protege contra descarte`() {
        val notifications = Notifications(app)
        notifications.createChannels()
        val output = DeviceAlarmOutput(app, AlarmPlayer(app), notifications) { false }
        val alarm = Alarm(AlarmKind.Low, 62.0, NOW, -8.0, Trend.Down, GlucoseUnit.MgDl)
        val nm = shadowOf(app.getSystemService<NotificationManager>())

        // Desbloqueado y pantalla encendida: aviso emergente prioritario apuntando a NivelaAlarmActivity y deleteIntent para reponerla
        shadowOf(app.getSystemService<KeyguardManager>()).setKeyguardLocked(false)
        shadowOf(app.getSystemService<PowerManager>()).setIsInteractive(true)
        output.remind(alarm, silent = false)
        val unlocked = nm.getNotification(Notifications.ALARM_ID)
        assertNotNull(unlocked)
        assertEquals(Notifications.ALARM_CHANNEL, unlocked.channelId)
        assertNotNull(unlocked.fullScreenIntent)
        assertEquals(NivelaAlarmActivity::class.java.name, shadowOf(unlocked.contentIntent).savedIntent.component?.className)
        assertEquals(NivelaReceiver.REPOST, shadowOf(unlocked.deleteIntent).savedIntent.action)

        // Pantalla apagada o bloqueada: mantiene la notificación en bloqueo sin volver a encender la pantalla en bucle
        shadowOf(app.getSystemService<KeyguardManager>()).setKeyguardLocked(true)
        output.remind(alarm, silent = false)
        val locked = nm.getNotification(Notifications.ALARM_ID)
        assertNotNull(locked)
        assertNull(locked.fullScreenIntent)

        // Descarte accidental: se repone en silencio sin bucle emergente
        shadowOf(app.getSystemService<KeyguardManager>()).setKeyguardLocked(false)
        output.remind(alarm, silent = true)
        val reposted = nm.getNotification(Notifications.ALARM_ID)
        assertNotNull(reposted)
        assertNull(reposted.fullScreenIntent)

        // Dejó de sonar sola: se queda fija, sin sonido, y tocarla la da por atendida
        output.settle(OpenAlarm(alarm, endMs = NOW, endMgdl = 82.0))
        val open = nm.getNotification(Notifications.ALARM_ID)
        assertTrue(open.flags and Notification.FLAG_ONGOING_EVENT != 0)
        assertNull(open.fullScreenIntent)
        assertEquals(NivelaReceiver.REPOST, shadowOf(open.deleteIntent).savedIntent.action)
        assertEquals(NivelaAlarmActivity.SILENCE, shadowOf(open.contentIntent).savedIntent.action)
        assertEquals(listOf(app.getString(R.string.nivela_alarm_attended)), open.actions.map { it.title.toString() })
        output.hush()
        assertNull(nm.getNotification(Notifications.ALARM_ID))
    }

    @Test
    fun `con la mesita abierta no hay aviso flotante que tape sus botones`() {
        val alarm = Alarm(AlarmKind.Low, 62.0, NOW, -8.0, Trend.Down, GlucoseUnit.MgDl)
        val nm = shadowOf(app.getSystemService<NotificationManager>())
        fun floats() = nm.getNotification(Notifications.ALARM_ID).fullScreenIntent != null
        var shown = true
        val output = DeviceAlarmOutput(app, AlarmPlayer(app), Notifications(app).apply { createChannels() }) { shown }
        output.ring(alarm, Settings())
        assertFalse(floats())
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(4))
        assertFalse(floats())

        // Android no dejó abrirla: a los pocos segundos sale el aviso
        ShadowSettings.setCanDrawOverlays(true)
        shown = false
        output.ring(alarm, Settings(openAppOnAlarm = true))
        assertFalse(floats())
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(4))
        assertTrue(floats())

        // Silenciada antes de ese plazo, no reaparece
        output.ring(alarm, Settings(openAppOnAlarm = true))
        output.hush()
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(4))
        assertNull(nm.getNotification(Notifications.ALARM_ID))

        // Sin el permiso no se abre nada: el aviso sale desde el principio
        ShadowSettings.setCanDrawOverlays(false)
        output.ring(alarm, Settings(openAppOnAlarm = true))
        assertTrue(floats())
        output.hush()
    }

    @Test
    fun `solo se abre encima de otra app con el permiso y el ajuste`() {
        val alarm = Alarm(AlarmKind.Low, 62.0, NOW, -8.0, Trend.Down, GlucoseUnit.MgDl)
        fun opened(permission: Boolean, setting: Boolean): String? {
            ShadowSettings.setCanDrawOverlays(permission)
            val output = DeviceAlarmOutput(app, AlarmPlayer(app), Notifications(app).apply { createChannels() }) { false }
            output.ring(alarm, Settings(openAppOnAlarm = setting))
            output.hush()
            return shadowOf(app).nextStartedActivity?.component?.className
        }
        assertNull(opened(permission = false, setting = true))
        assertNull(opened(permission = true, setting = false))
        assertEquals(NivelaAlarmActivity::class.java.name, opened(permission = true, setting = true))
    }

    @Test
    fun `la voz dice la cifra y hacia donde va`() {
        val alarm = Alarm(AlarmKind.Low, 64.0, NOW, -9.0, Trend.Down, GlucoseUnit.MgDl)
        assertEquals("Glucosa 64, bajando", app.spokenAlarm(alarm))
        assertEquals("Glucosa 64", app.spokenAlarm(alarm.copy(trend = Trend.None)))
        assertEquals("Baja en camino. Glucosa 92, bajando", app.spokenAlarm(alarm.copy(kind = AlarmKind.Forecast, mgdl = 92.0)))
        assertEquals("Sin datos de glucosa", app.spokenAlarm(alarm.copy(kind = AlarmKind.Lost)))
    }

    @Test
    fun `los ajustes nuevos se guardan y lo ruidoso empieza apagado`() {
        val store = SettingsStore(app)
        with(store.settings.value) {
            assertEquals(listOf(false, false, true), listOf(alarms.rate, alarms.forecast, alarms.sensorEnd))
            assertEquals(listOf(false, false, true, false), listOf(vibrateFirst, speak, forecast, personalForecast))
        }
        store.update { it.copy(alarms = AlarmSwitches(rate = true, forecast = true, sensorEnd = false, elevated = true, limits = AlarmLimits(60, 80, 290, 320, 90)), vibrateFirst = true, speak = true, forecast = false) }
        assertEquals(store.settings.value, SettingsStore(app).settings.value)
        store.update { it.learning(true) }
        assertEquals(store.settings.value, SettingsStore(app).settings.value)
        store.update { it.copy(forecast = false) }
        assertTrue("así podía quedar en versiones anteriores", SettingsStore(app).settings.value.forecast)
    }
}
