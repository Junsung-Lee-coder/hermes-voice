package com.rumi.hermesvoice.phone

import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.swipeUp
import com.rumi.hermesvoice.core.sessions.ReceivedConversations
import java.io.InputStream
import java.io.OutputStream
import java.security.Key
import java.security.KeyStoreSpi
import java.security.Provider
import java.security.Security
import java.security.cert.Certificate
import java.util.Date
import java.util.Enumeration
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.annotation.LooperMode

/** SCRATCH HARNESS (never packaged): every key fetch of the in-memory keystore double, on any thread (one per session decrypt). */
object R92KeyReads {
    val all = AtomicInteger()
}

/** SCRATCH HARNESS (never packaged): [FakeAndroidKeyStore.Store] with a process-wide key-fetch counter; same keys, same behaviour. */
class R92CountingKeyStore : KeyStoreSpi() {
    private val inner = FakeAndroidKeyStore.Store()
    override fun engineGetKey(alias: String?, password: CharArray?): Key? {
        R92KeyReads.all.incrementAndGet()
        return inner.engineGetKey(alias, password)
    }
    override fun engineGetCertificateChain(alias: String?): Array<Certificate>? = inner.engineGetCertificateChain(alias)
    override fun engineGetCertificate(alias: String?): Certificate? = inner.engineGetCertificate(alias)
    override fun engineGetCreationDate(alias: String?): Date? = inner.engineGetCreationDate(alias)
    override fun engineSetKeyEntry(alias: String?, key: Key?, password: CharArray?, chain: Array<out Certificate>?) =
        inner.engineSetKeyEntry(alias, key, password, chain)
    override fun engineSetKeyEntry(alias: String?, key: ByteArray?, chain: Array<out Certificate>?) = inner.engineSetKeyEntry(alias, key, chain)
    override fun engineSetCertificateEntry(alias: String?, cert: Certificate?) = inner.engineSetCertificateEntry(alias, cert)
    override fun engineDeleteEntry(alias: String?) = inner.engineDeleteEntry(alias)
    override fun engineAliases(): Enumeration<String> = inner.engineAliases()
    override fun engineContainsAlias(alias: String?): Boolean = inner.engineContainsAlias(alias)
    override fun engineSize(): Int = inner.engineSize()
    override fun engineIsKeyEntry(alias: String?): Boolean = inner.engineIsKeyEntry(alias)
    override fun engineIsCertificateEntry(alias: String?): Boolean = inner.engineIsCertificateEntry(alias)
    override fun engineGetCertificateAlias(cert: Certificate?): String? = inner.engineGetCertificateAlias(cert)
    override fun engineStore(stream: OutputStream?, password: CharArray?) = inner.engineStore(stream, password)
    override fun engineLoad(stream: InputStream?, password: CharArray?) = inner.engineLoad(stream, password)
}

/**
 * R92 scroll read path. The real MainActivity, PhoneViewModel.contentDisplayed (the entry the chat list's viewport callback calls for
 * every change of the visible rows), FinalRecovery.displayed, the durable ReceivedConversations ledger, the revision it publishes and
 * the ViewModel's decorate of the conversation list. Counted, never altered: session decrypts (key fetches of the keystore double, on
 * the main thread and on every thread), synchronized token loads (including warm hits), list revisions, ledger bytes and history
 * requests. A display that reads nothing new must not repeat that work; an actual read, a display after leaving, a return and a
 * sign-out keep their meaning.
 * Simulated: the Data Layer (mockk), the keystore (in-memory AES), touch input; synthetic rows only. Not a frame-time measurement.
 */
@RunWith(RobolectricTestRunner::class)
@LooperMode(LooperMode.Mode.PAUSED)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], qualifiers = "w411dp-h1280dp")
class PhoneScrollReadPathR92RoboTest : PhoneNavRoboBase() {
    /** A scenario precondition that did not hold: a setup failure, never a behavioural result. */
    class R92Setup(message: String) : IllegalStateException(message)

