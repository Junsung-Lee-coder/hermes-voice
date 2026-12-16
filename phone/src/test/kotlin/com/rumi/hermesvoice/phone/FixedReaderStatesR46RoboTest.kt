package com.rumi.hermesvoice.phone

import android.Manifest
import com.rumi.hermesvoice.core.VoiceOrigin
import com.rumi.hermesvoice.core.live.FixedReader
import com.rumi.hermesvoice.core.sessions.AppSources
import com.rumi.hermesvoice.core.sessions.OwnedRole
import com.rumi.hermesvoice.core.sessions.OwnedSession
import com.rumi.hermesvoice.core.settings.WatchSettings
import com.rumi.hermesvoice.core.voice.RoutingContract
import com.rumi.hermesvoice.phone.live.LiveRoute
import com.rumi.hermesvoice.phone.live.LiveTransport
import java.io.File
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/** What the Phone's real PhoneViewModel says when a fixed reader has more than one fact to tell or nothing to show on its newest page. The provider peer and the dashboard are simulated. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class FixedReaderStatesR46RoboTest : PhoneRoboBase() {
    private class Media : LiveTransport {
        @Volatile var event: ((String) -> Unit)? = null
        var mic: ((Boolean) -> Unit)? = null
        override fun observeMicrophone(listener: (Boolean) -> Unit) { mic = listener }
        override suspend fun connect(history: JSONArray, event: (String) -> Unit) { this.event = event; mic?.invoke(true); event("{\"type\":\"session.started\",\"session\":{\"id\":\"provider\"}}") }
        override fun send(json: String) = true
        override fun mute(muted: Boolean) {}
        override fun output(enabled: Boolean) {}
        override fun silence() {}
        override fun close() {}
        fun transcript(text: String, start: Long, end: Long) = event?.invoke(JSONObject().put("type", "session.input_transcript.delta").put("event_id", "e$start").put("delta", text).put("start_ms", start).put("end_ms", end).toString())
    }
    private val media = ArrayList<Media>()
    private val root get() = File(app.noBackupFilesDir, "live_transcripts_v1")
    @Before fun setUp() {
        baseSetUp(); shadowOf(app).grantPermissions(Manifest.permission.RECORD_AUDIO)
        app.live.transportFactory = { Media().also { media += it } }
        app.live.routeFactory = { object : LiveRoute { override fun open() = true; override fun valid() = true; override fun close() {} } }
        app.live.admission = { app.live.admitted(it) }
        app.settings.saveWatchSettings(WatchSettings(phoneLiveEnabled = true, watchLiveEnabled = true))
    }
    @After fun tearDown() { app.live.end(); settle(); root.deleteRecursively(); baseTearDown() }
    private fun call(): Media {
        assertTrue(app.live.start(VoiceOrigin.PHONE, null))
        assertTrue(await { app.live.state.value.ready })
        return media.last()
    }
    private fun router(id: String = "router-1"): String {
        fake.addForeignRow(id, AppSources.ROUTER, title = "Hermes Voice router")
        fake.setCreatedSource(id, AppSources.ROUTER)
        app.wiring().core.sessions.registry.put(OwnedSession(id, OwnedRole.ROUTER, "Hermes Voice router", "", "", false, 1L, RoutingContract.VERSION))
        return id
    }
    private fun reader(vm: PhoneViewModel) = vm.state.value.fixedReader!!
    private fun routing(): PhoneViewModel = PhoneViewModel(app).also { vm ->
        vm.openFixedReader(FixedReader.ROUTING)
        assertTrue(await { !reader(vm).loading })
    }

    @Test fun anUnreadableRecordAndAFailedSaveAreBothSaid() {
        File(app.noBackupFilesDir, "live_transcripts_v1").deleteRecursively()
        assertTrue("a private path that cannot hold the record", root.createNewFile())
        val m = call()
        val vm = PhoneViewModel(app); vm.openFixedReader(FixedReader.LIVE)
        m.transcript("unsaved-words", 1000, 1200)
        assertTrue("the speech is on screen", await { reader(vm).history.any { it.text.contains("unsaved-words") } })
        assertTrue("both facts: ${reader(vm).notice}", await(10_000) { reader(vm).notice.orEmpty().let { it.contains("could not be saved") && it.contains("couldn't be read") } })
    }

    /**
     * C138 (review137 F3): the record of a login lives under its stable account (R124), and there is no per-call or total bound (C136/A06),
     * so the earlier fixture (a 65 MiB file under the login namespace, "at capacity") no longer described this app. A saved call whose header
     * cannot be read is not trusted at all, one with a torn line shows its readable words, and both are said as partly unreadable; new speech
     * is still saved, and no failed save is said.
     */
    @Test fun aPartlyReadRecordIsSaidAndNewSpeechIsStillSaved() {
        val account = app.sessionListScope()!!
        assertTrue("the stable account is not the login namespace", account != app.bodyScope())
        val dir = File(root, account).apply { assertTrue(mkdirs()) }
        File(dir, "call-%016x.jsonl".format(9L)).writeText("not a transcript header\n" + JSONObject().put("i", true).put("t", "never-shown").put("a", 0).put("b", 1) + "\n")
        File(dir, "call-%016x.jsonl".format(10L)).writeText(JSONObject().put("v", 1).put("scope", account).put("call", 10L).toString() + "\n" +
            JSONObject().put("i", true).put("t", "kept-words").put("a", 0).put("b", 10) + "\n{torn\n")
        val vm = PhoneViewModel(app); vm.openFixedReader(FixedReader.LIVE)
        assertTrue("the readable words of the torn call are shown", await(10_000) { reader(vm).history.any { it.text.contains("kept-words") } })
        assertTrue("the unreadable part is said: ${reader(vm).notice}", await(10_000) { reader(vm).notice.orEmpty().contains("could not be read") })
        assertFalse("nothing of a call whose header cannot be read is shown", reader(vm).history.any { it.text.contains("never-shown") })
        val m = call()
        m.transcript("new-words", 1000, 1200)
        assertTrue("the speech is on screen", await { reader(vm).history.any { it.text.contains("new-words") } })
        assertTrue("and saved under the account: no capacity bound", await(10_000) {
            dir.listFiles().orEmpty().any { f -> f.name.startsWith("call-") && f.name != "call-%016x.jsonl".format(9L) && f.name != "call-%016x.jsonl".format(10L) && f.readText().contains("new-words") }
        })
        assertFalse("no failed save is said: ${reader(vm).notice}", reader(vm).notice.orEmpty().let { it.contains("not saved") || it.contains("could not be saved") })
        assertTrue("the unreadable part is still said", reader(vm).notice.orEmpty().contains("could not be read"))
        assertEquals("the unreadable call is left in place", "not a transcript header", File(dir, "call-%016x.jsonl".format(9L)).readLines().first())
    }

    @Test fun theWatchMirrorSaysPartialForTheSameUnreadableRecord() {
        File(app.noBackupFilesDir, "live_transcripts_v1").deleteRecursively()
        assertTrue(root.createNewFile())
        val scope = app.bodyScope()!!
        val m = call()
        m.transcript("unsaved-words", 1000, 1200)
        assertTrue(await(10_000) { app.liveTranscript.view.value.saveFailure != null })
        val page = runBlocking { app.liveTranscript.page(scope, 0, 50) }
        assertTrue("rows and partial travel together", page != null && page.partial && page.rows.any { it.text.contains("unsaved-words") })
    }

    @Test fun aNewestRouterPageOfOnlyHiddenRowsDoesNotClaimThereIsNoRouter() {
        val id = router()
        repeat(PhoneViewModel.HISTORY_PAGE) { fake.injectRow(id, "system", "hidden-$it", hiddenKind = true) }
        val vm = routing()
        assertTrue(reader(vm).history.isEmpty()); assertTrue("older rows can still be loaded", reader(vm).hasOlder)
        assertFalse("a router exists: ${reader(vm).empty}", reader(vm).empty.orEmpty().contains("No routing conversation"))
    }

    @Test fun aRouterWithNothingVisibleAtAllDoesNotClaimThereIsNoRouter() {
        val id = router()
        fake.injectRow(id, "system", "hidden-only", hiddenKind = true)
        val vm = routing()
        assertFalse("nothing older", reader(vm).hasOlder)
        assertFalse("a router exists: ${reader(vm).empty}", reader(vm).empty.orEmpty().contains("No routing conversation"))
    }

    @Test fun olderRowsBehindAHiddenPageAreStillReachable() {
        val id = router()
        fake.injectRow(id, "user", "older-visible")
        repeat(PhoneViewModel.HISTORY_PAGE) { fake.injectRow(id, "system", "hidden-$it", hiddenKind = true) }
        val vm = routing()
        vm.loadOlderFixed()
        assertTrue(await { reader(vm).history.any { it.text.contains("older-visible") } })
        assertEquals(null, reader(vm).empty)
    }

    @Test fun noRegisteredRouterIsStillSaidPlainly() {
        val vm = routing()
        assertEquals("No routing conversation yet.", reader(vm).empty)
    }
}
