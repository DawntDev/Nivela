// SPDX-License-Identifier: GPL-3.0-or-later
package dev.dawnt.nivela.domain

import java.util.Calendar
import java.util.TimeZone

private const val MINUTE = 60_000L

/** Sin lecturas durante más de esto, la curva se corta en vez de inventar un puente. */
const val GAP_MS = 25 * MINUTE

/** Índice de la lectura más cercana a [timeMs]; -1 si no hay ninguna. */
fun nearestIndex(readings: List<GlucoseReading>, timeMs: Long): Int {
    if (readings.isEmpty()) return -1
    var lo = 0
    var hi = readings.size - 1
    while (lo < hi) {
        val mid = (lo + hi) / 2
        if (readings[mid].timeMs < timeMs) lo = mid + 1 else hi = mid
    }
    return if (lo > 0 && timeMs - readings[lo - 1].timeMs < readings[lo].timeMs - timeMs) lo - 1 else lo
}

/** Lecturas entre los dos instantes, ambos incluidos. */
fun List<GlucoseReading>.between(fromMs: Long, toMs: Long): List<GlucoseReading> {
    fun firstAtOrAfter(time: Long): Int {
        val i = binarySearchBy(time) { it.timeMs }
        return if (i >= 0) i else -i - 1
    }
    if (isEmpty() || toMs < fromMs) return emptyList()
    return subList(firstAtOrAfter(fromMs), firstAtOrAfter(toMs + 1))
}

/**
 * Une el historial de varios sensores sin mezclarlos: manda [main] o, si no se dice, el que tiene la lectura
 * más reciente, y los demás solo rellenan el tiempo anterior a su primera lectura. Dos sensores intercalados
 * darían una curva en zigzag y un TIR falso.
 */
fun mergeSensors(sensors: List<List<GlucoseReading>>, main: List<GlucoseReading>? = null): List<GlucoseReading> {
    var merged = emptyList<GlucoseReading>()
    val order = compareByDescending<List<GlucoseReading>> { it === main }.thenByDescending { it.last().timeMs }
    for (history in sensors.filter { it.isNotEmpty() }.sortedWith(order)) {
        val start = merged.firstOrNull()?.timeMs ?: Long.MAX_VALUE
        merged = history.takeWhile { it.timeMs < start } + merged
    }
    return merged
}

/** Añade a [main] lo que [other] tiene del mismo sensor donde faltan más de unos segundos: gana siempre [main]. */
fun fillGaps(main: List<GlucoseReading>, other: List<GlucoseReading>): List<GlucoseReading> {
    var next = 0
    val missing = other.filter { reading ->
        while (next < main.size && main[next].timeMs <= reading.timeMs - SAME_READING_MS) next++
        next == main.size || main[next].timeMs >= reading.timeMs + SAME_READING_MS
    }
    return if (missing.isEmpty()) main else (main + missing).sortedBy { it.timeMs }
}

/** Dos horas más cercanas que esto son la misma lectura. Igual que en core/src/embedded_server.rs. */
private const val SAME_READING_MS = 30_000L

/**
 * Con varios sensores puestos manda siempre el mismo: si mandara el de la última lectura, la cifra y las alarmas
 * saltarían de uno a otro cada minuto. Es el elegido o, si no hay, el primero que se puso; otro toma el relevo
 * solo cuando ese lleva sin dar lecturas lo que tarda en saltar «sin datos».
 *
 * @param lastMs hora de la última lectura de cada sensor, en el orden en que se pusieron; 0 si aún no da
 * @return su posición, o -1 si ninguno dio lecturas
 */
fun mainSensor(lastMs: List<Long>, chosen: Int, nowMs: Long): Int {
    fun fresh(i: Int) = lastMs[i] > 0 && nowMs - lastMs[i] <= STALE_MS
    if (chosen in lastMs.indices && fresh(chosen)) return chosen
    return lastMs.indices.firstOrNull(::fresh) ?: lastMs.indices.filter { lastMs[it] > 0 }.maxByOrNull { lastMs[it] } ?: -1
}

