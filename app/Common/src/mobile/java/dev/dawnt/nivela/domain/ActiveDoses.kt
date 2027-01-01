// SPDX-License-Identifier: GPL-3.0-or-later
package dev.dawnt.nivela.domain

import kotlin.math.exp

/** Insulina (U) y carbohidratos (g) que todavía hacen efecto. Es una estimación: no sirve para decidir una dosis. */
data class ActiveDoses(val insulin: Double, val carbs: Double)

/** Análogo rápido: dura unas cuatro horas y su efecto es máximo a los 75 minutos. */
const val INSULIN_MINUTES = 240.0
private const val INSULIN_PEAK = 75.0

const val CARBS_MINUTES = 180.0

/**
 * Parte de una dosis que queda por actuar, de 1 a 0. Es el modelo exponencial de Loop y OpenAPS:
 * https://github.com/LoopKit/Loop/issues/388#issuecomment-317938473
 */
fun insulinLeft(minutes: Double): Double {
    if (minutes < 0 || minutes >= INSULIN_MINUTES) return 0.0
    val td = INSULIN_MINUTES
    val tau = INSULIN_PEAK * (1 - INSULIN_PEAK / td) / (1 - 2 * INSULIN_PEAK / td)
    val a = 2 * tau / td
    val s = 1 / (1 - a + (1 + a) * exp(-td / tau))
    return (1 - s * (1 - a) * ((minutes * minutes / (tau * td * (1 - a)) - minutes / tau - 1) * exp(-minutes / tau) + 1)).coerceIn(0.0, 1.0)
}

/** Absorción lineal en tres horas. */
fun carbsLeft(minutes: Double): Double = if (minutes < 0) 0.0 else (1 - minutes / CARBS_MINUTES).coerceIn(0.0, 1.0)

/** La insulina lenta cubre el día entero: contarla con la curva de una rápida daría una cifra falsa. */
private val SLOW = Regex("basal|lenta|long.?acting|glargin|lantus|toujeo|basaglar|semglee|degludec|tresiba|detemir|levemir|\\bnph\\b", RegexOption.IGNORE_CASE)

/** Por el nombre que la persona le puso. */
fun isSlowInsulin(name: String?): Boolean = name?.contains(SLOW) == true

/** Lo que queda activo de lo registrado, o null si se redondea a nada: entonces no hay nada que enseñar. */
fun activeDoses(events: List<DiaryEvent>, nowMs: Long): ActiveDoses? {
    var insulin = 0.0
    var carbs = 0.0
    for (event in events) {
        val amount = event.amount?.takeIf { it > 0 && it.isFinite() } ?: continue
        val minutes = (nowMs - event.timeMs) / 60_000.0
        when (event.kind) {
            EventKind.Insulin -> if (!isSlowInsulin(event.name)) insulin += amount * insulinLeft(minutes)
            EventKind.Carbs -> carbs += amount * carbsLeft(minutes)
            else -> Unit
        }
    }
    // Las cifras se enseñan con una décima y en gramos enteros
    if (insulin < 0.05) insulin = 0.0
    if (carbs < 0.5) carbs = 0.0
    return if (insulin == 0.0 && carbs == 0.0) null else ActiveDoses(insulin, carbs)
}
