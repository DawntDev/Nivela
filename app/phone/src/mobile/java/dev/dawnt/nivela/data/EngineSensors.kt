// SPDX-License-Identifier: GPL-3.0-or-later
package dev.dawnt.nivela.data

import android.app.Activity
import android.content.ActivityNotFoundException
import android.content.Intent
import android.nfc.NfcAdapter
import android.os.Bundle
import android.provider.Settings
import android.util.Log
import dev.dawnt.nivela.domain.BluetoothRules
import dev.dawnt.nivela.domain.CalibrationRules
import dev.dawnt.nivela.domain.PairStep
import dev.dawnt.nivela.domain.SensorTask
import dev.dawnt.nivela.ui.NfcState
import dev.dawnt.nivela.ui.SensorActions
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import tk.glucodata.NivelaPairing
import tk.glucodata.NivelaQr
import tk.glucodata.NivelaSensors

/** Los sensores del motor. [changed] se llama cuando pudo cambiar cuáles hay o lo que marcan. */
class EngineSensors(private val activity: Activity, private val changed: () -> Unit) : SensorActions {
    override fun detail(name: String) = NivelaSensors.detail(name)
    override fun setWarmup(name: String, minutes: Int) = NivelaSensors.setWarmup(name, minutes).also { changed() }
    override fun searchAgain(name: String) = NivelaSensors.searchAgain(name)
    override fun finish(name: String) = NivelaSensors.finish(name).also { changed() }
    override fun useAgain(name: String) = NivelaSensors.useAgain(name).also { changed() }
    override fun past() = NivelaSensors.past()
    override fun resetTransmitter(name: String) = NivelaSensors.resetTransmitter(name)
    override fun unpair(name: String, report: (SensorTask) -> Unit) = NivelaSensors.unpair(name) { report(it); if (it.done) changed() }
    override fun restart(name: String, report: (SensorTask) -> Unit) = NivelaSensors.restart(name, report)
    override fun bluetooth() = NivelaSensors.bluetooth()
    override fun setBluetooth(rules: BluetoothRules) = NivelaSensors.setBluetooth(activity.applicationContext, rules).also { changed() }

    override fun calibrationRules() = NivelaSensors.calibrationRules()
    override fun setCalibrationRules(rules: CalibrationRules) = NivelaSensors.setCalibrationRules(rules).also { changed() }
    override fun calibrations() = NivelaSensors.calibrations()
    override fun canCalibrate(timeMs: Long) = NivelaSensors.canCalibrate(timeMs)
    override fun calibrate(value: Double, timeMs: Long) = NivelaSensors.calibrate(value, timeMs)
    override fun removeCalibration(timeMs: Long) = NivelaSensors.removeCalibration(timeMs)
    override fun calibrated() = changed()

    override fun scan(found: (String?) -> Unit, missing: () -> Unit) = NivelaQr.google(activity, found, missing)
    override fun scanned(code: String): PairStep = NivelaPairing.scanned(activity, code).also { changed() }
    override fun pairModel(name: String, type: Int): PairStep = NivelaPairing.model(activity, name, type).also { changed() }
    override fun pairTransmitter(name: String, code: String, reset: Boolean): PairStep = NivelaPairing.transmitter(activity, name, code, reset).also { changed() }
    override fun pairAccount(name: String, id: Long): PairStep = NivelaPairing.account(activity, name, id).also { changed() }
    override fun cancelPairing(name: String) = NivelaPairing.cancel(name).also { changed() }
    override suspend fun sibionicsAccount(email: String, password: String): Long? = withContext(Dispatchers.IO) { NivelaPairing.sibionicsAccount(email, password) }

    override fun nfc(): NfcState {
        val adapter = NfcAdapter.getDefaultAdapter(activity) ?: return NfcState.Missing
        return if (adapter.isEnabled) NfcState.Ready else NfcState.Off
    }

    override fun nfcSettings() {
        try {
            activity.startActivity(Intent(Settings.ACTION_NFC_SETTINGS))
        } catch (e: ActivityNotFoundException) {
            Log.w("Nivela", "no NFC settings", e)
        }
    }

    override fun listenNfc(found: ((PairStep) -> Unit)?) {
        val adapter = NfcAdapter.getDefaultAdapter(activity) ?: return
        // Android solo deja hacerlo con la pantalla delante
        runCatching {
            if (found == null) adapter.disableReaderMode(activity)
            else adapter.enableReaderMode(activity, { tag ->
                NivelaPairing.tag(activity, tag)?.let { step -> activity.runOnUiThread { changed(); found(step) } }
            }, READER_FLAGS, Bundle().apply { putInt(NfcAdapter.EXTRA_READER_PRESENCE_CHECK_DELAY, 250) })
        }.onFailure { Log.w("Nivela", "nfc reader", it) }
    }

    private companion object {
        /** Los mismos que la pantalla clásica: con menos, algunos teléfonos no activan el sensor. */
        const val READER_FLAGS = NfcAdapter.FLAG_READER_NFC_V or NfcAdapter.FLAG_READER_NFC_A or NfcAdapter.FLAG_READER_NFC_B or
            NfcAdapter.FLAG_READER_NFC_F or NfcAdapter.FLAG_READER_NFC_BARCODE or NfcAdapter.FLAG_READER_SKIP_NDEF_CHECK
    }
}
