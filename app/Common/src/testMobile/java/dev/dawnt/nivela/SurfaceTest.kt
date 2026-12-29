// SPDX-License-Identifier: GPL-3.0-or-later
package dev.dawnt.nivela

import android.app.Application
import android.app.Notification
import android.app.NotificationManager
import android.appwidget.AppWidgetManager
import android.graphics.Bitmap
import android.graphics.Canvas
import android.view.View
import android.widget.Chronometer
import android.widget.ImageView
import android.widget.TextView
import androidx.core.content.getSystemService
import dev.dawnt.nivela.alarm.Alarm
import dev.dawnt.nivela.alarm.Notifications
import dev.dawnt.nivela.alarm.spokenAlarm
import dev.dawnt.nivela.data.GlucoseSnapshot
import dev.dawnt.nivela.data.Settings
import dev.dawnt.nivela.data.SettingsStore
import dev.dawnt.nivela.data.ThemeChoice
import dev.dawnt.nivela.domain.AlarmKind
import dev.dawnt.nivela.domain.AlarmSwitches
import dev.dawnt.nivela.domain.GlucoseReading
import dev.dawnt.nivela.domain.GlucoseUnit
import dev.dawnt.nivela.domain.TargetRange
import dev.dawnt.nivela.domain.Trend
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
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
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
    fun `la notificacion fija lleva la curva y una lectura vieja no`() {
        val notifications = Notifications(app)
        val fresh = notifications.reading(snapshot(142.0), TargetRange.Standard, NOW)
        assertTrue(fresh.extras.getString(Notification.EXTRA_TEXT)!!.contains("mg/dL"))
        @Suppress("DEPRECATION")
        val picture = fresh.extras.getParcelable<Bitmap>(Notification.EXTRA_PICTURE)!!
        assertEquals(2, picture.width / picture.height)
        save(picture, "notification")
        @Suppress("DEPRECATION")
        val low = notifications.reading(snapshot(61.0, rate = -3.4f), TargetRange.Standard, NOW, dark = true).extras.getParcelable<Bitmap>(Notification.EXTRA_PICTURE)!!
        save(low, "notification-dark-low")
        assertNull(notifications.reading(snapshot(142.0, ageMin = 40), TargetRange.Standard, NOW).extras.get(Notification.EXTRA_PICTURE))
        assertNull(notifications.reading(null, TargetRange.Standard, NOW).extras.get(Notification.EXTRA_PICTURE))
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
            assertEquals(listOf(false, false, true), listOf(vibrateFirst, speak, forecast))
        }
        store.update { it.copy(alarms = AlarmSwitches(rate = true, forecast = true, sensorEnd = false), vibrateFirst = true, speak = true, forecast = false) }
        assertEquals(store.settings.value, SettingsStore(app).settings.value)
    }
}
