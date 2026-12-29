// SPDX-License-Identifier: GPL-3.0-or-later
package dev.dawnt.nivela.ui

import android.util.Log
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.listSaver
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import dev.dawnt.nivela.data.EmbeddedServerStatus
import dev.dawnt.nivela.data.GlucoseSnapshot
import dev.dawnt.nivela.data.MeshNode
import dev.dawnt.nivela.data.Origin
import dev.dawnt.nivela.data.Problem
import dev.dawnt.nivela.data.PairCode
import dev.dawnt.nivela.data.PairResult
import dev.dawnt.nivela.data.ServerConfig
import dev.dawnt.nivela.data.ServerProblem
import dev.dawnt.nivela.data.ServerStatus
import dev.dawnt.nivela.data.Settings
import dev.dawnt.nivela.data.Tone
import dev.dawnt.nivela.data.lanAddress
import dev.dawnt.nivela.domain.DiaryEvent
import dev.dawnt.nivela.domain.EventKind
import dev.dawnt.nivela.domain.GlucoseReading
import dev.dawnt.nivela.domain.GlucoseUnit
import dev.dawnt.nivela.domain.GlucoseZone
import dev.dawnt.nivela.domain.LinkEvent
import dev.dawnt.nivela.domain.SensorInfo
import dev.dawnt.nivela.domain.Standard
import dev.dawnt.nivela.domain.TargetRange
import dev.dawnt.nivela.domain.Trend
import dev.dawnt.nivela.domain.isStale
import dev.dawnt.nivela.domain.recentDelta
import dev.dawnt.nivela.domain.trendOf
import dev.dawnt.nivela.domain.zoneOf
import java.io.OutputStream
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import tk.glucodata.NivelaBridge.Screen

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
    val alarmRinging: Boolean = false,
) {
    /** El último mes y lo que haya llegado después de leerlas. */
    fun allReadings(): List<GlucoseReading> {
        val recent = snapshot?.readings.orEmpty()
        val old = history ?: return recent
        val start = recent.firstOrNull()?.timeMs ?: return old
        return old.takeWhile { it.timeMs < start } + recent
    }
}

/** Lo que la pantalla puede pedir. Lo cumple la actividad; en los tests, un registro. */
interface NivelaActions {
    fun update(change: (Settings) -> Settings)
    fun setMmol(mmol: Boolean)
    fun setRange(range: TargetRange)
    fun preview(tone: Tone)
    fun testAlarm()
    fun stopAlarm()
    fun fix(problem: Problem)
    fun addEvent(kind: EventKind, amount: Double?, name: String?): String
    fun removeEvent(id: String)
    fun open(screen: Screen)

    /** Comprueba el servidor y, si responde, lo guarda. Devuelve el problema, o null si quedó conectado. */
    suspend fun connect(config: ServerConfig): ServerProblem?

    /** Canjea el código de un QR. Sigue aunque se cierre la hoja: el código solo sirve una vez. */
    suspend fun pair(code: PairCode): PairResult

    fun shareText(text: String)

    /** [write] corre fuera del hilo de la pantalla: un mes son decenas de miles de filas. */
    fun shareFile(name: String, type: String, write: (OutputStream) -> Unit)
}

enum class Tab { Today, History, Sensor, Home }

enum class Sheet { Settings, Log, Pair, Server, Link }

class Toast(val text: String, val undo: (() -> Unit)? = null)

/** Dónde está la persona. Sobrevive a los giros y a que Android cierre la app. */
@Stable
class Nav(tab: Tab = Tab.Today, hours: Int = 6, bedside: Boolean = false, sheets: List<Sheet> = emptyList(), logKind: EventKind? = null) {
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

    fun log(kind: EventKind? = null) {
        logKind = kind
        show(Sheet.Log)
    }

    fun close() {
        sheets = sheets.dropLast(1)
    }

    companion object {
        val Saver = listSaver<Nav, Any>(
            save = { listOf(it.tab.name, it.hours, it.bedside, it.sheets.map(Sheet::name), it.logKind?.name.orEmpty()) },
            restore = {
                @Suppress("UNCHECKED_CAST")
                Nav(Tab.valueOf(it[0] as String), it[1] as Int, it[2] as Boolean, (it[3] as List<String>).map(Sheet::valueOf), EventKind.entries.firstOrNull { kind -> kind.name == it[4] })
            },
        )
    }
}

@Composable
fun rememberNav(): Nav = rememberSaveable(saver = Nav.Saver) { Nav() }

/** La lectura y su periodo, ya calculados para la cabecera y el modo mesita. */
class DashboardState(
    val loading: Boolean,
    val engineFailed: Boolean,
    val readings: List<GlucoseReading>,
    val unit: GlucoseUnit,
    val range: TargetRange,
    val sensor: String?,
    val fromHome: Boolean,
    val trend: Trend,
    val delta: Double?,
    val nowMs: Long,
    val fromMs: Long,
    val toMs: Long,
    val hours: Int,
) {
    val latest: GlucoseReading? = readings.lastOrNull()
    val stale: Boolean = isStale(latest, nowMs)
    val hero: HeroState = when {
        // Mientras carga no se enseña la cabecera gris de "sin señal"
        loading || latest == null -> HeroState.Ok
        stale -> HeroState.Stale
        else -> when (zoneOf(latest.mgdl, range)) {
            GlucoseZone.VeryLow, GlucoseZone.Low -> HeroState.Low
            GlucoseZone.InRange -> HeroState.Ok
            GlucoseZone.High, GlucoseZone.VeryHigh -> HeroState.High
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
        fromHome = data.origin == Origin.Home,
        trend = trendOf(data.mgdlPerMinute),
        delta = recentDelta(data.readings),
        nowMs = nowMs,
        fromMs = to - hours * 3_600_000L,
        toMs = to,
        hours = hours,
    )
}
