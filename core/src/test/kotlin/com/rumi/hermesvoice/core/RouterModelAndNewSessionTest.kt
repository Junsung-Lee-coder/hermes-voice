package com.rumi.hermesvoice.core

import com.rumi.hermesvoice.core.sessions.RouterKind
import com.rumi.hermesvoice.core.sessions.AppSources
import com.rumi.hermesvoice.core.sessions.OwnedRole
import com.rumi.hermesvoice.core.sessions.OwnedSession
import com.rumi.hermesvoice.core.sessions.OwnedSessionRegistry
import com.rumi.hermesvoice.core.voice.AssembledRoute
import com.rumi.hermesvoice.core.voice.PlaybackSink
import com.rumi.hermesvoice.core.voice.RoutedNavigation
import com.rumi.hermesvoice.core.voice.RoutingContract
import com.rumi.hermesvoice.core.voice.VoiceTurnListener
import com.rumi.hermesvoice.core.voice.VoiceTurnOutcome
import com.rumi.hermesvoice.core.voice.VoiceTurnRequest
import com.rumi.hermesvoice.core.watchlink.LinkFrame
import com.rumi.hermesvoice.core.watchlink.PlayRequest
import com.rumi.hermesvoice.core.watchlink.PlayedAck
import com.rumi.hermesvoice.core.watchlink.TurnTrigger
import com.rumi.hermesvoice.core.watchlink.WatchLinkPaths
import com.rumi.hermesvoice.core.watchlink.WatchTransport
import com.rumi.hermesvoice.core.watchlink.WatchTurnUpload
import java.util.Collections
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONArray
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** RPC fields that choose a session's model, provider, reasoning effort or service tier. The app sends none of them. */
internal val RUNTIME_KEYS = setOf("model", "provider", "reasoning", "reasoning_effort", "service_tier", "fast")

/** Everything the app sent this server that sets, or could set, a session's runtime. Naming a session is the only `session.mutate` it uses. */
internal fun FakeHermesDashboard.runtimeWrites(): List<String> = rpcLog.toList().filter { call ->
    val params = call.optJSONObject("params") ?: org.json.JSONObject()
    call.optString("method") == "config.set" || params.keySet().any { it in RUNTIME_KEYS } ||
        (call.optString("method") == "session.mutate" && params.optString("operation") != "rename")
}.map { "$it" }

/**
 * The routing session's model belongs to Hermes and the user: a new one is created with nothing but Hermes's defaults,
 * an existing one is reused as it is. And the "a newly created conversation's reply is not spoken" report. Both through
 * the production wiring against [FakeHermesDashboard], extended with the gateway behaviours read from tui_gateway's
 * source: per-session runtimes, the real turn-start orderings, and the failure frames a turn can end with before its
 * `message.start`.
 */
class RouterModelAndNewSessionTest {
    /** Runtimes a user may have chosen on the routing session, the one earlier builds forced on it among them. */
    private val chosen = listOf(FakeHermesDashboard.Runtime("gpt-6.1-sol", "openai-codex", "high"),
        FakeHermesDashboard.Runtime("gpt-5.6-luna", "openai-codex", "low"), FakeHermesDashboard.Runtime("another-model", "another-provider", ""))
    private val create = """{"action":"create","title":"Garden plans","alias":"garden","description":"Plants","ack":"x"}"""

    private class Turn(val outcome: VoiceTurnOutcome?, val played: List<String>)

    private fun route(h: CoreHarness, reply: String) {
        h.fake.sourceScripts[AppSources.ROUTER] = { listOf(FakeHermesDashboard.complete(reply)) }
        h.registry.router()?.let { r -> h.fake.scripts[r.storedSessionId] = { listOf(FakeHermesDashboard.complete(reply)) } }
    }

    /** One Phone voice turn, bounded so a turn that never ends shows as null instead of hanging the suite. */
    private fun phoneTurn(h: CoreHarness, turnId: String, boundMs: Long = 20_000): Turn {
        val played: MutableList<String> = Collections.synchronizedList(mutableListOf())
        val outcome = runBlocking {
            withTimeoutOrNull(boundMs) {
                h.core.orchestrator.run(VoiceTurnRequest(turnId, VoiceOrigin.PHONE, TestAudio.speechWav(), "audio/wav",
                    PlaybackSink { audio, cue -> played += "phone:${cue.role}:${h.fake.decodeSpoken(audio)}" }))
            }
        }
        return Turn(outcome, played)
    }

