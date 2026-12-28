package com.ipvio.stream

import android.content.Context
import android.util.Xml
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshots.Snapshot
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import okhttp3.Request
import org.json.JSONObject
import org.xmlpull.v1.XmlPullParser
import java.io.BufferedInputStream
import java.io.InputStream
import java.text.SimpleDateFormat
import java.util.Date
import java.util.TimeZone
import java.util.zip.GZIPInputStream

private val FMT = object : ThreadLocal<HashMap<String, SimpleDateFormat>>() {
    override fun initialValue() = HashMap<String, SimpleDateFormat>()
}

private fun fmt(pattern: String): SimpleDateFormat {
    val loc = Lang.locale()
    val m = FMT.get()!!
    val f = m.getOrPut(pattern + "|" + loc.toLanguageTag()) { SimpleDateFormat(pattern, loc) }
    f.timeZone = epgZone()
    return f
}

/** Time zone for all clock times (setting "Time zone" under Language & Region; default: system time of the device). */
fun epgZone(): TimeZone = General.zone()

/** Clock time in the chosen format (24 h / 12 h) and in the chosen time zone. The formatters are reused per thread. */
fun hhmm(sec: Long): String = fmt(SettingsLogic.timePattern(General.timeFmt, General.sys24)).format(Date(sec * 1000))

/** Day "Mo 19.10." in the chosen time zone and language. */
fun dayLabel(sec: Long): String = fmt("EE dd.MM.").format(Date(sec * 1000))

/** Shared network access for program info: one client (connections are reused) and at most 6 requests at the same time. */
object EpgNet {
    val client = Net.withTimeouts(8, 12)
    val gate = Semaphore(6)

    suspend fun fetch(url: String): String? = gate.withPermit {
        withContext(Dispatchers.IO) {
            try {
                client.newCall(Request.Builder().url(url).build()).execute().use { r -> if (r.isSuccessful) r.body?.string() else null }
            } catch (e: Exception) {
                null
            }
        }
    }
}

object Xmltv {
    var status by mutableStateOf("Noch nicht geladen")
        private set
    var channelCount by mutableStateOf(0)
        private set
    var revision by mutableIntStateOf(0)
        private set
    private class Schedule(
        val programmes: Map<String, List<EpgEntry>> = emptyMap(),
        val redirects: Map<String, String> = emptyMap(),
        val matchedItems: Map<String, String> = emptyMap()
    ) {
        fun channel(id: String): List<EpgEntry>? {
            val key = id.lowercase()
            return programmes[key] ?: redirects[key]?.let(programmes::get)
        }

        fun item(item: Item): List<EpgEntry>? =
            if (item.tvgId != null) channel(item.tvgId) else matchedItems[item.id]?.let(programmes::get)
    }

    private class Published(val key: String = "", val schedule: Schedule = Schedule(), val startup: Boolean = false)
    @Volatile private var published = Published()
    private val client = Net.withTimeouts(20, 180)
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val cacheWrite = Mutex()
    private const val RETRY_INTERVAL_MS = 60_000L
    private const val RETRY_MEMORY_CHECKS = 3
    private const val RETRY_HEAP_LIMIT = 0.60
    private var job: Job? = null
    private var request = 0L

    private fun prefs(c: Context) = c.getSharedPreferences("ipvio_epg", Context.MODE_PRIVATE)
    fun customUrl(c: Context): String = prefs(c).getString("custom", "") ?: ""
    fun setCustom(c: Context, u: String) { prefs(c).edit().putString("custom", u.trim()).apply() }

    fun has(id: String?): Boolean = id != null && fullSchedule().channel(id) != null
    fun forChannel(id: String?): List<EpgEntry> = id?.let(fullSchedule()::channel).orEmpty()

    /** Program of a channel: by its tvg-id, or (T-067) by the guide channel its name was matched with. */
    fun forItem(i: Item): List<EpgEntry> = fullSchedule().item(i).orEmpty()
    fun hasItem(i: Item): Boolean = fullSchedule().item(i) != null

