package com.rumi.hermesvoice.phone

import android.content.Context
import com.rumi.hermesvoice.core.VoiceOrigin
import com.rumi.hermesvoice.core.live.LiveTranscriptFragment
import com.rumi.hermesvoice.core.auth.HermesDashboardEndpoint
import com.rumi.hermesvoice.core.net.HistoryMessage
import com.rumi.hermesvoice.core.notify.ReplyAlert
import com.rumi.hermesvoice.core.sessions.AppSources
import com.rumi.hermesvoice.core.voice.UnplayedReplyStore
import java.io.File
import java.security.MessageDigest
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.LooperMode



/** BASELINE_COMPILE_UNVERIFIED / NOT_EXECUTED. Uses the existing R5 scoped
 * unplayed fixture and the R99 Live archive fixture, not a provider call.
 * This checks a closed local transcript plus restored replay memory; active
 * provider media, shared UID relations and in-flight clear races remain separate acceptance cases.
 */
@RunWith(RobolectricTestRunner::class)
@LooperMode(LooperMode.Mode.PAUSED)
@Config(sdk = [34])
class OrdinaryClearReplayC128RoboTest : PhoneRoboBase() {
    class C128Setup(message: String) : IllegalStateException(message)
    @Before fun setUp() { baseSetUp() }
    @After fun tearDown() { try { closeFixture130(app) { pump() } } finally { baseTearDown() } }

    private fun storeKey(): String {
        val endpoint = HermesDashboardEndpoint.parse(app.settings.dashboardUrl)
        val digest = MessageDigest.getInstance("SHA-256")
            .digest("$endpoint|${app.settings.profile}".toByteArray())
            .take(8).joinToString("") { "%02x".format(it) }
        return UnplayedReplyStore.KEY + "_" + digest
    }

    private fun liveSnapshot(): Map<String, List<Byte>> = app.noBackupFilesDir.walkTopDown()
        .filter { f -> f.isFile && (f.path.startsWith(File(app.noBackupFilesDir, "live_transcripts_v1").path + File.separator) ||
            (f.parentFile == app.noBackupFilesDir && f.name.startsWith("live_text_context_v1"))) }
        .associate { it.relativeTo(app.noBackupFilesDir).path to it.readBytes().toList() }

    @Test fun C01_ordinaryClearRemovesDurableAndMemoryReplayButKeepsLiveOwnedCopyAndWiring() {
        val text = "c128 ordinary replay words also retained by Live"
        val session = fake.addStoredSession(AppSources.CONVERSATION, "C128 ordinary replay", false) { emptyList() }
        val stable = app.sessionListScope() ?: throw C128Setup("no stable account")
        val namespace = app.bodyScope() ?: throw C128Setup("no authenticated generation")
        val prefs = app.getSharedPreferences(UnplayedReplyStore.PREFERENCES_NAME, Context.MODE_PRIVATE)
        val replay = UnplayedReplyStore(SharedPreferencesKeyValueStore(prefs), key = storeKey())
        val identity = ReplyAlert.identityOf("c128-replay-turn", "final")
        if (!replay.put(UnplayedReplyStore.Entry(identity, "c128-replay-turn", VoiceOrigin.PHONE, null, session, false, text, System.currentTimeMillis()))) {
            throw C128Setup("replay fixture did not commit")
        }
        if (!app.messageArchive.putRow(stable, session, HistoryMessage(1L, "assistant", text, 1.0))) {
            throw C128Setup("ordinary row did not commit")
        }
        val wiring = app.wiring()
        if (wiring.core.orchestrator.unplayedReplies.value.none { it.identity == identity }) {
            throw C128Setup("real orchestrator did not restore the scoped replay fixture")
        }
        if (!prefs.all.values.any { it?.toString()?.contains(text) == true }) throw C128Setup("no replay body on disk")
        val call = app.liveTranscript.begin(namespace)
        call.record(LiveTranscriptFragment(true, "c128 Live-only record", 0L, 10L))
        call.record(LiveTranscriptFragment(false, text, 10L, 20L))
        call.finish()
        runBlocking { app.liveTranscript.flush() }
        val before = liveSnapshot()
        if (before.isEmpty() || before.values.none { String(it.toByteArray(), Charsets.UTF_8).contains(text) }) {
            throw C128Setup("Live-owned shared words were not saved")
        }
        val settings = app.settings.watchSettings()
        val liveState = app.live.state.value
        val prompts = fake.rawPrompts.size
        val creates = fake.rpcLog.count { it.optString("method") == "session.create" }
        assertTrue("public ordinary clear reports a real commit", runBlocking { app.deleteChatMessages() })
        assertEquals("all Live bytes remain identical", before, liveSnapshot())
        assertEquals("ordinary body is removed", 0, MessageArchive(File(app.noBackupFilesDir, "messages_v1")).count(stable, session))
        assertFalse("passive preference read finds no ordinary replay body", prefs.all.values.any { it?.toString()?.contains(text) == true })
        assertTrue("fresh replay repository has no deleted entry", UnplayedReplyStore(SharedPreferencesKeyValueStore(prefs), key = storeKey()).all().none { it.identity == identity })
        assertTrue("orchestrator replay memory is purged too", wiring.core.orchestrator.unplayedReplies.value.none { it.identity == identity })
        assertSame("ordinary clear is not sign-out/revoke", wiring, app.existingWiring())
        assertEquals(namespace, app.bodyScope())
        assertEquals(stable, app.sessionListScope())
        assertEquals(settings, app.settings.watchSettings())
        assertEquals(liveState, app.live.state.value)
        assertEquals("no submission", prompts, fake.rawPrompts.size)
        assertEquals("no creation", creates, fake.rpcLog.count { it.optString("method") == "session.create" })
    }
}
