package com.ipvio.stream

import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.widget.FrameLayout
import android.webkit.RenderProcessGoneDetail
import android.webkit.ConsoleMessage
import android.media.MediaCodecList
import android.net.http.SslError
import android.os.Build
import android.webkit.SslErrorHandler
import android.webkit.WebChromeClient
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.ui.Alignment
import androidx.compose.ui.unit.dp
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.window.DialogWindowProvider
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext

/** Diagnose lines about the WebView version and the video decoders (T-032: sound plays, picture stays black). */
private suspend fun reportDeviceForTrailer() = withContext(Dispatchers.Default) {
    runCatching {
        val ver = if (Build.VERSION.SDK_INT >= 26) android.webkit.WebView.getCurrentWebViewPackage()?.let { "${it.packageName} ${it.versionName}" } else null
        Diag.report("Trailer: WebView ${ver ?: "unknown"}, Android ${Build.VERSION.SDK_INT}")
    }
    runCatching {
        val dec = MediaCodecList(MediaCodecList.REGULAR_CODECS).codecInfos.filter { !it.isEncoder }
            .map { TrailerLogic.Decoder(it.name, it.supportedTypes.toList()) }
        Diag.report(TrailerLogic.decoderLine(dec))
    }
}

/** Seconds a way gets to report "playing" before the next way is tried (T-032). */
private const val ATTEMPT_MS = 10_000L

/**
 * Trailer inside the app (#15). Full screen; Back or the dialog close ends it and destroys the WebView, so no sound
 * keeps playing. Only the embed page is shown: navigation of the main frame is blocked.
 *
 * Try Filmweb and then the embedded players. The external button is always an explicit choice.
 */
