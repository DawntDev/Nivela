// SPDX-License-Identifier: GPL-3.0-or-later
package dev.dawnt.nivela.data

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.media.ExifInterface
import android.net.Uri
import android.os.Build
import androidx.core.content.FileProvider
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.latin.TextRecognizerOptions
import dev.dawnt.nivela.domain.LabelReading
import dev.dawnt.nivela.domain.OcrLine
import dev.dawnt.nivela.domain.parseNutritionLabel
import dev.dawnt.nivela.domain.rowsOf
import java.io.File
import java.io.IOException
import java.util.UUID
import kotlin.math.cos
import kotlin.math.sin
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.tasks.await
import kotlinx.coroutines.withContext

/**
 * Lee la tabla nutrimental de una foto dentro del teléfono: el modelo de ML Kit viene en la app, así que no
 * hacen falta internet ni Play Services. La foto se borra en cuanto se lee.
 */
object LabelOcr {
    /** ML Kit pide Android 6. */
    val supported: Boolean get() = Build.VERSION.SDK_INT >= 23

    private fun folder(context: Context) = File(context.cacheDir, "nivela-labels")

    /** Dónde debe dejar la foto la cámara. Borra la que hubiera quedado de un intento sin terminar. */
    fun newPhoto(context: Context): File {
        val folder = folder(context)
        folder.deleteRecursively()
        folder.mkdirs()
        return File(folder, "${UUID.randomUUID()}.jpg")
    }

    fun uriOf(context: Context, photo: File): Uri = FileProvider.getUriForFile(context, "${context.packageName}.nivela.reports", photo)

    /** null si no se reconoce ninguna tabla, o si la foto no se pudo abrir. */
    suspend fun read(photo: File): LabelReading? {
        try {
            val bitmap = withContext(Dispatchers.IO) { load(photo) } ?: return null
            val recognizer = TextRecognition.getClient(TextRecognizerOptions.DEFAULT_OPTIONS)
            try {
                val text = recognizer.process(InputImage.fromBitmap(bitmap, rotationOf(photo))).await()
                val lines = text.textBlocks.flatMap { it.lines }
                // Con la foto inclinada, el final de una fila queda a la altura del nombre de la siguiente
                val angle = Math.toRadians(lines.map { it.angle.toDouble() }.sorted().let { if (it.isEmpty()) 0.0 else it[it.size / 2] })
                return withContext(Dispatchers.Default) {
                    parseNutritionLabel(rowsOf(lines.mapNotNull { line -> line.cornerPoints?.let { straighten(line.text, it, -angle) } }))
                }
            } finally {
                recognizer.close()
                bitmap.recycle()
            }
        } finally {
            withContext(Dispatchers.IO) { photo.delete() }
        }
    }

    private fun straighten(text: String, corners: Array<android.graphics.Point>, angle: Double): OcrLine {
        val x = corners.map { it.x * cos(angle) - it.y * sin(angle) }
        val y = corners.map { it.x * sin(angle) + it.y * cos(angle) }
        return OcrLine(text, x.min().toFloat(), y.min().toFloat(), x.max().toFloat(), y.max().toFloat())
    }

    /** Una foto de 50 megapíxeles no cabe en la memoria de la app, y para leer basta con mucho menos. */
    private fun load(photo: File): Bitmap? {
        val size = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(photo.path, size)
        var sample = 1
        while (maxOf(size.outWidth, size.outHeight) / (sample * 2) >= 2_400) sample *= 2
        return BitmapFactory.decodeFile(photo.path, BitmapFactory.Options().apply { inSampleSize = sample })
    }

    private fun rotationOf(photo: File): Int = try {
        when (ExifInterface(photo.path).getAttributeInt(ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_NORMAL)) {
            ExifInterface.ORIENTATION_ROTATE_90 -> 90
            ExifInterface.ORIENTATION_ROTATE_180 -> 180
            ExifInterface.ORIENTATION_ROTATE_270 -> 270
            else -> 0
        }
    } catch (_: IOException) {
        0
    }
}
