package com.rumi.hermesvoice.core

import com.rumi.hermesvoice.core.auth.HermesBearerSession
import com.rumi.hermesvoice.core.auth.HermesDashboardEndpoint
import com.rumi.hermesvoice.core.auth.InMemoryHermesTokenStore
import com.rumi.hermesvoice.core.live.LiveStartupBudget
import com.rumi.hermesvoice.core.live.LiveStartupContext
import com.rumi.hermesvoice.core.live.LiveStartupProfile
import com.rumi.hermesvoice.core.live.StartupContextReason
import com.rumi.hermesvoice.core.net.HermesDashboardClient
import com.rumi.hermesvoice.core.net.HistoryMessage
import com.rumi.hermesvoice.core.net.HistoryPage
import java.io.EOFException
import java.io.File
import java.io.IOException
import java.net.Proxy
import java.util.concurrent.TimeUnit
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.Call
import okhttp3.CipherSuite
import okhttp3.Dispatcher
import okhttp3.Handshake
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import okhttp3.TlsVersion
import okio.Buffer
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test

class NativeLiveProfileJ78Test {
    private val endpoint = HermesDashboardEndpoint.parse("https://dashboard.example/base")
    private val login = HermesBearerSession("synthetic", "refresh", Long.MAX_VALUE, "test", "user",
        liveProfileLogin = "$endpoint\nj78")
    private val tokens = InMemoryHermesTokenStore(login)
    private val requests = CopyOnWriteArrayList<Request>()
    private val dispatchers = CopyOnWriteArrayList<Dispatcher>()
    private val bytes = ConcurrentHashMap<String, ByteArray>()
    private val status = ConcurrentHashMap<String, Int>()
    private var home = "/tmp/public + sample/profiles/j78"
    private var tls = true
    private var onRead: (String) -> Unit = {}
    private var onRefreshCall: (Call) -> Unit = {}
    private var responseOverrides: Response.Builder.(String, Request) -> Unit = { _, _ -> }
    private val fixtures = listOf("profiles", "soul", "user-stat", "user-read", "memory-stat", "memory-read")
    private val handshake = Handshake.get(TlsVersion.TLS_1_3, CipherSuite.TLS_AES_128_GCM_SHA256,
        emptyList(), emptyList())

    init {
        bytes["profiles"] = JSONObject().put("profiles", JSONArray().put(JSONObject()
            .put("name", "j78").put("path", home).put("is_default", false))).toString().toByteArray()
        bytes["soul"] = """{"exists":true,"content":"J78 public soul"}""".toByteArray()
        for (key in listOf("user", "memory")) {
            val path = "$home/memories/${key.uppercase()}.md"
            val text = "J78 public $key"
            bytes["$key-stat"] = JSONObject().put("path", path).put("mtimeMs", 123.45)
                .put("size", text.toByteArray().size).put("stamp", "a".repeat(32)).toString().toByteArray()
            bytes["$key-read"] = JSONObject().put("path", path).put("text", text)
                .put("byteSize", text.toByteArray().size).put("binary", false).put("truncated", false)
                .toString().toByteArray()
        }
        bytes["live"] = """{"ok":true,"session":{"id":"id"},"transport":{"type":"webrtc","sdp":"answer"}}""".toByteArray()
        bytes["refresh"] = """{"access_token":"fresh","refresh_token":"rotated","expires_at":4102444800,"provider":"test","user_id":"user"}""".toByteArray()
    }

    private fun change(key: String, field: String, value: Any?) {
        bytes[key] = JSONObject(bytes.getValue(key).decodeToString()).put(field, value).toString().toByteArray()
    }

    // The outer interceptor never proceeds. Only the isolated HTTP test supplies a loopback forwarder.
    private fun dashboard(selector: String, store: InMemoryHermesTokenStore, target: HermesDashboardEndpoint = endpoint,
                          enabled: Boolean = true, forward: ((Request) -> Response)? = null): HermesDashboardClient {
        val name = selector.ifEmpty { "default" }
        val http = OkHttpClient.Builder().addInterceptor { chain ->
            val request = chain.request()
            requests.add(request)
            val url = request.url
            if (forward != null) return@addInterceptor forward(request)
            val key = when (url.encodedPath) {
                "/base/api/profiles/active" -> "active"
                "/base/api/profiles/$name/soul" -> "soul"
                "/base/api/profiles" -> "profiles"
                "/base/api/fs/stat", "/base/api/fs/read-text" -> {
                    val file = when (url.queryParameter("path")) {
                        "$home/memories/USER.md" -> "user"
                        "$home/memories/MEMORY.md" -> "memory"
                        else -> "unexpected"
                    }
                    file + if (url.encodedPath.endsWith("/stat")) "-stat" else "-read"
                }
                "/base/api/audio/voice-live/session" -> "live"
                "/base/api/audio/transcribe" -> "transcribe"
                "/base/auth/native/refresh" -> "refresh"
                "/base/api/plugins/hermes-live-profile/startup" -> "plugin"
                else -> "unexpected"
            }
            onRead(key)
            if (key == "refresh") onRefreshCall(chain.call())
            val response = Response.Builder().request(request).protocol(Protocol.HTTP_1_1)
                .handshake(if (tls) handshake else null).message("fixture")
                .code(status[key] ?: if (key in bytes.keys) 200 else 500)
            val data = if (key == "plugin") {
                response.header("Cache-Control", "private, no-store")
                JSONObject().put("version", 3).put("endpoint", target.toString())
                    .put("profile", request.header(LiveStartupProfile.PROFILE_HEADER))
                    .put("selector", request.header(LiveStartupProfile.SELECTOR_HEADER))
                    .put("nonce", request.header(LiveStartupProfile.NONCE_HEADER))
                    .put("documents", JSONObject().put("USER.md", JSONObject()
                        .put("text", "public extension").put("truncated", false))).toString().toByteArray()
            } else bytes[key] ?: byteArrayOf()
            response.apply { responseOverrides(key, request) }.body(data.toResponseBody("application/json".toMediaType())).build()
        }.build()
        dispatchers.add(http.dispatcher)
        return HermesDashboardClient(target, http, store, selector, liveProfileEnabled = enabled)
    }

    /** A rejected warm-up cancels its sibling reads, but OkHttp can still record them after the warm-up returns. */
    private suspend fun clearSettledRequests() {
        withTimeout(5_000) { while (dispatchers.any { it.runningCallsCount() + it.queuedCallsCount() > 0 }) delay(10) }
        requests.clear()
    }

    private val client = dashboard("j78", tokens)
    private fun storeFor(selector: String) = InMemoryHermesTokenStore(login.copy(liveProfileLogin = "$endpoint\n$selector"))

    private fun defaultDashboard(store: InMemoryHermesTokenStore = storeFor("")): HermesDashboardClient {
        bytes["active"] = """{"current":"default"}""".toByteArray()
        change("profiles", "profiles", JSONArray().put(JSONObject().put("name", "default")
            .put("path", home).put("is_default", true)))
        return dashboard("", store)
    }

    private suspend fun post(dashboard: HermesDashboardClient = client, selector: String = "j78"): JSONObject {
        val profile = checkNotNull(dashboard.liveStartupProfile(defaultOnly = selector.isEmpty()))
        val history = JSONArray().put(LiveStartupBudget.message("developer", "rules"))
            .put(LiveStartupBudget.message("assistant", "previous"))
        val created = dashboard.createLiveSession("offer", history, profile, { true }, phoneOrigin = true)
        assertEquals("id", created.id)
        assertEquals("answer", created.sdp)
        val post = requests.last()
        assertEquals("POST", post.method)
        assertEquals(endpoint.route("api/audio/voice-live/session").encodedPath, post.url.encodedPath)
        assertEquals(selector.takeIf { it.isNotEmpty() }, post.url.queryParameter("profile"))
        val body = checkNotNull(post.body)
        assertTrue(body.isOneShot())
        val sent = JSONObject(Buffer().apply { body.writeTo(this) }.readUtf8()).getJSONArray("history")
        assertEquals(3, sent.length())
        assertEquals("previous", LiveStartupBudget.text(sent.getJSONObject(2)))
        assertEquals("user", sent.getJSONObject(1).getString("role"))
        assertTrue((0 until sent.length()).sumOf { LiveStartupBudget.cost(LiveStartupBudget.text(sent.getJSONObject(it))) }
            <= LiveStartupBudget.MAX_COST)
        for (r in requests) {
            assertEquals("Bearer synthetic", r.header("Authorization"))
            assertEquals("no-store", r.header("Cache-Control"))
            assertNull(r.header(LiveStartupProfile.NONCE_HEADER))
            assertFalse(r.url.encodedPath.contains("/plugins/"))
            if (r !== post) assertEquals("GET", r.method)
            if (r.url.encodedPath.contains("/fs/")) {
                assertEquals(selector.ifEmpty { "default" }, r.url.queryParameter("profile"))
                assertEquals(2, r.url.querySize)
            }
        }
        return JSONObject(LiveStartupBudget.text(sent.getJSONObject(1))).getJSONObject("profile_documents")
    }

    private suspend fun allDocuments() {
        val docs = post()
        assertEquals(9, requests.size)
        verifyDocuments(docs, listOf("soul", "user", "memory"))
    }

