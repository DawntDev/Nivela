// SPDX-License-Identifier: GPL-3.0-or-later
package tk.glucodata

import android.content.Context
import android.text.Html
import dev.dawnt.nivela.domain.BluetoothRules
import dev.dawnt.nivela.domain.CalibrationRules
import dev.dawnt.nivela.domain.FingerCalibration
import dev.dawnt.nivela.domain.LinkStep
import dev.dawnt.nivela.domain.PastSensor
import dev.dawnt.nivela.domain.SensorAdjustment
import dev.dawnt.nivela.domain.SensorDetail
import dev.dawnt.nivela.domain.SensorTask
import dev.dawnt.nivela.domain.familyOf

/**
 * Lo que las pantallas de Nivela piden al motor sobre sus sensores: detalles de la conexión, calibraciones
 * y emparejamiento. Todo en el hilo principal, como hacían las pantallas clásicas.
 */
object NivelaSensors {
    private const val SIBIONICS = 0x10
    private const val AIDEX = 0x50
    private const val SIBIONICS_2 = 3
    private val CLOCKED = setOf(3, 0x30, 0x40)

    private fun pointerOf(name: String): Long = if (NivelaBridge.ready) Natives.str2sensorptr(name) else 0L
    private fun connectionOf(name: String): SuperGattCallback? = SensorBluetooth.mygatts()?.toList()?.firstOrNull { it.SerialNumber == name }

    fun detail(name: String): SensorDetail? {
        val pointer = pointerOf(name)
        if (pointer == 0L) return null
        val generation = Natives.getSensorptrLibreVersion(pointer)
        val connection = connectionOf(name)
        val twoParts = generation == SIBIONICS && Natives.getSensorptrSiSubtype(pointer) == SIBIONICS_2
        val step = { times: LongArray?, note: String? -> LinkStep(times?.get(0) ?: 0, times?.get(1) ?: 0, note.orEmpty().trim()) }
        return SensorDetail(
            name = name,
            family = familyOf(generation),
            address = connection?.mActiveDeviceAddress,
            rssi = connection?.readrssi?.takeIf { it < 0 },
            unattended = connection == null,
            link = step(connection?.constatchange, connection?.constatstatusstr),
            key = step(connection?.wrotepass, connection?.handshake),
            // El motor solo recuerda los momentos desde que se abrió la app
            glucose = step(connection?.charcha, null).let { it.copy(okMs = maxOf(it.okMs, NivelaBridge.lastReadingMs(pointer))) },
            warmup = maxOf(Natives.getManualWarmupMinutes(pointer), Natives.getMinimalWarmup(pointer)),
            warmupFloor = Natives.getMinimalWarmup(pointer),
            facts = plain(Natives.sensortextfromSensorptr(pointer)),
            canReset = twoParts,
            resetting = twoParts && Natives.getSensorptrResetSibionics2(pointer),
            canUnpair = generation == AIDEX && connection is AidexXGattCallback,
            hasHistory = connection != null && Natives.optionStreamHistory(connection.dataptr),
            usesClock = generation in CLOCKED,
        )
    }

    /** El motor escribe ese texto en HTML, con el nombre del sensor como título. */
    private fun plain(html: String?): String =
        Html.fromHtml(html.orEmpty().replace(Regex("<h1>.*?</h1>", RegexOption.DOT_MATCHES_ALL), ""), Html.FROM_HTML_MODE_COMPACT)
            .lines().map { it.replace(Regex("\\s+"), " ").trim() }.filter(String::isNotEmpty).joinToString("\n")

    fun setWarmup(name: String, minutes: Int) {
        val pointer = pointerOf(name)
        if (pointer != 0L) Natives.setManualWarmupMinutes(pointer, if (minutes <= Natives.getMinimalWarmup(pointer)) 0 else minutes)
    }

    fun bluetooth(): BluetoothRules = if (!NivelaBridge.ready) BluetoothRules() else BluetoothRules(
        Natives.getusebluetooth(), Natives.getpriority(), Natives.getAndroid13(), Natives.getalarmclock(), Natives.getStreamHistory(),
    )

    fun setBluetooth(context: Context, rules: BluetoothRules) {
        val before = bluetooth()
        if (rules.turbo != before.turbo) bluediag.setpriorities(rules.turbo, SensorBluetooth.mygatts())
        if (rules.system != before.system) SensorBluetooth.setAutoconnect(rules.system)
        if (rules.clock != before.clock) Natives.setalarmclock(rules.clock)
        if (rules.history != before.history) Natives.setStreamHistory(rules.history)
        if (rules.on != before.on) {
            Applic.refreshBluetoothPermissions(context)
            Applic.setbluetooth(context, rules.on)
        }
    }

    /** Olvida la dirección Bluetooth y vuelve a buscar el sensor. */
    fun searchAgain(name: String) {
        val connection = connectionOf(name) ?: return
        connection.searchforDeviceAddress()
        connection.close()
        SensorBluetooth.startscan()
    }

    /** Deja de leerlo. Su historial se queda y se puede volver a usar. */
    fun finish(name: String) {
        val pointer = pointerOf(name)
        if (pointer == 0L) return
        connectionOf(name)?.finishSensor() ?: Natives.finishfromSensorptr(pointer)
        SensorBluetooth.sensorEnded(name)
    }

