// SPDX-License-Identifier: GPL-3.0-or-later
package dev.dawnt.nivela.data

import android.content.Context
import android.net.Uri
import androidx.core.content.FileProvider
import dev.dawnt.nivela.domain.Day
import dev.dawnt.nivela.domain.DiaryEvent
import dev.dawnt.nivela.domain.EventKind
import dev.dawnt.nivela.domain.GlucoseReading
import dev.dawnt.nivela.domain.GlucoseUnit
import dev.dawnt.nivela.domain.TargetRange
import dev.dawnt.nivela.domain.daysFrom
import dev.dawnt.nivela.domain.formatGlucose
import java.io.File
import java.io.OutputStream
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import kotlin.math.roundToInt
import uniffi.nivela_core.ExportReading
import uniffi.nivela_core.ReportEvent
import uniffi.nivela_core.ReportEventKind
import uniffi.nivela_core.ReportInput
import uniffi.nivela_core.ReportOffset
import uniffi.nivela_core.ReportReading
import uniffi.nivela_core.nightscoutExport
import uniffi.nivela_core.reportComparesFrom

/** Proveedor propio: solo presta los reportes que se preparan para compartir. */
class ReportProvider : FileProvider()

/** Guarda el reporte en la caché, sin permisos de almacenamiento, y devuelve con qué compartirlo. */
fun writeReport(context: Context, name: String, write: (OutputStream) -> Unit): Uri {
    val folder = File(context.cacheDir, "nivela-reports").apply { mkdirs() }
    // Los de otros días ya se enviaron; el de hace un momento puede estar leyéndose todavía
    val yesterday = System.currentTimeMillis() - 24 * 3_600_000L
    folder.listFiles()?.filter { it.lastModified() < yesterday }?.forEach(File::delete)
    val file = File(folder, name).apply { outputStream().buffered().use(write) }
    return FileProvider.getUriForFile(context, "${context.packageName}.nivela.reports", file)
}

/**
 * Lecturas y registros en orden, en hora local. Empieza con la marca de UTF-8 para que Excel no estropee
 * los acentos.
 *
 * @param header fecha, hora, tipo, valor, unidad y nota, en el idioma del teléfono
 * @param kinds nombre de cada tipo de fila; con null, el de una lectura del sensor
 */
fun reportCsv(
    readings: List<GlucoseReading>,
    events: List<DiaryEvent>,
    unit: GlucoseUnit,
    header: List<String>,
    kinds: (EventKind?) -> String,
    unitOf: (EventKind) -> String,
    zone: TimeZone = TimeZone.getDefault(),
): String {
    val stamp = SimpleDateFormat("yyyy-MM-dd,HH:mm:ss", Locale.US).apply { timeZone = zone }
    val glucose = kinds(null)
    val rows = readings.map { it.timeMs to listOf(glucose, formatGlucose(it.mgdl, unit), unit.label, "") } +
        events.map { event ->
            val amount = event.amount?.let { if (event.kind == EventKind.Fingerstick) formatGlucose(it, unit) else it.toString().removeSuffix(".0") }
            event.timeMs to listOf(kinds(event.kind), amount.orEmpty(), unitOf(event.kind), event.name.orEmpty())
        }
    return buildString {
        append('\uFEFF').append(header.joinToString(",", transform = ::csvCell)).append("\r\n")
        for ((time, cells) in rows.sortedBy { it.first }) {
            append(stamp.format(Date(time))).append(',').append(cells.joinToString(",", transform = ::csvCell)).append("\r\n")
        }
    }
}

/** Una nota que empiece por = + - @ sería una fórmula en la hoja de cálculo; con un apóstrofo queda en texto. */
private fun csvCell(text: String): String {
    val safe = if (text.isNotEmpty() && text[0] in "=+-@\t\r") "'$text" else text
    return if (safe.any { it in ",\"\r\n" }) "\"${safe.replace("\"", "\"\"")}\"" else safe
}