/**
 * Tramos continuos de la curva, resumidos según los píxeles disponibles. Los bloques están fijos en el
 * reloj para que la curva no tiemble al avanzar. Los de 5 minutos se promedian; en los más largos se
 * guardan el mínimo y el máximo, para no perder picos.
 */
fun chartRuns(readings: List<GlucoseReading>, spanMs: Long, widthDp: Float): List<List<GlucoseReading>> {
    if (readings.isEmpty() || widthDp <= 0f) return emptyList()
    val wanted = spanMs / widthDp * 3
    val size = (longArrayOf(5, 10, 20, 40).firstOrNull { it * MINUTE >= wanted } ?: 80) * MINUTE
    val runs = mutableListOf<MutableList<GlucoseReading>>()
    val bucket = mutableListOf<GlucoseReading>()

    fun flush() {
        if (bucket.isEmpty()) return
        val run = runs.last()
        if (size > 5 * MINUTE) {
            val lo = bucket.minBy { it.mgdl }
            val hi = bucket.maxBy { it.mgdl }
            when {
                lo === hi -> run += lo
                lo.timeMs < hi.timeMs -> { run += lo; run += hi }
                else -> { run += hi; run += lo }
            }
        } else {
            val start = bucket[0].timeMs
            run += GlucoseReading(
                start + bucket.sumOf { it.timeMs - start } / bucket.size,
                bucket.sumOf { it.mgdl } / bucket.size,
            )
        }
        bucket.clear()
    }

    readings.forEachIndexed { i, reading ->
        if (i == 0 || reading.timeMs - readings[i - 1].timeMs > GAP_MS) {
            flush()
            runs += mutableListOf<GlucoseReading>()
        } else if (bucket.isNotEmpty() && reading.timeMs / size != bucket[0].timeMs / size) {
            flush()
        }
        bucket += reading
    }
    flush()
    // La curva termina exactamente en la última lectura, donde va el punto
    val last = readings.last()
    if (runs.last().last().timeMs != last.timeMs) runs.last() += last
    return runs
}

/** Pendientes de una cúbica monótona: suaviza sin inventar picos ni valles que no están en los datos. */
fun monotoneSlopes(xs: FloatArray, ys: FloatArray): FloatArray {
    val n = xs.size
    if (n < 2) return FloatArray(n)
    val d = FloatArray(n - 1) { (ys[it + 1] - ys[it]) / maxOf(0.001f, xs[it + 1] - xs[it]) }
    return FloatArray(n) { i ->
        when {
            i == 0 -> d[0]
            i == n - 1 -> d[n - 2]
            d[i - 1] * d[i] <= 0f -> 0f
            else -> 2 * d[i - 1] * d[i] / (d[i - 1] + d[i])
        }
    }
}

/** Un día del calendario local: de medianoche a medianoche, dure 23, 24 o 25 horas. */
data class Day(val fromMs: Long, val toMs: Long)

/** Los últimos [count] días, del más antiguo a hoy. */
fun recentDays(nowMs: Long, count: Int, zone: TimeZone = TimeZone.getDefault()): List<Day> {
    val clock = Calendar.getInstance(zone).apply {
        timeInMillis = nowMs
        set(Calendar.HOUR_OF_DAY, 0)
        set(Calendar.MINUTE, 0)
        set(Calendar.SECOND, 0)
        set(Calendar.MILLISECOND, 0)
        add(Calendar.DAY_OF_MONTH, 1)
    }
    val days = ArrayDeque<Day>()
    repeat(count) {
        val end = clock.timeInMillis
        clock.add(Calendar.DAY_OF_MONTH, -1)
        days.addFirst(Day(clock.timeInMillis, end))
    }
    return days
}

/** Los días del calendario que tocan de [fromMs] a [toMs], sin incluir este último instante. */
fun daysFrom(fromMs: Long, toMs: Long, zone: TimeZone = TimeZone.getDefault()): List<Day> {
    val clock = Calendar.getInstance(zone).apply {
        timeInMillis = fromMs
        set(Calendar.HOUR_OF_DAY, 0)
        set(Calendar.MINUTE, 0)
        set(Calendar.SECOND, 0)
        set(Calendar.MILLISECOND, 0)
    }
    return buildList {
        while (clock.timeInMillis < toMs) {
            val start = clock.timeInMillis
            clock.add(Calendar.DAY_OF_MONTH, 1)
            add(Day(start, clock.timeInMillis))
        }
    }
}

