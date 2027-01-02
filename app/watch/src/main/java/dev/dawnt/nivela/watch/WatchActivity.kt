// SPDX-License-Identifier: GPL-3.0-or-later
package dev.dawnt.nivela.watch

import android.Manifest
import android.app.Activity
import android.os.Build
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.ColorFilter
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.withStyle
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.wear.compose.foundation.pager.HorizontalPager
import androidx.wear.compose.foundation.pager.VerticalPager
import androidx.wear.compose.foundation.pager.rememberPagerState
import androidx.wear.compose.material3.AppScaffold
import androidx.wear.compose.material3.HorizontalPagerScaffold
import androidx.wear.compose.material3.MaterialTheme
import androidx.wear.compose.material3.VerticalPagerScaffold
import kotlinx.coroutines.launch

/** La cifra; al bajar, la gráfica, el día y la esfera; a la derecha, registrar. */
class WatchActivity : ComponentActivity() {
    private val askNotifications = registerForActivityResult(ActivityResultContracts.RequestPermission()) { }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val store = Store.of(this)
        setContent {
            val reading by store.reading.collectAsStateWithLifecycle()
            val logged by store.logged.collectAsStateWithLifecycle()
            val ringWorn by store.ringWorn.collectAsStateWithLifecycle()
            LaunchedEffect(Unit) { catchUp(this@WatchActivity) }
            val now = rememberNow(reading)
            MaterialTheme { AppScaffold(timeText = {}) { Pages(reading, logged, ringWorn, now) } }
        }
        // Sin este permiso una alarma no puede ni vibrar
        if (savedInstanceState == null && Build.VERSION.SDK_INT >= 33) askNotifications.launch(Manifest.permission.POST_NOTIFICATIONS)
    }
}

/** De arriba abajo, la cifra, la gráfica, el día y, si no está puesta, la esfera. Al deslizar de derecha a izquierda, lo que se puede registrar. */
@Composable
private fun Pages(reading: Reading?, logged: List<Logged>, ringWorn: Boolean, nowMs: Long) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val sides = rememberPagerState { 2 }
    var at by remember { mutableIntStateOf(0) }
    val log = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) {
        // Ya registrado, se vuelve a la cifra; si solo se echó atrás, al menú
        if (it.resultCode == Activity.RESULT_OK) scope.launch { sides.scrollToPage(0) }
    }
    BackHandler(sides.currentPage == 1) { scope.launch { sides.animateScrollToPage(0) } }
    HorizontalPagerScaffold(sides) {
        HorizontalPager(sides) { side ->
            if (side == 1) LogMenu { log.launch(LogActivity.of(context, it)) }
            else if (reading == null) NoData()
            else {
                val day = reading.day
                val count = 2 + (if (day == null) 0 else 1) + (if (ringWorn) 0 else 1)
                // Los puntos del borde se cierran con un error si cambia el número de páginas: con otro número, páginas nuevas
                key(count) {
                    val pages = rememberPagerState(at.coerceAtMost(count - 1)) { count }
                    LaunchedEffect(pages) { snapshotFlow { pages.currentPage }.collect { at = it } }
                    VerticalPagerScaffold(pages) {
                        VerticalPager(pages) { page ->
                            when {
                                page == 0 -> NowPage(reading, nowMs)
                                page == 1 -> ChartPage(reading, logged, nowMs)
                                page == 2 && day != null -> TodayPage(reading, day, nowMs)
                                else -> FacePage(reading, nowMs)
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun NoData() = Round { face ->
    Column(
        Modifier.padding(horizontal = face.of(64)),
        verticalArrangement = Arrangement.spacedBy(face.of(14), Alignment.CenterVertically),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Image(painterResource(R.drawable.nivela_ic_phone), null, Modifier.size(face.of(64)), colorFilter = ColorFilter.tint(Palette.muted))
        Words(stringResource(R.string.no_data), Type.title, Palette.ink)
        Words(stringResource(R.string.no_data_detail), Type.body, Palette.muted, lines = 3)
    }
}

@Composable
private fun NowPage(reading: Reading, nowMs: Long) = Round { face ->
    val stale = reading.stale(nowMs)
    val (ink, soft) = if (stale) Palette.old to Palette.muted else Palette.hero(reading.zone)
    val number by animateColorAsState(ink, tween(600, easing = Motion.EaseInOut), label = "number")
    val chars = formatGlucose(reading.mgdl, reading.unit).length.coerceAtLeast(3)
    val spoken = stringResource(R.string.reading_a11y, formatGlucose(reading.mgdl, reading.unit), reading.unit.label)
    Column(
        Modifier.fillMaxSize().padding(top = face.of(44), bottom = face.of(62)),
        verticalArrangement = Arrangement.SpaceBetween,
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Words(clockText(nowMs, short = true), Type.body, Palette.muted)
        Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(face.of(22))) {
            // Con décimas, la cifra ocupa más: que no toque el borde
            Count(reading.mgdl, reading.unit, face.of(minOf(208, 660 / chars)), number, Modifier.clearAndSetSemantics { contentDescription = spoken })
            if (!stale) Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(face.of(14))) {
                if (reading.trend != Trend.None) Arrow(reading.trend, ink, face.of(52))
                Words(deltaText(reading.delta, reading.unit), Type.title, soft)
            }
        }
        val state = stringResource(if (stale) R.string.old_reading else reading.zone.label)
        val age = ageText(reading.atMs, nowMs)
        Words(
            buildAnnotatedString {
                withStyle(SpanStyle(if (stale) Palette.muted else Palette.zone(reading.zone), fontWeight = FontWeight.SemiBold)) { append(state) }
                append("  $age")
            },
            Type.body, Palette.muted, Modifier.widthIn(max = face.of(350)),
        )
    }
}
