// SPDX-License-Identifier: GPL-3.0-or-later
package dev.dawnt.nivela

import dev.dawnt.nivela.domain.Facts
import dev.dawnt.nivela.domain.Food
import dev.dawnt.nivela.domain.FoodCountry
import dev.dawnt.nivela.domain.FoodField
import dev.dawnt.nivela.domain.FoodOrigin
import dev.dawnt.nivela.domain.LabelBasis
import dev.dawnt.nivela.domain.OcrLine
import dev.dawnt.nivela.domain.apply
import dev.dawnt.nivela.domain.baseFoods
import dev.dawnt.nivela.domain.computeNutritionDiff
import dev.dawnt.nivela.domain.mergeFoods
import dev.dawnt.nivela.domain.normalizeBarcode
import dev.dawnt.nivela.domain.parseNutritionLabel
import dev.dawnt.nivela.domain.parseServing
import dev.dawnt.nivela.domain.rowsOf
import dev.dawnt.nivela.domain.searchFoods
import java.util.Locale
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class FoodAndLabelTest {

    @Test
    fun parsesMexicanNom051LabelPer100g() {
        val text = """
            Declaración nutrimental
            Por 100 g
            Tamaño de la porción: 30 g
            Contenido energético 420 kcal (1760 kJ)
            Proteínas 8.5 g
            Grasas totales 14 g
            Grasas saturadas 4 g
            Hidratos de carbono disponibles 62 g
            Azúcares 18 g
            Azúcares añadidos 12 g
            Fibra dietética 5.2 g
            Sodio 210 mg
        """.trimIndent()

        val read = parseNutritionLabel(text)
        assertNotNull(read)
        assertEquals(LabelBasis.Per100, read!!.basis)
        assertEquals(30.0, read.serving!!, 0.01)
        val per100 = read.per100()
        assertEquals(420.0, per100.kcal!!, 0.1)
        assertEquals(62.0, per100.carbs!!, 0.1)
        assertEquals(18.0, per100.sugars!!, 0.1)
        assertEquals(5.2, per100.fiber!!, 0.1)
        assertEquals(8.5, per100.protein!!, 0.1)
        assertEquals(14.0, per100.fat!!, 0.1)
    }

    @Test
    fun parsesFdaLabelPerServingAndNormalizesTo100g() {
        val text = """
            Nutrition Facts
            Serving size 2 cookies (40g)
            Amount per serving
            Calories 180
            Total Fat 8g 10%
            Total Carbohydrate 24g 9%
            Dietary Fiber 2g 7%
            Total Sugars 10g
            Includes 8g Added Sugars
            Protein 4g
        """.trimIndent()

        val read = parseNutritionLabel(text)
        assertNotNull(read)
        assertEquals(LabelBasis.Serving, read!!.basis)
        assertEquals(40.0, read.serving!!, 0.01)
        val per100 = read.per100()
        // 24g / 40g * 100 = 60g per 100g
        assertEquals(60.0, per100.carbs!!, 0.1)
        assertEquals(25.0, per100.sugars!!, 0.1)
        assertEquals(5.0, per100.fiber!!, 0.1)
        assertEquals(10.0, per100.protein!!, 0.1)
        assertEquals(20.0, per100.fat!!, 0.1)
        assertEquals(450.0, per100.kcal!!, 0.1)
    }

    @Test
    fun rowsOfGroupsSplitOcrColumnsLeftToRight() {
        val grouped = rowsOf(
            listOf(
                OcrLine("62 g", left = 200f, top = 100f, right = 260f, bottom = 120f),
                OcrLine("Carbohidratos", left = 10f, top = 102f, right = 140f, bottom = 122f),
                OcrLine("Azúcares", left = 10f, top = 140f, right = 110f, bottom = 160f),
                OcrLine("18 g", left = 200f, top = 141f, right = 260f, bottom = 161f),
            ),
        )
        assertEquals("Carbohidratos\t62 g\nAzúcares\t18 g", grouped)
    }

    @Test
    fun nutritionDiffComputesChangedNewUnchangedAndAppliesSelectively() {
        val existing = Facts(serving = 30.0, carbs = 42.0, sugars = 10.0, protein = 6.0)
        val scanned = Facts(serving = 28.0, carbs = 36.0, sugars = 10.0, fiber = 4.5)

        val diff = computeNutritionDiff(existing, scanned)
        assertEquals(listOf(FoodField.Sugars), diff.unchanged)
        assertEquals(listOf(FoodField.Serving, FoodField.Carbs, FoodField.Fiber), diff.changes.map { it.field })

        val carbsChange = diff.changes.first { it.field == FoodField.Carbs }
        assertEquals(42.0, carbsChange.before!!, 0.01)
        assertEquals(36.0, carbsChange.after, 0.01)
        assertEquals(-6.0, carbsChange.delta!!, 0.01)

        val fiberChange = diff.changes.first { it.field == FoodField.Fiber }
        assertNull(fiberChange.before)
        assertNull(fiberChange.delta)
        assertEquals(4.5, fiberChange.after, 0.01)

        // User accepts Carbs + Fiber, unchecks Serving
        val updated = existing.apply(diff, setOf(FoodField.Carbs, FoodField.Fiber))
        assertEquals(30.0, updated.serving!!, 0.01)
        assertEquals(36.0, updated.carbs!!, 0.01)
        assertEquals(4.5, updated.fiber!!, 0.01)
        assertEquals(6.0, updated.protein!!, 0.01) // untouched
    }

    @Test
    fun foodSearchMergeBarcodeAndCountryDefaultsWork() {
        assertEquals(FoodCountry.MX, FoodCountry.detect(Locale("es", "MX")))
        assertEquals(FoodCountry.ES, FoodCountry.detect(Locale("es", "ES")))
        assertEquals(FoodCountry.US, FoodCountry.detect(Locale("en", "US")))
        assertTrue(baseFoods(FoodCountry.MX, spanish = true).isNotEmpty())

        assertEquals("0750105530007", normalizeBarcode("750105530007"))
        assertEquals("7501055300075", normalizeBarcode("7501055300075"))
        assertNull(normalizeBarcode("abc"))

        val serving = parseServing("1 taza (240 ml)")
        assertEquals(240.0 to true, serving)

        val packItem = Food("off:1", "Galletas", Facts(serving = 30.0, carbs = 70.0), barcode = "7501000111222", origin = FoodOrigin.Pack)
        val customOverride = packItem.copy(facts = Facts(serving = 30.0, carbs = 60.0), custom = true, favorite = true)
        val merged = mergeFoods(listOf(listOf(customOverride), listOf(packItem)), emptySet())
        assertEquals(1, merged.size)
        assertEquals(60.0, merged.first().facts.carbs!!, 0.01)
        assertEquals(18.0, merged.first().carbsInServings(1.0)!!, 0.01)

        assertEquals(listOf(customOverride), searchFoods(merged, "7501000111222"))
        assertFalse(searchFoods(merged, "galleta").isEmpty())
    }
}
