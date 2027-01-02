// SPDX-License-Identifier: GPL-3.0-or-later
package dev.dawnt.nivela.ui

import android.net.Uri
import android.util.Log
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.listSaver
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import dev.dawnt.nivela.alarm.AlarmState
import dev.dawnt.nivela.data.BackupState
import dev.dawnt.nivela.data.ClarityState
import dev.dawnt.nivela.data.EngineTrialState
import dev.dawnt.nivela.data.EmbeddedServerStatus
import dev.dawnt.nivela.data.FoodLibrary
import dev.dawnt.nivela.data.GlucoseSnapshot
import dev.dawnt.nivela.data.Lookup
import dev.dawnt.nivela.data.MeshNode
import dev.dawnt.nivela.data.MeshPairCode
import dev.dawnt.nivela.data.OnlineFoods
import dev.dawnt.nivela.data.Origin
import dev.dawnt.nivela.data.PairCode
import dev.dawnt.nivela.data.PairResult
import dev.dawnt.nivela.data.PairedDevice
import dev.dawnt.nivela.data.Problem
import dev.dawnt.nivela.data.ServerConfig
import dev.dawnt.nivela.data.ServerProblem
import dev.dawnt.nivela.data.ServerStatus
import dev.dawnt.nivela.data.Settings
import dev.dawnt.nivela.data.Tone
import dev.dawnt.nivela.data.WifiState
import dev.dawnt.nivela.data.decodeFacts
import dev.dawnt.nivela.data.encodeFacts
import dev.dawnt.nivela.data.lanAddress
import dev.dawnt.nivela.domain.DiaryEvent
import dev.dawnt.nivela.domain.EventKind
import dev.dawnt.nivela.domain.Facts
import dev.dawnt.nivela.domain.Food
import dev.dawnt.nivela.domain.GlucoseReading
import dev.dawnt.nivela.domain.GlucoseUnit
import dev.dawnt.nivela.domain.GlucoseZone
import dev.dawnt.nivela.domain.LabelReading
import dev.dawnt.nivela.domain.LinkEvent
import dev.dawnt.nivela.domain.PersonalForecast
import dev.dawnt.nivela.domain.SensorInfo
import dev.dawnt.nivela.domain.Standard
import dev.dawnt.nivela.domain.TargetRange
import dev.dawnt.nivela.domain.Trend
import dev.dawnt.nivela.domain.isLate
import dev.dawnt.nivela.domain.isStale
import dev.dawnt.nivela.domain.recentDelta
import dev.dawnt.nivela.domain.zoneOf
import java.io.OutputStream
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import tk.glucodata.NivelaBridge.Screen
import dev.dawnt.nivela.data.PeriodData
import dev.dawnt.nivela.data.ReportPeriod
import java.io.File
import org.json.JSONObject

/** Lo que enseña la pantalla, sin el reloj ni la navegación. */
data class NivelaUi(
    /** null mientras se lee por primera vez. */
    val snapshot: GlucoseSnapshot? = null,
    val settings: Settings = Settings(),
    /** Últimos 30 días; null mientras se leen. */
    val history: List<GlucoseReading>? = null,
    val events: List<DiaryEvent> = emptyList(),
    val sensors: List<SensorInfo> = emptyList(),
    /** Registro de conexión, del más antiguo al más reciente. */
    val links: List<LinkEvent> = emptyList(),
    val problems: Set<Problem> = emptySet(),
    val server: ServerStatus = ServerStatus(),
    val nodes: List<MeshNode>? = null,
    val embedded: EmbeddedServerStatus = EmbeddedServerStatus.Unavailable,
    val lanAddress: String? = null,
    val wifi: WifiState = WifiState(),
    val alarmState: AlarmState = AlarmState.Quiet,
    val foods: FoodLibrary = FoodLibrary(),
    val clarity: ClarityState = ClarityState(),
    val backup: BackupState = BackupState(),
    val engine: EngineTrialState = EngineTrialState(),
    /** La proyección aprendida de esta persona; null si no la usa o si aún se calcula. */
    val personalForecast: PersonalForecast? = null,
) {
    /** El último mes y lo que haya llegado después de leerlas. */
    fun allReadings(): List<GlucoseReading> {
        val recent = snapshot?.readings.orEmpty()
        val old = history ?: return recent
        val start = recent.firstOrNull()?.timeMs ?: return old
        return old.takeWhile { it.timeMs < start } + recent
    }
}

