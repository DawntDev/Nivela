// SPDX-License-Identifier: GPL-3.0-or-later
package tk.glucodata

import android.content.Context
import android.content.Intent

/**
 * Lo único que la pantalla Nivela conoce del motor de Juggluco. Está en este paquete porque parte de lo
 * que necesita solo es visible aquí. Cuando exista nivela-core (UniFFI), se sustituye este archivo.
 */
object NivelaBridge {
    /** mg/dL y hora en milisegundos, en el mismo orden. */
    class History(val timesMs: LongArray, val mgdl: IntArray)

    class Latest(val timeMs: Long, val text: String, val mgdlPerMinute: Float, val sensor: String?)

    /** Pantallas clásicas a las que se puede ir; los valores los reconoce MainActivity.openNivelaScreen. */
    enum class Screen(val id: String) {
        Classic(""), Pair("pair"), Sensors("sensors"), Settings("settings"), Nightscout("nightscout")
    }

    /** Falso si no cargó la biblioteca nativa o no hay espacio: llamar a Natives cerraría la app. */
    val ready: Boolean get() = Applic.stopprogram == 0 && Applic.initproccalled

    val usesMmol: Boolean get() = Natives.getunit() == 1

    /**
     * Punteros a los sensores activos. Recalcula una lista global del motor, así que se llama desde el
     * hilo principal, igual que hacen las pantallas clásicas.
     */
    fun activeSensors(): LongArray = Natives.activeSensorPtrs() ?: LongArray(0)

    /** Cambia cuando el sensor guarda otra lectura. Es barato: no recorre el historial. */
    fun readingCount(sensor: Long): Int = nextPosition(Natives.streamfromSensorptr(sensor, MAX_POSITION))

    /** Lecturas del sensor, ya calibradas, desde [fromSeconds]. */
    fun history(sensor: Long, fromSeconds: Long): History {
        val count = readingCount(sensor)
        // Las lecturas se guardan por orden de llegada: se busca la primera por bisección en vez de
        // recorrer hasta 15 días de historial
        var lo = 0
        var hi = count
        while (lo < hi) {
            val mid = (lo + hi) / 2
            val packed = Natives.streamfromSensorptr(sensor, mid)
            val time = seconds(packed)
            if (time != 0L && time < fromSeconds) lo = mid + 1 else hi = mid
        }
        val times = LongArray(count - lo)
        val values = IntArray(count - lo)
        var size = 0
        var position = lo
        while (position < count) {
            val packed = Natives.streamfromSensorptr(sensor, position)
            val time = seconds(packed)
            if (time == 0L) break
            if (time >= fromSeconds) {
                times[size] = time * 1000
                values[size++] = ((packed ushr 32) and 0xFFFF).toInt()
            }
            position = maxOf(position + 1, nextPosition(packed))
        }
        return History(times.copyOf(size), values.copyOf(size))
    }

    /** La última lectura con el texto exacto que muestra la notificación. */
    fun latest(): Latest? = Natives.lastglucose()?.let {
        Latest(it.time * 1000, it.value.orEmpty(), it.rate, it.sensorid?.takeIf(String::isNotBlank))
    }

    val alarmRinging: Boolean get() = ready && Natives.getisalarm()

    fun stopAlarm() = Notify.stopalarm()

    fun open(context: Context, screen: Screen) {
        context.startActivity(
            Intent(context, MainActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                .putExtra(MainActivity.NIVELA_SCREEN, screen.id)
        )
    }

    // streamfromSensorptr devuelve [siguiente posición:16][mg/dL:16][segundos:32]
    private const val MAX_POSITION = 0xFFFF
    private fun seconds(packed: Long) = packed and 0xFFFFFFFFL
    private fun nextPosition(packed: Long) = (packed ushr 48).toInt()
}