    private fun verifyDocuments(docs: JSONObject, keys: List<String>) {
        assertEquals(keys.size, docs.length())
        for (key in keys) {
            val doc = docs.getJSONObject("${key.uppercase()}.md")
            assertEquals("J78 public $key", doc.getString("text"))
            assertFalse(doc.getBoolean("truncated"))
        }
    }

    @Test fun emptySelectorDiscardsEveryResultWithoutExactDashboardCurrent() = runBlocking {
        val empty = dashboard("", storeFor(""))
        status["plugin"] = 200
        for (body in listOf("""{"active":"default","current":"j78"}""", """{"active":"default"}""",
            """{"current":null}""", """{"current":true}""", """{"current":"Default"}""",
            """{"current":" default "}""", """{"current":"other","current":"default"}""",
            """{"current":"default"} trailing""")) {
            bytes["active"] = body.toByteArray()
            assertNull(empty.liveStartupProfile())
            assertInvalidScopeRequests()
            requests.clear()
        }
        bytes["active"] = """{"current":"default"}""".toByteArray()
        for (code in listOf(404, 405, 500)) {
            status["active"] = code
            assertNull(empty.liveStartupProfile(defaultOnly = true))
            assertInvalidScopeRequests()
            requests.clear()
        }
    }

    private fun assertInvalidScopeRequests() {
        val paths = requests.map { it.url.encodedPath }
        assertTrue("/base/api/profiles/active" in paths)
        assertTrue(paths.all { it in setOf("/base/api/profiles/active", "/base/api/profiles/default/soul", "/base/api/profiles") })
    }

    @Test fun firstPhaseRunsConcurrentlyAndNonDefaultScopeDiscardsTheResults() = runBlocking {
        bytes["active"] = """{"current":"other"}""".toByteArray()
        change("profiles", "profiles", JSONArray().put(JSONObject().put("name", "default")
            .put("path", home).put("is_default", true)))
        val firstPhase = CountDownLatch(3)
        val release = CountDownLatch(1)
        val dashboard = dashboard("", storeFor(""))
        onRead = {
            if (it in listOf("active", "soul", "profiles")) {
                firstPhase.countDown()
                check(release.await(10, TimeUnit.SECONDS))
            }
        }
        val read = async { dashboard.readLiveStartupProfile() }
        try {
            withTimeout(5_000) { while (firstPhase.count > 0) delay(10) }
            assertFalse(read.isCompleted)
        } finally {
            release.countDown()
        }
        assertNull(withTimeout(5_000) { read.await() }.profile)
    }

    @Test fun defaultProofRequiresDirectTlsAndUnchangedLogin() = runBlocking {
        val store = storeFor("")
        val empty = dashboard("", store)
        bytes["active"] = """{"current":"default"}""".toByteArray()
        tls = false
        assertNull(empty.liveStartupProfile())
        assertInvalidScopeRequests()
        requests.clear()
        tls = true
        onRead = { if (it == "active") store.clear() }
        assertNull(empty.liveStartupProfile())
        assertInvalidScopeRequests()
    }

    @Test fun dashboardDefaultOverridesStickyActiveAndPostStaysUnscoped() = runBlocking {
        bytes["active"] = """{"active":"other","current":"default"}""".toByteArray()
        change("profiles", "profiles", JSONArray().put(JSONObject().put("name", "default")
            .put("is_default", true).put("path", home)))
        verifyDocuments(post(dashboard("", storeFor("")), ""), listOf("soul", "user", "memory"))
        assertTrue(requests.any { it.url == endpoint.route("api/profiles/active") })
        assertTrue(requests.any { it.url == endpoint.route("api/profiles/default/soul") })
        assertNull(requests.last().url.query)
    }

    @Test fun invalidScopeProofClearsRememberedDocuments() = runBlocking {
        val client = defaultDashboard()
        val proof = bytes.getValue("active")
        val invalidProofs: List<() -> Unit> = listOf(
            { status["active"] = 403 },
            { status["active"] = 500 },
            { bytes["active"] = """{"active":"default"}""".toByteArray() },
            { bytes["active"] = byteArrayOf(0xc3.toByte(), 0x28) },
            { responseOverrides = { key, _ -> if (key == "active") header("Age", "1") } },
        )
        for (invalidProof in invalidProofs) {
            client.warmLiveStartupProfile()
            invalidProof()
            requests.clear()
            assertNull(client.readLiveStartupProfileForCall(defaultOnly = true, onRemembered = {}) {}.profile)
            assertEquals(listOf(endpoint.route("api/profiles/active")), requests.map { it.url })
            status.remove("active")
            bytes["active"] = proof
            responseOverrides = { _, _ -> }
            assertRememberedFiles(client, expected = false)
        }
    }

    @Test fun rememberedDefaultCallPostsWithOnlyTheScopeProof() = runBlocking {
        val client = defaultDashboard()
        client.warmLiveStartupProfile()
        requests.clear()
        val result = client.readLiveStartupProfileForCall(defaultOnly = true, onRemembered = {}) {}
        val records = mutableListOf<String>()
        client.createLiveSession("offer", startupHistory(), phoneOrigin = true,
            startupContext = result.copy(diagnostic = { records += it }))
        assertEquals(listOf(endpoint.route("api/profiles/active"), endpoint.route("api/audio/voice-live/session")), requests.map { it.url })
        val history = JSONObject(requestBody(requests.last())).getJSONArray("history")
        verifyDocuments(JSONObject(LiveStartupBudget.text(history.getJSONObject(1))).getJSONObject("profile_documents"),
            listOf("soul", "user", "memory"))
        assertTrue(records.single().contains("profile=INJECTED reason=cached"))
    }

    @Test fun rememberedBareWatchWakeRecoversFromADroppedScopeConnection() = runBlocking {
        val client = plainDefaultDashboard()
        client.warmLiveStartupProfile()
        requests.clear()
        val attempts = AtomicInteger()
        onRead = { if (it == "active" && attempts.incrementAndGet() == 1) throw EOFException("fixture disconnect") }

        val result = client.readLiveStartupProfileForCall(defaultOnly = true, onRemembered = {}) {}
        assertBareWatchWake(client, result, "cached")
        assertEquals(listOf("api/profiles/active", "api/profiles/active", "api/audio/voice-live/session"),
            requests.map { it.url.encodedPath.removePrefix("/base/") })
    }

    @Test fun rememberedBareWatchWakeDropsDocumentsIfThePairChangedAfterProof() = runBlocking {
        val client = plainDefaultDashboard()
        client.warmLiveStartupProfile()
        val result = client.readLiveStartupProfileForCall(defaultOnly = true, onRemembered = {}) {}
        assertEquals(StartupContextReason.CACHED, result.profileReason)
        tokens.save(checkNotNull(tokens.load()).copy(accessToken = "fresh", refreshToken = "rotated"))

        val baseline = JSONArray().put(LiveStartupBudget.message("developer", "rules"))
        val records = mutableListOf<String>()
        client.createLiveSession("offer", baseline, phoneOrigin = false,
            startupContext = result.copy(wake = true, diagnostic = { records += it }))
        assertEquals("Bearer fresh", requests.last().header("Authorization"))
        assertEquals(baseline.toString(), JSONObject(requestBody(requests.last())).getJSONArray("history").toString())
        assertEquals("startup_context origin=WATCH wake=true scheme=http profile=NONE reason=login_changed " +
            "soul=0/0 user=0/0 memory=0/0 chat_rows=0 chat=NONE chat_reason=no_selection history=1 dev=1 user_msgs=0 assistant=0",
            records.single())
    }

    @Test fun rejectedRememberedProofRefreshesOnceAndPostsWithTheCommittedPair() = runBlocking {
        val store = storeFor("")
        val client = defaultDashboard(store)
        client.warmLiveStartupProfile()
        requests.clear()
        val refreshCalls = CopyOnWriteArrayList<Call>()
        onRefreshCall = { refreshCalls += it }
        responseOverrides = { key, request ->
            if (key == "active" && request.header("Authorization") == "Bearer synthetic") code(401)
        }

        val result = client.readLiveStartupProfileForCall(defaultOnly = true, onRemembered = {}) {}
        assertEquals(StartupContextReason.CACHED, result.profileReason)
        assertEquals("rotated", store.load()?.refreshToken)
        assertEquals(0L, refreshCalls.single().timeout().timeoutNanos())
        client.createLiveSession("offer", startupHistory(), phoneOrigin = true, startupContext = result)
        assertEquals(listOf("api/profiles/active", "auth/native/refresh", "api/profiles/active", "api/audio/voice-live/session"),
            requests.map { it.url.encodedPath.removePrefix("/base/") })
        assertEquals(listOf("Bearer synthetic", null, "Bearer fresh", "Bearer fresh"), requests.map { it.header("Authorization") })
        val sent = JSONObject(requestBody(requests.last())).getJSONArray("history")
        verifyDocuments(JSONObject(LiveStartupBudget.text(sent.getJSONObject(1))).getJSONObject("profile_documents"),
            listOf("soul", "user", "memory"))
    }