    /** A paired Watch through the real WatchPlaybackSink and ACK registry. */
    private inner class Watch(val h: CoreHarness) : WatchTransport {
        override val nodeId = "watch-node-1"
        val played: MutableList<String> = Collections.synchronizedList(mutableListOf())
        override suspend fun sendMessage(path: String, bytes: ByteArray) {}
        override suspend fun sendChannel(path: String, bytes: ByteArray) {
            val play = PlayRequest.fromFrame(LinkFrame.decode(bytes))
            played += "watch:${play.role}:${String(play.audio).removePrefix("AUDIO:")}"
            h.core.watchAcks.onPlayedMessage(nodeId, PlayedAck(play.turnId, play.sequence, true).encode())
        }
    }

    private fun watchTurn(h: CoreHarness, watch: Watch, turnId: String): VoiceTurnOutcome? = runBlocking {
        withTimeoutOrNull(20_000) {
            val frame = WatchTurnUpload(turnId, TurnTrigger.PUSH_TO_TALK, WatchTurnUpload.MIME_WAV, TestAudio.speechWav()).toFrame().encode()
            h.core.watchIntake.onTurnChannel(WatchLinkPaths.turnPath(turnId), frame, watch)
        }
    }

    private fun createsOf(h: CoreHarness, source: String) =
        h.fake.rpcLog.toList().filter { it.optString("method") == "session.create" && it.getJSONObject("params").getBoolean("hidden") == (source == AppSources.ROUTER) }
            .map { it.getJSONObject("params") }

    /** A registered routing session with the runtime [runtime] on the server, saved as an earlier build did when [savedSpec] is given. */
    private fun existingRouter(h: CoreHarness, runtime: FakeHermesDashboard.Runtime, savedSpec: String? = null): String {
        val id = h.fake.addStoredSession(AppSources.CANONICAL_ROUTER, "Hermes Voice router", hidden = true) { listOf(FakeHermesDashboard.complete(create)) }
        h.fake.runtimes[id] = runtime
        val router = OwnedSession(id, OwnedRole.ROUTER, "Hermes Voice router", "", "", archived = false, createdAtMs = 1,
            contract = RoutingContract.VERSION, locallyCreated = true, routerKind = RouterKind.GUI)
        val saved = router.toJson().apply { if (savedSpec != null) put("model_spec", savedSpec) }
        assertTrue(h.store.commitString(OwnedSessionRegistry.KEY, JSONArray().put(saved).toString()))
        return id
    }

    // ── A: the routing session's model is Hermes's and the user's ──────────────────────────────

    @Test
    fun `a new router gets Hermes's defaults - no model, provider, reasoning or tier is sent for it or for any conversation`() {
        CoreHarness().use { h ->
            route(h, create)
            val first = phoneTurn(h, "rm-0001")
            assertTrue("${first.outcome}", first.outcome is VoiceTurnOutcome.Completed)
            val sent = createsOf(h, AppSources.ROUTER).single()
            assertEquals("the router stays hidden and without tools", setOf("source", "hidden", "request_id", "toolsets"), sent.keySet() - "profile")
            assertEquals(0, sent.getJSONArray("toolsets").length())
            val router = h.registry.router()!!.storedSessionId
            val made = h.registry.all().single { it.role == OwnedRole.CONVERSATION }.storedSessionId
            assertEquals(h.fake.profileDefault, h.fake.turnModels.single { it.first == router }.second)
            assertEquals(h.fake.profileDefault, h.fake.turnModels.single { it.first == made }.second)
            runBlocking { h.core.sessions.createConversation("Notes", "notes", "notes") }
            assertEquals(emptyList<String>(), h.fake.runtimeWrites())
        }
    }

    @Test
    fun `an existing router is reused on the model, provider and effort it has, whatever an earlier build saved about it`() {
        for (runtime in chosen) for (saved in listOf(null, "", "gpt-5.6-luna|openai-codex|low")) CoreHarness().use { h ->
            val case = "$runtime saved=$saved"
            val router = existingRouter(h, runtime, saved)
            val turn = phoneTurn(h, "rm-0002")
            assertTrue("$case: ${turn.outcome}", turn.outcome is VoiceTurnOutcome.Completed)
            assertEquals("$case: kept, not replaced", router, h.registry.router()!!.storedSessionId)
            assertTrue(case, createsOf(h, AppSources.ROUTER).isEmpty())
            assertEquals(case, runtime, h.fake.turnModels.single { it.first == router }.second)
            assertEquals(case, runtime, h.fake.runtimes[router])
            assertEquals(case, emptyList<String>(), h.fake.runtimeWrites())
        }
    }