    private val emptySchedule = Schedule()
    private fun fullSchedule(): Schedule = published.let { if (it.startup) emptySchedule else it.schedule }

    /** Only for screens showing ongoing and upcoming programmes. No schedule or archive uses this as a full result. */
    fun startupFor(item: Item, variants: List<Item> = emptyList()): List<EpgEntry>? {
        val snapshot = published.takeIf { it.startup }?.schedule ?: return null
        val now = System.currentTimeMillis() / 1000
        fun upcoming(channel: Item): List<EpgEntry>? {
            val rows = snapshot.item(channel) ?: return null
            return when {
                rows.all { it.end > now } -> rows
                else -> rows.filter { it.end > now }.takeIf { it.isNotEmpty() }
            }
        }
        return upcoming(item) ?: variants.firstNotNullOfOrNull { if (it.id != item.id) upcoming(it) else null }
    }

    @Synchronized
    private fun update(id: Long, message: String, next: Published? = null) {
        if (id != request) return
        if (next != null) {
            published = next
            // The next guide frame must use the new XMLTV data instead of a pre-refresh provider response.
            Epg.trim()
            EpgFull.trim()
        }
        Snapshot.withMutableSnapshot {
            if (next != null) {
                channelCount = next.schedule.programmes.size
                revision++
            }
            status = message
        }
    }