    @Test fun rejectedRememberedProofStillNeedsItsRetryBeforeThePostDeadline() = runBlocking {
        val client = defaultDashboard()
        client.warmLiveStartupProfile()
        requests.clear()
        val retryStarted = CompletableDeferred<Unit>()
        val release = CountDownLatch(1)
        responseOverrides = { key, request ->
            if (key == "active") {
                if (request.header("Authorization") == "Bearer synthetic") code(401)
                else {
                    retryStarted.complete(Unit)
                    check(release.await(10, TimeUnit.SECONDS))
                }
            }
        }
        lateinit var snapshot: () -> LiveStartupContext
        val read = async { client.readLiveStartupProfileForCall(defaultOnly = true, onRemembered = {}) { snapshot = it } }
        try {
            withTimeout(5_000) { retryStarted.await() }
            val result = withTimeoutOrNull(50) { read.await() } ?: snapshot()
            assertEquals(StartupContextReason.TIMEOUT, result.profileReason)
            checkStartupFallback(client, result, "profile=NONE reason=timeout", scheme = "https")
        } finally {
            release.countDown()
        }
        assertEquals(StartupContextReason.CACHED, withTimeout(5_000) { read.await() }.profileReason)
    }

    @Test fun rememberedExplicitCallNeedsNoProfileRequests() = runBlocking {
        val client = plainHttp()
        var now = 0L
        client.profileCacheClock = { now }
        client.warmLiveStartupProfile()
        requests.clear()
        now = TimeUnit.HOURS.toMillis(24) - 1
        val result = client.readLiveStartupProfileForCall(defaultOnly = false, onRemembered = {}) {}
        assertEquals(StartupContextReason.CACHED, result.profileReason)
        verifyDocuments(checkNotNull(profileDocuments(result.profile)), listOf("soul", "user", "memory"))
        assertTrue(requests.isEmpty())

        now++
        val fresh = client.readLiveStartupProfileForCall(defaultOnly = false, onRemembered = { error("Expired cache") }) {}
        assertEquals(StartupContextReason.OK, fresh.profileReason)
        assertEquals(1, requests.count { it.url == httpEndpoint.route("api/profiles") })
    }

    @Test fun pendingDefaultScopeProofKeepsRememberedDocumentsOutOfThePost() = runBlocking {
        val client = defaultDashboard()
        client.warmLiveStartupProfile()
        requests.clear()
        val started = CompletableDeferred<Unit>()
        val release = CountDownLatch(1)
        onRead = {
            if (it == "active") {
                started.complete(Unit)
                check(release.await(10, TimeUnit.SECONDS))
            }
        }
        lateinit var snapshot: () -> LiveStartupContext
        val read = async { client.readLiveStartupProfileForCall(defaultOnly = true, onRemembered = {}) { snapshot = it } }
        try {
            withTimeout(5_000) { started.await() }
            val context = withTimeoutOrNull(50) { read.await() } ?: snapshot()
            assertNull(context.profile)
            assertEquals(StartupContextReason.TIMEOUT, context.profileReason)
            val history = startupHistory()
            val records = mutableListOf<String>()
            client.createLiveSession("offer", history, phoneOrigin = true,
                startupContext = context.copy(diagnostic = { records += it }))
            assertEquals(listOf(endpoint.route("api/profiles/active"), endpoint.route("api/audio/voice-live/session")), requests.map { it.url })
            assertEquals(history.toString(), JSONObject(requestBody(requests.last())).getJSONArray("history").toString())
            assertTrue(records.single().contains("profile=NONE reason=timeout"))
        } finally {
            release.countDown()
        }
        assertEquals(StartupContextReason.CACHED, withTimeout(5_000) { read.await() }.profileReason)
    }

    @Test fun rememberedProofTransportFailureReportsErrorAndKeepsDocuments() = runBlocking {
        val client = defaultDashboard()
        client.warmLiveStartupProfile()
        requests.clear()
        onRead = { if (it == "active") throw IOException("private transport failure") }
        val result = client.readLiveStartupProfileForCall(defaultOnly = true, onRemembered = {}) {}
        assertEquals(StartupContextReason.ERROR, result.profileReason)
        assertEquals(List(2) { endpoint.route("api/profiles/active") }, requests.map { it.url })
        checkStartupFallback(client, LiveStartupContext(awaitProfile = { result }), "profile=NONE reason=error", scheme = "https") {
            assertTrue(it.endsWith(" profile_error=IOException"))
        }
        assertRememberedFiles(client, expected = true)
    }

    @Test fun rejectedBackgroundProofSkipsRefreshAndRejectedCallRetryStops() = runBlocking {
        val client = defaultDashboard()
        client.warmLiveStartupProfile()
        status["active"] = 401
        requests.clear()
        client.warmLiveStartupProfile()
        assertTrue(requests.any { it.url == endpoint.route("api/profiles/active") })
        assertFalse(requests.any { it.url == endpoint.route("auth/native/refresh") })

        clearSettledRequests()
        val result = client.readLiveStartupProfileForCall(defaultOnly = true, onRemembered = {}) {}
        assertEquals(StartupContextReason.UNAUTHORIZED, result.profileReason)
        assertNull(result.profile)
        assertEquals(listOf("api/profiles/active", "auth/native/refresh", "api/profiles/active"),
            requests.map { it.url.encodedPath.removePrefix("/base/") })
        status.remove("active")
        assertRememberedFiles(client, expected = true)
    }

    @Test fun olderReadCannotRepopulateDocumentsClearedByNewerScopeProof() = runBlocking {
        val client = defaultDashboard()
        client.warmLiveStartupProfile()
        val releaseRoster = CountDownLatch(1)
        val olderRoster = CompletableDeferred<Unit>()
        onRead = {
            if (it == "profiles" && olderRoster.complete(Unit)) check(releaseRoster.await(10, TimeUnit.SECONDS))
        }
        lateinit var snapshot: () -> LiveStartupContext
        val older = async { client.readLiveStartupProfile { snapshot = it } }
        try {
            withTimeout(5_000) {
                olderRoster.await()
                while (snapshot().profile?.let { "SOUL.md" !in it.cachedDocuments } != true) delay(10)
            }
            status["active"] = 403
            assertNull(client.readLiveStartupProfileForCall(defaultOnly = true, onRemembered = {}) {}.profile)
            status.remove("active")
            releaseRoster.countDown()
            assertEquals(StartupContextReason.OK, withTimeout(5_000) { older.await() }.profileReason)
        } finally {
            releaseRoster.countDown()
        }
        assertRememberedFiles(client, expected = false)
    }

    @Test fun olderScopeRejectionCannotClearDocumentsSavedByNewerRead() = runBlocking {
        val client = defaultDashboard()
        client.warmLiveStartupProfile()
        val releaseProof = CountDownLatch(1)
        val olderProof = CompletableDeferred<Unit>()
        onRead = {
            if (it == "active" && olderProof.complete(Unit)) check(releaseProof.await(10, TimeUnit.SECONDS))
        }
        val older = async { client.readLiveStartupProfileForCall(defaultOnly = true, onRemembered = {}) {} }
        try {
            withTimeout(5_000) { olderProof.await() }
            assertEquals(StartupContextReason.OK, client.readLiveStartupProfile().profileReason)
            status["active"] = 403
            releaseProof.countDown()
            assertNull(withTimeout(5_000) { older.await() }.profile)
        } finally {
            releaseProof.countDown()
        }
        status.remove("active")
        assertRememberedFiles(client, expected = true)
    }

    @Test fun warmupAndColdCallShareOneReadAndItsCompletedDocuments() = runBlocking {
        val client = plainDefaultDashboard()
        val roster = CompletableDeferred<Unit>()
        val release = CountDownLatch(1)
        onRead = {
            if (it == "profiles") {
                roster.complete(Unit)
                check(release.await(10, TimeUnit.SECONDS))
            }
        }
        val warmup = async { client.warmLiveStartupProfile() }
        val callSnapshot = CompletableDeferred<() -> LiveStartupContext>()
        try {
            withTimeout(5_000) { roster.await() }
            val call = async {
                client.readLiveStartupProfileForCall(defaultOnly = true, onRemembered = { error("Cold call") }) {
                    callSnapshot.complete(it)
                }
            }
            withTimeout(5_000) {
                val snapshot = callSnapshot.await()
                while (snapshot().profile == null) delay(10)
                assertEquals(StartupContextReason.TIMEOUT, snapshot().profileReason)
                verifyDocuments(checkNotNull(profileDocuments(snapshot().profile)), listOf("soul"))
            }
            assertNull(withTimeoutOrNull(50) { call.await() })
            warmup.cancelAndJoin()
            release.countDown()
            assertBareWatchWake(client, withTimeout(5_000) { call.await() }, "ok")
            assertEquals(1, requests.count { it.url == httpEndpoint.route("api/profiles") })
            assertEquals(1, requests.count { it.url == httpEndpoint.route("api/profiles/active") })
        } finally {
            release.countDown()
        }
    }

