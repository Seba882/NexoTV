package com.ipvio.stream

import android.content.Context
import android.content.ContextWrapper
import android.os.Handler
import android.os.Looper
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.webkit.ConsoleMessage
import android.webkit.RenderProcessGoneDetail
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.FrameLayout
import androidx.compose.foundation.layout.Spacer
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.composed
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.ClipOp
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.clipRect
import androidx.compose.ui.layout.boundsInRoot
import androidx.compose.ui.layout.boundsInWindow
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionInRoot
import androidx.compose.ui.platform.LocalContext
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import kotlinx.coroutines.delay

/** Time a way gets to report "playing" before the next way is tried (same rule as the trailer dialog, T-032). */
private const val PREVIEW_ATTEMPT_MS = 10_000L

/** After "playing", wait a moment before the hole opens: YouTube may still show a spinner or pause symbol. */
private const val REVEAL_DELAY_MS = 800L

/**
 * The WebView is taller than the visible place: the 16:9 video fills the place and YouTube's own overlays (title bar at
 * the top, logo and "More videos" at the bottom) lie in the extra space above and below, which the page covers.
 */
private const val EXTRA_HEIGHT = 0.6f

internal fun activityOf(c: Context): MainActivity? =
    generateSequence(c) { (it as? ContextWrapper)?.baseContext }.filterIsInstance<MainActivity>().firstOrNull()

/** Place of the trailer (root coordinates) while it plays under the page; backgrounds leave it out. */
object TrailerHole {
    var rect by mutableStateOf<Rect?>(null)
        private set

    private var owner: TrailerLogic.PreviewPage? = null
    internal fun shown(page: TrailerLogic.PreviewPage) = owner === page && rect != null

    internal fun update(page: TrailerLogic.PreviewPage, bounds: Rect?) {
        if (bounds == null && owner !== page) return
        owner = page.takeIf { bounds != null }
        rect = bounds
    }
}

/** One underlay per activity. Changing focus unloads the media and keeps the empty WebView for the next preview. */
internal class TrailerPreviewHost {
    private var view: WebView? = null
    private var active: TrailerLogic.PreviewPage? = null
    private var onRendererGone: (() -> Unit)? = null
    private var sequence = 0L
    private val handler = Handler(Looper.getMainLooper())
    private val releaseIdle = Runnable { releaseIfIdle() }

    private var previewLayout: FrameLayout.LayoutParams? = null
    var expanded by mutableStateOf(false)
        private set

    fun newPage(itemId: String) = TrailerLogic.PreviewPage(++sequence, itemId)

    /** Raise the very same WebView. Reparenting or reloading it can reset the video decoder. */
    @android.annotation.SuppressLint("ClickableViewAccessibility")
    fun expand(itemId: String): Boolean {
        val page = active ?: return false
        val w = view ?: return false
        if (!page.canExpand(itemId, TrailerHole.shown(page)) || previewLayout == null) return false
        expanded = true
        w.layoutParams = FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
        w.translationZ = 1f
        w.evaluateJavascript("document.body.classList.add('expanded')", null)
        w.setOnTouchListener { _, event ->
            if (event.actionMasked == MotionEvent.ACTION_UP) collapse()
            true
        }
        return true
    }

    fun collapse() {
        if (!expanded) return
        expanded = false
        view?.apply {
            setOnTouchListener(null)
            translationZ = 0f
            previewLayout?.let { layoutParams = it }
            evaluateJavascript("document.body.classList.remove('expanded')", null)
        }
    }

    // Leave focus on the initiating button. Back is handled by the page's BackHandler.
    fun handleKey(event: KeyEvent): Boolean {
        if (!expanded) return false
        return when (event.keyCode) {
            KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER, KeyEvent.KEYCODE_NUMPAD_ENTER -> {
                if (event.action == KeyEvent.ACTION_UP && !event.isCanceled) collapse()
                true
            }
            KeyEvent.KEYCODE_DPAD_LEFT, KeyEvent.KEYCODE_DPAD_RIGHT, KeyEvent.KEYCODE_DPAD_UP,
            KeyEvent.KEYCODE_DPAD_DOWN, KeyEvent.KEYCODE_MENU, KeyEvent.KEYCODE_TAB -> true
            else -> false
        }
    }

