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
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.core.content.getSystemService
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.dawnt.nivela.Nivela
import dev.dawnt.nivela.NivelaDashboardActivity
import dev.dawnt.nivela.ui.AlarmScreen
import dev.dawnt.nivela.ui.NivelaTheme
import kotlinx.coroutines.delay
import tk.glucodata.NivelaBridge

/** La alarma a pantalla completa, también sobre la pantalla bloqueada. Se cierra sola cuando deja de hacer falta. */
class NivelaAlarmActivity : ComponentActivity() {
    private val engine by lazy { Nivela.of(this).alarms }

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
            LaunchedEffect(state) {
                when (state) {
                    AlarmState.Quiet -> finish()
                    // Tiempo para leer la confirmación; luego la pantalla puede volver a apagarse
                    is AlarmState.Silenced -> {
                        delay(20_000)
                        done(false)
                    }
                    is AlarmState.Ringing -> Unit
                }
            }
            // Mientras suena, el gesto de volver no hace nada: solo se silencia a propósito
            BackHandler { if (state !is AlarmState.Ringing) done(false) }
            NivelaTheme(dark = true) { AlarmScreen(state, ::silence, ::done) }
        }
    }

    private fun silence() {
        engine.silence()
        // Si el motor clásico también está sonando, un solo toque calla los dos
        NivelaBridge.stopAlarm()
    }

    private fun done(openNivela: Boolean) {
        engine.dismissed()
        if (openNivela) {
            startActivity(Intent(this, NivelaDashboardActivity::class.java))
            if (Build.VERSION.SDK_INT >= 26) getSystemService<KeyguardManager>()?.requestDismissKeyguard(this, null)
        }
        finish()
    }

    override fun onStop() {
        super.onStop()
        if (!isChangingConfigurations) engine.dismissed()
    }
}
