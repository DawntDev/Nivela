// SPDX-License-Identifier: GPL-3.0-or-later
package dev.dawnt.nivela.domain

enum class PairProblem {
    /** El código no es de ningún sensor ni medidor conocido. */
    UnknownCode,

    /** Se esperaba el código del transmisor y se escaneó otro. */
    NotTransmitter,
    NoRoom,
    NotAdded,

    // Al acercar el teléfono
    ScanAgain,
    Ended,
    Replace,
    TryLater,
    NotActivated,
    NoAccount,
    WrongAccount,
    NotLibre,
    Unsupported,

    /** Ese sensor necesita la biblioteca de la app de Abbott, que se instala en la pantalla clásica. */
    Library,

    /** Los Dexcom llevan NFC, pero se emparejan con el código de su aplicador. */
    DexcomByCode,
}

/** En qué va un emparejamiento: lo que falta por contestar o cómo terminó. */
sealed interface PairStep {
    /** Hay cuatro modelos de Sibionics y el código no dice cuál es. [chosen]: el que el motor supone. */
    data class Model(val name: String, val chosen: Int) : PairStep

    /** Sibionics 2 va en dos partes: falta el código del transmisor. */
    data class Transmitter(val name: String) : PairStep

    /** Sibionics GS3 solo se conecta con la cuenta con la que se usó antes; 0 si no se sabe. */
    data class Account(val name: String, val id: Long) : PairStep

    /** [waitMinutes]: lo que falta para la primera lectura, si el sensor lo dijo. */
    data class Done(val name: String, val family: SensorFamily, val waitMinutes: Int = 0) : PairStep

    /** El sensor se acaba de activar y hay que acercar el teléfono otra vez para leerlo. */
    data object Activated : PairStep

    /** Un medidor de glucosa por Bluetooth: sus mediciones calibran los sensores. */
    data class Meter(val name: String) : PairStep
    data class Failed(val problem: PairProblem) : PairStep

    /** El sensor ya está guardado pero no terminado: si se deja a medias, se quita. */
    val pending: String? get() = when (this) {
        is Model -> name
        is Transmitter -> name
        is Account -> name
        else -> null
    }

    /** Para que sobreviva a la cámara, que puede cerrar la app. */
    fun encode(): List<String> = when (this) {
        is Model -> listOf("model", name, "$chosen")
        is Transmitter -> listOf("transmitter", name)
        is Account -> listOf("account", name, "$id")
        is Done -> listOf("done", name, family.name, "$waitMinutes")
        Activated -> listOf("activated")
        is Meter -> listOf("meter", name)
        is Failed -> listOf("failed", problem.name)
    }

    companion object {
        fun decode(text: List<String>): PairStep? = when (text.firstOrNull()) {
            "model" -> Model(text[1], text[2].toInt())
            "transmitter" -> Transmitter(text[1])
            "account" -> Account(text[1], text[2].toLong())
            "done" -> Done(text[1], SensorFamily.valueOf(text[2]), text[3].toInt())
            "activated" -> Activated
            "meter" -> Meter(text[1])
            "failed" -> Failed(PairProblem.valueOf(text[1]))
            else -> null
        }
    }
}

/** Lo que dice el motor al leer un Libre: un código en el byte bajo y, en los demás, los minutos de espera. */
fun libreProblem(code: Int): PairProblem = when (code and 0xFF) {
    4 -> PairProblem.Ended
    6 -> PairProblem.TryLater
    13, 14 -> PairProblem.Replace
    1, 10, 11 -> PairProblem.Library
    0xF8 -> PairProblem.NoAccount
    0xFB -> PairProblem.WrongAccount
    0xFD -> PairProblem.NotLibre
    0xFE -> PairProblem.Unsupported
    else -> PairProblem.ScanAgain
}
