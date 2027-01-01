// SPDX-License-Identifier: GPL-3.0-or-later
package dev.dawnt.nivela.data

import android.os.Build
import android.os.SystemClock
import android.util.Log
import dev.dawnt.nivela.domain.DiaryEvent
import dev.dawnt.nivela.domain.EventKind
import dev.dawnt.nivela.domain.isSlowInsulin
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import uniffi.nivela_core.Clarity
import uniffi.nivela_core.ClarityDevice
import uniffi.nivela_core.ClarityDiary
import uniffi.nivela_core.ClarityEvent
import uniffi.nivela_core.ClarityEventKind
import uniffi.nivela_core.ClarityException
import uniffi.nivela_core.ClarityPlatform
import uniffi.nivela_core.ClaritySensor
import java.io.File
import java.util.Locale

/** Por qué no se pudo subir a Clarity. */
enum class ClarityProblem { MissingKeys, BadKeys, SignedOut, Login, Offline, Rejected, Changed, Storage }

data class ClarityState(
    /** Falso si este teléfono no puede cargar nivela-core. */
    val available: Boolean = false,
    val hasKeys: Boolean = false,
    /** Las claves vienen dentro de la app: no hay archivo que pedir. */
    val bundledKeys: Boolean = false,
    val signedIn: Boolean = false,
    /** Lecturas que Clarity ya confirmó, y la hora de la última. */
    val sent: Int = 0,
    val lastReadingMs: Long? = null,
    val pending: Int = 0,
    val lastUploadMs: Long? = null,
    val uploading: Boolean = false,
    val problem: ClarityProblem? = null,
    /** Lo que dijo Dexcom, en inglés y sin datos personales. */
    val detail: String? = null,
)

/** Cuánto historial se manda la primera vez. */
const val CLARITY_BACKFILL_MS = 14 * 86_400_000L

private const val EVERY_MS = 5 * 60_000L
private const val FULL_EVERY_MS = 6 * 3_600_000L
private const val RECENT_MS = 24 * 3_600_000L

/** Espera tras [failures] fallos seguidos: 30 s, 1 min, 2 min… hasta media hora. */
internal fun clarityRetryMs(failures: Int): Long = minOf(30_000L shl (failures - 1).coerceIn(0, 6), 30 * 60_000L)

/**
 * Sube a la cuenta de Dexcom Clarity de la persona las lecturas de los sensores de este teléfono. Cuándo se sube lo
 * decide esta clase; qué falta y cómo se manda, `core/src/clarity.rs`.
 *
 * @param bundledKeys el `clarity.mat` con el que se compiló la app, o null si se compiló sin él
 * @param sensors los sensores puestos y sus lecturas desde esa hora, en milisegundos
 * @param label el nombre de cada tipo de registro, en el idioma del teléfono
 */
