package com.rumi.hermesvoice.phone

import android.app.NotificationManager
import com.rumi.hermesvoice.core.FakeHermesDashboard
import com.rumi.hermesvoice.core.SpokenRole
import com.rumi.hermesvoice.core.VoiceOrigin
import com.rumi.hermesvoice.core.auth.HermesBearerSession
import com.rumi.hermesvoice.core.live.LiveWire
import com.rumi.hermesvoice.core.live.LiveDialect
import com.rumi.hermesvoice.core.settings.WatchSettings
import com.rumi.hermesvoice.core.voice.*
import com.rumi.hermesvoice.phone.live.LiveDebtKey
import io.mockk.every
import io.mockk.mockkObject
import io.mockk.unmockkObject
import kotlinx.coroutines.*
import okhttp3.mockwebserver.MockResponse
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowLog
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/** Counterexamples from i29. The ordinary app graph, real accepted requests, saved
 * leases and canonical dashboard reads are used; only media and playback are doubles. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class J92ReviewCustodyRoboTest : R37InputCustodyFixture() {
    private val played = ConcurrentLinkedQueue<PlaybackCue>()
    private fun device(watch: Boolean) = if (watch) VoiceOrigin.WATCH else VoiceOrigin.PHONE
    private fun node(watch: Boolean) = "watch-node".takeIf { watch }
    private fun key(a: String, watch: Boolean) = LiveDebtKey(app.bodyScope()!!, a, device(watch), node(watch))
    private fun receipt(a: String, uid: String) = requireNotNull(app.outputHandoff.identity(app.bodyScope(), a, null, uid))
    private fun modes(attachedWatch: Boolean) {
        app.laterConsent.enabled = true
        app.settings.saveWatchSettings(WatchSettings(phoneLiveEnabled = !attachedWatch, watchLiveEnabled = attachedWatch, liveIdleSeconds = 60))
        app.live.settingsChanged()
    }
    private fun complete(a: String, words: String, uid: String) {
        fake.scripts[a] = { listOf(FakeHermesDashboard.complete(words).let { (k, p) -> k to p.put("message_uid", uid) }) }
    }
    private fun legacy(a: String, watch: Boolean, id: String, words: String, uid: String, hold: Boolean): Deferred<VoiceTurnOutcome> {
        complete(a, words, uid)
        if (hold) fake.turnBehavior = { if (it == a) "hold" else "start_first" }
        val w = app.wiring()
        val request = VoiceTurnRequest(id, device(watch), ByteArray(0), "text/plain",
            PlaybackSink { _, cue -> played += cue }, recognizedText = "A legacy request",
            originNodeId = node(watch).orEmpty(), routing = TurnRouting.Direct(a))
        return app.appScope.async { w.core.orchestrator.run(request) }
    }
    private fun row(a: String, text: String, uid: String): Long {
        fake.injectFinalRow(a, text, 1_800_000_000.0, uid)
        feed(a)
        return runBlocking { app.wiring().core.sessions.history(a, 30) }.messages.single { it.messageUid == uid }.rowId
    }
    private fun saved(a: String, watch: Boolean): JSONObject? {
        val raw = app.localStore.getString("live_returns_v1")?.takeIf { it.isNotBlank() } ?: return null
        val leases = JSONObject(raw).getJSONArray("leases")
        return (0 until leases.length()).map { leases.getJSONObject(it) }.singleOrNull {
            it.optString("session") == a && it.optString("origin") == device(watch).name &&
                it.optString("node") == node(watch).orEmpty() && !it.optBoolean("turn_owed")
        }
    }
    private fun numbers(lease: JSONObject?, name: String): Set<Long> {
        val values = lease?.optJSONArray(name) ?: return emptySet()
        return (0 until values.length()).map { values.getLong(it) }.toSet()
    }
    private fun notice(a: String, watch: Boolean, words: String): Long? {
        val notices = saved(a, watch)?.optJSONArray("notices") ?: return null
        return (0 until notices.length()).map { notices.getJSONObject(it) }.singleOrNull {
            it.optString("text").contains(words)
        }?.getLong("seq")
    }

    private fun freshConversation(attachedWatch: Boolean) {
        modes(attachedWatch)
        val a = conversation("alpha")
        val b = conversation("beta")
        // Even a completed older legacy request in alpha is irrelevant to a new manual call.
        val prior = legacy(a, !attachedWatch, "old-legacy", "old-legacy-final", "old-legacy-uid", false)
        fixture(await(12_000) { prior.isCompleted }, "old legacy request did not settle")
        val attached = seed(a, attachedWatch)
        val work = legacy(b, !attachedWatch, "distinct-legacy", "beta-own-final", "beta-own-uid", false)
        fixture(await(15_000) { work.isCompleted && app.outputHandoff.current()?.device == device(!attachedWatch) },
            "distinct Turn did not become latest owner")
        pause(attachedWatch, true)
        val words = "fresh-attached-row"
        val r = row(a, words, "fresh-attached-uid")
        fixture(await { r in app.live.follow.rowsOwed(key(a, attachedWatch)) }, "fresh row not held")
        // A repeated admission on the same Turn device must not invalidate it.
        val again = legacy(b, !attachedWatch, "repeated-legacy", "beta-next-final", "beta-next-uid", false)
        fixture(await(15_000) { again.isCompleted }, "second Turn did not complete")
        silentWords = words
        pause(attachedWatch, false)
        fixture(await(15_000) { attached.told(words) == 1 }, "fresh row did not reach the attached call")
        assertFalse(app.outputHandoff.told(receipt(a, "fresh-attached-uid")))
        val tip = fake.compress(b)
        runBlocking { app.wiring().core.sessions.listConversations(false, adoptMarked = false) }
        fixture(await { app.live.continuationOf(b) == tip }, "unrelated compression did not move beta")
        attached.speak(words)
        assertTrue(await(15_000) {
            app.outputHandoff.told(receipt(a, "fresh-attached-uid"), app.outputHandoff.outputDevice(device(attachedWatch), node(attachedWatch))) })
        silentWords = null
        row(a, "fresh-attached-barrier", "fresh-attached-barrier")
        assertTrue(await(15_000) { attached.told("fresh-attached-barrier") == 1 && app.outputHandoff.told(receipt(a, "fresh-attached-barrier")) })
        assertEquals(1, total(words))
        assertSame(attached, media.last())
        assertFalse(played.any { it.text == words })
    }
    @Test fun freshWatchConversationSurvivesRepeatedPhoneLegacyAdmission() = freshConversation(true)
    @Test fun freshPhoneConversationSurvivesRepeatedWatchLegacyAdmission() = freshConversation(false)

    private fun sameSessionAlreadyPlayed(attachedWatch: Boolean) {
        modes(attachedWatch)
        val a = conversation("alpha")
        val attached = seed(a, attachedWatch)
        pause(attachedWatch, true)
        val work = legacy(a, !attachedWatch, "same-session-legacy", "same-conversation-final", "same-final", true)
        fixture(await(12_000) { fake.heldTurns.containsKey(a) && app.outputHandoff.current()?.device == device(!attachedWatch) },
            "legacy request did not take alpha")
        fake.finishHeldTurn(a, "same-final", 1_800_000_000.0)
        fixture(await(15_000) { work.isCompleted && played.any { it.text == "same-conversation-final" && it.role == SpokenRole.FINAL } },
            "own final did not play")
        assertTrue(app.outputHandoff.told(receipt(a, "same-final")))
        pause(attachedWatch, false)
        row(a, "same-session-barrier", "same-session-barrier")
        assertTrue(await(15_000) { attached.told("same-session-barrier") == 1 && app.outputHandoff.told(receipt(a, "same-session-barrier")) })
        assertEquals(0, total("same-conversation-final"))
        assertEquals(device(!attachedWatch), played.single { it.text == "same-conversation-final" && it.role == SpokenRole.FINAL }.device)
        assertSame(attached, media.last())
    }
    @Test fun phoneOwnFinalReceiptPreventsAttachedWatchReplay() = sameSessionAlreadyPlayed(true)
    @Test fun watchOwnFinalReceiptPreventsAttachedPhoneReplay() = sameSessionAlreadyPlayed(false)

    private fun sameSessionReceiptDuringAppend(attachedWatch: Boolean) {
        modes(attachedWatch)
        val a = conversation("alpha")
        val attached = seed(a, attachedWatch)
        val words = "same-session-silent-final"
        val uid = "same-session-silent-uid"
        val work = legacy(a, !attachedWatch, "same-session-silent-legacy", words, uid, true)
        fixture(await(12_000) { fake.heldTurns.containsKey(a) && app.outputHandoff.current()?.device == device(!attachedWatch) },
            "legacy request did not take alpha")
        settle()
        assertSame(attached, media.last())
        assertTrue(app.live.active)
        silentWords = words
        val acks = contextAcks(device(attachedWatch))
        val r = row(a, words, uid)
        fixture(await(15_000) { attached.told(words) == 1 && contextAcks(device(attachedWatch)) > acks },
            "attached reader never received the silent report ACK")
        assertFalse(work.isCompleted)
        assertFalse(app.outputHandoff.told(receipt(a, uid)))
        val spoken = ShadowLog.getLogsForTag("HermesVoiceHandoff").count { it.msg == "followup_result device=${device(attachedWatch)} mode=live played=true reason=spoken" }
        fake.finishHeldTurnWithoutCommit(a)
        fixture(await(15_000) { work.isCompleted && played.any { it.text == words && it.role == SpokenRole.FINAL } },
            "legacy own final did not play after the Live ACK")
        assertTrue(app.outputHandoff.told(receipt(a, uid)))
        idle(6_000); settle()
        assertEquals("a confirmed exact receipt must cancel the speech stimulus", 1, attached.bodies(words))
        assertEquals(spoken, ShadowLog.getLogsForTag("HermesVoiceHandoff").count { it.msg == "followup_result device=${device(attachedWatch)} mode=live played=true reason=spoken" })
        assertFalse(r in app.live.follow.rowsOwed(key(a, attachedWatch)))
        assertFalse(r in numbers(saved(a, attachedWatch), "told"))
        silentWords = null
        row(a, "silent-legacy-reader-barrier", "silent-legacy-reader-barrier")
        assertTrue(await(15_000) { attached.told("silent-legacy-reader-barrier") == 1 && app.outputHandoff.told(receipt(a, "silent-legacy-reader-barrier")) })
        assertEquals(1, played.count { it.text == words && it.role == SpokenRole.FINAL })
        assertEquals(device(!attachedWatch), played.single { it.text == words && it.role == SpokenRole.FINAL }.device)
        assertSame(attached, media.last())
    }
    @Test fun phoneOwnFinalAfterSilentWatchAckCancelsStimulus() = sameSessionReceiptDuringAppend(true)
    @Test fun watchOwnFinalAfterSilentPhoneAckCancelsStimulus() = sameSessionReceiptDuringAppend(false)

    @Test fun localReportReceiptLookupStaysOutsideInputMonitor() {
        modes(false)
        val a = conversation("alpha")
        val m = seed(a, false)
        val handoff = app.outputHandoff
        val lookedUp = AtomicInteger()
        val locked = AtomicBoolean()
        mockkObject(handoff)
        try {
            every { handoff.identity(any(), any(), any(), any()) } answers {
                lookedUp.incrementAndGet()
                if (Thread.holdsLock(app.replyInput)) locked.set(true)
                callOriginal()
            }
            every { handoff.told(any(), any()) } answers {
                lookedUp.incrementAndGet()
                if (Thread.holdsLock(app.replyInput)) locked.set(true)
                callOriginal()
            }
            val words = "local-report-lock-order"
            silentWords = words
            val acks = contextAcks(VoiceOrigin.PHONE)
            val r = row(a, words, "local-report-lock-uid")
            fixture(await { m.told(words) == 1 && contextAcks(VoiceOrigin.PHONE) > acks }, "local report not ACKed")
            assertFalse(app.outputHandoff.told(receipt(a, "local-report-lock-uid")))
            idle(6_000)
            fixture(await { m.bodies(words) == 2 }, "silent report stimulus was not sent")
            assertTrue(r in app.live.follow.rowsOwed(key(a, false)))
            m.speak(words)
            assertTrue(await { app.outputHandoff.told(receipt(a, "local-report-lock-uid")) })
            assertTrue("receipt and stimulus paths exercised", lookedUp.get() > 0)
            assertFalse("Handoff receipt lookup entered under SessionReplyInput", locked.get())
        } finally {
            unmockkObject(handoff)
        }
    }

    private fun carriedBeforeFirstOffer(attachedWatch: Boolean, coalesced: Boolean) {
        modes(attachedWatch)
        val a = conversation("alpha")
        val b = conversation("beta")
        val c = conversation("gamma")
        val attached = seed(a, attachedWatch)
        val attachedOwner = app.outputHandoff.outputDevice(device(attachedWatch), node(attachedWatch))
        val turnOwner = app.outputHandoff.outputDevice(device(!attachedWatch), node(!attachedWatch))
        fixture(app.outputHandoff.current() == attachedOwner, "seed Live device did not own output")
        pause(attachedWatch, true)
        val words = "carried-before-offer"
        val uid = "carried-uid"
        val work = if (coalesced) legacy(a, !attachedWatch, "transferred-legacy", words, uid, true) else null
        if (work != null) {
            fixture(await(12_000) { fake.heldTurns.containsKey(a) && app.outputHandoff.current() == turnOwner },
                "legacy transfer request not accepted")
            // Phone Live retains its microphone claim during a focus pause.
            // This Turn only establishes ownership, so give it a silent terminal
            // that can finish while the attached Live route remains held.
            val newer = legacy(b, attachedWatch, "take-live-output", "NO_REPLY", "beta-final-uid", false)
            fixture(await(12_000) { app.outputHandoff.current() == attachedOwner },
                "attached Live device did not become latest owner")
            fixture(await(12_000) { newer.isCompleted }, "owner-changing Turn did not finish its silent terminal")
            assertTrue(runBlocking { newer.await() } is VoiceTurnOutcome.Completed)
            assertEquals(attachedOwner, app.outputHandoff.current())
            assertTrue(app.live.active)
            assertSame(attached, media.last())
        }
        val r = row(a, words, uid)
        fixture(await { r in app.live.follow.rowsOwed(key(a, attachedWatch)) }, "attached lease did not hold the row")
        if (work != null) {
            fake.finishHeldTurnWithoutCommit(a)
            fixture(await(15_000) { work.isCompleted }, "legacy completion did not reach transfer")
            assertTrue("coalescence preserved exact work provenance", r in numbers(saved(a, attachedWatch), "work_rows"))
        }
        assertFalse(app.outputHandoff.told(receipt(a, uid)))
        assertEquals(0, attached.told(words))
        assertFalse(played.any { it.text == words })
        val newest = legacy(c, !attachedWatch, "take-turn-output", "gamma-final", "gamma-final-uid", false)
        fixture(await(12_000) { app.outputHandoff.current() == turnOwner }, "new Turn device not accepted")
        settle()
        assertTrue(app.live.active)
        assertSame(attached, media.last())
        pause(attachedWatch, false)
        await(2_500) { false }
        assertEquals(0, attached.told(words))
        assertFalse(app.outputHandoff.told(receipt(a, uid)))
        assertTrue(r in app.live.follow.rowsOwed(key(a, attachedWatch)))
        hangup(attachedWatch)
        assertTrue("held report must use the latest owner's Turn route after Hangup", await(20_000) {
            newest.isCompleted && app.outputHandoff.told(receipt(a, uid)) && played.any { it.text == words }
        })
        assertEquals(device(!attachedWatch), played.single { it.text == words }.device)
        assertEquals(0, total(words))
        feed(a); await(2_500) { false }
        assertEquals(1, played.count { it.text == words })
    }
    @Test fun coalescedPhoneTurnDoesNotEscapeToWatch() = carriedBeforeFirstOffer(true, true)
    @Test fun coalescedWatchTurnDoesNotEscapeToPhone() = carriedBeforeFirstOffer(false, true)
    @Test fun olderUnsentWatchRowUsesLatestPhoneTurn() = carriedBeforeFirstOffer(true, false)
    @Test fun olderUnsentPhoneRowUsesLatestWatchTurn() = carriedBeforeFirstOffer(false, false)

    private fun outstandingWorkMoves(attachedWatch: Boolean) {
        modes(attachedWatch)
        val a = conversation("alpha")
        val b = conversation("beta")
        val old = heldWork(a, attachedWatch)
        val newest = legacy(b, !attachedWatch, "new-owner-during-work", "beta-now-final", "beta-now-uid", false)
        fixture(await(15_000) { app.outputHandoff.current()?.device == device(!attachedWatch) },
            "new Turn did not take output during accepted work")
        settle()
        assertTrue(app.live.active)
        assertSame(old, media.last())
        hangup(attachedWatch)
        fake.finishHeldTurn(a, uid, 1_800_000_000.0)
        assertTrue(await(20_000) { newest.isCompleted && played.any { it.text == answer } && app.outputHandoff.told(receipt(a, uid)) })
        assertEquals(device(!attachedWatch), played.single { it.text == answer }.device)
        assertEquals(0, old.told(answer))
        assertEquals(2, fake.rawPrompts.size)
    }
    @Test fun outstandingWatchWorkMovesToLatestPhoneTurn() = outstandingWorkMoves(true)
    @Test fun outstandingPhoneWorkMovesToLatestWatchTurn() = outstandingWorkMoves(false)

    private fun completesAfterOwnerMove(attachedWatch: Boolean, frameless: Boolean, historyFirst: Boolean = false) {
        modes(attachedWatch)
        if (frameless) mediaDialect = LiveDialect.FRAMELESS
        val a = conversation("alpha")
        val b = conversation("beta")
        val words = "exact-completion-after-owner-move"
        val uid = "exact-completion-uid"
        fake.scripts[a] = { listOf(FakeHermesDashboard.complete(words).let { (k, p) ->
            k to p.put("message_uid", uid).put("persisted_turn", JSONObject().put("complete", true)
                .put("final_assistant_row_id", fake.rows.getValue(a).messages.size + 1))
        }) }
        fake.turnBehavior = { if (it == a) "hold" else "start_first" }
        val old = ready(attachedWatch)
        val call = app.live.callIdentity()
        old.request("completion-after-owner-move")
        fixture(await(12_000) { fake.heldTurns.containsKey(a) && old.told("Hermes accepted") == 1 }, "exact work not accepted")
        val newest = legacy(b, !attachedWatch, "owner-before-completion", "NO_REPLY", "owner-before-completion-uid", false)
        fixture(await(15_000) { newest.isCompleted && app.outputHandoff.current()?.device == device(!attachedWatch) },
            "opposite Turn did not become latest owner")
        assertTrue(app.live.active)
        assertTrue(app.live.state.value.working)
        val r: Long
        if (historyFirst) {
            r = row(a, words, uid)
            fixture(await(12_000) { r in numbers(saved(a, attachedWatch), "updates") }, "history-first result was not parked")
            assertTrue(app.live.state.value.working)
            assertEquals(0, old.told(words))
            assertFalse(app.outputHandoff.told(receipt(a, uid)))
            fake.finishHeldTurnWithoutCommit(a)
        } else {
            // Force the exact persisted row in the completion to be the first
            // available report. No history reader can classify or send it first.
            fake.messagesHook = { session, _, _ -> if (session == a) 503 else 0 }
            fake.reconciliationMessagesHook = fake.messagesHook
            fake.finishHeldTurn(a, uid, 1_800_000_000.0)
            fixture(await(12_000) { !app.live.state.value.working && app.live.follow.rowsOwed(key(a, attachedWatch)).size == 1 },
                "exact completion did not enter its original lease")
            r = app.live.follow.rowsOwed(key(a, attachedWatch)).single()
        }
        fixture(await { !app.live.state.value.working }, "completion did not settle its work")
        assertTrue(r in numbers(saved(a, attachedWatch), "updates"))
        assertTrue(r in numbers(saved(a, attachedWatch), "work_rows"))
        assertTrue(app.live.active)
        assertEquals(call, app.live.callIdentity())
        assertSame(old, media.last())
        assertEquals(0, old.told(words))
        assertFalse(app.outputHandoff.told(receipt(a, uid)))
        assertFalse(played.any { it.text == words })
        historyRecovered()
        assertEquals(r, runBlocking { app.wiring().core.sessions.history(a, 30) }.messages.single { it.messageUid == uid }.rowId)
        feed(a)
        hangup(attachedWatch)
        fixture(await(20_000) { app.outputHandoff.told(receipt(a, uid)) && played.any { it.text == words } },
            "parked exact completion did not reach the latest owner")
        assertEquals(device(!attachedWatch), played.single { it.text == words }.device)
        feed(a); await(2_500) { false }
        assertEquals(1, played.count { it.text == words })
        assertEquals(0, total(words))
        assertEquals(2, fake.rawPrompts.size)
    }
    @Test fun watchCompletionBeforeHangupFollowsPhone() = completesAfterOwnerMove(true, false)
    @Test fun phoneCompletionBeforeHangupFollowsWatch() = completesAfterOwnerMove(false, false)
    @Test fun framelessWatchCompletionBeforeHangupFollowsPhone() = completesAfterOwnerMove(true, true)
    @Test fun framelessPhoneCompletionBeforeHangupFollowsWatch() = completesAfterOwnerMove(false, true)
    @Test fun historyFirstWatchWorkBeforeHangupFollowsPhone() = completesAfterOwnerMove(true, false, historyFirst = true)

    private fun readerPassesParkedRow(attachedWatch: Boolean, recheck: Boolean, returnOwner: Boolean) {
        modes(attachedWatch)
        app.settings.laterReplyWindowMinutes = 1
        var now = app.live.clockNow()
        app.live.monotonicMs = { now }
        val a = conversation("alpha")
        val b = conversation("beta")
        val c = conversation("gamma")
        val m = seed(a, attachedWatch)
        val call = app.live.callIdentity()
        val words = "parked-exact-answer"
        val uid = "parked-exact-uid"
        val r: Long
        if (recheck) {
            fake.injectFinalRow(a, "partial-parked-answer", 1_800_000_000.0, uid, reason = "length")
            feed(a)
            r = runBlocking { app.wiring().core.sessions.history(a, 30) }.messages.single { it.messageUid == uid }.rowId
            fixture(await(12_000) { (saved(a, attachedWatch)?.optLong("through") ?: 0L) >= r }, "nonfinal row never crossed reader frontier")
            pause(attachedWatch, true)
            val rows = fake.rows.getValue(a).messages
            synchronized(rows) {
                val index = rows.indexOfFirst { it.optString("message_uid") == uid }
                rows[index] = JSONObject(rows[index].toString()).put("finish_reason", "stop").put("content", words)
            }
            feed(a)
            fixture(await { r in numbers(saved(a, attachedWatch), "updates") }, "late final not owed below the frontier")
        } else {
            pause(attachedWatch, true)
            r = row(a, words, uid)
            fixture(await { r in app.live.follow.rowsOwed(key(a, attachedWatch)) }, "unoffered final not owed")
        }
        val logBase = ShadowLog.getLogsForTag("HermesVoiceHandoff").size
        val newer = legacy(b, !attachedWatch, "take-output-before-park", "NO_REPLY", "park-owner-uid", false)
        fixture(await(15_000) { newer.isCompleted && app.outputHandoff.current()?.device == device(!attachedWatch) },
            "opposite Turn did not take output")
        pause(attachedWatch, false)
        val downstream = "fresh-reader-answer"
        val s = row(a, downstream, "fresh-reader-uid")
        fixture(await(15_000) { m.told(downstream) == 1 && app.outputHandoff.told(receipt(a, "fresh-reader-uid")) &&
            (saved(a, attachedWatch)?.optLong("through") ?: 0L) >= s }, "forbidden row blocked the attached reader")
        assertTrue(r in numbers(saved(a, attachedWatch), "updates"))
        assertTrue(r in numbers(saved(a, attachedWatch), "work_rows"))
        assertEquals(0, m.told(words))
        assertFalse(app.outputHandoff.told(receipt(a, uid)))
        assertTrue(app.live.active)
        assertEquals(call, app.live.callIdentity())
        // Keep the manual dialogue active beyond both the one-minute Follow
        // lease and the ten-minute Turn delivery deadline, below the 30-minute cap.
        repeat(22) { step ->
            now += 30_000L
            m.output("continuing conversation $step", "park-dialogue-$step")
            settle()
            app.live.checkLifetime()
            assertTrue(app.live.active)
        }
        assertFalse(app.outputHandoff.told(receipt(a, uid)))
        assertTrue(r in app.live.follow.rowsOwed(key(a, attachedWatch)))
        assertFalse(ShadowLog.getLogsForTag("HermesVoiceHandoff").drop(logBase).any { it.msg.contains("mode=text") })
        if (returnOwner) {
            silentWords = words
            val returned = legacy(c, attachedWatch, "return-to-attached-owner", "NO_REPLY", "returned-owner-uid", false)
            fixture(await(15_000) { returned.isCompleted && app.outputHandoff.current()?.device == device(attachedWatch) },
                "owner did not return to the attached call")
            fixture(await(15_000) { m.told(words) == 1 }, "parked exact row was not retried on its still-current owner")
            settle()
            assertFalse("ACK is not settlement after parking", app.outputHandoff.told(receipt(a, uid)))
            assertTrue(r in app.live.follow.rowsOwed(key(a, attachedWatch)))
            m.speak(words)
            fixture(await { app.outputHandoff.told(receipt(a, uid)) }, "attributable output did not settle parked row")
            assertEquals(call, app.live.callIdentity())
            assertTrue(app.live.active)
            hangup(attachedWatch)
            assertEquals(1, total(words))
            assertFalse(played.any { it.text == words })
        } else {
            hangup(attachedWatch)
            fixture(await(20_000) { app.outputHandoff.told(receipt(a, uid)) && played.any { it.text == words } },
                "old call alone consumed the parked row's delivery window")
            assertEquals(device(!attachedWatch), played.single { it.text == words }.device)
            assertEquals(0, total(words))
        }
        feed(a); await(2_500) { false }
        assertFalse(r in app.live.follow.rowsOwed(key(a, attachedWatch)))
        assertEquals(if (returnOwner) 0 else 1, played.count { it.text == words })
        assertFalse(ShadowLog.getLogsForTag("HermesVoiceHandoff").drop(logBase).any { it.msg.contains("mode=text") })
    }
    @Test fun watchReaderPassesParkedRowAndPhonePlaysAfterLongCall() = readerPassesParkedRow(true, recheck = false, returnOwner = false)
    @Test fun phoneReaderPassesParkedRecheckAndWatchPlaysAfterLongCall() = readerPassesParkedRow(false, recheck = true, returnOwner = false)
    @Test fun parkedPhoneRowPlaysOnceWhenOwnerReturnsBeforeHangup() = readerPassesParkedRow(false, recheck = false, returnOwner = true)

    private fun immediateSpeechBeforeOwnerMove(attachedWatch: Boolean, withDelayedDebt: Boolean) {
        modes(attachedWatch)
        val a = conversation("alpha")
        val b = conversation("beta")
        val m = seed(a, attachedWatch)
        val call = app.live.callIdentity()
        val words = "immediate-result-before-ack"
        val uid = "immediate-result-uid"
        fake.scripts[a] = { listOf(FakeHermesDashboard.complete(words).let { (k, p) ->
            k to p.put("message_uid", uid).put("persisted_turn", JSONObject().put("complete", true)
                .put("final_assistant_row_id", fake.rows.getValue(a).messages.size + 1))
        }) }
        fake.turnBehavior = { if (it == a) "hold" else "start_first" }
        m.request("immediate-result")
        fixture(await(12_000) { fake.heldTurns.containsKey(a) && m.told("Hermes accepted") >= 2 }, "immediate work not accepted")
        fake.messagesHook = { session, _, _ -> if (session == a) 503 else 0 }
        fake.reconciliationMessagesHook = fake.messagesHook
        ackPacket = { !Media.content(it).contains(words) }
        fake.finishHeldTurn(a, uid, 1_800_000_000.0)
        fixture(await(12_000) { m.told(words) == 1 && !app.live.state.value.working }, "current-call final missing")
        val packet = synchronized(m.sends) { m.sends.map { JSONObject(it) }.single { Media.commentary(it) && Media.content(it).contains(words) } }
        assertEquals("immediate-result", packet.getString("delegation_id"))
        val r = app.live.follow.rowsOwed(key(a, attachedWatch)).single()
        assertTrue(r in numbers(saved(a, attachedWatch), "work_rows"))
        m.output(words, "spoken-immediate-result"); settle()
        assertFalse("immediate exchange still awaits its own ACK", app.outputHandoff.told(receipt(a, uid)))
        val delayedUid = "genuine-delayed-row"
        var delayedRow: Long? = null
        if (withDelayedDebt) {
            pause(attachedWatch, true)
            historyRecovered()
            val delayed = row(a, "genuine-delayed-answer", delayedUid)
            delayedRow = delayed
            fixture(await { delayed in app.live.follow.rowsOwed(key(a, attachedWatch)) }, "separate delayed debt not observed")
            assertEquals(0, m.told("genuine-delayed-answer"))
        }
        val newcomer = legacy(b, !attachedWatch, "owner-after-immediate-speech", "beta-new-final", "beta-new-uid", false)
        fixture(await(15_000) { newcomer.isCompleted && app.outputHandoff.current()?.device == device(!attachedWatch) },
            "new Turn request did not take output")
        historyRecovered()
        assertTrue("the manual call must stay up while its own immediate ACK is outstanding", app.live.active)
        assertEquals(call, app.live.callIdentity())
        assertFalse(app.outputHandoff.told(receipt(a, uid)))
        m.ack(packet)
        assertTrue(await { app.outputHandoff.told(receipt(a, uid), app.outputHandoff.outputDevice(device(attachedWatch), node(attachedWatch))) })
        if (withDelayedDebt) {
            pause(attachedWatch, false)
            await(2_500) { false }
            assertEquals(0, m.told("genuine-delayed-answer"))
            assertTrue(requireNotNull(delayedRow) in app.live.follow.rowsOwed(key(a, attachedWatch)))
            assertFalse(app.outputHandoff.told(receipt(a, delayedUid)))
            hangup(attachedWatch)
            assertTrue(await(15_000) { played.any { it.text == "genuine-delayed-answer" } &&
                app.outputHandoff.told(receipt(a, delayedUid)) })
            assertEquals(device(!attachedWatch), played.single { it.text == "genuine-delayed-answer" }.device)
        } else {
            row(a, "immediate-downstream-barrier", "immediate-downstream-barrier")
            assertTrue(await(15_000) { m.told("immediate-downstream-barrier") == 1 && app.outputHandoff.told(receipt(a, "immediate-downstream-barrier")) })
            assertSame(m, media.last())
        }
        assertFalse(r in app.live.follow.rowsOwed(key(a, attachedWatch)))
        assertEquals(1, total(words))
        assertFalse(played.any { it.text == words })
    }
    @Test fun audibleWatchImmediateResultKeepsManualCallUntilAck() = immediateSpeechBeforeOwnerMove(true, false)
    @Test fun audiblePhoneImmediateResultKeepsManualCallUntilAck() = immediateSpeechBeforeOwnerMove(false, false)
    @Test fun audibleWatchImmediateResultSettlesBeforeHangupTransfersOtherDebt() = immediateSpeechBeforeOwnerMove(true, true)
    @Test fun audiblePhoneImmediateResultSettlesBeforeHangupTransfersOtherDebt() = immediateSpeechBeforeOwnerMove(false, true)

    private val answer = "review-owed-uid-answer"
    private val uid = "review-owed-uid"
    private fun historyUnavailable() {
        fake.messagesHook = { _, _, _ -> 503 }
        fake.reconciliationMessagesHook = fake.messagesHook
    }
    private fun historyRecovered() {
        fake.messagesHook = null
        fake.reconciliationMessagesHook = null
    }
    private fun heldWork(a: String, watch: Boolean, words: String = answer): Media {
        complete(a, words, uid)
        fake.turnBehavior = { if (it == a) "hold" else "start_first" }
        val m = ready(watch)
        m.request("owed-uid")
        fixture(await(12_000) { fake.heldTurns.containsKey(a) && m.told("Hermes accepted") == 1 }, "work not accepted")
        return m
    }
    private fun unbound(watch: Boolean, silent: Boolean = true, destinationWatch: Boolean = watch): String {
        val a = conversation("alpha")
        heldWork(a, watch)
        hangup(watch)
        if (destinationWatch != watch) {
            ready(destinationWatch)
            fixture(await { app.outputHandoff.current()?.device == device(destinationWatch) }, "new Live owner not admitted")
            hangup(destinationWatch)
        }
        val connections = media.size
        historyUnavailable()
        if (silent) silentWords = answer
        val ack = contextAcks(device(destinationWatch))
        fake.finishHeldTurn(a, uid, 1_800_000_000.0)
        fixture(await(20_000) { media.size == connections + 1 && total(answer) == 1 && contextAcks(device(destinationWatch)) > ack },
            "saved completion did not reach the unbound call")
        assertEquals(device(destinationWatch), media.last().device)
        assertTrue(app.live.automaticCall)
        assertNull(app.live.state.value.boundSessionId)
        if (silent) {
            assertFalse(app.outputHandoff.told(receipt(a, uid)))
            assertNotNull(notice(a, watch, answer))
        } else assertTrue(await { app.outputHandoff.told(receipt(a, uid)) })
        return a
    }
    private fun barrier(a: String, watch: Boolean, expectedOffers: Int = 1) {
        silentWords = null
        historyRecovered()
        fixture(await(15_000) { app.live.state.value.boundSessionId == a }, "original continuation did not bind")
        row(a, "review-canonical-barrier", "review-barrier")
        assertTrue(await(15_000) {
            total("review-canonical-barrier") == 1 &&
                app.outputHandoff.told(receipt(a, "review-barrier"), app.outputHandoff.outputDevice(device(watch), node(watch)))
        })
        assertEquals(expectedOffers, total(answer))
    }

    private fun mixedDebt(watch: Boolean, recoverFirst: Boolean) {
        val a = conversation("alpha")
        heldWork(a, watch)
        pause(watch, true)
        val oldRow = row(a, "unoffered-canonical-row", "unoffered-row")
        fixture(oldRow in app.live.follow.rowsOwed(key(a, watch)), "canonical debt did not accumulate")
        historyUnavailable()
        fake.finishHeldTurn(a, uid, 1_800_000_001.0)
        fixture(await(12_000) { notice(a, watch, answer) != null && !app.live.state.value.working }, "saved UID and row did not coexist")
        assertEquals(0, total(answer))
        val first = app.live.callIdentity()
        app.live.end(kind = "hangup", confirmed = true)
        fixture(await(20_000) { app.live.callIdentity() != first && media.size == 2 && app.outputHandoff.told(receipt(a, uid)) },
            "saved notice not spoken while history unavailable")
        assertNull(app.live.state.value.boundSessionId)
        assertEquals(0, total("unoffered-canonical-row"))
        assertNull(notice(a, watch, answer))
        val expectedRow = if (recoverFirst) {
            // Only the first recovered bind may read this arrival. Reconciliation still
            // fails and subsequent bound scans fail, so bind itself must save the row.
            fake.injectFinalRow(a, "first-recovered-page", 1_800_000_002.0, "first-recovered-row")
            val newRow = fake.rows.getValue(a).messages.size.toLong()
            assertFalse(newRow in numbers(saved(a, watch), "owed"))
            fake.messagesHook = { _, _, _ -> if (app.live.state.value.boundSessionId == null) 0 else 503 }
            fixture(await(15_000) { app.live.state.value.boundSessionId == a }, "history never recovered on original call")
            assertTrue("bind catch-up saved the first recovered page", newRow in numbers(saved(a, watch), "owed"))
            newRow
        } else oldRow
        val logBase = ShadowLog.getLogsForTag("HermesVoiceHandoff").size
        historyUnavailable()
        app.live.end(kind = "hangup", confirmed = true)
        assertTrue("unread canonical debt stays eligible or gets its retained alert", await(15_000) {
            val retained = expectedRow in numbers(saved(a, watch), "owed")
            val alerted = app.getSystemService(NotificationManager::class.java).activeNotifications.any {
                it.tag == "live-${(a + "|" + device(watch) + "|" + node(watch)).hashCode()}"
            }
            retained && (app.live.active || (alerted && ShadowLog.getLogsForTag("HermesVoiceHandoff").drop(logBase)
                .any { it.msg == "followup_result device=${device(watch)} mode=text played=false reason=reopen" }))
        })
        assertTrue(app.outputHandoff.told(receipt(a, uid)))
        assertEquals(1, total(answer))
        historyRecovered()
        app.live.onForeground()
        assertTrue("canonical debt can actually be delivered afterward", await(20_000) {
            app.outputHandoff.told(receipt(a, if (recoverFirst) "first-recovered-row" else "unoffered-row"))
        })
        assertEquals(1, total(answer))
    }
    @Test fun spokenPhoneNoticeCannotHideUnreadRows() = mixedDebt(false, false)
    @Test fun spokenWatchNoticeCannotHideUnreadRows() = mixedDebt(true, false)
    @Test fun phoneBindCatchupSurvivesNoticeSpeechAndImmediateHangup() = mixedDebt(false, true)
    @Test fun watchBindCatchupSurvivesNoticeSpeechAndImmediateHangup() = mixedDebt(true, true)

    private fun refusal(watch: Boolean, initial: Boolean, historyTerminal: Boolean = false) {
        val a: String
        val refused: Media?
        val seq: Long
        if (initial) {
            a = conversation("alpha")
            heldWork(a, watch)
            hangup(watch)
            historyUnavailable()
            silentWords = answer
            fake.readFault = { kind, _ ->
                if (kind == "detail" && app.live.automaticCall && app.live.state.value.ready)
                    MockResponse().setResponseCode(403).setBody("{\"detail\":\"destination rejected\"}") else null
            }
            fake.finishHeldTurn(a, uid, 1_800_000_000.0)
            fixture(await(20_000) { app.live.state.value.endReason == "resume_refused" }, "initial refusal did not reach bind")
            refused = media.lastOrNull()
            seq = requireNotNull(notice(a, watch, answer))
        } else {
            a = unbound(watch)
            refused = media.last()
            seq = requireNotNull(notice(a, watch, answer))
            val before = refused.bodies(answer)
            if (historyTerminal) fake.messagesHook = { _, _, _ -> 403 }
            else fake.rows.getValue(a).archived = true
            fixture(await(12_000) { app.live.state.value.endReason == "resume_refused" }, "later terminal refusal did not end authority")
            refused.speak(answer)
            assertEquals("no further body send after the fault became terminal", before, refused.bodies(answer))
        }
        val sent = refused?.bodies(answer) ?: 0
        idle(8_000); settle()
        assertFalse("a rejected destination cannot settle on late output", app.outputHandoff.told(receipt(a, uid)))
        assertEquals(sent, refused?.bodies(answer) ?: 0)
        assertEquals(seq, notice(a, watch, answer))
        assertTrue(saved(a, watch)?.optBoolean("refused") == true)
        assertFalse(saved(a, watch)?.has("destination_refused") == true)
        assertEquals(0, saved(a, watch)?.getJSONArray("silent_attempts")?.length())
        assertFalse(app.live.active)
        // A positive user-directed recovery uses the same saved item, without a
        // destination quarantine flag on another lease or a second submission.
        fake.readFault = null
        fake.rows.getValue(a).archived = false
        historyRecovered()
        silentWords = null
        val resumed = ready(watch)
        assertTrue(await(15_000) { resumed.told(answer) == 1 && app.outputHandoff.told(receipt(a, uid)) })
        assertNull(notice(a, watch, answer))
        assertEquals(1, fake.rawPrompts.size)
    }
    @Test fun phoneTerminalDetailAfter503RevokesStimulusAndSettlement() = refusal(false, false)
    @Test fun watchTerminalDetailAfter503RevokesStimulusAndSettlement() = refusal(true, false)
    @Test fun phoneTerminalHistoryAfter503RevokesStimulusAndSettlement() = refusal(false, false, true)
    @Test fun watchTerminalHistoryAfter503RevokesStimulusAndSettlement() = refusal(true, false, true)
    @Test fun initialPhoneTerminalBindStopsSavedNotice() = refusal(false, true)
    @Test fun initialWatchTerminalBindStopsSavedNotice() = refusal(true, true)

    private fun transferredRefusal(originWatch: Boolean) {
        val receiver = !originWatch
        val a = unbound(originWatch, destinationWatch = receiver)
        val seq = requireNotNull(notice(a, originWatch, answer))
        fake.rows.getValue(a).archived = true
        fixture(await(12_000) { app.live.state.value.endReason == "resume_refused" && saved(a, originWatch)?.optBoolean("refused") == true },
            "transferred lease did not retain its original refused report")
        historyRecovered()
        silentWords = null
        val b = conversation("beta")
        val manual = ready(receiver)
        app.live.bindSession(b)
        fixture(await(12_000) { app.live.state.value.boundSessionId == b }, "manual catalogue could not bind the live destination")
        row(b, "refused-destination-barrier", "refused-destination-barrier")
        assertTrue(await(15_000) { manual.told("refused-destination-barrier") == 1 && app.outputHandoff.told(receipt(b, "refused-destination-barrier")) })
        assertEquals(0, manual.told(answer))
        assertEquals(seq, notice(a, originWatch, answer))
        assertFalse(app.outputHandoff.told(receipt(a, uid)))
        hangup(receiver)
        fake.rows.getValue(a).archived = false
        val recovered = ready(receiver)
        assertTrue(await(15_000) { recovered.told(answer) == 1 && app.outputHandoff.told(receipt(a, uid), app.outputHandoff.outputDevice(device(receiver), node(receiver))) })
        assertNull(notice(a, originWatch, answer))
        assertEquals(1, fake.rawPrompts.size)
    }
    @Test fun refusedWatchOriginNoticeRecoversOnPhoneTalk() = transferredRefusal(true)
    @Test fun refusedPhoneOriginNoticeRecoversOnWatchTalk() = transferredRefusal(false)

    private fun authRecovery(watch: Boolean) {
        val a = unbound(watch)
        val old = media.last()
        val seq = requireNotNull(notice(a, watch, answer))
        val scope = app.bodyScope()
        fake.refreshAccepted = true
        fake.readFault = { kind, _ -> if (kind == "messages") MockResponse().setResponseCode(401) else null }
        fixture(await(15_000) { app.live.state.value.endReason == "auth" && !app.live.active }, "same-account history refusal did not quarantine")
        assertEquals(scope, app.bodyScope())
        assertNotNull(app.tokens.load())
        old.speak(answer); settle()
        assertFalse(app.outputHandoff.told(receipt(a, uid)))
        assertEquals(seq, notice(a, watch, answer))
        fake.readFault = null
        historyRecovered()
        val b = conversation("beta")
        val manual = ready(watch)
        app.live.bindSession(b)
        fixture(await(12_000) { app.live.state.value.boundSessionId == b }, "same-account authority did not recover")
        assertEquals(0, manual.told(answer))
        silentWords = null
        hangup(watch)
        assertTrue(await(20_000) { media.last() !== manual && app.outputHandoff.told(receipt(a, uid)) })
        assertEquals(2, total(answer))
        assertNull(notice(a, watch, answer))
        assertEquals(1, fake.rawPrompts.size)
    }
    @Test fun phoneAuthRevalidationReleasesOwedNotice() = authRecovery(false)
    @Test fun watchAuthRevalidationReleasesOwedNotice() = authRecovery(true)

    private fun transientDetail(watch: Boolean) {
        val a = unbound(watch, silent = false)
        val resumed = media.last()
        val failed = AtomicInteger()
        fake.readFault = { kind, _ ->
            if (kind == "detail") {
                failed.incrementAndGet()
                MockResponse().setResponseCode(503).setBody("{\"detail\":\"detail temporarily unavailable\"}")
            } else null
        }
        fixture(await(12_000) { failed.get() > 0 }, "no retry encountered detail failure")
        // A failed detail read must leave the actual automatic bind job alive.
        await(3_000) { false }
        val job = app.live.javaClass.getDeclaredField("resumeBindJob").also { it.isAccessible = true }.get(app.live) as? Job
        assertTrue(job?.isActive == true)
        assertNull(app.live.state.value.boundSessionId)
        fake.readFault = null
        barrier(a, watch)
        assertSame(resumed, media.last())
        assertEquals(2, media.size)
    }
    @Test fun phoneTransientDetailFailureRetriesOnSameCall() = transientDetail(false)
    @Test fun watchTransientDetailFailureRetriesOnSameCall() = transientDetail(true)

    private fun multipart(watch: Boolean, uncertainReceipt: Boolean = false) {
        val a = conversation("alpha")
        val words = "multipart-first-" + "a".repeat(480) + "multipart-second-" + "b".repeat(480) + "multipart-last"
        heldWork(a, watch, words)
        hangup(watch)
        historyUnavailable()
        if (uncertainReceipt) {
            mediaDialect = LiveDialect.FRAMELESS
            ackPacket = { !Media.content(it).contains("multipart-first-") }
        }
        val blocked = AtomicInteger()
        val allow = AtomicBoolean(false)
        refusePacket = { packet ->
            (Media.commentary(packet) && Media.content(packet).contains("multipart-second-") && !allow.get())
                .also { if (it) blocked.incrementAndGet() }
        }
        fake.finishHeldTurn(a, uid, 1_800_000_000.0)
        fixture(await(20_000) { media.size == 2 && total("multipart-first-") == 1 && blocked.get() > 0 }, "no partial multipart send")
        val m = media.last()
        val seq = requireNotNull(notice(a, watch, "multipart-first-"))
        val notices = saved(a, watch)!!.getJSONArray("notices")
        val body = (0 until notices.length()).map { notices.getJSONObject(it) }.single { it.getLong("seq") == seq }.getString("text")
        val expected = LiveWire.append("commentary", null, body).map { JSONObject(it).getString("content") }
        assertTrue(expected.size >= 3)
        assertNull(app.live.state.value.boundSessionId)
        val pending = app.live.javaClass.getDeclaredField("finalAppends").also { it.isAccessible = true }.get(app.live) as Map<*, *>
        fixture(await {
            pending[-seq]?.let { it.javaClass.getDeclaredField("outputWitness").also { field -> field.isAccessible = true }.getBoolean(it) } == true
        }, "the first piece's synchronous transcript was not attributed")
        assertFalse("first piece output must not remove an unsent report", app.outputHandoff.told(receipt(a, uid)))
        val status = "Nothing was submitted. multipart-following-status"
        assertTrue(app.live.follow.notice(key(a, watch), "", "earlier-call", status, status))
        assertEquals(0, total("multipart-following-status"))
        if (uncertainReceipt) {
            idle(8_100)
            app.live.checkLifetime()
            val uncertain = app.live.javaClass.getDeclaredField("uncertainRows").also { it.isAccessible = true }.get(app.live) as Set<*>
            assertTrue("the id-less receipt actually expired", -seq in uncertain)
            assertTrue(app.live.active)
            assertSame(m, media.last())
            assertEquals(seq, notice(a, watch, "multipart-first-"))
            assertFalse(app.outputHandoff.told(receipt(a, uid)))
        }
        allow.set(true)
        assertTrue(await(15_000) { app.outputHandoff.told(receipt(a, uid)) && total("multipart-following-status") == 1 && notice(a, watch, status) == null })
        val actual = synchronized(m.sends) { m.sends.map { JSONObject(it) }.filter { Media.commentary(it) }
            .map { Media.content(it) }.filter { it in expected } }
        assertEquals(expected, actual)
        assertNull(notice(a, watch, "multipart-first-"))
        assertSame(m, media.last())
        assertNull(app.live.state.value.boundSessionId)
    }
    @Test fun phoneMultipartEarlyOutputRetainsAllPiecesAndNextNotice() = multipart(false)
    @Test fun watchMultipartEarlyOutputRetainsAllPiecesAndNextNotice() = multipart(true)
    @Test fun phoneMultipartWitnessWithExpiredReceiptContinuesOriginalPieces() = multipart(false, uncertainReceipt = true)
    @Test fun watchMultipartWitnessWithExpiredReceiptContinuesOriginalPieces() = multipart(true, uncertainReceipt = true)

    private fun rejectedMultipart(watch: Boolean, expiredFirst: Boolean) {
        val a = conversation("alpha")
        val words = "rejected-first-" + "a".repeat(480) + "rejected-middle-" + "b".repeat(480) + "rejected-last"
        heldWork(a, watch, words)
        hangup(watch)
        historyUnavailable()
        mediaDialect = LiveDialect.FRAMELESS
        ackPacket = { !Media.content(it).contains("rejected-middle-") }
        silentWords = "rejected-middle-"
        val allowLast = AtomicBoolean(false)
        val blocked = AtomicInteger()
        refusePacket = {
            (Media.commentary(it) && Media.content(it).contains("rejected-last") && !allowLast.get())
                .also { refused -> if (refused) blocked.incrementAndGet() }
        }
        fake.finishHeldTurn(a, uid, 1_800_000_000.0)
        fixture(await(20_000) { media.size == 2 && total("rejected-middle-") == 1 && blocked.get() > 0 },
            "first two report pieces not offered with last backpressured")
        val old = media.last()
        val seq = requireNotNull(notice(a, watch, "rejected-first-"))
        val pending = app.live.javaClass.getDeclaredField("finalAppends").also { it.isAccessible = true }.get(app.live) as Map<*, *>
        fixture(await {
            pending[-seq]?.let { it.javaClass.getDeclaredField("outputWitness").also { field -> field.isAccessible = true }.getBoolean(it) } == true
        }, "first piece did not witness output")
        val middle = synchronized(old.sends) { old.sends.map { JSONObject(it) }.single { Media.commentary(it) &&
            Media.content(it).contains("rejected-middle-") } }
        assertFalse(app.outputHandoff.told(receipt(a, uid)))
        if (expiredFirst) {
            idle(8_100)
            app.live.checkLifetime()
            val uncertain = app.live.javaClass.getDeclaredField("uncertainRows").also { it.isAccessible = true }.get(app.live) as Set<*>
            assertTrue(-seq in uncertain)
            assertSame(old, media.last())
            assertTrue(app.live.active)
        }
        silentWords = null
        ackPacket = { true }
        old.event?.invoke(JSONObject().put("type", "error").put("error", JSONObject()
            .put("type", "invalid_request_error").put("client_event_id", middle.getString("event_id"))).toString())
        fixture(await(20_000) { media.size == 3 && media.last().told("rejected-middle-") == 1 },
            "explicit rejection did not preserve and retry the original report")
        val retry = media.last()
        assertEquals(0, old.told("rejected-last"))
        assertEquals(seq, notice(a, watch, "rejected-first-"))
        assertFalse("a rejected middle piece must prevent settlement despite prefix speech", app.outputHandoff.told(receipt(a, uid)))
        val attempts = saved(a, watch)!!.getJSONArray("silent_attempts")
        assertTrue((0 until attempts.length()).any { attempts.getJSONArray(it).let { entry -> entry.getLong(0) == -seq && entry.getInt(1) == 1 } })
        val notices = saved(a, watch)!!.getJSONArray("notices")
        val body = (0 until notices.length()).map { notices.getJSONObject(it) }.single { it.getLong("seq") == seq }.getString("text")
        val expected = LiveWire.append("commentary", null, body).map { JSONObject(it).getString("content") }
        allowLast.set(true)
        assertTrue(await(15_000) { app.outputHandoff.told(receipt(a, uid)) && notice(a, watch, "rejected-first-") == null })
        val actual = synchronized(retry.sends) { retry.sends.map { JSONObject(it) }.filter { Media.commentary(it) }
            .map { Media.content(it) }.filter { it in expected } }
        assertEquals(expected, actual)
        assertEquals(0, old.told("rejected-last"))
        assertSame(retry, media.last())
        assertEquals(1, fake.rawPrompts.size)
    }
    @Test fun phoneRejectedMultipartPiecePreservesReportForRetry() = rejectedMultipart(false, expiredFirst = false)
    @Test fun watchRejectedMultipartPieceAfterExpiryPreservesReportForRetry() = rejectedMultipart(true, expiredFirst = true)

    private fun spokenBeforeBind(watch: Boolean) {
        val a = unbound(watch, silent = false)
        assertNull(notice(a, watch, answer))
        val before = ShadowLog.getLogsForTag("HermesVoiceHandoff").size
        app.live.end(kind = "hangup", confirmed = true)
        idle(5_000); settle()
        assertFalse(app.live.active)
        assertEquals(2, media.size)
        assertEquals(1, total(answer))
        assertTrue(app.outputHandoff.told(receipt(a, uid)))
        assertFalse(ShadowLog.getLogsForTag("HermesVoiceHandoff").drop(before).any { it.msg.contains("mode=text") && it.msg.contains("reason=reopen") })
    }
    @Test fun synchronousPhoneNoticeOutputNeedsNoFailedReopenFallback() = spokenBeforeBind(false)
    @Test fun synchronousWatchNoticeOutputNeedsNoFailedReopenFallback() = spokenBeforeBind(true)

    private fun longRetryAfter(watch: Boolean) {
        val a = unbound(watch)
        val m = media.last()
        val seq = requireNotNull(notice(a, watch, answer))
        val next = "Nothing was submitted. retry-after-following-status"
        assertTrue(app.live.follow.notice(key(a, watch), "", "earlier-call", next, next))
        val failures = AtomicInteger()
        fake.readFault = { kind, _ ->
            if (kind == "messages") {
                failures.incrementAndGet()
                MockResponse().setResponseCode(429).setHeader("Retry-After", "60")
            } else null
        }
        fixture(await(12_000) { failures.get() > 0 && app.live.state.value.endReason == "resume_refused" }, "long Retry-After did not preserve the generation's debt")
        val before = m.bodies(answer)
        idle(8_000); settle()
        assertFalse(app.live.active)
        assertEquals(2, media.size)
        assertEquals(before, m.bodies(answer))
        assertEquals(seq, notice(a, watch, answer))
        assertNotNull(notice(a, watch, next))
        assertEquals(0, saved(a, watch)!!.getJSONArray("silent_attempts").length())
        assertFalse(app.outputHandoff.told(receipt(a, uid)))
    }
    @Test fun phoneLongRetryAfterRetainsSilentAndUnofferedNotices() = longRetryAfter(false)
    @Test fun watchLongRetryAfterRetainsSilentAndUnofferedNotices() = longRetryAfter(true)

    private fun shortRetryAfter(watch: Boolean) {
        val a = unbound(watch)
        val m = media.last()
        val seq = requireNotNull(notice(a, watch, answer))
        val first = java.util.concurrent.atomic.AtomicLong(-1)
        fake.readFault = { kind, _ ->
            if (kind == "messages" && first.compareAndSet(-1, android.os.SystemClock.elapsedRealtime()))
                MockResponse().setResponseCode(429).setHeader("Retry-After", "4") else null
        }
        fixture(await(12_000) { first.get() >= 0 }, "short Retry-After did not reach the history read")
        historyRecovered()
        fixture(await(15_000) { app.live.state.value.boundSessionId == a }, "short Retry-After did not recover on the same call")
        assertTrue(android.os.SystemClock.elapsedRealtime() - first.get() >= 4_000L)
        assertSame(m, media.last())
        assertEquals(seq, notice(a, watch, answer))
        assertFalse(app.outputHandoff.told(receipt(a, uid)))
        m.speak(answer)
        assertTrue(await { app.outputHandoff.told(receipt(a, uid)) })
        barrier(a, watch)
    }
    @Test fun phoneShortRetryAfterRecoversSameCall() = shortRetryAfter(false)
    @Test fun watchShortRetryAfterRecoversSameCall() = shortRetryAfter(true)

    /** Latch one actual history retry, with other reads still failing, to prove stale
     * responses cannot authorize a different generation or rekeyed destination. */
    private fun holdRetry(a: String): CountDownLatch {
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1).also { releases += it }
        val once = AtomicBoolean()
        fake.messagesHook = { s, _, _ ->
            if (s == a && once.compareAndSet(false, true)) {
                entered.countDown()
                check(release.await(30, TimeUnit.SECONDS))
                0
            } else 503
        }
        fixture(await(12_000) { entered.count == 0L }, "no in-flight history retry")
        return release
    }
    private fun rekey(watch: Boolean) {
        val a = unbound(watch)
        val old = media.last()
        val seq = requireNotNull(notice(a, watch, answer))
        val release = holdRetry(a)
        val tip = fake.compress(a)
        runBlocking { app.wiring().core.sessions.listConversations(false, adoptMarked = false) }
        fixture(await { notice(tip, watch, answer) == seq }, "the original UID notice did not move with its lease")
        assertFalse(app.outputHandoff.told(receipt(tip, uid)))
        assertNull(app.live.state.value.boundSessionId)
        old.speak(answer)
        assertTrue("actual speech during rekey settles the same UID", await { app.outputHandoff.told(receipt(tip, uid)) })
        assertNull(notice(tip, watch, answer))
        idle(8_000); settle()
        assertEquals(1, old.bodies(answer))
        release.countDown()
        barrier(tip, watch)
        assertSame(old, media.last())
    }
    @Test fun ackedPhoneUidSurvivesUnboundRekey() = rekey(false)
    @Test fun ackedWatchUidSurvivesUnboundRekey() = rekey(true)

    private fun staleRetry(watch: Boolean, scopeChange: Boolean) {
        val a = unbound(watch)
        val old = media.last()
        val seq = requireNotNull(notice(a, watch, answer))
        val identity = receipt(a, uid)
        val release = holdRetry(a)
        if (scopeChange) {
            val oldScope = app.bodyScope()
            app.tokens.clear()
            app.invalidateSessionTitles()
            assertNull(app.bodyScope())
            fake.setCreatedSource(a, "discord")
            fake.accessToken = "review-B-access"; fake.refreshToken = "review-B-refresh"
            app.tokens.save(HermesBearerSession(fake.accessToken, fake.refreshToken, null, "basic", "review-account-B"))
            assertNotEquals(oldScope, app.bodyScope())
            // The old normal GET remains held in the fake. Only B's reads recover.
            fake.messagesHook = { session, _, _ -> if (session == a) 503 else 0 }
            fake.reconciliationMessagesHook = fake.messagesHook
            val b = conversation("beta")
            val next = ready(watch)
            app.live.bindSession(b)
            fixture(await(12_000) { app.live.state.value.boundSessionId == b }, "new account did not bind its own conversation")
            val count = old.bodies(answer)
            val spoken = ShadowLog.getLogsForTag("HermesVoiceHandoff").count { it.msg.contains("reason=spoken") }
            release.countDown()
            old.speak(answer); settle()
            assertEquals(spoken, ShadowLog.getLogsForTag("HermesVoiceHandoff").count { it.msg.contains("reason=spoken") })
            row(b, "review-new-scope-barrier", "new-scope-barrier")
            assertTrue(await(15_000) { next.told("review-new-scope-barrier") == 1 && app.outputHandoff.told(receipt(b, "new-scope-barrier")) })
            assertFalse(app.outputHandoff.told(identity))
            assertEquals(count, old.bodies(answer))
            assertEquals(b, app.live.state.value.boundSessionId)
            assertSame(next, media.last())
            assertEquals(0, next.bodies(answer))
        } else {
            app.live.end(kind = "hangup", confirmed = true)
            fixture(await(20_000) { media.size == 3 && total(answer) == 2 }, "second generation did not retain exact notice")
            assertEquals(seq, notice(a, watch, answer))
            release.countDown()
            old.speak(answer); settle()
            assertFalse(app.outputHandoff.told(identity))
            assertNull(app.live.state.value.boundSessionId)
            media.last().speak(answer)
            assertTrue(await { app.outputHandoff.told(identity) })
            barrier(a, watch, expectedOffers = 2)
        }
    }
    @Test fun oldPhoneRetryCannotBindOrSettleRestartedCall() = staleRetry(false, false)
    @Test fun oldWatchRetryCannotBindOrSettleRestartedCall() = staleRetry(true, false)
    @Test fun oldPhoneRetryCannotCrossSignoutScope() = staleRetry(false, true)
    @Test fun oldWatchRetryCannotCrossSignoutScope() = staleRetry(true, true)
}