    @Test fun bareWatchWakeRefreshesOnceAfterACompletedRejectedWarmup() = runBlocking {
        val client = plainDefaultDashboard()
        responseOverrides = { key, request ->
            if (key == "active" && request.header("Authorization") == "Bearer synthetic") code(401)
        }
        client.warmLiveStartupProfile()
        assertFalse(requests.any { it.url == httpEndpoint.route("auth/native/refresh") })
        assertEquals("synthetic", tokens.load()?.accessToken)
        clearSettledRequests()

        val result = client.readLiveStartupProfileForCall(defaultOnly = true, onRemembered = { error("Cold call") }) {}
        assertBareWatchWake(client, result, "ok")
        assertEquals(1, requests.count { it.url == httpEndpoint.route("auth/native/refresh") })
        assertEquals(listOf("Bearer synthetic", "Bearer fresh"), requests.filter { it.url == httpEndpoint.route("api/profiles/active") }
            .map { it.header("Authorization") })
        assertEquals("Bearer fresh", requests.last().header("Authorization"))
    }

    @Test fun coldCallRetriesAReadStartedBeforeTheTokenPairRotated() = runBlocking {
        val client = plainHttp()
        val roster = CompletableDeferred<Unit>()
        val release = CountDownLatch(1)
        onRead = {
            if (it == "profiles" && roster.complete(Unit)) check(release.await(10, TimeUnit.SECONDS))
        }
        val warmup = async { client.warmLiveStartupProfile() }
        try {
            withTimeout(5_000) { roster.await() }
            tokens.save(checkNotNull(tokens.load()).copy(accessToken = "current", refreshToken = "current-refresh"))
            val joined = CompletableDeferred<Unit>()
            val call = async {
                client.readLiveStartupProfileForCall(defaultOnly = false, onRemembered = { error("Cold call") }) { joined.complete(Unit) }
            }
            withTimeout(5_000) { joined.await() }
            warmup.cancelAndJoin()
            release.countDown()

            val result = withTimeout(5_000) { call.await() }
            assertEquals(StartupContextReason.OK, result.profileReason)
            verifyDocuments(checkNotNull(profileDocuments(result.profile)), listOf("soul", "user", "memory"))
            assertEquals(listOf("Bearer synthetic", "Bearer current"), requests.filter { it.url == httpEndpoint.route("api/profiles") }
                .map { it.header("Authorization") })
            assertFalse(requests.any { it.url == httpEndpoint.route("auth/native/refresh") })
        } finally {
            release.countDown()
        }
    }

    @Test fun coldCallDoesNotRetryTheSharedReadAfterLoginChanges() = runBlocking {
        val client = plainHttp()
        val roster = CompletableDeferred<Unit>()
        val release = CountDownLatch(1)
        onRead = {
            if (it == "profiles" && roster.complete(Unit)) check(release.await(10, TimeUnit.SECONDS))
        }
        val warmup = async { client.warmLiveStartupProfile() }
        try {
            withTimeout(5_000) { roster.await() }
            val joined = CompletableDeferred<Unit>()
            val call = async {
                client.readLiveStartupProfileForCall(defaultOnly = false, onRemembered = { error("Cold call") }) { joined.complete(Unit) }
            }
            withTimeout(5_000) { joined.await() }
            tokens.save(checkNotNull(tokens.load()).copy(userId = "other", accessToken = "other", refreshToken = "other-refresh"))
            release.countDown()
            val result = withTimeout(5_000) { call.await() }
            assertEquals(StartupContextReason.LOGIN_CHANGED, result.profileReason)
            assertNull(result.profile)
            withTimeout(5_000) { warmup.await() }
            assertEquals(1, requests.count { it.url == httpEndpoint.route("api/profiles") })
            assertTrue(requests.all { it.header("Authorization") == "Bearer synthetic" })
        } finally {
            release.countDown()
        }
    }

    @Test fun coldCallJoiningARejectedWarmupCanRefreshOnce() = runBlocking {
        val client = plainHttp()
        val soul = CompletableDeferred<Unit>()
        val release = CountDownLatch(1)
        onRead = {
            if (it == "soul" && soul.complete(Unit)) check(release.await(10, TimeUnit.SECONDS))
        }
        responseOverrides = { key, request ->
            if (key == "soul" && request.header("Authorization") == "Bearer synthetic") code(401)
        }
        val warmup = async { client.warmLiveStartupProfile() }
        try {
            withTimeout(5_000) { soul.await() }
            val joined = CompletableDeferred<Unit>()
            val call = async {
                client.readLiveStartupProfileForCall(defaultOnly = false, onRemembered = { error("Cold call") }) { joined.complete(Unit) }
            }
            withTimeout(5_000) { joined.await() }
            release.countDown()
            assertEquals(StartupContextReason.OK, withTimeout(5_000) { call.await() }.profileReason)
            withTimeout(5_000) { warmup.await() }
            assertEquals(1, requests.count { it.url == httpEndpoint.route("auth/native/refresh") })
            assertEquals(listOf("Bearer synthetic", "Bearer fresh"),
                requests.filter { it.url == httpEndpoint.route("api/profiles/j78/soul") }.map { it.header("Authorization") })
        } finally {
            release.countDown()
        }
    }

    private suspend fun assertRememberedFiles(client: HermesDashboardClient, expected: Boolean) {
        withStalledProfile(client, stalled = { it != "active" && it != "soul" }) { snapshot ->
            withTimeout(5_000) {
                while (profileDocuments(snapshot().profile)?.has("SOUL.md") != true) delay(10)
            }
            val docs = checkNotNull(profileDocuments(snapshot().profile))
            verifyDocuments(docs, if (expected) listOf("soul", "user", "memory") else listOf("soul"))
        }
    }

    @Test fun isolatedStockDashboardHttp() = runBlocking {
        val origin = System.getenv("J78_HTTP_ORIGIN")
        assumeTrue("See verification/J79.md for isolated HTTP setup", origin != null)
        val port = requireNotNull(Regex("""http://127[.]0[.]0[.]1:([1-9][0-9]{0,4})""")
            .matchEntire(requireNotNull(origin))).groupValues[1].toInt()
        require(port in 1..65535)
        val bearer = requireNotNull(System.getenv("J78_HTTP_BEARER")).also { require(it.isNotBlank()) }
        val local = OkHttpClient.Builder().proxy(Proxy.NO_PROXY).followRedirects(false)
            .followSslRedirects(false).retryOnConnectionFailure(false).callTimeout(HermesDashboardClient.PROFILE_READ_MS, TimeUnit.MILLISECONDS).build()
        for (name in listOf("j78", "missing")) {
            requests.clear()
            val codes = ConcurrentHashMap<Request, Int>()
            val stock = dashboard(name, storeFor(name)) { request ->
                val path = request.url.encodedPath
                when (request.method) {
                    "GET" -> check(path in setOf("/base/api/profiles", "/base/api/profiles/$name/soul",
                        "/base/api/fs/stat", "/base/api/fs/read-text"))
                    "POST" -> {
                        check(path == "/base/api/audio/voice-live/session" && request.url.encodedQuery == "profile=$name")
                        check(request.body?.isOneShot() == true)
                    }
                    else -> error("Unexpected isolated dashboard method")
                }
                val target = request.url.newBuilder().scheme("http").host("127.0.0.1").port(port)
                    .encodedPath(path.removePrefix("/base")).build()
                val forwarded = request.newBuilder().url(target).header("Authorization", "Bearer $bearer").build()
                val result = local.newCall(forwarded).execute()
                codes[request] = result.code
                result.newBuilder().request(request).handshake(handshake).build()
            }
            val docs = post(stock, name)
            assertTrue(requests.any { it.url.encodedPath == "/base/api/profiles/$name/soul" })
            assertEquals(200, codes.getValue(requests.single { it.method == "POST" }))
            if (name == "j78") {
                verifyDocuments(docs, listOf("soul", "user", "memory"))
                assertEquals(9, requests.size)
            } else {
                verifyDocuments(docs, listOf("soul", "user"))
                assertFalse(docs.has("MEMORY.md"))
                val probe = requests.single { it.url.queryParameter("path")?.endsWith("/memories/MEMORY.md") == true }
                assertEquals("/base/api/fs/stat", probe.url.encodedPath)
                assertEquals(404, codes.getValue(probe))
                assertEquals(7, requests.size)
            }
        }
    }

    @Test fun coldRosterPastOldPhoneDeadlineStillPostsAllDocumentsOnce() = runBlocking {
        // Keep the roster slow in the interceptor fixture.
        onRead = { if (it == "profiles") Thread.sleep(1_000) }
        allDocuments()
    }

    @Test fun stockWithoutPlugin() = runBlocking { allDocuments() }

    @Test fun isolatedStockDashboardBytes() = runBlocking {
        // Bodies of a stock Hermes dashboard (commit 4f19896848) that served a throwaway home. The variable replays another capture.
        val dir = System.getenv("J78_STOCK_FIXTURES")?.takeIf { it.isNotBlank() }
        for (key in fixtures) bytes[key] = if (dir != null) File(dir, "$key.json").readBytes()
            else checkNotNull(javaClass.getResourceAsStream("/j78-stock/$key.json")) { "missing stock body $key" }.use { it.readBytes() }
        val profiles = JSONObject(bytes.getValue("profiles").decodeToString()).getJSONArray("profiles")
        home = (0 until profiles.length()).map { profiles.getJSONObject(it) }
            .single { it.getString("name") == "j78" }.getString("path")
        allDocuments()
    }