class ClarityUploader(
    private val folder: File,
    private val scope: CoroutineScope,
    private val settings: SettingsStore,
    private val events: EventStore,
    private val platform: ClarityPlatform = ClarityConnection(),
    private val bundledKeys: () -> ByteArray? = { null },
    private val label: (EventKind) -> String,
    private val sensors: suspend (fromMs: Long) -> List<ClaritySensor>,
) {
    private val _state = MutableStateFlow(ClarityState())
    val state: StateFlow<ClarityState> = _state.asStateFlow()
    private val arrivals = Channel<Unit>(Channel.CONFLATED)
    private val changed = MutableStateFlow(0)
    @Volatile private var bundled = false
    private val core = scope.async(Dispatchers.IO) {
        try {
            Clarity(folder.path, platform)
        } catch (e: Throwable) {
            // Sin la biblioteca nativa (otro procesador, pruebas) no hay Clarity; lo demás sigue igual
            Log.w("Nivela", "Clarity is not available: ${e.javaClass.simpleName}")
            null
        }
    }

    private data class Options(val on: Boolean, val diary: Boolean, val sinceMs: Long, val change: Int)

    init {
        scope.launch {
            val core = core.await() ?: return@launch
            // En cada arranque: una versión nueva de la app puede traer claves nuevas
            bundled = attempt { bundledKeys()?.let(core::importKeys) ?: throw ClarityException.MissingKeys() } == null
            show(core)
            val options: Flow<Options> = combine(settings.settings, changed) { s, n -> Options(s.clarity, s.clarityDiary, s.claritySinceMs, n) }
            options.distinctUntilChanged().collectLatest { if (it.on) run(core, it) else show(core) }
        }
    }

    /** Llegó una lectura: si ya tocaba subir, no hay que esperar a que el teléfono despierte otra vez. */
    fun poke() {
        arrivals.trySend(Unit)
    }

    suspend fun importKeys(file: ByteArray) = change { it.importKeys(file) }

    suspend fun signOut() = change { it.signOut() }

    /** La página de Dexcom donde la persona escribe su contraseña, o null si no se pudo empezar. */
    suspend fun beginLogin(): String? {
        val country = Locale.getDefault().country.takeIf { it.length == 2 && it.all(Char::isLetter) }?.uppercase(Locale.ROOT) ?: "US"
        val device = ClarityDevice(Build.MANUFACTURER, Build.MODEL, Build.VERSION.RELEASE)
        var url: String? = null
        change { url = it.beginLogin(country, Locale.getDefault().toLanguageTag(), device) }
        return url
    }

    /** En el ámbito del proceso: el código de Dexcom solo sirve una vez aunque se cierre la pantalla. */
    suspend fun finishLogin(callback: String): Boolean = scope.async { change { it.finishLogin(callback) } }.await()

    private suspend fun change(action: (Clarity) -> Unit): Boolean {
        val core = core.await() ?: return false
        val problem = attempt { action(core) }
        show(core, problem)
        // Despierta al que se paró por falta de claves o de cuenta
        if (problem == null) changed.update { it + 1 }
        return problem == null
    }

    private suspend fun attempt(action: suspend () -> Unit): ClarityException? = withContext(Dispatchers.IO) {
        try {
            action()
            null
        } catch (e: ClarityException) {
            Log.w("Nivela", "Clarity: ${e.javaClass.simpleName} ${e.detail().orEmpty()}")
            e
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.e("Nivela", "Clarity failed", e)
            ClarityException.Storage(e.javaClass.simpleName)
        }
    }

    private fun show(core: Clarity, problem: ClarityException? = null, uploading: Boolean = false) {
        val s = core.status()
        _state.value = ClarityState(
            available = true, hasKeys = s.hasKeys, bundledKeys = bundled, signedIn = s.signedIn,
            sent = s.sent.toInt(), lastReadingMs = s.lastReading?.times(1000),
            pending = s.pending.toInt(), lastUploadMs = s.lastUpload?.times(1000),
            uploading = uploading, problem = problem?.kind(), detail = problem?.detail(),
        )
    }

    private suspend fun run(core: Clarity, options: Options) {
        var failures = 0
        var fullAt: Long? = null
        while (true) {
            val startedAt = SystemClock.elapsedRealtime()
            // El historial entero se repasa al empezar y de vez en cuando, por lo que el sensor recupere tarde
            val full = fullAt.let { it == null || startedAt - it >= FULL_EVERY_MS }
            val fromMs = if (full) options.sinceMs else maxOf(options.sinceMs, System.currentTimeMillis() - RECENT_MS)
            val problem = attempt {
                val found = sensors(fromMs - 10 * 60_000)
                // Primero se espera a que se lea: un diario todavía vacío parecería borrado
                val complete = events.complete()
                val diary = if (options.diary) ClarityDiary(events.events.value.mapNotNull { it.toClarity(label) }, complete) else null
                do {
                    currentCoroutineContext().ensureActive()
                    val sent = core.sync(found, diary, options.sinceMs / 1000)
                    show(core, uploading = sent.more)
                } while (sent.more)
            }
            show(core, problem)
            if (problem is ClarityException.MissingKeys || problem is ClarityException.SignedOut) return
            if (problem == null) {
                failures = 0
                if (full) fullAt = startedAt
            } else {
                failures++
            }
            val until = startedAt + if (problem == null) EVERY_MS else clarityRetryMs(failures)
            while (true) {
                val left = until - SystemClock.elapsedRealtime()
                if (left <= 0) break
                withTimeoutOrNull(left) { arrivals.receive() }
            }
        }
    }
}

private fun ClarityException.kind(): ClarityProblem = when (this) {
    is ClarityException.MissingKeys -> ClarityProblem.MissingKeys
    is ClarityException.InvalidKeys -> ClarityProblem.BadKeys
    is ClarityException.SignedOut -> ClarityProblem.SignedOut
    is ClarityException.Login -> ClarityProblem.Login
    is ClarityException.Offline -> ClarityProblem.Offline
    is ClarityException.Rejected -> ClarityProblem.Rejected
    is ClarityException.Protocol -> ClarityProblem.Changed
    is ClarityException.Storage -> ClarityProblem.Storage
}

private fun ClarityException.detail(): String? = when (this) {
    is ClarityException.Login -> detail
    is ClarityException.Rejected -> "$status $detail".trim()
    is ClarityException.Protocol -> detail
    is ClarityException.Storage -> detail
    else -> null
}

/** Clarity no tiene ejercicio: va como nota. null si no hay nada que contar. */
internal fun DiaryEvent.toClarity(label: (EventKind) -> String): ClarityEvent? {
    val name = name?.trim().orEmpty()
    val (kind, text) = when (kind) {
        EventKind.Insulin -> (if (isSlowInsulin(name)) ClarityEventKind.LONG_INSULIN else ClarityEventKind.RAPID_INSULIN) to name.ifEmpty { label(kind) }
        EventKind.Carbs -> ClarityEventKind.CARBS to name
        EventKind.Fingerstick -> ClarityEventKind.FINGERSTICK to label(kind)
        EventKind.Exercise -> ClarityEventKind.NOTE to listOfNotNull(name.ifEmpty { label(kind) }, amount?.let { "${it.toInt()} min" }).joinToString(" ")
        EventKind.Note -> ClarityEventKind.NOTE to name
    }
    if (amount == null && kind != ClarityEventKind.NOTE || text.isEmpty() && kind == ClarityEventKind.NOTE) return null
    return ClarityEvent(id, timeMs / 1000, kind, amount, text)
}
