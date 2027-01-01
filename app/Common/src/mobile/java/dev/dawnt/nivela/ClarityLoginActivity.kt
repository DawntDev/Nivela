// SPDX-License-Identifier: GPL-3.0-or-later
package dev.dawnt.nivela

import android.annotation.SuppressLint
import android.graphics.Bitmap
import android.net.Uri
import android.os.Bundle
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.WindowManager
import android.webkit.CookieManager
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebSettings
import android.webkit.WebStorage
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.background
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.systemBarsPadding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.lifecycleScope
import dev.dawnt.nivela.data.ThemeChoice
import dev.dawnt.nivela.ui.NivelaTheme
import dev.dawnt.nivela.ui.NivelaType
import dev.dawnt.nivela.ui.RoundButton
import dev.dawnt.nivela.ui.Text
import dev.dawnt.nivela.ui.WideButton
import kotlinx.coroutines.launch
import tk.glucodata.R

/** El esquema con el que la página de Dexcom devuelve a la app cuando la persona ya entró. */
private const val CALLBACK = "dexcomg7"

/** Solo páginas de Dexcom: la contraseña no puede escribirse en otro sitio. */
internal fun isDexcomPage(uri: Uri): Boolean {
    val host = uri.host?.lowercase() ?: return false
    return uri.scheme == "https" && uri.userInfo == null && (uri.port == -1 || uri.port == 443) &&
        listOf("dexcom.com", "dexcom.eu").any { host == it || host.endsWith(".$it") }
}

/**
 * La página de Dexcom donde la persona entra con su cuenta. Nivela no ve la contraseña: espera la dirección a la que
 * la página vuelve y con ella el núcleo pide los permisos.
 */
class ClarityLoginActivity : ComponentActivity() {
    private val graph by lazy { Nivela.of(this) }
    private var web: WebView? = null
    private var step by mutableStateOf(Step.Opening)
    private var host by mutableStateOf("dexcom.com")

    private enum class Step { Opening, Page, Finishing, Failed }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        // Ni capturas ni miniatura en recientes mientras se escribe la contraseña
        window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        setContent {
            val dark = when (graph.settings.settings.value.theme) {
                ThemeChoice.System -> isSystemInDarkTheme()
                ThemeChoice.Electric -> false
                ThemeChoice.Midnight -> true
            }
            NivelaTheme(dark) { Content() }
        }
        begin()
    }

    private fun begin() {
        step = Step.Opening
        lifecycleScope.launch {
            val url = graph.clarity.beginLogin()
            if (url == null) step = Step.Failed else {
                step = Step.Page
                page().loadUrl(url)
            }
        }
    }

    @Composable
    private fun Content() {
        val colors = NivelaTheme.colors
        BackHandler(step == Step.Page) { web?.takeIf { it.canGoBack() }?.goBack() ?: finish() }
        Column(Modifier.fillMaxSize().background(colors.surface).systemBarsPadding().imePadding()) {
            Row(Modifier.fillMaxWidth().padding(start = 20.dp, end = 12.dp, top = 8.dp, bottom = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text(stringResource(R.string.nivela_clarity_sign_in_title), NivelaType.label, colors.ink)
                    Text(host, NivelaType.small, colors.muted, maxLines = 1)
                }
                RoundButton(R.drawable.nivela_ic_close, stringResource(R.string.nivela_close), colors.ink, ::finish)
            }
            if (step == Step.Page) AndroidView({ page() }, Modifier.weight(1f).fillMaxWidth())
            else Box(Modifier.weight(1f).fillMaxWidth().padding(24.dp), Alignment.Center) {
                Column(verticalArrangement = Arrangement.spacedBy(16.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                    val text = when (step) {
                        Step.Finishing -> R.string.nivela_clarity_finishing
                        Step.Failed -> R.string.nivela_clarity_page_failed
                        else -> R.string.nivela_clarity_opening
                    }
                    Text(stringResource(text), NivelaType.body, colors.ink, Modifier.semantics { liveRegion = LiveRegionMode.Polite })
                    if (step == Step.Failed) WideButton(stringResource(R.string.nivela_retry), ::begin)
                }
            }
        }
    }

    // La página de Dexcom no funciona sin JavaScript, y aquí solo se abren las suyas
    @SuppressLint("SetJavaScriptEnabled")
    private fun page(): WebView = web ?: WebView(this).apply {
        layoutParams = android.view.ViewGroup.LayoutParams(MATCH_PARENT, MATCH_PARENT)
        settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = true
            allowFileAccess = false
            allowContentAccess = false
            mixedContentMode = WebSettings.MIXED_CONTENT_NEVER_ALLOW
            cacheMode = WebSettings.LOAD_NO_CACHE
        }
        webViewClient = object : WebViewClient() {
            override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean = when {
                !request.isForMainFrame -> false
                request.url.scheme == CALLBACK -> true.also { complete(request.url) }
                else -> !isDexcomPage(request.url)
            }

            override fun onPageStarted(view: WebView, url: String, favicon: Bitmap?) {
                val uri = Uri.parse(url)
                // Android no siempre pregunta antes de seguir una redirección
                if (uri.scheme == CALLBACK) {
                    view.stopLoading()
                    complete(uri)
                } else if (uri.host != null) host = uri.host.orEmpty()
            }

            override fun onReceivedError(view: WebView, request: WebResourceRequest, error: WebResourceError) {
                if (request.isForMainFrame && request.url.scheme != CALLBACK && step == Step.Page) fail()
            }
        }
    }.also { web = it }

    private fun fail() {
        close()
        step = Step.Failed
    }

    private fun complete(callback: Uri) {
        if (step != Step.Page) return
        step = Step.Finishing
        close()
        // Si sale mal, la hoja de Clarity dice por qué
        lifecycleScope.launch {
            graph.clarity.finishLogin(callback.toString())
            finish()
        }
    }

    /** La sesión de Dexcom no se queda en el navegador de la app. */
    private fun close() {
        val page = web ?: return
        web = null
        page.stopLoading()
        page.post(page::destroy)
        CookieManager.getInstance().removeAllCookies(null)
        WebStorage.getInstance().deleteAllData()
    }

    override fun onDestroy() {
        close()
        super.onDestroy()
    }
}
