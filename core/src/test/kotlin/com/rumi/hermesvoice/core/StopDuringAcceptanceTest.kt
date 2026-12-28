package com.rumi.hermesvoice.core

import com.rumi.hermesvoice.core.auth.HermesBearerSession
import com.rumi.hermesvoice.core.auth.HermesDashboardEndpoint
import com.rumi.hermesvoice.core.auth.InMemoryHermesTokenStore
import com.rumi.hermesvoice.core.diag.DiagCause
import com.rumi.hermesvoice.core.diag.DiagCode
import com.rumi.hermesvoice.core.diag.DiagEvent
import com.rumi.hermesvoice.core.diag.DiagLog
import com.rumi.hermesvoice.core.diag.DiagStage
import com.rumi.hermesvoice.core.net.AcceptedTurnStore
import com.rumi.hermesvoice.core.net.GatewayConversationPort
import com.rumi.hermesvoice.core.net.HermesConversationPort
import com.rumi.hermesvoice.core.net.HermesDashboardClient
import com.rumi.hermesvoice.core.net.HermesGatewayConnector
import com.rumi.hermesvoice.core.net.OutgoingAttachment
import com.rumi.hermesvoice.core.net.SubmittedTurn
import com.rumi.hermesvoice.core.notify.ReplyAlertLedger
import com.rumi.hermesvoice.core.notify.ReplyAlerts
import com.rumi.hermesvoice.core.sessions.OwnedSessionRegistry
import com.rumi.hermesvoice.core.settings.AppSettings
import com.rumi.hermesvoice.core.voice.AssembledRoute
import com.rumi.hermesvoice.core.voice.PlaybackSink
import com.rumi.hermesvoice.core.voice.TurnRouting
import com.rumi.hermesvoice.core.voice.VoiceTurnListener
import com.rumi.hermesvoice.core.voice.VoiceTurnOutcome
import com.rumi.hermesvoice.core.voice.VoiceTurnRequest
import java.util.Collections
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import okhttp3.OkHttpClient
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Stop pressed just as Hermes accepts a request: after the submit succeeded and while this device is still saving that acceptance.
 * The production wiring (real OkHttp and gateway socket) runs against [FakeHermesDashboard]; the save is held open at the file write,
 * or Stop comes right before it, so the moment is the same on every run. A Stop there has to end like one a moment later does:
 * recorded, its connection subscription let go, and the reply owed (typed, Live) or given up (a voice turn the user stopped).
 */
class StopDuringAcceptanceTest {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val process = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val fake = FakeHermesDashboard()
    private val memory = InMemoryKeyValueStore()
    private val shown: MutableList<String> = Collections.synchronizedList(mutableListOf())
    private val alerts = ReplyAlerts(ReplyAlertLedger(InMemoryKeyValueStore()), { shown += "${it.identity}@${it.storedSessionId}"; true }, scope)
    private val cores = mutableListOf<AutoCloseable>()

    @After
    fun stop() {
        cores.forEach { it.close() }
        process.cancel()
        scope.cancel()
        fake.close()
    }

    /** The app's preferences file; [hold] keeps the next write of the accepted turns open until [finish]. */
    private inner class HeldFile : KeyValueStore by memory {
        private val reached = CountDownLatch(1)
        private val release = CountDownLatch(1)
        @Volatile var hold = false

        override fun commitString(key: String, value: String): Boolean {
            if (hold && key == AcceptedTurnStore.KEY) {
                hold = false
                reached.countDown()
                check(release.await(20, TimeUnit.SECONDS)) { "the held write was never let go" }
            }
            return memory.commitString(key, value)
        }

        fun awaitSaving() = assertTrue("the acceptance is being saved", reached.await(15, TimeUnit.SECONDS))
        fun finish() = release.countDown()
    }