    fun present(
        content: FrameLayout, lp: FrameLayout.LayoutParams, page: TrailerLogic.PreviewPage,
        way: TrailerLogic.Attempt, onUnavailable: () -> Unit, onMessage: (String) -> Unit,
    ) {
        val w = view ?: WebView(content.context).apply {
            isFocusable = false
            isFocusableInTouchMode = false
            descendantFocusability = ViewGroup.FOCUS_BLOCK_DESCENDANTS
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
            setBackgroundColor(android.graphics.Color.BLACK)
            settings.javaScriptEnabled = true
            settings.domStorageEnabled = true
            settings.mediaPlaybackRequiresUserGesture = false
            webViewClient = object : WebViewClient() {
                override fun shouldOverrideUrlLoading(view: WebView?, request: WebResourceRequest?): Boolean =
                    request?.isForMainFrame != false

                override fun onPageFinished(view: WebView, url: String) {
                    if (view !== this@TrailerPreviewHost.view) return
                    // Pause after blank navigation commits, outside the focus change. A new page may already own it.
                    if (active == null && url == "about:blank") view.onPause()
                    view.clearHistory()
                }

                override fun onRenderProcessGone(view: WebView, detail: RenderProcessGoneDetail): Boolean {
                    if (view === this@TrailerPreviewHost.view) {
                        val notify = onRendererGone
                        release()
                        notify?.invoke()
                    }
                    return true
                }
            }
            // Below Compose: TV devices may show only audio with the WebView inside the Compose surface.
            content.addView(this, 0, lp)
            view = this
        }
        if (active !== page) collapse()
        previewLayout = lp
        if (expanded) return
        val old = w.layoutParams as FrameLayout.LayoutParams
        if (old.width != lp.width || old.height != lp.height || old.leftMargin != lp.leftMargin || old.topMargin != lp.topMargin) {
            w.layoutParams = lp
        }
        if (active === page) return
        handler.removeCallbacks(releaseIdle)
        active?.let { TrailerHole.update(it, null) }
        active = page
        onRendererGone = onUnavailable
        w.webChromeClient = object : WebChromeClient() {
            override fun onConsoleMessage(m: ConsoleMessage?): Boolean {
                if (active === page) page.message(m?.message())?.let(onMessage)
                return true
            }
        }
        w.visibility = View.VISIBLE
        w.onResume()
        w.loadDataWithBaseURL(way.baseUrl, page.html(way), "text/html", "utf-8", null)
    }

    fun reveal(page: TrailerLogic.PreviewPage, bounds: Rect?) {
        if (active === page) TrailerHole.update(page, bounds)
    }

    fun stop(page: TrailerLogic.PreviewPage) {
        if (active !== page) return
        collapse()
        previewLayout = null
        TrailerHole.update(page, null)
        active = null
        onRendererGone = null
        view?.apply {
            webChromeClient = null
            visibility = View.INVISIBLE
            // Navigate immediately to silence both media types. This also supersedes any in-flight load.
            loadUrl("about:blank")
        }
        handler.postDelayed(releaseIdle, TrailerLogic.BROWSE_DELAY_MS + 1_000L)
    }

    fun keepForPreview(delayMs: Long) {
        if (view == null || active != null) return
        handler.removeCallbacks(releaseIdle)
        handler.postDelayed(releaseIdle, TrailerLogic.reuseWindowMs(delayMs))
    }

    fun releaseIfIdle() {
        if (active == null) release()
    }

    fun releaseUnderPressure() {
        val notify = onRendererGone
        release()
        notify?.invoke()
    }

