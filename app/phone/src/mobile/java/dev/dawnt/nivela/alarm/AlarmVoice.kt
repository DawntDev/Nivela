// SPDX-License-Identifier: GPL-3.0-or-later
package dev.dawnt.nivela.alarm

import android.content.Context
import android.media.AudioAttributes
import android.os.Handler
import android.os.Looper
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import android.util.Log
import androidx.core.os.ConfigurationCompat
import dev.dawnt.nivela.domain.AlarmKind
import dev.dawnt.nivela.domain.Trend
import dev.dawnt.nivela.domain.formatGlucose
import dev.dawnt.nivela.ui.label
import java.util.Locale
import tk.glucodata.R

/** «Glucosa 64, bajando». Con una baja en camino dice antes qué pasa, porque la cifra sola parece normal. */
fun Context.spokenAlarm(alarm: Alarm): String {
    if (alarm.kind == AlarmKind.Lost) return getString(R.string.nivela_alarm_lost_title)
    val value = getString(R.string.nivela_speak_glucose, formatGlucose(alarm.mgdl, alarm.unit))
    val reading = if (alarm.trend == Trend.None) value else getString(R.string.nivela_state_with_trend, value, getString(alarm.trend.label))
    return if (alarm.kind == AlarmKind.Forecast) "${getString(alarm.kind.title)}. $reading" else reading
}

/**
 * Lee la alarma con la voz del teléfono, por el canal de alarma. Es un extra: si no hay voz instalada o no
 * habla el idioma, el tono sigue sonando igual.
 *
 * @param onTalking avisa cuándo empieza y termina, para bajar el tono mientras habla. Hilo principal.
 */
internal class AlarmVoice(private val context: Context, private val attributes: AudioAttributes, private val onTalking: (Boolean) -> Unit) {
    private val main = Handler(Looper.getMainLooper())
    private var engine: TextToSpeech? = null
    private var ready = false
    private var pending: String? = null

    fun say(text: String) {
        if (engine != null) {
            if (ready) talk(text) else pending = text
            return
        }
        pending = text
        var mine: TextToSpeech? = null
        mine = TextToSpeech(context) { status ->
            // Puede llegar cuando la alarma ya se calló, o incluso antes de que termine el constructor
            main.post { if (engine === mine) started(status) }
        }
        engine = mine
    }

    private fun started(status: Int) {
        val engine = engine ?: return
        val locale = ConfigurationCompat.getLocales(context.resources.configuration)[0] ?: Locale.getDefault()
        if (status != TextToSpeech.SUCCESS || engine.setLanguage(locale) < TextToSpeech.LANG_AVAILABLE) {
            Log.w("NivelaAlarm", "no voice for $locale, status $status")
            return
        }
        engine.setAudioAttributes(attributes)
        engine.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
            private fun tell(talking: Boolean) = main.post { if (this@AlarmVoice.engine === engine) onTalking(talking) }
            override fun onStart(id: String?) { tell(true) }
            override fun onDone(id: String?) { tell(false) }
            override fun onStop(id: String?, interrupted: Boolean) { tell(false) }
            @Deprecated("Deprecated in Java")
            override fun onError(id: String?) { tell(false) }
            override fun onError(id: String?, code: Int) { tell(false) }
        })
        ready = true
        pending?.let(::talk)
        pending = null
    }

    private fun talk(text: String) {
        engine?.speak(text, TextToSpeech.QUEUE_FLUSH, null, "alarm")
    }

    fun stop() {
        engine?.shutdown()
        engine = null
        ready = false
        pending = null
    }
}
