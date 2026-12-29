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
import androidx.compose.runtime.setValue
import androidx.core.content.getSystemService
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.dawnt.nivela.Nivela
import dev.dawnt.nivela.NivelaDashboardActivity
import dev.dawnt.nivela.ui.AlarmScreen
import dev.dawnt.nivela.ui.NivelaTheme
import kotlinx.coroutines.delay
import tk.glucodata.NivelaBridge

/**
 * La alarma a pantalla completa, también sobre la pantalla bloqueada. Al silenciarla abre la curva; si el teléfono
 * está bloqueado pide antes desbloquearlo. Se cierra sola cuando deja de hacer falta.
 */
class NivelaAlarmActivity : ComponentActivity() {
    private val engine by lazy { Nivela.of(this).alarms }

    /** Android está pidiendo el PIN o la huella para pasar a Nivela. */
    private var unlocking by mutableStateOf(false)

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
        setContent {
            val state by engine.state.collectAsStateWithLifecycle()
            LaunchedEffect(state, unlocking) {
                when (state) {
                    AlarmState.Quiet -> finish()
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
            NivelaTheme(dark = true) { AlarmScreen(state, ::silence) { openNivela -> if (openNivela) openNivela() else close() } }
        }
        if (savedInstanceState == null) receive(intent)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        receive(intent)
    }

    private fun receive(intent: Intent) = when {
        // Se tocó la notificación justo cuando la alarma se resolvió sola: lo que interesa es la curva
        engine.state.value == AlarmState.Quiet -> openNivela()
        intent.action == SILENCE -> silence()
        else -> Unit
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
            getSystemService<KeyguardManager>()?.isKeyguardLocked != true -> enterNivela()
            Build.VERSION.SDK_INT >= 26 -> unlock()
            else -> {
                @Suppress("DEPRECATION")
                window.addFlags(WindowManager.LayoutParams.FLAG_DISMISS_KEYGUARD)
                enterNivela()
            }
        }
    }

    /** Si la persona no desbloquea, se queda la confirmación de hasta cuándo calla, con su botón para abrir Nivela. */
    @RequiresApi(26)
    private fun unlock() {
        unlocking = true
        getSystemService<KeyguardManager>()?.requestDismissKeyguard(this, object : KeyguardManager.KeyguardDismissCallback() {
            override fun onDismissSucceeded() = enterNivela()
            override fun onDismissCancelled() { unlocking = false }
            override fun onDismissError() { unlocking = false }
        })
    }

    private fun enterNivela() {
        startActivity(NivelaDashboardActivity.live(this))
        close()
    }

    private fun close() {
        engine.dismissed()
        finish()
    }

    override fun onStop() {
        super.onStop()
        if (!isChangingConfigurations) engine.dismissed()
    }

    companion object {
        /** Silenciar y pasar a la curva, desde el botón de la notificación. */
        const val SILENCE = "dev.dawnt.nivela.SILENCE_AND_OPEN"
    }
}