    /**
     * Loads the XMLTV program for the visible channels (hidden languages do not even arrive).
     * Schedule previews store a short description in memory. Longer descriptions use a bounded disk cache.
     */
    /** [delayMs]: at app start the guide waits a little so the home screen and the playlist get the CPU first. */
    @Synchronized
    fun start(c: Context, urls: List<String>, items: List<Item>, delayMs: Long = 0L) {
        val all = (urls + listOf(customUrl(c))).filter { it.startsWith("http") }.distinct()
        val profile = Profiles.active
        val cacheDir = c.cacheDir
        val id = ++request
        job?.cancel()
        // The import and its delayed retry can outlive a VOD refresh. Capture only channels.
        val liveItems = when {
            all.isEmpty() -> emptyList()
            items.all { it.kind == Kind.LIVE } -> items
            else -> items.filter { it.kind == Kind.LIVE }
        }
        job = scope.launch {
            if (all.isEmpty()) {
                update(id, "Keine EPG-Adresse gefunden", Published())
                return@launch
            }
            if (liveItems.isEmpty()) {
                update(id, "Playlist enthält keine Sender-IDs (tvg-id)", Published())
                return@launch
            }
            val chans = liveItems.map { EpgMatchLogic.Channel(it.id, it.title, it.tvgId, it.lang) }
            val key = XmltvStartupCache.key(profile, all, chans)
            val cache = XmltvStartupCache(cacheDir)
            if (published.key != key) {
                val saved = cache.read(key, System.currentTimeMillis() / 1000)
                val initial = if (saved != null) Schedule(saved.programmes, saved.redirects, saved.matchedItems) else emptySchedule
                val message = if (saved == null) "Wird geladen …" else "Gespeichertes TV-Programm wird angezeigt. Aktualisierung läuft …"
                update(id, message, Published(key, initial, startup = saved != null))
            } else {
                val message = if (published.startup) "Gespeichertes TV-Programm wird angezeigt. Aktualisierung läuft …" else "Wird geladen …"
                update(id, message)
            }
            if (delayMs > 0) delay(delayMs)
            val wanted = liveItems.mapNotNull { it.tvgId?.lowercase() }.toHashSet()
            // Channels with archive (catchup): also keep past shows (at most 7 days, memory)
            val past = HashMap<String, Int>()
            for (it in liveItems) {
                val id = it.tvgId ?: continue
                val d = Catchup.of(it)?.days ?: continue
                val k = id.lowercase()
                past[k] = maxOf(past[k] ?: 0, d.coerceAtMost(7))
            }
            val context = currentCoroutineContext()
            suspend fun importSchedule(retry: Boolean): Boolean {
                val retention = XmltvRetention(System.currentTimeMillis() / 1000)
                val map = retention.programmes
                // The retry keeps its shortened guide intact. For a same-source reload, release the old
                // full schedule only if the two generations start to crowd each other out.
                var canCompact = !retry && published.key == key && !published.startup
                fun compactPrevious() {
                    if (!canCompact) return
                    canCompact = false
                    val old = published.schedule
                    if (old.programmes.isEmpty()) return
                    val fallback = retention.fallback(old.programmes) { context.ensureActive() }
                    update(id, "Wird geladen …", Published(key, Schedule(fallback, old.redirects, old.matchedItems)))
                }
                if (Mem.heapTight(RETRY_HEAP_LIMIT)) compactPrevious()
                val red = HashMap<String, String>()
                val bi = HashMap<String, String>()
                var err: String? = null
                EpgDescriptions.create(cacheDir).use { descriptions ->
                    for (u in all) {
                        context.ensureActive()
                        try {
                            if (parse(u, wanted, retention, past, chans, red, bi, descriptions, ::compactPrevious)) break
                        } catch (e: CancellationException) {
                            throw e
                        } catch (e: Exception) {
                            err = if (e is PlaylistError) e.message else e.javaClass.simpleName
                        }
                    }
                    context.ensureActive()
                    // Leave the shortened schedule and its descriptions available if the retry cannot replace it.
                    if (retry && (retention.shortened || err != null || map.isEmpty())) return retention.shortened
                    if (map.isNotEmpty()) descriptions?.publish()
                }
                val truncated = retention.shortened
                if (map.isEmpty()) {
                    val message = if (published.startup) "Aktualisierung fehlgeschlagen. Gespeichertes TV-Programm wird angezeigt."
                        else "Keine Programmdaten erhalten (${err ?: "leer"})"
                    update(id, message)
                    return truncated
                }

                for (entries in map.values) {
                    context.ensureActive()
                    entries.sortBy(EpgEntry::start)
                }
                val schedule = Schedule(map, red, bi)
                val message = if (truncated) "Geladen: ${map.size} Sender mit Programm (gekürzt, Speicher knapp)"
                    else "Geladen: ${map.size} Sender mit Programm"
                update(id, message, Published(key, schedule))
                if (red.isNotEmpty() || bi.isNotEmpty()) Diag.note("Guide: ${red.size} channels matched by a similar ID or name, ${bi.size} channels without tvg-id matched by name")
                if (err == null) cacheWrite.withLock {
                    cache.write(key, map, red, bi, System.currentTimeMillis() / 1000) { context.ensureActive() }
                }
                return truncated
            }

            if (!importSchedule(retry = false)) return@launch
            repeat(RETRY_MEMORY_CHECKS) {
                delay(RETRY_INTERVAL_MS)
                if (!AppNav.playing && !LiveHold.active() && !Mem.heapTight(RETRY_HEAP_LIMIT)) {
                    importSchedule(retry = true)
                    return@launch
                }
            }
        }
    }

    private const val MAX_DESC = 400

    private fun shortDesc(d: String): String =
        if (d.length <= MAX_DESC) d else d.substring(0, d.lastIndexOf(' ', MAX_DESC).takeIf { it > MAX_DESC / 2 } ?: MAX_DESC) + " …"

