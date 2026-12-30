package com.ipvio.stream

import android.content.Context
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.setValue
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.Request
import org.json.JSONObject
import java.io.File
import java.net.URLEncoder
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit

data class Meta(
    val tmdbId: Int,
    val isTv: Boolean,
    val poster: String?,
    val backdrop: String?,
    val overview: String?,
    val rating: Double?,
    val year: String?,
    val genres: List<String> = emptyList(),
    val runtime: Int? = null,
    val trailerKey: String? = null,
    val imdbId: String? = null,
    val imdbRating: String? = null,
    val rtRating: String? = null,
    val extended: Boolean = false,
    val genreIds: List<Int> = emptyList(),
    val lang: String? = null,
    val votes: Int = 0,
    val countries: List<String> = emptyList(),
    /** Language in which description and genres were loaded */
    val uiLang: String = "de",
    /** Match checked when opening the detail page (name/seasons, see [MatchLogic]). */
    val checked: Boolean = false,
    /** Age rating as shown, e.g. "FSK 12" or "PG-13 (US)", see [AgeRatingLogic]. */
    val age: String? = null,
    /** The age rating was asked for (also true when none exists), so older cache entries load it once. */
    val ageChecked: Boolean = false,
    /** Language of the trailer video (TMDB iso_639_1), null = unknown. */
    val trailerLang: String? = null,
    /** TMDB keywords (English names, lower case, at most 25), full entry only. */
    val keywords: List<String> = emptyList(),
    /** Christmas title by its TMDB keywords (kept in the slim index too, for the "Christmas" category). */
    val xmasKw: Boolean = false,
    /** TMDB collection (saga) of a movie: id kept in the slim index, name and the title logo in the full entry. */
    val collectionId: Int? = null,
    val collectionName: String? = null,
    /** Title logo (TMDB file path, app language, else English, else without text language). */
    val logo: String? = null,
    /** Version of the title/alias check performed on the real movie detail page. */
    val matchVersion: Int = 0
) {
    /** Rating for sorting and filtering (0 to 10): first IMDb, then Rotten Tomatoes, then TMDB, last the provider's value. */
    fun score(): Double? =
        imdbRating?.replace(',', '.')?.toDoubleOrNull()?.takeIf { it > 0 }
            ?: rtRating?.trim()?.removeSuffix("%")?.toDoubleOrNull()?.takeIf { it > 0 }?.let { it / 10.0 }
            ?: rating
}

data class EpMeta(
    val num: Int, val name: String?, val overview: String?, val still: String?,
    val rating: Double?, val imdb: String?, val runtime: Int?, val air: String?
)

private fun JSONObject.str(k: String): String? =
    if (!has(k) || isNull(k)) null else getString(k).ifBlank { null }

private fun JSONObject.dbl(k: String): Double? =
    if (!has(k) || isNull(k)) null else getDouble(k)

