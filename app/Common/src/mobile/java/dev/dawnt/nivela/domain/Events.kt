// SPDX-License-Identifier: GPL-3.0-or-later
package dev.dawnt.nivela.domain

/** Gramos, unidades, minutos o mg/dL, según [EventKind]. */
enum class EventKind { Carbs, Insulin, Exercise, Fingerstick, Note }

/** Algo que la persona registró. Nivela estima lo que sigue activo ([activeDoses]), pero nunca recomienda dosis. */
data class DiaryEvent(
    val id: String,
    val timeMs: Long,
    val kind: EventKind,
    val amount: Double?,
    val name: String? = null,
)
