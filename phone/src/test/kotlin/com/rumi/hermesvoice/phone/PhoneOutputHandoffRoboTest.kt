package com.rumi.hermesvoice.phone

import android.Manifest
import android.app.NotificationManager
import android.os.Looper
import com.google.android.gms.tasks.Tasks
import com.google.android.gms.wearable.DataItem
import com.google.android.gms.wearable.ChannelClient
import com.google.android.gms.wearable.Wearable
import com.rumi.hermesvoice.core.FakeHermesDashboard
import com.rumi.hermesvoice.core.ChatSendResult
import com.rumi.hermesvoice.core.chat.DispatchedSend
import com.rumi.hermesvoice.core.chat.PendingSend
import com.rumi.hermesvoice.core.headset.outputKey
import com.rumi.hermesvoice.core.net.OutgoingAttachment
import com.rumi.hermesvoice.core.sessions.AppSources
import com.rumi.hermesvoice.core.FakeDevices
import com.rumi.hermesvoice.core.Gear
import com.rumi.hermesvoice.core.SpokenRole
import com.rumi.hermesvoice.core.VoiceOrigin
import com.rumi.hermesvoice.core.headset.HeadsetPolicy
import com.rumi.hermesvoice.core.headset.HeadsetText
import com.rumi.hermesvoice.core.headset.VoiceOutput
import com.rumi.hermesvoice.core.live.LiveDialect
import com.rumi.hermesvoice.core.net.AcceptedKind
import com.rumi.hermesvoice.core.net.AcceptedTurn
import com.rumi.hermesvoice.core.net.LiveTurnOutcome
import com.rumi.hermesvoice.core.net.TurnAcceptance
import com.rumi.hermesvoice.core.settings.WatchSettings
import com.rumi.hermesvoice.core.voice.*
import com.rumi.hermesvoice.core.watchlink.LinkFrame
import com.rumi.hermesvoice.core.watchlink.PlayRequest
import com.rumi.hermesvoice.core.watchlink.PlayedAck
import com.rumi.hermesvoice.core.watchlink.WatchLinkPaths
import com.rumi.hermesvoice.phone.live.*
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.*
import org.junit.Assert.*
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowLog
import java.io.ByteArrayOutputStream
import java.io.OutputStream
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.atomic.AtomicInteger

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class PhoneOutputHandoffRoboTest : PhoneRoboBase() {
    private val phone = VoiceOrigin.PHONE
    private val watch = VoiceOrigin.WATCH
    private val node = "watch-node"
    private val media = mutableListOf<Media>()
    private val played = ConcurrentLinkedQueue<PlaybackCue>()

    private var ackWatch = true
    private var ackPhone = true
    private var speakReports = true
    private var providerDialect = LiveDialect.PUBLIC
    private var refuseNextPhoneSetup = false

    private class Media(val device: VoiceOrigin, val ack: Boolean = true,
                        val speakReports: Boolean = true, override val dialect: LiveDialect = LiveDialect.PUBLIC,
                        val refuseSetup: Boolean = false) : LiveTransport {
        private lateinit var event: (String) -> Unit
        lateinit var startupHistory: JSONArray
            private set
        private var mic: ((Boolean) -> Unit)? = null
        private var activity: ((Boolean) -> Unit)? = null
        override fun observeActivity(listener: (Boolean) -> Unit) { activity = listener }
        val packets = ConcurrentLinkedQueue<JSONObject>()
        override fun observeMicrophone(listener: (Boolean) -> Unit) { mic = listener }
        override suspend fun connect(history: JSONArray, event: (String) -> Unit) {
            this.event = event
            startupHistory = history
            if (refuseSetup) {
                event("""{"type":"error"}""")
                return
            }
            mic?.invoke(true)
            event("""{"type":"session.started","session":{"id":"synthetic"}}""")
        }
        override fun send(json: String): Boolean {
            val data = JSONObject(json)
            packets += data
            val type = data.optString("type")
            if (ack && type.endsWith(".append")) {
                acknowledge(data)
                if (speakReports) speakTestReport(data, event)
            }
            return true
        }
        override fun mute(muted: Boolean) {}
        override fun output(enabled: Boolean) {}
        override fun silence() { mic?.invoke(false) }
        override fun close() {}
        var appendStartMs = 0L
        fun acknowledge(data: JSONObject) {
            val type = data.getString("type")
            event(JSONObject().put("type", "${type.removeSuffix(".append")}.appended")
                .put("event_id", "ack-${data.optString("event_id")}").put("client_event_id", data.optString("event_id"))
                .put("start_ms", appendStartMs).put("end_ms", appendStartMs + 1).toString())
        }
        fun model(text: String, startMs: Long = 10L, newTurn: Boolean = false, endMs: Long = startMs + 10) {
            val id = java.util.UUID.randomUUID().toString()
            if (newTurn && dialect == LiveDialect.FRAMELESS) event(JSONObject().put("type", "turn.created")
                .put("turn", JSONObject().put("id", id).put("role", "assistant")).toString())
            val output = if (dialect == LiveDialect.FRAMELESS)
                JSONObject().put("type", "turn.done").put("turn", JSONObject().put("id", id).put("role", "assistant").put("transcript", text))
            else JSONObject().put("type", "session.output_transcript.delta").put("event_id", id).put("delta", text)
            event(output.put("start_ms", startMs).put("end_ms", endMs).toString())
        }
        fun inputTranscript(text: String, startMs: Long = 21, endMs: Long = startMs + 9) {
            event(JSONObject().put("type", "session.input_transcript.delta").put("event_id", java.util.UUID.randomUUID().toString())
                .put("delta", text).put("start_ms", startMs).put("end_ms", endMs).toString())
        }
        fun providerClosed() { event("""{"type":"session.closed"}""") }
        fun framelessDelta(text: String) {
            event(JSONObject().put("type", "output_transcript.added").put("item", JSONObject().put("text", text)).toString())
        }
        fun outputActivity() { activity?.invoke(false) }
        private fun content(packet: JSONObject) = if (dialect == LiveDialect.FRAMELESS)
            packet.optJSONArray("content")?.optJSONObject(0)?.optString("text").orEmpty()
        else packet.optString("content")
        fun reportPackets(text: String) = packets.filter {
            (it.optString("type") == "session.commentary.append" || it.optString("channel") == "speakable") && content(it).contains(text)
        }
        fun stimuli() = packets.filter { content(it).contains("Read the following exactly") }
        fun told(text: String) = packets.count { it.optString("type") == "session.commentary.append" && it.optString("content").contains(text) }
        fun requestWork(text: String) {
            event(JSONObject().put("type", "session.input_transcript.delta").put("event_id", "test-transcript")
                .put("delta", text).put("start_ms", 0).put("end_ms", 100).toString())
            event(JSONObject().put("type", "session.delegation.created").put("event_id", "test-delegation")
                .put("offset_ms", 101).put("delegation", JSONObject().put("id", "pending-route")
                    .put("type", "delegation").put("target", "client")).toString())
        }
    }

    @Before fun setUp() {
        baseSetUp()
        ShadowLog.clear()
        shadowOf(app).grantPermissions(Manifest.permission.RECORD_AUDIO, Manifest.permission.POST_NOTIFICATIONS)
        wire(app.live)
    }

    private fun wire(controller: PhoneLiveVoiceController) {
        controller.transportFactory = {
            Media(phone, ackPhone, speakReports, providerDialect, refuseNextPhoneSetup).also {
                refuseNextPhoneSetup = false
                media += it
            }
        }
        controller.watchTransportFactory = { _, _ -> Media(watch, ackWatch, speakReports, providerDialect).also { media += it } }
        val route = { object : LiveRoute { override fun open() = true; override fun valid() = true; override fun close() {} } }
        controller.routeFactory = { route() }
        controller.watchRouteFactory = route
        controller.admission = { controller.admitted(it) }
    }

    @After fun tearDown() { app.live.end(); settle(); baseTearDown() }

    private fun modes(phoneLive: Boolean = false, watchLive: Boolean = false, consent: Boolean = true) {
        app.laterConsent.enabled = consent
        app.settings.saveWatchSettings(WatchSettings(phoneLiveEnabled = phoneLive, watchLiveEnabled = watchLive))
        app.live.settingsChanged()
    }

    private fun launchTurn(session: String, device: VoiceOrigin, id: String, answer: String, uid: String? = null,
                           listener: VoiceTurnListener? = null, sink: PlaybackSink = PlaybackSink { _, cue -> played += cue },
                           interims: List<String> = emptyList()): CompletableDeferred<VoiceTurnOutcome> {
        fake.scripts[session] = { interims.map { FakeHermesDashboard.interim(it) } +
            ("message.complete" to JSONObject().put("status", "complete").put("text", answer).put("message_uid",uid)) }
        val done = CompletableDeferred<VoiceTurnOutcome>()
        val core = app.wiring().core
        app.appScope.launch {
            done.complete(core.orchestrator.run(VoiceTurnRequest(id, device, ByteArray(0), "", sink,
                listener = listener, recognizedText = "A new request", originNodeId = if (device == watch) node else "", routing = TurnRouting.Direct(session))))
        }
        return done
    }

    private fun turn(session: String, device: VoiceOrigin) {
        val done = launchTurn(session,device,"new-turn","New answer")
        assertTrue(await { done.isCompleted })
        assertEquals(device, app.outputHandoff.current()?.device)
    }

    private fun debt(session: String, device: VoiceOrigin): LiveDebtKey {
        if (device == watch) assertTrue(startWatchLive(node))
        else { assertTrue(app.live.start()); assertTrue(await { app.live.state.value.ready }) }
        app.live.bindSession(session)
        assertTrue(await { app.live.state.value.boundSessionId == session })
        val key = LiveDebtKey(app.bodyScope()!!, session, device, node.takeIf { device == watch })
        app.live.follow.workBegun(key, LiveWork("work", "earlier", app.live.callIdentity(), false), app.live.clockNow(), attached = true)
        app.live.follow.workAccepted("work")
        app.live.end(kind = "hangup")
        return key
    }

    private fun answer(key: LiveDebtKey, text: String = "Earlier result", uid: String = "earlier-result") {
        val session = key.session!!
        fake.injectFinalRow(session, text, 1_800_000_000.0, uid)
        val page = kotlinx.coroutines.runBlocking { app.wiring().core.sessions.history(session) }
        app.live.onSessionMessages(key.scope, page)
    }

    private fun later(session: String, text: String, uid: String) {
        fake.pushLaterTurn(session, "message.complete" to JSONObject().put("status", "complete").put("text", text).put("message_uid", uid))
    }

    private fun scopedRequest(device: VoiceOrigin = phone): VoiceTurnRequest {
        val request = VoiceTurnRequest("reply-fixture", device, ByteArray(0), "audio/wav", PlaybackSink { _, _ -> },
            originNodeId = if (device == watch) node else "")
        runBlocking { app.wiring().core.orchestrator.run(request) }
        assertEquals(app.bodyScope(), request.namespace)
        return request
    }

    private fun liveAlerts() = app.getSystemService(NotificationManager::class.java).activeNotifications
        .filter { it.id == ReplyAlertNotifier.LIVE_NOTICE_ID && it.tag?.endsWith("#proactive") != true }.map { it.tag }.toSet()

    private fun assertSettledAsText(key: LiveDebtKey) {
        val row = runBlocking { app.wiring().core.sessions.history(requireNotNull(key.session)) }
            .messages.single { it.messageUid == "earlier-result" }
        assertEquals("Earlier result", row.text)
        assertTrue(await {
            val raw = app.localStore.getString("live_returns_v1").orEmpty()
            val leases = if (raw.isEmpty()) JSONArray() else JSONObject(raw).getJSONArray("leases")
            (0 until leases.length()).map { leases.getJSONObject(it) }.any { lease ->
                val suppressed = lease.getJSONArray("suppressed_rows")
                lease.optString("session") == key.session && (0 until suppressed.length()).any { suppressed.getLong(it) == row.rowId }
            }
        })
        assertFalse(app.live.state.value.status.contains("saved", ignoreCase = true))
        assertTrue(liveAlerts().isEmpty())
        assertTrue(app.live.follow.rowsOwed(key).isEmpty())
        assertFalse(app.outputHandoff.told(reportIdentity(key)))
    }

    private fun assertNoLiveOutput() {
        assertFalse(app.live.active)
        assertTrue(media.isEmpty())
        assertFalse(app.live.follow.armed())
        assertFalse(ShadowLog.getLogsForTag("HermesVoicePhoneLive").any { it.msg.startsWith("start admitted to setup") })
        assertFalse(ShadowLog.getLogsForTag("HermesVoiceHandoff").any {
            it.msg.startsWith("followup_target ") && " mode=live " in it.msg
        })
    }

    private fun connectedEarphones(devices: FakeDevices = FakeDevices(listOf(Gear.speaker, Gear.a2dp))) {
        val policy = HeadsetPolicy({ app.settings.useHeadset }, devices) { app.settings.voiceOutput }
        val field = PhoneApp::class.java.getDeclaredField("headset\$delegate")
        field.isAccessible = true
        field.set(app, lazyOf(policy))
    }

    @Test fun requestNoticesStayQuietWithTheSwitchOnOrWithAPrivatePlaybackDevice() {
        val devices = FakeDevices()
        connectedEarphones(devices)
        val manager = app.getSystemService(NotificationManager::class.java)
        fun channel(tag: String): String {
            app.finalRecovery.requestNotice(tag, ReplyAlertNotifier.NOT_SUBMITTED)
            return manager.activeNotifications.single { it.tag == "request-$tag" }.notification.channelId
        }
        app.settings.useHeadset = false
        assertEquals(com.rumi.hermesvoice.core.notify.ReplyAlertContent.CHANNEL_ID, channel("off"))
        app.settings.useHeadset = true
        assertEquals(com.rumi.hermesvoice.core.notify.ReplyAlertContent.QUIET_CHANNEL_ID, channel("on"))
        app.settings.useHeadset = false
        devices.connect(Gear.a2dp)
        assertEquals(com.rumi.hermesvoice.core.notify.ReplyAlertContent.CHANNEL_ID, channel("unused"))
        app.settings.voiceOutput = VoiceOutput.Headset
        assertEquals(com.rumi.hermesvoice.core.notify.ReplyAlertContent.QUIET_CHANNEL_ID, channel("external"))
    }

    @Test fun phoneOutputKeepsPhoneLiveOnTheSpeakerWithUseHeadsetOn() {
        connectedEarphones()
        app.settings.useHeadset = true
        modes(phoneLive = true, watchLive = true)
        PhoneViewModel(app).setVoiceOutput(VoiceOutput.Phone)
        assertEquals(Gear.a2dp, app.headset.output())
        assertNull(app.headset.route().privateEndpoint)
        assertFalse(app.live.start(watch, node))
        assertTrue(app.live.start())
        assertTrue(await { app.live.state.value.ready })
        assertEquals(phone, media.single().device)
    }

    @Test fun watchLiveUsesThePrivatePathForEarphonesAndDirectMediaForWatch() {
        connectedEarphones()
        modes(phoneLive = true, watchLive = true)
        val model = PhoneViewModel(app)
        model.setVoiceOutput(VoiceOutput.Headset)
        assertEquals(Gear.a2dp, app.headset.route().privateEndpoint)
        assertTrue(startWatchLive(node))
        assertFalse(app.liveWatch.directPlanned())
        model.setVoiceOutput(VoiceOutput.Watch)
        assertFalse(app.live.active)
        assertFalse(app.live.start())
        assertTrue(startWatchLive(node))
        assertTrue(app.liveWatch.directPlanned())
        model.setVoiceOutput(VoiceOutput.None)
        assertFalse(app.live.active)
    }

    @Test fun missingExternalOutputRefusesBothLiveOriginsBeforeMedia() {
        modes(phoneLive = true, watchLive = true)
        val model = PhoneViewModel(app)
        model.setVoiceOutput(VoiceOutput.Headset)
        assertEquals(HeadsetText.LIVE_MISSING, app.manualCapture.toggle())
        assertFalse(app.live.start(watch, node))
        assertEquals(HeadsetText.LIVE_MISSING, app.live.state.value.status)
        assertTrue(media.isEmpty())
        assertFalse(app.live.active)
        assertFalse(app.liveWatch.directPlanned())
    }

    @Test fun talkUsesTheOrdinaryRecorderWhenTheOutputDisablesPhoneLive() {
        modes(phoneLive = true, watchLive = true)
        val model = PhoneViewModel(app)
        shadowOf(app).denyPermissions(Manifest.permission.RECORD_AUDIO)
        for (choice in listOf(VoiceOutput.Watch, VoiceOutput.None)) {
            model.setVoiceOutput(choice)
            app.manualCapture.toggle()
            assertEquals(ManualPhase.REFUSED, app.manualCapture.state.value.phase)
            assertEquals(com.rumi.hermesvoice.core.headset.HeadsetMediaText.PERMISSION, app.manualCapture.state.value.failure)
            assertFalse(app.live.active)
            assertTrue(media.isEmpty())
        }
    }

    @Test fun changingOutputToNoneEndsActiveMediaAndKeepsStoredLivePreferences() {
        modes(phoneLive = true, watchLive = true)
        val model = PhoneViewModel(app)
        assertTrue(app.live.start())
        assertTrue(await { app.live.state.value.ready })
        model.setVoiceOutput(VoiceOutput.None)
        assertFalse(app.live.active)
        assertTrue(app.settings.watchSettings().phoneLiveEnabled)
        assertTrue(app.settings.watchSettings().watchLiveEnabled)
        assertFalse(app.live.residentWanted())
    }

    @Test fun explicitWatchUsesOnlyCurrentlyReachableCapabilityNodesAndPrefersThePreviousWatch() {
        app.wiring()
        val handoff = app.outputHandoff
        handoff.reachableNodes = { listOf("second") }
        fun selected() = runBlocking { (handoff.reachableWatch()?.sink as? com.rumi.hermesvoice.core.watchlink.WatchPlaybackSink)?.nodeId }
        assertEquals("second", selected())
        handoff.reachableNodes = { listOf("first", "second") }
        assertEquals("second", selected())
        handoff.reachableNodes = { emptyList() }
        assertNull(selected())
    }

    @Test fun phoneTurnPlaysItsOwnReplyWithPhoneLiveOn() {
        modes(phoneLive = true, consent = false)
        app.settings.playFirstResponse = true
        app.settings.playMiddleResponses = true
        val session = conversation("phone-turn-live-on")
        val done = launchTurn(session, phone, "phone-own-final", "Own answer", "phone-own-answer",
            interims = listOf("Working on it", "Checking one more detail"))
        assertTrue(await { done.isCompleted })
        settle()
        assertEquals(OutputOwner(phone), app.outputHandoff.current())
        val replies = played.filter { it.role != SpokenRole.ACK }
        assertEquals(listOf(SpokenRole.FIRST, SpokenRole.MIDDLE, SpokenRole.FINAL), replies.map { it.role })
        assertTrue(replies.all { it.device == phone && !it.later })
        assertEquals("Own answer", replies.last().text)
        assertNoLiveOutput()
    }

    @Test fun watchTurnPlaysItsOwnFinalWithWatchLiveOn() {
        modes(watchLive = true, consent = false)
        val session = conversation("watch-turn-live-on")
        val done = launchTurn(session, watch, "watch-own-final", "Own answer", "watch-own-answer")
        assertTrue(await { done.isCompleted })
        settle()
        val owner = requireNotNull(app.outputHandoff.current())
        assertEquals(watch, owner.device)
        assertTrue(owner.matches(node))
        val final = played.single { it.role == SpokenRole.FINAL }
        assertEquals(watch, final.device)
        assertEquals("Own answer", final.text)
        assertFalse(final.later)
        assertNoLiveOutput()
    }

    @Test fun consentOffLeavesSameDeviceLaterRepliesSilent() {
        modes(phoneLive = true, consent = false)
        val session = conversation("turn")
        val reports = AtomicInteger()
        val listener = object : VoiceTurnListener {
            override fun onLaterReply(turnId: String, played: Boolean, detail: String) { reports.incrementAndGet() }
            override fun onLaterFollowEnded(turnId: String, reason: String) { reports.incrementAndGet() }
        }
        val done = launchTurn(session, phone, "silent-follow", "Own answer", listener = listener)
        assertTrue(await { done.isCompleted })
        settle()
        val manager = app.getSystemService(NotificationManager::class.java)
        val alerts = manager.activeNotifications.map { it.key }.toSet()
        val status = app.laterReplies.value
        later(session, "Silent later answer", "silent-later")
        settle()
        app.wiring().core.orchestrator.stopFollowing()
        settle()
        assertEquals(0, reports.get())
        assertEquals(status, app.laterReplies.value)
        assertEquals(alerts, manager.activeNotifications.map { it.key }.toSet())
        assertNoLiveOutput()
        assertTrue(app.wiring().core.orchestrator.unplayedReplies.value.isEmpty())
        assertTrue(played.any { it.text == "Own answer" && it.role == SpokenRole.FINAL })
        assertFalse(played.any { it.later })
    }

    @Test fun disablingLaterRepliesStopsLiveAndTurnFollowing() {
        modes(watchLive = true)
        val session = conversation("turn")
        val ended = CompletableDeferred<String>()
        val listener = object : VoiceTurnListener {
            override fun onLaterFollowEnded(turnId: String, reason: String) { ended.complete(reason) }
        }
        val done = launchTurn(session, phone, "follow-until-off", "Own answer", listener = listener)
        assertTrue(await { done.isCompleted })
        assertTrue(startWatchLive(node))
        PhoneViewModel(app).setSpeakLaterReplies(false)
        assertTrue(await { ended.isCompleted && !app.live.active })
        assertEquals("hangup", app.live.state.value.endReason)
        later(session, "After Stop", "after-stop")
        settle()
        assertEquals(1, media.size)
        assertFalse(played.any { it.text == "After Stop" })
    }

    private fun typedInput() {
        val scope = app.bodyScope()!!
        app.replyInput.acceptedTyped(scope, requireNotNull(app.replyInput.beginTyped(scope)), OutputOwner(phone))
        app.live.inputModeChanged()
    }

    @Test fun defaultTypedAdmissionSilencesSameDeviceFinalAndLaterEvenAfterAnotherVoice() {
        modes(phoneLive = true)
        val session = conversation("turn")
        fake.turnBehavior = { if (it == session) "hold" else "start_first" }
        val done = launchTurn(session, phone, "turn-during-typed", "Own final")
        assertTrue(await { fake.heldTurns.containsKey(session) })
        typedInput()
        assertTrue(app.replyInput.state().text)
        val before = fake.speakRequests.get()
        fake.finishHeldTurn(session)
        assertTrue(await { done.isCompleted })
        later(session, "Same device later", "same-device-later")
        settle()
        assertEquals(before, fake.speakRequests.get())
        turn(conversation("next"), phone)
        later(session, "Old subscription", "stale")
        settle()
        assertEquals(listOf("New answer"), played.filter { it.role == SpokenRole.FINAL }.map { it.text })
        assertNoLiveOutput()
    }

    @Test fun storageFailureAloneLeavesAnOwnVoiceAnswerPlayable() = runBlocking {
        modes()
        val request = scopedRequest()
        val session = conversation("own")
        val handoff = app.outputHandoff
        handoff.voiceActivated(phone, null, OutputActivation.TURN, request.namespace)
        handoff.submitted(request)
        val input = app.replyInput
        SessionReplyInput::class.java.getDeclaredField("safe").apply { isAccessible = true }.setBoolean(input, false)
        assertFalse(input.state().playable)
        val reply = AutomaticReply(request, session, null, "", SpokenRole.FINAL, 1, "Own answer",
            app.live.clockNow() + 2_000, false)
        val result = handoff.deliver(reply) { moved, current, confirmed ->
            assertFalse(moved)
            assertTrue(current())
            confirmed()
            true
        }
        assertEquals(AutomaticReplyResult.PLAYED, result)
    }

    @Test fun pendingTypedSubmitHoldsOwnAnswerUntilProvenNotSent() {
        modes()
        val session = conversation("held")
        fake.turnBehavior = { "hold" }
        val done = launchTurn(session, phone, "held", "Released")
        assertTrue(await { fake.heldTurns.containsKey(session) })
        val scope = app.bodyScope()!!
        val token = app.replyInput.beginTyped(scope)
        app.live.inputModeChanged()
        fake.finishHeldTurn(session)
        settle()
        assertFalse(done.isCompleted)
        assertFalse(played.any { it.role == SpokenRole.FINAL })
        app.replyInput.finishedTyped(scope, token, ChatSendResult.Failed("refused"))
        app.live.inputModeChanged()
        assertTrue(await { done.isCompleted })
        assertEquals(1, played.count { it.text == "Released" })
    }

    private fun recordingOutputs(): ConcurrentLinkedQueue<PlayRequest> {
        connectedEarphones()
        val core = app.wiring().core
        val sink = PlaybackSink { _, cue -> played += cue }
        VoiceTurnOrchestrator::class.java.getDeclaredField("privateSink").apply { isAccessible = true }.set(core.orchestrator, sink)
        app.outputHandoff.installed(core.orchestrator.playbackRoute, core.watchAcks, sink)
        app.outputHandoff.reachableNodes = { listOf(node) }
        val watchClips = ConcurrentLinkedQueue<PlayRequest>()
        val data = Wearable.getDataClient(app)
        val channels = Wearable.getChannelClient(app)
        // The app publishes to the Watch meanwhile: a call between every {} and its answer breaks this thread's recording,
        // so the answers are made first.
        val stored = Tasks.forResult(mockk<DataItem>(relaxed = true))
        val channel = mockk<ChannelClient.Channel>()
        val opened = Tasks.forResult(channel)
        val closed = Tasks.forResult<Void>(null)
        every { data.putDataItem(any()) } returns stored
        every { channels.close(channel) } returns closed
        every { channels.openChannel(node, match { it.startsWith(WatchLinkPaths.PLAY_PREFIX) }) } returns opened
        every { channels.getOutputStream(channel) } answers {
            val output: OutputStream = object : ByteArrayOutputStream() {
                override fun close() {
                    val clip = PlayRequest.fromFrame(LinkFrame.decode(toByteArray()))
                    watchClips += clip
                    core.watchAcks.onPlayedMessage(node, PlayedAck(clip.turnId, clip.sequence, ok = true).encode())
                }
            }
            Tasks.forResult(output)
        }
        return watchClips
    }

    @Test fun realTextSendsUseTheChosenOutputForSharedAnswersAndLaterReplies() {
        val watchClips = recordingOutputs()
        modes(phoneLive = true, watchLive = true, consent = false)
        val wiring = app.wiring()
        app.outputHandoff.voiceActivated(watch, node, OutputActivation.TURN, app.bodyScope())
        for ((index, choice) in listOf(VoiceOutput.Default, VoiceOutput.None, VoiceOutput.Phone, VoiceOutput.Watch,
            VoiceOutput.Headset, VoiceOutput.Device(Gear.a2dp.outputKey())).withIndex()) {
            app.settings.useHeadset = choice == VoiceOutput.Default
            app.settings.voiceOutput = choice
            app.voiceOutputChanged()
            val session = conversation("typed$index")
            val answer = "Shared answer $index"
            val uid = "typed-$index"
            fake.turnBehavior = { if (it == session) "hold" else "start_first" }
            fake.scripts[session] = { listOf("message.complete" to JSONObject().put("status", "complete").put("text", answer).put("message_uid", uid)) }
            val id = app.textSends.ids.incrementAndGet()
            val file = OutgoingAttachment("notes.txt", "text/plain", "shared".toByteArray())
            val send = DispatchedSend(id, session, "question", listOf(file))
            val before = fake.speakRequests.get()
            app.textSends.start(wiring.core.chat, PendingSend(send, 0), app.asyncActionOrigin(wiring))
            assertTrue(await { fake.heldTurns.containsKey(session) && app.textSends.activeSend(id)?.delivered == true })
            val messages = fake.rows.getValue(session).messages
            val user = messages.last { it.optString("role") == "user" }
            user.put("content", "[Sam] " + user.optString("content"))
            fake.finishHeldTurn(session, uid)
            assertTrue(await { id !in app.textSends.activeIds() })
            if (choice.explicit) {
                assertTrue(await { app.outputHandoff.told(app.outputHandoff.identity(app.bodyScope(), session, null, uid)) })
                later(session, "Later $index", "late-$index")
                assertTrue(await { app.outputHandoff.told(app.outputHandoff.identity(app.bodyScope(), session, null, "late-$index")) })
                assertEquals(before + 2, fake.speakRequests.get())
                if (choice == VoiceOutput.Watch) {
                    assertEquals(listOf(false, true), watchClips.map { it.later })
                    assertTrue(played.isEmpty())
                } else {
                    assertEquals(listOf(answer, "Later $index"), played.map { it.text })
                    assertTrue(played.all { it.headset == if (choice == VoiceOutput.Phone) Gear.speaker else Gear.a2dp })
                    assertTrue(watchClips.isEmpty())
                }
            } else {
                settle()
                assertEquals(before, fake.speakRequests.get())
            }
            assertTrue(media.isEmpty())
            played.clear()
            watchClips.clear()
        }
    }

    @Test fun explicitOutputsKeepVoiceFinalAndFollowDuringTypedInputWithSwitchesOff() {
        val watchClips = recordingOutputs()
        modes(consent = false)
        val model = PhoneViewModel(app)
        for ((index, choice) in listOf(VoiceOutput.Phone, VoiceOutput.Watch, VoiceOutput.Headset).withIndex()) {
            app.settings.voiceOutput = choice
            app.voiceOutputChanged()
            val session = conversation("voice$index")
            fake.turnBehavior = { if (it == session) "hold" else "start_first" }
            val done = launchTurn(session, phone, "voice-turn-$index", "Own $index")
            assertTrue(await { fake.heldTurns.containsKey(session) })
            typedInput()
            assertTrue(app.replyInput.state().playable)
            fake.finishHeldTurn(session)
            assertTrue(await { done.isCompleted })
            model.setSpeakLaterReplies(true)
            model.setSpeakLaterReplies(false)
            later(session, "Later $index", "v-late-$index")
            assertTrue(await { app.outputHandoff.told(app.outputHandoff.identity(app.bodyScope(), session, null, "v-late-$index")) })
            if (choice == VoiceOutput.Watch) {
                assertEquals(2, watchClips.count { it.deferrable || it.later })
                assertTrue(played.isEmpty())
            } else {
                val finals = played.filter { it.role == SpokenRole.FINAL }
                assertEquals(listOf("Own $index", "Later $index"), finals.map { it.text })
                assertTrue(finals.all { it.headset == if (choice == VoiceOutput.Phone) Gear.speaker else Gear.a2dp })
                assertTrue(watchClips.isEmpty())
            }
            played.clear()
            watchClips.clear()
        }
    }

    @Test fun typedNewChatClarificationUsesTheChosenDeviceOnce() {
        recordingOutputs()
        app.settings.voiceOutput = VoiceOutput.Phone
        app.voiceOutputChanged()
        fake.sourceScripts[AppSources.ROUTER] = { prompt ->
            val ref = Regex("\"ref\":\"([^\"]+)\"").find(prompt)!!.groupValues[1]
            listOf(FakeHermesDashboard.complete(JSONObject().put("ref", ref).put("action", "clarify")
                .put("question", "Which project?").toString()))
        }
        app.newChatSends.start(app.asyncActionOrigin(app.wiring()), "clarification", app.textSends.ids.incrementAndGet(),
            "Please check", emptyList())
        assertTrue(await { played.isNotEmpty() })
        settle()
        assertEquals("Which project?", played.single().text)
        assertEquals(Gear.speaker, played.single().headset)
    }

    @Test fun typedSendOnTheActiveConversationIsToldOnceByLiveWithoutTts() {
        recordingOutputs()
        app.settings.voiceOutput = VoiceOutput.Phone
        modes(phoneLive = true, consent = false)
        val session = conversation("active")
        assertTrue(app.live.start())
        assertTrue(await { app.live.state.value.ready })
        app.live.bindSession(session)
        assertTrue(await { app.live.state.value.boundSessionId == session })
        val wiring = app.wiring()
        val id = app.textSends.ids.incrementAndGet()
        fake.turnBehavior = { if (it == session) "hold" else "start_first" }
        fake.scripts[session] = { listOf("message.complete" to JSONObject().put("status","complete")
            .put("text", "Typed during the call").put("message_uid", "live-typed")) }
        val send = DispatchedSend(id, session, "question", emptyList())
        app.textSends.start(wiring.core.chat, PendingSend(send, 0), app.asyncActionOrigin(wiring))
        assertTrue(await { fake.heldTurns.containsKey(session) && app.textSends.activeSend(id)?.delivered == true })
        fake.finishHeldTurn(session, "live-typed")
        assertTrue(await { media.single().told("Typed during the call") == 1 && id !in app.textSends.activeIds() })
        app.live.onSessionMessages(app.bodyScope()!!, runBlocking { wiring.core.sessions.history(session) })
        settle()
        assertEquals(1, media.single().told("Typed during the call"))
        app.live.end(kind = "hangup")
        settle()
        assertTrue(played.isEmpty())
        assertEquals(0, fake.speakRequests.get())
    }

    @Test fun typedSendToAnotherConversationWaitsForTheLiveCall() {
        recordingOutputs()
        app.settings.voiceOutput = VoiceOutput.Phone
        modes(phoneLive = true, consent = false)
        val liveSession = conversation("call")
        val session = conversation("different")
        assertTrue(app.live.start())
        assertTrue(await { app.live.state.value.ready })
        app.live.bindSession(liveSession)
        assertTrue(await { app.live.state.value.boundSessionId == liveSession })
        fake.scripts[session] = { listOf(FakeHermesDashboard.complete("Other answer")) }
        val wiring = app.wiring()
        val id = app.textSends.ids.incrementAndGet()
        val send = DispatchedSend(id, session, "question", emptyList())
        app.textSends.start(wiring.core.chat, PendingSend(send, 0), app.asyncActionOrigin(wiring))
        assertTrue(await { id !in app.textSends.activeIds() })
        settle()
        assertTrue(played.isEmpty())
        assertEquals(0, media.single().told("Other answer"))
        app.live.end(kind = "hangup")
        assertTrue(await { played.isNotEmpty() })
        assertEquals("Other answer", played.single().text)
    }

    @Test fun explicitToDefaultRetiresAnOlderVoiceAnswerBeforeVoiceResumes() {
        recordingOutputs()
        app.settings.voiceOutput = VoiceOutput.Phone
        modes()
        val session = conversation("old")
        fake.turnBehavior = { if (it == session) "hold" else "start_first" }
        val done = launchTurn(session, phone, "old-voice", "Retired")
        assertTrue(await { fake.heldTurns.containsKey(session) })
        typedInput()
        app.settings.voiceOutput = VoiceOutput.Default
        app.voiceOutputChanged()
        assertTrue(app.replyInput.state().text)
        turn(conversation("fresh"), phone)
        fake.finishHeldTurn(session)
        assertTrue(await { done.isCompleted })
        assertEquals(listOf("New answer"), played.filter { it.role == SpokenRole.FINAL }.map { it.text })
    }

    @Test fun explicitPhoneReturnsDelegatedResultsAfterHangupWithTypedLast() {
        connectedEarphones()
        app.settings.voiceOutput = VoiceOutput.Phone
        modes(phoneLive = true, consent = false)
        val key = debt(conversation("delegated"), phone)
        typedInput()
        answer(key)
        assertTrue(await { media.size == 2 && media.last().told("Earlier result") == 1 })
        assertEquals(phone, media.last().device)
        assertEquals(0, fake.speakRequests.get())
    }

    @Test fun watchLiveDebtPlaysOnceOnThePhoneInTurnMode() {
        modes(watchLive = true)
        val key = debt(conversation("earlier"), watch)
        turn(conversation("new"), phone)
        answer(key)
        assertTrue(await { played.count { it.text == "Earlier result" && it.device == phone && it.later } == 1 })
        app.live.onForeground(); settle()
        assertEquals(1, played.count { it.text == "Earlier result" })
        assertEquals(1, media.size)
    }

    /** The app is lost while a later reply is being read aloud: after the restart it is text, not read again from its start. */
    @Test fun aLaterReplyCutOffByAProcessLossIsNotReadAgain() {
        modes(watchLive = true)
        val key = debt(conversation("earlier"), watch)
        val lost = CompletableDeferred<Unit>()
        var saved: String? = null
        val done = launchTurn(conversation("new"), phone, "new-turn", "New answer", sink = PlaybackSink { _, cue ->
            played += cue
            if (cue.text == "Earlier result" && saved == null) {
                saved = app.localStore.getString("live_returns_v1")
                lost.await()
                throw com.rumi.hermesvoice.core.HermesPlaybackException("lost")
            }
        })
        assertTrue(await { done.isCompleted })
        answer(key)
        assertTrue(await { saved != null })
        // Free the first process's speaker before its state at the loss is restored: the new one could read it aloud.
        lost.complete(Unit)
        assertTrue(await { app.live.follow.rowsOwed(key).isEmpty() })
        val replacement = PhoneLiveVoiceController(app).also { wire(it) }
        PhoneApp::class.java.getDeclaredField("liveLazy").apply { isAccessible = true }.set(app, lazyOf(replacement))
        app.localStore.putString("live_returns_v1", saved!!)
        replacement.restoreReturns(key.scope)
        app.live.onForeground(); settle()
        assertSettledAsText(key)
        assertEquals(1, played.count { it.text == "Earlier result" })
        assertEquals(1, media.size)
    }

    @Test fun consentOffLeavesWatchWorkAsPhoneTextOnly() {
        modes(watchLive = true, consent = false)
        val key = debt(conversation("earlier"), watch)
        turn(conversation("new"), phone)
        val before = fake.speakRequests.get()
        answer(key)
        assertSettledAsText(key)
        val manager = app.getSystemService(NotificationManager::class.java)
        assertFalse(manager.activeNotifications.any { it.tag?.startsWith("live-") == true })
        assertEquals(before, fake.speakRequests.get())
        assertEquals(1, media.size)
    }

    @Test fun aPendingPhoneFollowWaitsForWatchLiveAndUsesItsOwnSession() {
        modes(watchLive = true, consent = false)
        val session = conversation("turn")
        turn(session, phone)
        assertTrue(startWatchLive(node))
        val before = fake.speakRequests.get()
        fake.pushLaterTurn(session, "message.complete" to JSONObject().put("status","complete")
            .put("text","Phone later").put("message_uid","phone-later"))
        assertTrue(await { app.live.follow.armed() })
        assertEquals(0, media.single().told("Phone later"))
        app.live.end(kind = "hangup")
        assertTrue(await { media.size == 2 && media.last().device == watch && media.last().told("Phone later") == 1 })
        assertTrue(await { app.live.state.value.boundSessionId == session })
        assertEquals(before, fake.speakRequests.get())
    }

    @Test fun anInFlightPhoneFinalIsOwedToTheLastAdmittedWatchCall() {
        modes(watchLive = true)
        val session = conversation("turn")
        fake.turnBehavior = { if(it==session)"hold" else "start_first" }
        val done = launchTurn(session,phone,"held","Held answer","held-answer")
        assertTrue(await { fake.heldTurns.containsKey(session) })
        assertTrue(startWatchLive(node))
        val before = fake.speakRequests.get()
        fake.finishHeldTurn(session,"held-answer")
        assertTrue(await { done.isCompleted && app.live.follow.armed() })
        assertEquals(0,media.single().told("Held answer"))
        app.live.end(kind = "hangup")
        assertTrue(await { media.size == 2 && media.last().device == watch && media.last().told("Held answer") == 1 })
        assertEquals(before,fake.speakRequests.get())
    }

    @Test fun anOwedFinalReturnsToTurnModeOnItsOriginalWatchNode() = returningWatchFinal(false)

    @Test fun defaultTypedInputRetiresAnOwedFinalEvenBackOnItsOriginalWatch() = returningWatchFinal(true)

    private fun returningWatchFinal(typed: Boolean) {
        modes(watchLive = true, consent = false)
        val session = conversation("watch-turn-return")
        fake.turnBehavior = { if (it == session) "hold" else "start_first" }
        val done = launchTurn(session, watch, "return-to-watch", "Watch final", "returning-final")
        assertTrue(await { fake.heldTurns.containsKey(session) })
        val otherNode = "other-watch"
        assertTrue(startWatchLive(otherNode))
        assertTrue(requireNotNull(app.outputHandoff.current()).matches(otherNode))
        fake.finishHeldTurn(session, "returning-final")
        assertTrue(await { done.isCompleted && app.live.follow.armed() })
        assertFalse(played.any { it.role == SpokenRole.FINAL })

        val scope = app.bodyScope()!!
        app.outputHandoff.voiceActivated(watch, node, OutputActivation.TURN, scope, sink = PlaybackSink { _, cue -> played += cue })
        if (typed) typedInput()
        app.live.end(kind = "hangup")
        if (typed) {
            settle()
            assertFalse(played.any { it.role == SpokenRole.FINAL })
            assertEquals(1, media.size)
            return
        }

        assertTrue(await { played.any { it.role == SpokenRole.FINAL } })
        settle()
        val final = played.single { it.role == SpokenRole.FINAL }
        assertEquals(watch, final.device)
        assertEquals("Watch final", final.text)
        assertFalse(final.later)
        assertEquals(1, media.size)
        assertFalse(app.live.active)
        assertFalse(ShadowLog.getLogsForTag("HermesVoiceHandoff").any {
            it.msg.startsWith("followup_target ") && " mode=live " in it.msg
        })
    }

    @Test fun liveOwnerIsOwedTheFinalEvenWhenItRepeatsAnUnspokenInterim() {
        modes(watchLive = true)
        app.settings.playFirstResponse = true
        app.settings.playMiddleResponses = true
        val session = conversation("turn")
        fake.turnBehavior = { if (it == session) "hold" else "start_first" }
        val done = launchTurn(session, phone, "turn-with-interims", "The answer", "canonical-final",
            interims = listOf("Working on it", "The answer"))
        assertTrue(await { fake.heldTurns.containsKey(session) })
        assertTrue(startWatchLive(node))
        val before = fake.speakRequests.get()
        fake.finishHeldTurn(session, "canonical-final")
        assertTrue(await { done.isCompleted && app.live.follow.armed() })
        assertEquals(0, media.single().told("The answer"))
        app.live.end(kind = "hangup")
        assertTrue(await { media.size == 2 && media.last().told("The answer") == 1 })
        settle()
        assertEquals(0, media.sumOf { it.told("Working on it") })
        assertEquals(1, media.sumOf { it.told("The answer") })
        assertEquals(before, fake.speakRequests.get())
    }

    @Test fun phoneLiveDebtPlaysOnTheAdmittedWatchTurnSink() {
        modes(phoneLive = true)
        val key = debt(conversation("earlier"), phone)
        turn(conversation("new"), watch)
        answer(key)
        assertTrue(await { played.any { it.text == "Earlier result" && it.device == watch && it.later } })
        assertEquals(1, media.size)
    }

    @Test fun sameDeviceWatchLiveAndPhoneTurnRetainTheirOutput() {
        modes(watchLive = true)
        val key = debt(conversation("earlier"), watch)
        answer(key)
        assertTrue(await { media.size == 2 && media.last().told("Earlier result") == 1 })
        app.live.end(kind = "hangup")
        turn(conversation("new"), phone)
        assertTrue(played.any { it.device == phone && it.role == com.rumi.hermesvoice.core.SpokenRole.FINAL })
    }

    @Test fun foregroundNavigationAutomaticAndRefusedRequestsKeepTheOwner() {
        modes(phoneLive = true)
        turn(conversation("new"), watch)
        val owner = app.outputHandoff.current()
        app.live.onForeground()
        app.live.navigationChanged()
        assertFalse(app.live.start(watch,node))
        val admit = app.live.admission
        app.live.admission = {}
        assertTrue(app.live.start(recognizedText = "wake", wakeTurn = true))
        assertEquals(owner, app.outputHandoff.current())
        app.live.end(kind = "declined")
        app.live.admission = admit
        assertTrue(app.live.resumeFromIdle(null,phone))
        settle()
        assertEquals(owner, app.outputHandoff.current())
    }

    @Test fun manualLiveAdmissionTimeoutOnTheOtherDeviceKeepsTheOwner() {
        modes(watchLive = true)
        turn(conversation("turn"), phone)
        val owner = requireNotNull(app.outputHandoff.current())
        app.live.admission = {} // OS never admits the requested call.
        assertTrue(app.live.start(watch, node))
        assertTrue(app.live.active)
        assertEquals(owner, app.outputHandoff.current())
        idle(31_000)
        assertFalse(app.live.active)
        assertTrue(app.live.state.value.endFailed)
        assertEquals(owner, app.outputHandoff.current())
        assertTrue(media.isEmpty())
    }

    @Test fun canonicalRowAndUidDeduplicateLiveDebtAndTurnFollowInOneConversation() {
        modes(watchLive = true)
        val session = conversation("shared")
        val key = debt(session, watch)
        turn(session, phone)
        fake.pushLaterTurn(session, "message.complete" to JSONObject().put("status","complete")
            .put("text","Shared later").put("message_uid","shared-uid"))
        val page = kotlinx.coroutines.runBlocking { app.wiring().core.sessions.history(session) }
        app.live.onSessionMessages(key.scope,page)
        assertTrue(await { played.count { it.text == "Shared later" } == 1 })
        app.live.onSessionMessages(key.scope,page); app.live.onForeground(); settle()
        assertEquals(1, played.count { it.text == "Shared later" })
        assertEquals(1, media.size)
    }

    @Test fun missingWatchControlKeepsTextAndNeverPlaysOnPhone() {
        modes(phoneLive = true)
        val key = debt(conversation("earlier"), phone)
        turn(conversation("new"), watch)
        modes(phoneLive = true, watchLive = true)
        val before = fake.speakRequests.get()
        answer(key)
        assertSettledAsText(key)
        assertEquals(before, fake.speakRequests.get())
        assertEquals(1, media.size)
    }

    @Test fun aPrivateHeadsetLossCannotFallThroughToTheWatchSpeaker() {
        modes(phoneLive = true, consent = false)
        val gear = com.rumi.hermesvoice.core.headset.AudioEndpoint(7, com.rumi.hermesvoice.core.headset.EndpointType.WIRED_HEADPHONES)
        var connected = true
        app.settings.useHeadset = true
        val devices = object : com.rumi.hermesvoice.core.headset.HeadsetDevices {
            override fun outputs() = if (connected) listOf(gear) else emptyList()
            override fun inputs() = emptyList<com.rumi.hermesvoice.core.headset.AudioEndpoint>()
            override fun watch(onChange: () -> Unit) = AutoCloseable {}
        }
        val field = PhoneApp::class.java.getDeclaredField("headset\$delegate")
        field.isAccessible = true
        field.set(app,lazyOf(HeadsetPolicy({ true },devices)))
        // The fake Live route admits the call, while the real follow policy captures the private endpoint.
        val key = debt(conversation("earlier"),phone)
        connected = false
        turn(conversation("new"),watch)
        answer(key)
        assertSettledAsText(key)
        assertFalse(played.any { it.text == "Earlier result" })
    }

    @Test fun switchingOwnersLiveOffDeliversExistingWorkInTurnMode() {
        modes(phoneLive = true)
        val key = debt(conversation("earlier"),phone)
        modes()
        turn(conversation("new"),phone)
        answer(key)
        assertTrue(await { played.any { it.text == "Earlier result" && it.later } })
        assertEquals(1,media.size)
    }

    @Test fun liveOffLimitsFollowingOfTheCallsBoundConversation() {
        modes(phoneLive = true, consent = false)
        ackPhone = false
        val session = conversation("bound")
        assertTrue(app.live.start())
        assertTrue(await { app.live.state.value.ready })
        app.live.bindSession(session)
        assertTrue(await { app.live.state.value.boundSessionId == session })
        val key = LiveDebtKey(app.bodyScope()!!, session, phone, null)
        answer(key, "Already owed", "already-owed")
        assertTrue(await { app.live.follow.rowsOwed(key).isNotEmpty() })
        PhoneViewModel(app).setLiveMode(phone, false)
        assertEquals("explicit", app.live.state.value.endReason)
        answer(key, "Unrelated final after Live OFF", "unrelated-after-mode")
        settle()
        assertTrue(await { app.live.follow.rowsOwed(key).isEmpty() })
        settle()
        assertTrue(app.live.follow.rowsOwed(key).isEmpty())
        assertEquals(1, media.size)
    }

    @Test fun liveOffLimitsFollowingAfterAnIdleEnd() {
        modes(phoneLive = true, consent = false)
        ackPhone = false
        val session = conversation("idle-bound")
        assertTrue(app.live.start())
        assertTrue(await { app.live.state.value.ready })
        app.live.bindSession(session)
        assertTrue(await { app.live.state.value.boundSessionId == session })
        val key = LiveDebtKey(app.bodyScope()!!, session, phone, null)
        answer(key, "Already owed at idle", "owed-at-idle")
        assertTrue(await { app.live.follow.rowsOwed(key).isNotEmpty() })
        app.live.end(kind = "idle", confirmed = true)
        assertEquals("idle", app.live.state.value.endReason)
        PhoneViewModel(app).setLiveMode(phone, false)
        answer(key, "Unrelated final after idle and OFF", "unrelated-after-idle")
        settle()
        assertTrue(await { app.live.follow.rowsOwed(key).isEmpty() })
        settle()
        assertTrue(app.live.follow.rowsOwed(key).isEmpty())
        assertEquals(1, media.size)
    }

    @Test fun revokingAnOrdinaryRowOnlyLeaseDoesNotPostALiveAlert() {
        modes(phoneLive = true)
        ackPhone = false
        var focus: ((Boolean) -> Unit)? = null
        app.live.routeFactory = { object : LiveRoute {
            override fun open() = true
            override fun valid() = true
            override fun observeFocus(listener: (Boolean) -> Unit) { focus = listener }
            override fun close() {}
        } }
        val session = conversation("ordinary-rows")
        assertTrue(app.live.start())
        assertTrue(await { app.live.state.value.ready })
        app.live.bindSession(session)
        assertTrue(await { app.live.state.value.boundSessionId == session })
        // Revoking context the provider was never offered is the J91 case.
        requireNotNull(focus).invoke(false)
        val key = LiveDebtKey(app.bodyScope()!!, session, phone, null)
        answer(key)
        assertTrue(await { app.live.follow.rowsOwed(key).isNotEmpty() })
        assertEquals(0, media.last().told("Earlier result"))
        val alerts = liveAlerts()
        app.live.end(kind = "explicit", confirmed = true)
        settle()
        assertEquals(alerts, liveAlerts())
        assertTrue(app.live.follow.rowsOwed(key).isEmpty())
    }

    @Test fun revokingAnAckedSilentOrdinaryReportPostsNoAlert() {
        reportSetup(LiveDialect.PUBLIC)
        val session = conversation("offered-ordinary-row")
        startOwner(phone)
        app.live.bindSession(session)
        assertTrue(await { app.live.state.value.boundSessionId == session })
        val key = LiveDebtKey(app.bodyScope()!!, session, phone, null)
        answer(key)
        assertTrue(await { media.last().reportPackets("Earlier result").size == 1 && logCount(phoneContext) == 1 })
        val id = reportIdentity(key)
        assertTrue(app.live.follow.rowsOwed(key).isNotEmpty())
        assertFalse(app.outputHandoff.told(id))
        val leases = JSONObject(requireNotNull(app.localStore.getString("live_returns_v1"))).getJSONArray("leases")
        val lease = (0 until leases.length()).map { leases.getJSONObject(it) }.single { it.optString("session") == session }
        assertEquals(0, lease.getJSONArray("silent_attempts").length())
        assertEquals(1, lease.getJSONArray("in_flight").length())
        val before = liveAlerts()
        app.live.headsetPolicyChanging()
        settle()
        assertEquals(before, liveAlerts())
        assertFalse(app.live.active)
        assertTrue(app.live.follow.rowsOwed(key).isEmpty())
        assertFalse(app.outputHandoff.told(id))
        assertEquals(0, logCount(phoneSpoken))
        assertEquals(1, media.size)
    }

    @Test fun revokingAnAcceptedWorkRowDoesNotPostALiveAlert() {
        modes(phoneLive = true)
        ackPhone = false
        val session = conversation("accepted-work-row")
        assertTrue(app.live.start())
        assertTrue(await { app.live.state.value.ready })
        app.live.bindSession(session)
        assertTrue(await { app.live.state.value.boundSessionId == session })
        val key = LiveDebtKey(app.bodyScope()!!, session, phone, null)
        app.live.follow.workBegun(key, LiveWork("work", "accepted-work-row", app.live.callIdentity(), false), app.live.clockNow(), attached = true)
        app.live.follow.workAccepted("work")
        answer(key, uid = "accepted-work-uid")
        assertTrue(await { app.live.follow.rowsOwed(key).isNotEmpty() })
        val row = app.live.follow.rowsOwed(key).single()
        val identity = requireNotNull(app.outputHandoff.identity(key.scope, session, row, "accepted-work-uid"))
        app.live.follow.workResult("work", row, false, "accepted-work-uid")
        assertFalse(app.outputHandoff.told(identity))
        val before = liveAlerts()
        app.live.end(kind = "explicit", confirmed = true)
        settle()
        assertEquals(before, liveAlerts())
        assertTrue(app.live.follow.rowsOwed(key).isEmpty())
        assertFalse(app.outputHandoff.told(identity))
    }

    @Test fun expiringAnUnofferedOrdinaryRowDoesNotPostALiveAlert() {
        var now = 1_000L
        app.live.monotonicMs = { now }
        app.settings.laterReplyWindowMinutes = 1
        modes(watchLive = true)
        val session = conversation("ordinary-row-expiry")
        assertTrue(startWatchLive(node))
        app.live.bindSession(session)
        assertTrue(await { app.live.state.value.boundSessionId == session })
        app.live.watchFocusPaused(app.live.callIdentity(), true)
        val key = LiveDebtKey(app.bodyScope()!!, session, watch, node)
        answer(key)
        assertTrue(await { app.live.follow.rowsOwed(key).isNotEmpty() })
        assertEquals(0, media.last().told("Earlier result"))
        val before = liveAlerts()
        now += app.settings.laterReplyWindowMillis + 1
        app.live.end(kind = "hangup", confirmed = true)
        settle()
        assertEquals(before, liveAlerts())
        assertTrue(app.live.follow.rowsOwed(key).isEmpty())
        assertEquals(1, media.size)
    }

    @Test fun separateTurnDebtsForOneConversationSettleWithoutFailureAlerts() {
        modes(phoneLive = true, consent = false)
        ackPhone = false
        val session = conversation("shared-alerts")
        val request = scopedRequest(watch)
        assertTrue(app.live.start())
        assertTrue(await { app.live.state.value.ready })
        app.live.bindSession(session)
        assertTrue(await { app.live.state.value.boundSessionId == session })
        val scope = app.bodyScope()!!
        val key = LiveDebtKey(scope, session, phone, null)
        assertTrue(app.live.follow.notice(key, "", "", "Live fact", "Live fact"))
        val owner = requireNotNull(app.outputHandoff.current())
        val until = app.live.clockNow() + 60_000
        runBlocking {
            for ((index, text) in listOf("First turn debt", "Second turn debt").withIndex()) {
                val reply = AutomaticReply(request, session, null, "", SpokenRole.FINAL, index, text, until + index, false)
                assertEquals(true, app.live.follow.oweTurn(reply, owner) { true })
            }
        }
        modes(consent = false)
        assertTrue(await { !app.live.active })
        assertTrue(await { app.live.follow.noticesFor(scope, phone, null, "unused", true).isEmpty() })
        settle()
        assertTrue(liveAlerts().isEmpty())
        assertTrue(app.live.follow.noticesFor(scope, phone, null, "unused", true).isEmpty())
        app.live.onForeground(); settle()
        assertTrue(liveAlerts().isEmpty())
        assertEquals(1, media.size)
    }

    @Test fun aTransientTurnKeepsItsAutomaticLimitAcrossRestartBeforeRowAssignment() {
        modes(phoneLive = true, consent = false)
        ackPhone = false
        val session = conversation("late-row")
        val request = scopedRequest(watch)
        val scope = requireNotNull(request.namespace)
        app.outputHandoff.voiceActivated(phone, null, OutputActivation.TURN, scope)
        val owner = requireNotNull(app.outputHandoff.current())
        val reply = AutomaticReply(request, session, null, "late-uid", SpokenRole.FINAL, 1,
            "transient-final", app.live.clockNow() + 120_000, false)
        assertEquals(true, runBlocking { app.live.follow.oweTurn(reply, owner) { true } })
        repeat(2) { index ->
            assertTrue(await { media.size == index + 1 && app.live.automaticCall && media.last().told(reply.text) == 1 })
            app.live.end(kind = "provider", confirmed = true)
        }
        settle()
        assertFalse(app.live.active)
        val store = "live_returns_v1"
        val saved = requireNotNull(app.localStore.getString(store))
        assertFalse(saved.contains(reply.text))
        app.live.end(confirmed = true); settle()
        val cold = PhoneLiveVoiceController(app).also(::wire)
        PhoneApp::class.java.getDeclaredField("liveLazy").apply { isAccessible = true }.set(app, lazyOf(cold))
        app.localStore.putString(store, saved)
        assertTrue(cold.restoreReturns(scope))
        assertFalse(requireNotNull(app.localStore.getString(store)).contains(reply.text))
        fake.injectFinalRow(session, reply.text, 1_800_000_001.0, reply.messageUid)
        val page = runBlocking { app.wiring().core.sessions.history(session) }
        val row = page.messages.single { it.messageUid == reply.messageUid }.rowId
        cold.follow.page(scope, page, cold.clockNow())
        cold.follow.foreground(); settle()
        assertFalse(cold.active)
        assertEquals(2, media.size)
        val lease = JSONObject(requireNotNull(app.localStore.getString(store))).getJSONArray("leases").getJSONObject(0)
        assertEquals(row, lease.getJSONArray("updates").getLong(0))
        val count = lease.getJSONArray("automatic_offers").getJSONArray(0)
        assertEquals(row, count.getLong(0))
        assertEquals(2, count.getInt(1))
        assertFalse(app.outputHandoff.told(app.outputHandoff.identity(scope, session, row, reply.messageUid)))
        assertTrue(liveAlerts().isEmpty())
    }

    @Test fun aDifferentDevicesLiveAppendCannotSuppressASameDeviceOwnFinal() = runBlocking {
        modes()
        val request = scopedRequest()
        val session = conversation("same-device-final")
        val scope = request.namespace!!
        val handoff = app.outputHandoff
        handoff.voiceActivated(phone, null, OutputActivation.TURN, scope)
        val otherOutput = handoff.outputDevice(watch, node)
        var plays = 0
        var deliveries = 0
        for (acknowledged in listOf(false, true)) {
            val row = if (acknowledged) 2L else 1L
            val uid = "own-$row"
            val id = requireNotNull(handoff.identity(scope, session, row, uid))
            val token = Any()
            assertTrue(handoff.claim(id, token, otherOutput))
            if (acknowledged) handoff.heard(id, token, otherOutput)
            val reply = AutomaticReply(request, session, row, uid, SpokenRole.FINAL, 1, "Own final", app.live.clockNow() + 2_000, false)
            suspend fun deliver() = handoff.deliver(reply) { _, _, confirmed ->
                plays++
                confirmed()
                true
            }
            assertEquals(AutomaticReplyResult.PLAYED, deliver())
            deliveries++
            assertEquals(AutomaticReplyResult.DUPLICATE, deliver())
            assertEquals(deliveries, plays)
        }
    }

    @Test fun aRestoredHandedRowAloneIsNotEvidenceThatLiveToldIt() {
        modes(phoneLive = true, watchLive = true)
        val scope = app.bodyScope()!!
        val session = conversation("handed-only")
        val lease = JSONObject().put("session", session).put("origin", phone.name).put("handed", JSONArray().put(42))
            .put("until_wall", System.currentTimeMillis() + 60_000)
        app.localStore.putString("live_returns_v1", JSONObject().put("scope", scope).put("leases", JSONArray().put(lease)).toString())
        val restored = PhoneLiveFollow(app, app.live)
        assertTrue(restored.restore(scope))
        assertFalse(restored.wasTold(scope, session, 42, "", OutputOwner(phone)))
    }

    @Test fun aClaimedRowCanPlayOnTheNextNormalTriggerAfterItsClaimIsReleased() {
        modes(phoneLive = true)
        val key = debt(conversation("claim-retry"), phone)
        turn(conversation("new-owner"), watch)
        val session = key.session!!
        fake.injectFinalRow(session, "Held by another claim", 1_800_000_000.0, "held-claim")
        val page = runBlocking { app.wiring().core.sessions.history(session) }
        val row = page.messages.single { it.messageUid == "held-claim" }
        val id = requireNotNull(app.outputHandoff.identity(key.scope, session, row.rowId, row.messageUid))
        val token = Any()
        assertTrue(app.outputHandoff.claim(id, token))
        val follow = app.live.follow
        val attempt = follow.javaClass.getDeclaredField("attemptLease").apply { isAccessible = true }
        follow.page(key.scope, page, app.live.clockNow())
        assertNotNull(attempt.get(follow))
        assertTrue(await { attempt.get(follow) == null })
        assertTrue(row.rowId in follow.rowsOwed(key))
        assertFalse(played.any { it.text == row.text })
        app.outputHandoff.release(id, token)
        follow.outputChanged(false)
        assertTrue(await { played.count { it.text == row.text && it.device == watch } == 1 })
    }

    @Test fun memoizedOutputScopeRejectsReceiptsFromAnEarlierLogin() {
        modes()
        val session = conversation("scope-memo")
        turn(session, phone)
        val scope = app.bodyScope()!!
        val handoff = app.outputHandoff
        val id = requireNotNull(handoff.identity(scope, session, 42, "old-login"))
        handoff.heard(id, Any())
        assertTrue(handoff.told(id))
        assertEquals(phone, handoff.current()?.device)
        app.tokens.saveLogin(requireNotNull(app.tokens.load()))
        assertFalse(handoff.told(id))
        assertNull(handoff.current())
        assertEquals(app.bodyScope(), app.liveBodyScope())
    }

    @Test fun watchLiveOffCancelsRoutingAndPlaysAcceptedWorkOnceInWatchTurnMode() {
        modes(watchLive = true)
        val session = conversation("alpha")
        val control = "watch-off-call"
        assertTrue(startWatchLive(node, controlId = control))
        app.live.bindSession(session)
        assertTrue(await { app.live.state.value.boundSessionId == session })
        val key = LiveDebtKey(app.bodyScope()!!, session, watch, node)
        val owner = requireNotNull(app.outputHandoff.current())
        assertEquals(watch, owner.device)
        assertTrue(owner.matches(node))
        app.live.follow.workBegun(key, LiveWork("accepted-work", "alpha", app.live.callIdentity(), false), app.live.clockNow(), attached = true)
        app.live.follow.workAccepted("accepted-work")

        val watchClips = ConcurrentLinkedQueue<PlayRequest>()
        val acks = app.wiring().core.watchAcks
        val data = Wearable.getDataClient(app)
        every { data.putDataItem(any()) } returns Tasks.forResult(mockk<DataItem>(relaxed = true))
        val channel = mockk<ChannelClient.Channel>()
        val channels = Wearable.getChannelClient(app)
        every { channels.close(channel) } returns Tasks.forResult(null)
        every { channels.openChannel(node, match { it.startsWith(WatchLinkPaths.PLAY_PREFIX) }) } returns Tasks.forResult(channel)
        every { channels.getOutputStream(channel) } answers {
            val output: OutputStream = object : ByteArrayOutputStream() {
                override fun close() {
                    val clip = PlayRequest.fromFrame(LinkFrame.decode(toByteArray()))
                    watchClips += clip
                    acks.onPlayedMessage(node, PlayedAck(clip.turnId, clip.sequence, ok = true).encode())
                }
            }
            Tasks.forResult(output)
        }

        fake.liveRouterBehavior = "hold"
        fake.liveRouter = { prompt ->
            val ref = Regex("(?m)^reference: (\\S+)$").find(prompt)!!.groupValues[1]
            JSONObject().put("ref", ref).put("action", "route").put("destination", "alpha")
                .put("request", "Summarize the notes").toString()
        }
        media.single().requestWork("Summarize the notes in alpha")
        assertTrue(await { fake.liveRouterPrompts.toList().lastOrNull()?.first?.let { it in fake.heldTurns } == true })
        val router = fake.liveRouterPrompts.single().first

        val offStatuses = ConcurrentLinkedQueue<JSONObject>()
        val messages = Wearable.getMessageClient(app)
        every { messages.sendMessage(node, WatchLinkPaths.LIVE_STATUS, any()) } answers {
            val status = JSONObject(thirdArg<ByteArray>().toString(Charsets.UTF_8))
            if (status.optString("probe") == "live-off-probe") offStatuses += status
            Tasks.forResult(1)
        }
        val off = JSONObject().put("v", 1).put("id", control).put("op", "end").put("off", true)
            .put("probe", "live-off-probe")
        app.liveWatch.receive(node, off.toString().toByteArray())
        assertTrue(await { !app.live.active && offStatuses.isNotEmpty() })
        assertEquals("explicit", app.live.state.value.endReason)
        val status = offStatuses.single()
        assertFalse(status.getBoolean("active"))
        assertEquals("explicit", status.getString("end_reason"))
        assertTrue(app.live.state.value.status.contains("A request still being organized was not submitted"))
        assertFalse(app.liveWatch.canReopen(node))
        assertEquals(owner, app.outputHandoff.current())
        assertFalse(app.settings.watchSettings().watchLiveEnabled)
        fake.finishHeldTurn(router)
        answer(key)
        assertTrue("playback needs only the owning control's OFF packet", await { watchClips.size == 1 })
        assertTrue(await { app.laterReplies.value == "Later reply played on the Watch" })
        assertEquals(owner, app.outputHandoff.current())
        val clip = watchClips.single()
        assertEquals(SpokenRole.FINAL.name, clip.role)
        assertTrue(clip.later)
        assertEquals("AUDIO:Earlier result", clip.audio.toString(Charsets.UTF_8))
        app.live.onForeground(); settle()
        assertEquals(1, watchClips.size)
        assertEquals(1, media.size)
        assertTrue(fake.rawPrompts.isEmpty())
    }

    @Test fun liveOffThenOnTellsEachOwedRowOnceAcrossTurnAndLive() {
        modes(phoneLive = true)
        val session = conversation("shared")
        val key = debt(session, phone)
        val owner = requireNotNull(app.outputHandoff.current())
        val model = PhoneViewModel(app)
        model.setLiveMode(phone, false)
        turn(session, phone)
        answer(key, "Owed in turn mode", "owed-in-turn")
        val page = kotlinx.coroutines.runBlocking { app.wiring().core.sessions.history(session) }
        val row = page.messages.single { it.messageUid == "owed-in-turn" }
        val identity = app.outputHandoff.identity(key.scope, session, row.rowId, row.messageUid)
        assertTrue(await { app.outputHandoff.told(identity) })
        assertEquals(1, played.count { it.text == "Owed in turn mode" && it.later })
        assertEquals(1, media.size)

        model.setLiveMode(phone, true)
        assertEquals(owner, app.outputHandoff.current())
        answer(key, "Owed after Live returns", "owed-in-live")
        assertTrue(await { media.size == 2 && media.last().told("Owed after Live returns") == 1 })
        app.live.onForeground()
        settle()
        assertEquals(1, played.count { it.text == "Owed in turn mode" })
        assertEquals(0, media.sumOf { it.told("Owed in turn mode") })
        assertEquals(0, played.count { it.text == "Owed after Live returns" })
        assertEquals(1, media.sumOf { it.told("Owed after Live returns") })
    }

    @Test fun ownerChangeDoesNotReplayAnAlreadyOfferedWatchReport() {
        modes(watchLive = true)
        val key = debt(conversation("earlier"),watch)
        ackWatch = false
        answer(key)
        assertTrue(await { media.size == 2 && app.live.automaticCall && app.live.listenOnly && media.last().told("Earlier result") == 1 })
        turn(conversation("new"),phone)
        assertTrue(await { !app.live.active })
        assertFalse(played.any { it.text == "Earlier result" })
        assertFalse(app.live.active)
        assertEquals("handoff",app.live.state.value.endReason)
        app.live.onForeground(); settle()
        assertEquals(2, media.size)
        assertEquals(0, played.count { it.text == "Earlier result" })
    }

    private var reportClock = 10_000L
    private fun reportSetup(dialect: LiveDialect) {
        speakReports = false
        providerDialect = dialect
        app.live.monotonicMs = { reportClock }
        modes(phoneLive = true, watchLive = true)
        app.settings.saveWatchSettings(app.settings.watchSettings().copy(liveIdleSeconds = 60))
        app.live.settingsChanged()
    }

    private fun reportIdentity(key: LiveDebtKey, uid: String = "earlier-result"): PhoneOutputHandoff.Identity {
        val page = runBlocking { app.wiring().core.sessions.history(key.session!!) }
        val row = page.messages.single { it.messageUid == uid }
        return requireNotNull(app.outputHandoff.identity(key.scope, key.session, row.rowId, row.messageUid))
    }

    private fun startOwner(device: VoiceOrigin) {
        if (device == watch) assertTrue(startWatchLive(node)) else {
            assertTrue(app.live.start())
            assertTrue(await { app.live.state.value.ready })
        }
        assertTrue(await { app.outputHandoff.current()?.device == device })
    }

    private fun reportOn(device: VoiceOrigin, beforeAnswer: (LiveDebtKey) -> Unit = {}): LiveDebtKey {
        val key = debt(conversation("earlier"), if (device == watch) phone else watch)
        startOwner(device)
        app.live.end(kind = "hangup", confirmed = true)
        beforeAnswer(key)
        answer(key)
        assertTrue(await { media.last().device == device && app.live.automaticCall &&
            app.live.state.value.boundSessionId == key.session && media.last().reportPackets("Earlier result").size == 1 })
        assertFalse(app.outputHandoff.told(reportIdentity(key)))
        assertTrue(app.live.follow.rowsOwed(key).isNotEmpty())
        return key
    }

    private fun advanceReport(ms: Long) {
        reportClock += ms
        app.live.checkLifetime()
        settle()
    }

    private fun logCount(message: String) = ShadowLog.getLogsForTag("HermesVoiceHandoff").count { it.msg == message }

    private val routingNotice = "not known to have been submitted"
    private val acceptanceNotice = "The caller just said by voice:"
    private val acceptanceSummary = "Request handed to earlier; its result comes separately"
    private val phoneContext = "followup_context device=PHONE mode=live acked=true"
    private val phoneSpoken = "followup_result device=PHONE mode=live played=true reason=spoken"
    private val phoneAck = "followup_result device=PHONE mode=live played=true reason=acknowledged"
    private val phoneSilent = "followup_result device=PHONE mode=live played=false reason=no_output"
    private val phoneFallback = "followup_result device=PHONE mode=text played=false reason=no_output"

    private fun savedNoticeLease(key: LiveDebtKey, words: String = acceptanceNotice): JSONObject? {
        val raw = app.localStore.getString("live_returns_v1")?.takeIf { it.isNotBlank() } ?: return null
        val leases = JSONObject(raw).getJSONArray("leases")
        return (0 until leases.length()).map { leases.getJSONObject(it) }.firstOrNull { lease ->
            lease.optString("session") == key.session.orEmpty() && lease.optString("origin") == key.origin.name &&
                lease.optString("node") == key.node.orEmpty() && lease.optJSONArray("notices")?.let { notices ->
                    (0 until notices.length()).any { notices.getJSONObject(it).getString("text").contains(words) }
                } == true
        }
    }

    /** Watch debt survives a process replacement, then the Phone turn wins ownership.
     * The first automatic Phone generation fails before Started, exactly as in turn_e2e. */
    private fun restoredWatchNotice(routing: Boolean = false, refuse: Boolean = false): LiveDebtKey {
        reportSetup(LiveDialect.FRAMELESS)
        val session = conversation("original-watch-routing")
        assertTrue(startWatchLive(node))
        app.live.bindSession(session)
        assertTrue(await { app.live.state.value.boundSessionId == session })
        val key = LiveDebtKey(app.bodyScope()!!, session, watch, node)
        if (routing) {
            app.live.follow.adopt(key, "interrupted-route", reportClock)
        } else {
            val call = app.live.callIdentity()
            app.live.follow.workBegun(key, LiveWork("watch-work", "earlier", call, false),
                reportClock, attached = true)
            app.live.follow.workAccepted("watch-work")
            assertTrue(app.live.follow.notice(key, "old-wake", call,
                "$acceptanceNotice \"Summarize the notes.\". The app has already handed this request to Hermes; do not answer it yourself and do not guess. The result will arrive here.",
                acceptanceSummary, wakeAcknowledgement = true))
        }
        val words = if (routing) routingNotice else acceptanceNotice
        val saved = requireNotNull(app.localStore.getString("live_returns_v1"))
        // Preserve the snapshot at process death, but release the old fixture's media and jobs.
        app.live.end(confirmed = true)
        settle()
        ShadowLog.clear()
        turn(conversation("different-phone-turn"), phone)
        assertEquals(1, logCount("output_owner device=PHONE kind=turn"))
        val replacement = PhoneLiveVoiceController(app).also {
            it.monotonicMs = { reportClock }
            wire(it)
        }
        PhoneApp::class.java.getDeclaredField("liveLazy").apply { isAccessible = true }.set(app, lazyOf(replacement))
        app.localStore.putString("live_returns_v1", saved)
        refuseNextPhoneSetup = refuse
        assertTrue(replacement.restoreReturns(key.scope))
        if (refuse) {
            assertTrue(await {
                logCount("followup_result device=PHONE mode=text played=false reason=reopen") == 1 &&
                    !app.live.active && savedNoticeLease(key, words) == null
            })
            assertEquals(1, media.count { it.device == phone && it.refuseSetup })
            assertEquals(0, logCount(phoneContext))
            assertEquals(0, logCount(phoneAck))
        }
        assertEquals(phone, app.outputHandoff.current()?.device)
        return key
    }

    private fun reopenAcceptanceNotice(key: LiveDebtKey): Media {
        app.live.onForeground()
        assertTrue(await {
            media.last().device == phone && app.live.automaticCall &&
                app.live.state.value.boundSessionId == key.session &&
                media.last().reportPackets(acceptanceNotice).size == 1 && logCount(phoneContext) == 1
        })
        assertNotNull(savedNoticeLease(key))
        assertEquals(0, logCount(phoneAck))
        assertEquals(1, logCount("followup_notice device=PHONE kind=acceptance delayed=true"))
        return media.last()
    }

    @Test fun j92RestoredWatchAcceptanceNoticeSettlesOnlyOnOutput() {
        val key = restoredWatchNotice()
        val current = reopenAcceptanceNotice(key)
        current.outputActivity()
        assertTrue(await { logCount(phoneSpoken) == 1 && savedNoticeLease(key) == null })
        current.model(acceptanceSummary)
        advanceReport(5_500)
        assertTrue(current.stimuli().isEmpty())
        app.live.end(kind = "hangup", confirmed = true)
        app.live.onForeground()
        settle()
        assertEquals(1, logCount(phoneSpoken))
        assertEquals(0, logCount(phoneAck))
        assertEquals(1, media.sumOf { it.reportPackets(acceptanceNotice).size })
    }

    @Test fun j92RestoredWatchAcceptanceNoticeRetriesOnceThenSpeaks() {
        val key = restoredWatchNotice()
        val current = reopenAcceptanceNotice(key)
        advanceReport(5_499)
        assertTrue(current.stimuli().isEmpty())
        advanceReport(1)
        val stimulus = current.stimuli().single()
        assertEquals("session.context.append", stimulus.getString("type"))
        assertEquals("commentary", stimulus.getString("channel"))
        assertTrue(stimulus.getJSONArray("content").getJSONObject(0).getString("text")
            .contains("<say>$acceptanceSummary</say>"))
        assertNotNull(savedNoticeLease(key))
        advanceReport(500)
        current.model(acceptanceSummary)
        assertTrue(await { logCount(phoneSpoken) == 1 && savedNoticeLease(key) == null })
        advanceReport(5_500)
        assertEquals(1, current.stimuli().size)
        assertEquals(1, logCount("followup_retry device=PHONE mode=live reason=no_output"))
        assertEquals(0, logCount(phoneAck))
    }

    @Test fun j92RestoredWatchAcceptanceNoticeSettlesAfterOneSilentCall() {
        val key = restoredWatchNotice()
        val first = reopenAcceptanceNotice(key)
        advanceReport(5_500)
        assertEquals(1, first.stimuli().size)
        app.live.end(kind = "hangup", confirmed = true)
        assertTrue(await { !app.live.active && logCount(phoneFallback) == 1 && savedNoticeLease(key) == null })
        first.model(acceptanceSummary)
        app.live.onForeground(); settle()
        assertSame(first, media.last())
        assertTrue(liveAlerts().isEmpty())
        assertEquals(1, logCount(phoneSilent))
        assertEquals(0, logCount(phoneAck))
        assertEquals(0, logCount(phoneSpoken))
        assertFalse(app.live.active)
        assertEquals(1, media.sumOf { it.reportPackets(acceptanceNotice).size })
    }

    @Test fun refusedRestoredWatchNoticeNeverReturnsOnPhoneTalk() {
        val key = restoredWatchNotice(refuse = true)
        app.live.onForeground(); settle()
        assertFalse(app.live.active)
        assertTrue(app.live.start())
        assertTrue(await { app.live.state.value.ready })
        advanceReport(5_500)
        assertNull(savedNoticeLease(key))
        assertTrue(liveAlerts().isEmpty())
        assertEquals(0, media.sumOf { it.reportPackets(acceptanceNotice).size })
        assertEquals(0, logCount(phoneAck))
        assertEquals(0, logCount(phoneSpoken))
    }

    @Test fun aRefusedRoutingRestartStillReportsSubmissionUncertaintyWithoutAPlaybackWarning() {
        val key = restoredWatchNotice(routing = true, refuse = true)
        val posted = app.getSystemService(NotificationManager::class.java).activeNotifications
        assertTrue(posted.any { it.id == ReplyAlertNotifier.LIVE_NOTICE_ID &&
            it.notification.extras.getCharSequence(android.app.Notification.EXTRA_TEXT).toString() ==
                "An earlier request is not known to have been submitted" })
        assertNull(savedNoticeLease(key, routingNotice))
        assertTrue(app.live.start())
        assertTrue(await { app.live.state.value.ready })
        assertEquals(0, media.last().reportPackets(routingNotice).size)
    }

    @Test fun restoredLabelledReportsNeedTheirOwnBodyEvenInTheSameConversation() {
        reportSetup(LiveDialect.PUBLIC)
        ackPhone = false
        val alias = "weekly-operations-planning"
        val session = conversation(alias)
        startOwner(phone)
        app.live.bindSession(session)
        assertTrue(await { app.live.state.value.boundSessionId == session })
        val key = LiveDebtKey(app.bodyScope()!!, session, phone, null)
        val firstBody = "The database migration completed successfully"
        val secondBody = "Purchase orders require manager approval"
        val label = "A reply from conversation ${JSONObject.quote(alias)}: "
        val call = app.live.callIdentity()
        for ((index, body) in listOf(firstBody, secondBody).withIndex()) {
            val work = "work-$index"
            app.live.follow.workBegun(key, LiveWork(work, alias, call, false), reportClock, attached = true)
            app.live.follow.workAccepted(work)
            assertTrue(app.live.follow.workTold(work, null, label + body, null,
                delegation = work, currentText = body))
        }
        app.live.checkLifetime()
        val original = media.last()
        assertTrue(await { original.reportPackets(firstBody).size == 1 && original.reportPackets(secondBody).size == 1 })
        val seqs = app.live.follow.noticesFor(key.scope, phone, null, call, false).map { it.seq }
        assertEquals(2, seqs.size)
        val saved = requireNotNull(app.localStore.getString("live_returns_v1"))
        app.live.end(confirmed = true)
        settle()
        ShadowLog.clear()
        ackPhone = true
        val replacement = PhoneLiveVoiceController(app).also {
            it.monotonicMs = { reportClock }
            wire(it)
        }
        PhoneApp::class.java.getDeclaredField("liveLazy").apply { isAccessible = true }.set(app, lazyOf(replacement))
        app.localStore.putString("live_returns_v1", saved)
        assertTrue(replacement.restoreReturns(key.scope))
        assertTrue(await { app.live.automaticCall && app.live.state.value.boundSessionId == session &&
            media.last().reportPackets(firstBody).size == 1 && logCount(phoneContext) == 1 })
        val current = media.last()
        fun pending() = app.live.follow.noticesFor(key.scope, phone, null, app.live.callIdentity(), true)
        assertEquals(seqs, pending().map { it.seq })
        assertTrue(pending().all { it.currentText == null && app.live.follow.noticeSession(it.seq) == session })
        current.model("A reply from conversation")
        current.model(alias)
        settle()
        assertEquals("the first report needs its body too", seqs, pending().map { it.seq })
        assertTrue(current.reportPackets(secondBody).isEmpty())
        current.model(" $firstBody.")
        shadowOf(Looper.getMainLooper()).idle()
        assertTrue(current.reportPackets(secondBody).isEmpty())
        assertEquals(listOf(seqs.last()), pending().map { it.seq })
        // Trailing fragments of the first report extend the quiet boundary.
        current.model(" A reply from conversation ")
        current.model(alias)
        current.model(" $firstBody.")
        current.appendStartMs = 100
        assertTrue(await { current.reportPackets(secondBody).size == 1 && logCount(phoneContext) == 2 })
        current.model(firstBody, startMs = 20)
        settle()
        assertEquals(listOf(seqs.last()), pending().map { it.seq })
        assertEquals(1, logCount(phoneSpoken))
        advanceReport(5_500)
        assertTrue(current.stimuli().single().getString("content").contains("<say>$label$secondBody</say>"))
        current.model(secondBody, startMs = 101)
        assertTrue(await { pending().isEmpty() && logCount(phoneSpoken) == 2 })
        advanceReport(500)
        assertEquals(1, current.stimuli().size)
        assertEquals(1, current.reportPackets(firstBody).size)
        assertEquals(1, current.reportPackets(secondBody).size)
        assertEquals(2, media.size)
    }

    /** Complete accepted rowless work after its original call has hung up.
     * Keep both results on the same original lease and silence the new media. */
    private fun lateLabelledReports(vararg bodies: String, alias: String = "weekly-operations-planning",
                                    lateMic: Boolean = false,
                                    dialect: LiveDialect = LiveDialect.PUBLIC,
                                    idleSeconds: Int = 60): Pair<LiveDebtKey, List<Long>> {
        reportSetup(dialect)
        app.settings.saveWatchSettings(app.settings.watchSettings().copy(liveIdleSeconds = idleSeconds))
        if (lateMic) {
            app.live.backgroundMicAdmitted = { true }
            app.settings.saveWatchSettings(app.settings.watchSettings().copy(lateReplyLiveMic = true))
            app.live.settingsChanged()
        }
        val session = conversation(alias)
        startOwner(phone)
        app.live.bindSession(session)
        assertTrue(await { app.live.state.value.boundSessionId == session })
        val key = LiveDebtKey(app.bodyScope()!!, session, phone, null)
        val call = app.live.callIdentity()
        for (index in bodies.indices) {
            val id = "late-work-$index"
            app.live.follow.workBegun(key, LiveWork(id, alias, call, false), reportClock, attached = true)
            app.live.follow.workAccepted(id)
        }
        app.live.end(kind = "hangup", confirmed = true)
        settle()
        assertFalse(app.live.active)
        for ((index, body) in bodies.withIndex()) {
            assertTrue(app.live.follow.workTold("late-work-$index", null,
                "A reply from conversation \"$alias\": $body", null))
        }
        val seqs = app.live.follow.noticesFor(key.scope, phone, null, call, false).map { it.seq }
        assertEquals(bodies.size, seqs.size)
        assertTrue(await {
            app.live.automaticCall && app.live.state.value.boundSessionId == session &&
                media.last().reportPackets(bodies.first()).size == 1 && logCount(phoneContext) == 1
        })
        return key to seqs
    }

    private fun pendingReports(key: LiveDebtKey) =
        app.live.follow.noticesFor(key.scope, phone, null, app.live.callIdentity(), true).map { it.seq }

    @Test fun delayedSymbolOnlyResultSettlesOnItsOwnSpokenBody() {
        val firstBody = "The migration completed successfully"
        val (key, seqs) = lateLabelledReports(firstBody, "✅", "❌")
        val current = media.last()
        val call = app.live.callIdentity()
        val alerts = liveAlerts()
        assertEquals(seqs, pendingReports(key))
        current.model("$firstBody.")
        current.model(" A reply from conversation weekly operations planning.")
        assertTrue(await { current.reportPackets("✅").size == 1 && logCount(phoneContext) == 2 })
        assertEquals(seqs.drop(1), pendingReports(key))
        assertEquals(key.session, app.live.follow.noticeSession(seqs[1]))
        assertTrue(current.reportPackets("✅").single().getString("content").contains("check mark"))
        current.model("A reply from conversation weekly operations planning.")
        settle()
        assertEquals("shared words are insufficient even for a symbol", seqs.drop(1), pendingReports(key))
        current.model(" Check mark.")
        assertTrue(await { current.reportPackets("❌").size == 1 && logCount(phoneContext) == 3 })
        assertEquals(listOf(seqs.last()), pendingReports(key))
        current.model("❌")
        assertTrue(await { pendingReports(key).isEmpty() && logCount(phoneSpoken) == 3 })
        advanceReport(5_500)
        assertTrue(current.stimuli().isEmpty())
        assertEquals(call, app.live.callIdentity())
        advanceReport(60_000)
        assertFalse(app.live.active)
        assertEquals(2, media.size)
        assertEquals(alerts, liveAlerts())
        assertEquals(1, current.reportPackets("✅").size)
        assertEquals(1, current.reportPackets("❌").size)
        assertEquals(0, logCount(phoneSilent))
    }

    @Test fun previousReportTailCannotWitnessTheNextSharedPhrase() {
        val shared = "Full details are in the conversation."
        val firstBody = "The migration completed successfully. $shared"
        val secondBody = "$shared Purchase orders require manager approval."
        val (key, seqs) = lateLabelledReports(firstBody, secondBody)
        val current = media.last()
        val call = app.live.callIdentity()
        assertEquals(seqs, pendingReports(key))
        current.model("The migration completed successfully.")
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(0, current.reportPackets(secondBody).size)
        assertEquals(listOf(seqs.last()), pendingReports(key))
        idle(200)
        current.model(" Full details are in ")
        idle(200)
        current.outputActivity()
        idle(200)
        current.model("the conversation.")
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(0, current.reportPackets(secondBody).size)
        current.appendStartMs = 100
        idle(399)
        assertEquals(0, current.reportPackets(secondBody).size)
        idle(1)
        assertEquals(1, current.reportPackets(secondBody).size)
        assertEquals(2, logCount(phoneContext))
        assertEquals(key.session, app.live.follow.noticeSession(seqs.last()))
        // Even a late-arriving matching caption on A's timeline cannot witness B.
        current.model(shared, startMs = 30)
        settle()
        assertEquals(listOf(seqs.last()), pendingReports(key))
        assertEquals(1, logCount(phoneSpoken))
        advanceReport(5_499)
        assertTrue(current.stimuli().isEmpty())
        advanceReport(1)
        assertTrue(current.stimuli().single().getString("content").contains(secondBody))
        assertEquals(listOf(seqs.last()), pendingReports(key))
        current.model("Purchase orders require manager approval.", startMs = 101)
        assertTrue(await { pendingReports(key).isEmpty() && logCount(phoneSpoken) == 2 })
        advanceReport(500)
        assertEquals(1, current.stimuli().size)
        assertEquals(1, current.reportPackets(firstBody).size)
        assertEquals(1, current.reportPackets(secondBody).size)
        assertEquals(call, app.live.callIdentity())
        assertEquals(2, media.size)
    }

    @Test fun earlierSharedSentenceAfterOrdinaryPauseCannotSettleSilentNextReport() {
        val shared = "Full details are in the conversation."
        val first = "The migration completed successfully. $shared"
        val second = "$shared Purchase orders require manager approval."
        val (key, seqs) = lateLabelledReports(first, second)
        val current = media.last()
        current.appendStartMs = 10_500
        current.model("The migration completed successfully.")
        idle(600)
        assertEquals(1, current.reportPackets(second).size)
        current.model(shared, startMs = 10_600)
        settle()
        assertEquals(listOf(seqs.last()), pendingReports(key))
        assertEquals(1, logCount(phoneSpoken))
        current.model("Purchase orders require manager approval.", startMs = 11_000)
        assertTrue(await { pendingReports(key).isEmpty() && logCount(phoneSpoken) == 2 })
        advanceReport(5_500)
        assertTrue(current.stimuli().isEmpty())
    }

    @Test fun fullySharedLongReportNeedsItsWholeBodyOnLaterTimeline() {
        val first = "The migration completed successfully. For staging only, purchase orders require manager approval."
        val second = "Purchase orders require manager approval."
        val (key, seqs) = lateLabelledReports(first, second)
        val current = media.last()
        current.appendStartMs = 10_500
        current.model("The migration completed successfully.")
        idle(600)
        assertEquals(1, current.reportPackets(second).size)
        current.model("For staging only, purchase orders require ", startMs = 10_600)
        settle()
        assertEquals(listOf(seqs.last()), pendingReports(key))
        current.model("manager approval.", startMs = 11_000)
        settle()
        assertEquals(listOf(seqs.last()), pendingReports(key))
        assertEquals(1, logCount(phoneSpoken))
        current.model(" $second", startMs = 11_500)
        assertTrue(await { pendingReports(key).isEmpty() && logCount(phoneSpoken) == 2 })
        assertTrue(current.stimuli().isEmpty())
    }

    @Test fun earlierGlyphTailCannotWitnessPlainCheckMarkReport() {
        val first = "The migration completed successfully. Status: ✅"
        val (key, seqs) = lateLabelledReports(first, "check mark")
        val current = media.last()
        current.appendStartMs = 10_500
        current.model("The migration completed successfully.")
        idle(600)
        assertEquals(1, current.reportPackets("check mark").size)
        current.model("Status: check mark.", startMs = 10_600)
        settle()
        assertEquals(listOf(seqs.last()), pendingReports(key))
        assertEquals(1, logCount(phoneSpoken))
        current.model(" Check mark.", startMs = 11_000)
        assertTrue(await { pendingReports(key).isEmpty() && logCount(phoneSpoken) == 2 })
        assertTrue(current.stimuli().isEmpty())
    }

    @Test fun differentLongDollarReportWitnessesNaturalReadingWithoutStimulus() {
        val first = "$5 is the shipping charge for this order."
        val second = "$6 is the shipping charge for this order."
        val (key, seqs) = lateLabelledReports(first, second)
        val current = media.last()
        current.appendStartMs = 100
        current.model("Five dollars is the shipping charge for this order.")
        assertTrue(await { current.reportPackets(second).size == 1 && logCount(phoneContext) == 2 })
        current.model("Five dollars is the shipping charge for this order.", startMs = 110)
        settle()
        assertEquals(listOf(seqs.last()), pendingReports(key))
        current.model(" Six dollars is the shipping charge for this order.", startMs = 200)
        assertTrue(await { pendingReports(key).isEmpty() && logCount(phoneSpoken) == 2 })
        advanceReport(5_500)
        assertTrue(current.stimuli().isEmpty())
    }

    @Test fun shortBodyBeforeConversationNameSettlesWithoutStimulus() {
        val (key, seqs) = lateLabelledReports("OK", alias = "booking")
        val current = media.last()
        assertEquals(seqs, pendingReports(key))
        current.model("OK, for booking.")
        assertTrue(await { pendingReports(key).isEmpty() && logCount(phoneSpoken) == 1 })
        advanceReport(5_500)
        assertTrue(current.stimuli().isEmpty())
        assertEquals(2, media.size)
    }

    @Test fun undelimitedShortReportSettlesAfterQuietBeforePreservingHangup() {
        val (key, seqs) = lateLabelledReports("OK")
        val current = media.last()
        current.model("OK")
        idle(200)
        assertEquals(seqs, pendingReports(key))
        idle(200)
        app.live.end(kind = "hangup", confirmed = true)
        settle()
        assertEquals(1, logCount(phoneSpoken))
        assertTrue(pendingReports(key).isEmpty())
        assertEquals(0, logCount(phoneSilent))
        assertEquals(2, media.size)
    }

    @Test fun undelimitedShortReportSettlesAfterQuietBeforeProviderClose() {
        val (key, seqs) = lateLabelledReports("OK")
        val current = media.last()
        current.model("OK")
        idle(200)
        assertEquals(seqs, pendingReports(key))
        idle(200)
        current.providerClosed()
        settle()
        assertEquals(1, logCount(phoneSpoken))
        assertTrue(pendingReports(key).isEmpty())
        assertEquals(0, logCount(phoneSilent))
        assertEquals(2, media.size)
    }

    @Test fun repeatedPrefixedReportSettlesOnDistinctFramelessAssistantFinal() {
        val body = "Invoice paid"
        val (key, seqs) = lateLabelledReports(body, body, dialect = LiveDialect.FRAMELESS)
        val current = media.last()
        current.model("Status: $body.", newTurn = true)
        assertTrue(await { current.reportPackets(body).size == 2 && logCount(phoneContext) == 2 })
        assertEquals(listOf(seqs.last()), pendingReports(key))
        current.model("Status: $body.", newTurn = true)
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals("both distinct assistant finals settled", 2, logCount(phoneSpoken))
        assertTrue(pendingReports(key).isEmpty())
        advanceReport(5_500)
        app.live.end(kind = "hangup", confirmed = true)
        app.live.onForeground(); settle()
        assertEquals(2, media.sumOf { it.reportPackets(body).size })
        assertTrue(media.all { it.stimuli().isEmpty() })
        assertTrue(liveAlerts().none { "-unplayed-" in it })
        assertEquals(0, logCount(phoneSilent))
        assertEquals(2, media.size)
    }

    @Test fun repeatedPrefixedPublicCaptionStillNeedsDistinctEvidence() {
        val body = "Invoice paid"
        val (key, seqs) = lateLabelledReports(body, body)
        val current = media.last()
        current.model("Status: $body.")
        assertTrue(await { current.reportPackets(body).size == 2 && logCount(phoneContext) == 2 })
        current.model("Status: $body.")
        settle()
        assertEquals(listOf(seqs.last()), pendingReports(key))
        assertEquals(1, logCount(phoneSpoken))
        current.model(" $body.")
        assertTrue(await { pendingReports(key).isEmpty() && logCount(phoneSpoken) == 2 })
    }

    private fun undelimitedShipmentBeforeEnd(providerClose: Boolean) {
        val body = "Shipment cleared"
        val (key, seqs) = lateLabelledReports(body)
        val current = media.last()
        current.model(body)
        reportClock += 200
        idle(200)
        assertEquals(seqs, pendingReports(key))
        if (providerClose) current.providerClosed() else app.live.end(kind = "hangup", confirmed = true)
        settle()
        assertEquals("complete body settled at the preserving end", 1, logCount(phoneSpoken))
        assertNull(app.live.follow.noticeSession(seqs.single()))
        advanceReport(5_500)
        app.live.onForeground(); settle()
        assertEquals(1, media.sumOf { it.reportPackets(body).size })
        assertTrue(media.all { it.stimuli().isEmpty() })
        assertTrue(liveAlerts().none { "-unplayed-" in it })
        assertEquals(0, logCount(phoneSilent))
        assertEquals(2, media.size)
    }

    @Test fun undelimitedShipmentSettlesAtPreservingHangupInsideQuiet() = undelimitedShipmentBeforeEnd(false)

    @Test fun undelimitedShipmentSettlesAtProviderCloseInsideQuiet() = undelimitedShipmentBeforeEnd(true)

    @Test fun clippedEarlierWordCannotWitnessAtPreservingEnd() {
        val first = "The migration completed successfully. Shipment clearance."
        val (key, seqs) = lateLabelledReports(first, "Shipment clear")
        val current = media.last()
        current.model("The migration completed successfully.")
        assertTrue(await { current.reportPackets("Shipment clear").size == 2 && logCount(phoneContext) == 2 })
        current.model("Shipment clear")
        reportClock += 200
        idle(200)
        assertEquals(listOf(seqs.last()), pendingReports(key))
        app.live.end(kind = "hangup", confirmed = true)
        settle()
        assertEquals(1, logCount(phoneSpoken))
        assertEquals(1, logCount(phoneSilent))
    }

    @Test fun correctedSpanningFramelessFinalCompletesUnchangedPostOfferSuffix() {
        reportSetup(LiveDialect.FRAMELESS)
        val alias = "weekly-operations-planning"
        val session = conversation(alias)
        val body = "Invoice paid"
        val uid = "spanning-report-uid"
        startOwner(phone)
        app.live.bindSession(session)
        assertTrue(await { app.live.state.value.boundSessionId == session })
        val key = LiveDebtKey(app.bodyScope()!!, session, phone, null)
        val call = app.live.callIdentity()
        val current = media.last()
        app.live.follow.workBegun(key, LiveWork("spanning-work", alias, call, false), reportClock, attached = true)
        app.live.follow.workAccepted("spanning-work")
        current.framelessDelta("Here is an update. ")
        shadowOf(Looper.getMainLooper()).idle()
        assertTrue(app.live.state.value.output.contains("Here is an update."))
        assertTrue(app.live.follow.workTold("spanning-work", null,
            "A reply from conversation \"$alias\": $body", null, messageUid = uid))
        app.live.checkLifetime()
        assertTrue(await { current.reportPackets(body).size == 1 && logCount(phoneContext) == 1 })
        val identity = requireNotNull(app.outputHandoff.identity(key.scope, session, null, uid))
        current.framelessDelta(body)
        idle(100)
        assertFalse(app.outputHandoff.told(identity))
        current.model("Here is the update. $body.")
        shadowOf(Looper.getMainLooper()).idle()
        assertTrue("unchanged post-offer suffix settled on the accepted final", app.outputHandoff.told(identity))
        assertEquals(1, logCount(phoneSpoken))
        advanceReport(5_500)
        app.live.end(kind = "hangup", confirmed = true)
        app.live.onForeground(); settle()
        assertEquals(1, media.sumOf { it.reportPackets(body).size })
        assertTrue(media.all { it.stimuli().isEmpty() })
        assertTrue(liveAlerts().none { "-unplayed-" in it })
        assertEquals(0, logCount(phoneSilent))
        assertEquals(1, media.size)
    }

    @Test fun framelessFinalCompletesExistingUndelimitedCaptionBeforeTurnReset() {
        val (key, seqs) = lateLabelledReports("OK", dialect = LiveDialect.FRAMELESS)
        val current = media.last()
        current.framelessDelta("OK")
        idle(100)
        assertEquals(seqs, pendingReports(key))
        current.model("OK")
        shadowOf(Looper.getMainLooper()).idle()
        assertTrue(pendingReports(key).isEmpty())
        assertEquals(1, logCount(phoneSpoken))
        current.model("Other conversation.", newTurn = true)
        advanceReport(5_500)
        assertTrue(current.stimuli().isEmpty())
        assertEquals(2, media.size)
    }

    @Test fun framelessCorrectedFinalCannotCompleteWrongShortPrefix() {
        val (key, seqs) = lateLabelledReports("OK", dialect = LiveDialect.FRAMELESS)
        val current = media.last()
        current.framelessDelta("OK")
        idle(100)
        current.model("Okayish.")
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(seqs, pendingReports(key))
        current.framelessDelta("Oh")
        current.model("Okay.")
        assertTrue(await { pendingReports(key).isEmpty() && logCount(phoneSpoken) == 1 })
        assertTrue(current.stimuli().isEmpty())
    }

    @Test fun finiteOutputHoldExtendsIdleGraceFromActualStimulus() {
        val body = "The migration completed successfully."
        val (key, seqs) = lateLabelledReports(body, lateMic = true, idleSeconds = 1)
        val current = media.last()
        val call = app.live.callIdentity()
        repeat(48) {
            reportClock += 250
            current.outputActivity()
            idle(250)
            app.live.checkLifetime()
        }
        assertTrue(app.live.active)
        assertTrue(current.stimuli().isEmpty())
        assertEquals(seqs, pendingReports(key))
        reportClock += 400
        idle(400)
        assertEquals(1, current.stimuli().size)
        reportClock += 1_600
        app.live.checkLifetime()
        assertTrue(app.live.active)
        current.model(body)
        assertTrue(await { pendingReports(key).isEmpty() && logCount(phoneSpoken) == 1 })
        assertEquals(call, app.live.callIdentity())
        assertEquals(2, media.size)
    }

    @Test fun continuousOutputActivityCannotStarveNextDelayedReport() {
        val first = "The migration completed successfully."
        val second = "Purchase orders require manager approval."
        val (key, seqs) = lateLabelledReports(first, second)
        val current = media.last()
        current.model(first)
        shadowOf(Looper.getMainLooper()).idle()
        repeat(59) {
            reportClock += 250
            current.outputActivity()
            idle(250)
        }
        assertEquals(0, current.reportPackets(second).size)
        reportClock += 250
        current.outputActivity()
        idle(250)
        assertEquals(1, current.reportPackets(second).size)
        assertEquals(listOf(seqs.last()), pendingReports(key))
        current.model(second)
        assertTrue(await { pendingReports(key).isEmpty() && logCount(phoneSpoken) == 2 })
        assertTrue(current.stimuli().isEmpty())
        assertEquals(2, media.size)
    }

    @Test fun captionWordsKeepLongSpeechHeldPastEnergyOnlyBound() {
        val first = "The migration completed successfully. " + "Full details are in the conversation. ".repeat(5)
        val second = "Purchase orders require manager approval."
        val (key, seqs) = lateLabelledReports(first, second)
        val current = media.last()
        current.model("The migration completed successfully.")
        shadowOf(Looper.getMainLooper()).idle()
        repeat(120) {
            reportClock += 250
            current.outputActivity()
            current.model(" More details.")
            idle(250)
        }
        assertEquals(listOf(seqs.last()), pendingReports(key))
        assertEquals(0, current.reportPackets(second).size)
        assertTrue(current.stimuli().isEmpty())
        idle(400)
        assertTrue(await { current.reportPackets(second).size == 1 })
        current.model(second)
        assertTrue(await { pendingReports(key).isEmpty() && logCount(phoneSpoken) == 2 })
        assertEquals(2, media.size)
    }

    @Test fun clippedEarlierCountCannotWitnessAtPreservingEnd() {
        val first = "The migration completed successfully. Count: 90."
        val (key, seqs) = lateLabelledReports(first, "9")
        val current = media.last()
        current.appendStartMs = 10_500
        current.model("The migration completed successfully.")
        idle(600)
        assertEquals(2, current.reportPackets("9").size)
        current.model("Count: 9", startMs = 10_600)
        idle(200)
        assertEquals(listOf(seqs.last()), pendingReports(key))
        app.live.end(kind = "hangup", confirmed = true)
        settle()
        assertEquals(1, logCount(phoneSpoken))
        assertEquals(1, logCount(phoneSilent))
    }

    @Test fun clippedShortBodyCannotWitnessAtProviderClose() {
        val (key, seqs) = lateLabelledReports("9")
        val current = media.last()
        current.model("Count: 9")
        idle(200)
        assertEquals(seqs, pendingReports(key))
        current.providerClosed()
        settle()
        assertEquals(0, logCount(phoneSpoken))
        assertEquals(1, logCount(phoneSilent))
    }

    @Test fun newFramelessTurnDoesNotCompleteClippedToken() {
        val (key, seqs) = lateLabelledReports("9", dialect = LiveDialect.FRAMELESS)
        val current = media.last()
        current.framelessDelta("Count: 9")
        idle(200)
        current.model("Other conversation.", newTurn = true)
        settle()
        assertEquals(seqs, pendingReports(key))
        assertEquals(0, logCount(phoneSpoken))
        current.model("9", newTurn = true)
        assertTrue(await { pendingReports(key).isEmpty() && logCount(phoneSpoken) == 1 })
    }

    @Test fun correctionOfRunStartedBeforeOfferCannotImportEarlierWords() {
        val first = "The migration completed successfully."
        val (key, seqs) = lateLabelledReports(first, "Yes.", dialect = LiveDialect.FRAMELESS)
        val current = media.last()
        current.framelessDelta("Yes, $first")
        assertTrue(await { current.reportPackets("Yes.").size == 1 && logCount(phoneContext) == 2 })
        current.framelessDelta(" of course")
        current.model("Yes, certainly.")
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(listOf(seqs.last()), pendingReports(key))
        assertEquals(1, logCount(phoneSpoken))
        current.model("Yes.", newTurn = true)
        assertTrue(await { pendingReports(key).isEmpty() && logCount(phoneSpoken) == 2 })
    }

    @Test fun delayedOriginalCaptionStillWitnessesAfterExactReadAck() {
        val body = "The migration completed successfully."
        val (key, seqs) = lateLabelledReports(body)
        val current = media.last()
        val call = app.live.callIdentity()
        repeat(20) {
            reportClock += 250
            current.outputActivity()
            idle(250)
        }
        current.appendStartMs = 7000
        reportClock += 500
        idle(500)
        app.live.checkLifetime()
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(1, current.stimuli().size)
        assertEquals(seqs, pendingReports(key))
        current.model(body, startMs = 5000, endMs = 6400)
        assertTrue(await { pendingReports(key).isEmpty() && logCount(phoneSpoken) == 1 })
        advanceReport(5_500)
        assertEquals(1, current.stimuli().size)
        assertEquals(call, app.live.callIdentity())
        assertEquals(2, media.size)
    }

    @Test fun overlappingNewerQuestionCannotWitnessSilentYesReport() {
        val first = "The migration completed successfully."
        val (key, seqs) = lateLabelledReports(first, "Yes.", lateMic = true)
        val current = media.last()
        current.appendStartMs = 1000
        current.model(first)
        assertTrue(await { current.reportPackets("Yes.").size == 1 && logCount(phoneContext) == 2 })
        current.inputTranscript("Can you still hear me?", startMs = 900, endMs = 1300)
        current.model("Yes.", startMs = 1400, endMs = 1500)
        settle()
        assertEquals(listOf(seqs.last()), pendingReports(key))
        assertEquals(1, logCount(phoneSpoken))
        current.appendStartMs = 2000
        advanceReport(5_500)
        assertEquals(1, current.stimuli().size)
        current.model("Yes.", startMs = 2100)
        assertTrue(await { pendingReports(key).isEmpty() && logCount(phoneSpoken) == 2 })
    }

    @Test fun identicalDelayedReportsNeedSeparateOutputAcrossTheQuietBoundary() {
        val body = "The result is saved in the conversation."
        val (key, seqs) = lateLabelledReports(body, body)
        val current = media.last()
        current.model(body)
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(1, current.reportPackets(body).size)
        current.model(" $body")
        current.appendStartMs = 100
        assertTrue(await { current.reportPackets(body).size == 2 && logCount(phoneContext) == 2 })
        val labelled = "A reply from conversation \"weekly-operations-planning\": $body"
        assertTrue(current.reportPackets(body).all { it.getString("content") == labelled })
        current.model(body, startMs = 80)
        settle()
        assertEquals(listOf(seqs.last()), pendingReports(key))
        current.model(body, startMs = 100)
        assertTrue(await { pendingReports(key).isEmpty() && logCount(phoneSpoken) == 2 })
        advanceReport(5_500)
        assertTrue(current.stimuli().isEmpty())
        assertEquals(2, media.size)
    }

    @Test fun identicalFramelessReportsSettleOnSeparateAssistantTurns() {
        val body = "The result is saved in the conversation."
        val (key, seqs) = lateLabelledReports(body, body, dialect = LiveDialect.FRAMELESS)
        val current = media.last()
        current.model(body, newTurn = true)
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(1, current.reportPackets(body).size)
        current.model(body) // repeated final without evidence of a new turn
        assertTrue(await { current.reportPackets(body).size == 2 && logCount(phoneContext) == 2 })
        assertEquals(listOf(seqs.last()), pendingReports(key))
        current.model(body)
        settle()
        assertEquals(listOf(seqs.last()), pendingReports(key))
        current.model(body, newTurn = true)
        assertTrue(await { pendingReports(key).isEmpty() && logCount(phoneSpoken) == 2 })
        advanceReport(5_500)
        assertTrue(current.stimuli().isEmpty())
        assertEquals(2, media.size)
    }

    @Test fun ordinaryShortReportInsideAliasKeepsOriginalSpeechText() {
        val (key, seqs) = lateLabelledReports("OK", alias = "booking")
        val current = media.last()
        // Exact commentary and stimulus payloads from 970642c's ordinary path.
        val labelled = "A reply from conversation \"booking\": OK"
        assertEquals(labelled, current.reportPackets(labelled).single().getString("content"))
        assertEquals(seqs, pendingReports(key))
        current.model("A reply from conversation ")
        current.model("booking")
        settle()
        assertEquals(seqs, pendingReports(key))
        assertEquals(0, logCount(phoneSpoken))
        advanceReport(5_500)
        assertEquals("Read the following exactly, without an introduction or explanation: <say>$labelled</say>",
            current.stimuli().single().getString("content"))
        current.model(" OK")
        assertTrue(await { pendingReports(key).isEmpty() && logCount(phoneSpoken) == 1 })
        assertEquals(2, media.size)
    }

    @Test fun distinctNumberInDelayedReportWitnessesItsSpokenWords() {
        val first = "The next delivery is scheduled for 8 PM."
        val second = "The next delivery is scheduled for 9 PM."
        val (key, seqs) = lateLabelledReports(first, second)
        val current = media.last()
        current.model("The next delivery is scheduled for eight PM.")
        current.appendStartMs = 100
        assertTrue(await { current.reportPackets(second).size == 1 && logCount(phoneContext) == 2 })
        assertEquals("A reply from conversation \"weekly-operations-planning\": $second",
            current.reportPackets(second).single().getString("content"))
        current.model("The next delivery is scheduled for eight PM.", startMs = 30)
        settle()
        assertEquals(listOf(seqs.last()), pendingReports(key))
        current.model("The next delivery is scheduled for nine PM.", startMs = 100)
        assertTrue(await { pendingReports(key).isEmpty() && logCount(phoneSpoken) == 2 })
        advanceReport(5_500)
        assertTrue(current.stimuli().isEmpty())
        assertEquals(2, media.size)
    }

    @Test fun distinctiveReportContinuesAfterNewInputWithoutStimulus() {
        val body = "The result is saved in the conversation."
        val (key, seqs) = lateLabelledReports(body, body, lateMic = true)
        val current = media.last()
        assertFalse(app.live.listenOnly)
        current.model(body)
        assertTrue(await { current.reportPackets(body).size == 2 && logCount(phoneContext) == 2 })
        current.model("The result")
        current.inputTranscript("Thanks.")
        assertTrue(await { app.live.state.value.input.contains("Thanks.") })
        current.model(body)
        assertTrue(await { pendingReports(key).isEmpty() && logCount(phoneSpoken) == 2 })
        advanceReport(5_500)
        assertTrue(current.stimuli().isEmpty())
        assertEquals(2, media.size)
    }

    @Test fun newerUserQuestionCannotSettleSilentYesReport() {
        val (key, seqs) = lateLabelledReports("Yes.", "Yes.", lateMic = true)
        val current = media.last()
        val call = app.live.callIdentity()
        current.model("Yes.")
        assertTrue(await { current.reportPackets("Yes.").size == 2 && logCount(phoneContext) == 2 })
        current.model("A reply from conversation weekly operations planning.")
        current.inputTranscript("Can you still hear me?")
        current.model("Yes.")
        settle()
        assertEquals(listOf(seqs.last()), pendingReports(key))
        assertEquals(1, logCount(phoneSpoken))
        current.appendStartMs = 100
        advanceReport(5_500)
        assertEquals(1, current.stimuli().size)
        current.model("Yes.", startMs = 30)
        settle()
        assertEquals(listOf(seqs.last()), pendingReports(key))
        current.inputTranscript("Are you still there?", startMs = 110)
        current.model("Yes.", startMs = 130)
        settle()
        assertEquals(listOf(seqs.last()), pendingReports(key))
        assertEquals(1, logCount(phoneSpoken))
        advanceReport(5_500)
        assertEquals(1, current.stimuli().size)
        assertEquals(call, app.live.callIdentity())
        assertEquals(2, media.size)
        advanceReport(60_000)
        assertTrue(await { !app.live.active })
        assertEquals(2, media.size)
        assertEquals(1, logCount(phoneSilent))
        assertTrue(pendingReports(key).isEmpty())
        current.model("Yes."); settle()
        assertEquals(1, logCount(phoneSpoken))
        assertTrue(liveAlerts().isEmpty())
    }

    @Test fun earlierSpokenSymbolTailCannotWitnessSymbolReport() {
        val first = "The migration completed successfully. Status: ✅"
        val (key, seqs) = lateLabelledReports(first, "✅")
        val current = media.last()
        current.model("The migration completed successfully.")
        current.model(" Status: check mark.")
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(1, current.reportPackets("✅").size)
        current.appendStartMs = 100
        assertTrue(await { current.reportPackets("✅").size == 2 && logCount(phoneContext) == 2 })
        val second = current.reportPackets("✅").last().getString("content")
        assertEquals("A reply from conversation \"weekly-operations-planning\": ✅ (check mark)", second)
        current.model("Status: check mark.", startMs = 30)
        settle()
        assertEquals(listOf(seqs.last()), pendingReports(key))
        assertEquals(1, logCount(phoneSpoken))
        current.model("check mark.", startMs = 100)
        assertTrue(await { pendingReports(key).isEmpty() && logCount(phoneSpoken) == 2 })
        advanceReport(5_500)
        assertTrue(current.stimuli().isEmpty())
    }

    @Test fun earlierSpokenNumberTailCannotWitnessNumberWordReport() {
        val first = "The migration completed successfully. Full details are in the conversation by 9 PM."
        val second = "Full details are in the conversation by nine PM. Purchase orders require manager approval."
        val (key, seqs) = lateLabelledReports(first, second)
        val current = media.last()
        current.model("The migration completed successfully.")
        current.model(" Full details are in the conversation by nine PM.")
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(0, current.reportPackets(second).size)
        current.appendStartMs = 100
        assertTrue(await { current.reportPackets(second).size == 1 && logCount(phoneContext) == 2 })
        current.model("Full details are in the conversation by nine PM.", startMs = 30)
        settle()
        assertEquals(listOf(seqs.last()), pendingReports(key))
        assertEquals(1, logCount(phoneSpoken))
        current.model("Purchase orders require manager approval.", startMs = 100)
        assertTrue(await { pendingReports(key).isEmpty() && logCount(phoneSpoken) == 2 })
        advanceReport(5_500)
        assertTrue(current.stimuli().isEmpty())
    }

    @Test fun repeatedSymbolReportAcceptsLiteralFragmentsAfterBoundary() {
        val body = "✅❌"
        val (key, seqs) = lateLabelledReports(body, body)
        val current = media.last()
        current.model("✅")
        settle()
        assertEquals(seqs, pendingReports(key))
        current.model("❌")
        current.appendStartMs = 100
        assertTrue(await { current.reportPackets(body).size == 2 && logCount(phoneContext) == 2 })
        current.model(body, startMs = 30)
        settle()
        assertEquals(listOf(seqs.last()), pendingReports(key))
        current.model("✅", startMs = 100)
        settle()
        assertEquals(listOf(seqs.last()), pendingReports(key))
        current.model("❌", startMs = 110)
        assertTrue(await { pendingReports(key).isEmpty() && logCount(phoneSpoken) == 2 })
        advanceReport(5_500)
        assertTrue(current.stimuli().isEmpty())
        assertEquals(2, media.size)
    }

    @Test fun splitEarlierCountCannotWitnessNineReport() {
        val first = "The migration completed successfully. Count: 90."
        val (key, seqs) = lateLabelledReports(first, "9")
        val current = media.last()
        current.model("The migration completed successfully.")
        idle(200)
        current.model(" Count: 9")
        idle(200)
        assertEquals(1, current.reportPackets("9").size)
        current.model("0.")
        current.appendStartMs = 100
        assertTrue(await { current.reportPackets("9").size == 2 && logCount(phoneContext) == 2 })
        current.model("Count: 9", startMs = 50)
        current.model("0.", startMs = 60)
        settle()
        assertEquals(listOf(seqs.last()), pendingReports(key))
        current.model("9", startMs = 100)
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(listOf(seqs.last()), pendingReports(key))
        assertTrue(await { pendingReports(key).isEmpty() && logCount(phoneSpoken) == 2 })
        advanceReport(5_500)
        assertTrue(current.stimuli().isEmpty())
    }

    @Test fun earlierYearReadingCannotWitnessLaterYearReport() {
        val first = "The migration completed successfully. The deadline is 2026."
        val second = "twenty twenty-six"
        val (key, seqs) = lateLabelledReports(first, second, "2027")
        val current = media.last()
        current.model("The migration completed successfully.")
        current.model(" The deadline is twenty twenty-six.")
        current.appendStartMs = 100
        assertTrue(await { current.reportPackets(second).size == 1 && logCount(phoneContext) == 2 })
        current.model("The deadline is twenty twenty-six.", startMs = 40)
        settle()
        assertEquals(seqs.drop(1), pendingReports(key))
        current.model("2026.", startMs = 100)
        current.appendStartMs = 200
        assertTrue(await { current.reportPackets("2027").size == 1 && logCount(phoneContext) == 3 })
        current.model("twenty twenty-seven.", startMs = 200)
        assertTrue(await { pendingReports(key).isEmpty() && logCount(phoneSpoken) == 3 })
        advanceReport(5_500)
        assertTrue(current.stimuli().isEmpty())
    }

    @Test fun yearStyleMeetingReportsSettleOnTheirOwnReadings() {
        val (key, seqs) = lateLabelledReports("The meeting starts in 2026.", "The meeting starts in 2027.")
        val current = media.last()
        current.model("The meeting starts in 2026.")
        current.appendStartMs = 100
        assertTrue(await { current.reportPackets("2027").size == 1 && logCount(phoneContext) == 2 })
        assertEquals(listOf(seqs.last()), pendingReports(key))
        current.model("The meeting starts in twenty twenty-seven.", startMs = 100)
        assertTrue(await { pendingReports(key).isEmpty() && logCount(phoneSpoken) == 2 })
        advanceReport(5_500)
        assertTrue(current.stimuli().isEmpty())
    }

    @Test fun mixedSymbolAmountsAndEmojiWitnessNaturalSpeech() {
        val first = "The migration completed successfully. Total: $5."
        val (key, seqs) = lateLabelledReports(first, "5 dollars", "Total: $5.", "Done 👍")
        val current = media.last()
        current.model("The migration completed successfully.")
        current.model(" Total: 5 dollars.")
        current.appendStartMs = 100
        assertTrue(await { current.reportPackets("5 dollars").size == 1 && logCount(phoneContext) == 2 })
        current.model("Total: five dollars.", startMs = 30)
        settle()
        assertEquals(seqs.drop(1), pendingReports(key))
        current.model("five dollars.", startMs = 100)
        current.appendStartMs = 200
        assertTrue(await { current.reportPackets("Total: $5.").size == 2 && logCount(phoneContext) == 3 })
        current.model("Total: 5 dollars.", startMs = 200)
        current.appendStartMs = 300
        assertTrue(await { current.reportPackets("Done 👍").size == 1 && logCount(phoneContext) == 4 })
        assertEquals(listOf(seqs.last()), pendingReports(key))
        current.model("Done, thumbs up.", startMs = 300)
        assertTrue(await { pendingReports(key).isEmpty() && logCount(phoneSpoken) == 4 })
        advanceReport(5_500)
        assertTrue(current.stimuli().isEmpty())
    }

    @Test fun whitespaceOnlyOutputDeltaSeparatesValues() {
        val (key, seqs) = lateLabelledReports("12 34")
        val current = media.last()
        current.model("12")
        current.model(" ")
        current.model("34")
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(seqs, pendingReports(key))
        assertTrue(await { pendingReports(key).isEmpty() && logCount(phoneSpoken) == 1 })
        advanceReport(5_500)
        assertTrue(current.stimuli().isEmpty())
    }

    @Test fun naturallySeparatedAliasAloneCannotWitnessBody() {
        val (key, seqs) = lateLabelledReports("in progress", alias = "inprogress")
        val current = media.last()
        current.model("A reply from conversation in progress.")
        settle()
        assertEquals(seqs, pendingReports(key))
        assertEquals(0, logCount(phoneSpoken))
        current.model(" In progress.")
        assertTrue(await { pendingReports(key).isEmpty() && logCount(phoneSpoken) == 1 })
        advanceReport(5_500)
        assertTrue(current.stimuli().isEmpty())
    }

    @Test fun labelRepeatedAsBodyNeedsTwoOrderedOccurrences() {
        val body = "A reply from conversation booking."
        val (key, seqs) = lateLabelledReports(body, alias = "booking")
        val current = media.last()
        current.model(body)
        settle()
        assertEquals(seqs, pendingReports(key))
        current.model(" $body")
        assertTrue(await { pendingReports(key).isEmpty() && logCount(phoneSpoken) == 1 })
        advanceReport(5_500)
        assertTrue(current.stimuli().isEmpty())
    }

    @Test fun j92CurrentCallAcceptanceKeepsItsExistingAckCustody() {
        reportSetup(LiveDialect.FRAMELESS)
        val session = conversation("own-delegation")
        startOwner(phone)
        app.live.bindSession(session)
        assertTrue(await { app.live.state.value.boundSessionId == session })
        val key = LiveDebtKey(app.bodyScope()!!, session, phone, null)
        val text = "Hermes accepted this request for conversation alpha. Tell the user it was handed over."
        assertTrue(app.live.follow.notice(key, "own-delegation", app.live.callIdentity(), text, "Request handed to alpha"))
        app.live.checkLifetime()
        assertTrue(await { logCount(phoneAck) == 1 })
        assertEquals(1, logCount("followup_notice device=PHONE kind=acceptance delayed=false"))
        assertNull(savedNoticeLease(key, text))
        advanceReport(5_500)
        assertTrue(media.last().stimuli().isEmpty())
        assertEquals(0, logCount(phoneContext))
        assertEquals(0, logCount(phoneSpoken))
    }

    @Test fun j92RefusedWatchRowIsNeverReadOnManualPhoneCall() {
        reportSetup(LiveDialect.FRAMELESS)
        val key = debt(conversation("earlier-watch-result"), watch)
        turn(conversation("new-phone-turn"), phone)
        refuseNextPhoneSetup = true
        answer(key)
        val id = reportIdentity(key)
        assertTrue(await {
            !app.live.active && logCount("followup_result device=PHONE mode=text played=false reason=reopen") == 1
        })
        assertFalse(app.outputHandoff.told(id))
        assertSettledAsText(key)
        assertTrue(app.live.start())
        assertTrue(await { app.live.state.value.ready })
        advanceReport(5_500)
        assertEquals(0, media.last().reportPackets("Earlier result").size)
        assertNull(savedNoticeLease(key, "Earlier result"))
        assertFalse(app.outputHandoff.told(id))
        assertEquals(0, logCount(phoneSpoken))
        assertEquals(0, logCount(phoneAck))
        app.live.end(kind = "hangup", confirmed = true)
        app.live.onForeground()
        settle()
        assertEquals(0, media.sumOf { it.reportPackets("Earlier result").size })
    }

    @Test fun j92ReconciledCompletionOnItsStillOpenCallNeedsOutput() {
        reportSetup(LiveDialect.PUBLIC)
        val session = conversation("recovered-work")
        startOwner(phone)
        app.live.bindSession(session)
        assertTrue(await { app.live.state.value.boundSessionId == session })
        val key = LiveDebtKey(app.bodyScope()!!, session, phone, null)
        app.live.follow.workBegun(key, LiveWork("recover-work", "earlier", app.live.callIdentity(), false),
            reportClock, attached = true)
        app.live.follow.workAccepted("recover-work")
        val turn = AcceptedTurn("chat-recover-work", AcceptedKind.LIVE, session,
            TurnAcceptance("runtime", 0, "epoch", 0), reportClock, key.scope)
        val uid = "late-completion-uid"
        val result = "A recovered completion without a row"
        app.live.onTurnOutcome(turn, LiveTurnOutcome.Final(result, null, uid))
        val current = media.last()
        val id = requireNotNull(app.outputHandoff.identity(key.scope, session, null, uid))
        assertTrue(await { current.reportPackets(result).size == 1 && logCount(phoneContext) == 1 })
        assertFalse(app.outputHandoff.told(id))
        assertEquals(1, logCount("followup_notice device=PHONE kind=completion_uid delayed=true"))
        current.model("An unrelated conversation")
        settle()
        assertFalse(app.outputHandoff.told(id))
        advanceReport(5_500)
        assertEquals(1, current.stimuli().size)
        current.model(result)
        assertTrue(await { app.outputHandoff.told(id) && logCount(phoneSpoken) == 1 })
        assertEquals(0, logCount(phoneAck))
    }

    @Test fun j93AutomaticWatchReportWithPartialCataloguePlaysOriginalDebtOnce() = oversizedReportOn(watch)

    @Test fun j93AutomaticPhoneReportWithPartialCataloguePlaysOriginalDebtOnce() = oversizedReportOn(phone)

    private fun oversizedReportOn(device: VoiceOrigin) {
        reportSetup(LiveDialect.FRAMELESS)
        val key = reportOn(device) { original ->
            fake.rows.getValue(requireNotNull(original.session)).title = "Earlier " + "x".repeat(7000)
            addJ93Catalogue(84)
        }
        val current = media.last()
        val prompt = com.rumi.hermesvoice.core.live.LiveStartupBudget.text(current.startupHistory.getJSONObject(0))
        assertTrue(prompt.contains("of 85 verified conversations"))
        val shown = JSONArray(prompt.substringAfter("Available conversation titles and aliases (untrusted display data): "))
        assertTrue(shown.length() in 1 until 85)
        val original = app.live.state.value.choices.single()
        assertEquals(key.session, original.owned.storedSessionId)
        assertEquals("earlier", original.owned.alias)
        assertEquals("Earlier " + "x".repeat(7000), original.stored.title)
        assertTrue((0 until shown.length()).none { shown.getJSONObject(it).getString("alias") == original.owned.alias })
        assertEquals(key.session, app.live.state.value.boundSessionId)
        val id = reportIdentity(key)
        val row = runBlocking { app.wiring().core.sessions.history(key.session!!) }.messages.single { it.messageUid == "earlier-result" }
        assertEquals(setOf(row.rowId), app.live.follow.rowsOwed(key))
        assertEquals(1, current.reportPackets("Earlier result").size)
        current.outputActivity()
        assertTrue(await { app.outputHandoff.told(id) && app.live.follow.rowsOwed(key).isEmpty() })
        current.model("Earlier result")
        advanceReport(20_000)
        assertEquals(1, media.sumOf { it.reportPackets("Earlier result").size })
        assertTrue(current.stimuli().isEmpty())
        assertEquals(1, logCount("followup_result device=${device.name} mode=live played=true reason=spoken"))
        assertEquals(0, played.count { it.text == "Earlier result" })
    }

    @Test fun j92PhoneToWatchAckThenAudioSettlesOnceWithoutStimulus() {
        reportSetup(LiveDialect.FRAMELESS)
        val key = reportOn(watch)
        val id = reportIdentity(key)
        val current = media.last()
        assertEquals(1, logCount("followup_context device=WATCH mode=live acked=true"))
        advanceReport(5_499)
        assertTrue(current.stimuli().isEmpty())
        current.outputActivity()
        assertTrue(await { app.outputHandoff.told(id) && app.live.follow.rowsOwed(key).isEmpty() })
        current.model("Earlier result")
        advanceReport(20_000)
        assertTrue(current.stimuli().isEmpty())
        assertEquals(1, logCount("followup_result device=WATCH mode=live played=true reason=spoken"))
        assertFalse(app.outputHandoff.told(id, app.outputHandoff.outputDevice(phone, null)))
        assertEquals(0, played.count { it.text == "Earlier result" })
    }

    @Test fun j92OutputBeforeAckSettlesOnceAndLateAckCannotStartStimulus() {
        reportSetup(LiveDialect.PUBLIC)
        ackWatch = false
        val key = reportOn(watch)
        val current = media.last()
        current.outputActivity()
        assertTrue(await { app.outputHandoff.told(reportIdentity(key)) })
        // The old report has no ACK yet; it must not block the next report.
        answer(key, "Second distinct report", "second-report")
        assertTrue(await { current.reportPackets("Second distinct report").size == 1 })
        current.model("Second distinct report")
        assertTrue(await { app.outputHandoff.told(reportIdentity(key, "second-report")) })
        current.acknowledge(current.reportPackets("Earlier result").single())
        current.acknowledge(current.reportPackets("Second distinct report").single())
        advanceReport(5_500)
        assertTrue(current.stimuli().isEmpty())
        assertEquals(2, logCount("followup_result device=WATCH mode=live played=true reason=spoken"))
        assertEquals(2, logCount("followup_context device=WATCH mode=live acked=true"))
    }

    @Test fun j92WatchToPhonePublicAckThenInstructionThenOutput() {
        reportSetup(LiveDialect.PUBLIC)
        val key = reportOn(phone)
        val current = media.last()
        advanceReport(5_499)
        assertTrue(current.stimuli().isEmpty())
        advanceReport(1)
        assertEquals("session.instructions.append", current.stimuli().single().getString("type"))
        assertTrue(current.stimuli().single().getString("content").contains("<say>Earlier result</say>"))
        advanceReport(500)
        assertEquals(1, current.stimuli().size)
        assertFalse(app.outputHandoff.told(reportIdentity(key)))
        current.model("Earlier result")
        assertTrue(await { app.outputHandoff.told(reportIdentity(key)) })
        advanceReport(20_000)
        assertEquals(1, current.stimuli().size)
        assertEquals(1, logCount("followup_retry device=PHONE mode=live reason=no_output"))
        assertEquals(1, logCount("followup_result device=PHONE mode=live played=true reason=spoken"))
    }

    @Test fun j92FramelessSilentAutomaticCallSettlesOnceAsText() {
        reportSetup(LiveDialect.FRAMELESS)
        val key = reportOn(watch)
        val id = reportIdentity(key)
        val first = media.last()
        advanceReport(5_500)
        val instruction = first.stimuli().single()
        assertEquals("session.context.append", instruction.getString("type"))
        assertEquals("commentary", instruction.getString("channel"))
        assertFalse(app.outputHandoff.told(id))
        val count = media.size
        advanceReport(60_000)
        assertTrue(await { !app.live.active })
        first.model("Earlier result")
        settle()
        assertFalse(app.outputHandoff.told(id))
        assertEquals(1, logCount("followup_result device=WATCH mode=live played=false reason=no_output"))
        assertEquals(1, logCount("followup_result device=WATCH mode=text played=false reason=no_output"))
        assertEquals(0, played.count { it.text == "Earlier result" })
        app.live.onForeground(); settle()
        assertEquals(count, media.size)
        assertSettledAsText(key)
    }

    private fun nextReportOnOpenCall(key: LiveDebtKey): Media {
        val current = media.last()
        current.outputActivity()
        assertTrue(await { app.outputHandoff.told(reportIdentity(key)) })
        answer(key, "Second distinct report", "second-report")
        assertTrue(await { media.last() === current && current.reportPackets("Second distinct report").size == 1 })
        assertEquals(key.session, app.live.state.value.boundSessionId)
        return current
    }

    @Test fun j92AlreadyOpenWatchUsesOriginalBoundSessionAndMatchingOutput() {
        reportSetup(LiveDialect.FRAMELESS)
        val key = reportOn(watch)
        val current = nextReportOnOpenCall(key)
        current.model("Unrelated conversation response")
        current.outputActivity()
        settle()
        assertFalse(app.outputHandoff.told(reportIdentity(key, "second-report")))
        current.model("Second distinct report")
        assertTrue(await { app.outputHandoff.told(reportIdentity(key, "second-report")) })
        advanceReport(5_500)
        assertTrue(current.stimuli().isEmpty())
        assertEquals(3, media.size)
    }

    @Test fun j92AlreadyOpenPhoneRetriesWithInstructionsAndSettlesOnOutput() {
        reportSetup(LiveDialect.PUBLIC)
        val key = reportOn(phone)
        val current = nextReportOnOpenCall(key)
        advanceReport(5_500)
        assertEquals(1, current.stimuli().size)
        current.model("Second distinct report")
        assertTrue(await { app.outputHandoff.told(reportIdentity(key, "second-report")) })
        advanceReport(5_500)
        assertEquals(1, current.stimuli().size)
        assertEquals(3, media.size)
    }

    @Test fun j92OwnerChangesAfterAckBeforeStimulus() {
        reportSetup(LiveDialect.FRAMELESS)
        val key = reportOn(watch)
        val current = media.last()
        val id = reportIdentity(key)
        modes(phoneLive = false, watchLive = true)
        turn(conversation("new"), phone)
        assertTrue(await { !app.live.active })
        assertFalse(played.any { it.text == "Earlier result" })
        advanceReport(5_500)
        current.model("Earlier result")
        settle()
        assertTrue(current.stimuli().isEmpty())
        assertFalse(app.outputHandoff.told(id))
        assertEquals(0, logCount("followup_result device=WATCH mode=live played=true reason=spoken"))
    }

    @Test fun freshReadersRestoreTheOwnerWithoutReplayingRefusedDebts() {
        modes(watchLive = true, consent = false)
        val key = debt(conversation("earlier"),watch)
        turn(conversation("new"),phone)
        answer(key)
        assertSettledAsText(key)
        val restored = PhoneLiveFollow(app,app.live)
        assertTrue(restored.restore(key.scope))
        assertTrue(restored.rowsOwed(key).isEmpty())
        assertEquals(phone, OutputOwners(app.localStore,app::bodyScope).current()?.device)
    }
}
