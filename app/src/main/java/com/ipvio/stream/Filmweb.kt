package com.ipvio.stream

import android.content.Context
import android.os.SystemClock
import android.util.LruCache
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * Filmweb ratings for a visible title ([FilmwebLogic]). Request starts are spaced out. Successful ratings
 * are saved. Missing results are retried on a later visit after a short cooldown.
 */
object Filmweb {
    private const val PREFS = "ipvio_filmweb"
    /** Pause between two titles, so the site is not asked in bursts. */
    private const val GAP_MS = 700L
    private const val RETRY_MS = 60_000L

    private val titles = TitleLocks()
    private val pace = Mutex()
    private val retryAfter = LruCache<String, Long>(128)
    @Volatile private var last = 0L
    @Volatile private var mem: MutableMap<String, String>? = null

    private fun prefs(c: Context) = c.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    private fun load(c: Context): MutableMap<String, String> = mem ?: synchronized(this) {
        mem ?: java.util.concurrent.ConcurrentHashMap<String, String>().also { m ->
            prefs(c).all.forEach { (k, v) -> if (v is String) m[k] = v }
            mem = m
        }
    }

    suspend fun loadRatings(c: Context) {
        if (mem == null) withContext(Dispatchers.IO) { load(c.applicationContext) }
    }

    /** Known rating of this title, or null (not asked yet, or nothing found). */
    fun cached(item: Item, year: Int?): Double? =
        FilmwebLogic.cacheKey(item.kind, item.title, year)?.let { mem?.get(it)?.toDoubleOrNull() }

    /**
     * Fetches the rating of one title. Does nothing when the setting is off, the title has a cached rating or
     * it is a live channel.
     */
    suspend fun fetch(c: Context, item: Item, year: Int?) {
        if (!General.filmwebRatings || item.kind == Kind.LIVE || DemoMode.active) return
        val k = FilmwebLogic.cacheKey(item.kind, item.title, year) ?: return
        val ctx = c.applicationContext
        val saved = mem ?: withContext(Dispatchers.IO) { load(ctx) }
        if (saved[k]?.toDoubleOrNull() != null) return
        titles.withTitle(k) {
            if (saved[k]?.toDoubleOrNull() != null || SystemClock.elapsedRealtime() < (retryAfter[k] ?: 0L)) return@withTitle
            pace.withLock {
                val wait = GAP_MS - (SystemClock.elapsedRealtime() - last)
                if (wait > 0) kotlinx.coroutines.delay(wait)
                last = SystemClock.elapsedRealtime()
            }
            val value = FilmwebCatalog.rating(item, year)
            if (value == null) {
                retryAfter.put(k, SystemClock.elapsedRealtime() + RETRY_MS)
                Diag.note("Filmweb: no rating for " + item.title.take(60))
                return@withTitle
            }
            val v = value.toString()
            saved[k] = v
            prefs(ctx).edit().putString(k, v).apply()
        }
    }
}
