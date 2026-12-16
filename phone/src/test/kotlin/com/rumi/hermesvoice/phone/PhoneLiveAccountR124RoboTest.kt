package com.rumi.hermesvoice.phone

import android.content.Context
import android.content.ContextWrapper
import com.rumi.hermesvoice.core.auth.HermesBearerSession
import com.rumi.hermesvoice.core.live.LiveTranscriptFragment
import java.io.File
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.annotation.LooperMode
import org.robolectric.util.ReflectionHelpers

/**
 * R124 (R121 F08, Owner94/95): the Phone's Live transcript record belongs to the stable account, not to one sign-in. Signing out ends
 * access at once (nothing is shown, a late callback of the ended sign-in is never saved) but does not delete the record: the same account
 * signed in again finds it in a fresh application object; another account never sees it. The real PhoneApp sign-out path and its Live
 * transcript store, a synthetic transcript, no provider or microphone.
 */
@RunWith(RobolectricTestRunner::class)
@LooperMode(LooperMode.Mode.PAUSED)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], qualifiers = "w411dp-h1280dp")
class PhoneLiveAccountR124RoboTest : PhoneNavRoboBase() {
    /** A precondition of the scenario that did not hold: a setup failure, never a behavioural result. */
    class R124Setup(message: String) : IllegalStateException(message)

    private val colds = ArrayList<PhoneApp>()

    @After fun r124Close() {
        colds.forEach { cold ->
            runCatching { cold.onTerminate() }
            runCatching { cold.appScope.coroutineContext[kotlinx.coroutines.Job]?.cancel() }
            runCatching { cold.mainScope.coroutineContext[kotlinx.coroutines.Job]?.cancel() }
        }
    }

    private fun until(what: String, timeoutMs: Long = 30_000, done: () -> Boolean) {
        if (!await(timeoutMs, done)) throw R124Setup("not reached: $what")
    }

    private fun coldApp(): PhoneApp {
        val fresh = PhoneApp()
        val context = object : ContextWrapper(app.baseContext) { override fun getApplicationContext(): Context = fresh }
        ReflectionHelpers.callInstanceMethod<Void>(fresh, "attach", ReflectionHelpers.ClassParameter.from(Context::class.java, context))
        if (PhoneApp.from(fresh) !== fresh) throw R124Setup("the cold application is not its own application context")
        fresh.onCreate()
        colds += fresh
        return fresh
    }

    private fun liveFiles(): List<File> = File(app.noBackupFilesDir, "live_transcripts_v1").walkTopDown().filter { it.isFile }.toList()
    private fun holds(file: File, text: String) = runCatching {
        String(file.readBytes(), Charsets.ISO_8859_1).contains(String(text.toByteArray(Charsets.UTF_8), Charsets.ISO_8859_1))
    }.getOrDefault(false)

    private fun record(text: String) {
        val ns = app.bodyScope() ?: throw R124Setup("not signed in")
        val call = app.liveTranscript.begin(ns)
        call.record(LiveTranscriptFragment(true, text, 0L, 10L)); call.finish()
        runBlocking { app.liveTranscript.flush() }
        until("the Live words are saved") { liveFiles().any { holds(it, text) } }
    }

    private fun rowsOf(owner: PhoneApp): List<String> {
        val ns = owner.bodyScope() ?: throw R124Setup("the cold app is not signed in")
        owner.liveTranscript.open(ns)
        runBlocking { owner.liveTranscript.flush() }
        return owner.liveTranscript.view.value.rows.map { it.text }
    }

    @Test fun L01_signingOutKeepsTheLiveTranscriptForTheSameAccountsNextSignIn() {
        val m = showing()
        record("r124 live words before sign-out")
        m.signOut(); settle()
        app.tokens.save(HermesBearerSession(fake.accessToken, fake.refreshToken, null, "basic", "jun")); settle()
        val rows = rowsOf(coldApp())
        assertTrue("the same account finds its Live transcript again after signing in again: $rows", rows.any { it.contains("r124 live words before sign-out") })
    }

    @Test fun L02_signedOutOrAnotherAccountNeverSeesItAndALateCallbackOfTheEndedSignInIsNotSaved() {
        val m = showing()
        val ns = app.bodyScope() ?: throw R124Setup("not signed in")
        val call = app.liveTranscript.begin(ns)
        call.record(LiveTranscriptFragment(true, "r124 private live words", 0L, 10L))
        runBlocking { app.liveTranscript.flush() }
        until("the Live words are saved") { liveFiles().any { holds(it, "r124 private live words") } }
        m.signOut(); settle()
        call.record(LiveTranscriptFragment(true, "r124 late after sign-out", 20L, 30L)); call.finish()
        runBlocking { app.liveTranscript.flush() }
        assertTrue("signed out, nothing of the record is shown", app.liveTranscript.view.value.rows.isEmpty())
        app.tokens.save(HermesBearerSession(fake.accessToken, fake.refreshToken, null, "basic", "r124-other-account")); settle()
        val rows = rowsOf(coldApp())
        assertTrue("another account never sees it: $rows", rows.none { it.contains("r124 private live words") })
        assertTrue("a late callback of the ended sign-in was never saved", liveFiles().none { holds(it, "r124 late after sign-out") })
    }
}
