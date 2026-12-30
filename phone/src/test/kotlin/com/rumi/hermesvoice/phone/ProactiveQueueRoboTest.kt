package com.rumi.hermesvoice.phone

import android.Manifest
import android.app.Notification
import android.app.NotificationManager
import android.content.Context
import com.google.android.gms.tasks.Tasks
import com.google.android.gms.wearable.*
import com.rumi.hermesvoice.core.watchlink.ProactiveAlertMessage
import com.rumi.hermesvoice.core.watchlink.ProactiveAlertAck
import io.mockk.*
import com.rumi.hermesvoice.core.VoiceOrigin
import com.rumi.hermesvoice.core.headset.VoiceOutput
import com.rumi.hermesvoice.core.watchlink.LinkFrame
import com.rumi.hermesvoice.core.watchlink.PlayRequest
import com.rumi.hermesvoice.core.watchlink.PlayedAck
import com.rumi.hermesvoice.core.FakeHermesDashboard
import com.rumi.hermesvoice.core.settings.WatchSettings
import com.rumi.hermesvoice.core.voice.OutputOwner
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowLog

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class ProactiveQueueRoboTest : PhoneRoboBase() {
    private lateinit var router: String
    private val phone = OutputOwner(VoiceOrigin.PHONE)
    private val watch get() = app.outputHandoff.outputDevice(VoiceOrigin.WATCH, "unreachable-watch")
    private val manager get() = app.getSystemService(NotificationManager::class.java)

    @Before fun setup() {
        baseSetUp()
        ShadowLog.clear()
        router = runBlocking { app.wiring().core.sessions.ensureRoutingSession().storedSessionId }
        app.settings.saveWatchSettings(WatchSettings(phoneLiveEnabled = false, watchLiveEnabled = false))
        app.laterConsent.enabled = false
        foreign("old", "old")
    }

    @After fun teardown() {
        app.proactiveFollow.stop()
        fake.reconciliationMessagesHook = null
        settle()
        baseTearDown()
    }

    private fun foreign(text: String, uid: String) {
        fake.injectRow(router, "user", "foreign request")
        fake.injectFinalRow(router, text, 1_800_000_000.0, uid)
    }

    private fun begin(owner: OutputOwner) {
        app.replyInput.voiceAccepted(app.bodyScope()!!, owner)
        assertTrue(await { app.proactiveFollow.baselineReady })
    }

    private fun count(label: String) = ShadowLog.getLogsForTag("HermesProactive").count { it.msg.startsWith(label) }
    private fun shown() = manager.activeNotifications.map { it.notification.extras.getCharSequence(Notification.EXTRA_TEXT)?.toString() }

    @Test fun ownSameIdTerminalLetsNextForeignRowDeliverOnce() {
        shadowOf(app).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
        for (baseline in listOf(false, true)) {
            if (baseline) app.proactiveFollow.stop()
            val own = com.rumi.hermesvoice.core.voice.RoutingContract.buildRoutingPrompt("own",
                com.rumi.hermesvoice.core.voice.DestinationAllowlist.create(emptyList(), null))
            if (!baseline) begin(phone)
            fake.injectRow(router, "user", own)
            fake.injectRow(router, "assistant", "provisional")
            val rows = fake.rows.getValue(router).messages
            val partial = synchronized(rows) { rows.last() }
            if (baseline) begin(phone)
            assertTrue(await { app.proactiveFollow.activeHistoryFrontier == partial.getLong("id") })
            synchronized(rows) { partial.put("content", "own completed").put("finish_reason", "stop") }
            val scope = app.bodyScope()!!
            assertTrue(await { com.rumi.hermesvoice.core.voice.RoutingAlertState(app.localStore).cursor(scope, router)?.awaitingFinal == false })
            val body = "foreign after own $baseline"
            foreign(body, "after-own-$baseline")
            assertTrue(await(12_000) { shown().count { it == body } == 1 })
        }
    }

    @Test fun committedRecoveryWithoutStopReasonUsesForeignCompletionReceipt() {
        shadowOf(app).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
        begin(phone)
        val rows = fake.rows.getValue(router).messages
        fun prompt(): Long {
            fake.injectRow(router, "user", "foreign request")
            return synchronized(rows) { rows.last().getLong("id") }
        }
        fun receipt(user: Long, text: String) {
            val id = synchronized(rows) { rows.size + 1L }
            fake.pushLaterTurn(router, FakeHermesDashboard.complete(text).let { (type, payload) ->
                type to payload.put("persisted_turn", org.json.JSONObject().put("user_row_id", user).put("final_assistant_row_id", id))
            })
        }
        val user = prompt()
        fake.injectRow(router, "assistant", "still provisional")
        receipt(user, "recovered without stop")
        assertTrue(await(15_000) { "recovered without stop" in shown() })
        val structured = """{"action":"create","title":"Work","alias":"work","request":"check"}"""
        receipt(prompt(), structured)
        val expected = synchronized(rows) { rows.last().getLong("id") }
        assertTrue(await { app.proactiveFollow.activeHistoryFrontier == expected })
        assertFalse("still provisional" in shown())
        assertFalse(structured in shown())
        assertEquals(1, shown().count { it == "recovered without stop" })
    }

    @Test fun acceptedRecordAloneRecoversWindow() {
        val scope = app.bodyScope()!!
        val until = app.proactiveFollow.wallNow() + app.settings.laterReplyWindowMillis
        val record = org.json.JSONObject().put("scope", scope).put("text", false)
            .put("revision", 1).put("text_revision", 0).put("pending", org.json.JSONArray())
            .put("owner", phone.device.name).put("follow_until", until)
        assertTrue(app.localStore.commitString("session_reply_input_v1", record.toString()))
        val freshInput = SessionReplyInput(app)
        val accepted = requireNotNull(freshInput.durableAcceptance())
        assertEquals(until, accepted.until)
        assertEquals(phone, accepted.owner)
        PhoneApp::class.java.getDeclaredField("replyInput\$delegate").apply { isAccessible = true }
            .set(app, lazyOf(freshInput))
        // The window store still has no acceptance. Exercise its real startup recovery.
        app.proactiveFollow.start()
        assertTrue(await { app.proactiveFollow.baselineReady })
        val recovered = com.rumi.hermesvoice.core.voice.RoutingAlertState(app.localStore)
        assertEquals(until, recovered.until(scope))
        assertEquals(1L, recovered.revision(scope))
        app.proactiveFollow.start()
        assertEquals(until, com.rumi.hermesvoice.core.voice.RoutingAlertState(app.localStore).until(scope))
    }

    @Test fun cutoffRetriesAndExcludesRowsAfterCapturedFrontier() {
        shadowOf(app).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
        val now = app.proactiveFollow.wallNow()
        var clock = now
        app.proactiveFollow.wallNow = { clock }
        begin(phone)
        val failures = java.util.concurrent.atomic.AtomicInteger(1)
        fake.reconciliationMessagesHook = { id, _, _ ->
            if (id == router && failures.getAndDecrement() > 0) 503 else 0
        }
        app.proactiveFollow.diagnosticObserver = { record ->
            if (record.startsWith("proactive_cutoff ")) foreign("after cutoff", "after-cutoff")
        }
        foreign("before cutoff", "before-cutoff")
        clock = now + app.settings.laterReplyWindowMillis + 1
        assertTrue(await(20_000) { "before cutoff" in shown() && !app.proactiveFollow.active })
        assertFalse("after cutoff" in shown())
        fake.reconciliationMessagesHook = null
    }

    @Test fun cutoffRechecksIdenticalIdsForFinalityAcrossPages() {
        shadowOf(app).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
        val now = app.proactiveFollow.wallNow()
        var clock = now
        app.proactiveFollow.wallNow = { clock }
        begin(phone)
        fake.injectRow(router, "user", "foreign")
        fake.injectRow(router, "assistant", "")
        val messages = fake.rows.getValue(router).messages
        val partial = synchronized(messages) { messages.last() }
        repeat(110) { fake.injectRow(router, "tool", "tool result") }
        val reads = java.util.concurrent.atomic.AtomicInteger()
        fake.reconciliationMessagesHook = { id, _, _ ->
            if (id == router && reads.incrementAndGet() == 3) synchronized(messages) {
                partial.put("content", "finalized at cutoff").put("finish_reason", "stop")
            }
            0
        }
        clock = now + app.settings.laterReplyWindowMillis + 1
        assertTrue(await(20_000) { "finalized at cutoff" in shown() })
        fake.reconciliationMessagesHook = null
    }

    @Test fun cutoffUnresolvedOverflowDoesNotBlockActualFinal() {
        shadowOf(app).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
        val now = app.proactiveFollow.wallNow()
        var clock = now
        app.proactiveFollow.wallNow = { clock }
        begin(phone)
        fake.injectRow(router, "user", "foreign")
        repeat(130) { fake.injectRow(router, "assistant", "") }
        fake.injectFinalRow(router, "after unresolved overflow", 1_800_000_000.0, "overflow-final")
        clock = now + app.settings.laterReplyWindowMillis + 1
        assertTrue(await(20_000) { "after unresolved overflow" in shown() })
        assertTrue(count("proactive_failure reason=unresolved_overflow") > 0)
    }

    @Test fun permissionFailureRetainsBothRowsThroughFinalCutoff() {
        shadowOf(app).denyPermissions(Manifest.permission.POST_NOTIFICATIONS)
        val now = app.proactiveFollow.wallNow()
        var clock = now
        app.proactiveFollow.wallNow = { clock }
        begin(phone)
        foreign("first", "first")
        assertTrue(await { count("proactive_reservation ") == 1 })
        foreign("second", "second")
        clock = now + app.settings.laterReplyWindowMillis + 1
        assertTrue(await { count("proactive_reservation ") == 2 })
        assertTrue(shown().isEmpty())
        shadowOf(app).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
        assertTrue(await { shown().toSet() == setOf("first", "second") })
        assertTrue(await { count("proactive_settlement ") == 2 })
    }

    @Test fun unreachableWatchLeavesRowsUnofferedAndTypedPhoneAcceptanceMovesBoth() {
        shadowOf(app).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
        begin(watch)
        foreign("first", "first")
        assertTrue(await { count("proactive_reservation ") == 1 })
        foreign("second", "second")
        assertTrue(await { count("proactive_reservation ") == 2 })
        assertTrue(shown().isEmpty())
        val ns = app.bodyScope()!!
        val token = app.replyInput.beginTyped(ns)
        app.replyInput.acceptedTyped(ns, token, phone)
        assertTrue(await { shown().toSet() == setOf("first", "second") })
        assertTrue(manager.activeNotifications.all { it.notification.sound == null })
    }

    private fun connectedWatch(onSend: (ProactiveAlertMessage) -> Unit, failSend: Boolean = false) {
        val node = mockk<Node>()
        every { node.id } returns "unreachable-watch"
        val info = mockk<CapabilityInfo>()
        every { info.nodes } returns setOf(node)
        val caps = mockk<CapabilityClient>()
        every { caps.getCapability(any(), any()) } returns Tasks.forResult(info)
        every { Wearable.getCapabilityClient(any<Context>()) } returns caps
        val data = mockk<DataClient>()
        every { data.putDataItem(any()) } returns Tasks.forResult(mockk<DataItem>())
        every { Wearable.getDataClient(any<Context>()) } returns data
        val messages = mockk<MessageClient>()
        every { messages.sendMessage(any(), any(), any()) } answers {
            if (secondArg<String>() == ProactiveAlertMessage.PATH) {
                onSend(requireNotNull(ProactiveAlertMessage.decode(thirdArg())))
                if (failSend) Tasks.forException<Int>(IllegalStateException("possibly delivered"))
                else Tasks.forResult(1)
            } else Tasks.forResult(1)
        }
        every { Wearable.getMessageClient(any<Context>()) } returns messages
    }

    private fun typedPhone() {
        val ns = app.bodyScope()!!
        val token = app.replyInput.beginTyped(ns)
        app.replyInput.acceptedTyped(ns, token, phone)
    }

    @Test fun watchPermissionRefusalTransfersUnplayedAlertToTypedPhone() {
        shadowOf(app).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
        connectedWatch({ alert ->
            typedPhone()
            app.proactiveFollow.acknowledge("unreachable-watch", ProactiveAlertAck(alert.identity, alert.scope,
                alert.bodyScope, alert.attempt, false).encode())
        })
        begin(watch)
        foreign("refused-watch", "refused-watch")
        assertTrue(await(12_000) { "refused-watch" in shown() })
        assertTrue(count("proactive_watch_refused ") > 0)
    }

    @Test fun successfulSendWithLostAckStaysOnWatchEvenAfterTypedPhone() = uncertainWatch(failSend = false)
    @Test fun possibleIntakeWithFailedSendTaskStaysOnWatchEvenAfterTypedPhone() = uncertainWatch(failSend = true)

    private fun uncertainWatch(failSend: Boolean) {
        shadowOf(app).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
        val attempts = java.util.concurrent.ConcurrentLinkedQueue<ProactiveAlertMessage>()
        connectedWatch({ alert ->
            attempts += alert
            if (attempts.size == 1) typedPhone()
            else app.proactiveFollow.acknowledge("unreachable-watch", ProactiveAlertAck(alert.identity, alert.scope,
                alert.bodyScope, alert.attempt, true).encode())
        }, failSend = failSend)
        begin(watch)
        foreign("uncertain-watch", "uncertain-watch")
        assertTrue(await(15_000) { count("proactive_settlement ") == 1 })
        assertEquals(1, attempts.map { it.attempt }.distinct().size)
        assertTrue(attempts.size >= 2)
        assertTrue(shown().isEmpty())
    }

    @Test fun aWatchSelectedForTypedPhoneAlertsUsesTtsWithoutAnEarlierWatchCall() {
        connectedWatch({ fail("A spoken alert needs no notification") })
        app.settings.voiceOutput = VoiceOutput.Watch
        app.settings.saveWatchSettings(WatchSettings(watchLiveEnabled = true))
        val core = app.wiring().core
        val clips = java.util.concurrent.ConcurrentLinkedQueue<PlayRequest>()
        val channel = mockk<ChannelClient.Channel>()
        val channels = Wearable.getChannelClient(app)
        every { channels.openChannel("unreachable-watch", any()) } returns Tasks.forResult(channel)
        every { channels.close(channel) } returns Tasks.forResult(null)
        every { channels.getOutputStream(channel) } answers {
            val bytes: java.io.OutputStream = object : java.io.ByteArrayOutputStream() {
                override fun close() {
                    val clip = PlayRequest.fromFrame(LinkFrame.decode(toByteArray()))
                    clips += clip
                    core.watchAcks.onPlayedMessage("unreachable-watch", PlayedAck(clip.turnId, clip.sequence, true).encode())
                }
            }
            Tasks.forResult(bytes)
        }
        typedPhone()
        assertTrue(await { app.proactiveFollow.baselineReady })
        foreign("Read on Watch", "watch-alert")
        assertTrue(await(15_000) { count("proactive_settlement ") == 1 })
        assertEquals(1, clips.size)
        assertFalse(app.live.active)
        assertTrue(shown().none { it == "Read on Watch" })
    }

    @Test fun firstWatchClipBusyCanMoveToPhoneAfterAcceptance() = watchFirstClipRefused(false)
    @Test fun firstWatchPrePlayerRefusalCanMoveToTypedPhone() = watchFirstClipRefused(true)

    private fun watchFirstClipRefused(typed: Boolean) {
        shadowOf(app).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
        app.laterConsent.enabled = true
        connectedWatch({})
        val channel = mockk<ChannelClient.Channel>()
        val channels = mockk<ChannelClient>()
        every { channels.openChannel(any(), any()) } returns Tasks.forResult(channel)
        every { channels.close(any()) } returns Tasks.forResult(null)
        val core = app.wiring().core
        val offered = java.util.concurrent.atomic.AtomicInteger()
        val spoken = java.util.concurrent.ConcurrentLinkedQueue<String>()
        app.outputHandoff.installed(core.orchestrator.playbackRoute, core.watchAcks,
            com.rumi.hermesvoice.core.voice.PlaybackSink { _, cue -> spoken += cue.text })
        every { channels.getOutputStream(channel) } answers {
            Tasks.forResult(object : java.io.ByteArrayOutputStream() {
                override fun close() {
                    val request = com.rumi.hermesvoice.core.watchlink.PlayRequest.fromFrame(
                        com.rumi.hermesvoice.core.watchlink.LinkFrame.decode(toByteArray()))
                    offered.incrementAndGet()
                    if (typed) typedPhone() else app.replyInput.voiceAccepted(app.bodyScope()!!, phone)
                    core.watchAcks.onPlayedMessage("unreachable-watch", com.rumi.hermesvoice.core.watchlink.PlayedAck(
                        request.turnId, request.sequence, false, if (typed) "audio focus denied" else com.rumi.hermesvoice.core.watchlink.PlayedAck.BUSY_RECORDING, noEffect = true).encode())
                    super.close()
                }
            } as java.io.OutputStream)
        }
        every { Wearable.getChannelClient(any<Context>()) } returns channels
        begin(watch)
        foreign("busy-first-clip", "busy-first-clip")
        if (typed) {
            assertTrue(await(15_000) { "busy-first-clip" in shown() })
            assertTrue(spoken.isEmpty())
        } else {
            assertTrue(await(15_000) { "busy-first-clip" in spoken })
            assertEquals(listOf("busy-first-clip"), spoken.toList())
        }
        assertEquals(1, offered.get())
    }

    @Test fun scopedWatchStopAfterTypedAcceptanceTransfersWithoutStartingPlayer() {
        shadowOf(app).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
        app.laterConsent.enabled = true
        connectedWatch({})
        val channel = mockk<ChannelClient.Channel>()
        val channels = mockk<ChannelClient>()
        every { channels.openChannel(any(), any()) } returns Tasks.forResult(channel)
        every { channels.close(channel) } returns Tasks.forResult<Void>(null)
        val transferred = java.util.concurrent.atomic.AtomicReference<com.rumi.hermesvoice.core.watchlink.PlayRequest?>()
        every { channels.getOutputStream(channel) } returns Tasks.forResult<java.io.OutputStream>(object : java.io.ByteArrayOutputStream() {
            override fun close() {
                transferred.set(com.rumi.hermesvoice.core.watchlink.PlayRequest.fromFrame(com.rumi.hermesvoice.core.watchlink.LinkFrame.decode(toByteArray())))
            }
        })
        every { Wearable.getChannelClient(any<Context>()) } returns channels
        val messages = Wearable.getMessageClient(app as Context)
        val stops = java.util.concurrent.atomic.AtomicInteger()
        every { messages.sendMessage(any(), any(), any()) } answers {
            if (secondArg<String>() == com.rumi.hermesvoice.core.watchlink.WatchLinkPaths.STOP) {
                val stop = requireNotNull(com.rumi.hermesvoice.core.watchlink.TurnStateMessage.decode(thirdArg()))
                val request = requireNotNull(transferred.get())
                assertEquals(request.turnId, stop.turnId)
                assertEquals(request.proactiveBodyScope, stop.proactiveBodyScope)
                assertEquals(request.proactiveGeneration, stop.proactiveGeneration)
                stops.incrementAndGet()
                app.wiring().core.watchAcks.onPlayedMessage("unreachable-watch", com.rumi.hermesvoice.core.watchlink.PlayedAck(
                    request.turnId, request.sequence, false, "stopped", noEffect = true).encode())
            }
            Tasks.forResult(1)
        }
        begin(watch)
        foreign("stop while Watch prepares", "stopped-before-start")
        assertTrue(await { transferred.get() != null })
        typedPhone(); app.live.inputModeChanged()
        assertTrue(await(15_000) { "stop while Watch prepares" in shown() })
        assertEquals(1, stops.get())
    }

    @Test fun scopedStalledWriteReleasesOrdinaryDelayedRow() = stalledTransfer(false)
    @Test fun scopedStalledCloseReleasesOrdinaryDelayedRow() = stalledTransfer(true)

    private fun stalledTransfer(stallClose: Boolean) {
        app.laterConsent.enabled = true
        connectedWatch({})
        val channel = mockk<ChannelClient.Channel>()
        val channels = mockk<ChannelClient>()
        every { channels.openChannel(any(), any()) } returns Tasks.forResult(channel)
        val entered = java.util.concurrent.CountDownLatch(1)
        val transportClosed = java.util.concurrent.CountDownLatch(1)
        val blocked = java.util.concurrent.CountDownLatch(1)
        val closeCompletion = com.google.android.gms.tasks.TaskCompletionSource<Void>()
        every { channels.close(channel) } answers {
            transportClosed.countDown()
            // Even a platform close Task that never completes cannot hold the scheduler.
            closeCompletion.task
        }
        every { channels.getOutputStream(channel) } returns Tasks.forResult<java.io.OutputStream>(object : java.io.OutputStream() {
            private fun stall() {
                entered.countDown()
                blocked.await(30, java.util.concurrent.TimeUnit.SECONDS)
            }
            override fun write(value: Int) { if (!stallClose) stall() }
            override fun write(bytes: ByteArray) { if (!stallClose) stall() }
            override fun close() { if (stallClose) stall() }
        })
        every { Wearable.getChannelClient(any<Context>()) } returns channels
        val core = app.wiring().core
        val spoken = java.util.concurrent.ConcurrentLinkedQueue<String>()
        app.outputHandoff.installed(core.orchestrator.playbackRoute, core.watchAcks,
            com.rumi.hermesvoice.core.voice.PlaybackSink { _, cue -> spoken += cue.text })
        app.outputHandoff.voiceActivated(VoiceOrigin.PHONE, null, com.rumi.hermesvoice.core.voice.OutputActivation.TURN, app.bodyScope())
        settle()
        try {
            begin(watch)
            foreign("stalled scoped clip", "stalled")
            assertTrue(await { entered.count == 0L })
            val session = conversation("ordinary")
            val key = com.rumi.hermesvoice.phone.live.LiveDebtKey(app.bodyScope()!!, session, VoiceOrigin.PHONE, null)
            app.live.follow.bind(key, runBlocking { core.sessions.history(session, 30) }, app.live.clockNow(), attached = false)
            app.live.follow.workBegun(key, com.rumi.hermesvoice.phone.live.LiveWork("ordinary", "ordinary", "old-call", false), app.live.clockNow(), attached = false)
            app.live.follow.workAccepted("ordinary")
            fake.injectFinalRow(session, "ordinary delayed after stall", 1_800_000_000.0, "ordinary-stall")
            val row = runBlocking { core.sessions.history(session, 30).messages }.single { it.messageUid == "ordinary-stall" }
            app.live.follow.workResult("ordinary", row.rowId, projectedHere = false)
            assertTrue(spoken.isEmpty())
            assertTrue(await(18_000) { transportClosed.count == 0L && "ordinary delayed after stall" in spoken })
            assertEquals(1L, blocked.count)
            assertEquals(listOf("ordinary delayed after stall"), spoken.toList())
        } finally { blocked.countDown(); closeCompletion.setResult(null) }
    }

    @Test fun newWindowKeepsBackpressuredCutoffEntries() {
        shadowOf(app).denyPermissions(Manifest.permission.POST_NOTIFICATIONS)
        val now = app.proactiveFollow.wallNow()
        var clock = now
        app.proactiveFollow.wallNow = { clock }
        begin(phone)
        repeat(129) { foreign("cutoff-$it", "cutoff-$it") }
        clock = now + app.settings.laterReplyWindowMillis + 1
        assertTrue(await(30_000) { count("proactive_failure reason=pending_overflow") > 0 })
        val generation = app.proactiveFollow.windowGeneration
        typedPhone()
        assertTrue(await { app.proactiveFollow.active })
        assertEquals(generation, app.proactiveFollow.windowGeneration)
        shadowOf(app).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
        assertTrue(await(15_000) { count("proactive_reservation ") == 129 })
    }

    @Test fun phoneReservationMovesToWatchBeforeFirstOffer() {
        shadowOf(app).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
        begin(phone)
        app.proactiveFollow.diagnosticObserver = { record ->
            if (record.startsWith("proactive_reservation ")) app.replyInput.voiceAccepted(app.bodyScope()!!, watch)
        }
        foreign("watch only", "watch")
        assertTrue(await { ShadowLog.getLogsForTag("HermesProactive").any { it.msg.contains("device=watch") && it.msg.contains("outcome=unavailable") } })
        assertTrue(shown().isEmpty())
    }

    @Test fun busyManualCallDoesNotBlockCollectionAndExpiryFallsBackForBoth() {
        shadowOf(app).grantPermissions(Manifest.permission.POST_NOTIFICATIONS, Manifest.permission.RECORD_AUDIO)
        app.settings.saveWatchSettings(WatchSettings(phoneLiveEnabled = true, watchLiveEnabled = false))
        app.settings.laterReplyWindowMinutes = 1
        app.live.transportFactory = {
            object : com.rumi.hermesvoice.phone.live.LiveTransport {
                override suspend fun connect(history: org.json.JSONArray, event: (String) -> Unit) {
                    event("""{"type":"session.started","session":{"id":"provider"}}""")
                }
                override fun send(json: String) = true
                override fun mute(muted: Boolean) {}
                override fun output(enabled: Boolean) {}
                override fun silence() {}
                override fun close() {}
            }
        }
        app.live.routeFactory = {
            object : com.rumi.hermesvoice.phone.live.LiveRoute {
                override fun open() = true
                override fun valid() = true
                override fun close() {}
            }
        }
        app.live.admission = { app.live.admitted(it) }
        assertTrue(app.live.start())
        assertTrue(await { app.live.state.value.ready })
        val now = app.proactiveFollow.wallNow()
        var clock = now
        app.proactiveFollow.wallNow = { clock }
        begin(phone)
        clock += app.settings.laterReplyWindowMillis - 3_000
        foreign("first", "first")
        assertTrue(await { count("proactive_reservation ") == 1 })
        foreign("second", "second")
        clock = now + app.settings.laterReplyWindowMillis + 1
        assertTrue(await { count("proactive_reservation ") == 2 })
        assertTrue(await { shown().toSet() == setOf("first", "second") })
        assertTrue(app.live.active)
        assertFalse(app.live.automaticCall)
        app.live.end()
    }

    @Test fun routerSourceLossDuringPreparationPreventsFirstOffer() {
        app.laterConsent.enabled = true
        val preparing = kotlinx.coroutines.CompletableDeferred<Unit>()
        val continueOffer = kotlinx.coroutines.CompletableDeferred<Unit>()
        val spoken = java.util.concurrent.ConcurrentLinkedQueue<String>()
        val core = app.wiring().core
        val sink = object : com.rumi.hermesvoice.core.voice.PlaybackSink {
            override suspend fun play(audio: com.rumi.hermesvoice.core.SpokenAudio, cue: com.rumi.hermesvoice.core.voice.PlaybackCue) {
                preparing.complete(Unit)
                continueOffer.await()
                if (cue.beforeOffer?.invoke() == true) spoken += cue.text
                else throw com.rumi.hermesvoice.core.HermesPlaybackException("revoked")
            }
            override suspend fun playConfirmed(audio: com.rumi.hermesvoice.core.SpokenAudio,
                cue: com.rumi.hermesvoice.core.voice.PlaybackCue, finished: () -> Unit) {
                play(audio, cue); finished()
            }
        }
        app.outputHandoff.installed(core.orchestrator.playbackRoute, core.watchAcks, sink)
        begin(phone)
        foreign("source-lost", "source-lost")
        assertTrue(await { preparing.isCompleted })
        fake.rows.getValue(router).createdSource = "foreign"
        // The synchronous handoff authorization expires; a subsequent fresh source read also refuses.
        idle(16_000)
        continueOffer.complete(Unit)
        assertTrue(await { count("proactive_failure reason=ownership") > 0 })
        assertTrue(spoken.isEmpty())
    }

    @Test fun typedAcceptanceDuringSpeakerPreparationRevokesFirstAcousticOffer() {
        shadowOf(app).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
        app.laterConsent.enabled = true
        val preparing = kotlinx.coroutines.CompletableDeferred<Unit>()
        val finishPreparation = kotlinx.coroutines.CompletableDeferred<Unit>()
        val spoken = java.util.concurrent.ConcurrentLinkedQueue<String>()
        val core = app.wiring().core
        val sink = object : com.rumi.hermesvoice.core.voice.PlaybackSink {
            override suspend fun play(audio: com.rumi.hermesvoice.core.SpokenAudio, cue: com.rumi.hermesvoice.core.voice.PlaybackCue) =
                playConfirmed(audio, cue) {}
            override suspend fun playConfirmed(audio: com.rumi.hermesvoice.core.SpokenAudio,
                cue: com.rumi.hermesvoice.core.voice.PlaybackCue, finished: () -> Unit) {
                preparing.complete(Unit)
                finishPreparation.await()
                if (cue.beforeOffer?.invoke() != true) throw com.rumi.hermesvoice.core.HermesPlaybackException("audio offer revoked")
                spoken += cue.text
                finished()
            }
        }
        app.outputHandoff.installed(core.orchestrator.playbackRoute, core.watchAcks, sink)
        begin(phone)
        foreign("saved quietly", "quiet")
        assertTrue(await { preparing.isCompleted })
        val ns = app.bodyScope()!!
        val typed = app.replyInput.beginTyped(ns)
        app.replyInput.acceptedTyped(ns, typed, phone)
        finishPreparation.complete(Unit)
        assertTrue(await { "saved quietly" in shown() })
        assertTrue(spoken.isEmpty())
        assertEquals(0, ShadowLog.getLogsForTag("HermesProactive").count { it.msg.contains("mode=tts outcome=started") })
    }
}
