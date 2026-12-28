package com.rumi.hermesvoice.phone

import com.rumi.hermesvoice.core.TestAudio
import com.rumi.hermesvoice.core.auth.HermesBearerSession
import io.mockk.coEvery
import io.mockk.mockkStatic
import io.mockk.unmockkStatic
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.Job
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.RecordedRequest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.annotation.LooperMode

/**
 * R124 (R121 F12): a Phone voice request belongs to the sign-in it started in. Its late outcome (the speech server's auth loss, a refused
 * refresh) after another account signed in on the same screen changes nothing there: that account stays signed in, its screen says
 * nothing of the earlier request and its selection and history stay. The actual public voice path ([PhoneViewModel.submitQaWav]: the Talk
 * path without the recorder) against the dashboard contract double with real HTTP refresh; the browser sign-in is synthetic as in
 * [PhoneAsyncAuthOriginR9hRoboTest]. Every held HTTP worker is released in finally.
 */
@RunWith(RobolectricTestRunner::class)
@LooperMode(LooperMode.Mode.PAUSED)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], qualifiers = "w411dp-h1280dp")
class PhoneVoiceFenceR124RoboTest : PhoneNavRoboBase() {
    private val key = "session_list_titles_v1"
    private fun listJob(m: PhoneViewModel) = PhoneViewModel::class.java.getDeclaredField("listJob").also { it.isAccessible = true }.get(m) as? Job

    private fun signInB(m: PhoneViewModel, b: String): HermesBearerSession {
        m.signOut()
        fake.rows.keys.filter { it != b }.forEach { fake.setCreatedSource(it, "discord") }
        fake.accessToken = "synthetic-B-access"; fake.refreshToken = "synthetic-B-refresh"
        val auth = HermesBearerSession(fake.accessToken, fake.refreshToken, null, "basic", "account-B")
        mockkStatic("com.rumi.hermesvoice.phone.SignInKt")
        try {
            coEvery { runNativeSignIn(any(), any()) } coAnswers { app.tokens.save(auth); "Signed in (synthetic browser completion)" }
            m.signIn()
            waitFor("B public sign-in actually publishes its real list") { m.state.value.signedIn && shown(m) == listOf(b) && listJob(m)?.isCompleted == true }
            waitFor("B durable title snapshot") { app.localStore.getString(key)?.contains(b) == true && app.localStore.getString(key)?.contains(app.sessionListScope()!!) == true }
        } finally { unmockkStatic("com.rumi.hermesvoice.phone.SignInKt") }
        return auth
    }

    private fun staleVoice(status: Int) {
        val a = titled("A voice", "r124-voice-a"); val b = titled("B voice", "r124-voice-b")
        seed(a, 2, "A"); seed(b, 2, "B")
        val m = showWith(a, b); openSettled(m, a)
        waitFor("A initial list closes") { listJob(m)?.isCompleted == true }
        val original = fake.server.dispatcher
        val entered = CountDownLatch(1); val release = CountDownLatch(1)
        fake.server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val response = original.dispatch(request)
                if (request.requestUrl!!.encodedPath == "/auth/native/refresh") {
                    entered.countDown(); check(release.await(30, TimeUnit.SECONDS)) { "A release timeout" }
                    return if (status == 400) MockResponse().setResponseCode(400).setBody("{\"error\":\"session_expired\"}") else response
                }
                return response
            }
        }
        // Only once the refresh is held: any other request of the app may be the one that asks for it.
        fake.refreshAccepted = status == 200
        fake.rejectAccessTokens = setOf(fake.accessToken)
        try {
            m.submitQaWav(TestAudio.speechWav())
            waitFor("A's voice request is held at its real refresh") { entered.count == 0L }
            val auth = signInB(m, b)
            m.open(m.state.value.conversations.single().owned)
            waitFor("B's selection and history are published") { m.state.value.selected?.storedSessionId == b && m.state.value.history.any { it.text.startsWith("B-") } }
            val history = m.state.value.history
            val failure = m.state.value.failure
            val line = m.state.value.status
            release.countDown()
            waitFor("A's voice request ends", 30_000) { app.phoneTurns.value == 0 }
            settle()
            assertEquals("B's sign-in is untouched", auth, app.tokens.load())
            assertTrue("A's voice result does not sign the B screen out", m.state.value.signedIn)
            assertEquals("nor says A's outcome on B's screen", failure, m.state.value.failure)
            assertEquals("nor changes B's status line", line, m.state.value.status)
            assertEquals(b, m.state.value.selected?.storedSessionId)
            assertEquals(history, m.state.value.history)
            assertTrue("A submits no prompt", fake.prompts.isEmpty())
        } finally {
            release.countDown()
            fake.server.dispatcher = original
        }
    }

    @Test fun V01_aVoiceRequestOfTheEarlierSignInEndingInAuthLossLeavesTheNextAccountAsItWas() = staleVoice(401)
    @Test fun V02_aVoiceRequestOfTheEarlierSignInWhoseRefreshIsRefusedLeavesTheNextAccountAsItWas() = staleVoice(400)
}
