// SPDX-License-Identifier: GPL-3.0-or-later
package dev.dawnt.nivela.watch

import android.app.PendingIntent
import android.content.Intent
import android.graphics.drawable.Icon
import androidx.wear.watchface.complications.data.ComplicationData
import androidx.wear.watchface.complications.data.ComplicationType
import androidx.wear.watchface.complications.data.MonochromaticImage
import androidx.wear.watchface.complications.data.PlainComplicationText
import androidx.wear.watchface.complications.data.ShortTextComplicationData
import androidx.wear.watchface.complications.data.SmallImage
import androidx.wear.watchface.complications.data.SmallImageComplicationData
import androidx.wear.watchface.complications.data.SmallImageType
import androidx.wear.watchface.complications.datasource.ComplicationDataTimeline
import androidx.wear.watchface.complications.datasource.ComplicationRequest
import androidx.wear.watchface.complications.datasource.SuspendingTimelineComplicationDataSourceService
import androidx.wear.watchface.complications.datasource.TimeInterval
import androidx.wear.watchface.complications.datasource.TimelineEntry
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.time.Instant

/** Lo que Nivela enseña en una esfera. Caduca solo: pasados 15 minutos sin lecturas, la cifra se quita aunque nadie avise. */
abstract class GlucoseSource : SuspendingTimelineComplicationDataSourceService() {
    abstract fun data(reading: Reading?, stale: Boolean): ComplicationData?

    /** Fuera del hilo de la pantalla: dibujar el aro tarda, y si la app está abierta se notaría con cada lectura. */
    override suspend fun onComplicationRequest(request: ComplicationRequest): ComplicationDataTimeline? = withContext(Dispatchers.Default) { timeline() }

    private fun timeline(): ComplicationDataTimeline? {
        val reading = Store.of(this).reading.value
        val old = data(reading, stale = true) ?: return null
        val entries = if (reading == null || reading.stale(System.currentTimeMillis())) emptyList() else listOfNotNull(
            data(reading, stale = false)?.let {
                TimelineEntry(TimeInterval(Instant.ofEpochMilli(reading.atMs - 60_000), Instant.ofEpochMilli(reading.atMs + STALE_MS)), it)
            },
        )
        return ComplicationDataTimeline(old, entries)
    }

    /** En el editor de esferas, antes de elegirla. */
    override fun getPreviewData(type: ComplicationType): ComplicationData? = data(SAMPLE, stale = false)

    protected fun spoken(reading: Reading?, stale: Boolean) = PlainComplicationText.Builder(
        if (reading == null || stale) getString(R.string.no_data_short)
        else getString(R.string.reading_a11y, formatGlucose(reading.mgdl, reading.unit), reading.unit.label) + ", " + getString(reading.zone.label),
    ).build()

    protected fun open(): PendingIntent =
        PendingIntent.getActivity(this, 0, Intent(this, WatchActivity::class.java), PendingIntent.FLAG_IMMUTABLE)

    private companion object {
        val SAMPLE = Reading(
            System.currentTimeMillis(), 118.0, 2.0, Trend.Flat, GlucoseUnit.MgDl, 70, 180,
            (-690..0 step 5).map { Point(it, (if (it in -460..-380) 64 else if (it in -130..-90) 196 else 118)) }, emptyList(),
        )
    }
}

/** El aro entero, para la esfera de Nivela (app/face). */
class RingSource : GlucoseSource() {
    override fun onComplicationActivated(complicationInstanceId: Int, type: ComplicationType) = Store.of(this).wear(complicationInstanceId, on = true)

    override fun onComplicationDeactivated(complicationInstanceId: Int) = Store.of(this).wear(complicationInstanceId, on = false)

    override suspend fun onComplicationRequest(request: ComplicationRequest): ComplicationDataTimeline? {
        // Tras actualizar la app nadie vuelve a decir que la esfera ya estaba puesta: pedir el aro también cuenta
        Store.of(this).wear(request.complicationInstanceId, on = true)
        FaceUpdates.planAging(this, Store.of(this).reading.value)
        return super.onComplicationRequest(request)
    }

    override fun data(reading: Reading?, stale: Boolean): ComplicationData {
        val ring = Ring(this)
        val image = SmallImage.Builder(Icon.createWithBitmap(ring.draw(reading, stale, dim = false)), SmallImageType.PHOTO)
            .setAmbientImage(Icon.createWithBitmap(ring.draw(reading, stale, dim = true))).build()
        return SmallImageComplicationData.Builder(image, spoken(reading, stale)).setTapAction(open()).build()
    }
}

/** La cifra con su flecha, para cualquier otra esfera. */
class NumberSource : GlucoseSource() {
    override fun data(reading: Reading?, stale: Boolean): ComplicationData {
        val text = if (reading == null || stale) "--" else formatGlucose(reading.mgdl, reading.unit) + arrowOf(reading.trend)
        return ShortTextComplicationData.Builder(PlainComplicationText.Builder(text).build(), spoken(reading, stale))
            .setMonochromaticImage(MonochromaticImage.Builder(Icon.createWithResource(this, R.drawable.nivela_ic_notification)).build())
            .setTapAction(open()).build()
    }

    private fun arrowOf(trend: Trend) = when (trend) {
        Trend.DoubleUp, Trend.Up -> "↑"
        Trend.SlightUp -> "↗"
        Trend.Flat -> "→"
        Trend.SlightDown -> "↘"
        Trend.Down, Trend.DoubleDown -> "↓"
        Trend.None -> ""
    }
}
