// SPDX-License-Identifier: GPL-3.0-or-later
package dev.dawnt.nivela.ui

import dev.dawnt.nivela.domain.BluetoothRules
import dev.dawnt.nivela.domain.CalibrationRules
import dev.dawnt.nivela.domain.FingerCalibration
import dev.dawnt.nivela.domain.PairStep
import dev.dawnt.nivela.domain.PastSensor
import dev.dawnt.nivela.domain.SensorDetail
import dev.dawnt.nivela.domain.SensorTask

/** Si el teléfono puede leer un sensor al acercarse. */
enum class NfcState { Missing, Off, Ready }

/** Lo que las pantallas piden al motor sobre los sensores de este teléfono. Todo en el hilo principal. */
interface SensorActions {
    fun detail(name: String): SensorDetail? = null
    fun setWarmup(name: String, minutes: Int) = Unit
    fun searchAgain(name: String) = Unit
    fun finish(name: String) = Unit
    fun useAgain(name: String) = Unit
    fun past(): List<PastSensor> = emptyList()
    fun resetTransmitter(name: String) = Unit
    fun unpair(name: String, report: (SensorTask) -> Unit) = Unit
    fun restart(name: String, report: (SensorTask) -> Unit) = Unit
    fun bluetooth(): BluetoothRules = BluetoothRules()
    fun setBluetooth(rules: BluetoothRules) = Unit

    fun calibrationRules(): CalibrationRules = CalibrationRules()
    fun setCalibrationRules(rules: CalibrationRules) = Unit
    fun calibrations(): List<FingerCalibration> = emptyList()
    fun canCalibrate(timeMs: Long): Boolean = false

    /** [value], en la unidad de la pantalla. El resultado tarda un momento en salir en [calibrations]. */
    fun calibrate(value: Double, timeMs: Long): Boolean = false
    fun removeCalibration(timeMs: Long) = Unit

    /** El motor ya calculó: que la cifra y la curva no esperen a la siguiente lectura. */
    fun calibrated() = Unit

    /** Abre la cámara; [found] recibe el código, o null si se canceló. [missing]: hay que usar el otro escáner. */
    fun scan(found: (String?) -> Unit, missing: () -> Unit) = missing()
    fun scanned(code: String): PairStep? = null
    fun pairModel(name: String, type: Int): PairStep? = null
    fun pairTransmitter(name: String, code: String, reset: Boolean): PairStep? = null
    fun pairAccount(name: String, id: Long): PairStep? = null
    fun cancelPairing(name: String) = Unit

    /** El número de la cuenta de Sibionics, o null si no se pudo entrar. */
    suspend fun sibionicsAccount(email: String, password: String): Long? = null
    fun nfc(): NfcState = NfcState.Missing
    fun nfcSettings() = Unit

    /** Lee los sensores que se acerquen hasta que se llame con null. */
    fun listenNfc(found: ((PairStep) -> Unit)?) = Unit
}

object NoSensorActions : SensorActions
