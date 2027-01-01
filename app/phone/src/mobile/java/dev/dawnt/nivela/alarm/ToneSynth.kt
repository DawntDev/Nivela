// SPDX-License-Identifier: GPL-3.0-or-later
package dev.dawnt.nivela.alarm

import dev.dawnt.nivela.data.Tone
import kotlin.math.PI
import kotlin.math.asin
import kotlin.math.roundToInt
import kotlin.math.sign
import kotlin.math.sin

/** Los cuatro tonos se calculan en vez de grabarse: no pesan en la app y suenan igual en todos los teléfonos. */
object ToneSynth {
    const val SAMPLE_RATE = 44_100
    private const val ATTACK = 0.012
    private const val RELEASE = 0.03

    private class Note(val hertz: Double, val at: Double, val seconds: Double)
    private enum class Wave { Sine, Triangle, Square }
    private class Score(val wave: Wave, val level: Double, val decays: Boolean, vararg val notes: Note)

    private fun score(tone: Tone) = when (tone) {
        Tone.Pico -> Score(Wave.Sine, 0.95, false, Note(880.0, 0.0, 0.15), Note(880.0, 0.2, 0.15), Note(1175.0, 0.4, 0.3))
        Tone.Bell -> Score(Wave.Triangle, 0.6, true, Note(1319.0, 0.0, 0.85), Note(1976.0, 0.0, 0.5))
        Tone.Siren -> Score(
            Wave.Square, 0.5, false,
            Note(660.0, 0.0, 0.22), Note(990.0, 0.22, 0.22), Note(660.0, 0.44, 0.22), Note(990.0, 0.66, 0.2),
        )
        Tone.Soft -> Score(Wave.Sine, 0.6, false, Note(523.0, 0.0, 0.35), Note(659.0, 0.35, 0.45))
    }

    /** Un segundo de audio mono de 16 bits. Empieza y termina en silencio, para repetirse sin chasquidos. */
    fun loop(tone: Tone): ShortArray {
        val score = score(tone)
        val mix = DoubleArray(SAMPLE_RATE)
        for (note in score.notes) {
            val start = (note.at * SAMPLE_RATE).roundToInt()
            val length = minOf((note.seconds * SAMPLE_RATE).roundToInt(), mix.size - start)
            for (i in 0 until length) {
                val t = i.toDouble() / SAMPLE_RATE
                val left = (length - i).toDouble() / SAMPLE_RATE
                val envelope = minOf(1.0, t / ATTACK, left / RELEASE) * if (score.decays) left / note.seconds else 1.0
                mix[start + i] += wave(score.wave, 2 * PI * note.hertz * t) * envelope * score.level
            }
        }
        return ShortArray(mix.size) { (mix[it].coerceIn(-1.0, 1.0) * Short.MAX_VALUE).roundToInt().toShort() }
    }

    private fun wave(wave: Wave, phase: Double) = when (wave) {
        Wave.Sine -> sin(phase)
        Wave.Triangle -> 2 / PI * asin(sin(phase))
        Wave.Square -> sign(sin(phase))
    }
}
