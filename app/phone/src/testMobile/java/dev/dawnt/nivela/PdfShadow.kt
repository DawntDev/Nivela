// SPDX-License-Identifier: GPL-3.0-or-later
package dev.dawnt.nivela

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.pdf.PdfDocument
import java.io.OutputStream
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import org.robolectric.util.ReflectionHelpers
import org.robolectric.util.ReflectionHelpers.ClassParameter

/**
 * Robolectric no trae el escritor de PDF de Android. Este ocupa su lugar con las mismas reglas de uso: una
 * página abierta a la vez, se escribe con todas cerradas y nada después de close(). Lo que escribe es una
 * página en blanco: el PDF real, con sus letras y curvas, solo se puede comprobar en un teléfono.
 */
@Implements(PdfDocument::class)
class PdfShadow {
    private val pages = mutableListOf<PdfDocument.PageInfo>()
    private var open: PdfDocument.Page? = null
    private var closed = false

    @Implementation
    fun startPage(info: PdfDocument.PageInfo): PdfDocument.Page {
        check(!closed && open == null)
        val canvas = Canvas(Bitmap.createBitmap(info.pageWidth, info.pageHeight, Bitmap.Config.ARGB_8888))
        pages += info
        return ReflectionHelpers.callConstructor(
            PdfDocument.Page::class.java, ClassParameter.from(Canvas::class.java, canvas), ClassParameter.from(PdfDocument.PageInfo::class.java, info),
        ).also { open = it }
    }

    @Implementation
    fun finishPage(page: PdfDocument.Page) {
        check(!closed && open === page)
        open = null
    }

    @Implementation
    fun writeTo(out: OutputStream) {
        check(!closed && open == null)
        val body = StringBuilder("%PDF-1.4\n")
        val at = mutableListOf<Int>()
        fun obj(text: String) { at += body.length; body.append("${at.size} 0 obj\n$text\nendobj\n") }
        obj("<</Type/Catalog/Pages 2 0 R>>")
        obj("<</Type/Pages/Count ${pages.size}/Kids[${pages.indices.joinToString(" ") { "${it + 3} 0 R" }}]>>")
        for (page in pages) obj("<</Type/Page/Parent 2 0 R/MediaBox[0 0 ${page.pageWidth} ${page.pageHeight}]>>")
        val table = body.length
        body.append("xref\n0 ${at.size + 1}\n0000000000 65535 f \n")
        for (offset in at) body.append(String.format(java.util.Locale.US, "%010d 00000 n \n", offset))
        body.append("trailer<</Size ${at.size + 1}/Root 1 0 R>>\nstartxref\n$table\n%%EOF")
        out.write(body.toString().toByteArray(Charsets.ISO_8859_1))
    }

    @Implementation
    fun close() {
        check(open == null)
        closed = true
    }
}
