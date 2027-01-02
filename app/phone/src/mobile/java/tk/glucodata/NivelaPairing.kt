// SPDX-License-Identifier: GPL-3.0-or-later
package tk.glucodata

import android.content.Context
import android.nfc.Tag
import android.os.VibrationEffect
import android.os.Vibrator
import android.util.Log
import dev.dawnt.nivela.domain.PairProblem
import dev.dawnt.nivela.domain.PairStep
import dev.dawnt.nivela.domain.SensorFamily
import dev.dawnt.nivela.domain.familyOf
import dev.dawnt.nivela.domain.libreProblem

/** Emparejar con el código de la caja o acercando el teléfono. Sigue los mismos pasos que PhotoScan, GetGS3ID y ScanNfcV. */
object NivelaPairing {
    private const val SIBIONICS = 0x10
    private const val SIBIONICS_GS3 = 0x15
    private const val SIBIONICS_2 = 3

    /** Los que ya estaban puestos: si se vuelven a escanear y se deja a medias, no se quitan. */
    private var before = emptySet<String>()
    private fun remember() { before = NivelaBridge.activeSensors().filter { it != 0L }.mapTo(HashSet(), NivelaBridge::nameOf) }

    /** Lo que traía el código de la caja. Hilo principal. */
    fun scanned(context: Context, code: String): PairStep {
        if (!NivelaBridge.ready) return PairStep.Failed(PairProblem.NotAdded)
        if (Natives.getunit() == 0) Applic.app.setunit(2)
        remember()
        val meter = intArrayOf(-1)
        val name = Natives.addSIscangetName(code, meter)
        if (!name.isNullOrEmpty()) return added(context, name)
        return if (meter[0] >= 0) addMeter(meter[0]) else PairStep.Failed(PairProblem.UnknownCode)
    }

    private fun added(context: Context, name: String): PairStep {
        val pointer = Natives.str2sensorptr(name)
        return when (Natives.getSensorptrLibreVersion(pointer)) {
            SIBIONICS -> PairStep.Model(name, Natives.getSensorptrSiSubtype(pointer))
            SIBIONICS_GS3 -> PairStep.Account(name, Natives.getGS3id())
            else -> finish(context, name)
        }
    }

    fun model(context: Context, name: String, type: Int): PairStep {
        Natives.setSensorptrSiSubtype(Natives.str2sensorptr(name), type)
        return if (type == SIBIONICS_2) PairStep.Transmitter(name) else finish(context, name)
    }

    /** [reset]: el transmisor viene de otro sensor y hay que borrarlo. */
    fun transmitter(context: Context, name: String, code: String, reset: Boolean): PairStep {
        val pointer = Natives.str2sensorptr(name)
        Natives.setSensorptrResetSibionics2(pointer, reset)
        if (Natives.siSensorptrTransmitterScan(pointer, code)) return finish(context, name)
        cancel(name)
        return PairStep.Failed(PairProblem.NotTransmitter)
    }

    fun account(context: Context, name: String, id: Long): PairStep {
        if (id > 0) Natives.saveGS3id(id)
        return finish(context, name)
    }

    /** Pide a Sibionics el número de la cuenta. Fuera del hilo principal. Devuelve null si no se pudo. */
    fun sibionicsAccount(email: String, password: String): Long? =
        if (GS3ID.postgetauth(email, Natives.md5sum(password))) Natives.getGS3id().takeIf { it != 0L } else null

    /** Se dejó a medias: el sensor no se queda a medio conectar. */
    fun cancel(name: String) {
        if (name in before) return
        val pointer = Natives.str2sensorptr(name)
        if (pointer == 0L) return
        Natives.finishfromSensorptr(pointer)
        SensorBluetooth.sensorEnded(name)
    }

    private fun finish(context: Context, name: String): PairStep {
        Applic.refreshBluetoothPermissions(context.applicationContext)
        if (!Natives.getusebluetooth() || SensorBluetooth.blueone == null) Applic.setbluetooth(context.applicationContext, true)
        SensorBluetooth.updateDevices()
        SuperGattCallback.glucosealarms?.setLossAlarm()
        return PairStep.Done(name, familyOf(Natives.getSensorptrLibreVersion(Natives.str2sensorptr(name))))
    }

    /** Solo interesa lo que mida a partir de ahora: lo de antes no se pidió. */
    private fun addMeter(index: Int): PairStep {
        if (Natives.staticnum() || Natives.fingerstickLabel() < 0) return PairStep.Failed(PairProblem.NoRoom)
        Natives.GlucoseMeterSetLastTime(index, System.currentTimeMillis())
        BluetoothGlucoseMeter.restartDevices()
        return PairStep.Meter(Natives.GlucoseMeterDeviceName(index).orEmpty())
    }

    /** El Libre que se acaba de activar: la siguiente vez que se acerque el teléfono hay que conectarlo. */
    private var activated: ByteArray? = null