@Composable
fun TrailerDialog(
    item: Item, year: Int?, key: String?, trailerLang: String?,
    onClose: () -> Unit, onOpenExternal: () -> Unit,
) {
    var filmwebMedia by remember(item.id) { mutableStateOf<String?>(null) }
    var lookupDone by remember(item.id) { mutableStateOf(false) }
    var attempt by remember(item.id) { mutableStateOf(0) }
    LaunchedEffect(item.id) {
        filmwebMedia = FilmwebCatalog.trailer(item, year)
        lookupDone = true
    }
    val ui = Lang.code()
    val lang = TrailerLogic.langParams(ui, TrailerLogic.wantCaptions(trailerLang, ui))
    val ways = remember(filmwebMedia, key, lang) {
        TrailerLogic.playbackAttempts(filmwebMedia, key, lang = lang)
    }
    val way = ways.getOrNull(attempt)?.takeIf { lookupDone }
    val playing = remember(item.id, way) { mutableStateOf(false) }
    val external = {
        onOpenExternal()
        onClose()
    }
    Dialog(
        onDismissRequest = onClose,
        properties = DialogProperties(usePlatformDefaultWidth = false, decorFitsSystemWindows = false),
    ) {
        // On Android TV the remote only reaches Compose views that have focus: the WebView must not take it,
        // and the "Im YouTube öffnen" button gets focus when the dialog opens (19 Nov feedback: button not clickable)
        val buttonFocus = remember { FocusRequester() }
        LaunchedEffect(item.id) { delay(200); runCatching { buttonFocus.requestFocus() } }
        LaunchedEffect(Unit) { reportDeviceForTrailer() }
        // Only an explicit press of the external button may leave the application.
        LaunchedEffect(lookupDone, way) {
            if (!lookupDone) return@LaunchedEffect
            if (way == null) return@LaunchedEffect
            delay(if (way.filmweb) TrailerLogic.FILMWEB_PLAYBACK_WAIT_MS else ATTEMPT_MS)
            if (!playing.value) {
                Diag.report(if (way.filmweb) "Trailer: Filmweb timed out" else "Trailer: way ${attempt + 1} no playback after 10 s")
                attempt++
            }
        }
        // On TV a WebView drawn inside AndroidView can report playback but show a black picture.
        // Use a native layer below the dialog controls, just as we do for the automatic preview.
        val window = (LocalView.current.parent as? DialogWindowProvider)?.window
        val content = window?.findViewById<FrameLayout>(android.R.id.content)
        Box(Modifier.fillMaxSize().background(if (way == null || content == null) Color.Black else Color.Transparent)) {
            if (!lookupDone) Spinner(Accent2, Modifier.align(Alignment.Center).size(48.dp))
            if (lookupDone && (way == null || content == null)) Text("Keine Treffer", modifier = Modifier.align(Alignment.Center), color = Color.White)
            // Every way gets a new WebView; the old one is destroyed.
            if (way != null && content != null) androidx.compose.runtime.key(way) {
                val n = attempt
                val source = if (way.filmweb) "Filmweb" else "YouTube way ${n + 1}"
                DisposableEffect(content) {
                    var rendererGone = false
                    val player = WebView(content.context).apply {
                        isFocusable = false
                        isFocusableInTouchMode = false
                        setBackgroundColor(android.graphics.Color.BLACK)
                        settings.javaScriptEnabled = true
                        settings.domStorageEnabled = true
                        settings.mediaPlaybackRequiresUserGesture = false
                        webViewClient = object : WebViewClient() {
                            override fun onRenderProcessGone(view: WebView, detail: RenderProcessGoneDetail): Boolean {
                                rendererGone = true
                                content.removeView(view)
                                view.destroy()
                                if (attempt == n) attempt = ways.size
                                return true
                            }
                            override fun shouldOverrideUrlLoading(view: WebView?, request: WebResourceRequest?): Boolean =
                                request?.isForMainFrame != false
                            // Diagnostics for the black-picture trailers (T-032): codes only, no addresses
                            override fun onReceivedError(view: WebView?, request: WebResourceRequest?, error: WebResourceError?) {
                                Diag.report("Trailer: WebView error ${error?.errorCode} (main page=${request?.isForMainFrame != false})")
                            }
                            // Same behaviour as the default (connection is refused); only reports the reason
                            override fun onReceivedSslError(view: WebView?, handler: SslErrorHandler?, error: SslError?) {
                                Diag.report("Trailer: SSL error ${error?.primaryError}")
                                handler?.cancel()
                            }
                            override fun onReceivedHttpError(view: WebView?, request: WebResourceRequest?, errorResponse: WebResourceResponse?) {
                                Diag.report("Trailer: HTTP ${errorResponse?.statusCode} (main page=${request?.isForMainFrame == true})")
                            }
                        }
                        // Player errors/states of the embed page; only lines of TrailerLogic.diagLine are written down
                        webChromeClient = object : WebChromeClient() {
                            override fun onConsoleMessage(m: ConsoleMessage?): Boolean {
                                val msg = m?.message()
                                TrailerLogic.diagLine(msg)?.let { Diag.report("$it ($source)") }
                                if (TrailerLogic.isPlaying(msg)) playing.value = true
                                when {
                                    way.filmweb && TrailerLogic.isFilmwebError(msg) -> if (attempt == n) attempt++
                                    TrailerLogic.isVideoBlocked(TrailerLogic.playerError(msg)) -> if (attempt == n) attempt = ways.size
                                    TrailerLogic.isEnded(msg) -> onClose()
                                }
                                return true
                            }
                        }
                        Diag.report("Trailer: $source started")
                    }
                    content.addView(player, 0, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT))
                    player.loadDataWithBaseURL(way.baseUrl, way.html, "text/html", "utf-8", null)
                    onDispose {
                        if (!rendererGone) {
                            content.removeView(player)
                            player.stopLoading()
                            player.destroy()
                        }
                    }
                }
            }
            // Fallback (19 Nov feedback: black picture, no sound on some titles): the same trailer in YouTube
            PillButton(Lang.tr("Im YouTube öffnen"), modifier = Modifier.align(Alignment.TopEnd).padding(24.dp).focusRequester(buttonFocus), light = true) { external() }
        }
    }
}