    private suspend fun parse(
        url: String, wantedIds: Set<String>, retention: XmltvRetention, past: Map<String, Int>,
        chans: List<EpgMatchLogic.Channel> = emptyList(), red: HashMap<String, String> = HashMap(), bi: HashMap<String, String> = HashMap(),
        descriptions: EpgDescriptions?, compactPrevious: () -> Unit
    ): Boolean {
        // T-067: the <channel> elements come before the programmes (XMLTV order); collected first, matched at the first programme
        val guide = HashMap<String, List<String>>()
        var wanted: Set<String> = wantedIds
        var matched = false
        val context = currentCoroutineContext()
        client.newCall(Request.Builder().url(url).build()).execute().use { r ->
            if (!r.isSuccessful) throw PlaylistError("HTTP ${r.code}")
            var ins: InputStream = BufferedInputStream((r.body ?: throw PlaylistError("leer")).byteStream())
            ins.mark(2)
            val b1 = ins.read()
            val b2 = ins.read()
            ins.reset()
            if (b1 == 0x1f && b2 == 0x8b) ins = GZIPInputStream(ins)
            val p = Xml.newPullParser()
            p.setInput(ins, null)
            val now = retention.now
            var pool = StringPool()
            var seen = 0
            var ev = p.eventType
            while (ev != XmlPullParser.END_DOCUMENT) {
                if (ev == XmlPullParser.START_TAG && p.name == "channel" && !matched) {
                    val id = p.getAttributeValue(null, "id")?.trim()
                    val names = ArrayList<String>(2)
                    var inner = p.next()
                    while (!(inner == XmlPullParser.END_TAG && p.name == "channel") && inner != XmlPullParser.END_DOCUMENT) {
                        // Plain text of the tag (never throws, unlike nextText() on a tag with child elements)
                        if (inner == XmlPullParser.START_TAG && p.name == "display-name" && names.size < 4) {
                            inner = p.next()
                            if (inner == XmlPullParser.TEXT) { p.text?.trim()?.takeIf { it.isNotEmpty() }?.let { names.add(it) } }
                            continue
                        }
                        inner = p.next()
                    }
                    if (!id.isNullOrEmpty()) guide[id] = names
                }
                if (ev == XmlPullParser.START_TAG && p.name == "programme" && !matched) {
                    matched = true
                    if (chans.isNotEmpty() && guide.isNotEmpty()) {
                        val m = EpgMatchLogic.match(chans, guide, red.keys + bi.keys)
                        red.putAll(m.redirect)
                        bi.putAll(m.byItem)
                        wanted = wantedIds + m.targets
                    }
                    guide.clear()
                }
                if (ev == XmlPullParser.START_TAG && p.name == "programme") {
                    val ch = p.getAttributeValue(null, "channel")?.lowercase()?.takeIf(wanted::contains)
                    val archiveDays = ch?.let(past::get) ?: 0
                    val window = ch?.let { channel ->
                        xmltvProgrammeTimes(p.getAttributeValue(null, "start"), p.getAttributeValue(null, "stop"), now, archiveDays)
                            ?.takeIf { retention.accepts(channel, it.first, it.second, archiveDays) }
                    }
                    var title = ""
                    var desc = ""
                    val depth = p.depth
                    var inner = p.next()
                    while (!(inner == XmlPullParser.END_TAG && p.depth == depth) && inner != XmlPullParser.END_DOCUMENT) {
                        if (window != null && inner == XmlPullParser.START_TAG && p.depth == depth + 1) {
                            if (p.name == "title" && title.isEmpty()) title = p.nextText()
                            else if (p.name == "desc" && desc.isEmpty()) desc = p.nextText()
                        }
                        inner = p.next()
                    }
                    if (ch != null && window != null) {
                        val longDescription = if (desc.length > MAX_DESC) descriptions?.write(desc) else null
                        retention.add(ch, EpgEntry(pool.of(title), shortDesc(desc), window.first, window.second, longDescription), archiveDays)
                    }
                    // Memory is getting tight: first keep fewer shows per channel (the next hours stay), only then stop.
                    // Before, parsing stopped at once and the channels further down in the file had no program at all.
                    if (++seen % 5000 == 0) {
                        context.ensureActive()
                        if (Mem.heapTight(0.70)) {
                            compactPrevious()
                            pool = StringPool()
                            if (!retention.reduce { context.ensureActive() }) return true
                        }
                    }
                }
                ev = p.next()
            }
        }
        return false
    }
}

