// SPDX-License-Identifier: GPL-3.0-or-later
package dev.dawnt.nivela.alarm

import android.app.AlarmManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import android.os.SystemClock
import android.util.Log
import androidx.core.app.PendingIntentCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import androidx.core.content.getSystemService
import dev.dawnt.nivela.Nivela
import dev.dawnt.nivela.NivelaGraph
import dev.dawnt.nivela.data.EmbeddedServerStatus
import dev.dawnt.nivela.data.GlucoseSnapshot
import dev.dawnt.nivela.data.HOME_AFTER_MS
import dev.dawnt.nivela.data.MESH_AFTER_MS
import dev.dawnt.nivela.data.Origin
import dev.dawnt.nivela.data.Settings
import dev.dawnt.nivela.domain.isLate
import dev.dawnt.nivela.domain.isStale
import dev.dawnt.nivela.ui.isDark
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.launch
import tk.glucodata.NivelaBridge

/**
 * Vigila la glucosa con la app cerrada: mantiene la notificación fija y pasa cada lectura a las alarmas.
 *
 * Con el sensor en este teléfono lo despierta cada lectura por Bluetooth. En modo espejo nadie lo despierta,
 * así que mantiene el procesador encendido para preguntar al servidor, y lo mismo si dependen de un nodo; Android solo lo respeta de noche si la
 * app está fuera del ahorro de batería, y por eso Ajustes lo pide.
 */
