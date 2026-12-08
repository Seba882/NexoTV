package com.ipvio.stream

import android.util.JsonReader
import android.util.JsonToken
import okio.ByteString.Companion.decodeBase64
import java.io.Reader

/** Providers may return weeks from get_simple_data_table. Keep at most eight entries as the response is read. */
internal fun readXtreamGuidePreview(input: Reader, now: Long, checkpoint: () -> Unit = {}): List<EpgEntry> {
    val preview = XtreamGuideWindow(now)
    JsonReader(input).use { reader ->
        reader.isLenient = true
        reader.beginObject()
        while (reader.hasNext()) {
            if (reader.nextName() != "epg_listings" || reader.peek() != JsonToken.BEGIN_ARRAY) {
                reader.skipValue()
                continue
            }
            reader.beginArray()
            while (reader.hasNext()) {
                checkpoint()
                if (reader.peek() != JsonToken.BEGIN_OBJECT) {
                    reader.skipValue()
                    continue
                }
                reader.beginObject()
                var title = ""
                var desc = ""
                var start: Long? = null
                var end: Long? = null
                while (reader.hasNext()) {
                    val field = reader.nextName()
                    if (reader.peek() != JsonToken.STRING && reader.peek() != JsonToken.NUMBER) {
                        reader.skipValue()
                        continue
                    }
                    when (field) {
                        "title" -> title = reader.nextString()
                        "description" -> desc = reader.nextString()
                        "start_timestamp" -> start = reader.nextString().toLongOrNull()
                        "stop_timestamp" -> end = reader.nextString().toLongOrNull()
                        else -> reader.skipValue()
                    }
                }
                reader.endObject()
                preview.add(start, end, title, desc)
            }
            reader.endArray()
        }
        reader.endObject()
    }
    return preview.entries
}

/** Keep the earliest current/upcoming entries even when the provider returns them in reverse order. */
internal class XtreamGuideWindow(private val now: Long) {
    private val rows = ArrayList<EpgEntry>(8)
    val entries: List<EpgEntry> get() = rows

    fun add(start: Long?, end: Long?, title: String, description: String) {
        if (start == null || end == null || end <= now || !epgSane(start, end, now) || title.isBlank()) return
        if (rows.size == 8 && start >= rows.last().start) return
        val entry = EpgEntry(decodeXtreamText(title), decodeXtreamText(description), start, end)
        if (entry.title.isBlank() || rows.any { it.start == start }) return
        if (rows.size == 8) rows.removeAt(rows.lastIndex)
        val index = rows.indexOfFirst { it.start > start }
        rows.add(if (index < 0) rows.size else index, entry)
    }
}

/** Xtream sends both plain and Base64-encoded UTF-8 text. */
internal fun decodeXtreamText(text: String): String {
    if (text.isBlank()) return ""
    val decoded = text.decodeBase64()?.utf8() ?: return text
    return if (decoded.isBlank() || decoded.contains('\uFFFD')) text else decoded
}
