package com.ipvio.stream

import androidx.compose.animation.Crossfade
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.tween
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.BringIntoViewSpec
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.State
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.key
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.composed
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.sp

/*
 * Round 17b – "Cinematic Remake" of the home screen (design "IPVIO Cinematic Remake", picture 1):
 *  - The whole screen shows the scene image of the selected title (soft crossfade, slow zoom).
 *  - Top left are title, ratings, year, genre, length and description of this title (billboard).
 *  - The selected row stays in the lower half (PivotSpec), rows above disappear.
 *  - In the selected row the other cards step back (darkened), the selected one grows.
 */

/** Last selected movie/series (set by the cards); the home screen shows it in the background. */
object Billboard {
    var focused by mutableStateOf<Item?>(null)
    /** true while the focus is on a title card (not in the big picture, on the tiles or in the sidebar). */
    var cardFocus by mutableStateOf(false)
    /** Position of the selected card (to compute the top edge of its row, see hiding in HomeScreen). */
    var focusCo: LayoutCoordinates? = null
    /** true while the background with the info at the top is really shown (then the big picture pauses). */
    var active by mutableStateOf(false)
    fun mark(item: Item) {
        if (item.kind == Kind.LIVE) return
        cardFocus = true
        if (focused?.id != item.id) focused = item
    }
}

/** Like onFocusChanged for title cards: reports the focus, marks the title for the background and remembers the card's position. */
fun Modifier.billboardFocus(item: Item, onFocus: (Boolean) -> Unit): Modifier = composed {
    val holder = remember { arrayOfNulls<LayoutCoordinates>(1) }
    this.onGloballyPositioned { holder[0] = it }.onFocusChanged { s ->
        onFocus(s.isFocused)
        if (s.isFocused) { Billboard.mark(item); Billboard.focusCo = holder[0] }
    }
}

/** true while the row containing a card has the focus (the other cards are darkened). */
val LocalRowFocus = compositionLocalOf { false }

/**
 * Keeps the selected element of a list at a fixed height ([pivot] = fraction of the height where the top edge sits).
 * Very large elements (the big picture at the top) are only brought into view as far as necessary, as before.
 */
@OptIn(ExperimentalFoundationApi::class)
class PivotSpec(private val pivot: Float, private val list: () -> androidx.compose.foundation.lazy.LazyListState) : BringIntoViewSpec {
    @Suppress("OVERRIDE_DEPRECATION")
    override val scrollAnimationSpec = tween<Float>(ThemeMath.pivotScrollMs(Look.motion), easing = FastOutSlowInEasing)
    override fun calculateScrollDistance(offset: Float, size: Float, containerSize: Float): Float {
        if (size >= containerSize * 0.45f) return SmoothSpec.calculateScrollDistance(offset, size, containerSize)
        val d = offset - containerSize * pivot
        // 17c: At the start/end of the list it cannot go further – then ask for nothing more (otherwise the list keeps trying endlessly,
        // which keeps the Fire TV busy permanently). Ignore small remainders.
        val st = list()
        if (d < 0f && !st.canScrollBackward) return 0f
        if (d > 0f && !st.canScrollForward) return 0f
        return if (kotlin.math.abs(d) < 2f) 0f else d
    }
}

/** Keep just the selected title composed when the TV cannot afford overlapping previews. */
@Composable
internal fun <T> CatalogueTransition(
    item: T, duration: Int, label: String, modifier: Modifier = Modifier, content: @Composable (T) -> Unit,
) {
    if (Look.motion == 0 || DevicePerf.singleCatalogueLayer) {
        Box(modifier) { key(if (item is Item) item.id else item) { content(item) } }
    } else {
        Crossfade(item, modifier = modifier, animationSpec = tween(duration), label = label, content = content)
    }
}

private data class BillboardData(
    val item: Item, val meta: Meta?, val filmweb: FilmwebLogic.Preview?, val filmwebRating: Double?,
)

/**
 * One producer per selection. Both fades retain the outgoing snapshot, but its requests are cancelled immediately.
 * Updating a rating or trailer key in the current snapshot must not restart either fade.
 */
@Composable
private fun rememberBillboard(item: Item?, details: Boolean): State<BillboardData>? {
    if (item == null) return null
    return key(item.id) {
        val base = rememberMeta(item)
        val meta = if (details) rememberFullMeta(item, base) else base
        val year = meta?.year?.toIntOrNull() ?: item.year
        val filmweb = rememberFilmwebPreview(item, year, dwellMs = 350)
        val rating = if (details) rememberFilmwebRating(item, year, dwellMs = 350) else null
        rememberUpdatedState(BillboardData(item, meta, filmweb, rating))
    }
}

@Composable
internal fun HomeBillboard(item: Item?, backdrop: Modifier, info: Modifier, trailerOn: Boolean) {
    val preview = rememberBillboard(item, details = true)
    BillboardPicture(preview, backdrop, 0f, trailerOn)
    if (preview != null) BillboardInfo(preview, info)
}