    @Test fun sshAndDeniedSiblingKeepOnlySoul() = runBlocking {
        change("user-stat", "mtimeMs", null)
        status["memory-stat"] = 403
        assertEquals(setOf("SOUL.md"), post().keys().asSequence().toSet())
        assertFalse(requests.any { it.url.encodedPath.endsWith("read-text") })
    }

    @Test fun missingSoulAndTruncatedUserKeepMemory() = runBlocking {
        change("soul", "exists", false)
        change("user-read", "truncated", true)
        assertEquals(setOf("MEMORY.md"), post().keys().asSequence().toSet())
    }

    @Test fun wrongRosterDoesNotProbeFiles() = runBlocking {
        change("profiles", "profiles", JSONArray().put(JSONObject().put("name", "other").put("path", home)))
        assertEquals(setOf("SOUL.md"), post().keys().asSequence().toSet())
        assertEquals(3, requests.size)
    }

    @Test fun inconsistentNamedHomeDoesNotProbeFiles() = runBlocking {
        change("profiles", "profiles", JSONArray().put(JSONObject().put("name", "j78")
            .put("is_default", false).put("path", "/tmp/other")))
        assertEquals(setOf("SOUL.md"), post().keys().asSequence().toSet())
        assertEquals(3, requests.size)
    }

    @Test fun wrongPathAndBinaryAreDropped() = runBlocking {
        change("user-read", "path", "$home/memories/MEMORY.md")
        change("memory-read", "binary", true)
        assertEquals(setOf("SOUL.md"), post().keys().asSequence().toSet())
    }

    @Test fun changedStampAndSizeMismatchAreDropped() = runBlocking {
        onRead = { if (it == "user-read") change("user-stat", "stamp", "b".repeat(32)) }
        change("memory-read", "byteSize", 1)
        assertEquals(setOf("SOUL.md"), post().keys().asSequence().toSet())
    }

    @Test fun denialNeverFallsThroughToPlugin() = runBlocking {
        status["soul"] = 403
        status["profiles"] = 404
        assertNull(client.liveStartupProfile())
        assertEquals(2, requests.size)
    }

    @Test fun legacyExtensionOnlyWhenBothRoutesAbsent() = runBlocking {
        status["soul"] = 404
        status["profiles"] = 405
        status["plugin"] = 200
        assertNotNull(client.liveStartupProfile())
        assertEquals(3, requests.size)
        assertEquals(endpoint.route(LiveStartupProfile.ROUTE), requests.last().url)
    }

    @Test fun corruptUtf8AndWrongProfileDoNotPoisonValidSibling() = runBlocking {
        bytes["soul"] = byteArrayOf(0xc3.toByte(), 0x28)
        change("memory-read", "profile", "other")
        assertEquals(setOf("USER.md"), post().keys().asSequence().toSet())
    }

    @Test fun noHandshakeNoContext() = runBlocking {
        tls = false
        assertNull(client.liveStartupProfile())
    }

    @Test fun loginLostDuringReadDiscardsEverything() = runBlocking {
        onRead = { if (it == "profiles") tokens.clear() }
        assertNull(client.liveStartupProfile())
        assertTrue(requests.any { it.url == endpoint.route("api/profiles") })
        assertFalse(requests.any { "/fs/" in it.url.encodedPath })
    }

    private val httpEndpoint = HermesDashboardEndpoint.parse("http://100.64.0.2:9119/base")
    private fun plainHttp(selector: String = "j78", session: HermesBearerSession = login.copy(liveProfileLogin = null)): HermesDashboardClient {
        tokens.save(session)
        tls = false
        return dashboard(selector, tokens, httpEndpoint)
    }

    private fun plainDefaultDashboard(): HermesDashboardClient {
        bytes["active"] = """{"current":"default"}""".toByteArray()
        change("profiles", "profiles", JSONArray().put(JSONObject().put("name", "default")
            .put("path", home).put("is_default", true)))
        return plainHttp("")
    }

    private suspend fun assertBareWatchWake(client: HermesDashboardClient, context: LiveStartupContext, reason: String) {
        val baseline = JSONArray().put(LiveStartupBudget.message("developer", "rules"))
        val diagnostics = mutableListOf<String>()
        client.createLiveSession("offer", baseline, phoneOrigin = false,
            startupContext = LiveStartupContext(wake = true, diagnostic = { diagnostics += it }, awaitProfile = { context }))
        val sent = JSONObject(requestBody(requests.last())).getJSONArray("history")
        val diagnostic = diagnostics.single()
        assertTrue(diagnostic, diagnostic.startsWith("startup_context origin=WATCH wake=true scheme=http " +
            "profile=INJECTED reason=$reason "))
        assertTrue(diagnostic.contains("chat_rows=0 chat=NONE chat_reason=no_selection"))
        val data = JSONObject(LiveStartupBudget.text(sent.getJSONObject(1)))
        verifyDocuments(data.getJSONObject("profile_documents"), listOf("soul", "user", "memory"))
        assertFalse(data.has("prior_selected_chat"))
        assertEquals("developer", sent.getJSONObject(sent.length() - 1).getString("role"))
    }

    @Test fun existingPlainHttpLoginReadsAndPostsAllThreeDocumentsUnscoped() = runBlocking {
        bytes["active"] = """{"active":"other","current":"default"}""".toByteArray()
        change("profiles", "profiles", JSONArray().put(JSONObject().put("name", "default")
            .put("is_default", true).put("path", home)))
        verifyDocuments(post(plainHttp(""), ""), listOf("soul", "user", "memory"))
        assertTrue(requests.any { it.url == httpEndpoint.route("api/profiles/active") })
        assertTrue(requests.all { it.url.port == 9119 && !it.url.isHttps })
        assertNull(tokens.load()?.liveProfileLogin)
    }

    @Test fun expiredByClockLoginReadsDocumentsWithoutRefreshing() = runBlocking {
        val expired = login.copy(expiresAt = 1, liveProfileLogin = null)
        val client = plainHttp(session = expired)
        val result = client.readLiveStartupProfile()
        assertEquals(expired, tokens.load())
        val history = JSONArray().put(LiveStartupBudget.message("developer", "rules"))
        val appended = checkNotNull(result.profile).appendTo(history)
        verifyDocuments(JSONObject(LiveStartupBudget.text(appended.getJSONObject(1))).getJSONObject("profile_documents"),
            listOf("soul", "user", "memory"))
        assertTrue(requests.any { it.url == httpEndpoint.route("api/profiles/j78/soul") })
        assertEquals(8, requests.size)
        assertTrue(requests.all { it.header("Authorization") == "Bearer synthetic" })
    }

    @Test fun profileRefreshSavesChangedIdentityAndOmitsDocuments() = runBlocking {
        status["soul"] = 401
        change("refresh", "user_id", "other")
        val result = client.readLiveStartupProfile()
        assertNull(result.profile)
        assertEquals(StartupContextReason.REFRESH_FAILED, result.profileReason)
        assertEquals(HermesBearerSession("fresh", "rotated", 4102444800L, "test", "other"), tokens.load())
        assertEquals(endpoint.route("auth/native/refresh"), requests.last().url)
        assertEquals(1, requests.count { it.url == endpoint.route("auth/native/refresh") })
    }

    @Test fun profileRefreshSavesOrdinaryTokenPairWhenAccessTokenIsNotAString() = runBlocking {
        status["soul"] = 401
        change("refresh", "access_token", 123)
        val result = client.readLiveStartupProfile()
        assertNull(result.profile)
        assertEquals(StartupContextReason.REFRESH_FAILED, result.profileReason)
        assertEquals(login.copy(accessToken = "123", refreshToken = "rotated", expiresAt = 4102444800L), tokens.load())
        assertEquals(endpoint.route("auth/native/refresh"), requests.last().url)
        assertEquals(1, requests.count { it.url == endpoint.route("auth/native/refresh") })
    }

    @Test fun cancelledProfileRefreshCommitsRotatedPairForConcurrentOrdinaryCall() = runBlocking {
        val client = plainHttp()
        val refreshStarted = CompletableDeferred<Unit>()
        val ordinaryRejected = CompletableDeferred<Unit>()
        val releaseRefresh = CountDownLatch(1)
        onRead = { key ->
            if (key == "refresh") {
                refreshStarted.complete(Unit)
                check(releaseRefresh.await(10, TimeUnit.SECONDS))
            }
        }
        responseOverrides = { key, request ->
            if (key in listOf("soul", "live") && request.header("Authorization") == "Bearer synthetic") {
                code(401)
                if (key == "live") ordinaryRejected.complete(Unit)
            }
        }
        val read = async { client.readLiveStartupProfile() }
        try {
            withTimeout(5_000) { refreshStarted.await() }
            read.cancel()
            val ordinary = async { client.createLiveSession("offer", JSONArray(), phoneOrigin = false) }
            withTimeout(5_000) { ordinaryRejected.await() }
            assertEquals("refresh", tokens.load()?.refreshToken)
            releaseRefresh.countDown()
            assertEquals("id", withTimeout(5_000) { ordinary.await() }.id)
            read.join()
            assertTrue(read.isCancelled)
            assertEquals(HermesBearerSession("fresh", "rotated", 4102444800L, "test", "user"), tokens.load())
            assertEquals(listOf("Bearer synthetic", "Bearer fresh"), requests
                .filter { it.url.encodedPath == httpEndpoint.route("api/audio/voice-live/session").encodedPath }
                .map { it.header("Authorization") })
            assertEquals(1, requests.count { it.url == httpEndpoint.route("auth/native/refresh") })
            assertEquals(1, requests.count { it.url.encodedPath.endsWith("/soul") })
        } finally {
            releaseRefresh.countDown()
        }
    }