    /** One app process: the production core, its diagnostics, and how often each accepted prompt's subscription was let go. */
    private inner class App(val file: HeldFile = HeldFile()) : AutoCloseable {
        val submitted = AtomicInteger()
        @Volatile var onVoiceSubmitted: () -> Unit = {}
        val released: MutableSet<Int> = Collections.synchronizedSet(mutableSetOf())
        val log = DiagLog(clock = { System.nanoTime() / 1_000_000 })
        private val http = OkHttpClient()
        private val tokens = InMemoryHermesTokenStore(HermesBearerSession(fake.accessToken, fake.refreshToken, null, "basic", "jun"))
        private val dashboard = HermesDashboardClient(HermesDashboardEndpoint.parse(fake.baseUrl), http, tokens)
        private val connector = HermesGatewayConnector(dashboard, http)
        private val gateway = GatewayConversationPort { connector.connection() }

        private fun counted(turn: SubmittedTurn): SubmittedTurn {
            val number = submitted.incrementAndGet()
            return object : SubmittedTurn by turn {
                override fun release() {
                    released += number
                    turn.release()
                }
            }
        }

        private val port = object : HermesConversationPort by gateway {
            override suspend fun submit(storedSessionId: String, text: String, attachments: List<OutgoingAttachment>) =
                counted(gateway.submit(storedSessionId, text, attachments))

            override suspend fun submitLive(storedSessionId: String, text: String, voiceContext: String) =
                counted(gateway.submitLive(storedSessionId, text, voiceContext))
        }

        val core = HermesVoiceCore(dashboard, dashboard, port, OwnedSessionRegistry(file), AppSettings(file).apply { dashboardUrl = fake.baseUrl },
            voiceListener = object : VoiceTurnListener { override fun onSubmitted(route: AssembledRoute) = onVoiceSubmitted() }, laterScope = scope, laterWindowMs = 60_000L, diag = log, replyAlerts = alerts, acceptedTurns = AcceptedTurnStore(file))

        init { cores += this }

        fun codes(): List<DiagCode> = log.snapshot().map { it.code }
        fun stops(): List<DiagEvent> = log.snapshot().filter { it.code == DiagCode.REQUEST_STOPPED }
        override fun close() = connector.close()
    }

    private fun conversation(app: App): String {
        val id = runBlocking { app.core.sessions.createConversation("Work", "work", "") }.storedSessionId
        fake.scripts[id] = { listOf(FakeHermesDashboard.complete("Done.")) }
        fake.turnBehavior = { "hold" }
        return id
    }

    private fun waitFor(what: String, condition: () -> Boolean) = runBlocking {
        try {
            withTimeout(15_000) { while (!condition()) delay(10) }
        } catch (_: Exception) {
            throw AssertionError("timed out waiting for $what; shown=$shown")
        }
    }

    private fun ended(job: Deferred<*>) = runBlocking { withTimeout(15_000) { job.join() } }

    /** What a restarted process would read from the file. */
    private fun owed(): List<String> = AcceptedTurnStore(memory).pending().map { it.storedSessionId }

    private fun prompts() = fake.rpcLog.toList().count { it.optString("method") == "prompt.submit" }

    private fun stopIsComplete(app: App) {
        assertEquals("one Stop is recorded, and nothing after it: ${app.codes()}",
            listOf(DiagCode.REQUEST_STARTED, DiagCode.REQUEST_ACCEPTED, DiagCode.REQUEST_STOPPED), app.codes())
        assertEquals("Stop came after Hermes accepted the request", DiagStage.WAIT, app.stops().single().stage)
        assertEquals(DiagCause.CANCELLED, app.stops().single().cause)
        assertEquals("the accepted prompt's subscription was let go", setOf(1), app.released.toSet())
        assertTrue("no activity is left running", app.core.activity.snapshot().bubbles.isEmpty())
    }

    /** The reply Hermes still finishes reaches the user once, in this same process, and the prompt is not sent again. */
    private fun replyArrivesOnce(app: App, work: String, answered: Boolean = false) {
        assertEquals("the reply is still owed", listOf(work), owed())
        if (!answered) fake.finishHeldTurn(work)
        app.core.reconcileAccepted()
        waitFor("the reply of the stopped request") { shown.isNotEmpty() }
        waitFor("the record to end") { owed().isEmpty() }
        app.core.reconcileAccepted()
        runBlocking { delay(700) }
        assertEquals("$shown", 1, shown.size)
        assertTrue("$shown", shown.single().endsWith("#reply@$work"))
        assertEquals("the prompt was sent once", 1, prompts())
    }

