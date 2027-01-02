// SPDX-License-Identifier: GPL-3.0-or-later
package dev.dawnt.nivela.domain

/** Un paso de la conexión: la última vez que salió bien, la última que falló y lo que dijo el sensor. */
data class LinkStep(val okMs: Long = 0, val failedMs: Long = 0, val note: String = "") {
    val failing: Boolean get() = failedMs > okMs
    val happened: Boolean get() = okMs > 0 || failedMs > 0
}

/** Todo lo que se sabe de un sensor puesto, para entender por qué no llega la glucosa. */
data class SensorDetail(
    val name: String,
    val family: SensorFamily,
    /** La dirección Bluetooth; null si aún no lo encuentra. */
    val address: String? = null,
    val rssi: Int? = null,
    /** El teléfono no tiene una conexión preparada: el Bluetooth del motor está apagado o el sensor terminó. */
    val unattended: Boolean = false,
    val link: LinkStep = LinkStep(),
    val key: LinkStep = LinkStep(),
    val glucose: LinkStep = LinkStep(),
    /** Minutos del principio que no se usan, y los que el sensor descarta siempre. */
    val warmup: Int = 0,
    val warmupFloor: Int = 0,
    /** Inicio, fin y cuentas, con las palabras del motor. */
    val facts: String = "",
    /** Sibionics 2: el transmisor pasa de un sensor a otro y hay que borrarlo. [resetting]: lo hará al conectar. */
    val canReset: Boolean = false,
    val resetting: Boolean = false,
    /** AiDEX X: recuerda a qué teléfono pertenece y se le puede pedir que lo olvide o que empiece de cero. */
    val canUnpair: Boolean = false,
    /** Libre 2 en teléfonos de 32 bits: puede mandar también sus valores de cada 15 minutos. */
    val hasHistory: Boolean = false,
    /** Dexcom, CareSens Air y Libre 3: puede usar el despertador para no perder la hora de conectarse. */
    val usesClock: Boolean = false,
)

/** Cómo usa el motor el Bluetooth. Vale para todos los sensores. */
data class BluetoothRules(
    val on: Boolean = true,
    /** Más intentos de conexión a cambio de batería. */
    val turbo: Boolean = false,
    /** Que conecte Android y no la app. */
    val system: Boolean = false,
    val clock: Boolean = false,
    val history: Boolean = false,
)

/** Un sensor que ya no se lee. */
data class PastSensor(val name: String, val family: SensorFamily, val startMs: Long, val lastReadingMs: Long)

/** Cómo va un encargo al sensor que tarda. Con [done], [ok] dice si se logró. */
data class SensorTask(val message: String = "", val done: Boolean = false, val ok: Boolean = false)

/** El ajuste de un sensor: glucosa = [slope] × sensor + [offset], en la unidad de la pantalla. */
data class SensorAdjustment(val sensor: String, val slope: Double, val offset: Double)

/** Una medición del dedo y lo que cambió en cada sensor. [value], en la unidad de la pantalla; null si ya no se guarda. */
data class FingerCalibration(val timeMs: Long, val value: Double?, val adjustments: List<SensorAdjustment>)

data class CalibrationRules(
    val on: Boolean = false,
    /** La última calibración corrige también las lecturas anteriores. */
    val past: Boolean = false,
    /** Ajusta la pendiente además de sumar o restar. */
    val slope: Boolean = false,
)
