// SPDX-License-Identifier: GPL-3.0-or-later
package dev.dawnt.nivela

import dev.dawnt.nivela.data.toTreatment
import dev.dawnt.nivela.domain.DiaryEvent
import dev.dawnt.nivela.domain.EventKind
import org.junit.Assert.assertEquals
import org.junit.Test

class SharedDiaryTest {
    @Test
    fun `each diary entry is shared with its Nightscout name and only its own amount`() {
        fun shared(kind: EventKind, amount: Double?, name: String? = null) = DiaryEvent("id", 1_000, kind, amount, name).toTreatment()

        val meal = shared(EventKind.Carbs, 45.0, "Pan")
        assertEquals("id" to 1_000L, meal.id to meal.timestampMs)
        assertEquals(listOf("Meal Bolus", 45.0, null, null, null, "Pan"), meal.run { listOf(eventType, carbs, insulin, durationMins, glucoseMgdl, notes) })
        assertEquals("Correction Bolus" to 2.5, shared(EventKind.Insulin, 2.5).run { eventType to insulin })
        assertEquals("Exercise" to 30, shared(EventKind.Exercise, 29.6).run { eventType to durationMins })
        assertEquals("BG Check" to 110.0, shared(EventKind.Fingerstick, 110.0).run { eventType to glucoseMgdl })
        assertEquals("Note" to null, shared(EventKind.Note, null, " ").run { eventType to notes })
    }
}