    private fun stoppedWhileSaving(live: Boolean, answered: Boolean = false) {
        val app = App()
        val work = conversation(app)
        if (answered) fake.turnBehavior = { "start_first" }
        app.file.hold = true
        val send = process.async { if (live) app.core.chat.sendLive(work, "hello", "User: hello") else app.core.chat.send(work, "hello") }
        app.file.awaitSaving()
        if (answered) runBlocking { delay(500) }
        send.cancel()
        app.file.finish()
        ended(send)
        assertTrue("the send ended as stopped", send.isCancelled)
        stopIsComplete(app)
        replyArrivesOnce(app, work, answered)
    }

    @Test
    fun `a typed request stopped while its acceptance is being saved`() = stoppedWhileSaving(live = false)

    @Test
    fun `a Live request stopped while its acceptance is being saved`() = stoppedWhileSaving(live = true)

    @Test
    fun `a typed request stopped while its acceptance is being saved and its reply is already here`() = stoppedWhileSaving(live = false, answered = true)

    @Test
    fun `a typed request stopped between acceptance and the save is still saved`() {
        val app = App()
        val work = conversation(app)
        lateinit var send: Deferred<ChatSendResult>
        send = process.async(start = CoroutineStart.LAZY) { app.core.chat.send(work, "hello", onAccepted = { send.cancel() }) }
        send.start()
        ended(send)
        assertTrue("the send ended as stopped", send.isCancelled)
        stopIsComplete(app)
        replyArrivesOnce(app, work)
    }

    private fun voice(app: App, work: String) = process.async {
        app.core.orchestrator.run(VoiceTurnRequest("r-stop-0001", VoiceOrigin.PHONE, TestAudio.speechWav(), "audio/wav", PlaybackSink { _, _ -> },
            routing = TurnRouting.Direct(work)))
    }

    /** The user stopped it: nothing of it is owed or told, in this process or after a restart, and nothing is left open. */
    private fun stoppedVoiceIsOver(app: App, work: String, turn: Deferred<VoiceTurnOutcome>) {
        assertEquals(VoiceTurnOutcome.Stopped, runBlocking { withTimeout(15_000) { turn.await() } })
        assertEquals("the accepted prompt's subscription was let go", setOf(1), app.released.toSet())
        assertEquals("a stopped voice request is not owed after a restart", emptyList<String>(), owed())
        waitFor("the server holding the turn") { fake.heldTurns.containsKey(work) }
        fake.finishHeldTurn(work)
        app.core.reconcileAccepted()
        App().core.reconcileAccepted()
        runBlocking { delay(1_000) }
        assertEquals("nothing is told for it, now or after a restart", emptyList<String>(), shown.toList())
        assertEquals(1, prompts())
    }

    @Test
    fun `a voice request the user stopped between acceptance and the save`() {
        val app = App()
        val work = conversation(app)
        app.onVoiceSubmitted = { assertTrue(app.core.orchestrator.stopTurn("r-stop-0001")) }
        stoppedVoiceIsOver(app, work, voice(app, work))
    }

    @Test
    fun `a voice request the user stopped while its acceptance is being saved`() {
        val app = App()
        val work = conversation(app)
        app.file.hold = true
        val turn = voice(app, work)
        app.file.awaitSaving()
        // stopTurn waits for the store's lock, which the held write has.
        val stop = process.async(Dispatchers.IO) { app.core.orchestrator.stopTurn("r-stop-0001") }
        runBlocking { delay(300) }
        app.file.finish()
        assertTrue(runBlocking { withTimeout(15_000) { stop.await() } })
        stoppedVoiceIsOver(app, work, turn)
    }

    @Test
    fun `a voice request whose owner ends while its acceptance is being saved is still answered once`() {
        val app = App()
        val work = conversation(app)
        app.file.hold = true
        val turn = voice(app, work)
        app.file.awaitSaving()
        turn.cancel()
        app.file.finish()
        ended(turn)
        assertEquals("the accepted prompt's subscription was let go", setOf(1), app.released.toSet())
        assertEquals("the reply is still owed", listOf(work), owed())
        fake.finishHeldTurn(work)
        app.core.reconcileAccepted()
        waitFor("the reply of the interrupted request") { shown.isNotEmpty() }
        runBlocking { delay(700) }
        assertEquals("$shown", listOf("r-stop-0001#final@$work"), shown.toList())
        assertEquals(1, prompts())
    }
}