    private class Open(val model: PhoneViewModel, val id: String, val ns: String)

    private val visibleChanges = 8
    private val others = 5
    private val transcript = 40
    private val mainReads = AtomicInteger()
    private val allReads = AtomicInteger()

    @Before fun r92CountKeyReads() {
        Security.removeProvider("AndroidKeyStore")
        Security.addProvider(object : Provider("AndroidKeyStore", 1.0, "R92 counting scratch keystore") {
            init {
                put("KeyStore.AndroidKeyStore", R92CountingKeyStore::class.java.name)
                put("KeyGenerator.AES", FakeAndroidKeyStore.Generator::class.java.name)
            }
        })
        val before = R92KeyReads.all.get()
        // A warm app token store no longer fetches the key on every bodyScope().
        // Use a fresh store over the actual preferences to prove the provider is installed.
        if (KeystoreTokenStore(app).loadReadOnly() == null) throw R92Setup("not signed in")
        if (R92KeyReads.all.get() == before) throw R92Setup("the counting keystore double is not the one in use")
        val main = Thread.currentThread()
        app.tokens.readObserver = {
            allReads.incrementAndGet()
            if (Thread.currentThread() === main) mainReads.incrementAndGet()
        }
        if (app.bodyScope() == null || mainReads.get() != 1) throw R92Setup("the app scope read is not counted")
    }

    @After fun r92StopCountingReads() {
        app.tokens.readObserver = null
    }

    private fun clearSeed(id: String) {
        val rows = fake.rows.getValue(id).messages
        synchronized(rows) { rows.clear() }
    }

    /** [count] rows: odd ids a user line, even ids a final answer with its own uid. */
    private fun serveTranscript(id: String, count: Int) {
        clearSeed(id)
        for (i in 1..count) {
            if (i % 2 == 1) fake.injectRow(id, "user", "question $i about the synthetic topic")
            else fake.injectFinalRow(id, "answer $i about the synthetic topic", 1_700_000_000.0 + i, "r92-$i")
        }
    }

    /** The durable ledger rows of [id] under [ns], as a restarted process would read them. */
    private fun ledger(id: String, ns: String): List<JSONObject> {
        val raw = app.localStore.getString(ReceivedConversations.KEY) ?: return emptyList()
        val root = JSONObject(raw)
        if (root.optString("scope") != ns) return emptyList()
        val rows = root.optJSONObject("sessions")?.optJSONObject(id)?.optJSONObject("rows") ?: return emptyList()
        return rows.keys().asSequence().map { rows.getJSONObject(it) }.toList()
    }

    private fun activity(): List<Long> = listOf(R92KeyReads.all.get().toLong(), allReads.get().toLong(), app.finalRecovery.revision.value,
        fake.restLog.size.toLong(), (app.localStore.getString(ReceivedConversations.KEY)?.hashCode() ?: 0).toLong())

    /** Until token reads, decrypts, revisions, requests and ledger bytes have all stood still for [windowMs]. */
    private fun quiet(what: String, windowMs: Long = 750, timeoutMs: Long = 30_000) {
        val end = System.nanoTime() + timeoutMs * 1_000_000
        var last = activity()
        var since = System.nanoTime()
        while (true) {
            pump()
            Thread.sleep(25)
            val now = activity()
            if (now != last) {
                last = now
                since = System.nanoTime()
            } else if (System.nanoTime() - since >= windowMs * 1_000_000) return
            if (System.nanoTime() > end) throw R92Setup("the app did not go quiet $what")
        }
    }

