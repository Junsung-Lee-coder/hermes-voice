package com.rumi.hermesvoice.core

import com.rumi.hermesvoice.core.auth.HermesBearerSession
import com.rumi.hermesvoice.core.auth.HermesDashboardEndpoint
import com.rumi.hermesvoice.core.auth.InMemoryHermesTokenStore
import com.rumi.hermesvoice.core.live.LiveStartupBudget
import com.rumi.hermesvoice.core.live.LiveStartupProfile
import com.rumi.hermesvoice.core.net.HermesDashboardClient
import java.io.File
import java.net.Proxy
import java.util.concurrent.TimeUnit
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import kotlinx.coroutines.runBlocking
import okhttp3.CipherSuite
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
    private val bytes = ConcurrentHashMap<String, ByteArray>()
    private val status = mutableMapOf<String, Int>()
    private var home = "/tmp/public + sample/profiles/j78"
    private var tls = true
    private var onRead: (String) -> Unit = {}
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
    }

    private fun change(key: String, field: String, value: Any?) {
        bytes[key] = JSONObject(bytes.getValue(key).decodeToString()).put(field, value).toString().toByteArray()
    }

    // The outer interceptor never proceeds. Only the isolated HTTP test supplies a loopback forwarder.
    private fun dashboard(selector: String, store: InMemoryHermesTokenStore,
                          forward: ((Request) -> Response)? = null): HermesDashboardClient {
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
                "/base/api/plugins/hermes-live-profile/startup" -> "plugin"
                else -> "unexpected"
            }
            onRead(key)
            val response = Response.Builder().request(request).protocol(Protocol.HTTP_1_1)
                .handshake(if (tls) handshake else null).message("fixture")
                .code(status[key] ?: if (key in bytes.keys) 200 else 500)
            val data = if (key == "plugin") {
                response.header("Cache-Control", "private, no-store")
                JSONObject().put("version", 3).put("endpoint", endpoint.toString())
                    .put("profile", request.header(LiveStartupProfile.PROFILE_HEADER))
                    .put("selector", request.header(LiveStartupProfile.SELECTOR_HEADER))
                    .put("nonce", request.header(LiveStartupProfile.NONCE_HEADER))
                    .put("documents", JSONObject().put("USER.md", JSONObject()
                        .put("text", "public extension").put("truncated", false))).toString().toByteArray()
            } else bytes[key] ?: byteArrayOf()
            response.body(data.toResponseBody("application/json".toMediaType())).build()
        }.build()
        return HermesDashboardClient(endpoint, http, store, selector, liveProfileEnabled = true)
    }

    private val client = dashboard("j78", tokens)
    private fun storeFor(selector: String) = InMemoryHermesTokenStore(login.copy(liveProfileLogin = "$endpoint\n$selector"))

    private suspend fun post(dashboard: HermesDashboardClient = client, selector: String = "j78"): JSONObject {
        val profile = checkNotNull(dashboard.liveStartupProfile(defaultOnly = selector.isEmpty()))
        val history = JSONArray().put(LiveStartupBudget.message("developer", "rules"))
            .put(LiveStartupBudget.message("assistant", "previous"))
        val created = dashboard.createLiveSession("offer", history, profile) { true }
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

    @Test fun emptySelectorRequiresExactDashboardCurrentBeforeAnyOtherRead() = runBlocking {
        val empty = dashboard("", storeFor(""))
        status["plugin"] = 200
        for (body in listOf("""{"active":"default","current":"j78"}""", """{"active":"default"}""",
            """{"current":null}""", """{"current":true}""", """{"current":"Default"}""",
            """{"current":" default "}""", """{"current":"other","current":"default"}""",
            """{"current":"default"} trailing""")) {
            bytes["active"] = body.toByteArray()
            assertNull(empty.liveStartupProfile())
            assertEquals(endpoint.route("api/profiles/active"), requests.single().url)
            requests.clear()
        }
        bytes["active"] = """{"current":"default"}""".toByteArray()
        for (code in listOf(401, 404, 405, 500)) {
            status["active"] = code
            assertNull(empty.liveStartupProfile(defaultOnly = true))
            assertEquals(endpoint.route("api/profiles/active"), requests.single().url)
            requests.clear()
        }
    }

    @Test fun defaultProofRequiresDirectTlsAndUnchangedLogin() = runBlocking {
        val store = storeFor("")
        val empty = dashboard("", store)
        bytes["active"] = """{"current":"default"}""".toByteArray()
        tls = false
        assertNull(empty.liveStartupProfile())
        assertEquals(1, requests.size)
        tls = true
        onRead = { if (it == "active") store.clear() }
        assertNull(empty.liveStartupProfile())
        assertEquals(2, requests.size)
    }

    @Test fun dashboardDefaultOverridesStickyActiveAndPostStaysUnscoped() = runBlocking {
        bytes["active"] = """{"active":"other","current":"default"}""".toByteArray()
        change("profiles", "profiles", JSONArray().put(JSONObject().put("name", "default")
            .put("is_default", true).put("path", home)))
        verifyDocuments(post(dashboard("", storeFor("")), ""), listOf("soul", "user", "memory"))
        assertEquals(endpoint.route("api/profiles/active"), requests.first().url)
        assertEquals(endpoint.route("api/profiles/default/soul"), requests[1].url)
        assertNull(requests.last().url.query)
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
            assertEquals("/base/api/profiles/$name/soul", requests.first().url.encodedPath)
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
        // Delay one real OkHttp interceptor after SOUL, without network or timing assertions.
        onRead = { if (it == "profiles") Thread.sleep(1_000) }
        allDocuments()
    }

    @Test fun stockWithoutPlugin() = runBlocking { allDocuments() }

    @Test fun isolatedStockDashboardBytes() = runBlocking {
        val dir = System.getenv("J78_STOCK_FIXTURES")
        assumeTrue("Supply isolated dashboard bodies per verification/J78.md", !dir.isNullOrBlank())
        for (key in fixtures) bytes[key] = File(checkNotNull(dir), "$key.json").readBytes()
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
        assertEquals(2, requests.size)
    }
}