/** Del primer al último día del calendario, los dos incluidos. */
data class ReportPeriod(val first: Day, val last: Day) {
    val fromMs get() = first.fromMs
    val toMs get() = last.toMs
    val days get() = ((toMs - fromMs) / DAY_MS).roundToInt()
    val fromDate get() = dateOf(first)
    val toDate get() = dateOf(last)

    /** «nivela-2026-12-18_2026-12-31», sin repetir la fecha si es un solo día. */
    val fileName get() = "nivela-" + listOf(fromDate, toDate).distinct().joinToString("_")

    /** Lo más que cabe en un reporte, contando desde [from], que es uno de los dos extremos. */
    fun capped(from: Day): ReportPeriod {
        // Al mediodía del otro extremo: un cambio de hora no lo mueve de día
        fun noon(days: Int) = daysFrom(from.fromMs + days * 24 * 3_600_000L + 12 * 3_600_000L, from.fromMs + days * 24 * 3_600_000L + 12 * 3_600_000L + 1).single()
        return if (from == first) ReportPeriod(from, noon(MOST_DAYS - 1)) else ReportPeriod(noon(1 - MOST_DAYS), from)
    }

    /** Desde dónde hacen falta lecturas: el reporte compara con otros tantos días de antes. */
    fun comparesFromMs(): Long {
        val date = reportComparesFrom(fromDate, toDate) ?: return fromMs
        return dates().parse(date)?.time ?: fromMs
    }

    private fun dateOf(day: Day) = dates().format(Date(day.fromMs + (day.toMs - day.fromMs) / 2))
    private fun dates() = SimpleDateFormat("yyyy-MM-dd", Locale.US)

    companion object {
        /** Con más, las gráficas ya no dicen nada y se descargarían meses de lecturas. */
        const val MOST_DAYS = 90
        private const val DAY_MS = 24 * 3_600_000.0
    }
}

/** Lecturas y diario en un archivo que entienden las apps de Nightscout (core/glucose/src/nightscout.rs). */
fun reportNightscout(readings: List<GlucoseReading>, events: List<DiaryEvent>, nowMs: Long): String =
    nightscoutExport(readings.map { ExportReading(it.timeMs, it.mgdl) }, events.sortedBy { it.timeMs }.map { it.toTreatment() }, nowMs)

/** Lo que pide el motor del reporte (core/report), que es el mismo de la web. */
fun reportInput(
    period: ReportPeriod, readings: List<GlucoseReading>, events: List<DiaryEvent>, unit: GlucoseUnit, range: TargetRange, full: Boolean, spanish: Boolean,
    nowMs: Long, zone: TimeZone = TimeZone.getDefault(),
) = ReportInput(
    readings = readings.map { ReportReading(it.timeMs, it.mgdl) },
    events = events.map { event ->
        val kind = when (event.kind) {
            EventKind.Carbs -> ReportEventKind.CARBS
            EventKind.Insulin -> ReportEventKind.INSULIN
            EventKind.Exercise -> ReportEventKind.EXERCISE
            EventKind.Fingerstick -> ReportEventKind.FINGERSTICK
            EventKind.Note -> ReportEventKind.NOTE
        }
        ReportEvent(event.timeMs, kind, event.amount)
    },
    from = period.fromDate,
    to = period.toDate,
    nowMs = nowMs,
    offsets = offsets(minOf(period.fromMs, readings.firstOrNull()?.timeMs ?: Long.MAX_VALUE), maxOf(period.toMs, nowMs), zone),
    low = range.low.toDouble(),
    high = range.high.toDouble(),
    mmol = unit == GlucoseUnit.MmolL,
    spanish = spanish,
    full = full,
)

/** Los cambios de hora entre los dos instantes, con un día de margen. */
private fun offsets(fromMs: Long, toMs: Long, zone: TimeZone): List<ReportOffset> {
    val quarter = 15 * 60_000L
    val start = (fromMs - 24 * 3_600_000L).floorDiv(quarter) * quarter
    return (start..toMs + 24 * 3_600_000L step quarter).asSequence()
        .map { ReportOffset(it, zone.getOffset(it).toLong()) }
        .fold(mutableListOf()) { changes, now -> if (changes.lastOrNull()?.offsetMs != now.offsetMs) changes += now; changes }
}