/**
 * Si toca enseñar los dos botones de la bienvenida: nada conectado y ninguna lectura. null mientras se leen
 * los datos. Quien ya usaba Nivela antes de que existiera la bienvenida no la ve.
 */
fun NivelaUi.firstTime(): Boolean? = when {
    snapshot == null -> null
    snapshot.engineFailed || settings.welcomed || settings.server != null || settings.embeddedServer || sensors.isNotEmpty() || snapshot.readings.isNotEmpty() -> false
    else -> history?.isEmpty()
}

/** Lo que la pantalla puede pedir. Lo cumple la actividad; en los tests, un registro. */
interface NivelaActions {
    val foods: FoodActions
    fun update(change: (Settings) -> Settings)
    fun setMmol(mmol: Boolean)
    fun setRange(range: TargetRange)
    fun preview(tone: Tone)
    fun testAlarm()
    fun stopAlarm()
    fun dismissAlarm() = Unit
    fun remindAlarm() = Unit
    fun fix(problem: Problem)
    /** Devuelve su id. [timeMs]: cuándo fue; null si es ahora. */
    fun addEvent(kind: EventKind, amount: Double?, name: String?, timeMs: Long? = null): String

    /** Guarda sus cambios, o lo recupera si se borró. */
    fun saveEvent(event: DiaryEvent)
    fun removeEvent(id: String)
    fun open(screen: Screen)

    /** Detalles, calibración y emparejamiento de los sensores de este teléfono. */
    val sensors: SensorActions get() = NoSensorActions

    /** Conecta un sensor detectado por Bluetooth (AiDEX X / LinX / Lumi / Smart); devuelve el id o null si falló. */
    fun pairBleSensor(deviceName: String, address: String? = null): String? = null

    /** Con varios sensores puestos, cuál da la cifra y las alarmas. */
    fun useSensor(name: String) = update { it.copy(mainSensor = name) }

    /** Comprueba el servidor y, si responde, lo guarda. Devuelve el problema, o null si quedó conectado. */
    suspend fun connect(config: ServerConfig): ServerProblem?

    /** Canjea el código de un QR. Sigue aunque se cierre la hoja: el código solo sirve una vez. */
    suspend fun pair(code: PairCode): PairResult

    fun shareText(text: String)

    /** Lecturas y registros de unas fechas: primero lo de este teléfono, y del servidor solo lo que falte. */
    suspend fun period(fromMs: Long, toMs: Long): PeriodData

    /** [write] corre fuera del hilo de la pantalla: un mes son decenas de miles de filas. */
    fun shareFile(name: String, type: String, write: (OutputStream) -> Unit)

    /** Genera un código de un solo uso para vincular un Nodo Mesh con el token de este teléfono. */
    suspend fun createMeshCode(label: String, room: String): Result<MeshPairCode> = Result.failure(UnsupportedOperationException())

    /** Dispositivos vinculados del servidor actual. Falla con Unauthorized si este teléfono no es administrador. */
    suspend fun listMeshDevices(): Result<List<PairedDevice>> = Result.success(emptyList())

    /** Revoca el token de un dispositivo vinculado. */
    suspend fun revokeMeshDevice(deviceId: String): ServerProblem? = null

    /** Quita un nodo Mesh del servidor. */
    suspend fun deleteMeshNode(nodeId: String): ServerProblem? = null

    /** Pide a un nodo Mesh que se actualice. */
    suspend fun updateMeshNode(nodeId: String): ServerProblem? = null

    /** Abre la página de Dexcom para entrar con la cuenta de la persona. */
    fun clarityLogin() = Unit
    fun clarityLogout() = Unit

    /** Guarda en este teléfono el archivo de claves elegido. */
    fun clarityKeys(file: Uri) = Unit

    /** Vuelve a contar en qué coinciden los dos motores. */
    fun checkEngine() = Unit

    /** Carpeta elegida para los respaldos; null para dejar de usarla. */
    fun backupFolder(tree: Uri?) = Unit
    fun backupServer(on: Boolean) = Unit
    fun backupNow() = Unit

    /** Comprueba un respaldo. No cambia nada hasta [restoreBackup]. */
    fun openBackup(file: Uri) = Unit
    fun cancelRestore() = Unit

    /** Sustituye lo que hay en este teléfono por el respaldo comprobado y reinicia la app. */
    fun restoreBackup() = Unit

