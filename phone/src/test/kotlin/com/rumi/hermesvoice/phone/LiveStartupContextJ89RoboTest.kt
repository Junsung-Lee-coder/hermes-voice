package com.rumi.hermesvoice.phone

import android.Manifest
import com.google.android.gms.tasks.Tasks
import com.rumi.hermesvoice.core.VoiceOrigin
import com.rumi.hermesvoice.core.live.LiveStartupBudget
import com.rumi.hermesvoice.core.live.LiveStartupContext
import com.rumi.hermesvoice.core.live.LiveTextMessage
import com.rumi.hermesvoice.core.live.StartupContextReason
import com.rumi.hermesvoice.core.live.WatchLiveWire
import com.rumi.hermesvoice.core.net.HermesDashboardClient
import com.rumi.hermesvoice.core.net.HistoryMessage
import com.rumi.hermesvoice.core.net.HistoryPage
import com.rumi.hermesvoice.core.sessions.RecentBodies
import com.rumi.hermesvoice.core.settings.WatchSettings
import com.rumi.hermesvoice.phone.live.LiveRoute
import com.rumi.hermesvoice.phone.live.LiveStartupInput
import com.rumi.hermesvoice.phone.live.LiveTransport
import com.rumi.hermesvoice.phone.live.PHONE_LIVE_DIAGNOSTICS_TAG
import com.rumi.hermesvoice.phone.live.WatchDirectLiveTransport
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.Job
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.RecordedRequest
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowLog
import org.robolectric.util.ReflectionHelpers

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class LiveStartupContextJ89RoboTest : PhoneRoboBase() {
    private val posts = CopyOnWriteArrayList<JSONArray>()
    private val records = CopyOnWriteArrayList<String>()
    private val profilePaths = CopyOnWriteArrayList<String>()
    private val reads = AtomicInteger()
    private val warmReads = AtomicInteger()
    private val refreshes = AtomicInteger()
    private val mediaStarts = AtomicInteger()
    private val stalledReads = AtomicInteger()
    private val releaseProfile = CountDownLatch(1)
    private val docs = linkedMapOf("SOUL.md" to "Public soul", "USER.md" to "Public user", "MEMORY.md" to "Public memory")
    private val chat = listOf("Earlier public question", "Earlier public answer")
    @Volatile private var dashboardProfile = "default"
    @Volatile private var profileUnavailable = false
    @Volatile private var stalledProfileRoute: String? = null
    @Volatile private var warmProfileStatus: Int? = 503
    @Volatile private var updatedSoul: String? = null

    // Let real IO progress without running down the controller's virtual wake deadline in the polling loop.
    override fun pump() = idle(0)

    @Before fun setUp() {
        baseSetUp()
        ShadowLog.clear()
        shadowOf(app).grantPermissions(Manifest.permission.RECORD_AUDIO)
        app.settings.saveWatchSettings(WatchSettings(phoneLiveEnabled = true, watchLiveEnabled = true, liveIdleSeconds = 60))
        app.live.admission = { app.live.admitted(it) }
        app.live.routeFactory = { route() }
        app.live.watchRouteFactory = { route() }
        app.live.diagnosticObserver = { if (it.startsWith("startup_context ")) records += it }
        app.live.transportFactory = { PostingMedia(it.dashboard, phone = true) { mediaStarts.incrementAndGet() } }
        app.live.watchTransportFactory = { wiring, _ -> PostingMedia(wiring.dashboard, phone = false) { mediaStarts.incrementAndGet() } }
        val original = fake.server.dispatcher
        fake.server.dispatcher = object : Dispatcher() {
            override fun dispatch(r: RecordedRequest): MockResponse {
                val url = checkNotNull(r.requestUrl)
                val path = url.encodedPath
                if (path.startsWith("/api/profiles") || path.startsWith("/api/fs/")) profilePaths += path
                if (path == stalledProfileRoute) {
                    stalledReads.incrementAndGet()
                    if (!releaseProfile.await(15, TimeUnit.SECONDS)) return json(JSONObject(), 503)
                }
                val body = when (url.encodedPath) {
                    "/api/profiles/active" -> {
                        val warmStatus = warmProfileStatus
                        if (warmStatus != null) {
                            warmReads.incrementAndGet()
                            if (warmStatus != 200) return json(JSONObject(), warmStatus)
                        } else reads.incrementAndGet()
                        if (profileUnavailable) return json(JSONObject(), 503)
                        JSONObject().put("current", dashboardProfile)
                    }
                    "/api/profiles/default/soul" -> JSONObject().put("exists", true)
                        .put("content", updatedSoul ?: docs.getValue("SOUL.md"))
                    "/api/profiles" -> JSONObject().put("profiles", JSONArray().put(JSONObject()
                        .put("name", "default").put("path", "/public/profile").put("is_default", true)))
                    "/api/fs/stat", "/api/fs/read-text" -> {
                        val path = checkNotNull(url.queryParameter("path"))
                        val content = docs.getValue(path.substringAfterLast('/'))
                        val size = LiveStartupBudget.bytes(content)
                        if (url.encodedPath.endsWith("/stat")) JSONObject().put("path", path)
                            .put("size", size).put("stamp", "a".repeat(32)).put("mtimeMs", 1)
                        else JSONObject().put("path", path).put("text", content).put("byteSize", size)
                            .put("binary", false).put("truncated", false)
                    }
                    "/api/audio/voice-live/session" -> {
                        posts += JSONObject(r.body.readUtf8()).getJSONArray("history")
                        JSONObject("""{"ok":true,"session":{"id":"fixture"},"transport":{"type":"webrtc","sdp":"answer"}}""")
                    }
                    "/auth/native/refresh" -> {
                        refreshes.incrementAndGet()
                        return original.dispatch(r)
                    }
                    else -> return original.dispatch(r)
                }
                return json(body)
            }
        }
        selectConversation("alpha")
        awaitWarmup()
        warmProfileStatus = null
        if (BuildConfig.LIVE_PROFILE_DEV) profilePaths.clear()
    }

    private fun selectConversation(alias: String) {
        val target = conversation(alias)
        app.selectedConversationId = target
        runBlocking {
            app.recentBodies.remember(HistoryPage(target, listOf(
                HistoryMessage(1, "user", chat[0], 1.0), HistoryMessage(2, "assistant", chat[1], 2.0),
            ), 2, listOf(1L, 2L)), false)
        }
    }

    @After fun tearDown() {
        releaseProfile.countDown()
        app.live.diagnosticObserver = null
        app.live.end()
        app.cancelStartupProfileRefresh()
        settle()
        baseTearDown()
    }

    @Test fun manualPhoneStartIncludesDocumentsAndChat() {
        requireProfileFlag()
        assertTrue(app.live.start())
        checkContext(VoiceOrigin.PHONE, wake = false)
        assertTrue(LiveStartupInput.greets(posts.single()))
    }

    @Test fun manualWatchRelayStartIncludesDocumentsAndChat() {
        requireProfileFlag()
        assertTrue(app.live.start(VoiceOrigin.WATCH, "context-watch"))
        checkContext(VoiceOrigin.WATCH, wake = false)
    }

    @Test fun manualPhoneStartsMediaWhileProfileReadIsStalled() {
        requireProfileFlag()
        stalledProfileRoute = "/api/profiles/default/soul"
        assertTrue(app.live.start())
        assertProfileWait(1_000)
        val completedDocs = mapOf("USER.md" to docs.getValue("USER.md"), "MEMORY.md" to docs.getValue("MEMORY.md"))
        checkContext(VoiceOrigin.PHONE, wake = false, includedDocs = completedDocs, reason = "timeout")
    }

    @Test fun manualWatchRelayKeepsCompletedDocumentsAtThePostDeadline() {
        requireProfileFlag()
        stalledProfileRoute = "/api/profiles"
        assertTrue(app.live.start(VoiceOrigin.WATCH, "context-watch"))
        assertProfileWait(1_000)
        checkContext(VoiceOrigin.WATCH, wake = false, includedDocs = soulOnly(), reason = "timeout")
    }

    @Test fun wakeStartKeepsCompletedDocumentsAtThePostDeadline() {
        requireProfileFlag()
        stalledProfileRoute = "/api/profiles"
        startWake(VoiceOrigin.PHONE)
        assertProfileWait(250)
        checkContext(VoiceOrigin.PHONE, wake = true, includedDocs = soulOnly(), reason = "timeout")
    }

    @Test fun firstPhoneWakeUsesWarmedDocumentsWithOnlyTheScopeProof() {
        cachedStart(VoiceOrigin.PHONE, wake = true)
    }

    @Test fun manualWatchRelayUsesWarmedDocumentsWithOnlyTheScopeProof() {
        cachedStart(VoiceOrigin.WATCH, wake = false)
    }

    @Test fun wakeOmitsWarmedDocumentsWhileDefaultScopeProofIsPending() {
        warmDocuments()
        dashboardProfile = "other"
        stalledProfileRoute = "/api/profiles/active"

        startWake(VoiceOrigin.PHONE)
        assertProfileWait(250)
        checkContext(VoiceOrigin.PHONE, wake = true, includedDocs = emptyMap(), reason = "timeout", expectedReads = 0)
        assertEquals(listOf("/api/profiles/active"), profilePaths.toList())
        finishStalledProfileRead()
    }

    @Test fun wakePostsAtTheDeadlineWhileAProfileRefreshIsPending() {
        warmDocuments()
        warmProfileStatus = 401
        stalledProfileRoute = "/auth/native/refresh"

        startWake(VoiceOrigin.PHONE)
        assertProfileWait(250)
        checkContext(VoiceOrigin.PHONE, wake = true, includedDocs = emptyMap(), reason = "timeout", expectedReads = 0)
        finishStalledProfileRead()
        assertEquals(1, refreshes.get())
    }

    @Test fun failedScopeProofKeepsWarmedDocumentsOutOfThePost() {
        warmDocuments()
        dashboardProfile = "other"
        assertTrue(app.live.start())
        checkContext(VoiceOrigin.PHONE, wake = false, includedDocs = emptyMap(), reason = "empty")
        assertEquals(listOf("/api/profiles/active"), profilePaths.toList())
    }

    @Test fun cachedStartRefreshesDocumentsAfterTheCallEnds() {
        warmDocuments()
        updatedSoul = "Updated public soul"
        assertTrue(app.live.start())
        checkContext(VoiceOrigin.PHONE, wake = false, reason = "cached")
        assertTrue(app.live.active)
        settle()
        assertEquals(listOf("/api/profiles/active"), profilePaths.toList())

        app.live.end(kind = "failure")
        assertFalse(app.live.active)
        runBlocking { withTimeout(5_000) { checkNotNull(ReflectionHelpers.getField<Job?>(app, "profileRefresh")).join() } }
        assertEquals(1, profilePaths.count { it == "/api/profiles" })
        assertEquals(1, profilePaths.count { it == "/api/profiles/default/soul" })
        assertEquals(2, reads.get())

        posts.clear()
        records.clear()
        profilePaths.clear()
        ShadowLog.clear()
        assertTrue(app.live.start())
        checkContext(VoiceOrigin.PHONE, wake = false,
            includedDocs = docs + ("SOUL.md" to checkNotNull(updatedSoul)), reason = "cached", expectedReads = 3)
        assertEquals(listOf("/api/profiles/active"), profilePaths.toList())
    }

    @Test fun postCallRefreshStopsOn401WithoutRefreshingTheLogin() {
        cachedStart(VoiceOrigin.PHONE, wake = false)
        val login = checkNotNull(app.tokens.load())
        warmProfileStatus = 401
        app.live.end()
        val refresh = checkNotNull(ReflectionHelpers.getField<Job?>(app, "profileRefresh"))
        runBlocking { withTimeout(5_000) { refresh.join() } }
        assertEquals(2, profilePaths.count { it == "/api/profiles/active" })
        assertEquals(0, refreshes.get())
        assertEquals(login, app.tokens.load())
    }

    @Test fun rememberedAdmissionCancelsPostCallRefreshBeforeRouteSetup() {
        cachedStart(VoiceOrigin.PHONE, wake = false)
        stalledProfileRoute = "/api/profiles"
        app.live.end()
        assertTrue(await { stalledReads.get() == 1 })
        val refresh = checkNotNull(ReflectionHelpers.getField<Job?>(app, "profileRefresh"))

        var cancelledAtAdmission = false
        app.live.admission = { cancelledAtAdmission = refresh.isCancelled }
        assertTrue(app.live.start(VoiceOrigin.WATCH, "context-watch"))
        assertTrue(cancelledAtAdmission)
        assertEquals(1, mediaStarts.get())
        releaseProfile.countDown()
        runBlocking { withTimeout(5_000) { refresh.join() } }
    }

    @Test fun coldAdmissionJoinsThePostCallRefresh() {
        val refresh = startColdPostCallRefresh()
        val dashboard = app.wiring().dashboard
        assertFalse(dashboard.hasRememberedLiveStartupProfile(defaultOnly = true))
        var activeAtAdmission = false
        app.live.admission = {
            activeAtAdmission = refresh.isActive
            app.live.admitted(it)
        }
        assertTrue(app.live.start(VoiceOrigin.WATCH, "context-watch"))
        assertTrue(activeAtAdmission)
        // Warm-up retained the verified directory, so all three documents can finish before the stalled roster.
        val read = checkNotNull(ReflectionHelpers.getField<Any?>(dashboard, "fullProfileRead"))
        assertTrue("Expected all three documents before the POST deadline", await {
            val snapshot = ReflectionHelpers.getField<() -> LiveStartupContext>(read, "snapshot")
            snapshot().profileReason == StartupContextReason.OK
        })
        assertProfileWait(1_000, expectedMediaStarts = 2)
        checkContext(VoiceOrigin.WATCH, wake = false, expectedReads = 2)
        assertTrue(refresh.isActive)
        assertEquals(1, stalledReads.get())
        assertEquals(1, profilePaths.count { it == "/api/profiles/active" })

        releaseProfile.countDown()
        runBlocking { withTimeout(5_000) { refresh.join() } }
        assertFalse(refresh.isCancelled)
        assertTrue(dashboard.hasRememberedLiveStartupProfile(defaultOnly = true))
    }

    @Test fun automaticAdmissionCancelsAColdPostCallRefresh() {
        val refresh = startColdPostCallRefresh()
        var cancelledAtAdmission = false
        app.live.admission = { cancelledAtAdmission = refresh.isCancelled }
        assertTrue(app.live.resumeFromIdle(null))
        assertTrue(cancelledAtAdmission)
        releaseProfile.countDown()
        runBlocking { withTimeout(5_000) { refresh.join() } }
    }

    private fun startColdPostCallRefresh(): Job {
        warmDocuments()
        dashboardProfile = "other"
        assertTrue(app.live.start())
        checkContext(VoiceOrigin.PHONE, wake = false, includedDocs = emptyMap(), reason = "empty")
        posts.clear()
        records.clear()
        profilePaths.clear()
        ShadowLog.clear()

        dashboardProfile = "default"
        stalledProfileRoute = "/api/profiles"
        app.live.end()
        assertTrue(await { stalledReads.get() == 1 })
        return checkNotNull(ReflectionHelpers.getField<Job?>(app, "profileRefresh"))
    }

    @Test fun signOutCancelsThePostCallRefresh() {
        warmDocuments()
        assertTrue(app.live.start())
        checkContext(VoiceOrigin.PHONE, wake = false, reason = "cached")
        stalledProfileRoute = "/api/profiles/default/soul"
        app.live.end()
        assertTrue(await { stalledReads.get() == 1 })
        val refresh = checkNotNull(ReflectionHelpers.getField<Job?>(app, "profileRefresh"))
        app.revokeUnplayedReplies()
        app.tokens.clear()
        assertTrue(refresh.isCancelled)
        releaseProfile.countDown()
        runBlocking { withTimeout(5_000) { refresh.join() } }
    }

    private fun warmDocuments() {
        requireProfileFlag()
        warmProfileStatus = 200
        val login = checkNotNull(app.tokens.load())
        app.revokeUnplayedReplies()
        app.tokens.saveLogin(login)
        selectConversation("warmed")
        awaitWarmup()
        warmProfileStatus = null
        profilePaths.clear()
    }

    private fun cachedStart(origin: VoiceOrigin, wake: Boolean) {
        warmDocuments()
        if (wake) startWake(origin) else assertTrue(app.live.start(origin, if (origin == VoiceOrigin.WATCH) "context-watch" else null))
        checkContext(origin, wake, reason = "cached")
        assertEquals(listOf("/api/profiles/active"), profilePaths.toList())
    }

    private fun finishStalledProfileRead() {
        val connection = ReflectionHelpers.getField<Job>(app.live, "connection")
        assertFalse(connection.isCompleted)
        releaseProfile.countDown()
        assertTrue(await { connection.isCompleted })
        assertEquals(1, posts.size)
    }

    @Test fun signedInWiringWarmsOnceWithoutRefreshingOn401() {
        requireProfileFlag()
        warmProfileStatus = 401
        val login = checkNotNull(app.tokens.load())
        app.revokeUnplayedReplies()
        app.tokens.saveLogin(login)
        val warmed = app.wiring()
        awaitWarmup()
        assertSame(warmed, app.wiring())
        assertEquals(2, warmReads.get())
        assertEquals(0, refreshes.get())
        assertEquals(login, app.tokens.load())
    }

    @Test fun phoneWakeIncludesDocumentsAndChatBeforeTheSeed() {
        requireProfileFlag()
        startWake(VoiceOrigin.PHONE)
        checkContext(VoiceOrigin.PHONE, wake = true)
    }

    @Test fun watchRelayWakeIncludesDocumentsAndChatBeforeTheSeed() {
        requireProfileFlag()
        startWake(VoiceOrigin.WATCH)
        checkContext(VoiceOrigin.WATCH, wake = true)
    }

    @Test fun watchDirectWakeIncludesDocumentsAndChatInTheOfferPost() {
        requireProfileFlag()
        lateinit var direct: WatchDirectLiveTransport
        val packets = CopyOnWriteArrayList<WatchLiveWire.Packet>()
        app.live.watchTransportFactory = { wiring, node ->
            WatchDirectLiveTransport(app, wiring.dashboard, node, "context-control", app.live.callIdentity(),
                "context-epoch") { raw ->
                WatchLiveWire.parse(raw)?.let { packets += it }
                Tasks.forResult(1)
            }.also { direct = it }
        }
        startWake(VoiceOrigin.WATCH)
        assertTrue(await { packets.any { it.op == "open" } })
        val offer = WatchLiveWire.packet(direct.id, direct.media, direct.epoch, 1, "offer", "v=0\r\ns=synthetic watch offer\r\n")
        direct.receive(direct.node, checkNotNull(WatchLiveWire.parse(offer)))
        checkContext(VoiceOrigin.WATCH, wake = true)
        assertTrue(await { packets.any { it.op == "answer" } })
    }

    @Test fun failedProfileStillSendsSelectedChat() {
        requireProfileFlag()
        profileUnavailable = true
        assertTrue(app.live.start())
        checkContext(VoiceOrigin.PHONE, wake = false, includedDocs = emptyMap(), reason = "empty")
    }

    @Test fun unexpectedProfileErrorStillSendsSelectedChat() {
        requireProfileFlag()
        val profileReader = mockProfileReader()
        every { profileReader.hasRememberedLiveStartupProfile(defaultOnly = false) } returns false
        coEvery { profileReader.readLiveStartupProfileForCall(any(), any(), any()) } throws IllegalStateException("fixture")

        assertTrue(app.live.start())
        checkContext(VoiceOrigin.PHONE, wake = false, includedDocs = emptyMap(), reason = "error", expectedReads = 0)
    }

    @Test fun unexpectedRememberedProfileCheckStillStartsLive() {
        requireProfileFlag()
        val profileReader = mockProfileReader()
        every { profileReader.hasRememberedLiveStartupProfile(defaultOnly = false) } throws IllegalStateException("fixture")
        coEvery { profileReader.readLiveStartupProfileForCall(false, any(), any()) } returns LiveStartupContext()

        assertTrue(app.live.start())
        checkContext(VoiceOrigin.PHONE, wake = false, includedDocs = emptyMap(), reason = "empty", expectedReads = 0)
        assertTrue(await { app.live.state.value.started })
        coVerify(exactly = 1) { profileReader.readLiveStartupProfileForCall(false, any(), any()) }
    }

    private fun mockProfileReader(): HermesDashboardClient {
        val wiring = app.wiring()
        val profileReader = mockk<HermesDashboardClient>()
        val replacement = PhoneApp.Wiring(wiring.key, wiring.endpoint, wiring.core, profileReader, wiring.connector, wiring.namespace)
        ReflectionHelpers.setField(app, "wiring", replacement)
        app.live.transportFactory = { PostingMedia(wiring.dashboard, phone = true) }
        return profileReader
    }

    @Test fun selectedChatLoadErrorStillSendsCompletedDocumentsAtTheDeadline() {
        requireProfileFlag()
        val target = checkNotNull(app.selectedConversationId)
        val bodies = mockk<RecentBodies>(relaxed = true)
        every { bodies.load(target, promote = false) } throws IllegalStateException("fixture")
        ReflectionHelpers.setField(app, "recentBodies\$delegate", lazyOf(bodies))
        stalledProfileRoute = "/api/profiles"

        assertTrue(app.live.start())
        assertProfileWait(1_000)
        checkContext(VoiceOrigin.PHONE, wake = false, includedDocs = soulOnly(), reason = "timeout", chatReason = "error")
    }

    @Test fun disabledFlagSendsByteIdenticalJ88HistoryWithSelectedChat() {
        assumeTrue("Run without -Phv.liveProfileContext=true", !BuildConfig.LIVE_PROFILE_DEV)
        val target = checkNotNull(app.selectedConversationId)
        val replay = (1..9).map { LiveTextMessage(if (it % 2 == 0) "assistant" else "user", "$it " + "x".repeat(650)) }
        val lease = checkNotNull(app.liveTextHistory.begin(checkNotNull(app.bodyScope()), target))
        assertTrue(app.liveTextHistory.save(lease, replay))
        val baseline = LiveStartupInput.prepare(null, target, replay, null, greeting = true, selectedDirect = true)
        val reserved = LiveStartupInput.prepare(null, target, replay, null, greeting = true, selectedDirect = true, profileContext = true)
        assertNotEquals(baseline.history.toString(), reserved.history.toString())

        assertTrue(app.live.start())
        assertTrue(await { posts.isNotEmpty() })
        assertArrayEquals(baseline.history.toString().toByteArray(), posts.single().toString().toByteArray())
        assertEquals(0, reads.get())
        assertEquals(0, warmReads.get())
        assertTrue(records.single().contains("profile=NONE reason=disabled"))
        assertTrue(records.single().contains("chat_rows=0 chat=NONE chat_reason=disabled"))
        app.live.end()
        settle()
        assertTrue(profilePaths.isEmpty())
    }

    @Test fun automaticCallSendsNeitherAndSkipsTheRead() {
        assertTrue(app.live.resumeFromIdle(null))
        assertTrue(await { posts.isNotEmpty() })
        assertEquals(0, reads.get())
        assertFalse(posts.single().toString().contains("prior_selected_chat"))
        assertFalse(posts.single().toString().contains("profile_documents"))
        assertTrue(records.single().contains("profile=NONE reason=automatic soul=0/0 user=0/0 memory=0/0 chat_rows=0 chat=NONE chat_reason=automatic"))
    }

    private fun startWake(origin: VoiceOrigin) {
        assertTrue(app.live.start(origin, if (origin == VoiceOrigin.WATCH) "context-watch" else null,
            recognizedText = SEED, wakeTurn = true))
    }

    private fun assertProfileWait(waitMs: Long, expectedMediaStarts: Int = 1) {
        assertTrue(await { mediaStarts.get() == expectedMediaStarts && stalledReads.get() == 1 })
        settle()
        idle(waitMs - 1)
        assertTrue(posts.isEmpty())
        idle(1)
    }

    private fun soulOnly() = mapOf("SOUL.md" to docs.getValue("SOUL.md"))

    private fun checkContext(origin: VoiceOrigin, wake: Boolean, includedDocs: Map<String, String> = docs,
                             reason: String = "ok", expectedReads: Int = 1, chatReason: String = "ok") {
        assertTrue(await { posts.isNotEmpty() })
        val history = posts.single()
        val context = JSONObject(LiveStartupBudget.text(history.getJSONObject(1)))
        if (includedDocs.isNotEmpty()) {
            val included = context.getJSONObject("profile_documents")
            assertEquals(includedDocs, included.keys().asSequence().associateWith {
                included.getJSONObject(it).getString("text")
            })
        } else assertFalse(context.has("profile_documents"))
        val rows = context.optJSONArray("prior_selected_chat")
        val chatCounts = if (chatReason == "ok") {
            checkNotNull(rows)
            assertEquals(2, rows.length())
            assertEquals(chat, (0 until rows.length()).map { rows.getJSONObject(it).getString("text") })
            assertEquals(listOf("user", "assistant"), (0 until rows.length()).map { rows.getJSONObject(it).getString("role") })
            "chat_rows=2 chat=INJECTED chat_reason=ok"
        } else {
            assertNull(rows)
            "chat_rows=0 chat=NONE chat_reason=$chatReason"
        }
        if (wake) {
            assertEquals(SEED, LiveStartupBudget.text(history.getJSONObject(history.length() - 1)))
            assertFalse(LiveStartupInput.greets(history))
        }
        val diagnostic = records.single()
        assertTrue(diagnostic.startsWith("startup_context origin=$origin wake=$wake scheme=http "))
        fun bytes(name: String) = LiveStartupBudget.bytes(includedDocs[name].orEmpty())
        val counts = "profile=${if (includedDocs.isEmpty()) "NONE" else "INJECTED"} reason=$reason " +
            "soul=${bytes("SOUL.md")}/0 user=${bytes("USER.md")}/0 memory=${bytes("MEMORY.md")}/0"
        assertTrue(diagnostic.contains("$counts $chatCounts history=${history.length()}"))
        assertFalse((docs.values + chat + SEED).any { it in diagnostic })
        assertEquals(diagnostic, ShadowLog.getLogsForTag(PHONE_LIVE_DIAGNOSTICS_TAG)
            .map { it.msg }.single { it.startsWith("startup_context ") })
        assertEquals(expectedReads, reads.get())
    }

    private fun requireProfileFlag() = assumeTrue("Run with -Phv.liveProfileContext=true", BuildConfig.LIVE_PROFILE_DEV)

    private fun awaitWarmup() = runBlocking {
        withTimeout(5_000) { ReflectionHelpers.getField<Job?>(app, "profileWarmup")?.join() }
        Unit
    }

    private fun route() = object : LiveRoute {
        override fun open() = true
        override fun valid() = true
        override fun close() {}
    }

    private fun json(body: JSONObject, status: Int = 200) = MockResponse().setResponseCode(status)
        .setHeader("Content-Type", "application/json").setBody(body.toString())

    private class PostingMedia(private val dashboard: HermesDashboardClient, private val phone: Boolean,
                               private val onConnect: () -> Unit = {}) : LiveTransport {
        override suspend fun connect(history: JSONArray, event: (String) -> Unit) = connect(history, null, event)
        override suspend fun connect(history: JSONArray, startupContext: LiveStartupContext?, event: (String) -> Unit) {
            onConnect()
            dashboard.createLiveSession("offer", history, null, { true }, phone, startupContext)
            event("""{"type":"session.started","session":{"id":"fixture"}}""")
        }
        override fun send(json: String) = true
        override fun mute(muted: Boolean) {}
        override fun output(enabled: Boolean) {}
        override fun silence() {}
        override fun close() {}
    }

    private companion object { const val SEED = "What is two plus four?" }
}