    /** Six listed conversations; the open one shows [transcript] rows and every one of them has been read once (an actual read). */
    private fun openReadConversation(): Open {
        val listed = (1..others).map { titled("Listed $it", "listed-r92-$it") }
        val id = titled("Scrolled", "scrolled-r92")
        listed.forEach { clearSeed(it) }
        serveTranscript(id, transcript)
        val model = showWith(*(listed + id).toTypedArray())
        openSettled(model, id)
        if (!await(20_000) { model.state.value.history.size == transcript }) throw R92Setup("the transcript is not shown")
        val ns = model.state.value.historyNamespace ?: throw R92Setup("no history namespace")
        if (ns != app.bodyScope()) throw R92Setup("the shown history is not of the current sign-in")
        model.contentDisplayed(id, model.state.value.history, ns)
        if (!await(20_000) { ledger(id, ns).size == transcript / 2 && ledger(id, ns).all { it.optBoolean("read") } }) {
            throw R92Setup("the transcript was not read")
        }
        quiet("after reading the transcript")
        if (app.received.unread(id)) throw R92Setup("the read conversation is still unread")
        return Open(model, id, ns)
    }

    /** [visibleChanges] different sets of visible rows, all read already, through the viewport callback's own entry. */
    private fun noOpVisibleChanges(open: Open) {
        val history = open.model.state.value.history
        for (i in 0 until visibleChanges) {
            val from = (i * 3) % (history.size - 6)
            open.model.contentDisplayed(open.id, history.subList(from, from + 6), open.ns)
            pump()
        }
        quiet("after the visible-row changes")
    }

    private fun composedRows(): Set<String> = rule.onAllNodes(SemanticsMatcher("a composed message row") {
        it.config.getOrNull(SemanticsProperties.TestTag)?.startsWith("message_") == true
    }).fetchSemanticsNodes().mapNotNull { it.config.getOrNull(SemanticsProperties.TestTag) }.toSet()

    /**
     * R102: runs [measure] until one run was not overlapped by FinalRecovery's periodic background reconcile (every 5 s while the screen
     * is visible; it also checks the sign-in and revises the list). Only that independently identified work is set apart: its history reads
     * carry the reconciliation marker ("RECONCILE " in the request log), seen in the run or its quiet tail. Requests and ledger work the
     * measured actions cause themselves (a scroll's own page read included) always stay in the result. Every set-apart run is printed
     * with its result and counted; at most six runs, and none free of a reconcile is a setup failure, never a result.
     */
    private fun <T> clean(what: String, measure: () -> T): T {
        var contaminated = 0
        repeat(6) { run ->
            val from = fake.restLog.size
            val result = measure()
            quiet("after a run of $what")
            val reconciled = fake.restLog.toList().drop(from).count { it.startsWith("RECONCILE ") }
            if (reconciled == 0) {
                println("R102-SCROLL-WINDOW what=$what run=$run reconcile_reads=0 contaminated_before=$contaminated result=$result")
                return result
            }
            contaminated++
            println("R102-SCROLL-WINDOW what=$what run=$run reconcile_reads=$reconciled set_apart=true result=$result")
        }
        throw R92Setup("every run of $what overlapped a background reconcile ($contaminated set apart)")
    }

    @Test fun H01_visibleChangesOverRowsAlreadyReadDoNotReviseTheConversationList() {
        val open = openReadConversation()
        val run = clean("the visible-row changes") {
            val revision = app.finalRecovery.revision.value
            val saved = app.localStore.getString(ReceivedConversations.KEY)
            noOpVisibleChanges(open)
            listOf(revision, saved, app.finalRecovery.revision.value, app.localStore.getString(ReceivedConversations.KEY))
        }
        assertEquals("nothing new was read, so nothing is written", run[1], run[3])
        assertFalse(app.received.unread(open.id))
        assertEquals("a display that reads nothing new does not revise (and so re-decorate and re-sort) the conversation list",
            run[0], run[2])
    }

    @Test fun H02_visibleChangesOverRowsAlreadyReadCheckTheSignInAtMostOncePerChangeOnTheMainThread() {
        val open = openReadConversation()
        val main = clean("the visible-row changes") {
            val before = mainReads.get()
            noOpVisibleChanges(open)
            mainReads.get() - before
        }
        assertFalse(app.received.unread(open.id))
        assertTrue("main-thread synchronized token reads for $visibleChanges visible-row changes that read nothing new: $main " +
            "(at most one exact sign-in check per change)", main <= visibleChanges)
    }