    /** Pide permiso de ubicación para que Android permita leer el SSID del Wi-Fi actual. */
    fun requestWifiLocationPermission() = Unit
}

/** Lo que se puede hacer con los alimentos. Lo cumple la biblioteca; en los tests, una de mentira. */
interface FoodActions {
    /** Crea el alimento o guarda sus cambios. */
    fun save(food: Food)
    fun remove(food: Food)

    /** Deshace [remove]. */
    fun restore(food: Food)

    /** Baja el catálogo del país elegido; el avance llega en [FoodLibrary.download]. */
    fun download()
    suspend fun search(query: String): OnlineFoods
    suspend fun lookup(barcode: String): Lookup

    /** Lee la tabla nutrimental de una foto y la borra; null si no se reconoce ninguna. */
    suspend fun readLabel(photo: File): LabelReading?
}

enum class Tab { Today, History, Sensor, Home }

enum class Sheet { Settings, Alarms, Log, Event, Pair, Sensor, Calibrate, Server, Link, Mesh, Share, Foods, Food, FoodEdit, Clarity, Backup, Engine }

/** Lo que se está escribiendo en el editor: un alimento guardado si hay [id], o uno nuevo con lo que ya se sepa. */
data class FoodDraft(
    val id: String? = null, val name: String = "", val brand: String = "", val barcode: String = "", val facts: Facts = Facts(),
    val liquid: Boolean = false, val favorite: Boolean = false,
) {
    fun encode(): String = encodeFacts(facts).putOpt("id", id).put("name", name).put("brand", brand).put("barcode", barcode).put("ml", liquid).put("favorite", favorite).toString()

    companion object {
        fun decode(text: String): FoodDraft = JSONObject(text).run {
            FoodDraft(if (has("id")) getString("id") else null, getString("name"), getString("brand"), getString("barcode"), decodeFacts(this), getBoolean("ml"), getBoolean("favorite"))
        }

        fun of(food: Food) = FoodDraft(food.id, food.name, food.brand.orEmpty(), food.barcode.orEmpty(), food.facts, food.liquid, food.favorite)
    }
}

class Toast(val text: String, val undo: (() -> Unit)? = null)

/** Dónde está la persona. Sobrevive a los giros y a que Android cierre la app. */
@Stable
class Nav(tab: Tab = Tab.Today, hours: Int = 6, bedside: Boolean = false, sheets: List<Sheet> = emptyList(), logKind: EventKind? = null, food: String? = null, draft: FoodDraft? = null, event: String? = null, moment: Moment = Moment(), sensor: String? = null) {
    var tab by mutableStateOf(tab)
    var hours by mutableIntStateOf(hours)
    var bedside by mutableStateOf(bedside)
    var toast by mutableStateOf<Toast?>(null)

    /** La de encima es la última: conectar un servidor desde Ajustes vuelve a Ajustes. */
    var sheets by mutableStateOf(sheets)
        private set
    val sheet: Sheet? get() = sheets.lastOrNull()

    fun show(sheet: Sheet) {
        toast = null
        sheets = sheets - sheet + sheet
    }

    /** Lo que se va a registrar, si se eligió antes de abrir la hoja. */
    var logKind by mutableStateOf(logKind)
        private set

    /** Cuándo fue. Se elige una vez, aunque de la hoja de registrar se pase a la de un alimento. */
    var moment by mutableStateOf(moment)

    fun log(kind: EventKind? = null) {
        logKind = kind
        moment = Moment()
        show(Sheet.Log)
    }

    /** El id del registro abierto. */
    var event by mutableStateOf(event)
        private set

    fun openEvent(id: String) {
        event = id
        show(Sheet.Event)
    }

    /** El nombre del sensor abierto. */
    var sensor by mutableStateOf(sensor)
        private set

    fun openSensor(name: String) {
        sensor = name
        show(Sheet.Sensor)
    }

    /** Lo que hay que deshacer si se cierra la hoja de encima sin terminar. */
    var leaving: (() -> Unit)? = null

    /** El id del alimento abierto. */
    var food by mutableStateOf(food)
        private set

    fun openFood(id: String) {
        food = id
        if (Sheet.Log !in sheets) moment = Moment()
        show(Sheet.Food)
    }

    /** Las fechas que se van a compartir. No se guardan: al volver, se elige otra vez desde Historial. */
    var report by mutableStateOf<ReportPeriod?>(null)
        private set

