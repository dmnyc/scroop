package com.scroop.app.nostr

import com.scroop.app.relay.HttpClientFactory
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

class Nip05Test {
    private val key = "ab".repeat(32)

    private fun server(body: String) = OkHttpClient.Builder().addInterceptor { chain ->
        Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1).code(200).message("")
            .body(body.toResponseBody()).build()
    }.build()

    @Test
    fun `finds the key and its relays`() = runBlocking {
        val body = """{"names":{"Alice":"$key"},"relays":{"${key.uppercase()}":["wss://a.example.com","ws://b.example.com"]}}"""
        assertEquals(Nip05.Resolved(key, listOf("wss://a.example.com")), Nip05.resolve("alice@example.com", server(body)))
        assertEquals(Nip05Result.VERIFIED, Nip05.verify("alice@example.com", key, server(body)))
        assertEquals(Nip05Result.MISMATCH, Nip05.verify("bob@example.com", key, server(body)))
    }

    @Test
    fun `an answer that is too large is not read`() = runBlocking {
        val body = """{"names":{"alice":"$key"},"x":"${"x".repeat(2 * 1024 * 1024)}"}"""
        assertNull(Nip05.resolve("alice@example.com", server(body)))
        assertEquals(Nip05Result.ERROR, Nip05.verify("alice@example.com", key, server(body)))
    }

    @Test
    fun `the name is encoded and the domain can't change the address`() {
        fun url(local: String, domain: String) = Nip05.request(local, domain)?.url
        assertEquals("alice+tag", url("alice+tag", "example.com")!!.queryParameter("name"))
        assertEquals("a&x=1", url("a&x=1", "example.com")!!.queryParameter("name"))
        assertEquals("https://example.com:8443/.well-known/nostr.json?name=_", url("_", "example.com:8443").toString())
        for (domain in listOf("example.com/other", "example.com?x", "example.com#x", "user@example.com", "exa mple.com")) {
            assertNull(domain, url("alice", domain))
        }
    }

    @Test
    fun `redirects are not followed`() {
        assertFalse(HttpClientFactory.getNip05Client().followRedirects)
    }

    @Test
    fun `canceling stops the request`() = runBlocking {
        val started = CountDownLatch(1)
        val canceled = CountDownLatch(1)
        val client = OkHttpClient.Builder().addInterceptor { chain ->
            started.countDown()
            while (!chain.call().isCanceled()) Thread.sleep(5)
            canceled.countDown()
            throw java.io.IOException("Canceled")
        }.build()
        var thrown: Throwable? = null
        val job = launch(kotlinx.coroutines.Dispatchers.Default) {
            try {
                Nip05.resolve("alice@example.com", client)
            } catch (e: CancellationException) {
                thrown = e
                throw e
            }
        }
        started.await(5, TimeUnit.SECONDS)
        job.cancelAndJoin()
        assert(canceled.await(5, TimeUnit.SECONDS))
        assertEquals(true, thrown is CancellationException)
    }
}
