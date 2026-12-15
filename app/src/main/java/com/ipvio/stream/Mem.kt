package com.ipvio.stream

import android.app.ActivityManager
import android.app.ApplicationExitInfo
import android.content.Context
import android.os.Build
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import androidx.media3.exoplayer.DefaultLoadControl
import coil.Coil
import java.io.InputStream

/**
 * Adaptation to the device's working memory. Many TV boxes and sticks have only 1 GB RAM:
 * there the image cache and player buffer are kept smaller so the app is not ended by the system.
 * Tiers: 0 = low (< 1.5 GB), 1 = medium (< 3 GB), 2 = high.
 */
object Mem {
    private var cachedTier = -1

    fun totalMb(ctx: Context): Long {
        val am = ctx.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager ?: return 0L
        val mi = ActivityManager.MemoryInfo()
        am.getMemoryInfo(mi)
        return mi.totalMem / (1024 * 1024)
    }

    fun tier(ctx: Context): Int {
        if (cachedTier >= 0) return cachedTier
        val am = ctx.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager
        val mb = totalMb(ctx)
        cachedTier = tierFor(mb, am?.isLowRamDevice == true)
        return cachedTier
    }

    fun tierFor(totalMb: Long, lowRamFlag: Boolean): Int = when {
        lowRamFlag || (totalMb in 1..1536) -> 0
        totalMb in 1..3072 -> 1
        else -> 2
    }

    /** Share of the working memory for the image cache (Coil). */
    fun imageCachePercent(tier: Int): Double = when (tier) { 0 -> 0.08; 1 -> 0.13; else -> 0.18 }

    /** Images decoded at the same time (Coil default: 4). Two on small boxes, so decoding leaves CPU cores for scrolling. */
    fun imageDecoders(tier: Int): Int = if (tier >= 2) 4 else 2

    /** Buffer sizes for the player: (min ms, max ms, start ms, rebuffer ms, byte limit). */
    fun bufferPlan(tier: Int): IntArray = when (tier) {
        // After a stall playback resumes only with a few seconds in the buffer (rebuffer ms); too little means stall, play 1 s, stall again.
        // T-069e: start ms 1,000 / 1,250 / 1,500 (before 1,500 / 2,000 / 2,500): the picture comes sooner after Play and zapping.
        // On a slow line the automatic buffer mode raises it again (+2 s per level) and lowers it after clean playbacks.
        0 -> intArrayOf(10_000, 25_000, 1_000, 5_000, 14 * 1024 * 1024)
        1 -> intArrayOf(20_000, 40_000, 1_250, 6_000, 28 * 1024 * 1024)
        else -> intArrayOf(30_000, 60_000, 1_500, 8_000, -1)
    }

    fun loadControl(ctx: Context): DefaultLoadControl {
        val p = BufferLogic.scale(bufferPlan(tier(ctx)), BufferLogic.level(AppSettings.bufferMode, AppSettings.bufferLearned))
        val b = DefaultLoadControl.Builder().setBufferDurationsMs(p[0], p[1], p[2], p[3])
        val bytes = BufferLogic.byteLimit(p[4], Runtime.getRuntime().maxMemory())
        if (bytes > 0) b.setTargetBufferBytes(bytes).setPrioritizeTimeOverSizeThresholds(false)
        return b.build()
    }

    /** True if the app's Java memory is used by more than [limit] (background work then stops instead of crashing). */
    fun heapTight(limit: Double = 0.75): Boolean {
        val r = Runtime.getRuntime()
        return r.totalMemory() - r.freeMemory() > r.maxMemory() * limit
    }

    /** T-069b: counts [trim] calls; the home screen kept under a detail page checks the memory again on each one. */
    var trimTick by androidx.compose.runtime.mutableIntStateOf(0)
        private set

    /** On memory shortage: empty everything that can be reloaded. */
    fun trim(ctx: Context) {
        trimTick++
        runCatching { Coil.imageLoader(ctx).memoryCache?.clear() }
        runCatching { MetaRepo.trim() }
        runCatching { Epg.trim(); EpgFull.trim(); CreditsRepo.trim() }
        runCatching { ScreenCaches.clear() }
        runCatching { clearMovieAreaCache() }
    }
}

/**
 * T-069: lists kept for the next visit of Live TV, the player's channel list and the category pages, and the index of movie
 * sources for Play (T-069c). Emptied when memory is low ([Mem.trim]) and whenever the playlist changes (MainActivity), so
 * they never keep the titles of a previous playlist alive. They are rebuilt on the next visit.
 */
object ScreenCaches {
    fun clear() {
        SearchCache.clear()
        LiveListCache.clear()
        ChannelOverlayCache.clear()
        CatFolderCache.v.clear()
        Sources.clearIndex()
        VodBundle.clear()
    }
}