    @Test
    fun `a runtime changed between requests, or between app starts, is never changed back`() {
        CoreHarness().use { h ->
            val router = existingRouter(h, chosen[0], "gpt-5.6-luna|openai-codex|low")
            assertTrue(phoneTurn(h, "rm-0003").outcome is VoiceTurnOutcome.Completed)
            route(h, """{"action":"route","destination":"garden","ack":"To garden."}""")
            h.fake.runtimes[router] = chosen[2]
            assertTrue(phoneTurn(h, "rm-0004").outcome is VoiceTurnOutcome.Completed)
            h.stop()
            h.fake.runtimes[router] = chosen[1]
            val next = CoreHarness(h.fake, h.store)
            try {
                assertTrue(phoneTurn(next, "rm-0005").outcome is VoiceTurnOutcome.Completed)
                assertEquals(router, next.registry.router()!!.storedSessionId)
            } finally { next.stop() }
            assertEquals(listOf(chosen[0], chosen[2], chosen[1]), h.fake.turnModels.filter { it.first == router }.map { it.second })
            assertEquals(emptyList<String>(), h.fake.runtimeWrites())
        }
    }

    @Test
    fun `an entry saved by an earlier build keeps everything but its model record, which the next save drops`() {
        CoreHarness().use { h ->
            val router = existingRouter(h, chosen[0], "gpt-5.6-luna|openai-codex|low")
            val before = h.registry.router()!!
            assertEquals(OwnedSession(router, OwnedRole.ROUTER, "Hermes Voice router", "", "", archived = false, createdAtMs = 1,
                contract = RoutingContract.VERSION, locallyCreated = true, routerKind = RouterKind.GUI), before)
            runBlocking { h.core.sessions.createConversation("Notes", "notes", "notes") }
            assertEquals(before, h.registry.router())
            assertFalse(h.store.getString(OwnedSessionRegistry.KEY)!!.contains("model_spec"))
        }
    }

