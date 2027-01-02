// SPDX-License-Identifier: GPL-3.0-or-later
package dev.dawnt.nivela.watch

import android.content.Context
import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

private const val FACE = "com.dawnt.nivela.face"

/**
 * El aro, y cómo ponerlo. Sin botón a propósito: Wear OS solo deja que una app cambie la esfera con Watch Face Push
 * (Wear OS 6, una sola vez y con las esferas que instala ella misma), y `app/face` se instala aparte.
 */
@Composable
fun FacePage(reading: Reading, nowMs: Long) = Round { face ->
    val context = LocalContext.current
    val installed = remember { context.hasFace() }
    val stale = reading.stale(nowMs)
    val ring by produceState<ImageBitmap?>(null, reading, stale) {
        value = withContext(Dispatchers.Default) { Ring(context).draw(reading, stale, dim = false).asImageBitmap() }
    }
    Column(
        Modifier.fillMaxSize().padding(top = face.of(34), bottom = face.of(40)),
        verticalArrangement = Arrangement.spacedBy(face.of(8)), horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Box(Modifier.size(face.of(224)), Alignment.TopCenter) {
            ring?.let { Image(it, stringResource(R.string.source_ring), Modifier.fillMaxSize()) }
            // La hora la pone la esfera: aquí va en el mismo sitio, a la misma escala
            Words(
                clockText(nowMs, short = true).substringBefore('\u00A0'),
                Type.number.copy(fontWeight = FontWeight.SemiBold, fontSize = with(LocalDensity.current) { face.of(56).toSp() }),
                Palette.ink, Modifier.padding(top = face.of(54)),
            )
        }
        Words(stringResource(R.string.source_ring), Type.title, Palette.ink)
        Words(
            stringResource(if (installed) R.string.face_how else R.string.face_missing), Type.body, Palette.muted,
            Modifier.widthIn(max = face.of(330)), lines = 3,
        )
    }
}

private fun Context.hasFace() = runCatching { packageManager.getPackageInfo(FACE, 0) }.isSuccess
