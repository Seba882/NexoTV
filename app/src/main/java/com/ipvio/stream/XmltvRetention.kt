package com.ipvio.stream

/**
 * XMLTV need not arrive in time order. Only full buckets are kept in priority order during import,
 * so a late current programme can still displace an archive entry or a more distant future show.
 * The finished schedule is sorted chronologically before publication.
 */
internal class XmltvRetention(val now: Long) {
    val programmes = HashMap<String, MutableList<EpgEntry>>()
    private var cap = MAX_SHOWS
    val shortened get() = cap < MAX_SHOWS
    private val byPriority = Comparator<EpgEntry> { a, b -> compare(a.start, a.end, b) }

    private fun compare(start: Long, end: Long, other: EpgEntry): Int = when {
        end > now && other.end > now -> start.compareTo(other.start)
        end > now -> -1
        other.end > now -> 1
        else -> other.end.compareTo(end)
    }

    // The normal archive allowance must not grow trimmed buckets back to their original size.
    private fun limit(archiveDays: Int) = if (shortened) cap else cap + archiveDays * 48

    /** Reject before reading title and description, including when the disk cache is nearly full. */
    fun accepts(channel: String, start: Long, end: Long, archiveDays: Int): Boolean {
        val rows = programmes[channel] ?: return true
        return rows.size < limit(archiveDays) || compare(start, end, rows.last()) < 0
    }

    fun add(channel: String, entry: EpgEntry, archiveDays: Int) {
        val rows = programmes.getOrPut(channel) { ArrayList() }
        val limit = limit(archiveDays)
        if (rows.size < limit) {
            rows.add(entry)
            if (rows.size == limit) rows.sortWith(byPriority)
        } else if (byPriority.compare(entry, rows.last()) < 0) {
            rows.removeAt(rows.lastIndex)
            val index = rows.binarySearch(entry, byPriority)
            rows.add(if (index < 0) -index - 1 else index, entry)
        }
    }

    /** A copy owns its backing array so the discarded archive and its long descriptions can be reclaimed. */
    private fun nearest(rows: List<EpgEntry>, size: Int): MutableList<EpgEntry> {
        val sorted = rows.toMutableList()
        sorted.sortWith(byPriority)
        return ArrayList(sorted.subList(0, size))
    }

    fun reduce(checkpoint: () -> Unit = {}): Boolean {
        if (cap == MIN_SHOWS) return false
        cap = maxOf(MIN_SHOWS, cap / 2)
        for (bucket in programmes.entries) {
            checkpoint()
            val rows = bucket.value
            if (rows.size > cap) bucket.setValue(nearest(rows, cap))
            else if (rows.size == cap) rows.sortWith(byPriority)
        }
        return true
    }

    /** Existing readers can finish using the old lists. Keep the small fallback in playback order. */
    fun fallback(previous: Map<String, List<EpgEntry>>, checkpoint: () -> Unit = {}): Map<String, List<EpgEntry>> =
        previous.mapValues { (_, rows) ->
            checkpoint()
            if (rows.size <= MIN_SHOWS) rows else nearest(rows, MIN_SHOWS).apply { sortBy(EpgEntry::start) }
        }

    private companion object {
        const val MAX_SHOWS = 80
        const val MIN_SHOWS = 12
    }
}
