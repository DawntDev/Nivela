package dev.dawnt.nivela.mesh

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class AidexPassiveTest {
    private val start = 1_800_000_000_000L

    /** Anuncio y respuesta reales tomados de `aidexx/crc.cpp` de Juggluco: el segundo bloque 0x0059 no trae glucosa. */
    private val real = hex("0201060302 1F1817FF5900 60540100 1F5C803E 5480 3A4E 8036 0000 7EAEDD01 08FF590000F4058A36")

    private fun hex(s: String) = s.replace(" ", "").chunked(2).map { it.toInt(16).toByte() }.toByteArray()

    private fun point(minute: Int) = AidexPoint(minute, 100 + minute % 50, if (minute % 2 == 0) "Flat" else "NONE")

    /** Oye [minute] con [late] segundos de retraso; devuelve minuto y error de hora en segundos. */
    private fun AidexTracker.hear(minute: Int, late: Int): List<Pair<Int, Long>> =
        onPoints("x1", listOf(point(minute), point(minute - 1), point(minute - 2)), start + (minute * 60L + late) * 1000, -60)
            .map { it.minute to (it.timeMs - start) / 1000 - it.minute * 60L }

    @Test
    fun `lee la glucosa aunque el sensor mande dos bloques con el mismo codigo`() {
        val points = AidexDecoder.fromAdvertisement(real)!!
        assertEquals(listOf(21600 to 92, 21599 to 84, 21598 to 78), points.map { it.minute to it.mgdl })
    }

    @Test
    fun `un anuncio cortado o alterado no da lecturas`() {
        for (cut in 0..30) assertNull(AidexDecoder.fromAdvertisement(real.copyOf(cut)))
        assertNull(AidexDecoder.fromAdvertisement(real.copyOf().also { it[17] = 0x7F }))
    }

    @Test
    fun `la primera lectura espera al segundo minuto y las repetidas no cuentan`() {
        val t = AidexTracker()
        assertTrue(t.hear(200, 40).isEmpty())
        assertTrue(t.hear(200, 50).isEmpty())
        assertEquals(listOf(198 to 2L, 199 to 2L, 200 to 2L, 201 to 2L), t.hear(201, 2))
        assertTrue(t.hear(201, 9).isEmpty())
        assertEquals(listOf(203 to 2L, 204 to 2L, 205 to 2L), t.hear(205, 50))
    }

    @Test
    fun `se salta la primera hora y un sensor nuevo empieza de cero`() {
        val t = AidexTracker()
        for (m in listOf(5, 58, 59)) assertTrue(t.hear(m, 1).isEmpty())
        t.hear(60, 1)
        assertEquals(listOf(60, 61), t.hear(61, 1).map { it.first })
        t.hear(5000, 1)
        t.hear(70, 1)
        assertEquals(listOf(68, 69, 70, 71), t.hear(71, 1).map { it.first })
    }

    @Test
    fun `una lectura rechazada no retiene a las demas y la cola sobrevive a un reinicio`() {
        val file = File.createTempFile("cola", ".jsonl").also { it.delete() }
        try {
            fun reading(minute: Int) = Reading("x1", minute, 100, start + minute * 60_000L, "Flat", -60)
            ReadingQueue(file).add((1..8).map(::reading))
            val queue = ReadingQueue(file)
            assertEquals(8, queue.size)

            queue.deliver { -1 }
            repeat(4) { queue.deliver { 500 } }
            assertEquals("sin red o con el servidor roto no se pierde nada", 8, queue.size)

            val got = ArrayList<Int>()
            val server = { batch: List<Reading> -> if (batch.any { it.minute == 3 }) 500 else 200.also { got += batch.map(Reading::minute) } }
            queue.deliver(server)
            for (m in 9..11) {
                queue.add(listOf(reading(m)))
                queue.deliver(server)
            }
            assertEquals(listOf(1, 2, 4, 5, 6, 7, 8, 9, 10, 11), got.sorted())
            assertEquals(0, queue.size)
            assertEquals(0, ReadingQueue(file).size)
        } finally {
            file.delete()
        }
    }
}
