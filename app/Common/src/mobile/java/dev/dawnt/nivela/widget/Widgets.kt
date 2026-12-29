// SPDX-License-Identifier: GPL-3.0-or-later
package dev.dawnt.nivela.widget

import android.app.PendingIntent
import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProvider
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.RectF
import android.os.Bundle
import android.os.SystemClock
import android.view.View
import android.widget.RemoteViews
import androidx.compose.ui.graphics.toArgb
import androidx.core.app.PendingIntentCompat
import dev.dawnt.nivela.Nivela
import dev.dawnt.nivela.NivelaDashboardActivity
import dev.dawnt.nivela.data.GlucoseSnapshot
import dev.dawnt.nivela.data.Settings
import dev.dawnt.nivela.domain.Trend
import dev.dawnt.nivela.domain.formatDelta
import dev.dawnt.nivela.domain.formatGlucose
import dev.dawnt.nivela.domain.isStale
import dev.dawnt.nivela.ui.DashboardState
import dev.dawnt.nivela.ui.HeroState
import dev.dawnt.nivela.ui.MiniChart
import dev.dawnt.nivela.ui.colorsFor
import dev.dawnt.nivela.ui.dashboardState
import dev.dawnt.nivela.ui.isDark
import dev.dawnt.nivela.ui.label
import dev.dawnt.nivela.ui.trendBitmap
import kotlin.math.roundToInt
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import tk.glucodata.R

/** Lo común a los dos: pintar al colocarlos y al cambiar de tamaño. Con cada lectura los pinta [Widgets]. */
sealed class NivelaWidget : AppWidgetProvider() {
    override fun onUpdate(context: Context, manager: AppWidgetManager, ids: IntArray) = repaint(context)
    override fun onAppWidgetOptionsChanged(context: Context, manager: AppWidgetManager, id: Int, options: Bundle?) = repaint(context)
    override fun onDisabled(context: Context) = Nivela.of(context).widgets.refreshPlaced()

    private fun repaint(context: Context) {
        val graph = Nivela.of(context)
        // La primera lectura del motor tarda un instante; sin esto Android podría cerrar el proceso antes
        val result = goAsync()
        graph.scope.launch {
            try {
                graph.widgets.paintNow()
            } finally {
                result?.finish()
            }
        }
    }
}

/** 2×1: la cifra, la flecha, el cambio y hace cuánto. */
class CompactWidget : NivelaWidget()

/** 4×2: lo mismo y la curva de 3 h. */
class CurveWidget : NivelaWidget()

