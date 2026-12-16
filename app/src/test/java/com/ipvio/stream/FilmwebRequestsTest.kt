package com.ipvio.stream

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import okhttp3.Call
import okhttp3.Callback
import okhttp3.OkHttpClient
import okhttp3.Request
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class FilmwebRequestsTest {
    @Test fun unrelatedTitlesProceedWhileSameTitleWaits() = runBlocking {
        val locks = TitleLocks()
        val gate = CompletableDeferred<Unit>()
        val first = launch(start = CoroutineStart.UNDISPATCHED) { locks.withTitle("A") { gate.await() } }
        var secondEntered = false
        val second = launch(start = CoroutineStart.UNDISPATCHED) { locks.withTitle("A") { secondEntered = true } }
        withTimeout(2000) { locks.withTitle("B") { assertFalse(secondEntered) } }
        first.cancelAndJoin()
        withTimeout(2000) { second.join() }
        assertTrue(secondEntered)
    }

    @Test fun leavingPreviewCancelsPendingHttpCall() = runBlocking {
        val delegate = OkHttpClient().newCall(Request.Builder().url("https://example.invalid/").build())
        val pending = object : Call by delegate {
            override fun enqueue(responseCallback: Callback) = Unit
        }
        val request = launch(start = CoroutineStart.UNDISPATCHED) { pending.readFilmwebResponse() }
        request.cancelAndJoin()
        assertTrue(delegate.isCanceled())
    }
}
