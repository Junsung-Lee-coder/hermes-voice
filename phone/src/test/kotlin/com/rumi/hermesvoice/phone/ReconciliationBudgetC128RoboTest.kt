package com.rumi.hermesvoice.phone

import android.Manifest
import com.rumi.hermesvoice.core.sessions.AppSources
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.RecordedRequest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.LooperMode



/** BASELINE_COMPILE_UNVERIFIED / NOT_EXECUTED.
 * Public reconciliation demand, not a real elapsed-time idle/metered/resident test.
 * Six immediately completed demands after warm-up may consume at most ONE warm
 * cohort's body bytes and 100 history routes (a proposed burst-regression budget).
 * The 10-minute scheduler/transport acceptance is deliberately separate prose.
 * The dispatcher delegates existing supported routes; it invents no server API.
 */
@RunWith(RobolectricTestRunner::class)
@LooperMode(LooperMode.Mode.PAUSED)
@Config(sdk = [34])
class ReconciliationBudgetC128RoboTest : PhoneRoboBase() {
    class C128Setup(message: String) : IllegalStateException(message)
    private data class Read(val route: String, val bytes: Long)
    private val reads = CopyOnWriteArrayList<Read>()
    private val metadata = ConcurrentHashMap<String, String>()
    private val providerCreates = AtomicInteger()
    private lateinit var original: Dispatcher
    @Volatile private var freezeMetadata = false

    @Before fun setUp() {
        baseSetUp()
        shadowOf(app).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
        original = fake.server.dispatcher
        fake.server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val response = original.dispatch(request)
                val url = request.requestUrl ?: return response
                val path = url.encodedPath
                if (path == "/api/audio/voice-live/session") providerCreates.incrementAndGet()
                val route = when {
                    path == "/api/sessions" -> "list"
                    path.startsWith("/api/sessions/") && path.endsWith("/messages") -> "history"
                    path.startsWith("/api/sessions/") -> "detail"
                    else -> return response
                }
                if (freezeMetadata && route != "history") {
                    val body = response.getBody()?.clone()?.readUtf8()
                    if (body != null) {
                        val first = metadata.putIfAbsent(request.path.orEmpty(), body)
                        if (first != null) response.setBody(first)
                    }
                }
                reads += Read(route, response.getBody()?.size ?: 0L)
                return response
            }
        }
    }

    @After fun tearDown() {
        try { closeFixture130(app) { pump() } } finally {
            fake.server.dispatcher = original
            baseTearDown()
        }
    }

    private fun reconcile() {
        // No timer sleeps. Completion is this real public suspend caller returning.
        runBlocking { withTimeout(30_000) { app.finalRecovery.reconcile() } }
    }

    private fun cohort(count: Int, rows: Int): List<String> = (0 until count).map { n ->
        val id = fake.addStoredSession(AppSources.CONVERSATION, "C128 cohort $n", false) { emptyList() }
        repeat(rows) { row -> fake.injectRow(id, "user", "c128-$n-$row;" + "x".repeat(128)) }
        id
    }

    private fun counts(items: List<Read>) = items.groupingBy { it.route }.eachCount()
    private fun fixtureBytes(items: List<Read>) = items.sumOf { it.bytes }

    @Test fun N01_unchangedLargeCohortDoesNotRepeatBulkBodiesForEveryCompletedDemand() {
        val ids = cohort(100, 50)
        runBlocking { withTimeout(30_000) { app.wiring().core.sessions.listConversations(false) } }
        reconcile()
        if (ids.any { app.received.cursor(it) == null }) throw C128Setup("warm cohort did not complete")
        val warm = reads.toList()
        if (warm.none { it.route == "history" && it.bytes > 0L }) throw C128Setup("no positive warm body measurement")
        reads.clear()
        repeat(6) { reconcile() }
        val steady = reads.toList()
        val history = steady.count { it.route == "history" }
        println("C128_FIXTURE warm_routes=${counts(warm)} warm_body_bytes=${fixtureBytes(warm)} steady_routes=${counts(steady)} steady_body_bytes=${fixtureBytes(steady)}")
        assertTrue("six unchanged demands allow at most one 100-session history sweep, actual=$history", history <= 100)
        assertTrue("steady body bytes are at most one warm pass, not six copies", fixtureBytes(steady) <= fixtureBytes(warm))
        assertTrue("all original cursors remain", ids.all { app.received.cursor(it) != null })
        assertTrue("reconciliation never submits work", fake.rawPrompts.isEmpty())
        assertEquals("read-only demand never starts provider media", 0, providerCreates.get())
    }

    @Test fun N02_newFinalWithFrozenListAndDetailMetadataStillReachesDurableBody() {
        freezeMetadata = true
        val target = cohort(1, 3).single()
        runBlocking { withTimeout(30_000) { app.wiring().core.sessions.listConversations(false) } }
        reconcile()
        val previous = app.received.cursor(target) ?: throw C128Setup("no original cursor")
        if (metadata.isEmpty()) throw C128Setup("no metadata snapshot was actually captured")
        val stable = app.sessionListScope() ?: throw C128Setup("no stable account")
        val uid = "c128-final-unchanged-metadata"
        val text = "c128 late final despite unchanged lastActive and messageCount"
        fake.injectFinalRow(target, text, 1_700_000_110.0, uid)
        reconcile()
        // This is an explicit read-demand preservation control, not a timed fallback guarantee.
        assertTrue("new raw cursor survives metadata-only suppression", (app.received.cursor(target) ?: -1L) > previous)
        assertTrue("alert ingress persists the exact late row UID and body", await(15_000) {
            app.messageArchive.window(stable, target, Long.MAX_VALUE, 50)?.messages?.any { it.messageUid == uid && it.text == text } == true
        })
        assertEquals("no prompt was sent to recover history", 0, fake.rawPrompts.size)
        println("C128_FIXTURE late_routes=${counts(reads.toList())} late_body_bytes=${fixtureBytes(reads.toList())}")
    }
}
