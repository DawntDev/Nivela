// SPDX-License-Identifier: GPL-3.0-or-later
package tk.glucodata

import android.app.Notification
import android.content.Context
import android.content.Intent
import dev.dawnt.nivela.data.Calibration
import dev.dawnt.nivela.data.SensorCalibration
import uniffi.nivela_core.AidexState
import uniffi.nivela_core.StoredSensor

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
        Classic(""), Pair("pair"), Sensors("sensors"), Calibrate("calibrate")
    }

    /** Lo que el motor sabe de un sensor activo. Las horas valen 0 si aún no las conoce. */
    class Sensor(
        val name: String,
        /** Código de familia de SensorGlucoseData.getSensorgen2. */
        val generation: Int,
        val startMs: Long,
        val endMs: Long,
        /** dBm; null mientras el sensor no lo dé. */
        val rssi: Int?,
        val lastReadingMs: Long,
        /** Última vez que el Bluetooth se conectó y se cortó. */
        val connectedMs: Long,
        val lostMs: Long,
    )

    /** Falso si no cargó la biblioteca nativa o no hay espacio: llamar a Natives cerraría la app. */
    val ready: Boolean get() = Applic.stopprogram == 0 && Applic.initproccalled

    val usesMmol: Boolean get() = Natives.getunit() == 1

    /** Cambia la unidad en todo el motor: notificación clásica, widget y reloj. Hilo principal. */
    fun setMmol(mmol: Boolean) {
        if (ready && mmol != usesMmol) Applic.app.setunit(if (mmol) 1 else 2)
    }

    /** El rango objetivo se guarda también en el motor, para que sus gráficas y las de Nivela coincidan. */
    fun setTargetRange(lowMgdl: Int, highMgdl: Int) {
        if (!ready) return
        val factor = if (usesMmol) Applic.mgdLmult.toFloat() else 1f
        Natives.setTargetRange(lowMgdl / factor, highMgdl / factor)
    }

    /**
     * [listener] corre en el hilo que trajo la lectura, casi siempre el de Bluetooth, con el teléfono
     * despierto solo un instante: debe ser breve y pedir su propio wake lock si necesita más.
     */
    fun onReading(listener: (() -> Unit)?) {
        SuperGattCallback.onreading = listener?.let { Runnable(it) }
    }

    /** Sensores activos, en el orden del motor: del más nuevo al más viejo. Hilo principal, como [activeSensors]. */
    fun sensors(): List<Sensor> {
        if (!ready) return emptyList()
        val connections = SensorBluetooth.mygatts()?.toList().orEmpty()
        return activeSensors().filter { it != 0L }.map { pointer ->
            val name = Natives.namefromSensorptr(pointer)
            val connection = connections.firstOrNull { it.SerialNumber == name }
            val startMs = connection?.sensorstartmsec ?: 0
            // getSensorEndData lee exactamente 11 caracteres; si aún no tiene hora de inicio, no sabemos el fin
            val end = if (name.length >= 11 && startMs > 0) (Natives.getSensorEndData(name) and 0xFFFFFFFFL) * 1000 else 0L
            Sensor(
                name = name,
                generation = Natives.getSensorptrLibreVersion(pointer),
                startMs = startMs,
                endMs = end,
                rssi = connection?.readrssi?.takeIf { it < 0 },
                lastReadingMs = lastReadingMs(pointer),
                connectedMs = connection?.constatchange?.get(0) ?: 0,
                lostMs = connection?.constatchange?.get(1) ?: 0,
            )
        }
    }

    /** Mientras Nivela vigila, su notificación es también la del servicio del motor: así solo hay una. Hilo principal. */
    fun shareNotification(id: Int, notification: Notification) {
        if (ready) Notify.share(id, notification)
    }

    /** Nivela dejó de vigilar: el motor vuelve a poner la suya. */
    fun releaseNotification() {
        if (ready) Notify.unshare()
    }

    /** El mismo nombre que da [sensors]. */
    fun nameOf(sensor: Long): String = Natives.namefromSensorptr(sensor)

    fun lastReadingMs(sensor: Long): Long {
        val count = readingCount(sensor)
        return if (count > 0) seconds(Natives.streamfromSensorptr(sensor, count - 1)) * 1000 else 0
    }

    /**
     * Punteros a los sensores activos. Recalcula una lista global del motor, así que se llama desde el
     * hilo principal, igual que hacen las pantallas clásicas.
     */
    fun activeSensors(): LongArray = Natives.activeSensorPtrs() ?: LongArray(0)

    /** Cambia cuando el sensor guarda otra lectura. Es barato: no recorre el historial. */
    fun readingCount(sensor: Long): Int = nextPosition(Natives.streamfromSensorptr(sensor, MAX_POSITION))

    /** Cambia cuando las mismas lecturas pasan a valer otra cosa: otra calibración, o encenderlas y apagarlas. */
    fun calibrationMark(sensors: LongArray): Int {
        val point = CaliPara()
        var mark = listOf(Natives.getDoCalibrate(), Natives.getCalibratePast(), Natives.getCalibrateA()).hashCode()
        for (sensor in sensors) for (index in 0 until Natives.calibrateNR(sensor, 0))
            if (Natives.getCalibrator(sensor, 0, index, point)) mark = 31 * mark + listOf(point.time, point.a, point.b).hashCode()
        return mark
    }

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

    /**
     * Las calibraciones de [sensors], o de los activos, que el motor aplica a las lecturas de [history]. Sin puntos si no hay o si
     * están apagadas. Hilo principal, como [activeSensors].
     */
    fun calibrations(sensors: LongArray? = null): List<SensorCalibration> {
        if (!ready) return emptyList()
        val on = Natives.getDoCalibrate()
        // El motor da `b` en la unidad de la pantalla
        val unit = if (usesMmol) Applic.mgdLmult.toDouble() else 1.0
        val point = CaliPara()
        return (sensors ?: activeSensors()).filter { it != 0L }.map { sensor ->
            val points = (0 until if (on) Natives.calibrateNR(sensor, STREAM) else 0)
                // El motor escribe siempre en el mismo objeto: hay que copiarlo antes de pedir el siguiente
                .mapNotNull { if (Natives.getCalibrator(sensor, STREAM, it, point)) Calibration(point.time, point.a, point.b * unit) else null }
            SensorCalibration(nameOf(sensor), Natives.getCalibratePast(), points)
        }
    }

    /** Todos los guardados, también los terminados, del más nuevo al más viejo. Hilo principal, como [activeSensors]. */
    fun allSensors(): LongArray = Natives.allSensorPtrs() ?: LongArray(0)

    fun stored(sensor: Long) = StoredSensor(nameOf(sensor), Natives.getSensorptrLibreVersion(sensor), Natives.sensorStart(sensor))

    /** Las lecturas sin calibrar desde la posición [from], como las lee `core/src/store.rs`. */
    fun rawReadings(sensor: Long, from: Int): ByteArray = Natives.rawPolls(sensor, from) ?: ByteArray(0)

    /** Lo que el motor recuerda de un AiDEX X; null si es otro sensor. */
    fun aidexState(sensor: Long): AidexState? {
        val s = Natives.aidexXstate(sensor) ?: return null
        return AidexState(
            serial = nameOf(sensor), key = Natives.aidexXkey(sensor) ?: ByteArray(0),
            start = s[0], offset = s[1].toInt(), shift = s[2].toInt(), timed = s[3] != 0L,
            received = s[4].toInt(), present = s[5].toInt(), count = s[6].toInt(), missing = emptyList(),
        )
    }

    /** Lo que pasa por la conexión de un AiDEX X. Ver [AidexXTap]. */
    fun onAidex(listener: AidexXTap?) {
        SuperGattCallback.aidextap = listener
    }

    /** La última lectura con el texto exacto que muestra la notificación. */
    fun latest(): Latest? = Natives.lastglucose()?.let {
        Latest(it.time * 1000, it.value.orEmpty(), it.rate, it.sensorid?.takeIf(String::isNotBlank))
    }

    fun open(context: Context, screen: Screen) {
        context.startActivity(
            Intent(context, MainActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                .putExtra(MainActivity.NIVELA_SCREEN, screen.id)
        )
    }

    /** Arranca el motor Bluetooth/red si hay sensores activos y aún no se inició desde MainActivity. */
    fun ensureBluetooth(context: Context) {
        if (!ready) return
        Applic.refreshBluetoothPermissions(context.applicationContext)
        if (SensorBluetooth.blueone == null && activeSensors().isNotEmpty()) {
            Applic.possiblybluetooth(context.applicationContext)
        }
    }

    /** Conecta un sensor AiDEX X / LinX / Lumi / Smart directo por su nombre Bluetooth, sin QR. */
    fun pairBleSensor(context: Context, deviceName: String, address: String? = null): String? {
        if (!ready) return null
        Applic.refreshBluetoothPermissions(context.applicationContext)
        if (Natives.getunit() == 0) Applic.app.setunit(2)
        if (!Natives.getusebluetooth() || SensorBluetooth.blueone == null) {
            Applic.setbluetooth(context.applicationContext, true)
        }
        val name = Natives.aidexXaddSensorByDeviceName(deviceName)
        if (name.isNullOrEmpty()) return null
        MainActivity.tocalendarapp = true
        SensorBluetooth.updateDevices()
        if (!address.isNullOrEmpty() && android.bluetooth.BluetoothAdapter.checkBluetoothAddress(address)) {
            val cb = SensorBluetooth.mygatts()?.firstOrNull { it.SerialNumber == name }
            if (cb != null) {
                cb.setDeviceAddress(address)
                SensorBluetooth.goscan()
            }
        }
        android.util.Log.i("Nivela", "pairBleSensor: name=$name addr=$address blueone=${SensorBluetooth.blueone != null} useBt=${Natives.getusebluetooth()} mayScan=${Applic.mayscan()}")
        SuperGattCallback.glucosealarms?.setLossAlarm()
        return name
    }

    // streamfromSensorptr devuelve [siguiente posición:16][mg/dL:16][segundos:32]
    private const val MAX_POSITION = 0xFFFF

    /** Las lecturas por minuto, que son las que se enseñan; 1 son las del historial. */
    private const val STREAM = 0
    private fun seconds(packed: Long) = packed and 0xFFFFFFFFL
    private fun nextPosition(packed: Long) = (packed ushr 48).toInt()
}