class NivelaMonitorService : Service() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private lateinit var graph: NivelaGraph
    private lateinit var mirrorLock: PowerManager.WakeLock
    private lateinit var checkLock: PowerManager.WakeLock
    private var watching = false
    private val createdAt = SystemClock.elapsedRealtime()

    /** Lo que dice la notificación fija ahora mismo. */
    private var shown: List<Any?>? = null

    override fun onCreate() {
        super.onCreate()
        graph = Nivela.of(this)
        val power = getSystemService<PowerManager>()!!
        mirrorLock = power.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "Nivela:mirror").apply { setReferenceCounted(false) }
        checkLock = power.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "Nivela:check").apply { setReferenceCounted(false) }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (!goForeground()) return START_NOT_STICKY
        if (!graph.settings.settings.value.monitor) {
            stopSelf()
            return START_NOT_STICKY
        }
        if (!watching) {
            watching = true
            // Tras una actualización o un reinicio nadie más conecta el sensor hasta que se abre la app
            runCatching { NivelaBridge.ensureBluetooth(this) }.onFailure { Log.e("Nivela", "sensor not started", it) }
            watch()
        }
        if (intent?.action == CHECK) check()
        return START_STICKY
    }

    private fun goForeground(): Boolean = try {
        graph.notifications.createChannels()
        val notification = notification(graph.hub.snapshots.value, graph.settings.settings.value)
        ServiceCompat.startForeground(
            this, Notifications.READING_ID, notification,
            if (Build.VERSION.SDK_INT >= 29) ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE else 0,
        )
        NivelaBridge.shareNotification(Notifications.READING_ID, notification)
        true
    } catch (e: Exception) {
        // Android puede negarlo si nada de Nivela estaba a la vista. Se reintenta al abrir la app
        Log.e("Nivela", "monitor not started", e)
        stopSelf()
        false
    }

    private fun watch() {
        // El tictac hace envejecer la notificación y vuelve a mirar las pausas aunque no lleguen lecturas
        val ticks = flow {
            while (true) {
                emit(Unit)
                delay(30_000)
            }
        }
        scope.launch {
            combine(graph.hub.snapshots, graph.settings.settings, graph.personalForecast, ticks) { snapshot, settings, personal, _ -> Triple(snapshot, settings, personal) }
                .collect { (snapshot, settings, personal) ->
                    if (!settings.monitor) {
                        stopSelf()
                        return@collect
                    }
                    if (snapshot == null) return@collect
                    if (!awaitingOthers(snapshot, settings)) graph.alarms.onSnapshot(snapshot)
                    // Con su imagen pesa más: solo se vuelve a publicar si dice algo distinto
                    val content = listOf(snapshot.readings.lastOrNull(), snapshot.unit, snapshot.origin, isStale(snapshot.readings.lastOrNull(), System.currentTimeMillis()), isLate(snapshot.readings, System.currentTimeMillis()), settings.range, settings.theme.isDark(this@NivelaMonitorService))
                    if (content != shown) notification(snapshot, settings).let {
                        graph.notifications.showReading(it)
                        NivelaBridge.shareNotification(Notifications.READING_ID, it)
                    }
                    shown = content
                    graph.watch.show(snapshot, settings, personal)
                    graph.checkSensors()
                    holdForMirror(snapshot, settings)
                    schedule()
                }
        }
    }

    private fun notification(snapshot: GlucoseSnapshot?, settings: Settings) =
        graph.notifications.reading(snapshot, settings.range, System.currentTimeMillis(), settings.theme.isDark(this))

    /** Recién abierta, el servidor o los nodos aún no contestan: «sin datos» sonaría un instante sin motivo. */
    private fun awaitingOthers(snapshot: GlucoseSnapshot, settings: Settings) =
        SystemClock.elapsedRealtime() - createdAt < OTHERS_ANSWER_MS && snapshot.origin == Origin.Phone &&
            isStale(snapshot.readings.lastOrNull(), System.currentTimeMillis()) &&
            (if (settings.server != null) settings.mirror else settings.embeddedServer)

    // Se suelta en cuanto el sensor de este teléfono vuelve o se apaga el espejo
    private fun holdForMirror(snapshot: GlucoseSnapshot, settings: Settings) {
        val fromServer = snapshot.origin == Origin.Home || isStale(snapshot.readings.lastOrNull(), System.currentTimeMillis())
        val hold = if (settings.server != null) settings.mirror && fromServer
        // Un nodo que también calla ya hizo sonar «sin datos»: desde ahí basta con los despertadores de [schedule]
        else snapshot.origin == Origin.Mesh && !isStale(snapshot.readings.lastOrNull(), System.currentTimeMillis())
        if (hold && !mirrorLock.isHeld) mirrorLock.acquire()
        if (!hold && mirrorLock.isHeld) mirrorLock.release()
    }

    /** Sonó el despertador de [schedule]: se pregunta por última vez a las dos fuentes antes de decidir. */
    private fun check() {
        checkLock.acquire(30_000)
        scope.launch {
            graph.repository.refresh()
            graph.hub.poke()
            delay(if (graph.settings.settings.value.run { mirror && server != null }) 12_000 else 1_500)
            graph.alarms.evaluate()
            schedule()
            if (checkLock.isHeld) checkLock.release()
        }
    }

    /** Si el sensor calla con el teléfono dormido, despierta a los 5 min (servidor de casa) o 7 min (nodos locales). */
    private fun nodesCheckMs(): Long? {
        val snapshot = graph.hub.snapshots.value?.takeIf { it.origin == Origin.Phone } ?: return null
        val settings = graph.settings.settings.value
        val afterMs = when {
            settings.server != null && settings.mirror -> HOME_AFTER_MS
            graph.embeddedServer.status.value is EmbeddedServerStatus.Running -> MESH_AFTER_MS
            else -> return null
        }
        return snapshot.readings.lastOrNull()?.let { it.timeMs + afterMs + 1_000 }?.takeIf { it > System.currentTimeMillis() }
    }

    private fun schedule() {
        val manager = getSystemService<AlarmManager>() ?: return
        val wakeUp = PendingIntentCompat.getForegroundService(
            this, 3, Intent(this, NivelaMonitorService::class.java).setAction(CHECK), PendingIntent.FLAG_UPDATE_CURRENT, false,
        )
        val at = listOfNotNull(graph.alarms.nextCheckMs, nodesCheckMs()).minOrNull() ?: return manager.cancel(wakeUp)
        when {
            Build.VERSION.SDK_INT < 23 -> manager.setExact(AlarmManager.RTC_WAKEUP, at, wakeUp)
            Build.VERSION.SDK_INT < 31 || manager.canScheduleExactAlarms() -> manager.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, at, wakeUp)
            else -> manager.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, at, wakeUp)
        }
    }

    override fun onDestroy() {
        NivelaBridge.releaseNotification()
        scope.cancel()
        if (mirrorLock.isHeld) mirrorLock.release()
        if (checkLock.isHeld) checkLock.release()
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    companion object {
        private const val OTHERS_ANSWER_MS = 15_000L
        private const val CHECK = "dev.dawnt.nivela.CHECK"

        /** Arranca o detiene el servicio según el ajuste. */
        fun sync(context: Context) {
            val intent = Intent(context, NivelaMonitorService::class.java)
            if (!Nivela.of(context).settings.settings.value.monitor) {
                context.stopService(intent)
                return
            }
            try {
                ContextCompat.startForegroundService(context, intent)
            } catch (e: IllegalStateException) {
                Log.e("Nivela", "monitor not allowed to start", e)
            }
        }
    }
}
