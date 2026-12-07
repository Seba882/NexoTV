package com.ipvio.stream

import org.json.JSONObject

/** Parse the two response shapes used by TMDB's movie and TV alternative-title endpoints. */
object TmdbAliasLogic {
    /**
     * A missing, invalid or unexpected response is unknown (null), rather than a confirmed empty list.
     * This distinction lets a failed request be retried instead of caching a false negative.
     */
    fun parse(body: String?): List<String>? {
        if (body.isNullOrBlank()) return null
        return try {
            val root = JSONObject(body)
            val titles = root.optJSONArray("titles")
            val results = root.optJSONArray("results")
            if (titles == null && results == null) return null
            val unique = LinkedHashSet<String>()
            for (array in listOfNotNull(titles, results)) {
                for (i in 0 until array.length()) {
                    val title = array.optJSONObject(i)?.opt("title") as? String ?: continue
                    title.trim().takeIf(String::isNotEmpty)?.let(unique::add)
                }
            }
            unique.toList()
        } catch (_: Exception) {
            null
        }
    }
}
