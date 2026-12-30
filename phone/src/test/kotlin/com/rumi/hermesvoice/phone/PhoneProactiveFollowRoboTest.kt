package com.rumi.hermesvoice.phone

import android.Manifest
import android.app.Notification
import android.app.NotificationManager
import com.rumi.hermesvoice.core.VoiceOrigin
import com.rumi.hermesvoice.core.Gear
import com.rumi.hermesvoice.core.FakeDevices
import com.rumi.hermesvoice.core.headset.HeadsetPolicy
import com.rumi.hermesvoice.core.headset.VoiceOutput
import com.rumi.hermesvoice.core.settings.WatchSettings
import com.rumi.hermesvoice.core.voice.*
import com.rumi.hermesvoice.phone.live.LiveRoute
import com.rumi.hermesvoice.phone.live.LiveTransport
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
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
class PhoneProactiveFollowRoboTest : PhoneRoboBase() {
    private lateinit var router: String
    private val phone = OutputOwner(VoiceOrigin.PHONE)
    private val manager get() = app.getSystemService(NotificationManager::class.java)

    @Before fun setup() {
        baseSetUp()
        shadowOf(app).grantPermissions(Manifest.permission.POST_NOTIFICATIONS, Manifest.permission.RECORD_AUDIO)
        ShadowLog.clear()
        router = runBlocking { app.wiring().core.sessions.ensureRoutingSession().storedSessionId }
    }

    @After fun teardown() {
        app.proactiveFollow.stop()
        app.live.end(kind = "signout")
        settle()
        baseTearDown()
    }

    private fun logs() = ShadowLog.getLogsForTag("HermesProactive").map { it.msg }
    private fun notifiedText() = manager.activeNotifications.map { it.notification.extras.getCharSequence(Notification.EXTRA_TEXT)?.toString() }

    private fun begin(owner: OutputOwner = phone, typed: Boolean = false) {
        val scope = app.bodyScope()!!
        if (typed) {
            val input = requireNotNull(app.replyInput.beginTyped(scope))
            assertTrue(app.replyInput.persistBeforeTyped(scope, input))
            app.replyInput.acceptedTyped(scope, input, owner)
        } else app.replyInput.voiceAccepted(scope, owner)
        assertTrue(await { logs().any { it.contains("baseline=") && !it.endsWith("baseline=0") } })
        assertTrue(app.proactiveFollow.active)
        assertEquals(router, app.proactiveFollow.activeRoutingSessionId)
        assertFalse(app.live.active)
    }

    private fun foreign(text: String, uid: String) {
        fake.injectRow(router, "user", "foreign request")
        fake.injectFinalRow(router, text, 1_800_000_000.0, uid)
    }

    @Test fun idleTypedReaderIgnoresBaselineOwnAndStructuredRowsAndStopsOnSignout() {
        foreign("Old answer", "old")
        val observations = mutableListOf<String>()
        app.proactiveFollow.diagnosticObserver = { observations += it }
        begin(typed = true)
        val baseline = app.proactiveFollow.activeHistoryFrontier!!
        assertTrue(baseline > 0)
        assertTrue("proactive_baseline row_id=$baseline" in observations)
        assertFalse(app.live.follow.armed())
        val frame = RoutingContract.buildRoutingPrompt("request", DestinationAllowlist.create(emptyList(), router))
        fake.injectRow(router, "user", frame, displayContent = "request")
        fake.injectFinalRow(router, "own answer", 1_800_000_001.0, "own")
        foreign("""{"action":"no_work"}""", "structured")
        foreign("Actual message", "actual")
        assertTrue(await { "Actual message" in notifiedText() })
        assertFalse("Old answer" in notifiedText())
        assertFalse("own answer" in notifiedText())
        assertTrue(logs().any { it.contains("mode=silent outcome=notified") })
        assertTrue(logs().any { it.contains("own=1") && it.contains("structured=1") && it.contains("actual=1") })
        val rows = runBlocking { app.wiring().core.sessions.routingAlertHistory(router, 100, 0).messages }
        val actual = rows.single { it.text == "Actual message" }.rowId
        val own = rows.single { it.text == "own answer" }.rowId
        val structured = rows.single { it.text == """{"action":"no_work"}""" }.rowId
        assertTrue(actual > baseline && own > baseline && structured > baseline)
        assertTrue("proactive_classification row_id=$actual kind=actual" in observations)
        assertTrue("proactive_classification row_id=$own kind=own" in observations)
        assertTrue("proactive_classification row_id=$structured kind=structured" in observations)
        assertEquals(listOf("proactive_delivery device=phone mode=silent outcome=notified row_id=$actual"),
            observations.filter { it.startsWith("proactive_delivery ") })
        assertTrue(observations.all { it in logs() })
        assertFalse(app.live.active)
        app.proactiveFollow.stop(clear = false)
        app.proactiveFollow.start()
        assertTrue(await { logs().any { it.contains("duplicate=8") && it.contains("actual=0") } })
        assertEquals(1, logs().count { it.contains("mode=silent outcome=notified") })
        assertTrue(fake.rawPrompts.isEmpty())
        app.invalidateSessionTitles()
        assertFalse(app.proactiveFollow.active)
        foreign("After sign out", "after")
        idle(5000)
        settle()
        assertFalse("After sign out" in notifiedText())
    }