    @Test
    fun `source gate - the app names no model and has no call that sets a session's model, reasoning or tier`() {
        val root = generateSequence(java.io.File(System.getProperty("user.dir")).absoluteFile) { it.parentFile }
            .first { java.io.File(it, "settings.gradle.kts").isFile }
        val sources = listOf("core", "phone", "watch", "android-shared").flatMap { m ->
            root.resolve("$m/src/main/kotlin").walkTopDown().filter { it.isFile && it.extension == "kt" }.map { it.name to it.readText() }.toList()
        }
        assertTrue("sources found: ${sources.size}", sources.size > 100)
        for (banned in listOf("\"config\\.set\"", "(?i)\\bluna\\b", "\\bgpt-[0-9]", "\"service_tier\"", "\"reasoning(_effort)?\"")) {
            assertEquals(banned, emptyList<String>(), sources.filter { Regex(banned).containsMatchIn(it.second) }.map { it.first })
        }
        val port = sources.single { it.first == "Conversations.kt" }.second
        assertEquals(listOf("rename"), Regex("""put\("operation", "([a-z_]+)"\)""").findAll(port).map { it.groupValues[1] }.toList())
        assertFalse(Regex("""put\("(model|provider|fast)"""").containsMatchIn(port))
    }

    // ── B: a turn that fails before it starts ──────────────────────────────────────────────────

    @Test
    fun `a new conversation's turn that fails before its message start ends promptly with the reason, not after 15 minutes`() {
        for (behaviour in listOf("error_before_start", "init_failed")) {
            CoreHarness().use { h ->
                route(h, create)
                h.fake.turnBehavior = { stored -> if (h.fake.rows[stored]?.source == AppSources.CONVERSATION) behaviour else "start_first" }
                val turn = phoneTurn(h, "ns-fail-$behaviour", boundMs = 10_000)
                val outcome = turn.outcome
                assertNotNull("$behaviour: the turn never ended (the app waited for a message.start that never comes)", outcome)
                assertTrue("$behaviour: $outcome", outcome is VoiceTurnOutcome.DeliveredResponseFailed)
                assertEquals(listOf("phone:ACK:Sending to new chat Garden plans, alias garden."), turn.played)
            }
        }
    }

    // ── B: the matrix (falsifiers of new-session-only causes) ──────────────────────────────────

    @Test
    fun `new and existing destinations, Phone and Watch, every real turn-start order and auto-navigation - ACK and FINAL both play`() {
        var case = 0
        for (order in listOf("start_first", "start_after_reply", "double_start")) for (autoNav in listOf(true, false)) {
            case += 1
            val opened: MutableList<String> = Collections.synchronizedList(mutableListOf())
            lateinit var nav: RoutedNavigation
            val listener = object : VoiceTurnListener {
                override fun onAccepted(turnId: String, origin: VoiceOrigin) = nav.onAccepted(turnId, origin)
                override fun onDelivered(route: AssembledRoute) = nav.onDelivered(route)
            }
            nav = RoutedNavigation(autoNavigate = { autoNav }) { opened += it }
            CoreHarness(voiceListener = listener).use { h ->
                h.fake.turnBehavior = { order }
                route(h, create)
                // Phone origin, newly created destination.
                val first = phoneTurn(h, "mx-turn-$case-1")
                val made = h.registry.all().single { it.role == OwnedRole.CONVERSATION }.storedSessionId
                assertTrue("$order/$autoNav: ${first.outcome}", first.outcome is VoiceTurnOutcome.Completed)
                assertEquals("$order/$autoNav", listOf("phone:ACK:Sending to new chat Garden plans, alias garden.",
                    "phone:FINAL:reply from $made"), first.played)
                // Watch origin, the now existing destination; then a NEW one from the Watch.
                val watch = Watch(h)
                route(h, """{"action":"route","destination":"garden","ack":"To garden."}""")
                assertTrue(watchTurn(h, watch, "mx-turn-$case-2") is VoiceTurnOutcome.Completed)
                route(h, """{"action":"create","title":"Trip","alias":"trip","description":"Travel","ack":"x"}""")
                assertTrue(watchTurn(h, watch, "mx-turn-$case-3") is VoiceTurnOutcome.Completed)
                val trip = h.registry.all().single { it.alias == "trip" }.storedSessionId
                assertEquals("$order/$autoNav", listOf("watch:ACK:To garden.", "watch:FINAL:reply from $made",
                    "watch:ACK:Sending to new chat Trip.", "watch:FINAL:reply from $trip"),
                    watch.played.toList())
                assertEquals(if (autoNav) listOf(made, made, trip) else emptyList<String>(), opened.toList())
                assertEquals(VoiceOrigin.WATCH, h.core.orchestrator.playbackRoute.device.value)
            }
        }
    }

    @Test
    fun `a new conversation reached over another socket after create still plays its first reply, without later replies on`() {
        CoreHarness().use { h ->
            h.fake.dropAfterCreateReply = true
            route(h, create)
            val turn = phoneTurn(h, "ns-socket-1")
            val made = h.registry.all().single { it.role == OwnedRole.CONVERSATION }.storedSessionId
            assertTrue("${turn.outcome}", turn.outcome is VoiceTurnOutcome.Completed)
            assertEquals("phone:FINAL:reply from $made", turn.played.last())
            assertFalse(h.laterConsent.enabled)
        }
    }

    @Test
    fun `an active-session limit on the new conversation is reported, after the acknowledgement, and nothing is delivered`() {
        CoreHarness().use { h ->
            route(h, create)
            h.fake.turnBehavior = { stored -> if (h.fake.rows[stored]?.source == AppSources.CONVERSATION) "session_limit" else "start_first" }
            val turn = phoneTurn(h, "ns-limit-1")
            val outcome = turn.outcome
            assertTrue("$outcome", outcome is VoiceTurnOutcome.NotDelivered && outcome.possiblySent &&
                outcome.reason == HermesPromptUncertainException(Exception()).message)
            assertEquals("Acceptance uncertain: check the conversation. Do not retry this request", com.rumi.hermesvoice.core.watchlink.VoiceOutcomeText.describe(outcome!!))
            assertEquals(1, turn.played.size)
        }
    }
}
