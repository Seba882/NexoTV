package com.ipvio.stream

import java.io.File
import java.io.IOException

/**
 * Small, disposable entries under the existing title-info storage area. One file per slot bounds
 * space without scanning all saved titles at startup. A collision evicts, never aliases, a title.
 * Called on IO only. The caller validates provider responses before writing.
 */
internal class PreviewStore(private val directory: File) {
    private fun slot(key: String) = File(directory, (key.hashCode() and 511).toString())

    fun read(key: String, now: Long = System.currentTimeMillis()): String? {
        val file = slot(key)
        if (file.length() !in 1L..MAX_BYTES) return null
        return try {
            java.io.DataInputStream(file.inputStream().buffered()).use { input ->
                if (input.readUTF() != key) return null
                val saved = input.readLong()
                if (saved > now || now - saved >= DAY * 7) return null
                input.readUTF()
            }
        } catch (_: IOException) { null }
    }

    fun write(key: String, value: String, now: Long = System.currentTimeMillis()) {
        if (key.length > 512 || value.isBlank() || value.length > MAX_BYTES) return
        try {
            directory.mkdirs()
            val target = slot(key)
            val tmp = File.createTempFile("entry", ".tmp", directory)
            try {
                java.io.DataOutputStream(tmp.outputStream().buffered()).use { out ->
                    out.writeUTF(key)
                    out.writeLong(now)
                    out.writeUTF(value)
                }
                if (tmp.length() <= MAX_BYTES) tmp.renameTo(target)
            } finally {
                tmp.delete()
            }
        } catch (_: IOException) { /* A full or cleared cache must not break the preview. */ }
    }

    companion object {
        private const val DAY = 86_400_000L
        private const val MAX_BYTES = 16_384L
        fun inFiles(files: File) = PreviewStore(File(files, "meta3/previews1"))
        fun logoKey(id: Int, tv: Boolean, language: String) = "logo|$id|$tv|$language"
    }
}