    fun release() {
        // The renderer may already be gone. Do not send JavaScript to a dead WebView.
        expanded = false
        previewLayout = null
        handler.removeCallbacks(releaseIdle)
        active?.let { TrailerHole.update(it, null) }
        active = null
        onRendererGone = null
        view?.let {
            (it.parent as? ViewGroup)?.removeView(it)
            it.destroy()
        }
        view = null
    }
}

/** Background in [color] with a hole where the trailer plays under the page ([TrailerHole]). */
fun Modifier.holeBackground(color: Color): Modifier = composed {
    var origin by remember { mutableStateOf(Offset.Zero) }
    this.onGloballyPositioned { origin = it.positionInRoot() }
        .drawBehind {
            val h = TrailerHole.rect
            if (h == null) drawRect(color)
            else clipRect(h.left - origin.x, h.top - origin.y, h.right - origin.x, h.bottom - origin.y, ClipOp.Difference) { drawRect(color) }
        }
}

/** Anchor both gradients to the player. Wide trailers can end above the bottom of the 16:9 viewport. */
private fun Modifier.trailerEdgeFade(color: Color): Modifier = drawWithCache {
    val left = Brush.horizontalGradient(
        0f to color, .18f to color.copy(alpha = .93f), .52f to color.copy(alpha = .48f),
        .8f to color.copy(alpha = .10f), 1f to Color.Transparent, endX = size.width * .39f,
    )
    val bottom = Brush.verticalGradient(
        0f to Color.Transparent, .72f to Color.Transparent, .80f to color.copy(alpha = .12f),
        .84f to color.copy(alpha = .26f), .89f to color.copy(alpha = .81f),
        .94f to color.copy(alpha = .98f), 1f to color,
    )
    onDrawBehind {
        drawRect(left)
        drawRect(bottom)
    }
}

/**
 * Trailer behind the header, like Prime Video: starts [TrailerLogic.PREVIEW_DELAY_MS] after [active] turns true.
 *
 * The WebView is a plain Android view in the activity's content frame UNDER the Compose view: inside Compose the video
 * stays black on TV devices (Fire TV, Shield: sound only; T-032). While it plays, the app's backgrounds leave a hole at
 * [modifier]'s place ([TrailerHole], [holeBackground]); the picture behind steps aside, and the page's gradients, text and
 * buttons are drawn on top of the video. Until then the page stays as it is.
 *
 * Ends silently: when the trailer is over, when [active] turns false, when the app goes to the background, or when no
 * way plays within 10 s each. Never opens YouTube outside the app and never takes focus.
 */