    @Test fun stalledProfileRefreshLetsLivePostAndCommitsForAWaitingOrdinaryRequest() = runBlocking {
        val store = storeFor("")
        val client = defaultDashboard(store)
        client.warmLiveStartupProfile()
        requests.clear()
        bytes["transcribe"] = """{"ok":true,"transcript":"synthetic transcript"}""".toByteArray()
        val refreshStarted = CompletableDeferred<Unit>()
        val ordinaryRejected = CompletableDeferred<Unit>()
        val releaseRefresh = CountDownLatch(1)
        val refreshCalls = CopyOnWriteArrayList<Call>()
        onRefreshCall = { call ->
            refreshCalls += call
            refreshStarted.complete(Unit)
            check(releaseRefresh.await(10, TimeUnit.SECONDS))
        }
        responseOverrides = { key, request ->
            if (key in listOf("active", "transcribe") && request.header("Authorization") == "Bearer synthetic") {
                code(401)
                if (key == "transcribe") ordinaryRejected.complete(Unit)
            }
        }
        lateinit var snapshot: () -> LiveStartupContext
        val read = async {
            client.readLiveStartupProfileForCall(defaultOnly = true, onRemembered = {}) { snapshot = it }
        }
        try {
            withTimeout(5_000) { refreshStarted.await() }
            assertEquals(0L, refreshCalls.single().timeout().timeoutNanos())
            val ordinary = async { client.transcribe(byteArrayOf(1), "audio/wav") }
            withTimeout(5_000) { ordinaryRejected.await() }

            val history = startupHistory()
            val records = mutableListOf<String>()
            val context = LiveStartupContext(awaitProfile = { withTimeoutOrNull(250) { read.await() } ?: snapshot() },
                diagnostic = { records += it })
            assertEquals("id", withTimeout(5_000) {
                client.createLiveSession("offer", history, phoneOrigin = true, startupContext = context)
            }.id)
            val post = requests.single { it.url == endpoint.route("api/audio/voice-live/session") }
            assertEquals("Bearer synthetic", post.header("Authorization"))
            assertEquals(history.toString(), JSONObject(requestBody(post)).getJSONArray("history").toString())
            assertTrue(records.single().contains("profile=NONE reason=timeout"))

            read.cancel()
            assertNull(withTimeoutOrNull(50) { ordinary.await() })
            assertFalse(refreshCalls.single().isCanceled())
            assertEquals("refresh", store.load()?.refreshToken)

            releaseRefresh.countDown()
            withTimeout(5_000) {
                assertEquals("synthetic transcript", ordinary.await())
                read.join()
            }
            assertTrue(read.isCancelled)
            assertEquals(1, refreshCalls.size)
            assertEquals(1, requests.count { it.url == endpoint.route("api/profiles/active") })
            assertEquals("rotated", store.load()?.refreshToken)
            assertEquals(listOf("Bearer synthetic", "Bearer fresh"), requests
                .filter { it.url == endpoint.route("api/audio/transcribe") }.map { it.header("Authorization") })
        } finally {
            releaseRefresh.countDown()
        }
    }

    @Test fun unauthorizedReadRefreshesOnceAndStartsACompleteNewRead() = runBlocking {
        val client = plainHttp()
        change("refresh", "expires_at", 2L)
        responseOverrides = { key, request ->
            if (key == "soul" && request.header("Authorization") == "Bearer synthetic") code(401)
        }
        assertNotNull(client.liveStartupProfile())
        val refresh = requests.indexOfFirst { it.url == httpEndpoint.route("auth/native/refresh") }
        val soul = httpEndpoint.route("api/profiles/j78/soul")
        assertTrue(requests.take(refresh).any { it.url == soul && it.header("Authorization") == "Bearer synthetic" })
        assertTrue(requests.drop(refresh + 1).any { it.url == soul })
        assertTrue(requests.drop(refresh + 1).all { it.header("Authorization") == "Bearer fresh" })
        assertEquals(1, requests.count { it.url == httpEndpoint.route("auth/native/refresh") })
        assertEquals(login.copy(accessToken = "fresh", refreshToken = "rotated", expiresAt = 2, liveProfileLogin = null), tokens.load())
    }

    @Test fun postDeadlineCanKeepCompletedDocumentsWhileOtherReadsAreStalled() = runBlocking {
        val client = plainHttp()
        val rosterStarted = CompletableDeferred<Unit>()
        val releaseRoster = CountDownLatch(1)
        onRead = { key ->
            if (key == "profiles") {
                rosterStarted.complete(Unit)
                check(releaseRoster.await(10, TimeUnit.SECONDS))
            }
        }
        var completed: () -> LiveStartupContext = { LiveStartupContext() }
        val read = async { client.readLiveStartupProfile { completed = it } }
        try {
            withTimeout(5_000) { rosterStarted.await() }
            withTimeout(5_000) { while (completed().profile == null) delay(10) }
            assertNull(withTimeoutOrNull(50) { read.await() })
            assertFalse(read.isCancelled)
            val records = mutableListOf<String>()
            val context = completed().copy(diagnostic = { records += it })
            val history = JSONArray().put(LiveStartupBudget.message("developer", "rules"))
            client.createLiveSession("offer", history, phoneOrigin = true, startupContext = context)
            val sent = JSONObject(requestBody(requests.last())).getJSONArray("history")
            val docs = JSONObject(LiveStartupBudget.text(sent.getJSONObject(1))).getJSONObject("profile_documents")
            verifyDocuments(docs, listOf("soul"))
            assertTrue(records.single().contains("profile=INJECTED reason=timeout soul=15/0 user=0/0 memory=0/0"))
            releaseRoster.countDown()
            assertEquals(StartupContextReason.OK, withTimeout(5_000) { read.await() }.profileReason)
        } finally {
            releaseRoster.countDown()
        }
    }

    @Test fun rememberedHomeStartsFileReadsBeforeRosterAndIsReplacedOnMove() = runBlocking {
        val client = plainHttp()
        assertNotNull(client.liveStartupProfile())
        val oldHome = home
        val rosterStarted = CompletableDeferred<Unit>()
        val releaseRoster = CountDownLatch(1)
        onRead = {
            if (it == "profiles") {
                rosterStarted.complete(Unit)
                check(releaseRoster.await(10, TimeUnit.SECONDS))
            }
        }
        requests.clear()
        val read = async { client.readLiveStartupProfile() }
        try {
            withTimeout(5_000) {
                rosterStarted.await()
                while (requests.count { it.url.encodedPath.endsWith("/stat") } < 4) delay(10)
            }
            assertTrue(requests.filter { "/fs/" in it.url.encodedPath }
                .all { it.url.queryParameter("path")?.startsWith("$oldHome/memories/") == true })
            home = "/tmp/moved/profiles/j78"
            change("profiles", "profiles", JSONArray().put(JSONObject().put("name", "j78")
                .put("path", home).put("is_default", false)))
            for (file in listOf("user", "memory")) for (route in listOf("stat", "read"))
                change("$file-$route", "path", "$home/memories/${file.uppercase()}.md")
            change("memory-read", "text", "Moved memory")
            change("memory-read", "byteSize", "Moved memory".length)
            change("memory-stat", "size", "Moved memory".length)
            releaseRoster.countDown()
            val fresh = checkNotNull(withTimeout(5_000) { read.await() }.profile)
            assertEquals("Moved memory", profileDocuments(fresh)!!.getJSONObject("MEMORY.md").getString("text"))
        } finally {
            releaseRoster.countDown()
        }
        requests.clear()
        withStalledProfile(client) {
            withTimeout(5_000) { while (requests.none { it.url.encodedPath.endsWith("/stat") }) delay(10) }
            assertTrue(requests.filter { "/fs/" in it.url.encodedPath }
                .all { it.url.queryParameter("path")?.startsWith("$home/memories/") == true })
        }
    }