    fun share(report: ReportPeriod) {
        this.report = report
        show(Sheet.Share)
    }

    var draft by mutableStateOf(draft)
        private set

    fun editFood(draft: FoodDraft) {
        this.draft = draft
        show(Sheet.FoodEdit)
    }

    fun close() {
        leave()
        sheets = sheets.dropLast(1)
    }

    private fun leave() {
        val undo = leaving
        leaving = null
        undo?.invoke()
    }

    fun closeAll() {
        leave()
        sheets = emptyList()
    }

    /** La curva en vivo, sin nada encima. */
    fun live() {
        closeAll()
        toast = null
        bedside = false
        tab = Tab.Today
    }

    companion object {
        val Saver = listSaver<Nav, Any>(
            save = { listOf(it.tab.name, it.hours, it.bedside, (it.sheets - Sheet.Share).map(Sheet::name), it.logKind?.name.orEmpty(), it.food.orEmpty(), it.draft?.encode().orEmpty(), it.event.orEmpty(), it.moment.agoMinutes, it.moment.atMs ?: 0L, it.sensor.orEmpty()) },
            restore = {
                @Suppress("UNCHECKED_CAST")
                Nav(
                    Tab.valueOf(it[0] as String), it[1] as Int, it[2] as Boolean, (it[3] as List<String>).map(Sheet::valueOf), EventKind.entries.firstOrNull { kind -> kind.name == it[4] },
                    (it[5] as String).ifEmpty { null }, (it[6] as String).ifEmpty { null }?.let(FoodDraft::decode),
                    (it[7] as String).ifEmpty { null }, Moment(it[8] as Int, (it[9] as Long).takeIf { ms -> ms > 0 }), (it[10] as String).ifEmpty { null },
                )
            },
        )
    }
}

@Composable
fun rememberNav(initialHours: Int = 6, bedside: Boolean = false): Nav =
    rememberSaveable(saver = Nav.Saver) { Nav(hours = initialHours, bedside = bedside) }

/** La lectura y su periodo, ya calculados para la cabecera y el modo mesita. */
class DashboardState(
    val loading: Boolean,
    val engineFailed: Boolean,
    val readings: List<GlucoseReading>,
    val unit: GlucoseUnit,
    val range: TargetRange,
    val sensor: String?,
    /** El sensor de este teléfono que da la cifra; null si no hay o si llega del servidor. */
    val main: String?,
    /** Las lecturas no son del sensor conectado a este teléfono: vienen del servidor de casa o de un nodo. */
    val fromHome: Boolean,
    val fromNode: Boolean,
    val trend: Trend,
    val delta: Double?,
    val nowMs: Long,
    val fromMs: Long,
    val toMs: Long,
    val hours: Int,
) {
    val latest: GlucoseReading? = readings.lastOrNull()
    val stale: Boolean = isStale(latest, nowMs)
    val late: Boolean = isLate(readings, nowMs)
    val hero: HeroState = when {
        // Mientras carga no se enseña la cabecera gris de "sin señal"
        loading || latest == null -> HeroState.Ok
        stale -> HeroState.Stale
        else -> when (zoneOf(latest.mgdl, range)) {
            GlucoseZone.VeryLow -> HeroState.VeryLow
            GlucoseZone.Low -> HeroState.Low
            GlucoseZone.InRange -> HeroState.Ok
            GlucoseZone.High -> HeroState.High
            GlucoseZone.VeryHigh -> HeroState.VeryHigh
        }
    }
}

fun dashboardState(snapshot: GlucoseSnapshot?, nowMs: Long, hours: Int, range: TargetRange = TargetRange.Standard): DashboardState {
    val data = snapshot ?: GlucoseSnapshot()
    val to = maxOf(nowMs, data.readings.lastOrNull()?.timeMs ?: 0)
    return DashboardState(
        loading = snapshot == null,
        engineFailed = data.engineFailed,
        readings = data.readings,
        unit = data.unit,
        range = range,
        sensor = data.sensor,
        main = data.main,
        fromHome = data.origin != Origin.Phone,
        fromNode = data.origin == Origin.Mesh,
        trend = data.trend,
        delta = recentDelta(data.readings),
        nowMs = nowMs,
        fromMs = to - hours * 3_600_000L,
        toMs = to,
        hours = hours,
    )
}