    fun useAgain(name: String) {
        val pointer = pointerOf(name)
        if (pointer != 0L && Natives.useAgain(pointer)) connectNew()
    }

    /** Se conecta a los que se acaban de agregar. */
    private fun connectNew() {
        if (!Natives.getusebluetooth()) return Natives.updateUsedSensors()
        if (SensorBluetooth.blueone == null) Applic.possiblybluetooth(Applic.app) else SensorBluetooth.updateDevices()
        SuperGattCallback.glucosealarms?.setLossAlarm()
    }

    /** Los terminados, del más nuevo al más viejo. Los que nunca dieron una lectura son emparejamientos a medias. */
    fun past(): List<PastSensor> = if (!NivelaBridge.ready) emptyList() else NivelaBridge.allSensors().filter { it != 0L && !Natives.activeSensor(it) }.map {
        PastSensor(NivelaBridge.nameOf(it), familyOf(Natives.getSensorptrLibreVersion(it)), Natives.sensorStart(it) * 1000, NivelaBridge.lastReadingMs(it))
    }.filter { it.lastReadingMs > 0 }

    /** Sibionics 2: borra el transmisor la próxima vez que se conecte. */
    fun resetTransmitter(name: String) {
        val pointer = pointerOf(name)
        if (pointer != 0L) Natives.setSensorptrResetSibionics2(pointer, true)
    }

    /** Pide a un AiDEX X que olvide este teléfono y lo termina. [report] corre en el hilo principal. */
    fun unpair(name: String, report: (SensorTask) -> Unit) = task(name, report) { sensor, progress ->
        sensor.startUnpair(progress) {
            sensor.finishSensor()
            SensorBluetooth.sensorEnded(name)
            true
        }
    }

    /** Pide a un AiDEX X que borre su memoria y empiece de cero. */
    fun restart(name: String, report: (SensorTask) -> Unit) = task(name, report) { sensor, progress -> sensor.startClear(progress) { true } }

    private fun task(name: String, report: (SensorTask) -> Unit, start: (AidexXGattCallback, AidexXProgress) -> Unit) {
        val sensor = connectionOf(name) as? AidexXGattCallback ?: return report(SensorTask(done = true))
        start(sensor, object : AidexXProgress {
            private var last = SensorTask()
            private fun tell(change: (SensorTask) -> SensorTask) {
                Applic.getHandler().post { last = change(last); report(last) }
            }
            override fun postMessage(message: String) = tell { SensorTask(message) }
            override fun postFinished(message: String, success: Boolean) = tell { SensorTask(message, true, success) }
            override fun postCloser() = tell { it.copy(done = true) }
        })
    }

    fun calibrationRules(): CalibrationRules =
        if (!NivelaBridge.ready) CalibrationRules() else CalibrationRules(Natives.getDoCalibrate(), Natives.getCalibratePast(), Natives.getCalibrateA())

    fun setCalibrationRules(rules: CalibrationRules) {
        if (!NivelaBridge.ready) return
        Natives.setDoCalibrate(rules.on)
        if (rules.on) Natives.setshowcalibratedstream(true)
        Natives.setCalibratePast(rules.past)
        Natives.setCalibrateA(rules.slope)
    }

    /** Las de los sensores puestos, de la más nueva a la más vieja. También las hay mientras están apagadas. */
    fun calibrations(): List<FingerCalibration> {
        if (!NivelaBridge.ready) return emptyList()
        val point = CaliPara()
        return NivelaBridge.activeSensors().filter { it != 0L }.flatMap { sensor ->
            val name = NivelaBridge.nameOf(sensor)
            (0 until Natives.calibrateNR(sensor, 0)).mapNotNull {
                if (Natives.getCalibrator(sensor, 0, it, point)) point.time to SensorAdjustment(name, point.a, point.b) else null
            }
        }.groupBy({ it.first }, { it.second }).map { (time, adjustments) ->
            FingerCalibration(time, Natives.fingerstick(time / 1000).toDouble().takeIf(Double::isFinite), adjustments)
        }.sortedByDescending { it.timeMs }
    }

    /** Falso si a esa hora la glucosa cambiaba mucho o no había lecturas con las que comparar. */
    fun canCalibrate(timeMs: Long): Boolean = NivelaBridge.ready && !Natives.shouldExclude(timeMs)

    /** [value], en la unidad de la pantalla. El motor calcula en otro hilo: el resultado aparece en [calibrations]. */
    fun calibrate(value: Double, timeMs: Long): Boolean {
        if (!canCalibrate(timeMs) || !Natives.addFingerstick(timeMs / 1000, value.toFloat())) return false
        // Quien calibra quiere que se note
        if (!Natives.getDoCalibrate()) setCalibrationRules(calibrationRules().copy(on = true))
        return true
    }

    fun removeCalibration(timeMs: Long) {
        if (!NivelaBridge.ready) return
        if (Natives.removeFingerstick(timeMs / 1000)) return
        // La medición ya no está, solo quedó su ajuste
        val point = CaliPara()
        for (sensor in NivelaBridge.activeSensors()) for (which in 0..1) {
            val at = (0 until Natives.calibrateNR(sensor, which)).firstOrNull { Natives.getCalibrator(sensor, which, it, point) && point.time == timeMs } ?: continue
            Natives.removeCalibrator(sensor, which, at)
        }
    }
}
