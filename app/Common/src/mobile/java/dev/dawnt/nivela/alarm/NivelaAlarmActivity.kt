// SPDX-License-Identifier: GPL-3.0-or-later
package dev.dawnt.nivela.alarm

import android.app.KeyguardManager
import android.content.Intent
import android.graphics.Color
import android.os.Build
import android.os.Bundle
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.annotation.RequiresApi
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.core.content.getSystemService
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.repeatOnLifecycle
import dev.dawnt.nivela.Nivela
import dev.dawnt.nivela.NivelaDashboardActivity
import dev.dawnt.nivela.ui.AlarmScreen
import dev.dawnt.nivela.ui.NivelaTheme
import dev.dawnt.nivela.ui.dashboardState
import kotlinx.coroutines.delay
import tk.glucodata.NivelaBridge

/**
 * La alarma sobre la pantalla bloqueada, usando exactamente el mismo Modo mesita ([dev.dawnt.nivela.ui.Bedside]).
 * Si el teléfono ya está desbloqueado, pasa directo a la pestaña de modo mesita en [NivelaDashboardActivity].
 */
class NivelaAlarmActivity : ComponentActivity() {
    private val graph by lazy { Nivela.of(this) }
    private val engine by lazy { graph.alarms }

    /** Android está pidiendo el PIN o la huella para pasar a Nivela. */
    private var unlocking by mutableStateOf(false)
    private var countedVisible = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (Build.VERSION.SDK_INT >= 27) {
            setShowWhenLocked(true)
            setTurnScreenOn(true)
        } else {
            @Suppress("DEPRECATION")
            window.addFlags(WindowManager.LayoutParams.FLAG_SHOW_WHEN_LOCKED or WindowManager.LayoutParams.FLAG_TURN_SCREEN_ON)
        }
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        enableEdgeToEdge(SystemBarStyle.dark(Color.TRANSPARENT), SystemBarStyle.dark(Color.TRANSPARENT))
        if (savedInstanceState == null) receive(intent)
        if (isFinishing) return
        setContent {
            val state by engine.state.collectAsStateWithLifecycle()
            val snapshot by graph.hub.snapshots.collectAsStateWithLifecycle()
            val settings by graph.settings.settings.collectAsStateWithLifecycle()
            val owner = LocalLifecycleOwner.current
            val now by produceState(System.currentTimeMillis(), owner, snapshot) {
                owner.repeatOnLifecycle(Lifecycle.State.STARTED) {
                    while (true) {
                        value = System.currentTimeMillis()
                        delay(15_000)
                    }
                }
            }
            val dashboard = remember(snapshot, now, settings.range) {
                snapshot?.let { dashboardState(it, now, settings.chartHours, settings.range) }
            }
            LaunchedEffect(state, unlocking) {
                when (state) {
                    AlarmState.Quiet -> if (!unlocking) finish()
                    // Tiempo para leer la confirmación, o para desbloquear; luego la pantalla puede volver a apagarse
                    is AlarmState.Silenced -> {
                        delay(if (unlocking) 60_000 else 20_000)
                        close()
                    }
                    is AlarmState.Ringing -> Unit
                }
            }
            // Mientras suena, el gesto de volver no hace nada: solo se silencia a propósito
            BackHandler { if (state !is AlarmState.Ringing) close() }
            NivelaTheme(dark = true) {
                AlarmScreen(
                    state = state,
                    onSilence = ::silence,
                    onDone = { openNivela -> if (openNivela) openNivela() else close() },
                    dashboard = dashboard,
                    nowMs = now,
                )
            }
        }
    }

    override fun onStart() {
        super.onStart()
        if (!countedVisible) {
            countedVisible = true
            graph.visibleScreens++
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        receive(intent)
    }

    private fun receive(intent: Intent) {
        val locked = getSystemService<KeyguardManager>()?.isKeyguardLocked == true
        when {
            // Se tocó la notificación justo cuando la alarma se resolvió sola: vamos al modo mesita en la app
            engine.state.value == AlarmState.Quiet -> openNivela()
            intent.action == SILENCE -> silence()
            // Si el teléfono ya está desbloqueado, pasamos directo al modo mesita real de la app
            !locked -> enterNivela(dismiss = false)
            else -> Unit
        }
    }

    private fun silence() {
        val alarm = (engine.state.value as? AlarmState.Ringing)?.alarm
        engine.silence()
        // Si el motor clásico también está sonando, un solo toque calla los dos
        NivelaBridge.stopAlarm()
        // La prueba se pide desde Ajustes y allí vuelve
        if (alarm?.test == false) openNivela()
    }

    private fun openNivela() {
        when {
            getSystemService<KeyguardManager>()?.isKeyguardLocked != true -> enterNivela(dismiss = false)
            Build.VERSION.SDK_INT >= 26 -> unlock()
            else -> {
                @Suppress("DEPRECATION")
                window.addFlags(WindowManager.LayoutParams.FLAG_DISMISS_KEYGUARD)
                enterNivela(dismiss = false)
            }
        }
    }

    /** Si la persona no desbloquea, se queda la confirmación de hasta cuándo calla, con su botón para abrir Nivela. */
    @RequiresApi(26)
    private fun unlock() {
        unlocking = true
        getSystemService<KeyguardManager>()?.requestDismissKeyguard(this, object : KeyguardManager.KeyguardDismissCallback() {
            override fun onDismissSucceeded() = enterNivela(dismiss = false)
            override fun onDismissCancelled() { unlocking = false }
            override fun onDismissError() { unlocking = false }
        })
    }

    private fun enterNivela(dismiss: Boolean = true) {
        startActivity(NivelaDashboardActivity.bedside(this))
        if (dismiss) engine.dismissed()
        finish()
    }

    private fun close() {
        engine.dismissed()
        finish()
    }

    override fun onStop() {
        if (countedVisible) {
            countedVisible = false
            graph.visibleScreens--
        }
        super.onStop()
        // No borramos Silenced al cederle el paso a NivelaDashboardActivity en modo mesita
        if (!isChangingConfigurations && !isFinishing) {
            engine.dismissed()
            if (graph.visibleScreens == 0) engine.remind()
        }
    }

    companion object {
        /** Silenciar y pasar al modo mesita, desde el botón de la notificación. */
        const val SILENCE = "dev.dawnt.nivela.SILENCE_AND_OPEN"
    }
}