@Composable
fun TrailerPreview(
    item: Item, year: Int?, key: String?, active: Boolean, modifier: Modifier = Modifier, trailerLang: String? = null,
    delayMs: Long = TrailerLogic.PREVIEW_DELAY_MS, blendIntoBackground: Boolean = false,
) {
    val ctx = LocalContext.current
    val activity = remember(ctx) { activityOf(ctx) }
    val lifecycle = activity?.lifecycle
    var resumed by remember(lifecycle) { mutableStateOf(lifecycle?.currentState?.isAtLeast(Lifecycle.State.RESUMED) == true) }
    DisposableEffect(lifecycle) {
        val obs = LifecycleEventObserver { _, ev ->
            when (ev) {
                Lifecycle.Event.ON_PAUSE -> resumed = false
                Lifecycle.Event.ON_RESUME -> resumed = true
                else -> {}
            }
        }
        lifecycle?.addObserver(obs)
        onDispose { lifecycle?.removeObserver(obs) }
    }
    val run = active && resumed
    val latestYear by rememberUpdatedState(year)
    var started by remember(item.id, run, delayMs) { mutableStateOf(false) }
    var filmwebMedia by remember(item.id, run, delayMs) { mutableStateOf<String?>(null) }
    var attempt by remember(item.id, run, delayMs) { mutableStateOf(0) }
    var done by remember(item.id) { mutableStateOf(false) }
    LaunchedEffect(item.id, run, delayMs) {
        if (!run || done) return@LaunchedEffect
        activity?.trailerPreviews?.keepForPreview(delayMs)
        delay(delayMs)
        filmwebMedia = FilmwebCatalog.trailer(item, latestYear)
        started = true
    }
    if (!run || !started || done) return
    val ui = Lang.code()
    val captions = TrailerLogic.wantCaptions(trailerLang, ui)
    val blurEdges = blendIntoBackground && !DevicePerf.singleCatalogueLayer
    val way = remember(attempt, filmwebMedia, key, ui, captions, blurEdges) {
        TrailerLogic.previewAttempt(attempt, filmwebMedia, key, TrailerLogic.langParams(ui, captions), blurEdges)
    } ?: return
    var playing by remember(item.id, way) { mutableStateOf(false) }
    var shown by remember(item.id, way) { mutableStateOf(false) }
    LaunchedEffect(item.id, way) {
        delay(if (way.filmweb) TrailerLogic.FILMWEB_PLAYBACK_WAIT_MS else PREVIEW_ATTEMPT_MS)
        if (!playing) {
            Diag.report(if (way.filmweb) "Trailer preview: Filmweb timed out" else "Trailer preview: way ${attempt + 1} no playback after 10 s")
            attempt++
        }
    }
    LaunchedEffect(way, playing) {
        if (!playing) return@LaunchedEffect
        if (!way.filmweb) delay(REVEAL_DELAY_MS)
        shown = true
    }
    val host = activity?.trailerPreviews ?: return
    val content = remember(activity) { activity.findViewById<FrameLayout>(android.R.id.content) } ?: return
    androidx.compose.runtime.key(item.id, way) {
        val n = attempt
        val page = remember(host) { host.newPage(item.id) }
        androidx.activity.compose.BackHandler(enabled = host.expanded && TrailerHole.shown(page)) { host.collapse() }
        var box by remember { mutableStateOf<Rect?>(null) }
        DisposableEffect(host, page) { onDispose { host.stop(page) } }
        val source = if (way.filmweb) "Filmweb" else "YouTube way ${n + 1}"
        val edges = if (shown && blendIntoBackground) Modifier.trailerEdgeFade(Bg) else Modifier
        Spacer(modifier.then(edges).onGloballyPositioned { lc ->
            if (!activity.lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)) return@onGloballyPositioned
            box = lc.boundsInRoot()
            val b = lc.boundsInWindow()
            val loc = IntArray(2).also { content.getLocationInWindow(it) }
            // Keep Filmweb's backdrop edges and YouTube's captions inside the visible viewport.
            val keepViewport = if (way.filmweb) blendIntoBackground else captions
            val extra = if (keepViewport) 0 else (b.height * EXTRA_HEIGHT).toInt()
            val lp = FrameLayout.LayoutParams(b.width.toInt(), b.height.toInt() + extra).apply {
                leftMargin = b.left.toInt() - loc[0]; topMargin = b.top.toInt() - loc[1] - extra / 2
            }
            host.present(content, lp, page, way, onUnavailable = { done = true }) { msg ->
                TrailerLogic.diagLine(msg)?.let { Diag.report("$it (preview $source)") }
                if (TrailerLogic.isPlaying(msg)) playing = true
                when {
                    way.filmweb && TrailerLogic.isFilmwebError(msg) -> if (attempt == n) attempt++
                    TrailerLogic.isEnded(msg) || TrailerLogic.isVideoBlocked(TrailerLogic.playerError(msg)) -> done = true
                }
            }
        })
        // Read in composition (not only inside SideEffect), so a change of "shown" or of the place recomposes and the hole follows
        val hole = if (shown) box else null
        SideEffect { host.reveal(page, hole) }
        LaunchedEffect(hole != null) { if (hole != null) Diag.report("Trailer preview: picture shown ($source)") }
    }
}
