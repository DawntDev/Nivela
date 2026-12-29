// SPDX-License-Identifier: GPL-3.0-or-later
package dev.dawnt.nivela.data

import android.content.Context
import android.net.Uri
import androidx.core.content.FileProvider
import dev.dawnt.nivela.domain.DiaryEvent
import dev.dawnt.nivela.domain.EventKind
import dev.dawnt.nivela.domain.GlucoseReading
import dev.dawnt.nivela.domain.GlucoseUnit
import dev.dawnt.nivela.domain.formatGlucose
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone

/** Proveedor propio: solo presta los reportes que se preparan para compartir. */
class ReportProvider : FileProvider()

/** Guarda el reporte en la caché, sin permisos de almacenamiento, y devuelve con qué compartirlo. */
fun writeReport(context: Context, name: String, content: String): Uri {
    val folder = File(context.cacheDir, "nivela-reports").apply { mkdirs() }
    // Los de otros días ya se enviaron; el de hace un momento puede estar leyéndose todavía
    val yesterday = System.currentTimeMillis() - 24 * 3_600_000L
    folder.listFiles()?.filter { it.lastModified() < yesterday }?.forEach(File::delete)
    val file = File(folder, name).apply { writeText(content) }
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