/** Mantiene al día los widgets colocados. Sin ninguno en la pantalla de inicio no hace nada. */
class Widgets(
    private val context: Context,
    scope: CoroutineScope,
    private val snapshots: StateFlow<GlucoseSnapshot?>,
    private val settings: StateFlow<Settings>,
    private val clock: () -> Long = System::currentTimeMillis,
) {
    private val manager: AppWidgetManager? = AppWidgetManager.getInstance(context)
    private val placed = MutableStateFlow(false)
    private val chart = MiniChart(context)

    init {
        refreshPlaced()
        // El tictac solo sirve para notar que la lectura se quedó vieja: la antigüedad corre sola en el widget
        val stale = flow {
            while (true) {
                emit(isStale(snapshots.value?.readings?.lastOrNull(), clock()))
                delay(60_000)
            }
        }.distinctUntilChanged()
        scope.launch {
            placed.collectLatest { on ->
                if (on) combine(snapshots, settings, stale) { snapshot, settings, _ -> snapshot to settings }
                    .collect { (snapshot, settings) -> if (snapshot != null) paint(snapshot, settings) }
            }
        }
    }

    private fun ids(widget: Class<out NivelaWidget>): IntArray = manager?.getAppWidgetIds(ComponentName(context, widget)) ?: IntArray(0)

    fun refreshPlaced() {
        placed.value = ids(CompactWidget::class.java).isNotEmpty() || ids(CurveWidget::class.java).isNotEmpty()
    }

    suspend fun paintNow() {
        refreshPlaced()
        val snapshot = withTimeoutOrNull(5_000) { snapshots.first { it != null } }
        paint(snapshot, settings.value)
    }

    private fun paint(snapshot: GlucoseSnapshot?, settings: Settings) {
        val manager = manager ?: return
        val state = dashboardState(snapshot, clock(), 3, settings.range)
        for (id in ids(CompactWidget::class.java)) manager.updateAppWidget(id, views(R.layout.nivela_widget_compact, state, settings))
        for (id in ids(CurveWidget::class.java)) manager.updateAppWidget(
            id, views(R.layout.nivela_widget_curve, state, settings).apply { curve(this, state, settings, manager.getAppWidgetOptions(id)) },
        )
    }

    private fun DashboardState.colors(settings: Settings) = colorsFor(settings.theme.isDark(context)).hero(if (latest == null) HeroState.Ok else hero)

    private fun views(layout: Int, state: DashboardState, settings: Settings): RemoteViews {
        val colors = state.colors(settings)
        val ink = colors.ink.toArgb()
        val soft = colors.soft.toArgb()
        val latest = state.latest
        val value = latest?.let { formatGlucose(it.mgdl, state.unit) } ?: "--"
        val moving = latest != null && !state.stale && state.trend != Trend.None
        return RemoteViews(context.packageName, layout).apply {
            setInt(android.R.id.background, "setColorFilter", colors.background.toArgb())
            setTextViewText(R.id.nivela_widget_value, value)
            setTextColor(R.id.nivela_widget_value, if (state.stale && latest != null) soft else ink)
            setViewVisibility(R.id.nivela_widget_arrow, if (moving) View.VISIBLE else View.GONE)
            if (moving) setImageViewBitmap(R.id.nivela_widget_arrow, trendBitmap(context, state.trend, colors.ink, px(24f)))
            setTextViewText(
                R.id.nivela_widget_change,
                when {
                    latest == null -> context.getString(R.string.nivela_no_data)
                    state.stale -> context.getString(R.string.nivela_stale)
                    // La unidad no cabe en el pequeño y quien lo usa ya la conoce
                    else -> state.delta?.let { formatDelta(it, state.unit) ?: "±0" }?.substringBefore(' ').orEmpty()
                },
            )
            setTextColor(R.id.nivela_widget_change, ink)
            // En el pequeño, «dato antiguo» no deja sitio a la hora: lo dicen el gris y la antigüedad
            setViewVisibility(R.id.nivela_widget_change, if (latest != null && state.stale && layout == R.layout.nivela_widget_compact) View.GONE else View.VISIBLE)
            // Un cronómetro y no un texto: sigue contando aunque Android cierre la app, y así nunca hace pasar
            // por reciente una lectura vieja
            setViewVisibility(R.id.nivela_widget_age, if (latest == null) View.GONE else View.VISIBLE)
            if (latest != null) setChronometer(R.id.nivela_widget_age, SystemClock.elapsedRealtime() - (clock() - latest.timeMs), context.getString(R.string.nivela_widget_age), true)
            setTextColor(R.id.nivela_widget_age, soft)
            val spoken = if (latest == null) context.getString(R.string.nivela_waiting)
            else listOfNotNull(context.getString(R.string.nivela_reading_a11y, value, state.unit.label), if (moving) context.getString(state.trend.label) else null, if (state.stale) context.getString(R.string.nivela_stale).lowercase() else null).joinToString(", ")
            setContentDescription(R.id.nivela_widget_value, spoken)
            setOnClickPendingIntent(R.id.nivela_widget, open())
        }
    }

    private fun curve(views: RemoteViews, state: DashboardState, settings: Settings, options: Bundle?) {
        // Con el teléfono de pie, Android da el ancho mínimo y el alto máximo
        val width = (options?.getInt(AppWidgetManager.OPTION_APPWIDGET_MIN_WIDTH) ?: 0).takeIf { it > 0 } ?: 300
        val height = (options?.getInt(AppWidgetManager.OPTION_APPWIDGET_MAX_HEIGHT) ?: 0).takeIf { it > 0 } ?: 130
        val bitmap = Bitmap.createBitmap(px((width - 28f).coerceIn(140f, 600f)), px((height - 70f).coerceIn(40f, 300f)), Bitmap.Config.ARGB_8888)
        chart.draw(
            Canvas(bitmap), RectF(0f, 0f, bitmap.width.toFloat(), bitmap.height.toFloat()), state.readings, state.unit, settings.range,
            state.colors(settings), context.resources.displayMetrics.density,
        )
        views.setImageViewBitmap(R.id.nivela_widget_chart, bitmap)
        views.setTextViewText(R.id.nivela_widget_unit, state.unit.label)
        views.setTextColor(R.id.nivela_widget_unit, state.colors(settings).soft.toArgb())
    }

    private fun px(dp: Float) = (dp * context.resources.displayMetrics.density).roundToInt()

    private fun open() = PendingIntentCompat.getActivity(
        context, 4, Intent(context, NivelaDashboardActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK), PendingIntent.FLAG_UPDATE_CURRENT, false,
    )
}