/** Small cache with an upper limit: the most recently used entries stay, the oldest drop out. */
class LruCache<K, V>(private val max: Int) {
    private val map = object : LinkedHashMap<K, V>(64, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<K, V>?) = size > max
    }
    @Synchronized operator fun get(k: K): V? = map[k]
    @Synchronized operator fun set(k: K, v: V) { map[k] = v }
    @Synchronized fun clear() = map.clear()
}

object Epg {
    private val cache = LruCache<String, Pair<Long, List<EpgEntry>>>(400)
    // Remember full-table fallbacks (including misses) briefly to avoid re-querying on each focus change.
    private val visibleCache = LruCache<Pair<Long, String>, Pair<Long, List<EpgEntry>>>(250)
    private val visibleGeneration = java.util.concurrent.atomic.AtomicLong()
    private val visibleLocks = Array(32) { Mutex() }
    private val visibleTableGate = Semaphore(2)
    @Synchronized fun trim() { visibleGeneration.incrementAndGet(); cache.clear(); visibleCache.clear() }
    private val LIVE_RE = Regex("""^(https?://[^/]+)/(?:live/)?([^/]+)/([^/]+)/(\d+)(?:\.\w+)?(?:\?.*)?$""")

    fun supported(item: Item): Boolean = LIVE_RE.matches(item.url) || Xmltv.hasItem(item)

    /** Address of the Xtream program query [action] for a channel or null if the channel has no Xtream address. */
    internal fun xtreamApi(item: Item, action: String): String? {
        val p = LIVE_RE.find(item.url)?.groupValues ?: return null
        return "${p[1]}/player_api.php?username=${p[2]}&password=${p[3]}&action=$action&stream_id=${p[4]}"
    }

    /** Reads "epg_listings" of an Xtream response; broken entries are skipped. Result sorted by start time. */
    internal fun parseListings(body: String, keep: (start: Long, end: Long) -> Boolean = { _, _ -> true }): List<EpgEntry> {
        val out = ArrayList<EpgEntry>()
        try {
            val a = JSONObject(body).optJSONArray("epg_listings")
            if (a != null) for (x in 0 until a.length()) {
                val o = a.getJSONObject(x)
                val s = o.optString("start_timestamp").toLongOrNull() ?: continue
                val e = o.optString("stop_timestamp").toLongOrNull() ?: continue
                if (!epgSane(s, e) || !keep(s, e)) continue
                out.add(EpgEntry(decodeXtreamText(o.optString("title")), decodeXtreamText(o.optString("description")), s, e))
            }
        } catch (e: Exception) {
        }
        out.sortBy { it.start }
        return out
    }

    /** Running and upcoming shows, with a fallback to another stream in the same channel bundle. */
    suspend fun now(item: Item, variants: List<Item>): List<EpgEntry> {
        if (variants.isEmpty()) return now(item)
        Xmltv.startupFor(item, variants)?.let { return it }
        val now = System.currentTimeMillis() / 1000
        return withContext(Dispatchers.Default) {
            channelSchedule(item, variants, now, Xmltv::forItem) { now(it) }.filter { it.end > now }.take(8)
        }
    }

    /** Running and upcoming shows of a channel. Order: cache, loaded XMLTV (immediately), then Xtream query. */
    suspend fun now(item: Item): List<EpgEntry> {
        val nowMs = System.currentTimeMillis()
        val nowSec = nowMs / 1000
        cache[item.id]?.let { if (nowMs - it.first < 120_000) return it.second }
        Xmltv.startupFor(item)?.let { return it }
        // Everything below (XMLTV filter, JSON parsing, Base64) runs off the main thread, whoever calls this
        return withContext(Dispatchers.Default) { nowFresh(item, nowMs, nowSec) }
    }