/** Un hueco menor no merece preguntar al servidor: puede ser el calentamiento de un sensor nuevo. */
private const val HOLE_MS = 60 * MINUTE

/** Los ratos de más de una hora sin lecturas entre los dos instantes. */
fun holes(readings: List<GlucoseReading>, fromMs: Long, toMs: Long): List<LongRange> = buildList {
    var last = fromMs
    for (reading in readings.between(fromMs, toMs - 1)) {
        if (reading.timeMs - last > HOLE_MS) add(last..reading.timeMs)
        last = reading.timeMs
    }
    if (toMs - last > HOLE_MS) add(last..toMs)
}

/** Los días con algún hueco, juntando los que van seguidos en tramos de hasta [most] días. */
fun missingDays(holes: List<LongRange>, fromMs: Long, toMs: Long, most: Int = 30, zone: TimeZone = TimeZone.getDefault()): List<Day> {
    val missing = daysFrom(fromMs, toMs, zone).filter { day ->
        // Un hueco que empieza a las 23:55 es del día siguiente
        holes.any { minOf(it.last, day.toMs) - maxOf(it.first, day.fromMs) >= HOLE_MS / 2 }
    }
    val spans = mutableListOf<MutableList<Day>>()
    for (day in missing) {
        if (spans.lastOrNull()?.let { it.size < most && it.last().toMs == day.fromMs } == true) spans.last() += day else spans += mutableListOf(day)
    }
    return spans.map { Day(maxOf(it.first().fromMs, fromMs), minOf(it.last().toMs, toMs)) }
}

/** Añade a [main] lo de [other] que cae en sus [holes]: dos sensores intercalados darían una curva en zigzag. */
fun fillHoles(main: List<GlucoseReading>, other: List<GlucoseReading>, holes: List<LongRange>): List<GlucoseReading> {
    val found = holes.flatMap { other.between(it.first, it.last) }
    return if (found.isEmpty()) main else (main + found).sortedBy { it.timeMs }.distinctBy { it.timeMs }
}

/** Marcas en horas redondas del reloj local, separadas lo justo para que quepan [maxTicks]. */
fun hourTicks(fromMs: Long, toMs: Long, maxTicks: Float, zone: TimeZone = TimeZone.getDefault()): List<Long> {
    val hours = (toMs - fromMs) / 3_600_000f
    val stepMinutes = intArrayOf(30, 60, 120, 180, 360, 720, 1440).firstOrNull { hours * 60 / it <= maxTicks } ?: 1440
    val clock = Calendar.getInstance(zone).apply {
        timeInMillis = fromMs
        set(Calendar.HOUR_OF_DAY, 0)
        set(Calendar.MINUTE, 0)
        set(Calendar.SECOND, 0)
        set(Calendar.MILLISECOND, 0)
    }
    val ticks = mutableListOf<Long>()
    while (clock.timeInMillis <= toMs) {
        if (clock.timeInMillis >= fromMs) ticks += clock.timeInMillis
        // Un día no siempre dura 24 horas
        if (stepMinutes == 1440) clock.add(Calendar.DAY_OF_MONTH, 1) else clock.add(Calendar.MINUTE, stepMinutes)
    }
    return ticks
}

/** Escala vertical: siempre incluye el rango objetivo con aire, y crece si las lecturas se salen. */
fun chartRange(readings: List<GlucoseReading>, range: TargetRange = TargetRange.Standard): ClosedFloatingPointRange<Double> {
    val lo = minOf(range.low - 16.0, (readings.minOfOrNull { it.mgdl } ?: Double.MAX_VALUE) - 8)
    val hi = maxOf(range.high + 24.0, (readings.maxOfOrNull { it.mgdl } ?: 0.0) + 12)
    return lo..hi
}

/** Hora del reloj local, de 0 a 23. */
fun hourOfDay(timeMs: Long, zone: TimeZone = TimeZone.getDefault()): Int =
    ((timeMs + zone.getOffset(timeMs)).mod(24 * 60 * MINUTE) / (60 * MINUTE)).toInt()

