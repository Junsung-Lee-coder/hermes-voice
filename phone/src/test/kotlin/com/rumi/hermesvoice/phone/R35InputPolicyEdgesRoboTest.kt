package com.rumi.hermesvoice.phone

import com.rumi.hermesvoice.core.ChatSendResult
import com.rumi.hermesvoice.core.SendDelivery
import com.rumi.hermesvoice.core.headset.VoiceOutput
import com.rumi.hermesvoice.core.auth.HermesBearerSession
import kotlinx.coroutines.cancel
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** Supplemental policy/store/handoff boundary controls. The eight real caller RED/GREEN
 * witnesses remain byte-identical in R33InputReturnRoboTest; this is not a pre-edit RED claim. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class R35InputPolicyEdgesRoboTest : PhoneRoboBase() {
    @Before fun setup() = baseSetUp()
    @After fun cleanup() { app.mainScope.cancel(); baseTearDown() }
    private fun scope() = app.bodyScope()!!
    @Test fun chosenOutputKeepsPermitsUntilTypedModeBecomesEffectiveAgain() {
        val ns = scope()
        val input = app.replyInput
        for (back in listOf(VoiceOutput.Default, VoiceOutput.None)) {
            app.settings.voiceOutput = VoiceOutput.Phone
            app.voiceOutputChanged()
            input.voiceAccepted(ns)
            val permit = requireNotNull(input.audioPermit())
            val revision = input.state().revision
            val id = input.beginTyped(ns)
            assertTrue(input.state().playable)
            assertTrue(input.persistBeforeTyped(ns, id))
            assertFalse(SessionReplyInput(app).state().pending)
            input.acceptedTyped(ns, id)
            assertEquals(revision + 1, input.state().revision)
            assertTrue(SessionReplyInput(app).state().playable)
            assertEquals(SessionReplyInput.Dispatch.READY, input.dispatch(permit) {})
            app.settings.voiceOutput = back
            app.voiceOutputChanged()
            assertTrue(input.state().text)
            assertEquals(revision + 1, input.state().textRevision)
            assertTrue(SessionReplyInput(app).state().text)
            input.voiceAccepted(ns)
            assertTrue(input.state().playable)
            assertEquals(SessionReplyInput.Dispatch.DENIED, input.dispatch(permit) { fail() })
        }
    }

    @Test fun textPersistsInANewPolicyReaderWithoutBodyOrCrossClientClaims() {
        val ns = scope(); val p = app.replyInput
        p.voiceAccepted(ns); val token = p.beginTyped(ns); p.acceptedTyped(ns, token)
        val fresh = SessionReplyInput(app)
        assertTrue(fresh.state().text); assertFalse(fresh.state().pending); assertFalse(fresh.state().playable)
        assertFalse(fresh.withAudioPermission { fail("text cannot hand off a packet"); true })
        val stored = JSONObject(app.localStore.getString("session_reply_input_v1")!!)
        assertEquals(setOf("scope", "text", "revision", "text_revision", "pending"), stored.keys().asSequence().toSet())
    }
    @Test fun provenUnsentReleasesOnlyItsHoldAndKeepsVoice() {
        val ns = scope(); val p = app.replyInput; p.voiceAccepted(ns)
        val a = p.beginTyped(ns); val b = p.beginTyped(ns)
        p.finishedTyped(ns, a, ChatSendResult.Failed("unsent", delivery = SendDelivery.NOT_SENT))
        assertFalse(p.state().text); assertTrue(p.state().pending); assertFalse(p.state().playable)
        p.finishedTyped(ns, b, ChatSendResult.Failed("unsent", delivery = SendDelivery.NOT_SENT))
        assertTrue(p.state().playable)
    }
    @Test fun uncertainAdmissionHoldsWithoutFabricatingTextAndLaterPositiveVoiceCanProceed() {
        val ns = scope(); val p = app.replyInput; p.voiceAccepted(ns)
        val a = p.beginTyped(ns)
        val uncertain = ChatSendResult.Failed("unknown", delivery = SendDelivery.POSSIBLY_SENT)
        p.finishedTyped(ns, a, uncertain)
        assertEquals(SendDelivery.POSSIBLY_SENT, uncertain.delivery)
        assertFalse(p.state().text); assertTrue(p.state().pending); assertFalse(p.state().playable)
        assertFalse(SessionReplyInput(app).state().playable)
        p.voiceAccepted(ns)
        assertTrue(p.state().playable)
    }
    @Test fun aQueuedPermissionIsRecheckedAtActualPacketHandoff() {
        val ns = scope(); val p = app.replyInput; p.voiceAccepted(ns)
        assertTrue(p.state().playable) // queue-time observation, not a lease
        val token = p.beginTyped(ns)
        assertTrue(kotlinx.coroutines.runBlocking(kotlinx.coroutines.Dispatchers.IO) { p.persistBeforeTyped(ns, token) })
        assertTrue(SessionReplyInput(app).state().pending)
        var packets = 0
        assertFalse(p.withAudioPermission { packets++; true })
        p.acceptedTyped(ns, token)
        assertFalse(p.withAudioPermission { packets++; true }); assertEquals(0, packets)
    }
    @Test fun aPositiveTextBoundaryStopsTheNextUnsentPiece() {
        val ns = scope(); val p = app.replyInput; p.voiceAccepted(ns)
        var packets = 0
        assertTrue(p.withAudioPermission {
            packets++
            val token = p.beginTyped(ns); p.acceptedTyped(ns, token)
            true // first piece was already accepted and is not retractable
        })
        assertFalse(p.withAudioPermission { packets++; true }); assertEquals(1, packets)
    }
    @Test fun replacementLoginCannotInheritModeOrBeChangedByOldAcceptance() {
        val old = scope(); val p = app.replyInput
        val token = p.beginTyped(old); p.acceptedTyped(old, token)
        assertFalse(p.state().playable)
        app.tokens.saveLogin(HermesBearerSession(fake.accessToken, fake.refreshToken, null, "basic", "other"))
        assertNotEquals(old, scope()); assertTrue(p.state().playable)
        p.acceptedTyped(old, token); assertFalse(p.state().text); assertTrue(p.state().playable)
        assertTrue(SessionReplyInput(app).state().playable)
    }
}