object MetaRepo {
    private val client = Net.base
    /** Changes only when a movie's stored TMDB identity is corrected. */
    var matchRevision by mutableIntStateOf(0)
        private set
    // Detail-page match checks must not wait for the longer metadata/network timeouts.
    private val validationClient by lazy { Net.base.newBuilder().callTimeout(4, TimeUnit.SECONDS).build() }
    /**
     * Cache in two levels so large playlists do not fill the working memory:
     * - [mem]: only the most recently used complete entries (with description, trailer, ratings)
     * - [slim]: for EVERY title only the slim part (cover, genres, country, rating, year) – sorting by genre needs that.
     * The complete data lies on the device and is reloaded from there on demand.
     */
    private const val FULL_CAP = 400
    private val mem = object : LinkedHashMap<String, Meta>(64, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Meta>?) = size > FULL_CAP
    }
    private val slim = ConcurrentHashMap<String, Meta>()
    /** Sampled when entering Categories. All slim-index writes already hold the metadata lock. */
    @Volatile var holidayRevision = 0L
        private set

    private fun putSlim(key: String, meta: Meta) {
        val old = slim.put(key, meta)
        if ((old?.xmasKw == true) != meta.xmasKw || (meta.xmasKw && old?.tmdbId != meta.tmdbId)) holidayRevision++
    }

    private val misses: MutableSet<String> = ConcurrentHashMap.newKeySet()
    // Short retry delay for unresolved validations; never persisted as a negative match.
    private data class ValidationCooldown(val until: Long, val ambiguous: Boolean)
    private val validationRetry = object : LinkedHashMap<String, ValidationCooldown>(32, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, ValidationCooldown>?) = size > 128
    }

    // The logo stays in the slim index (one short path): the detail page shows it right away, not only after the full entry
    private fun slimOf(m: Meta) = m.copy(overview = null, trailerKey = null, imdbId = null, keywords = emptyList(), collectionName = null)
    private fun memGet(k: String): Meta? = synchronized(mem) { mem[k] }
    private fun memPut(k: String, m: Meta, allowVerifiedIdChange: Boolean = false) = synchronized(mem) {
        // An older background lookup, including one for a different provider, must not replace a verified result.
        val current = slim[k]
        if (current != null && current.matchVersion >= DETAIL_MATCH_V &&
            (m.matchVersion < current.matchVersion || (!allowVerifiedIdChange && m.tmdbId != current.tmdbId))) return@synchronized
        mem[k] = m; putSlim(k, slimOf(m)); slimTs[k] = System.currentTimeMillis(); dirty = true
    }
    /** Time at which the slim entry came from TMDB (for the 30-day refresh) */
    private val slimTs = ConcurrentHashMap<String, Long>()
    private val missTs = ConcurrentHashMap<String, Long>()
    @Volatile private var dirty = false
    private val indexLoadLock = Mutex()
    internal var indexLoaded by androidx.compose.runtime.mutableStateOf(false)
        private set
    private val indexSaveLock = Mutex()
    private val indexScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val indexScheduleLock = Any()
    private var indexSaveScheduled = false
    private var indexSaveRequested = false
    // Serialize writes for a key without holding the UI-facing memory-cache lock during disk I/O.
    private val saveLocks = Array(32) { Mutex() }

    /**
     * Slim overall index on the device (one file instead of thousands of single files). Without it the app re-read the single file for
     * every title at EVERY start to know genre/country/rating. With the index this is there in seconds, and with an
     * updated playlist only really new titles are queried at TMDB.
     */
    suspend fun loadIndex(c: Context) = withContext(Dispatchers.IO) {
        indexLoadLock.withLock {
            if (!indexLoaded) {
                readIndex(c) { ensureActive() }
                withContext(Dispatchers.Main) { indexLoaded = true }
            }
        }
    }

    private fun readIndex(c: Context, checkpoint: () -> Unit) {
        try {
            val f = File(dir(c), "_slim.idx")
            if (!f.exists()) return
            val now = System.currentTimeMillis()
            f.bufferedReader().useLines { lines ->
                for (line in lines) {
                    checkpoint()
                    val t = line.indexOf('\t')
                    if (t <= 0) continue
                    val k = line.substring(0, t)
                    try {
                        val j = JSONObject(line.substring(t + 1))
                        val ts = j.optLong("ts")
                        if (now - ts > TTL) continue
                        if (j.getInt("tmdbId") == -1) {
                            synchronized(mem) {
                                if (j.optInt("v") >= MATCH_V && (slim[k]?.matchVersion ?: 0) == 0) {
                                    misses.add(k); missTs[k] = ts
                                }
                            }
                            continue
                        }
                        val loaded = Meta(
                            j.getInt("tmdbId"), j.getBoolean("isTv"), j.str("poster"), j.str("backdrop"), null,
                            j.dbl("rating"), j.str("year"),
                            (j.str("genres") ?: "").split("|").filter { it.isNotBlank() },
                            if (j.has("runtime") && !j.isNull("runtime")) j.getInt("runtime") else null,
                            null, null, j.str("imdb"), j.str("rt"), j.optBoolean("ext"),
                            (j.str("gids") ?: "").split(",").mapNotNull { it.toIntOrNull() },
                            j.str("lang"), votes = j.optInt("votes"),
                            countries = (j.str("countries") ?: "").split(",").filter { it.isNotBlank() },
                            uiLang = j.optString("ui", "de"), checked = j.optBoolean("chk"),
                            xmasKw = j.optBoolean("xk"), collectionId = j.optInt("col").takeIf { it > 0 }, logo = j.str("logo"),
                            matchVersion = j.optInt("mv")
                        )
                        synchronized(mem) {
                            // Loading an old index concurrently must not undo a newly verified match.
                            val current = slim[k]
                            if (current == null || current.matchVersion < loaded.matchVersion) {
                                putSlim(k, loaded)
                                slimTs[k] = ts
                            }
                        }
                    } catch (e: Exception) {
                    }
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
        }
    }

    suspend fun saveIndex(c: Context) = withContext(Dispatchers.IO) {
        indexSaveLock.withLock {
        if (!dirty) return@withLock
        dirty = false
        try {
            val tmp = File(dir(c), "_slim.tmp")
            tmp.bufferedWriter().use { w ->
                for ((k, m) in slim) {
                    if (k.indexOf('\t') >= 0 || k.indexOf('\n') >= 0 || k.indexOf('\r') >= 0) continue
                    val j = JSONObject()
                    j.put("ts", slimTs[k] ?: System.currentTimeMillis())
                    j.put("tmdbId", m.tmdbId); j.put("isTv", m.isTv)
                    j.put("poster", m.poster); j.put("backdrop", m.backdrop)
                    j.put("rating", m.rating); j.put("year", m.year)
                    j.put("genres", m.genres.joinToString("|")); j.put("runtime", m.runtime)
                    j.put("ext", m.extended); j.put("imdb", m.imdbRating); j.put("rt", m.rtRating)
                    j.put("gids", m.genreIds.joinToString(",")); j.put("lang", m.lang); j.put("votes", m.votes)
                    j.put("countries", m.countries.joinToString(",")); j.put("ui", m.uiLang); j.put("chk", m.checked)
                    if (m.matchVersion > 0) j.put("mv", m.matchVersion)
                    if (m.xmasKw) j.put("xk", true)
                    m.collectionId?.let { j.put("col", it) }
                    m.logo?.let { j.put("logo", it) }
                    w.write(k); w.write("\t"); w.write(j.toString()); w.write("\n")
                }
                for (k in misses) {
                    if (k.indexOf('\t') >= 0 || k.indexOf('\n') >= 0 || k.indexOf('\r') >= 0) continue
                    w.write(k); w.write("\t")
                    w.write("{\"tmdbId\":-1,\"v\":$MATCH_V,\"ts\":${missTs[k] ?: System.currentTimeMillis()}}\n")
                }
            }
            val dst = File(dir(c), "_slim.idx")
            if (!tmp.renameTo(dst)) { dst.delete(); tmp.renameTo(dst) }
        } catch (e: Exception) {
            dirty = true
        }
        }
    }

    /** Batch corrected matches to avoid rewriting a large catalogue for every opened title. */
    private fun scheduleIndexSave(c: Context) {
        synchronized(indexScheduleLock) {
            indexSaveRequested = true
            if (indexSaveScheduled) return
            indexSaveScheduled = true
        }
        indexScope.launch {
            delay(2_000L)
            while (true) {
                synchronized(indexScheduleLock) {
                    if (!indexSaveRequested) { indexSaveScheduled = false; return@launch }
                    indexSaveRequested = false
                }
                saveIndex(c.applicationContext)
                delay(1_000L)
            }
        }
    }
    private val seasons = ConcurrentHashMap<String, List<EpMeta>>()
    // A card and a preview can request the same item. Check the cache again inside each lock.
    // Details may call basic, so these locks must be independent.
    private val basicLocks = TitleLocks()
    private val extendedLocks = TitleLocks()
    private val gate = Semaphore(6)
    private val detailGate = Semaphore(4)
    private const val IMG = "https://image.tmdb.org/t/p/"
    private const val TTL = 30L * 24 * 3600 * 1000
    /** State of the match search. "Not found" from older states is retried with the better search. */
    private const val MATCH_V = 2
    /** Alias-aware validation is applied lazily only on an opened movie's detail page. */
    private const val DETAIL_MATCH_V = 1
    private const val MAX_ALIAS_CANDIDATES = 6

    fun enabled() = !DemoMode.active && Config.TMDB_KEY.isNotBlank()

    /** Info exists for this title: via TMDB (key entered) or directly from the Xtream provider. */
    fun usable(i: Item): Boolean = enabled() || ProviderLogic.supports(i)

    private val provMem = ConcurrentHashMap<String, Meta>()
    private val provFail = ConcurrentHashMap<String, Long>()

    /** Info from the provider (without a TMDB key). Remembered on the device, separate from the TMDB cache. */
    suspend fun providerMeta(ctx: Context, i: Item, needAge: Boolean = false): Meta? =
        withContext(Dispatchers.Default) { loadProvider(ctx, i, needAge) }

    private suspend fun loadProvider(ctx: Context, i: Item, needAge: Boolean): Meta? {
        if (i.kind == Kind.LIVE || !ProviderLogic.supports(i)) return null
        val k = "P|" + key(i)
        provMem[k]?.let { return withOmdbTitle(ctx, k, i, it, needAge) }
        provFail[k]?.let { if (System.currentTimeMillis() - it < 120_000L) return null }
        load(ctx, k)?.let { provMem[k] = it; return withOmdbTitle(ctx, k, i, it, needAge) }
        val m = ProviderInfo.fetch(ctx, i)
        if (m == null) { provFail[k] = System.currentTimeMillis(); return null }
        provMem[k] = m
        save(ctx, k, m)
        return withOmdbTitle(ctx, k, i, m, needAge)
    }

    private val omdbTried: MutableSet<String> = ConcurrentHashMap.newKeySet()

    /**
     * IMDb and Rotten Tomatoes rating (and the US age rating) also without TMDB: OMDb is then asked by title (and year).
     * Only once per title and app start; a hit is remembered on the device together with the provider info.
     */
    private suspend fun withOmdbTitle(ctx: Context, k: String, i: Item, m: Meta, needAge: Boolean = false): Meta {
        // Ratings already stored: ask again only on the detail page for a missing age rating (see [extended])
        val hasRating = m.imdbRating != null || m.rtRating != null
        // A cancelled preview should not count as the one allowed lookup.
        val attempt = if (needAge) "$k|age" else k
        if (Config.OMDB_KEY.isBlank() || (hasRating && (m.ageChecked || !needAge)) || !omdbTried.add(attempt)) return m
        val q = URLEncoder.encode(MatchLogic.searchTitle(i.title), "UTF-8")
        val yr = (m.year ?: i.year?.toString())?.takeIf { it.length == 4 && i.kind == Kind.MOVIE }?.let { "&y=$it" } ?: ""
        val type = if (i.kind == Kind.SERIES) "series" else "movie"
        return try {
            val body = getNow("https://www.omdbapi.com/?apikey=${Config.OMDB_KEY}&t=$q&type=$type$yr") ?: return m
            val o = JSONObject(body)
            if (o.optString("Response") != "True") return m
            val ir = o.str("imdbRating")?.takeIf { it != "N/A" }
            var rt: String? = null
            o.optJSONArray("Ratings")?.let { ra ->
                for (x in 0 until ra.length()) {
                    val r = ra.getJSONObject(x)
                    if (r.optString("Source") == "Rotten Tomatoes") rt = r.optString("Value")
                }
            }
            // Age rating only when the title was opened (detail page), see [extended]
            val age = if (needAge) AgeRatingLogic.omdb(o.str("Rated"), AgeRatingLogic.country(Lang.tmdb())) else null
            if (ir == null && rt == null && age == null) return m
            val nm = m.copy(imdbRating = ir ?: m.imdbRating, rtRating = rt ?: m.rtRating, imdbId = m.imdbId ?: o.str("imdbID"),
                age = m.age ?: age, ageChecked = m.ageChecked || needAge)
            provMem[k] = nm
            save(ctx, k, nm)
            nm
        } catch (e: CancellationException) {
            omdbTried.remove(attempt)
            throw e
        } catch (e: Exception) {
            m
        }
    }
    private fun key(i: Item) = i.mk
    /** When memory is tight: empty the cache in working memory (data still lies on the device). */
    fun trim() { synchronized(mem) { mem.clear() }; seasons.clear(); previewLogos.clear() }

    // Only paths, never bitmaps. Basic poster data lacks the logo until the title has been opened.
    private val previewLogos = PreviewLogoPaths()
    internal fun titleLogo(m: Meta?): String? = m?.let { previewLogos.path(it, Lang.code()) }

    internal suspend fun storedLogoPath(ctx: Context, m: Meta, lang: String): String? {
        if (!previewLogos.needsLookup(m, lang)) return previewLogos.path(m, lang)
        val key = PreviewStore.logoKey(m.tmdbId, m.isTv, lang)
        val path = withContext(Dispatchers.IO) { PreviewStore.inFiles(ctx.filesDir).read(key) } ?: return null
        previewLogos.put(m, lang, path)
        return path
    }

    internal suspend fun preloadLogoPath(ctx: Context, m: Meta): String? {
        val lang = Lang.code()
        if (!enabled() || !previewLogos.needsLookup(m, lang)) return previewLogos.path(m, lang)
        storedLogoPath(ctx, m, lang)?.let { return it }
        val type = if (m.isTv) "tv" else "movie"
        val url = "https://api.themoviedb.org/3/$type/${m.tmdbId}/images?api_key=${Config.TMDB_KEY}&include_image_language=$lang,en,null"
        val body = validationClient.newCall(Request.Builder().url(url).build()).readPreviewResponse()?.body ?: return null
        val path = withContext(Dispatchers.Default) {
            val obj = runCatching { JSONObject(body) }.getOrNull()
            val logos = obj?.optJSONArray("logos") ?: return@withContext null
            if (obj.optInt("id") != m.tmdbId) return@withContext null
            logoFrom(logos, lang).orEmpty()
        } ?: return null
        previewLogos.put(m, lang, path)
        if (path.isBlank()) return null
        withContext(Dispatchers.IO) {
            PreviewStore.inFiles(ctx.filesDir).write(PreviewStore.logoKey(m.tmdbId, m.isTv, lang), path)
        }
        return path
    }

    private fun logoFrom(logos: org.json.JSONArray?, language: String): String? =
        TmdbExtraLogic.pickLogo((0 until (logos?.length() ?: 0)).mapNotNull { x ->
            logos?.optJSONObject(x)?.let { l -> TmdbExtraLogic.Logo(l.optString("file_path"), l.str("iso_639_1")?.takeUnless { it == "null" }, l.optDouble("vote_average", 0.0)) }
        }, language)

    fun cached(i: Item): Meta? = key(i).let { k ->
        val m = memGet(k) ?: slim[k] ?: (if (!enabled() || k in misses) provMem["P|$k"] else null)
        // A shared title/year cache must not supply a different provider's explicit TMDB ID.
        m?.takeIf { i.tmdb <= 0 || it.tmdbId <= 0 || i.tmdb == it.tmdbId }
    }

    /** Safe first frame while the verified movie's full record is read from disk. */
    internal fun cachedVerifiedMovie(item: Item): Meta? = cached(item)?.takeIf {
        !it.isTv && it.tmdbId > 0 && it.matchVersion >= DETAIL_MATCH_V && it.uiLang == Lang.code()
    }

    /** Catalogue identity reads the lightweight cache without changing the full metadata LRU order. */
    internal fun cachedMovieTmdbId(item: Item): Int {
        if (slim.isEmpty()) return 0
        val meta = slim[key(item)] ?: return 0
        val year = meta.year?.toIntOrNull()
        return if (!meta.isTv && (item.year == null || year == null || year == item.year)) meta.tmdbId else 0
    }

    fun missed(i: Item): Boolean = key(i) in misses

    private suspend fun get(url: String): String? = gate.withPermit { getNow(url) }

    private suspend fun getNow(url: String): String? =
        client.newCall(Request.Builder().url(url).build()).readMetadataBody()

    private suspend fun validationGet(url: String): String? = detailGate.withPermit {
        validationClient.newCall(Request.Builder().url(url).build()).readMetadataBody()
    }

    private val collections = ConcurrentHashMap<Int, List<TmdbExtraLogic.Part>>()
    private val reviews = ConcurrentHashMap<String, List<ReviewsLogic.Review>>()

    /** Reviews of a title from TMDB (English, as written there); kept in memory for this session. */
    suspend fun reviews(item: Item): List<ReviewsLogic.Review> {
        val m = cached(item) ?: return emptyList()
        val id = m.tmdbId.takeIf { it > 0 } ?: return emptyList()
        val key = (if (m.isTv) "tv" else "movie") + id
        reviews[key]?.let { return it }
        if (!enabled()) return emptyList()
        val body = getNow("https://api.themoviedb.org/3/" + (if (m.isTv) "tv" else "movie") + "/$id/reviews?api_key=${Config.TMDB_KEY}")
        val r = withContext(Dispatchers.Default) { ReviewsLogic.parse(body) }
        if (r.isNotEmpty()) reviews[key] = r
        return r
    }

    /** Movies of a TMDB collection (saga), in the app language; kept in memory for this session. */
    suspend fun collectionParts(id: Int): List<TmdbExtraLogic.Part> =
        withContext(Dispatchers.Default) { loadCollectionParts(id) }

    private suspend fun loadCollectionParts(id: Int): List<TmdbExtraLogic.Part> {
        collections[id]?.let { return it }
        if (!enabled()) return emptyList()
        val body = getNow("https://api.themoviedb.org/3/collection/$id?api_key=${Config.TMDB_KEY}&language=${Lang.tmdb()}") ?: return emptyList()
        val parts = runCatching {
            val a = JSONObject(body).optJSONArray("parts")
            (0 until (a?.length() ?: 0)).mapNotNull { x ->
                a?.optJSONObject(x)?.let { p ->
                    TmdbExtraLogic.Part(p.optInt("id"), p.optString("title").takeIf { it.isNotBlank() },
                        p.optString("original_title").takeIf { it.isNotBlank() }, p.optString("release_date").take(4).toIntOrNull())
                }
            }
        }.getOrDefault(emptyList())
        if (parts.isNotEmpty()) collections[id] = parts
        return parts
    }

    private fun dir(c: Context): File = File(c.filesDir, "meta3").also { it.mkdirs() }

    private suspend fun save(c: Context, k: String, m: Meta) = withContext(Dispatchers.IO) {
        saveLocks[(k.hashCode() and Int.MAX_VALUE) % saveLocks.size].withLock {
        // A slow, unverified background response may finish after a verified detail-page result.
        val current = slim[k]
        if (current != null && current.matchVersion >= DETAIL_MATCH_V &&
            (m.matchVersion < current.matchVersion || m.tmdbId != current.tmdbId)) return@withLock
        try {
            val j = JSONObject()
            j.put("ts", System.currentTimeMillis())
            j.put("tmdbId", m.tmdbId); j.put("isTv", m.isTv)
            j.put("poster", m.poster); j.put("backdrop", m.backdrop); j.put("overview", m.overview)
            j.put("rating", m.rating); j.put("year", m.year)
            j.put("genres", m.genres.joinToString("|")); j.put("runtime", m.runtime)
            j.put("trailer", m.trailerKey); j.put("trailerLang", m.trailerLang); j.put("imdbId", m.imdbId)
            j.put("imdbRating", m.imdbRating); j.put("rt", m.rtRating); j.put("ext", m.extended)
            j.put("gids", m.genreIds.joinToString(",")); j.put("lang", m.lang); j.put("votes", m.votes)
            j.put("countries", m.countries.joinToString(",")); j.put("ui", m.uiLang)
            j.put("chk", m.checked); j.put("v", MATCH_V); j.put("mv", m.matchVersion)
            j.put("age", m.age); j.put("agec", m.ageChecked)
            j.put("kw", m.keywords.joinToString("|")); j.put("xk", m.xmasKw)
            j.put("col", m.collectionId ?: 0); j.put("colName", m.collectionName); j.put("logo", m.logo)
            File(dir(c), k.hashCode().toString()).writeText(j.toString())
        } catch (e: Exception) {
        }
        }
    }

    private suspend fun load(c: Context, k: String): Meta? = withContext(Dispatchers.IO) {
        saveLocks[(k.hashCode() and Int.MAX_VALUE) % saveLocks.size].withLock {
        try {
            val f = File(dir(c), k.hashCode().toString())
            if (!f.exists()) return@withLock null
            val j = JSONObject(f.readText())
            if (System.currentTimeMillis() - j.optLong("ts") > TTL) return@withLock null
            // Not found earlier (often because of "DE - " before the title): try again with the improved search
            if (j.getInt("tmdbId") == -1 && j.optInt("v") < MATCH_V) return@withLock null
            Meta(
                j.getInt("tmdbId"), j.getBoolean("isTv"), j.str("poster"), j.str("backdrop"), j.str("overview"),
                j.dbl("rating"), j.str("year"),
                (j.str("genres") ?: "").split("|").filter { it.isNotBlank() },
                if (j.has("runtime") && !j.isNull("runtime")) j.getInt("runtime") else null,
                j.str("trailer"), j.str("imdbId"), j.str("imdbRating"), j.str("rt"), j.optBoolean("ext"),
                (j.str("gids") ?: "").split(",").mapNotNull { it.toIntOrNull() },
                j.str("lang"), votes = j.optInt("votes"),
                countries = (j.str("countries") ?: "").split(",").filter { it.isNotBlank() },
                uiLang = j.optString("ui", "de"),
                checked = j.optBoolean("chk"),
                age = j.str("age"), ageChecked = j.optBoolean("agec"), trailerLang = j.str("trailerLang"),
                keywords = (j.str("kw") ?: "").split("|").filter { it.isNotBlank() }, xmasKw = j.optBoolean("xk"),
                collectionId = j.optInt("col").takeIf { it > 0 }, collectionName = j.str("colName"), logo = j.str("logo"),
                matchVersion = j.optInt("mv")
            )
        } catch (e: Exception) {
            null
        }
        }
    }

    suspend fun basic(ctx: Context, i: Item): Meta? {
        if (!enabled() || i.kind == Kind.LIVE) return null
        val k = key(i)
        memGet(k)?.let { return it.takeIf { i.tmdb <= 0 || it.tmdbId <= 0 || i.tmdb == it.tmdbId } }
        if (k in misses) return null
        return withContext(Dispatchers.Default) {
            basicLocks.withTitle(k) { loadBasic(ctx, i, k) }
        }
    }

    private suspend fun loadBasic(ctx: Context, i: Item, k: String): Meta? {
        memGet(k)?.let { return it.takeIf { i.tmdb <= 0 || it.tmdbId <= 0 || i.tmdb == it.tmdbId } }
        if (k in misses) return null
        load(ctx, k)?.let {
            if (it.tmdbId == -1) {
                val verified = synchronized(mem) {
                    val current = slim[k]?.takeIf { found -> found.matchVersion >= DETAIL_MATCH_V }
                    if (current == null) { misses.add(k); missTs[k] = System.currentTimeMillis(); dirty = true }
                    current
                }
                return verified?.takeIf { found -> i.tmdb <= 0 || i.tmdb == found.tmdbId }
            }
            if (i.tmdb > 0 && it.tmdbId > 0 && i.tmdb != it.tmdbId) return null
            memPut(k, it)
            return (memGet(k) ?: slim[k] ?: it).takeIf { found -> i.tmdb <= 0 || found.tmdbId <= 0 || i.tmdb == found.tmdbId }
        }
        val tv = i.kind == Kind.SERIES
        val results = search(i, tv) ?: return null
        try {
            if (results.length() == 0) {
                val verified = synchronized(mem) {
                    val current = slim[k]?.takeIf { it.matchVersion >= DETAIL_MATCH_V }
                    if (current == null) { misses.add(k); missTs[k] = System.currentTimeMillis(); dirty = true }
                    current
                }
                if (verified != null) return verified.takeIf { i.tmdb <= 0 || i.tmdb == it.tmdbId }
                save(ctx, k, Meta(-1, tv, null, null, null, null, null))
                return null
            }
            // Do not blindly take the first hit: one with the same name wins (see MatchLogic)
            val cands = candidates(results, tv)
            val best = MatchLogic.pick(i.title, if (tv) null else i.year, cands) ?: return null
            val m = metaOf(results.getJSONObject(cands.indexOf(best)), tv)
            // A detail page may have verified this title while the background search was running.
            memGet(k)?.takeIf { it.matchVersion >= DETAIL_MATCH_V }?.let {
                return it.takeIf { i.tmdb <= 0 || i.tmdb == it.tmdbId }
            }
            memPut(k, m)
            slim[k]?.takeIf { it.matchVersion >= DETAIL_MATCH_V }?.let {
                return (memGet(k) ?: it).takeIf { found -> i.tmdb <= 0 || i.tmdb == found.tmdbId }
            }
            save(ctx, k, m)
            return m
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            return null
        }
    }

    /** TMDB search with a cleaned title (without "DE - " & co.); null = no response. */
    private suspend fun search(i: Item, tv: Boolean, language: String = Lang.tmdb(), validate: Boolean = false): org.json.JSONArray? {
        val q = URLEncoder.encode(MatchLogic.searchTitle(i.title), "UTF-8")
        val yr = if (!tv && i.year != null) "&year=${i.year}" else ""
        val url = "https://api.themoviedb.org/3/search/${if (tv) "tv" else "movie"}" +
            "?api_key=${Config.TMDB_KEY}&language=$language&query=$q$yr"
        val body = (if (validate) validationGet(url) else get(url)) ?: return null
        return try { JSONObject(body).getJSONArray("results") } catch (e: Exception) { null }
    }

    private fun candidates(r: org.json.JSONArray, tv: Boolean): List<MatchLogic.Candidate> =
        (0 until r.length()).map { x ->
            val o = r.getJSONObject(x)
            MatchLogic.Candidate(
                o.optInt("id"), o.str(if (tv) "name" else "title"), o.str(if (tv) "original_name" else "original_title"),
                o.str(if (tv) "first_air_date" else "release_date")?.take(4), o.optInt("vote_count")
            )
        }

    private fun metaOf(o: JSONObject, tv: Boolean): Meta {
        val gids = ArrayList<Int>()
        o.optJSONArray("genre_ids")?.let { g -> for (x in 0 until g.length()) gids.add(g.getInt(x)) }
        if (gids.isEmpty()) o.optJSONArray("genres")?.let { g ->
            for (x in 0 until g.length()) g.optJSONObject(x)?.optInt("id")?.takeIf { it > 0 }?.let(gids::add)
        }
        val countries = ArrayList<String>()
        if (tv) o.optJSONArray("origin_country")?.let { g -> for (x in 0 until g.length()) countries.add(g.getString(x)) }
        return Meta(
            o.getInt("id"), tv,
            o.str("poster_path")?.let { IMG + "w500" + it },
            o.str("backdrop_path")?.let { IMG + "w1280" + it },
            o.str("overview"),
            o.dbl("vote_average")?.takeIf { it > 0 },
            o.str(if (tv) "first_air_date" else "release_date")?.take(4),
            genreIds = gids, lang = o.str("original_language"), votes = o.optInt("vote_count"),
            countries = countries, uiLang = Lang.code()
        )
    }

    /**
     * Verify a movie only when its real detail page is opened. Search in the UI language and English, then check a
     * bounded number of candidate aliases. A failed lookup or ambiguous match leaves the existing cache untouched.
     */
    private sealed interface MovieCheck {
        data class Verified(val meta: Meta) : MovieCheck
        data class Unavailable(val stored: Meta?) : MovieCheck
        data object Ambiguous : MovieCheck
    }

    /** The real detail page can distinguish an uncertain match from a temporary network failure. */
    data class MovieDetail(val meta: Meta?, val allowFilmweb: Boolean)

    private suspend fun verifiedMovie(ctx: Context, item: Item): MovieCheck {
        val k = key(item)
        val prior = (memGet(k) ?: load(ctx, k) ?: slim[k])?.takeIf { it.tmdbId > 0 && !it.isTv }
        // A cached result from another playlist is not safe as an offline fallback when IDs conflict.
        val stored = prior?.takeIf { item.tmdb <= 0 || item.tmdb == it.tmdbId }
        if (stored != null && stored.matchVersion >= DETAIL_MATCH_V) {
            // The full file can survive a restart even if the old slim index did not finish saving.
            val (oldId, hadMiss) = synchronized(mem) {
                val previousId = slim[k]?.tmdbId
                val missed = misses.remove(k)
                missTs.remove(k); memPut(k, stored, allowVerifiedIdChange = true)
                previousId to missed
            }
            if ((oldId != null && oldId != stored.tmdbId) || hadMiss) {
                scheduleIndexSave(ctx)
                withContext(Dispatchers.Main) { Classifier.version++; matchRevision++ }
            }
            return MovieCheck.Verified(stored)
        }

        val retryKey = "$k|${item.tmdb}"
        val retry = synchronized(validationRetry) { validationRetry[retryKey] }
        if (retry != null && System.currentTimeMillis() < retry.until) {
            return if (retry.ambiguous) MovieCheck.Ambiguous else MovieCheck.Unavailable(stored)
        }
        val result = withTimeoutOrNull(10_000L) {
          try {
            val responses = coroutineScope {
                val local = async { search(item, false, validate = true) }
                val english = if (Lang.tmdb().equals("en-US", ignoreCase = true)) local
                    else async { search(item, false, "en-US", validate = true) }
                val l = local.await(); val e = english.await()
                if (l == null || e == null) null else l to e
            } ?: return@withTimeoutOrNull MovieCheck.Unavailable(stored)
            val (local, english) = responses
            val localCandidates = candidates(local, false)
            val englishCandidates = candidates(english, false)
            val all = LinkedHashMap<Int, MatchLogic.Candidate>()
            val aliases = HashMap<Int, MutableList<String>>()
            for (candidate in localCandidates) if (candidate.id > 0) all.putIfAbsent(candidate.id, candidate)
            for (candidate in englishCandidates) {
                if (candidate.id <= 0) continue
                all.putIfAbsent(candidate.id, candidate)
                val names = aliases.getOrPut(candidate.id) { ArrayList() }
                candidate.name?.let(names::add)
                candidate.original?.let(names::add)
            }
            if (all.isEmpty()) return@withTimeoutOrNull MovieCheck.Unavailable(stored)

            // Candidates from a different known year cannot match. Keep undated ones as they may be incomplete.
            val eligible = all.values.filter { item.year == null || it.year == null || it.year == item.year.toString() }
            val preferredId = item.tmdb.takeIf { it > 0 }
            // Never call a partial search unambiguous. With a provider ID, verify that candidate's own name and year.
            val toCheck = if (eligible.size <= MAX_ALIAS_CANDIDATES) eligible else {
                listOfNotNull(eligible.firstOrNull { it.id == preferredId }).takeIf { it.isNotEmpty() }
                    ?: return@withTimeoutOrNull MovieCheck.Unavailable(stored)
            }
            val direct = MatchLogic.pickVerified(item.title, item.year, toCheck, aliases, preferredId)
            val best = if (direct != null && preferredId != null) direct else {
                val aliasResults = coroutineScope {
                    toCheck.map { candidate -> async {
                        val body = validationGet("https://api.themoviedb.org/3/movie/${candidate.id}/alternative_titles?api_key=${Config.TMDB_KEY}")
                        TmdbAliasLogic.parse(body)?.let { candidate.id to it }
                    } }.awaitAll()
                }
                if (aliasResults.any { it == null }) return@withTimeoutOrNull MovieCheck.Unavailable(stored)
                for ((id, titles) in aliasResults.filterNotNull()) aliases.getOrPut(id) { ArrayList() }.addAll(titles)
                MatchLogic.pickVerified(item.title, item.year, toCheck, aliases, preferredId) ?: run {
                    // No match is incomplete information, not proof that an older result is wrong. A known
                    // provider-ID conflict or multiple exact matches is a real ambiguity.
                    val wanted = MatchLogic.norm(MatchLogic.searchTitle(item.title))
                    val matched = toCheck.filter { candidate ->
                        MatchLogic.sameTitle(item.title, candidate.name, candidate.original) ||
                            aliases[candidate.id].orEmpty().any { MatchLogic.norm(it) == wanted }
                    }
                    val byYear = if (item.year == null) matched else {
                        val exact = matched.filter { it.year?.toIntOrNull() == item.year }
                        exact.ifEmpty { matched.filter { it.year.isNullOrBlank() } }
                    }
                    val conflict = (preferredId != null && all.containsKey(preferredId)) || byYear.size > 1
                    return@withTimeoutOrNull if (conflict) MovieCheck.Ambiguous else MovieCheck.Unavailable(stored)
                }
            }
            val selected = if (stored?.tmdbId == best.id && !stored.isTv) stored else {
                val localIndex = localCandidates.indexOfFirst { it.id == best.id }
                val obj = if (localIndex >= 0) local.getJSONObject(localIndex) else {
                    val body = validationGet("https://api.themoviedb.org/3/movie/${best.id}?api_key=${Config.TMDB_KEY}&language=${Lang.tmdb()}")
                        ?: return@withTimeoutOrNull MovieCheck.Unavailable(stored)
                    JSONObject(body).takeIf { it.optInt("id") == best.id }
                        ?: return@withTimeoutOrNull MovieCheck.Unavailable(stored)
                }
                metaOf(obj, false)
            }
            val verified = selected.copy(matchVersion = DETAIL_MATCH_V)
            val (beforeId, hadMiss) = synchronized(mem) {
                val previousId = slim[k]?.tmdbId ?: prior?.tmdbId
                val previous = misses.remove(k)
                missTs.remove(k); memPut(k, verified, allowVerifiedIdChange = true)
                previousId to previous
            }
            save(ctx, k, verified)
            if ((beforeId != null && beforeId != verified.tmdbId) || hadMiss) scheduleIndexSave(ctx)
            if (beforeId != verified.tmdbId) withContext(Dispatchers.Main) { Classifier.version++; matchRevision++ }
            MovieCheck.Verified(verified)
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (_: Exception) {
            MovieCheck.Unavailable(stored)
        }
        } ?: MovieCheck.Unavailable(stored)
        synchronized(validationRetry) {
            when (result) {
                is MovieCheck.Unavailable, MovieCheck.Ambiguous -> validationRetry[retryKey] = ValidationCooldown(
                    System.currentTimeMillis() + 30_000L, result is MovieCheck.Ambiguous
                )
                is MovieCheck.Verified -> validationRetry.remove(retryKey)
            }
        }
        return result
    }

    /**
     * Stored match does not fit (different name, fewer seasons than in the playlist): search again and only switch to a
     * hit with the same name. Returns the new entry or null if there is no better one.
     */
    private suspend fun rematch(ctx: Context, i: Item, wrongId: Int): Meta? {
        val tv = i.kind == Kind.SERIES
        val r = search(i, tv) ?: return null
        return try {
            val cands = candidates(r, tv).filter { it.id != wrongId && MatchLogic.sameTitle(i.title, it.name, it.original) }
            val y = if (tv) null else i.year?.toString()
            val best = (cands.filter { y != null && it.year == y }.ifEmpty { cands }).maxByOrNull { it.votes } ?: return null
            val all = candidates(r, tv)
            val m = metaOf(r.getJSONObject(all.indexOfFirst { it.id == best.id }), tv)
            memPut(key(i), m)
            save(ctx, key(i), m)
            m
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            null
        }
    }

    suspend fun fillCountry(ctx: Context, i: Item) {
        val k = key(i)
        val m = memGet(k) ?: load(ctx, k) ?: return   // take the full entry, never the slim one (otherwise the description would be lost on the device)
        if (m.tmdbId <= 0) return
        if (m.countries.isNotEmpty()) {
            // Country is already on the device but missing in the slim cache: add it there (otherwise the title would come up again at every start)
            synchronized(mem) {
                val current = slim[k]
                if (current?.countries.isNullOrEmpty() && (current == null ||
                        (current.tmdbId == m.tmdbId && current.matchVersion <= m.matchVersion))) {
                    putSlim(k, slimOf(m)); dirty = true
                }
            }
            return
        }
        val type = if (m.isTv) "tv" else "movie"
        val body = get("https://api.themoviedb.org/3/$type/${m.tmdbId}?api_key=${Config.TMDB_KEY}") ?: return
        try {
            val o = JSONObject(body)
            val list = ArrayList<String>()
            if (m.isTv) o.optJSONArray("origin_country")?.let { a -> for (x in 0 until a.length()) list.add(a.getString(x)) }
            else o.optJSONArray("production_countries")?.let { a -> for (x in 0 until a.length()) list.add(a.getJSONObject(x).getString("iso_3166_1")) }
            val nm = m.copy(countries = if (list.isEmpty()) listOf("--") else list)
            memPut(k, nm)
            save(ctx, k, nm)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
        }
    }

    suspend fun movieDetail(ctx: Context, i: Item): MovieDetail =
        withContext(Dispatchers.Default) { loadMovieDetail(ctx, i) }

    private suspend fun loadMovieDetail(ctx: Context, i: Item): MovieDetail {
        if (!enabled()) return MovieDetail(providerMeta(ctx, i, true), true)
        return when (val check = verifiedMovie(ctx, i)) {
            is MovieCheck.Verified -> MovieDetail(extendKnown(ctx, i, check.meta, false, true), true)
            is MovieCheck.Unavailable -> MovieDetail(check.stored ?: providerMeta(ctx, i, true), true)
            MovieCheck.Ambiguous -> MovieDetail(providerMeta(ctx, i, true), false)
        }
    }

    /**
     * [needAge] = true only on the detail page (the title was opened): only then is the age rating asked for. In 1.4.4
     * it was asked for every title that got the focus (slideshow, billboard, rows, search), and every detail stored before
     * counted as outdated, which made browsing slow. Elsewhere the details come without the age rating.
     */
    suspend fun extended(ctx: Context, i: Item, rematched: Boolean = false, needAge: Boolean = false): Meta? =
        withContext(Dispatchers.Default) {
            extendedLocks.withTitle(key(i)) { loadExtended(ctx, i, rematched, needAge) }
        }

    private suspend fun loadExtended(ctx: Context, i: Item, rematched: Boolean, needAge: Boolean): Meta? {
        if (!enabled()) return providerMeta(ctx, i, needAge)
        val b = basic(ctx, i) ?: return providerMeta(ctx, i, needAge)
        return extendKnown(ctx, i, b, rematched, needAge)
    }

    private suspend fun extendKnown(ctx: Context, i: Item, b: Meta, rematched: Boolean, needAge: Boolean): Meta? {
        if (MetaFreshLogic.fresh(b.extended, b.uiLang == Lang.code(), b.checked, b.ageChecked, needAge)) return b
        val type = if (b.isTv) "tv" else "movie"
        // The age rating parts of the TMDB answer only when the title was opened
        val ratings = if (!needAge) "" else if (b.isTv) ",content_ratings" else ",release_dates"
        val country = AgeRatingLogic.country(Lang.tmdb())
        val body = getNow(
            "https://api.themoviedb.org/3/$type/${b.tmdbId}?api_key=${Config.TMDB_KEY}" +
                "&language=${Lang.tmdb()}&append_to_response=external_ids,videos,keywords,images$ratings&include_video_language=${Lang.code()},en,null" +
                    "&include_image_language=${Lang.code()},en,null"
        ) ?: return b
        var m = b
        try {
            val o = JSONObject(body)
            currentCoroutineContext().ensureActive()
            // Check the match: for series with more seasons in the playlist than at TMDB or a different name it was often
            // a wrong match (e.g. a popular spin-off instead of "Game of Thrones"). Then search again.
            // Alias-aware movie matches were already checked above; the legacy title-only rematch would undo them.
            if (!rematched && !(needAge && !b.isTv && b.matchVersion >= DETAIL_MATCH_V)) {
                val maxSeason = i.episodes.maxOfOrNull { it.season } ?: 0
                val nameOk = MatchLogic.sameTitle(
                    i.title, o.str(if (b.isTv) "name" else "title"), o.str(if (b.isTv) "original_name" else "original_title")
                )
                val seasonsOk = !b.isTv || MatchLogic.seasonsFit(maxSeason, o.optInt("number_of_seasons"))
                if (!nameOk || !seasonsOk) {
                    val better = rematch(ctx, i, b.tmdbId)
                    if (better != null && better.tmdbId != b.tmdbId) return loadExtended(ctx, i, rematched = true, needAge = needAge)
                }
            }
            val genres = ArrayList<String>()
            o.optJSONArray("genres")?.let { g ->
                for (x in 0 until g.length()) genres.add(g.getJSONObject(x).getString("name"))
            }
            val runtime: Int? = if (b.isTv)
                o.optJSONArray("episode_run_time")?.let { if (it.length() > 0) it.getInt(0) else null }
            else o.optInt("runtime").takeIf { it > 0 }
            val imdb = if (b.isTv) o.optJSONObject("external_ids")?.str("imdb_id") else o.str("imdb_id")
            // Trailer in the app language if TMDB has one, otherwise English, otherwise any (TrailerLogic.pick)
            val vids = ArrayList<TrailerLogic.Video>()
            o.optJSONObject("videos")?.optJSONArray("results")?.let { v ->
                for (x in 0 until v.length()) {
                    val e = v.getJSONObject(x)
                    vids.add(TrailerLogic.Video(e.optString("key"), e.optString("site"), e.optString("type"),
                        e.optString("iso_639_1").takeIf { it.isNotBlank() && it != "null" }, e.optBoolean("official")))
                }
            }
            val chosen = TrailerLogic.pick(vids, Lang.code())
            val trailer: String? = chosen?.key
            // Keywords (movies: keywords.keywords, series: keywords.results), collection, title logo: same request
            val kwJ = o.optJSONObject("keywords")?.let { it.optJSONArray("keywords") ?: it.optJSONArray("results") }
            val kw = TmdbExtraLogic.keywords((0 until (kwJ?.length() ?: 0)).mapNotNull { kwJ?.optJSONObject(it)?.optString("name") })
            val col = o.optJSONObject("belongs_to_collection")
            val logo = logoFrom(o.optJSONObject("images")?.optJSONArray("logos"), Lang.code())
            var ov = o.str("overview")?.takeIf { it.isNotBlank() }
            if (ov == null && Lang.code() != "en") {
                // TMDB has no text in this language: fetch the English text as a fallback (never keep the text of another language)
                ov = getNow("https://api.themoviedb.org/3/$type/${b.tmdbId}?api_key=${Config.TMDB_KEY}&language=en-US")
                    ?.let { runCatching { JSONObject(it).str("overview") }.getOrNull() }?.takeIf { it.isNotBlank() }
            }
            val age = if (needAge) AgeRatingLogic.pick(ageByCountry(o, b.isTv), country) else b.age
            m = b.copy(overview = ov ?: b.overview.takeIf { b.uiLang == Lang.code() }, genres = genres, runtime = runtime,
                trailerKey = trailer, trailerLang = chosen?.lang, imdbId = imdb, uiLang = Lang.code(), checked = true, age = age, ageChecked = needAge || b.ageChecked,
                keywords = kw, xmasKw = TmdbExtraLogic.isXmas(kw), collectionId = col?.optInt("id")?.takeIf { it > 0 },
                collectionName = col?.optString("name")?.takeIf { it.isNotBlank() }, logo = logo)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
        }
        if (Config.OMDB_KEY.isNotBlank() && m.imdbId != null) {
            val ob = getNow("https://www.omdbapi.com/?apikey=${Config.OMDB_KEY}&i=${m.imdbId}")
            try {
                if (ob != null) {
                    val o = JSONObject(ob)
                    val ir = o.str("imdbRating")?.takeIf { it != "N/A" }
                    var rt: String? = null
                    o.optJSONArray("Ratings")?.let { ra ->
                        for (x in 0 until ra.length()) {
                            val r = ra.getJSONObject(x)
                            if (r.optString("Source") == "Rotten Tomatoes") rt = r.optString("Value")
                        }
                    }
                    m = m.copy(imdbRating = ir, rtRating = rt, age = m.age ?: if (needAge) AgeRatingLogic.omdb(o.str("Rated"), country) else null)
                }
            } catch (e: Exception) {
            }
        }
        currentCoroutineContext().ensureActive()
        m = m.copy(extended = true)
        memPut(key(i), m)
        save(ctx, key(i), m)
        return m
    }

    /**
     * Age ratings per country from a TMDB detail answer: "content_ratings" for series, "release_dates" for movies.
     * Unknown or broken parts are skipped.
     */
    private fun ageByCountry(o: JSONObject, tv: Boolean): Map<String, String> {
        val out = HashMap<String, String>()
        val res = o.optJSONObject(if (tv) "content_ratings" else "release_dates")?.optJSONArray("results") ?: return out
        for (x in 0 until res.length()) {
            val r = res.optJSONObject(x) ?: continue
            val cc = r.optString("iso_3166_1").uppercase()
            if (cc.isEmpty()) continue
            val cert = if (tv) r.optString("rating") else {
                val dates = ArrayList<Pair<Int, String>>()
                r.optJSONArray("release_dates")?.let { d ->
                    for (y in 0 until d.length()) d.optJSONObject(y)?.let { dates.add(it.optInt("type") to it.optString("certification")) }
                }
                AgeRatingLogic.movieCert(dates)
            }
            if (!cert.isNullOrBlank()) out[cc] = cert
        }
        return out
    }

    private val tvSeasonMem = ConcurrentHashMap<String, List<EpisodeLogic.TmdbSeason>>()

    /**
     * Seasons of a series according to TMDB (number, episode count, name) – for long seasons like One Piece,
     * which the provider delivers as a single season. Remembered on the device for 3 days (running series get new episodes).
     */
    suspend fun tvSeasons(ctx: Context, tmdbId: Int): List<EpisodeLogic.TmdbSeason> {
        if (tmdbId <= 0 || !enabled()) return emptyList()
        val k = "$tmdbId|${Lang.code()}"
        tvSeasonMem[k]?.let { return it }
        val f = withContext(Dispatchers.IO) { File(dir(ctx), "tvs_" + k.hashCode()) }
        fun parse(body: String): List<EpisodeLogic.TmdbSeason> {
            val out = ArrayList<EpisodeLogic.TmdbSeason>()
            JSONObject(body).optJSONArray("seasons")?.let { a ->
                for (x in 0 until a.length()) {
                    val o = a.getJSONObject(x)
                    out.add(EpisodeLogic.TmdbSeason(o.optInt("season_number"), o.optInt("episode_count"), o.str("name")))
                }
            }
            return out
        }
        val cached = withContext(Dispatchers.IO) {
            runCatching { if (f.exists() && System.currentTimeMillis() - f.lastModified() < 3L * 24 * 3600 * 1000) parse(f.readText()) else null }.getOrNull()
        }
        if (cached != null) { tvSeasonMem[k] = cached; return cached }
        val body = getNow("https://api.themoviedb.org/3/tv/$tmdbId?api_key=${Config.TMDB_KEY}&language=${Lang.tmdb()}") ?: return emptyList()
        val res = withContext(Dispatchers.Default) { runCatching { parse(body) }.getOrDefault(emptyList()) }
        if (res.isNotEmpty()) {
            tvSeasonMem[k] = res
            withContext(Dispatchers.IO) { runCatching { f.writeText(body) } }
        }
        return res
    }

    suspend fun season(tmdbId: Int, season: Int, imdbId: String?): List<EpMeta> =
        withContext(Dispatchers.Default) { loadSeason(tmdbId, season, imdbId) }

    private suspend fun loadSeason(tmdbId: Int, season: Int, imdbId: String?): List<EpMeta> {
        val k = "$tmdbId|$season|${imdbId ?: ""}|${Lang.code()}"
        seasons[k]?.let { return it }
        val body = getNow("https://api.themoviedb.org/3/tv/$tmdbId/season/$season?api_key=${Config.TMDB_KEY}&language=${Lang.tmdb()}")
            ?: return emptyList()
        val out = ArrayList<EpMeta>()
        try {
            val arr = JSONObject(body).optJSONArray("episodes")
            if (arr != null) for (x in 0 until arr.length()) {
                val ep = arr.getJSONObject(x)
                out.add(
                    EpMeta(
                        ep.optInt("episode_number"), ep.str("name"), ep.str("overview"),
                        ep.str("still_path")?.let { IMG + "w300" + it },
                        ep.dbl("vote_average")?.takeIf { it > 0 }, null,
                        if (ep.has("runtime") && !ep.isNull("runtime")) ep.getInt("runtime") else null,
                        ep.str("air_date")
                    )
                )
            }
        } catch (e: Exception) {
        }
        if (Lang.code() != "en" && out.any { it.overview.isNullOrBlank() }) {
            // fill in missing episode texts from English
            val eb = getNow("https://api.themoviedb.org/3/tv/$tmdbId/season/$season?api_key=${Config.TMDB_KEY}&language=en-US")
            val en = HashMap<Int, String>()
            try {
                val arr = JSONObject(eb ?: "{}").optJSONArray("episodes")
                if (arr != null) for (x in 0 until arr.length()) {
                    val ep = arr.getJSONObject(x); val t = ep.str("overview")
                    if (!t.isNullOrBlank()) en[ep.optInt("episode_number")] = t
                }
            } catch (e: Exception) {
            }
            for (x in out.indices) if (out[x].overview.isNullOrBlank()) en[out[x].num]?.let { out[x] = out[x].copy(overview = it) }
        }
        var res: List<EpMeta> = out
        if (Config.OMDB_KEY.isNotBlank() && imdbId != null && out.isNotEmpty()) {
            val ob = getNow("https://www.omdbapi.com/?apikey=${Config.OMDB_KEY}&i=$imdbId&Season=$season")
            try {
                if (ob != null) {
                    val arr = JSONObject(ob).optJSONArray("Episodes")
                    val map = HashMap<Int, String>()
                    if (arr != null) for (x in 0 until arr.length()) {
                        val ep = arr.getJSONObject(x)
                        val n = ep.optString("Episode").toIntOrNull()
                        val r = ep.optString("imdbRating")
                        if (n != null && r.isNotBlank() && r != "N/A") map[n] = r
                    }
                    res = out.map { it.copy(imdb = map[it.num]) }
                }
            } catch (e: Exception) {
            }
        }
        if (res.isNotEmpty()) seasons[k] = res
        return res
    }
}