    /** Lee el sensor que se acercó. Fuera del hilo principal. Null si no es un sensor ni algo parecido. */
    fun tag(context: Context, tag: Tag): PairStep? {
        if (!NivelaBridge.ready) return null
        val techs = tag.techList.orEmpty()
        return when {
            "android.nfc.tech.IsoDep" in techs -> PairStep.Failed(PairProblem.DexcomByCode).takeIf { MainActivity.isDexcomNfc(tag) }
            "android.nfc.tech.NfcV" in techs -> libre(context, tag)
            else -> Sib3Scan.read(context, tag)?.let { PairStep.Account(it, Natives.getGS3id()) }
        }
    }

    @Synchronized
    private fun libre(context: Context, tag: Tag): PairStep {
        val vibrator = ScanNfcV.getvibrator(context)
        ScanNfcV.startvibration(vibrator)
        val step = try {
            if (!Natives.gethaslibrary()) PairStep.Failed(PairProblem.Library) else readLibre(tag)
        } catch (e: Exception) {
            Log.e("Nivela", "libre scan", e)
            PairStep.Failed(PairProblem.ScanAgain)
        }
        vibrator.cancel()
        if (step is PairStep.Failed) ScanNfcV.failure(vibrator) else succeed(vibrator)
        return step
    }

    private fun succeed(vibrator: Vibrator) = vibrator.vibrate(VibrationEffect.createWaveform(longArrayOf(50, 150, 50, 50, 12, 8, 15, 73), -1))

    private fun readLibre(tag: Tag): PairStep {
        val uid = tag.id
        val libre3 = uid.size == 8 && uid[6].toInt() != 7
        val info = AlgNfcV.nfcinfotimes(tag, if (libre3) 1 else 10)
        if (info == null || info.size != 6) return if (libre3) readLibre3(tag) else PairStep.Failed(PairProblem.ScanAgain)
        val name = Natives.getserial(uid, info)
        val data = AlgNfcV.readNfcTag(tag, uid, info)
            ?: return PairStep.Failed(if (Gen2.getversion(info) == 2 && !Natives.switchgen2()) PairProblem.Library else PairProblem.ScanAgain)
        val answer = Natives.nfcdata(uid, info, data)
        val value = answer and 0xFFFF
        val restored = (answer shr 16) and STREAM_RESTORED != 0
        val code = (answer shr 16) and STREAM_RESTORED.inv()
        val kind = code and 0xFF
        val fresh = activated?.contentEquals(uid) == true
        if ((restored || (fresh && (value != 0 || kind == 5 || kind == 7))) && Applic.app.canusebluetooth()) {
            SensorBluetooth.resetDevice(name)
            if (fresh) activated = null
        }
        fun done(name: String, waitMinutes: Int = 0) = PairStep.Done(name, SensorFamily.Libre, waitMinutes)
        return when (kind) {
            // El motor pide que el sensor mande sus lecturas por Bluetooth
            8, 0x85, 0x87 -> {
                ScanNfcV.mayEnablestreaming(tag, uid, info)
                if (kind == 8 && value == 0) PairStep.Failed(PairProblem.ScanAgain) else done(name, if (kind == 0x85) code shr 8 else 0)
            }
            9 -> { SensorBluetooth.resetDevice(name); if (value == 0) PairStep.Failed(PairProblem.ScanAgain) else done(name) }
            5 -> done(name, code shr 8)
            7 -> done(name)
            4 -> { SensorBluetooth.sensorEnded(name); PairStep.Failed(PairProblem.Ended) }
            3 -> when {
                value != 0 -> done(name)
                AlgNfcV.activate(tag, info, uid) -> { activated = uid; PairStep.Activated }
                else -> PairStep.Failed(PairProblem.NotActivated)
            }
            else -> if (value != 0) done(name) else PairStep.Failed(libreProblem(code))
        }
    }

    private fun readLibre3(tag: Tag): PairStep {
        val stream = Libre3.libre3NFC(tag, arrayOf(null))
        if (stream == 2L) return PairStep.Failed(PairProblem.NotLibre)
        if (BuildConfig.libreVersion != 3) return PairStep.Failed(PairProblem.Unsupported)
        when (stream) {
            0L -> return PairStep.Failed(if (Natives.getlibreAccountIDnumber() == 0L) PairProblem.NoAccount else PairProblem.ScanAgain)
            1L -> return PairStep.Failed(PairProblem.WrongAccount)
            5L -> return PairStep.Failed(PairProblem.Replace)
            6L -> return PairStep.Failed(PairProblem.Ended)
            3L, 4L -> return PairStep.Failed(PairProblem.ScanAgain)
        }
        val name = Natives.getSensorName(stream)
        if (name == null) {
            Natives.freedataptr(stream)
            return PairStep.Failed(PairProblem.ScanAgain)
        }
        SensorBluetooth.resetDeviceOrFree(stream, name)
        return PairStep.Done(name, SensorFamily.Libre)
    }

    /** SAS_STREAM_STATE_RESTORED en el motor. */
    private const val STREAM_RESTORED = 0x40
}