    @Test fun H03_visibleChangesOverRowsAlreadyReadDoNotRepeatTheReceiveTransaction() {
        val open = openReadConversation()
        val all = clean("the visible-row changes") {
            val before = allReads.get()
            noOpVisibleChanges(open)
            allReads.get() - before
        }
        assertFalse(app.received.unread(open.id))
        assertTrue("synchronized token reads on every thread for $visibleChanges visible-row changes that read nothing new: $all " +
            "(at most the main-thread check, its IO fence and one more per change)", all <= 3 * visibleChanges)
    }

    @Test fun H04_oneListRevisionReadsTheReceiveRecordOnceForTheWholeList() {
        val open = openReadConversation()
        val listed = open.model.state.value.conversations.size
        if (listed < others + 1) throw R92Setup("only $listed conversations are listed")
        val main = clean("one list revision") {
            val before = mainReads.get()
            app.finalRecovery.revision.value = app.finalRecovery.revision.value + 1
            quiet("after one list revision")
            mainReads.get() - before
        }
        val decorated = open.model.state.value.conversations
        assertEquals("unread marks are the ledger's", decorated.map { app.received.unread(it.stored.id) }, decorated.map { it.unread })
        assertEquals("arrival times are the ledger's", decorated.map { app.received.receivedAt(it.stored.id) }, decorated.map { it.receivedAt })
        assertTrue("main-thread synchronized token reads to decorate $listed conversations once: $main (at most two, not two per conversation)",
            main <= 2)
    }

    @Test fun H05_aRealScrollOverRowsAlreadyReadNeitherRevisesTheListNorReadsAPage() {
        val open = openReadConversation()
        val run = clean("the scroll gestures") {
            val revision = app.finalRecovery.revision.value
            val requests = messageRequests(open.id).size
            val seen = mutableListOf(composedRows())
            repeat(3) {
                scrollUp()
                pump()
                seen += composedRows()
            }
            repeat(3) {
                rule.onNodeWithTag("chat_list").performTouchInput { swipeUp(durationMillis = 250) }
                pump()
                seen += composedRows()
            }
            quiet("after scrolling")
            if (seen.distinct().size < 2) throw R92Setup("the gestures did not change the rows on screen")
            listOf(revision, requests.toLong(), app.finalRecovery.revision.value, messageRequests(open.id).size.toLong())
        }
        assertEquals("the whole transcript is one page, so scrolling reads no page", run[1], run[3])
        assertFalse(app.received.unread(open.id))
        assertEquals("rows that come into view already read do not revise the conversation list", run[0], run[2])
    }

    @Test fun H06_aNewAnswerShownOnScreenIsReadSavedAndRevisesTheList() {
        val open = openReadConversation()
        val revision = app.finalRecovery.revision.value
        val saved = app.localStore.getString(ReceivedConversations.KEY)
        fake.injectFinalRow(open.id, "a new synthetic answer", 1_700_000_500.0, "r92-new")
        open.model.openOrResume(app.wiring().core.sessions.activeConversation(open.id) ?: throw R92Setup("the conversation is not owned"))
        waitFor("the new answer is shown") { open.model.state.value.history.any { it.messageUid == "r92-new" } }
        waitFor("the new answer is recorded") { ledger(open.id, open.ns).any { it.optString("uid") == "r92-new" } }
        val row = open.model.state.value.history.first { it.messageUid == "r92-new" }
        open.model.contentDisplayed(open.id, listOf(row), open.ns)
        waitFor("the new answer is read") { ledger(open.id, open.ns).any { it.optString("uid") == "r92-new" && it.optBoolean("read") } }
        quiet("after reading the new answer")
        assertFalse(app.received.unread(open.id))
        assertTrue("the read is saved", saved != app.localStore.getString(ReceivedConversations.KEY))
        assertTrue("an actual read revises the list", app.finalRecovery.revision.value > revision)
    }

