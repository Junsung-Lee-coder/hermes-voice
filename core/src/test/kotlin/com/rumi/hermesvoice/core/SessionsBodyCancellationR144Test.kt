package com.rumi.hermesvoice.core

import com.rumi.hermesvoice.core.auth.*
import com.rumi.hermesvoice.core.net.*

import kotlinx.coroutines.*
import okhttp3.Call
import okhttp3.EventListener
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.*
import org.junit.Assert.*
import org.junit.Test
import java.io.IOException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

/** Real sessions caller and sockets, following the existing STT body-cancellation fixtures.
 * Headers are not completion: cancellation must own the Call throughout body/refresh/refusal I/O.
 * Synthetic loopback HTTP only. No server/provider/authentication outside this disposable fixture.
 */
class SessionsBodyCancellationR144Test {
    private fun cancelledBody(status: Int, refresh: Boolean = false) = runBlocking {
        val server = MockWebServer()
        val headers = CountDownLatch(1)
        val reading = CountDownLatch(1)
        val failed = CountDownLatch(1)
        val call = AtomicReference<Call?>()
        val http = OkHttpClient.Builder().retryOnConnectionFailure(false)
            .readTimeout(120, TimeUnit.SECONDS)
            .eventListener(object : EventListener() {
                override fun responseHeadersEnd(c: Call, response: okhttp3.Response) {
                    if (!refresh || c.request().url.encodedPath == "/auth/native/refresh") {
                        call.set(c); headers.countDown()
                    }
                }
                override fun callFailed(c: Call, error: IOException) { if (c === call.get()) failed.countDown() }
                override fun responseBodyStart(c: Call) {
                    if (!refresh || c.request().url.encodedPath == "/auth/native/refresh") { call.set(c); reading.countDown() }
                }
            }).build()
        val body = "{\"sessions\":[],\"total\":0,\"pad\":\"" + "x".repeat(400) + "\"}"
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                if (refresh && request.path!!.startsWith("/api/sessions")) return MockResponse().setResponseCode(401).setBody("{}")
                return MockResponse().setResponseCode(status).setHeader("Content-Type", "application/json")
                    .setBody(if (refresh) "{\"access_token\":\"fixture-new\",\"refresh_token\":\"fixture-r\",\"provider\":\"basic\",\"pad\":\"${"x".repeat(400)}\"}" else body)
                    .throttleBody(7, 500, TimeUnit.MILLISECONDS)
            }
        }
        server.start()
        val tokens = InMemoryHermesTokenStore().apply { save(HermesBearerSession("fixture-access", "fixture-refresh", null, "basic", "jun")) }
        val client = HermesDashboardClient(HermesDashboardEndpoint.parse(server.url("/").toString()), http, tokens)
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val job = scope.launch { client.listSessionsByCreation(ArchivedFilter.EXCLUDE, 100, 0) }
        try {
            check(headers.await(8, TimeUnit.SECONDS)) { "fixture: requested body headers never arrived" }
            check(reading.await(8, TimeUnit.SECONDS)) { "fixture: caller never entered its actual blocking body read" }
            job.cancel()
            assertTrue("R144: cancelling the real catalogue read must cancel its active body Call, not await the socket timeout", failed.await(2, TimeUnit.SECONDS))
            assertTrue("the exact in-flight Call is cancelled", call.get()!!.isCanceled())
            assertTrue("caller completes as cancellation", withTimeoutOrNull(2000) { job.join(); job.isCancelled } == true)
            assertEquals("no automatic replay", if (refresh) 2 else 1, server.requestCount)
            if (refresh) assertEquals("cancelled refresh cannot commit credentials", "fixture-access", tokens.load()!!.accessToken)
        } finally {
            call.get()?.cancel(); job.cancelAndJoin(); scope.cancel(); server.shutdown(); http.dispatcher.executorService.shutdown()
        }
    }
    @Test fun successBodyRemainsOwnedByTheCatalogueCancellation() = cancelledBody(200)
    @Test fun refusalBodyKeepsCancellationInsteadOfReplacingItWithHttpFailure() = cancelledBody(503)
    @Test fun refreshBodyRemainsOwnedAndCannotCommitAfterCancellation() = cancelledBody(200, refresh = true)

    @Test fun uncancelledSessionsRefusalKeepsTheExistingTypedHttpStatus() = runBlocking {
        val server = MockWebServer(); server.enqueue(MockResponse().setResponseCode(503).setHeader("Retry-After", "3").setBody("{\"detail\":\"synthetic busy\"}")); server.start()
        val http = OkHttpClient()
        val client = HermesDashboardClient(HermesDashboardEndpoint.parse(server.url("/").toString()), http,
            InMemoryHermesTokenStore().apply { save(HermesBearerSession("fixture-access", "fixture-refresh", null, "basic", "jun")) })
        try {
            val error = try { client.listSessionsByCreation(ArchivedFilter.EXCLUDE, 100, 0); null } catch (e: HermesHttpException) { e }
            assertNotNull(error); assertEquals(503, error!!.status); assertEquals(3000L, error.retryAfterMs); assertTrue(error.readResponse); assertEquals(1, server.requestCount)
        } finally { server.shutdown(); http.dispatcher.executorService.shutdown() }
    }
    @Test fun untargetedRecentSessionsRefusalRetainsStatusAndRetryHeaderWhenItsBodyIsCutShort() = runBlocking {
        val server = MockWebServer()
        server.enqueue(MockResponse().setResponseCode(503).setHeader("Retry-After", "3")
            .setBody("{\"detail\":\"${"x".repeat(2000)}\"}").setSocketPolicy(SocketPolicy.DISCONNECT_DURING_RESPONSE_BODY)); server.start()
        val http = OkHttpClient.Builder().retryOnConnectionFailure(false).build()
        val client = HermesDashboardClient(HermesDashboardEndpoint.parse(server.url("/").toString()), http,
            InMemoryHermesTokenStore().apply { save(HermesBearerSession("fixture-access", "fixture-refresh", null, "basic", "jun")) })
        try {
            val error = try { client.listSessions(null, ArchivedFilter.EXCLUDE, 100, 0); null } catch (e: HermesHttpException) { e }
            assertNotNull(error); assertEquals(503, error!!.status); assertEquals(3000L, error.retryAfterMs); assertTrue(error.readResponse)
            assertEquals("no automatic replay of a refusal", 1, server.requestCount)
        } finally { server.shutdown(); http.dispatcher.executorService.shutdown() }
    }
}
