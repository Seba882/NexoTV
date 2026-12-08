package com.ipvio.stream

import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

internal data class ChannelNowNext(val current: EpgEntry?, val next: List<EpgEntry>) {
    companion object {
        fun at(entries: List<EpgEntry>, now: Long): ChannelNowNext {
            val current = entries.firstOrNull { it.start <= now && now < it.end && it.title.isNotBlank() }
            val after = current?.end ?: now
            val next = entries.asSequence().filter { it.start >= after && it.title.isNotBlank() }.take(2).toList()
            return ChannelNowNext(current, next)
        }
    }
}

internal suspend fun fillCurrentProgramme(
    short: List<EpgEntry>, now: Long, fullTable: suspend () -> List<EpgEntry>,
): List<EpgEntry> {
    val fromShort = ChannelNowNext.at(short, now)
    if (fromShort.current != null) return short
    val full = fullTable()
    return if (ChannelNowNext.at(full, now).current != null || fromShort.next.isEmpty()) full else short
}

/** Probe only streams already grouped as the same channel. Local data from any variant costs no requests. */
internal suspend fun visibleChannelGuide(
    channel: Item, variants: List<Item>, cached: (Item) -> ChannelNowNext?,
    canQuery: (Item) -> Boolean, query: suspend (Item) -> ChannelNowNext,
): ChannelNowNext {
    val candidates = (listOf(channel) + variants).distinctBy { it.id }
    var upcoming: ChannelNowNext? = null
    for (item in candidates) {
        val guide = cached(item) ?: continue
        if (guide.current != null) return guide
        if (upcoming == null && guide.next.isNotEmpty()) upcoming = guide
    }
    for (item in guideProviderStreams(candidates, canQuery)) {
        currentCoroutineContext().ensureActive()
        val guide = query(item)
        if (guide.current != null) return guide
        if (upcoming == null && guide.next.isNotEmpty()) upcoming = guide
    }
    return upcoming ?: ChannelNowNext(null, emptyList())
}

/** Check each distinct URL lazily, including lower-quality streams that may be the only source with a guide. */
internal fun guideProviderStreams(items: List<Item>, canQuery: (Item) -> Boolean): Sequence<Item> =
    items.asSequence().filter(canQuery).distinctBy { it.url }

/** Read a schedule from another stream in the same bundle when the selected stream has no upcoming programmes. */
internal suspend fun channelSchedule(
    channel: Item, variants: List<Item>, now: Long,
    local: (Item) -> List<EpgEntry>,
    load: suspend (Item) -> List<EpgEntry>,
): List<EpgEntry> {
    val own = load(channel)
    if (variants.isEmpty() || own.any { it.end > now }) return own

    // Reuse a loaded XMLTV schedule before making further provider requests.
    val otherStreams = variants.filter { it.id != channel.id }.distinctBy { it.id }
    for (variant in otherStreams) {
        val upcoming = local(variant).filter { it.end > now }
        if (upcoming.isNotEmpty()) return own.filter { it.end <= upcoming.first().start } + upcoming
    }
    for (variant in otherStreams) {
        val upcoming = load(variant).filter { it.end > now }
        if (upcoming.isNotEmpty()) return own.filter { it.end <= upcoming.first().start } + upcoming
    }
    return own
}
