// SPDX-License-Identifier: GPL-3.0-or-later
package dev.dawnt.nivela.alarm

import android.app.NotificationManager
import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioTrack
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.VibrationAttributes
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import android.util.Log
import androidx.core.content.edit
import androidx.core.content.getSystemService
import dev.dawnt.nivela.data.Tone
import dev.dawnt.nivela.domain.AlarmKind

private const val TAG = "NivelaAlarm"

/**
 * Sonido y vibración de las alarmas. USAGE_ALARM usa el volumen de alarma, que el modo silencio no toca, y
 * pasa por No molestar mientras la persona permita alarmas en él.
 */
class AlarmPlayer(private val context: Context) {
    private val handler = Handler(Looper.getMainLooper())
    private val attributes = AudioAttributes.Builder()
        .setUsage(AudioAttributes.USAGE_ALARM)
        .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
        .build()
    private val totalSilence = TotalSilence(context)
    private var track: AudioTrack? = null
    private var vibrating = false
    private val voice = AlarmVoice(context, attributes) { talking ->
        duck = if (talking) 0.15f else 1f
        applyVolume()
    }

    /** Volumen de la rampa, y cuánto baja mientras habla la voz. */
    private var level = 1f
    private var duck = 1f

    /**
     * Suena y vibra hasta [stop]. Empieza a medio volumen y sube, más deprisa si es urgente.
     *
     * @param vibrateFirst solo vibra durante [VIBRATE_FIRST_MS]; si el teléfono no vibra, suena ya
     * @param say lo que se lee en voz alta, con la lectura de ese momento; null si no se quiere voz
     */
    fun start(tone: Tone, kind: AlarmKind, vibrateFirst: Boolean = false, say: (() -> String)? = null) {
        stop()
        totalSilence.lift()
        vibrate(kind)
        val sound = {
            play(tone, loops = -1)
            ramp(System.nanoTime(), if (kind == AlarmKind.Urgent) 8_000 else 25_000)
            if (say != null) speak(say)
        }
        if (vibrateFirst && vibrating) handler.postDelayed(sound, VIBRATE_FIRST_MS) else sound()
    }

    private fun speak(say: () -> String) {
        voice.say(say())
        handler.postDelayed({ speak(say) }, SPEAK_EVERY_MS)
    }

    /** Una muestra corta, con el volumen real de alarma. */
    fun preview(tone: Tone) {
        stop()
        play(tone, loops = 1)
        handler.postDelayed(::stop, 2_200)
    }

    fun stop() {
        handler.removeCallbacksAndMessages(null)
        track?.let {
            runCatching { it.pause() }
            it.release()
        }
        track = null
        voice.stop()
        duck = 1f
        level = 1f
        if (vibrating) vibrator()?.cancel()
        vibrating = false
        totalSilence.restore()
    }

    private fun play(tone: Tone, loops: Int) {
        val samples = ToneSynth.loop(tone)
        try {
            val format = AudioFormat.Builder()
                .setSampleRate(ToneSynth.SAMPLE_RATE)
                .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                .build()
            track = AudioTrack(attributes, format, samples.size * 2, AudioTrack.MODE_STATIC, AudioManager.AUDIO_SESSION_ID_GENERATE).apply {
                write(samples, 0, samples.size)
                setLoopPoints(0, samples.size, loops)
                play()
            }
        } catch (e: Exception) {
            // Sin sonido quedan la vibración y la pantalla: no se puede perder la alarma entera
            Log.e(TAG, "no sound", e)
        }
    }

    private fun ramp(startNs: Long, durationMs: Long) {
        val progress = ((System.nanoTime() - startNs) / 1e6 / durationMs).coerceIn(0.0, 1.0).toFloat()
        level = 0.45f + 0.55f * progress
        applyVolume()
        if (progress < 1f) handler.postDelayed({ ramp(startNs, durationMs) }, 250)
    }

    private fun applyVolume() {
        track?.setVolume(level * duck)
    }

    /** Distinta para cada alarma, para reconocerla sin mirar. */
    private fun vibrate(kind: AlarmKind) {
        val pattern = when (kind) {
            AlarmKind.Urgent -> longArrayOf(0, 900, 150, 900, 250)
            AlarmKind.Low -> longArrayOf(0, 500, 200, 500, 700)
            AlarmKind.Forecast, AlarmKind.Falling -> longArrayOf(0, 500, 900)
            AlarmKind.High, AlarmKind.Elevated, AlarmKind.Rising -> longArrayOf(0, 180, 120, 180, 120, 180, 900)
            AlarmKind.Lost -> longArrayOf(0, 300, 1_200)
        }
        val vibrator = vibrator()?.takeIf { it.hasVibrator() } ?: return
        vibrating = true
        when {
            Build.VERSION.SDK_INT >= 33 -> vibrator.vibrate(
                VibrationEffect.createWaveform(pattern, 0),
                VibrationAttributes.createForUsage(VibrationAttributes.USAGE_ALARM),
            )
            Build.VERSION.SDK_INT >= 26 -> @Suppress("DEPRECATION") vibrator.vibrate(VibrationEffect.createWaveform(pattern, 0), attributes)
            else -> @Suppress("DEPRECATION") vibrator.vibrate(pattern, 0, attributes)
        }
    }

    private fun vibrator(): Vibrator? =
        if (Build.VERSION.SDK_INT >= 31) context.getSystemService<VibratorManager>()?.defaultVibrator
        else context.getSystemService()

    companion object {
        const val VIBRATE_FIRST_MS = 15_000L
        private const val SPEAK_EVERY_MS = 30_000L
    }
}

/**
 * El silencio total calla incluso las alarmas. Con acceso a No molestar, se baja a «solo alarmas» mientras
 * suena y luego se devuelve como estaba.
 *
 * Desde Android 15 esto ya no es posible: el sistema combina las reglas de todas las apps y gana la más
 * estricta. Allí no se intenta; Ajustes avisa de que las alarmas quedarían mudas.
 * https://developer.android.com/about/versions/15/behavior-changes-15
 */
private class TotalSilence(context: Context) {
    private val manager = context.getSystemService<NotificationManager>()
    private val prefs = context.getSharedPreferences("nivela.alarm", Context.MODE_PRIVATE)

    init {
        // Si la app murió mientras sonaba, el teléfono quedó en «solo alarmas»
        restore()
    }

    fun lift() {
        if (Build.VERSION.SDK_INT !in 23..34 || manager?.isNotificationPolicyAccessGranted != true) return
        val current = manager.currentInterruptionFilter
        val mute = current == NotificationManager.INTERRUPTION_FILTER_NONE
        if (!mute) return
        prefs.edit(commit = true) { putInt(KEY, current) }
        manager.setInterruptionFilter(NotificationManager.INTERRUPTION_FILTER_ALARMS)
    }

    fun restore() {
        if (Build.VERSION.SDK_INT !in 23..34) return
        val previous = prefs.getInt(KEY, 0).takeIf { it != 0 } ?: return
        prefs.edit { remove(KEY) }
        // Si la persona lo cambió mientras sonaba, manda su elección
        if (manager?.isNotificationPolicyAccessGranted == true &&
            manager.currentInterruptionFilter == NotificationManager.INTERRUPTION_FILTER_ALARMS
        ) manager.setInterruptionFilter(previous)
    }

    private companion object {
        const val KEY = "filter"
    }
}