    @Test fun postUsesFreshThenRememberedAndCompletedReadReplacesAnAbsentDocument() = runBlocking {
        val client = plainHttp()
        client.warmLiveStartupProfile()
        change("soul", "content", "Updated soul")
        status["user-stat"] = 404
        val userStarted = CompletableDeferred<Unit>()
        val releaseUser = CountDownLatch(1)
        onRead = {
            if (it == "user-stat") {
                userStarted.complete(Unit)
                check(releaseUser.await(10, TimeUnit.SECONDS))
            }
        }
        lateinit var snapshot: () -> LiveStartupContext
        val read = async { client.readLiveStartupProfile { snapshot = it } }
        try {
            withTimeout(5_000) {
                userStarted.await()
                while (profileDocuments(snapshot().profile)?.optJSONObject("SOUL.md")?.optString("text") != "Updated soul") delay(10)
            }
            assertNull(withTimeoutOrNull(50) { read.await() })
            val records = mutableListOf<String>()
            client.createLiveSession("offer", startupHistory(), phoneOrigin = true,
                startupContext = snapshot().copy(diagnostic = { records += it }))
            val postedBody = requestBody(requests.last { it.method == "POST" })
            val history = JSONObject(postedBody).getJSONArray("history")
            val docs = JSONObject(LiveStartupBudget.text(history.getJSONObject(1))).getJSONObject("profile_documents")
            assertEquals("Updated soul", docs.getJSONObject("SOUL.md").getString("text"))
            assertEquals("J78 public user", docs.getJSONObject("USER.md").getString("text"))
            assertEquals("J78 public memory", docs.getJSONObject("MEMORY.md").getString("text"))
            assertTrue(records.single().contains("profile=INJECTED reason=cached"))
            releaseUser.countDown()
            val complete = withTimeout(5_000) { read.await() }
            assertEquals(StartupContextReason.OK, complete.profileReason)
            assertFalse(profileDocuments(complete.profile)!!.has("USER.md"))
            assertEquals(postedBody, requestBody(requests.single { it.method == "POST" }))
        } finally {
            releaseUser.countDown()
        }
        withStalledProfile(client) { pending ->
            assertEquals(StartupContextReason.CACHED, pending().profileReason)
            val docs = checkNotNull(profileDocuments(pending().profile))
            assertEquals(setOf("SOUL.md", "MEMORY.md"), docs.keys().asSequence().toSet())
            assertEquals("Updated soul", docs.getJSONObject("SOUL.md").getString("text"))
        }
    }

    @Test fun confirmedMissingAndEmptyDocumentsAreNeverFilledAtTheDeadline() = runBlocking {
        val client = plainHttp()
        val originalSoul = bytes.getValue("soul")
        val originalStat = bytes.getValue("user-stat")
        for (missing in listOf(true, false)) {
            bytes["soul"] = originalSoul
            bytes["user-stat"] = originalStat
            status.remove("user-stat")
            client.warmLiveStartupProfile()
            if (missing) {
                bytes["soul"] = """{"exists":false}""".toByteArray()
                status["user-stat"] = 404
            } else {
                change("soul", "content", "")
                change("user-stat", "size", 0)
            }
            withStalledProfile(client, stalled = { it == "memory-stat" }) { snapshot ->
                withTimeout(5_000) {
                    while (snapshot().profile?.cachedDocuments != setOf("MEMORY.md")) delay(10)
                }
                val context = snapshot()
                assertEquals(StartupContextReason.CACHED, context.profileReason)
                verifyDocuments(checkNotNull(profileDocuments(context.profile)), listOf("memory"))
            }
        }
    }

    @Test fun rememberedDocumentsExpireAndAreDroppedOnAChangedLogin() = runBlocking {
        val client = plainHttp()
        val original = checkNotNull(tokens.load())
        var now = 0L
        client.profileCacheClock = { now }
        client.warmLiveStartupProfile()
        now = TimeUnit.HOURS.toMillis(24) - 1
        assertTrue(client.hasRememberedLiveStartupProfile(defaultOnly = false))
        assertFalse(client.hasRememberedLiveStartupProfile(defaultOnly = true))
        withStalledProfile(client) { assertEquals(StartupContextReason.CACHED, it().profileReason) }
        now++
        withStalledProfile(client) { assertNull(it().profile); assertEquals(StartupContextReason.TIMEOUT, it().profileReason) }
        assertFalse(client.hasRememberedLiveStartupProfile(defaultOnly = false))

        client.warmLiveStartupProfile()
        tokens.save(original.copy(userId = "other", accessToken = "other-access"))
        assertFalse(client.hasRememberedLiveStartupProfile(defaultOnly = false))
        withStalledProfile(client) { assertNull(it().profile) }
        tokens.save(original)
        withStalledProfile(client) { assertNull(it().profile) }

        client.warmLiveStartupProfile()
        tokens.save(original.copy(liveProfileLogin = "$httpEndpoint\nj78"))
        assertFalse(client.hasRememberedLiveStartupProfile(defaultOnly = false))
        withStalledProfile(client) { assertNull(it().profile) }
        tokens.save(original)

        client.warmLiveStartupProfile()
        client.signOutLocally()
        tokens.save(original)
        withStalledProfile(client) { assertNull(it().profile) }
    }

    @Test fun warmupSkipsRefreshAndIsDisabledWithTheFlagOff() = runBlocking {
        val client = plainHttp()
        val original = tokens.load()
        status["soul"] = 401
        client.warmLiveStartupProfile()
        assertTrue(requests.any { it.url.encodedPath.endsWith("/soul") })
        assertTrue(requests.all { it.method == "GET" })
        assertEquals(original, tokens.load())
        clearSettledRequests()
        dashboard("j78", tokens, httpEndpoint, enabled = false).warmLiveStartupProfile()
        assertTrue(requests.isEmpty())
    }

    private suspend fun withStalledProfile(client: HermesDashboardClient, stalled: (String) -> Boolean = { true },
                                           inspect: suspend (() -> LiveStartupContext) -> Unit) = coroutineScope {
        val recorded = CompletableDeferred<() -> LiveStartupContext>()
        val started = CompletableDeferred<Unit>()
        val release = CountDownLatch(1)
        onRead = {
            started.complete(Unit)
            if (stalled(it)) check(release.await(10, TimeUnit.SECONDS))
        }
        val read = async { client.readLiveStartupProfile { recorded.complete(it) } }
        try {
            withTimeout(5_000) { started.await() }
            inspect(withTimeout(5_000) { recorded.await() })
        } finally {
            read.cancel()
            release.countDown()
            read.join()
            onRead = {}
        }
    }

    private fun startupHistory() = JSONArray().put(LiveStartupBudget.message("developer", "rules"))

    private fun profileDocuments(profile: LiveStartupProfile?): JSONObject? = profile?.let {
        val history = it.appendTo(startupHistory())
        JSONObject(LiveStartupBudget.text(history.getJSONObject(1))).getJSONObject("profile_documents")
    }

    @Test fun profileAttemptDeadlinePostsCompletedDocumentsWithTimeoutReason() = runBlocking {
        val client = plainHttp()
        val releaseRoster = CountDownLatch(1)
        onRead = { key ->
            if (key == "profiles") check(releaseRoster.await(25, TimeUnit.SECONDS))
        }
        try {
            val result = withTimeout(HermesDashboardClient.PROFILE_READ_MS + 5_000) { client.readLiveStartupProfile() }
            assertEquals(StartupContextReason.TIMEOUT, result.profileReason)
            val records = mutableListOf<String>()
            val history = JSONArray().put(LiveStartupBudget.message("developer", "rules"))
            client.createLiveSession("offer", history, phoneOrigin = true, startupContext = result.copy(diagnostic = { records += it }))
            val sent = JSONObject(requestBody(requests.last())).getJSONArray("history")
            val docs = JSONObject(LiveStartupBudget.text(sent.getJSONObject(1))).getJSONObject("profile_documents")
            verifyDocuments(docs, listOf("soul"))
            assertTrue(records.single().contains("profile=INJECTED reason=timeout soul=15/0 user=0/0 memory=0/0"))
        } finally {
            releaseRoster.countDown()
        }
    }

    @Test fun rejectedOptionalRefreshPreservesTheJ88PostAndLogin() = runBlocking {
        val client = plainHttp()
        val original = tokens.load()
        status["soul"] = 401
        status["refresh"] = 401
        val result = client.readLiveStartupProfile()
        assertNull(result.profile)
        assertEquals(StartupContextReason.REFRESH_FAILED, result.profileReason)
        assertEquals(original, tokens.load())
        assertEquals(httpEndpoint.route("auth/native/refresh"), requests.last().url)
        val history = JSONArray().put(LiveStartupBudget.message("developer", "rules"))
        requests.clear()
        client.createLiveSession("offer", history, null, { true }, phoneOrigin = true)
        val j88 = requestBody(requests.single())
        requests.clear()
        client.createLiveSession("offer", history, null, { true }, phoneOrigin = true, startupContext = result)
        assertEquals(j88, requestBody(requests.single()))
        assertEquals("Bearer synthetic", requests.single().header("Authorization"))
    }

    @Test fun optionalRefreshWithNullAccessTokenDoesNotReplaceTheLogin() = runBlocking {
        val client = plainHttp()
        status["soul"] = 401
        change("refresh", "access_token", JSONObject.NULL)
        val result = client.readLiveStartupProfile()
        assertNull(result.profile)
        assertEquals(StartupContextReason.REFRESH_FAILED, result.profileReason)
        assertEquals("synthetic", tokens.load()?.accessToken)
    }

