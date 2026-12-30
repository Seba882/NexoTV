package com.ipvio.stream

import android.content.Context
import android.graphics.Bitmap
import android.graphics.drawable.BitmapDrawable
import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import coil.Coil
import coil.ImageLoader
import coil.memory.MemoryCache
import coil.request.CachePolicy
import coil.request.ImageRequest
import coil.request.SuccessResult
import coil.size.Scale
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit

/** Use the application's bounded Coil caches for both the banner and upcoming titles. */
private val logoLocks = TitleLocks()
private val prefetchSlot = Semaphore(1)

/** Negative results are valid only for the same language, media type and TMDB match. */
internal class PreviewLogoPaths(private val capacity: Int = 64) {
    private data class Key(val id: Int, val tv: Boolean, val language: String)
    private val entries = object : LinkedHashMap<Key, String>(capacity, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<Key, String>?) = size > capacity
    }

    @Synchronized fun path(m: Meta, lang: String): String? =
        if (m.extended || m.logo != null) m.logo else entries[Key(m.tmdbId, m.isTv, lang)]?.ifBlank { null }

    @Synchronized fun needsLookup(m: Meta, lang: String): Boolean =
        !m.extended && m.logo == null && m.tmdbId > 0 && !entries.containsKey(Key(m.tmdbId, m.isTv, lang))

    @Synchronized fun put(m: Meta, lang: String, path: String) { entries[Key(m.tmdbId, m.isTv, lang)] = path }
    @Synchronized fun clear() = entries.clear()
}

private fun logoKey(path: String) = "tmdb-title-w500:$path"
private fun ImageLoader.logoInMemory(path: String): Bitmap? =
    memoryCache?.get(MemoryCache.Key(logoKey(path)))?.bitmap

private suspend fun ImageLoader.loadLogo(context: Context, path: String, localOnly: Boolean = false): Bitmap? =
    logoLocks.withTitle(path) {
        logoInMemory(path)?.let { return@withTitle it }
        val request = ImageRequest.Builder(context)
            .data("https://image.tmdb.org/t/p/w500$path")
            .memoryCacheKey(logoKey(path))
            .networkCachePolicy(if (localOnly) CachePolicy.DISABLED else CachePolicy.ENABLED)
            .size(500, 200).scale(Scale.FIT)
            .build()
        val result = execute(request) as? SuccessResult
        (result?.drawable as? BitmapDrawable)?.bitmap
    }

/** A banner can be focused before full metadata or the neighbour prefetch finishes. */
@Composable
internal fun rememberTitleLogo(meta: Meta?): String? {
    if (meta == null || !General.titleLogo || DemoMode.active) return null
    MetaRepo.titleLogo(meta)?.let { return it }
    if (meta.extended || meta.tmdbId <= 0) return null
    val ctx = LocalContext.current.applicationContext
    val language = Lang.code()
    var saved by remember(meta.tmdbId, meta.isTv, language) { mutableStateOf<String?>(null) }
    LaunchedEffect(meta.tmdbId, meta.isTv, language) {
        saved = MetaRepo.storedLogoPath(ctx, meta, language)
    }
    return saved
}

/** The text sets the layout and is also the accessible name, even when a logo is shown. */
@Composable
internal fun CatalogueTitle(
    title: String, logo: String?, font: Int, logoWidth: Dp, logoHeight: Dp,
    lines: Int = 2, lineHeight: Int = font
) {
    val enabled = General.titleLogo && !DemoMode.active
    val path = logo?.takeIf { it.isNotBlank() && enabled }
    val bitmap = if (path != null) {
        val context = LocalContext.current
        val loader = Coil.imageLoader(context)
        var image by remember(loader, path) { mutableStateOf(loader.logoInMemory(path)) }
        if (image == null) LaunchedEffect(loader, path) {
            // Only a network miss waits for the remote to settle.
            image = loader.loadLogo(context, path, localOnly = true) ?: run {
                delay(100)
                loader.loadLogo(context, path)
            }
        }
        image
    } else null
    Box(Modifier.fillMaxWidth().heightIn(min = if (enabled) logoHeight else 0.dp),
        contentAlignment = Alignment.CenterStart) {
        Text(raw = true, text = title, color = Tok.TextHi, fontSize = spx(font), lineHeight = spx(lineHeight),
            fontWeight = FontWeight.ExtraBold, letterSpacing = (-1.5).sp, maxLines = lines, overflow = TextOverflow.Ellipsis,
            modifier = Modifier.drawWithContent { if (bitmap == null) drawContent() })
        if (bitmap != null) Image(bitmap.asImageBitmap(), contentDescription = null,
            modifier = Modifier.widthIn(max = logoWidth).height(logoHeight),
            alignment = Alignment.CenterStart, contentScale = ContentScale.Fit)
    }
}

/** Work on visible indices only, preferring the next card when distances are equal. */
internal fun logoCandidates(visible: List<Int>, focus: Int, limit: Int, includeFocus: Boolean): List<Int> =
    visible.asSequence().filter { includeFocus || it != focus }
        .sortedWith(compareBy<Int> { kotlin.math.abs(it - focus) }.thenByDescending { it })
        .take(limit).toList()

/** Use the poster match, without running another title search or requesting full details. */
@Composable
internal fun PrefetchTitleLogos(
    items: List<Item>, focus: Int, includeFocus: Boolean = false, visible: () -> List<Int>
) {
    if (!General.titleLogo || DemoMode.active || focus !in items.indices || items[focus].kind == Kind.LIVE) return
    val context = LocalContext.current.applicationContext
    val limit = if (DevicePerf.singleCatalogueLayer || DevicePerf.profile.smallImages) 2 else 4
    val currentVisible by rememberUpdatedState(visible)
    LaunchedEffect(CatalogueInput(items), focus, limit, includeFocus, MetaRepo.matchRevision, Lang.code()) {
        val trim = Mem.trimTick
        val loader = Coil.imageLoader(context)
        snapshotFlow { if (Mem.trimTick != trim) emptyList() else currentVisible() }.collectLatest { visibleIndices ->
            if (visibleIndices.isEmpty()) return@collectLatest
            delay(300)
            val candidates = logoCandidates(visibleIndices, focus, limit, includeFocus)
            val requested = mutableSetOf<String>()
            // Posters without cached metadata start their lookup after 250 ms. Give those one more chance.
            repeat(2) {
                var pending = false
                for (index in candidates) {
                    val item = items.getOrNull(index) ?: continue
                    if (item.kind == Kind.LIVE) continue
                    val meta = MetaRepo.cached(item)
                    if (meta == null) { pending = true; continue }
                    prefetchSlot.withPermit {
                        if (Mem.heapTight() || Mem.trimTick != trim) return@collectLatest
                        val path = MetaRepo.preloadLogoPath(context, meta) ?: return@withPermit
                        if (!requested.add(path) || loader.logoInMemory(path) != null) return@withPermit
                        loader.loadLogo(context, path)
                    }
                }
                if (!pending || it == 1) return@collectLatest
                delay(900)
            }
        }
    }
}
