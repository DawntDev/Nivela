// SPDX-License-Identifier: GPL-3.0-or-later
package dev.dawnt.nivela.data

import android.os.SystemClock
import android.util.Log
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import tk.glucodata.AidexXTap
import tk.glucodata.NivelaBridge
import uniffi.nivela_core.AidexClock
import uniffi.nivela_core.AidexState
import uniffi.nivela_core.AidexTrial
import uniffi.nivela_core.ReadingStore
import uniffi.nivela_core.StoredCalibration
import uniffi.nivela_core.StoredReading
import uniffi.nivela_core.StoredSensor
import uniffi.nivela_core.TrialReport
import java.io.File
import java.util.Date
import java.util.TimeZone

/** En qué coinciden los dos motores, la última vez que se contó. */
data class EngineTrialState(
    /** Lecturas copiadas, de todos los sensores. */
    val copied: Int = 0,
    /** De los sensores puestos, cuántas salen iguales de la copia y cuántas no. */
    val copySame: Int = 0,
    val copyDifferent: Int = 0,
    /** Lo que leyó el motor nuevo por su cuenta; null si el sensor aún no se ha conectado. */
    val trial: TrialReport? = null,
    val failed: Boolean = false,
)

/** Lo que se necesita del motor de Juggluco. Los sensores son sus punteros. */
interface EngineSource {
    val ready: Boolean
    fun active(): List<Long>
    fun all(): List<Long>
    fun stored(sensor: Long): StoredSensor
    fun count(sensor: Long): Int
    fun raw(sensor: Long, from: Int): ByteArray
    fun calibrations(sensors: List<Long>): List<SensorCalibration>
    /** Todo su historial, ya calibrado. */
    fun history(sensor: Long): List<StoredReading>
    fun aidexState(sensor: Long): AidexState?
    fun listen(tap: AidexXTap?)
}

object JugglucoEngine : EngineSource {
    override val ready get() = NivelaBridge.ready
    override fun active() = NivelaBridge.activeSensors().filter { it != 0L }
    override fun all() = NivelaBridge.allSensors().toList()
    override fun stored(sensor: Long) = NivelaBridge.stored(sensor)
    override fun count(sensor: Long) = NivelaBridge.readingCount(sensor)
    override fun raw(sensor: Long, from: Int) = NivelaBridge.rawReadings(sensor, from)
    override fun calibrations(sensors: List<Long>) = NivelaBridge.calibrations(sensors.toLongArray())
    override fun history(sensor: Long) = NivelaBridge.history(sensor, 0).run { timesMs.zip(mgdl.asIterable()) { time, value -> StoredReading(time / 1000, value) } }
    override fun aidexState(sensor: Long) = NivelaBridge.aidexState(sensor)
    override fun listen(tap: AidexXTap?) = NivelaBridge.onAidex(tap)
}

/**
 * El motor nuevo (`core/src/trial.rs`) en modo sombra: copia las lecturas a su base de datos y oye la conexión del AiDEX X
 * para comparar. No le escribe al sensor, y nada de la app lee de aquí todavía. Un fallo suyo no llega al motor de siempre.
 */