/**
 * Remembers the last crash (only the kind and the top stack lines, no message texts with addresses),
 * so it can be shown in the diagnostics area.
 */
object CrashLog {
    private const val PREFS = "ipvio_crash"
    private val installed = java.util.concurrent.atomic.AtomicBoolean()
    private var systemExit by androidx.compose.runtime.mutableStateOf<Pair<String, Long>?>(null)

    fun install(ctx: Context) {
        if (!installed.compareAndSet(false, true)) return
        val app = ctx.applicationContext
        val prev = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { t, e ->
            runCatching {
                val frames = e.stackTrace.filter { it.className.startsWith("com.ipvio") }.take(4)
                    .joinToString(" < ") { it.fileName + ":" + it.lineNumber }
                val kind = e.javaClass.simpleName + (if (e is OutOfMemoryError) " (Speicher voll)" else "")
                app.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
                    .putString("last", kind + (if (frames.isNotEmpty()) " · " + frames else ""))
                    .putLong("at", System.currentTimeMillis()).commit()
            }
            prev?.uncaughtException(t, e)
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            Thread({ readSystemExit(app) }, "app-exit-reason").start()
        }
    }

    @androidx.annotation.RequiresApi(Build.VERSION_CODES.R)
    private fun readSystemExit(app: Context) {
        val exit = runCatching {
            val manager = app.getSystemService(ActivityManager::class.java)
            manager?.getHistoricalProcessExitReasons(app.packageName, 0, 16)?.asSequence()
                ?.filter { it.processName == app.packageName }
                ?.mapNotNull { info ->
                    val label = exitLabel(info.reason, info.status, info.pss, info.rss) ?: return@mapNotNull null
                    label to info
                }?.maxByOrNull { it.second.timestamp }?.let { (label, info) ->
                    val frames = if (info.reason == ApplicationExitInfo.REASON_ANR) {
                        runCatching { info.traceInputStream?.use(::anrMainFrames) }.getOrNull().orEmpty()
                    } else emptyList()
                    val message = if (frames.isEmpty()) label else "$label · ${frames.joinToString(" < ")}"
                    message to info.timestamp
                }
        }.getOrNull()
        androidx.compose.runtime.snapshots.Snapshot.withMutableSnapshot { systemExit = exit }
    }

    private val appFrame = Regex("""\s*at com\.ipvio\.stream\.[\w.$]+\(([A-Za-z0-9_$]+\.(?:kt|java):[0-9]+)\)\s*""")

    /** Read a bounded prefix of the system's trace. Only source locations in our main thread enter the report. */
    internal fun anrMainFrames(trace: InputStream): List<String> {
        val excerpt = ByteArray(64 * 1024)
        var size = 0
        while (size < excerpt.size) {
            val count = trace.read(excerpt, size, excerpt.size - size)
            if (count <= 0) break
            size += count
        }
        return String(excerpt, 0, size, Charsets.UTF_8).lineSequence()
            .dropWhile { !it.trimStart().startsWith("\"main\" ") }
            .drop(1)
            .takeWhile { !it.trimStart().startsWith('"') && !it.startsWith("-----") }
            .mapNotNull { appFrame.matchEntire(it)?.groupValues?.get(1) }
            .take(4)
            .toList()
    }

    internal fun exitLabel(reason: Int, status: Int, pssKb: Long, rssKb: Long): String? {
        val name = when (reason) {
            ApplicationExitInfo.REASON_LOW_MEMORY -> "LOW_MEMORY"
            ApplicationExitInfo.REASON_ANR -> "ANR"
            ApplicationExitInfo.REASON_CRASH_NATIVE -> "CRASH_NATIVE"
            ApplicationExitInfo.REASON_CRASH -> "CRASH"
            ApplicationExitInfo.REASON_INITIALIZATION_FAILURE -> "INITIALIZATION_FAILURE"
            ApplicationExitInfo.REASON_EXCESSIVE_RESOURCE_USAGE -> "EXCESSIVE_RESOURCE_USAGE"
            ApplicationExitInfo.REASON_SIGNALED -> "SIGNALED" + if (status > 0) " ($status)" else ""
            else -> return null
        }
        return buildString {
            append("Android: ").append(name)
            if (pssKb > 0) append(" · PSS ").append(pssKb / 1024).append(" MiB")
            if (rssKb > 0) append(" · RSS ").append(rssKb / 1024).append(" MiB")
        }
    }

    fun last(ctx: Context): Pair<String, Long>? {
        val sp = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val crash = sp.getString("last", null)?.let { it to sp.getLong("at", 0L) }
        val exit = systemExit
        if (exit == null || exit.second <= (crash?.second ?: 0L)) return crash
        val isManagedCrash = exit.first.substringBefore(" · ") == "Android: CRASH"
        return if (isManagedCrash && crash != null && exit.second - crash.second < 5_000) crash else exit
    }
}