    private suspend fun nowFresh(item: Item, nowMs: Long, nowSec: Long): List<EpgEntry> {
        val local = Xmltv.forItem(item).filter { it.end > nowSec }
        if (local.isNotEmpty() && current(local) != null) return local.take(8).also { cache[item.id] = nowMs to it }
        val url = xtreamApi(item, "get_short_epg")
        if (url != null) {
            val body = EpgNet.fetch("$url&limit=8")
            if (body != null) {
                val out = parseListings(body)
                if (out.isNotEmpty()) { cache[item.id] = nowMs to out; return out }
            }
        }
        return local.take(8)
    }

    /** Cached result of [now] if it is still fresh, without any lookup or network (cheap enough for composition). */
    fun peek(item: Item): List<EpgEntry>? {
        val c = cache[item.id] ?: return null
        return if (System.currentTimeMillis() - c.first < 120_000) c.second else null
    }

    private fun visibleResult(item: Item) = visibleCache[visibleGeneration.get() to item.url]
        ?.takeIf { System.currentTimeMillis() - it.first < 120_000 }?.second

    /** Composition reads at most eight short entries. Archive scans are kept on the worker dispatcher. */
    internal fun initialVisibleGuide(item: Item, now: Long): ChannelNowNext? {
        val small = visibleResult(item)?.takeIf { it.isNotEmpty() } ?: Xmltv.startupFor(item)
            ?: peek(item)?.take(8) ?: return null
        return ChannelNowNext.at(small, now)
    }

    /** A full guide or a saved preview can already contain the programme missing from the short provider feed. */
    private fun cachedVisibleGuide(item: Item, now: Long): ChannelNowNext? {
        var upcoming: ChannelNowNext? = null
        for (rows in listOf(Xmltv.forItem(item), Xmltv.startupFor(item), EpgFull.peek(item), visibleResult(item), peek(item))) {
            if (rows.isNullOrEmpty()) continue
            val guide = ChannelNowNext.at(rows, now)
            if (guide.current != null) return guide
            if (upcoming == null && guide.next.isNotEmpty()) upcoming = guide
        }
        return upcoming
    }

    private fun visibleLock(item: Item) = visibleLocks[Math.floorMod(item.url.hashCode(), visibleLocks.size)]

    /** Caller holds this stream's lock. */
    private suspend fun visibleTable(item: Item, now: Long): List<EpgEntry> {
        visibleResult(item)?.let { return it }
        val key = visibleGeneration.get() to item.url
        val url = xtreamApi(item, "get_simple_data_table") ?: return emptyList()
        val rows = visibleTableGate.withPermit { streamPreview(url, now) }
        visibleCache[key] = System.currentTimeMillis() to rows
        return rows
    }