    @Test fun transcribeDeviceWithoutConsentGetsNotificationAndUnavailableWatchNeverUsesPhone() {
        foreign("Old answer", "old")
        app.settings.saveWatchSettings(WatchSettings(phoneLiveEnabled = false, watchLiveEnabled = false))
        app.laterConsent.enabled = false
        begin()
        foreign("Unplayed message", "unplayed")
        assertTrue(await { "Unplayed message" in notifiedText() })
        assertTrue(logs().any { it.contains("mode=notification outcome=notified") })
        val watch = app.outputHandoff.outputDevice(VoiceOrigin.WATCH, "unreachable-watch")
        app.replyInput.voiceAccepted(app.bodyScope()!!, watch)
        app.laterConsent.enabled = true
        settle()
        foreign("Only Watch", "watch")
        assertTrue(await { logs().any { it.contains("device=watch mode=tts outcome=unavailable") } })
        assertFalse("Only Watch" in notifiedText())
        assertFalse(app.live.active)
    }

    @Test fun idleWindowExpiresAndPhoneTranscribeUsesTheSharedSpeaker() {
        foreign("Old answer", "old")
        app.settings.saveWatchSettings(WatchSettings(phoneLiveEnabled = false, watchLiveEnabled = false))
        app.laterConsent.enabled = true
        val spoken = java.util.concurrent.ConcurrentLinkedQueue<String>()
        val core = app.wiring().core
        app.outputHandoff.installed(core.orchestrator.playbackRoute, core.watchAcks,
            PlaybackSink { _, cue -> spoken += cue.text })
        begin()
        foreign("Spoken once", "tts")
        assertTrue(await { logs().any { it.contains("device=phone mode=tts outcome=played") } })
        assertEquals(listOf("Spoken once"), spoken.toList())
        val now = app.proactiveFollow.wallNow()
        app.proactiveFollow.wallNow = { now + app.settings.laterReplyWindowMillis + 1 }
        assertTrue(await { !app.proactiveFollow.active && logs().any { it.contains("active=false reason=window") } })
        foreign("After window", "expired")
        idle(5000)
        settle()
        assertEquals(listOf("Spoken once"), spoken.toList())
        assertFalse("After window" in notifiedText())
    }

    @Test fun phoneLiveUsesDelayedReportAndProviderOutputEvidence() = liveReport(false)
    @Test fun watchLiveUsesSameReportPathOnWatchOnly() = liveReport(true)
    @Test fun phoneLiveKeepsPlayingAfterProactiveReceipt() = liveReport(false, partialOutput = true)
    @Test fun watchLiveKeepsPlayingAfterProactiveReceipt() = liveReport(true, partialOutput = true)

    @Test fun revokedProactiveWatchAttemptDoesNotStrandOrdinaryNotice() = liveReport(true, revoke = true)

    @Test fun phoneLiveRenewsSourceAfterSlowStartup() = liveReport(false, slow = true)
    @Test fun watchLiveRenewsSourceAfterSlowStartup() = liveReport(true, slow = true)
    @Test fun revokedSourceDuringSlowStartupNeverSpeaks() = liveReport(false, slow = true, sourceRevoked = true)

    @Test fun phoneKnownUnsentFirstLivePacketCanMoveToWatch() = liveReport(false, moveAfterUnsent = true)

    @Test fun selectedPhoneSpeaksWhenTheInputWatchIsAway() = liveReport(false, oppositeOwner = true)
    @Test fun selectedWatchSpeaksDespiteTypedPhoneOwner() = liveReport(true, oppositeOwner = true)

