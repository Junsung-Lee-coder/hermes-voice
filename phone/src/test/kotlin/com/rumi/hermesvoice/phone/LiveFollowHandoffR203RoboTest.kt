package com.rumi.hermesvoice.phone

import android.Manifest
import com.rumi.hermesvoice.core.VoiceOrigin
import com.rumi.hermesvoice.core.settings.WatchSettings
import com.rumi.hermesvoice.phone.live.*
import kotlinx.coroutines.launch
import org.json.JSONArray
import org.json.JSONObject
import org.junit.*
import org.junit.Assert.*
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * PHONE-R2-03: observing a canonical final (actual FinalRecovery ordering) is not a Live handoff. Only observed report output hands it off, so recovery-before-idle cannot consume the late resume, and
 * new arrivals use lossless raw pagination rather than the bounded initial context. Synthetic provider peer.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class LiveFollowHandoffR203RoboTest : PhoneRoboBase() {
    private var now = 1000L
    private val media = ArrayList<Media>()
    private class Media(@Volatile var acking: Boolean) : LiveTransport {
        @Volatile var receive: ((String) -> Unit)? = null
        var mic: ((Boolean) -> Unit)? = null
        val packets = java.util.concurrent.ConcurrentLinkedQueue<String>()
        override fun observeMicrophone(listener: (Boolean) -> Unit) { mic = listener }
        override suspend fun connect(history: JSONArray, event: (String) -> Unit) { receive = event; mic?.invoke(true); event("{\"type\":\"session.started\",\"session\":{\"id\":\"provider\"}}") }
        override fun send(json: String): Boolean {
            packets += json
            val j = JSONObject(json); val type = j.optString("type")
            // The provider's documented context-delivery acknowledgement: it is not speech or playback evidence.
            if (acking && type.endsWith(".append")) receive?.invoke(JSONObject().put("type", type.removeSuffix(".append") + ".appended")
                .put("event_id", "ack-" + j.getString("event_id")).put("client_event_id", j.getString("event_id")).put("start_ms", 0).put("end_ms", 1).toString())
            if (acking) speakTestReport(j, receive)
            return true
        }
        override fun mute(muted: Boolean) { mic?.invoke(!muted) }
        override fun output(enabled: Boolean) {}
        override fun silence() { mic?.invoke(false) }
        override fun close() {}
        fun spoken(text: String) = packets.count { val j = JSONObject(it); j.optString("type") == "session.commentary.append" && j.optString("content").contains(text) }
        fun context(text: String) = packets.indexOfFirst { JSONObject(it).optString("content").contains(text) }
    }
    @Volatile private var acking = true
    @Volatile private var holdPoll: String? = null
    @Volatile private var pollEntered = CountDownLatch(1)
    @Volatile private var pollGate = CountDownLatch(1)
    @Before fun setUp() {
        baseSetUp(); shadowOf(app).grantPermissions(Manifest.permission.RECORD_AUDIO)
        app.live.monotonicMs = { now }
        app.live.transportFactory = { Media(acking).also { media += it } }
        app.live.routeFactory = { object : LiveRoute { override fun open() = true; override fun valid() = true; override fun close() {} } }
        app.live.admission = { app.live.admitted(it) }
        // Holds only the active controller's own (non-reconciliation) poll of the bound conversation.
        fake.messagesHook = { id, _, _ ->
            if (holdPoll == id && app.live.state.value.active) { holdPoll = null; pollEntered.countDown(); pollGate.await(15, TimeUnit.SECONDS) }
            0
        }
        // These resumes are about the microphone: the owner's late-reply opt-in, under current admission.
        app.live.backgroundMicAdmitted = { true }
        app.settings.saveWatchSettings(WatchSettings(phoneLiveEnabled = true, lateReplyLiveMic = true))
    }
    @After fun tearDown() { pollGate.countDown(); app.live.end(); settle(); baseTearDown() }
    private fun ready(target: String) {
        assertTrue(app.live.start()); assertTrue(await { app.live.state.value.ready && app.live.state.value.inputActive })
        app.live.bindSession(target); assertTrue(await { app.live.state.value.boundSessionId == target })
    }
    private fun idleLive() { now += app.settings.watchSettings().liveIdleSeconds * 1000; app.live.checkLifetime(); assertFalse(app.live.active); assertEquals("idle", app.live.state.value.endReason) }
    private fun reconcile() {
        val done = java.util.concurrent.atomic.AtomicBoolean(false)
        app.appScope.launch { try { app.finalRecovery.reconcile() } finally { done.set(true) } }
        assertTrue("actual canonical reconciliation returned", await { done.get() })
    }

    @Test fun recoveryObservationBeforeIdleDoesNotConsumeTheLateLiveAndMicrophoneResume() {
        val target = conversation("alpha"); ready(target)
        pollEntered = CountDownLatch(1); pollGate = CountDownLatch(1); holdPoll = target
        try {
            assertTrue("the controller's next own poll is held before it can append anything", await { pollEntered.count == 0L })
            fake.injectFinalRow(target, "late-R-final", 1_800_000_000.0, "late-r")
            reconcile(); settle() // FinalRecovery's posted observation of R runs while Live is still active
            assertTrue(app.live.active); assertEquals(1, media.size); assertEquals(0, media[0].spoken("late-R-final"))
            idleLive()
        } finally { pollGate.countDown() }
        reconcile()
        assertTrue("an observed but never handed-off final still resumes Live and the origin microphone",
            await { media.size == 2 && app.live.state.value.ready && app.live.state.value.inputActive && app.live.state.value.boundSessionId == target })
        assertTrue(await { media.last().spoken("late-R-final") == 1 })
        reconcile(); app.finalRecovery.requestReconcile(); settle()
        assertEquals("the exact identity resumes once", 2, media.size); assertEquals(1, media.last().spoken("late-R-final"))
        assertEquals(0, media[0].spoken("late-R-final"))
        assertTrue(fake.prompts.isEmpty()); assertEquals(0, fake.speakRequests.get())
    }

    @Test fun anUnacknowledgedAppendRemainsOwedAndObservedOutputSettlesIt() {
        val target = conversation("alpha")
        acking = false; ready(target)
        val identity = requireNotNull(app.outputHandoff.identity(app.liveBodyScope(), target, null, "unacked"))
        fake.injectFinalRow(target, "unacked-final", 1_800_000_000.0, "unacked")
        assertTrue("the active call's own poll appends the arrival", await { media[0].spoken("unacked-final") == 1 })
        idleLive()
        assertFalse("a silent append has no spoken receipt", app.outputHandoff.told(identity))
        acking = true
        assertTrue("without the provider's append acknowledgement the final is still owed to Live", await { media.size == 2 && app.live.state.value.ready })
        assertTrue(await { media.last().spoken("unacked-final") == 1 && app.live.state.value.output.contains("unacked-final") })
        assertFalse("the undelimited caption is still awaiting quiet", app.outputHandoff.told(identity))
        // Advance the controller clock without pumping the scheduled quiet callback.
        // The lifetime check itself must settle elapsed quiet and release the report hold.
        idleLive()
        assertTrue("the exact report has now settled", app.outputHandoff.told(identity))
        reconcile(); settle()
        assertEquals("a spoken report is not resumed again", 2, media.size)
        fake.injectFinalRow(target, "acked-final", 1_800_000_000.0, "acked")
        reconcile()
        assertTrue(await { media.size == 3 && media.last().spoken("acked-final") == 1 })
        assertTrue(fake.prompts.isEmpty()); assertEquals(0, fake.speakRequests.get())
    }

    @Test fun twoSilentAutomaticCallsParkTheReportUntilIndependentWorkCanOpenLive() =
        lostReceipts(queued = false)

    @Test fun aQueuedSiblingGetsTheNextCallBeforeTheSilentReport() = lostReceipts(queued = true)

    private fun lostReceipts(queued: Boolean) {
        val target = conversation("alpha")
        acking = false
        ready(target)
        val scope = requireNotNull(app.liveBodyScope())
        shadowOf(app).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
        // An accepted delegation keeps the conversation returning across provider ends.
        val key = LiveDebtKey(scope, target, VoiceOrigin.PHONE, null)
        app.live.follow.workBegun(key, LiveWork("work", "alpha", app.live.callIdentity(), false), now, attached = true)
        app.live.follow.workAccepted("work")
        app.live.follow.workSettled("work")
        val first = requireNotNull(app.outputHandoff.identity(scope, target, null, "no-receipt"))
        val second = requireNotNull(app.outputHandoff.identity(scope, target, null, "independent"))
        fun sibling() {
            acking = true // Only new transports acknowledge.
            fake.injectFinalRow(target, "independent-final", 1_800_000_001.0, "independent")
            reconcile()
        }
        fake.injectFinalRow(target, "silent-final", 1_800_000_000.0, "no-receipt")
        for (index in 0..2) {
            assertTrue(await { media.size == index + 1 && media.last().spoken("silent-final") == 1 })
            assertEquals(index != 0, app.live.automaticCall)
            if (queued && index == 2) {
                sibling()
                assertTrue("both rows are owed before the third call ends", await { app.live.follow.rowsOwed(key).size == 2 })
                assertEquals(0, media.last().spoken("independent-final"))
            }
            app.live.end(kind = "provider", confirmed = true)
        }
        if (!queued) {
            reconcile(); app.live.onForeground(); settle()
            assertFalse(app.live.active)
            assertEquals(3, media.size)
            sibling()
        }
        assertFalse(app.outputHandoff.told(first))
        assertTrue(app.getSystemService(android.app.NotificationManager::class.java).activeNotifications.none {
            it.id == ReplyAlertNotifier.LIVE_NOTICE_ID
        })
        assertTrue(await { media.size == 4 && media.last().spoken("independent-final") == 1 &&
            app.live.state.value.output.contains("independent-final") })
        now += 5_000; app.live.checkLifetime()
        assertTrue("the lifetime check settles the independent final", app.outputHandoff.told(second))
        assertTrue("a fresh scan revisits the capped final on the fourth call", await { app.outputHandoff.told(second) && media.last().spoken("silent-final") == 1 &&
            app.live.state.value.output.contains("silent-final") })
        now += 5_000; app.live.checkLifetime()
        assertTrue(await { app.outputHandoff.told(first) })
        assertTrue(media.last().context("independent-final") < media.last().context("silent-final"))
        app.live.end(kind = "hangup", confirmed = true)
        reconcile(); settle()
        assertEquals(4, media.size)
        assertEquals(4, media.sumOf { it.spoken("silent-final") })
        assertEquals(1, media.sumOf { it.spoken("independent-final") })
        assertTrue(fake.prompts.isEmpty())
    }

    @Test fun newArrivalBurstBeyondTwentyAndBeyondOnePageReachesLiveLosslesslyInOrderOnce() {
        val target = conversation("alpha")
        for (i in 1..40) fake.injectRow(target, "user", "old-%02d".format(i))
        ready(target)
        assertTrue("initial context stays bounded", await { media[0].context("old-40") >= 0 })
        assertEquals(-1, media[0].context("old-01"))
        for (i in 1..45) fake.injectRow(target, "user", "burst-%02d".format(i))
        assertTrue("every new eligible row reaches Live, not only the last 20 of the newest 30",
            await(40_000) { (1..45).all { media[0].context("burst-%02d".format(it)) >= 0 } })
        val order = (1..45).map { media[0].context("burst-%02d".format(it)) }
        assertEquals("arrival order is preserved", order.sorted(), order)
        idle(2200); settle()
        for (i in 1..45) assertEquals("burst-%02d once".format(i), 1, media[0].packets.count { JSONObject(it).optString("content").contains("burst-%02d".format(i)) })
        assertEquals(-1, media[0].context("old-01")); assertTrue(fake.prompts.isEmpty())
    }
}