    /** Reading directly from the socket also bounds memory with providers that ignore the short guide's limit. */
    private suspend fun streamPreview(url: String, now: Long): List<EpgEntry> = EpgNet.gate.withPermit {
        withContext(Dispatchers.IO) {
            val context = currentCoroutineContext()
            try {
                EpgNet.client.newCall(Request.Builder().url(url).build()).execute().use { response ->
                    val body = response.body
                    if (!response.isSuccessful || body == null) emptyList()
                    else readXtreamGuidePreview(body.charStream(), now) { context.ensureActive() }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                emptyList()
            }
        }
    }

    internal suspend fun visibleGuide(item: Item, variants: List<Item>): ChannelNowNext = withContext(Dispatchers.Default) {
        val now = System.currentTimeMillis() / 1000
        visibleChannelGuide(item, variants, { cachedVisibleGuide(it, now) }, { LIVE_RE.matches(it.url) }) { channel ->
            // A simultaneous lookup by the focused panel and the visible row shares the same provider result.
            visibleLock(channel).withLock {
                val nowMs = System.currentTimeMillis()
                val sec = nowMs / 1000
                visibleResult(channel)?.let { return@withLock ChannelNowNext.at(it, sec) }
                val generation = visibleGeneration.get()
                val short = peek(channel) ?: xtreamApi(channel, "get_short_epg")?.let { url ->
                    val rows = streamPreview("$url&limit=8", sec)
                    synchronized(this@Epg) {
                        if (rows.isNotEmpty() && generation == visibleGeneration.get()) cache[channel.id] = nowMs to rows
                    }
                    rows
                }.orEmpty()
                val rows = fillCurrentProgramme(short, sec) { visibleTable(channel, sec) }
                ChannelNowNext.at(rows, System.currentTimeMillis() / 1000)
            }
        }
    }

    internal suspend fun visibleDescription(item: Item, variants: List<Item>, programme: EpgEntry): EpgEntry = withContext(Dispatchers.Default) {
        val candidates = (listOf(item) + variants).distinctBy { it.id }
        fun detail(rows: List<EpgEntry>?) = rows?.firstOrNull {
            it.start == programme.start && it.title == programme.title && it.desc.isNotBlank()
        }
        for (channel in candidates) {
            val match = detail(Xmltv.forItem(channel)) ?: detail(EpgFull.peek(channel))
                ?: detail(visibleResult(channel)) ?: detail(Xmltv.startupFor(channel)) ?: detail(peek(channel))
            if (match != null) return@withContext match
        }
        for (channel in guideProviderStreams(candidates) { LIVE_RE.matches(it.url) }) {
            currentCoroutineContext().ensureActive()
            val rows = visibleLock(channel).withLock { visibleTable(channel, System.currentTimeMillis() / 1000) }
            detail(rows)?.let { return@withContext it }
        }
        programme
    }

    fun current(list: List<EpgEntry>): EpgEntry? {
        val n = System.currentTimeMillis() / 1000
        return list.firstOrNull { n >= it.start && n < it.end }
    }
}

data class Seg(val label: String, val start: Long, val end: Long)

object IntroDb {
    private val client = Net.base

    suspend fun get(tmdbId: Int, season: Int, episode: Int, durMs: Long): List<Seg> {
        val tv = if (season > 0 && episode > 0) "&season=$season&episode=$episode" else ""
        val url = "https://api.theintrodb.org/v3/media?tmdb_id=$tmdbId$tv&duration_ms=$durMs"
        val body = withContext(Dispatchers.IO) {
            try {
                client.newCall(Request.Builder().url(url).build()).execute().use { r ->
                    if (r.isSuccessful) r.body?.string() else null
                }
            } catch (e: Exception) {
                null
            }
        } ?: return emptyList()
        val out = ArrayList<Seg>()
        try {
            val o = JSONObject(body)
            if (o.optInt("tmdb_id", tmdbId) != tmdbId ||
                (season > 0 && o.optInt("season", season) != season) ||
                (episode > 0 && o.optInt("episode", episode) != episode)) return emptyList()
            var lastStart = 0L
            // Only plausible sections (see SegLogic): missing end times for intro/recap or an "intro" in the middle of the episode
            // would otherwise lead to buttons that do not fit
            fun read(key: String, kind: Int, label: String) {
                val a = o.optJSONArray(key) ?: return
                for (x in 0 until a.length()) {
                    val s = a.optJSONObject(x) ?: continue
                    val st = if (!s.has("start_ms") || s.isNull("start_ms")) null else s.optLong("start_ms")
                    val en = if (!s.has("end_ms") || s.isNull("end_ms")) null else s.optLong("end_ms")
                    if (kind == SegLogic.CREDITS && st != null && st > lastStart) lastStart = st
                    SegLogic.clean(kind, st, en, durMs)?.let { (a0, b0) -> out.add(Seg(label, a0, b0)) }
                }
            }
            read("intro", SegLogic.INTRO, "Intro überspringen")
            read("recap", SegLogic.RECAP, "Rückblick überspringen")
            read("credits", SegLogic.CREDITS, "Abspann überspringen")
            if (!SegLogic.fitsTimeline(durMs, o.optLong("duration_ms").takeIf { it > 0 }, lastStart)) return emptyList()
        } catch (e: Exception) {
        }
        return out
    }
}
