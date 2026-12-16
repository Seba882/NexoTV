package com.ipvio.stream

import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import okhttp3.Call
import okhttp3.Callback
import okhttp3.Response
import java.io.IOException
import kotlin.coroutines.resume

/** Serialize lookups of the same title, including the cache check after a previous lookup finishes. */
internal class TitleLocks {
    private class Slot(val mutex: Mutex = Mutex(), var users: Int = 0)
    private val slots = mutableMapOf<String, Slot>()

    suspend fun <T> withTitle(key: String, block: suspend () -> T): T {
        val slot = synchronized(slots) { slots.getOrPut(key) { Slot() }.also { it.users++ } }
        try {
            return slot.mutex.withLock { block() }
        } finally {
            synchronized(slots) {
                slot.users--
                if (slot.users == 0) slots.remove(key)
            }
        }
    }
}

internal data class FilmwebResponse(val body: String?, val redirect: String?)

/** Keep cancellation attached through the body read, even if the server has already sent headers. */
internal suspend fun Call.readFilmwebResponse(): FilmwebResponse? = suspendCancellableCoroutine { pending ->
    pending.invokeOnCancellation { cancel() }
    enqueue(object : Callback {
        override fun onFailure(call: Call, e: IOException) = pending.resume(null)

        override fun onResponse(call: Call, response: Response) {
            val result = try {
                response.use {
                    when {
                        it.isRedirect -> FilmwebResponse(null, it.header("Location"))
                        it.isSuccessful -> FilmwebResponse(it.peekBody(1024L * 1024).string(), null)
                        else -> null
                    }
                }
            } catch (_: IOException) {
                null
            }
            pending.resume(result)
        }
    })
}