/** Franjas de seis horas en que se reparte el día. */
enum class DayPart(val hours: String) { Dawn("00–06"), Morning("06–12"), Afternoon("12–18"), Night("18–24") }

/** Cifras de una franja; null si no hubo lecturas o todavía no llega. */
data class PartStats(val part: DayPart, val stats: ClinicalStats?)

/** Siempre las cuatro franjas, en orden. Si hay lecturas de varios días, se juntan por hora del reloj. */
fun dayParts(readings: List<GlucoseReading>, range: TargetRange = TargetRange.Standard, zone: TimeZone = TimeZone.getDefault()): List<PartStats> {
    val byPart = readings.groupBy { hourOfDay(it.timeMs, zone) / 6 }
    return DayPart.entries.map { PartStats(it, computeStats(byPart[it.ordinal].orEmpty(), range)) }
}

/** Una lectura con lo que cambió desde la anterior; [deltaMgdl] es null tras un corte. */
data class RecentReading(val reading: GlucoseReading, val deltaMgdl: Double?, val trend: Trend)

/**
 * Las últimas [count] lecturas, la más nueva primero. El cambio es de un solo paso. La flecha resume la última
 * media hora y, mientras no haya lecturas bastantes, unos 5 minutos.
 */
fun recentReadings(readings: List<GlucoseReading>, count: Int): List<RecentReading> {
    val oldest = readings.getOrNull(maxOf(0, readings.size - count)) ?: return emptyList()
    val rates = arrowRates(readings.between(oldest.timeMs - ARROW_MS, readings.last().timeMs)).asReversed()
    return (readings.lastIndex downTo maxOf(0, readings.size - count)).map { i ->
        val previous = readings.getOrNull(i - 1)?.takeIf { readings[i].timeMs - it.timeMs <= STALE_MS }
        val rate = rates.getOrNull(readings.lastIndex - i) ?: recentDelta(readings.subList(maxOf(0, i - 15), i + 1))?.let { it / 5 }
        RecentReading(readings[i], previous?.let { readings[i].mgdl - it.mgdl }, trendOf(rate?.toFloat()))
    }
}

/** Cada cuántos minutos llega una lectura, según las últimas; null si aún no se sabe. */
fun cadenceMinutes(readings: List<GlucoseReading>): Int? {
    val steps = readings.takeLast(12).zipWithNext { a, b -> b.timeMs - a.timeMs }.sorted()
    return if (steps.size < 2) null else Math.round(steps[steps.size / 2] / 60_000.0).toInt().coerceAtLeast(1)
}

/** La siguiente lectura ya debería haber llegado: lo que se ve no es de ahora, aunque todavía no sea viejo. */
fun isLate(readings: List<GlucoseReading>, nowMs: Long): Boolean {
    val last = readings.lastOrNull() ?: return true
    return nowMs - last.timeMs > ((cadenceMinutes(readings) ?: 5) + 2) * MINUTE || isStale(last, nowMs)
}

/** Parte de los días que ya pasó, en milisegundos. */
fun elapsedMs(days: List<Day>, nowMs: Long): Long = days.sumOf { (minOf(it.toMs, nowMs) - it.fromMs).coerceAtLeast(0) }

/** Cobertura de varios días juntos; del día de hoy solo cuenta lo que ya pasó. */
fun joinedCoverage(days: List<Day>, byDay: List<List<GlucoseReading>>, nowMs: Long): Double {
    val lengths = days.map { (minOf(it.toMs, nowMs) - it.fromMs).coerceAtLeast(1) }
    val covered = days.indices.sumOf { coverage(byDay[it], days[it].fromMs, days[it].fromMs + lengths[it]) * lengths[it] }
    return if (days.isEmpty()) 0.0 else covered / lengths.sum()
}

/** Los días seguidos entre dos, incluidos ambos. Se cuentan hacia atrás desde hoy. */
fun daysBetween(from: Int, to: Int): List<Int> = (minOf(from, to)..maxOf(from, to)).toList()