    private fun liveReport(watch: Boolean, revoke: Boolean = false, slow: Boolean = false, sourceRevoked: Boolean = false,
                           moveAfterUnsent: Boolean = false, partialOutput: Boolean = false, oppositeOwner: Boolean = false) {
        if (oppositeOwner) {
            val devices = FakeDevices(listOf(Gear.speaker))
            PhoneApp::class.java.getDeclaredField("headset\$delegate").apply { isAccessible = true }
                .set(app, lazyOf(HeadsetPolicy({ false }, devices) { app.settings.voiceOutput }))
            app.settings.voiceOutput = if (watch) VoiceOutput.Watch else VoiceOutput.Phone
            app.outputHandoff.reachableNodes = { if (watch) listOf("watch-node") else emptyList() }
        }
        foreign("Old answer", "old")
        app.settings.saveWatchSettings(WatchSettings(phoneLiveEnabled = !watch, watchLiveEnabled = watch || moveAfterUnsent))
        val sent = mutableListOf<JSONObject>()
        val tail = "will arrive tomorrow."
        var finishOutput: (() -> Unit)? = null
        var tailObserved = false
        if (partialOutput) app.live.providerTranscriptObserver = { _, caption ->
            if (caption.fragment?.text == tail) tailObserved = true
        }
        val refused = java.util.concurrent.atomic.AtomicBoolean(false)
        val preparing = kotlinx.coroutines.CompletableDeferred<Unit>()
        val entered = kotlinx.coroutines.CompletableDeferred<Unit>()
        var proofClock = android.os.SystemClock.elapsedRealtime()
        if (slow) app.proactiveFollow.sourceNow = { proofClock }
        val media = { device: VoiceOrigin ->
            object : LiveTransport {
                private lateinit var event: (String) -> Unit
                private var mic: ((Boolean) -> Unit)? = null
                override fun observeMicrophone(listener: (Boolean) -> Unit) { mic = listener }
                override suspend fun connect(history: JSONArray, event: (String) -> Unit) {
                    this.event = event
                    if (app.live.automaticCall && (slow || (revoke && app.live.callOrigin() == VoiceOrigin.WATCH))) {
                        entered.complete(Unit)
                        preparing.await()
                    }
                    mic?.invoke(true)
                    event("""{"type":"session.started","session":{"id":"synthetic"}}""")
                }
                override fun sendResult(json: String): com.rumi.hermesvoice.phone.live.LiveSendResult {
                    if (moveAfterUnsent && device == VoiceOrigin.PHONE && json.contains("Important project update")) {
                        refused.set(true)
                        return com.rumi.hermesvoice.phone.live.LiveSendResult.NOT_SENT
                    }
                    return if (send(json)) com.rumi.hermesvoice.phone.live.LiveSendResult.SENT else com.rumi.hermesvoice.phone.live.LiveSendResult.UNKNOWN
                }
                override fun send(json: String): Boolean {
                    val packet = JSONObject(json)
                    sent += packet
                    val type = packet.optString("type")
                    if (type.endsWith(".append")) {
                        event(JSONObject().put("type", type.removeSuffix(".append") + ".appended")
                            .put("event_id", "ack-" + packet.optString("event_id"))
                            .put("client_event_id", packet.optString("event_id")).toString())
                        if (partialOutput && packet.optString("content").contains("Important project update")) {
                            event("""{"type":"session.output_transcript.delta","event_id":"prefix","delta":"Important project update ","start_ms":0,"end_ms":1}""")
                            finishOutput = {
                                event(JSONObject().put("type", "session.output_transcript.delta").put("event_id", "tail")
                                    .put("delta", tail).put("start_ms", 2).put("end_ms", 3).toString())
                            }
                        } else speakTestReport(packet, event)
                    }
                    return true
                }
                override fun mute(muted: Boolean) {}
                override fun output(enabled: Boolean) {}
                override fun silence() {}
                override fun close() {}
            }
        }
        app.live.transportFactory = { media(VoiceOrigin.PHONE) }
        app.live.watchTransportFactory = { _, _ -> media(VoiceOrigin.WATCH) }
        val route = { object : LiveRoute {
            override fun open() = true
            override fun valid() = true
            override fun close() {}
        } }
        app.live.routeFactory = { route() }
        app.live.watchRouteFactory = route
        app.live.admission = { app.live.admitted(it) }
        val owner = if (watch || moveAfterUnsent) {
            assertTrue(startWatchLive("watch-node"))
            app.live.end(kind = "hangup")
            settle()
            if (revoke) {
                app.settings.saveWatchSettings(WatchSettings(phoneLiveEnabled = true, watchLiveEnabled = true))
                app.outputHandoff.voiceActivated(VoiceOrigin.PHONE, null, OutputActivation.TURN, app.bodyScope())
                settle()
            }
            if (moveAfterUnsent) phone else app.outputHandoff.outputDevice(VoiceOrigin.WATCH, "watch-node")
        } else phone
        if (oppositeOwner) begin(if (watch) phone else app.outputHandoff.outputDevice(VoiceOrigin.WATCH, "away"), typed = watch)
        else begin(owner)
        foreign(if (partialOutput) "Important project update $tail" else "Important project update", "report")
        if (moveAfterUnsent) {
            assertTrue(await { refused.get() })
            val destination = app.outputHandoff.outputDevice(VoiceOrigin.WATCH, "watch-node")
            app.replyInput.voiceAccepted(app.bodyScope()!!, destination)
            app.live.inputModeChanged()
            assertTrue(await(15_000) { logs().any { it.contains("device=watch mode=live outcome=played") } })
            assertEquals(1, sent.count { it.toString().contains("Important project update") })
            assertFalse(logs().any { it.contains("device=phone mode=live outcome=played") })
            return
        }
        if (slow) {
            assertTrue(await { entered.isCompleted })
            proofClock += 16_000
            if (sourceRevoked) fake.setCreatedSource(router, "foreign-source")
            preparing.complete(Unit)
            if (sourceRevoked) {
                assertTrue(await { logs().any { it.contains("reason=ownership") } && !app.live.follow.proactiveAttemptWoken() })
                assertFalse(sent.any { it.toString().contains("Important project update") })
                return
            }
        }
        if (revoke) {
            assertTrue(await { app.live.follow.proactiveAttemptWoken() })
            val session = conversation("ordinary-delayed")
            val key = com.rumi.hermesvoice.phone.live.LiveDebtKey(app.bodyScope()!!, session, VoiceOrigin.PHONE, null)
            app.live.follow.workBegun(key, com.rumi.hermesvoice.phone.live.LiveWork("ordinary", "ordinary-delayed",
                "old-call", false), app.live.clockNow(), attached = false)
            assertTrue(app.live.follow.notice(key, "ordinary", "old-call", "Ordinary queued notice", "Ordinary queued notice"))
            app.live.follow.revokeOrigin(VoiceOrigin.WATCH)
            assertFalse(app.live.follow.proactiveAttemptWoken())
            assertFalse(app.live.follow.hasWokenTarget())
            assertTrue(await(15_000) { sent.any { it.toString().contains("Ordinary queued notice") } })
            preparing.complete(Unit)
            return
        }
        assertTrue(await { logs().any { it.contains("device=${owner.device.name.lowercase()} mode=live outcome=played") } })
        assertTrue(sent.any { it.toString().contains("Important project update") })
        assertFalse("Important project update" in notifiedText())
        assertEquals(1, logs().count { it.contains("mode=live outcome=played") })
        val row = runBlocking { app.wiring().core.sessions.routingAlertHistory(router, 100, 0).messages }
            .single { it.messageUid == "report" }.rowId
        assertTrue(await { "proactive_settlement row_id=$row" in logs() })
        val custody = logs().filter { it.startsWith("proactive_watch_sent ") || it.startsWith("proactive_watch_ack ") ||
            it.startsWith("proactive_settlement ") }
        assertEquals(if (watch) listOf("proactive_watch_sent row_id=$row", "proactive_watch_ack row_id=$row",
            "proactive_settlement row_id=$row") else listOf("proactive_settlement row_id=$row"), custody)
        assertTrue(fake.rawPrompts.isEmpty())
        if (partialOutput) {
            // A distinctive prefix establishes the receipt without a completed
            // provider response. The periodic automatic fence must leave media up.
            assertFalse(app.live.follow.armed())
            assertFalse(tailObserved)
            idle(1_000)
            assertTrue(app.live.active)
            requireNotNull(finishOutput).invoke()
            assertTrue(await { tailObserved })
            assertTrue(app.live.active)
            idle(11_000)
            assertFalse(app.live.active)
            assertEquals("idle", app.live.state.value.endReason)
            assertEquals(1, logs().count { it.contains("mode=live outcome=played") })
        }
    }
}