    @Test fun H07_anAnswerArrivingAfterTheUserLeftStaysUnreadUntilTheConversationIsShownAgain() {
        val open = openReadConversation()
        systemBack()
        waitFor("the conversation is no longer on screen") { !app.presence.isVisible(open.id) }
        fake.injectFinalRow(open.id, "an answer after leaving", 1_700_000_600.0, "r92-later")
        val page = runBlocking { app.wiring().core.sessions.history(open.id).also { app.finalRecovery.observedNewest(it, app.bodyScope()) } }
        val later = page.messages.firstOrNull { it.messageUid == "r92-later" } ?: throw R92Setup("the later answer is not in the page")
        waitFor("the later answer is unread") { app.received.unread(open.id) }
        app.finalRecovery.displayed(open.id, listOf(later))
        quiet("after a display callback that came after leaving")
        assertTrue("a display for a conversation no longer on screen reads nothing", app.received.unread(open.id))
        assertFalse(ledger(open.id, open.ns).first { it.optString("uid") == "r92-later" }.optBoolean("read"))
        openSettled(open.model, open.id)
        waitFor("shown again, the later answer is read") { !app.received.unread(open.id) }
    }

    @Test fun H08_afterSignOutADisplayOfTheEndedSignInRecordsAndRevisesNothing() {
        val open = openReadConversation()
        fake.injectFinalRow(open.id, "an answer before sign-out", 1_700_000_700.0, "r92-signout")
        val page = runBlocking { app.wiring().core.sessions.history(open.id).also { app.finalRecovery.observedNewest(it, open.ns) } }
        val row = page.messages.firstOrNull { it.messageUid == "r92-signout" } ?: throw R92Setup("the answer is not in the page")
        waitFor("the answer is recorded") { ledger(open.id, open.ns).any { it.optString("uid") == "r92-signout" } }
        if (ledger(open.id, open.ns).any { it.optString("uid") == "r92-signout" && it.optBoolean("read") }) {
            throw R92Setup("the answer was read before sign-out")
        }
        app.tokens.clear()
        quiet("after sign-out")
        if (app.bodyScope() != null) throw R92Setup("still signed in")
        val revision = app.finalRecovery.revision.value
        val saved = app.localStore.getString(ReceivedConversations.KEY)
        open.model.contentDisplayed(open.id, open.model.state.value.history + row, open.ns)
        app.finalRecovery.displayed(open.id, listOf(row))
        quiet("after displays carrying the ended sign-in")
        assertEquals("nothing is written for an ended sign-in", saved, app.localStore.getString(ReceivedConversations.KEY))
        assertEquals("nothing is revised", revision, app.finalRecovery.revision.value)
        assertTrue(ledger(open.id, open.ns).none { it.optString("uid") == "r92-signout" && it.optBoolean("read") })
    }

    @Test fun H09_warmScopeAndBothTokenLoadPathsStillCountWithoutKeyFetches() {
        // The same app store that H02-H04 measure is warm. Redundant scope/read calls
        // must be visible even when each one hits the exact-blob cache.
        if (app.bodyScope() == null) throw R92Setup("not signed in")
        val beforeReads = mainReads.get()
        val beforeAll = allReads.get()
        val beforeKeys = FakeAndroidKeyStore.keyReadsOnThisThread()
        repeat(3) {
            assertTrue(app.bodyScope() != null)
            assertTrue(app.tokens.load() != null)
            assertTrue(app.tokens.loadReadOnly() != null)
        }
        assertEquals(9, mainReads.get() - beforeReads)
        assertTrue(allReads.get() - beforeAll >= 9)
        assertEquals(beforeKeys, FakeAndroidKeyStore.keyReadsOnThisThread())
    }
}
