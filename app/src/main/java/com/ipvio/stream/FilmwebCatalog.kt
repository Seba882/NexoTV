package com.ipvio.stream

import android.content.Context
import android.os.SystemClock
import kotlinx.coroutines.delay
import android.util.LruCache
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.Request
import java.util.concurrent.TimeUnit

/** One title match is shared by Filmweb previews, ratings and trailers. */
object FilmwebCatalog {
    internal const val LOOKUP_MS = 4_500L
    private const val MISS_MS = 60_000L
    private const val HIT_MS = 3_600_000L
    private val client by lazy { Net.base.newBuilder().followRedirects(false).build() }
    private val titles = LookupCache<FilmwebLogic.Hit>()
    private val previews = LookupCache<FilmwebLogic.Preview>()
    private val trailers = LookupCache<String>()

    private data class Cached<T>(val value: T?, val until: Long)

    private class LookupCache<T : Any> {
        private val cache = LruCache<String, Cached<T>>(64)
        private val locks = TitleLocks()

        fun cached(key: String): T? = cache[key]?.takeIf { it.until > SystemClock.elapsedRealtime() }?.value

        suspend fun find(key: String, deadline: Long, load: suspend () -> T?): T? = locks.withTitle(key) {
            val now = SystemClock.elapsedRealtime()
            cache[key]?.takeIf { it.until > now }?.let { return@withTitle it.value }
            if (now >= deadline) return@withTitle null
            val value = load()
            currentCoroutineContext().ensureActive()
            val ttl = if (value == null) MISS_MS else HIT_MS
            cache.put(key, Cached(value, SystemClock.elapsedRealtime() + ttl))
            value
        }
    }

    private fun key(item: Item, year: Int?): String? {
        if (item.kind == Kind.LIVE || DemoMode.active) return null
        return FilmwebLogic.cacheKey(item.kind, item.title, year)
    }

    fun cachedPreview(item: Item, year: Int?): FilmwebLogic.Preview? = key(item, year)?.let(previews::cached)

    suspend fun preview(ctx: Context, item: Item, year: Int?, dwellMs: Long): FilmwebLogic.Preview? {
        val key = key(item, year) ?: return null
        val deadline = SystemClock.elapsedRealtime() + LOOKUP_MS + dwellMs
        return previews.find(key, deadline) {
            val diskKey = "filmweb|$key"
            val saved = withContext(Dispatchers.IO) {
                val record = PreviewStore.inFiles(ctx.filesDir).read(diskKey) ?: return@withContext null
                val id = record.substringBefore('|').toIntOrNull() ?: return@withContext null
                FilmwebLogic.preview(record.substringAfter('|'), id)
            }
            if (saved != null) return@find saved
            if (dwellMs > 0) delay(dwellMs)
            val hit = title(item, year, key, deadline) ?: return@find null
            withContext(Dispatchers.IO) {
                val body = get(FilmwebLogic.previewUrl(hit.id), "application/json", deadline)
                FilmwebLogic.preview(body, hit.id)?.also {
                    PreviewStore.inFiles(ctx.filesDir).write(diskKey, "${hit.id}|$body")
                }
            }
        }
    }

    suspend fun rating(item: Item, year: Int?): Double? {
        val key = key(item, year) ?: return null
        val deadline = SystemClock.elapsedRealtime() + LOOKUP_MS
        val hit = title(item, year, key, deadline) ?: return null
        return withContext(Dispatchers.IO) { FilmwebLogic.rating(get(FilmwebLogic.ratingUrl(hit.id), "application/json", deadline)) }
    }

    suspend fun trailer(item: Item, year: Int?): String? {
        val key = key(item, year) ?: return null
        val deadline = SystemClock.elapsedRealtime() + LOOKUP_MS
        return trailers.find(key, deadline) {
            val hit = title(item, year, key, deadline) ?: return@find null
            withContext(Dispatchers.IO) {
                val videos = get(FilmwebLogic.videosUrl(hit, year, item.kind == Kind.SERIES), "text/html", deadline)
                    ?: return@withContext null
                FilmwebLogic.trailerPages(videos).take(3).firstNotNullOfOrNull { page ->
                    FilmwebLogic.trailerMedia(get(page, "text/html", deadline))
                }
            }
        }
    }

    private suspend fun title(item: Item, year: Int?, key: String, deadline: Long): FilmwebLogic.Hit? = titles.find(key, deadline) {
        withContext(Dispatchers.IO) {
            val tv = item.kind == Kind.SERIES
            val query = FilmwebLogic.searchTitle(item.title)
            val hits = FilmwebLogic.hits(get(FilmwebLogic.searchUrl(query), "application/json", deadline))
            FilmwebLogic.pick(hits, item.title, year, tv) {
                FilmwebLogic.infoYear(get(FilmwebLogic.infoUrl(it.id, tv), "application/json", deadline))
            }
        }
    }

    private suspend fun get(url: String, accept: String, deadline: Long): String? {
        var address = url.toHttpUrlOrNull() ?: return null
        repeat(3) {
            val remaining = deadline - SystemClock.elapsedRealtime()
            if (remaining <= 0 || !address.isHttps || address.host != "www.filmweb.pl" || address.port != 443) return null
            val request = Request.Builder().url(address).header("Accept", accept).header("Accept-Language", "pl-PL,pl;q=0.9").build()
            val call = client.newCall(request)
            call.timeout().timeout(remaining, TimeUnit.MILLISECONDS)
            val response = call.readPreviewResponse() ?: return null
            val location = response.redirect ?: return response.body
            address = address.resolve(location) ?: return null
        }
        return null
    }
}