class EngineTrial(
    private val file: File,
    scope: CoroutineScope,
    on: Flow<Boolean>,
    private val engine: EngineSource = JugglucoEngine,
) {
    private val _state = MutableStateFlow(EngineTrialState())
    val state: StateFlow<EngineTrialState> = _state.asStateFlow()

    /** Todo pasa por aquí, en el orden en que ocurrió; null mientras está apagado. */
    @Volatile private var work: Channel<suspend (Running) -> Unit>? = null

    private class Running(val store: ReadingStore) {
        val trials = mutableMapOf<String, AidexTrial>()
        var fullAt: Long? = null
    }

    init {
        scope.launch {
            var wasOff = false
            on.distinctUntilChanged().collectLatest {
                if (it && engine.ready) withContext(Dispatchers.IO) { run(restart = wasOff) }
                wasOff = !it
            }
        }
    }

    /** Llegó una lectura. */
    fun poke() {
        work?.trySend(::copyNew)
    }

    fun check() {
        work?.trySend(::compare)
    }

    private suspend fun run(restart: Boolean) {
        val running = try {
            Running(ReadingStore.open(file.path))
        } catch (e: Exception) {
            Log.e(TAG, "the readings could not be opened", e)
            _state.value = EngineTrialState(failed = true)
            return
        } catch (e: LinkageError) {
            // Sin la biblioteca nativa (otro procesador) no hay motor nuevo; lo demás sigue igual
            Log.w(TAG, "not available: ${e.javaClass.simpleName}")
            return
        }
        val queue = Channel<suspend (Running) -> Unit>(Channel.UNLIMITED)
        try {
            queue.trySend { copyAll(it, restart) }
            work = queue
            engine.listen(Tap(queue))
            for (job in queue) try {
                job(running)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.e(TAG, "one step failed", e)
                _state.value = _state.value.copy(failed = true)
            }
        } finally {
            engine.listen(null)
            work = null
            running.trials.values.forEach(AidexTrial::close)
            running.store.close()
        }
    }

    private suspend fun copyAll(running: Running, restart: Boolean) {
        val sensors = withContext(Dispatchers.Main.immediate) { engine.all() }
        for (sensor in sensors) running.store.copy(engine.stored(sensor), 0, engine.raw(sensor, 0))
        copyCalibrations(running, sensors)
        // Lo que pasó mientras estaba apagado no lo oyó: se empieza a contar de nuevo
        if (restart) for (sensor in sensors) running.trial(engine.stored(sensor).name).restart()
        running.fullAt = SystemClock.elapsedRealtime()
    }

    private suspend fun copyNew(running: Running) {
        val sensors = withContext(Dispatchers.Main.immediate) { engine.active() }
        val now = SystemClock.elapsedRealtime()
        // El sensor puede rellenar huecos viejos: de vez en cuando se repasa entero
        val full = running.fullAt.let { it == null || now - it >= FULL_EVERY_MS }
        for (sensor in sensors) {
            val from = if (full) 0 else maxOf(0, engine.count(sensor) - RECENT)
            running.store.copy(engine.stored(sensor), from, engine.raw(sensor, from))
        }
        copyCalibrations(running, sensors)
        if (full) running.fullAt = now
    }

    private suspend fun copyCalibrations(running: Running, sensors: List<Long>) {
        for (c in withContext(Dispatchers.Main.immediate) { engine.calibrations(sensors) })
            running.store.setCalibrations(c.sensor, c.past, c.points.map { StoredCalibration(it.timeMs, it.a, it.b) })
    }

    private suspend fun compare(running: Running) {
        copyNew(running)
        var same = 0
        var different = 0
        val sensors = withContext(Dispatchers.Main.immediate) { engine.active() }
        for (sensor in sensors) {
            val found = running.store.check(engine.stored(sensor).name, 0, engine.history(sensor))
            same += found.same.toInt()
            different += (found.different + found.absent).toInt()
        }
        val trial = sensors.firstNotNullOfOrNull { running.trial(engine.stored(it).name).report() }
        _state.value = EngineTrialState(running.store.count().toInt(), same, different, trial)
    }

    private fun Running.trial(sensor: String) = trials.getOrPut(sensor) { AidexTrial(store, sensor) }

    /** Apunta lo que pasó y deja el trabajo para después: el hilo de Bluetooth no espera. */
    private inner class Tap(private val queue: Channel<suspend (Running) -> Unit>) : AidexXTap {
        private fun later(job: suspend (Running) -> Unit) {
            queue.trySend(job)
        }

        override fun connected(sensor: String, sensorptr: Long, bonded: Boolean) {
            // Aquí mismo: un momento después el motor ya habrá cambiado
            val state = engine.aidexState(sensorptr) ?: return
            val stored = engine.stored(sensorptr)
            val from = state.received + 1
            val tail = engine.raw(sensorptr, from)
            val now = seconds()
            later {
                it.store.copy(stored, from, tail)
                it.trial(sensor).connected(state, tail, bonded, now)
            }
        }

        override fun key(sensor: String, value: ByteArray) {
            val now = seconds()
            later { it.trial(sensor).key(value, now) }
        }

        override fun sessionKey(sensor: String, value: ByteArray, answer: ByteArray?) {
            val now = seconds()
            later { it.trial(sensor).sessionKey(value, answer, now) }
        }

        override fun control(sensor: String, value: ByteArray, answer: ByteArray?, bonded: Boolean) {
            val zone = TimeZone.getDefault()
            val now = System.currentTimeMillis()
            val clock = AidexClock(now / 1000, zone.getOffset(now) / 1000, zone.inDaylightTime(Date(now)))
            later { it.trial(sensor).control(value, answer, bonded, clock) }
        }

        override fun current(sensor: String, value: ByteArray, ended: Boolean) {
            val now = seconds()
            later { it.trial(sensor).current(value, ended, now) }
        }

        override fun advert(sensor: String, value: ByteArray) {
            val now = seconds()
            later { it.trial(sensor).advert(value, now) }
        }

        override fun leaving(sensor: String, clear: Boolean) = later { it.trial(sensor).leave(clear) }

        private fun seconds() = System.currentTimeMillis() / 1000
    }

    private companion object {
        const val TAG = "NivelaEngine"
        /** Posiciones que se repasan con cada lectura: un día con un sensor de cada minuto. */
        const val RECENT = 1440
        const val FULL_EVERY_MS = 3_600_000L
    }
}
