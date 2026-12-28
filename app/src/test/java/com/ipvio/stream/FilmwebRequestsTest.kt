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
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.assertEquals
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

    @Test fun metadataKeepsTheCompleteJsonWithoutRaisingThePreviewLimit() = runBlocking {
        val content = """{"overview":"${"x".repeat(1024 * 1024)}"}"""
        val delegate = OkHttpClient().newCall(Request.Builder().url("https://example.invalid/").build())
        val stub = object : Call by delegate {
            override fun enqueue(responseCallback: Callback) {
                val response = Response.Builder().request(request()).protocol(Protocol.HTTP_1_1)
                    .code(200).message("OK").body(content.toResponseBody()).build()
                responseCallback.onResponse(this, response)
            }
        }
        assertEquals(content, stub.readMetadataBody())
        assertEquals(1024 * 1024, stub.readPreviewResponse()?.body?.length)
    }

    @Test fun metadataCancellationReleasesTheTitleForTheNextSelection() = runBlocking {
        val delegate = OkHttpClient().newCall(Request.Builder().url("https://example.invalid/").build())
        val pending = object : Call by delegate {
            override fun enqueue(responseCallback: Callback) = Unit
        }
        val locks = TitleLocks()
        val first = launch(start = CoroutineStart.UNDISPATCHED) {
            locks.withTitle("movie") { pending.readMetadataBody() }
        }
        var nextStarted = false
        val next = launch(start = CoroutineStart.UNDISPATCHED) {
            locks.withTitle("movie") { nextStarted = true }
        }
        assertFalse(nextStarted)
        first.cancelAndJoin()
        withTimeout(2000) { next.join() }
        assertTrue(delegate.isCanceled())
        assertTrue(nextStarted)
    }

    @Test fun leavingPreviewCancelsPendingHttpCall() = runBlocking {
        val delegate = OkHttpClient().newCall(Request.Builder().url("https://example.invalid/").build())
        val pending = object : Call by delegate {
            override fun enqueue(responseCallback: Callback) = Unit
        }
        val request = launch(start = CoroutineStart.UNDISPATCHED) { pending.readPreviewResponse() }
        request.cancelAndJoin()
        assertTrue(delegate.isCanceled())
    }
}