    @Test fun profileReaderErrorKeepsSelectedChatOnTheWatchPostAndRetry() = runBlocking {
        val client = plainHttp()
        responseOverrides = { key, request ->
            if (key == "live" && request.header("Authorization") == "Bearer synthetic") code(401)
        }
        val records = mutableListOf<String>()
        val context = LiveStartupContext(awaitProfile = { throw ExceptionInInitializerError("private profile failure") })
            .withSelectedChat(earlierChat(), "selected", null) { true }
        val history = JSONArray().put(LiveStartupBudget.message("developer", "rules"))
        assertEquals("id", client.createLiveSession("offer", history, phoneOrigin = false,
            startupContext = context.copy(diagnostic = { records += it })).id)
        val posts = requests.filter { it.url.encodedPath.endsWith("/session") }
        assertEquals(2, posts.size)
        for (request in posts) {
            val sent = JSONObject(requestBody(request)).getJSONArray("history")
            val data = JSONObject(LiveStartupBudget.text(sent.getJSONObject(1)))
            assertFalse(data.has("profile_documents"))
            assertEquals("earlier words", data.getJSONArray("prior_selected_chat").getJSONObject(0).getString("text"))
        }
        assertTrue(records.single().contains("profile=NONE reason=error"))
        assertTrue(records.single().contains("chat_rows=1 chat=INJECTED chat_reason=ok"))
        assertTrue(records.single().endsWith(" profile_error=ExceptionInInitializerError"))
        assertFalse(records.single().contains("private"))
    }

    @Test fun chatLeaseErrorStillPostsDocuments() = runBlocking {
        val client = plainHttp()
        val context = client.readLiveStartupProfile().withSelectedChat(earlierChat(), "selected", null) {
            throw LinkageError("private chat failure")
        }
        val history = JSONArray().put(LiveStartupBudget.message("developer", "rules"))
        val records = mutableListOf<String>()
        assertEquals("id", client.createLiveSession("offer", history, phoneOrigin = true,
            startupContext = context.copy(diagnostic = { records += it })).id)
        val sent = JSONObject(requestBody(requests.last())).getJSONArray("history")
        val data = JSONObject(LiveStartupBudget.text(sent.getJSONObject(1)))
        verifyDocuments(data.getJSONObject("profile_documents"), listOf("soul", "user", "memory"))
        assertFalse(data.has("prior_selected_chat"))
        assertTrue(records.single().contains("profile=INJECTED reason=ok"))
        assertTrue(records.single().contains("chat_rows=0 chat=NONE chat_reason=error"))
        assertTrue(records.single().endsWith(" chat_error=LinkageError"))
        assertFalse(records.single().contains("private"))
    }

    @Test fun diagnosticErrorPostsTheJ88History() = runBlocking {
        val client = plainHttp()
        checkStartupFallback(client, client.readLiveStartupProfile(), "profile=NONE reason=error") {
            if (it.contains("profile=INJECTED")) throw AssertionError("private diagnostic failure")
            assertTrue(it.endsWith(" profile_error=AssertionError chat_error=AssertionError"))
        }
    }

    @Test fun startupCancellationStopsBeforeThePost() = runBlocking {
        val client = plainHttp()
        val documents = client.readLiveStartupProfile()
        requests.clear()
        val cancelled = CancellationException("startup cancelled")
        val cases = listOf(
            LiveStartupContext(awaitProfile = { throw cancelled }),
            documents.withSelectedChat(earlierChat(), "selected", null) { throw cancelled },
            documents.copy(diagnostic = { throw cancelled }),
        )
        val history = JSONArray().put(LiveStartupBudget.message("developer", "rules"))
        for (context in cases) {
            try {
                client.createLiveSession("offer", history, phoneOrigin = true, startupContext = context)
                fail("Expected cancellation")
            } catch (error: CancellationException) {
                assertEquals(cancelled.message, error.message)
            }
            assertTrue(requests.isEmpty())
        }
    }

    private fun earlierChat() = HistoryPage("selected", listOf(HistoryMessage(1, "user", "earlier words", 0.0)), 1)

    private suspend fun checkStartupFallback(client: HermesDashboardClient, context: LiveStartupContext, reason: String, scheme: String = "http",
                                             report: (String) -> Unit = {}) {
        val history = JSONArray().put(LiveStartupBudget.message("developer", "rules"))
            .put(LiveStartupBudget.message("assistant", "prior Live reply"))
            .put(LiveStartupBudget.message("user", "wake seed"))
        val reserved = JSONArray().put(LiveStartupBudget.message("developer", "shortened rules"))
        requests.clear()
        client.createLiveSession("offer", history, phoneOrigin = true)
        val j88 = requestBody(requests.single())
        requests.clear()
        val lines = mutableListOf<String>()
        val result = client.createLiveSession("offer", history, phoneOrigin = true, startupContext = context.copy(
            wake = true, reservedHistory = reserved, diagnostic = { report(it); lines += it }))
        assertEquals("id", result.id)
        assertEquals(j88, requestBody(requests.single()))
        val line = lines.single()
        assertTrue(line.startsWith("startup_context origin=PHONE wake=true scheme=$scheme "))
        assertTrue(line.contains(reason))
        assertTrue(line.contains("soul=0/0 user=0/0 memory=0/0 chat_rows=0 chat=NONE"))
        assertTrue(line.contains("history=3 dev=1 user_msgs=1 assistant=1"))
        assertFalse(line.contains("private"))
    }

    @Test fun duplicateStockAndEscapedRosterKeysAreRefused() = runBlocking {
        bytes["soul"] = """{"exists":false,"exists":true,"content":"do not include"}""".toByteArray()
        bytes["profiles"] = """{"profiles":[{"name":"other","\u006eame":"j78","path":"$home","is_default":false}]}""".toByteArray()
        assertNull(client.liveStartupProfile())
        assertEquals(setOf("/base/api/profiles/j78/soul", "/base/api/profiles"), requests.map { it.url.encodedPath }.toSet())
    }

    @Test fun redirectAndCacheEvidenceIsRefusedOverHttp() = runBlocking {
        bytes["active"] = """{"current":"default"}""".toByteArray()
        val client = plainHttp("")
        fun linked(request: Request) = Response.Builder().request(request).protocol(Protocol.HTTP_1_1)
            .code(200).message("fixture").build()
        val invalid: List<Response.Builder.(Request) -> Unit> = listOf(
            { header("Location", "/redirect") }, { header("Age", "0") }, { header("Cache-Control", "public") },
            { request(it.newBuilder().url(httpEndpoint.route("other")).build()) },
            { priorResponse(linked(it)) }, { cacheResponse(linked(it)) },
        )
        for (alterResponse in invalid) {
            requests.clear()
            responseOverrides = { _, request -> alterResponse(request) }
            assertNull(client.liveStartupProfile())
            assertInvalidScopeRequests()
        }
    }

    @Test fun nonNullMismatchedBindingStopsReadsOverHttp() = runBlocking {
        for (binding in listOf(login.liveProfileLogin, "$httpEndpoint\nother")) {
            val client = plainHttp(session = login.copy(liveProfileLogin = binding))
            assertEquals(StartupContextReason.LOGIN_CHANGED, client.readLiveStartupProfile().profileReason)
        }
        assertTrue(requests.isEmpty())
    }

    @Test fun replacedLoginDropsDocumentsAndUsesTheNormalPost() = runBlocking {
        val client = plainHttp()
        val result = client.readLiveStartupProfile()
        assertNotNull(result.profile)
        tokens.save(login.copy(accessToken = "replacement", liveProfileLogin = null))
        val history = JSONArray().put(LiveStartupBudget.message("developer", "rules"))
        val records = mutableListOf<String>()
        client.createLiveSession("offer", history, null, { true }, phoneOrigin = true,
            startupContext = result.copy(diagnostic = { records += it }))
        assertEquals(history.toString(), JSONObject(requestBody(requests.last())).getJSONArray("history").toString())
        assertEquals("Bearer replacement", requests.last().header("Authorization"))
        assertTrue(records.single().contains("profile=NONE reason=login_changed"))
    }

    @Test fun watchPostUsesItsNormalRefreshAndDropsDocumentsOnTheRetry() = runBlocking {
        val client = plainHttp()
        val result = client.readLiveStartupProfile()
        assertNotNull(result.profile)
        responseOverrides = { key, request ->
            if (key == "live" && request.header("Authorization") == "Bearer synthetic") code(401)
        }
        val history = JSONArray().put(LiveStartupBudget.message("developer", "rules"))
        val records = mutableListOf<String>()
        assertEquals("id", client.createLiveSession("offer", history, null, { true }, phoneOrigin = false,
            startupContext = result.copy(diagnostic = { records += it })).id)
        val (first, second) = requests.filter { it.url.encodedPath.endsWith("/session") }
        assertFalse(checkNotNull(first.body).isOneShot())
        assertTrue(requestBody(first).contains("profile_documents"))
        assertEquals(history.toString(), JSONObject(requestBody(second)).getJSONArray("history").toString())
        assertFalse(checkNotNull(second.body).isOneShot())
        assertEquals("Bearer fresh", second.header("Authorization"))
        assertEquals(2, records.size)
        assertTrue(records.first().contains("origin=WATCH wake=false scheme=http profile=INJECTED reason=ok"))
        assertTrue(records.last().contains("origin=WATCH wake=false scheme=http profile=NONE reason=login_changed"))
        assertTrue(records.last().contains("soul=0/0 user=0/0 memory=0/0 chat_rows=0"))
        assertTrue(records.last().contains("history=1 dev=1 user_msgs=0 assistant=0"))
    }

    private fun requestBody(request: Request) = Buffer().apply { checkNotNull(request.body).writeTo(this) }.readUtf8()
}
