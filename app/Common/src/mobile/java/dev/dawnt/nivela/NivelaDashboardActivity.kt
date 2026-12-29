// SPDX-License-Identifier: GPL-3.0-or-later
package dev.dawnt.nivela

import android.content.res.Configuration
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.viewModels
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.platform.LocalView
import androidx.core.content.edit
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.repeatOnLifecycle
import dev.dawnt.nivela.ui.NivelaScreen
import dev.dawnt.nivela.ui.colorsFor
import dev.dawnt.nivela.ui.dashboardState
import kotlinx.coroutines.delay
import tk.glucodata.NivelaBridge

/**
 * Panel de Nivela. Solo lee del motor de Juggluco: conexión, alarmas y ajustes siguen donde estaban, y
 * para ellos abre MainActivity en su propia tarea.
 */
class NivelaDashboardActivity : ComponentActivity() {
    private val model by viewModels<NivelaViewModel>()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        val systemDark = resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK == Configuration.UI_MODE_NIGHT_YES
        val themes = ThemeChoice(getSharedPreferences("nivela", MODE_PRIVATE), systemDark)
        setContent { Dashboard(themes) }
    }

    @Composable
    private fun Dashboard(themes: ThemeChoice) {
        val snapshot by model.snapshot.collectAsStateWithLifecycle()
        var hours by rememberSaveable { mutableIntStateOf(6) }
        var bedside by rememberSaveable { mutableStateOf(false) }
        var dark by remember { mutableStateOf(themes.dark) }
        val now by rememberNow()
        var ringing by remember { mutableStateOf(false) }

        val hero = remember(snapshot, now, dark) { colorsFor(dark).hero(dashboardState(snapshot, now, hours).hero) }
        SystemBars(lightHero = hero.background.luminance() > 0.4f, dark = dark, bedside = bedside)

        val lifecycle = LocalLifecycleOwner.current
        LaunchedEffect(bedside) {
            // El motor no avisa cuando empieza o termina de sonar
            if (bedside) lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
                while (true) {
                    ringing = NivelaBridge.alarmRinging
                    delay(1_000)
                }
            }
        }
        BackHandler(bedside) { bedside = false }

        NivelaScreen(
            snapshot = snapshot,
            nowMs = now,
            hours = hours,
            dark = dark,
            bedside = bedside,
            alarmRinging = ringing,
            onHours = { hours = it },
            onToggleTheme = {
                dark = !dark
                themes.dark = dark
            },
            onBedside = { bedside = it },
            onStopAlarm = {
                NivelaBridge.stopAlarm()
                ringing = false
            },
            onOpen = { NivelaBridge.open(this, it) },
        )
    }

    @Composable
    private fun SystemBars(lightHero: Boolean, dark: Boolean, bedside: Boolean) {
        val view = LocalView.current
        val bars = remember(view) { WindowCompat.getInsetsController(window, view) }
        SideEffect {
            bars.isAppearanceLightStatusBars = lightHero && !bedside
            bars.isAppearanceLightNavigationBars = !dark && !bedside
        }
        DisposableEffect(bedside) {
            if (bedside) {
                view.keepScreenOn = true
                bars.systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
                bars.hide(WindowInsetsCompat.Type.systemBars())
            }
            onDispose {
                if (bedside) {
                    view.keepScreenOn = false
                    bars.show(WindowInsetsCompat.Type.systemBars())
                }
            }
        }
    }
}

/** Hora actual, cada 15 s y al volver a la pantalla: con ella envejece la última lectura. */
@Composable
private fun rememberNow() = LocalLifecycleOwner.current.let { owner ->
    produceState(System.currentTimeMillis(), owner) {
        owner.repeatOnLifecycle(Lifecycle.State.STARTED) {
            while (true) {
                value = System.currentTimeMillis()
                delay(15_000)
            }
        }
    }
}

/** Sin elección propia, el tema es el del sistema. Elegir el mismo que el sistema borra la elección. */
private class ThemeChoice(private val prefs: android.content.SharedPreferences, private val systemDark: Boolean) {
    var dark: Boolean
        get() = if (prefs.contains(KEY)) prefs.getBoolean(KEY, systemDark) else systemDark
        set(value) = prefs.edit { if (value == systemDark) remove(KEY) else putBoolean(KEY, value) }

    private companion object {
        const val KEY = "dark"
    }
}