/** Search only needs the background image. */
@Composable
fun BillboardBackdrop(item: Item?, modifier: Modifier = Modifier, dim: Float = 0f) {
    BillboardPicture(rememberBillboard(item, details = false), modifier, dim, trailerOn = false)
}

@Composable
private fun BillboardPicture(preview: State<BillboardData>?, modifier: Modifier, dim: Float, trailerOn: Boolean) {
    // While a trailer plays under the page (TrailerPreview), the background leaves a hole and the picture steps aside
    val hole = trailerOn && TrailerHole.rect != null
    Box(modifier.holeBackground(Bg)) {
        // 17c: calm picture (no constant zoom), medium image size (w780) instead of full resolution – saves memory and computing time
        CatalogueTransition(preview, 600, "bb") { snapshot ->
            if (snapshot != null) {
                val (it0, m, filmweb) = snapshot.value
                // Full-screen picture: the poster fallback keeps the card size w342 also with "Weak device" (T-070)
                val sources = previewArtwork(filmweb, m?.backdrop?.let(::cardBackdrop), m?.poster?.let { DevicePerfLogic.cardPoster(it, false) })
                PreviewArtwork(sources, Modifier.fillMaxSize().graphicsLayer { alpha = if (hole) 0f else 1f }) {
                    ArtPlaceholder(it0, Modifier.fillMaxSize(), showTitle = false)
                }
            }
        }
        // Home screen option: the selected title's trailer after 2 s behind the picture (not for live channels)
        if (trailerOn && preview != null && preview.value.item.kind != Kind.LIVE && !DemoMode.active) {
            val (item, m) = preview.value
            val selected by remember(item.id) { derivedStateOf { Billboard.cardFocus && Billboard.focused?.id == item.id } }
            TrailerPreview(item, m?.year?.toIntOrNull() ?: item.year, m?.trailerKey, active = selected, trailerLang = m?.trailerLang, blendIntoBackground = true,
                modifier = Modifier.align(Alignment.TopEnd).fillMaxWidth(0.72f).aspectRatio(16f / 9f))
        }
        // Gradients: strong on the left (text), at the bottom into the background (rows), subtle at the top
        Box(Modifier.fillMaxSize().background(Brush.horizontalGradient(0f to Bg, 0.24f to Bg.copy(alpha = .94f), 0.48f to Bg.copy(alpha = .5f), 0.72f to Color.Transparent)))
        // A playing trailer draws its lower fade at the edge of the video.
        Box(Modifier.fillMaxSize().background(Brush.verticalGradient(
            0f to Bg.copy(alpha = .5f), 0.16f to Color.Transparent, 0.38f to Color.Transparent,
            0.58f to (if (hole) Color.Transparent else Bg.copy(alpha = .82f)), 0.78f to (if (hole) Color.Transparent else Bg)
        )))
        // Optional extra darkening (search): white text stays readable on bright scene images
        if (dim > 0f) Box(Modifier.fillMaxSize().background(Color.Black.copy(alpha = dim)))
    }
}

/** Info about the selected title at the top left (like the big picture, but for every selected title). */
@Composable
private fun BillboardInfo(preview: State<BillboardData>, modifier: Modifier) {
    CatalogueTransition(preview, 450, "bbi", modifier) { snapshot ->
        val (c, m, filmweb, filmwebRating) = snapshot.value
        val visibleMeta = filmwebPreviewMeta(filmweb, m, c.kind == Kind.SERIES)
        Column(Modifier.widthIn(max = dpx(980)), verticalArrangement = Arrangement.spacedBy(dpx(14))) {
            // Only the picture quality: the filter above already says movie or series
            qualityOf(c)?.let { Kicker(it.uppercase()) }
            // The info block must fit into the space above the selected row: title always single-line (long titles smaller),
            // description at most two lines. Otherwise it runs into the row title.
            val title = ShowName.of(c.title)
            val tsz = if (title.length <= 24) 84 else if (title.length <= 34) 66 else 54
            CatalogueTitle(title, MetaRepo.titleLogo(m), tsz, dpx(560), dpx(96), lines = 1, lineHeight = 84)
            HeroMetaLine(c, visibleMeta, filmwebRating = filmwebRating)
            visibleMeta?.overview?.takeIf { it.isNotBlank() }?.let {
                Text(raw = true, text = TitleText.short(it, 170), color = Tok.TextMid, fontSize = spx(20), lineHeight = spx(29), maxLines = 2, overflow = TextOverflow.Ellipsis)
            }
        }
    }
}

/** Small overline with a glowing bar (kind, New, quality). */
@Composable
fun Kicker(text: String, raw: Boolean = true) {
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(dpx(12))) {
        Box(
            Modifier.width(dpx(5)).height(dpx(24)).shadow(dpx(10), RoundedCornerShape(50), ambientColor = Accent1, spotColor = Accent1)
                .clip(RoundedCornerShape(50)).background(Accent1)
        )
        Text(raw = raw, text = text, color = Accent2, fontSize = spx(17), fontWeight = FontWeight.SemiBold, letterSpacing = 3.sp, maxLines = 1)
    }
}

