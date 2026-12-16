package com.rumi.hermesvoice.phone

import android.content.Context
import android.content.ContextWrapper
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelStore
import com.rumi.hermesvoice.core.auth.HermesBearerSession
import com.rumi.hermesvoice.core.sessions.OwnedSession
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.annotation.LooperMode
import org.robolectric.util.ReflectionHelpers

/**
 * R99 (Owner94): every ordinary message this Phone showed is kept on its private disk with no count, size or age eviction, and comes back
 * after the store is closed: a cold [PhoneApp] (a fresh application object over the same files, as [DurableBodiesR10RoboTest.B07] uses)
 * shows it before the server answers. Older pages shown once are read again from disk; the same account signed in again sees them,
 * another account never does; a row the server later names internal never comes back; a legacy recent page is migrated.
 * The real PhoneViewModel open/loadOlder/signOut and PhoneApp wiring against the dashboard contract double; synthetic rows only.
 */
@RunWith(RobolectricTestRunner::class)
@LooperMode(LooperMode.Mode.PAUSED)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], qualifiers = "w411dp-h1280dp")
class PhoneDurableMessagesR99RoboTest : PhoneNavRoboBase() {
    /** A scenario precondition that did not hold: a setup failure, never a behavioural result. */
    class R99Setup(message: String) : IllegalStateException(message)

    private val stores = ArrayList<ViewModelStore>()
    private val colds = ArrayList<PhoneApp>()
    private val latches = ArrayList<CountDownLatch>()

    @After fun r99Close() {
        latches.forEach { it.countDown() }
        fake.messagesHook = null
        stores.forEach { it.clear() }
        colds.forEach { cold ->
            runCatching { cold.onTerminate() }
            runCatching { cold.appScope.coroutineContext[kotlinx.coroutines.Job]?.cancel() }
            runCatching { cold.mainScope.coroutineContext[kotlinx.coroutines.Job]?.cancel() }
        }
    }

    private fun until(what: String, timeoutMs: Long = 30_000, done: () -> Boolean) {
        if (!await(timeoutMs, done)) throw R99Setup("not reached: $what")
    }

    private fun model(owner: PhoneApp = app): PhoneViewModel {
        val store = ViewModelStore(); stores += store
        return ViewModelProvider(store, ViewModelProvider.AndroidViewModelFactory(owner))[PhoneViewModel::class.java]
    }

    /** A fresh application object over this app's files: what a new process would build. R102 fixture repair: it is its own application
     *  context (R29's construction), so a screen model made from it ([PhoneApp.from]) uses only it and what it reads from disk, never the
     *  first application object's memory. */
    private fun coldApp(): PhoneApp {
        val fresh = PhoneApp()
        val context = object : ContextWrapper(app.baseContext) { override fun getApplicationContext(): Context = fresh }
        ReflectionHelpers.callInstanceMethod<Void>(fresh, "attach", ReflectionHelpers.ClassParameter.from(Context::class.java, context))
        if (PhoneApp.from(fresh) !== fresh) throw R99Setup("the cold application is not its own application context")
        fresh.onCreate()
        colds += fresh
        return fresh
    }

    private fun owned(id: String): OwnedSession = app.wiring().core.sessions.registry.find(id) ?: throw R99Setup("$id is not owned")

    private fun clearSeed(id: String) {
        val rows = fake.rows.getValue(id).messages
        synchronized(rows) { rows.clear() }
    }

    private fun marker(n: Int, i: Int) = "r99m-$n-$i;"

    /** [count] rows, alternating user and assistant, each "marker padding". */
    private fun serve(n: Int, id: String, count: Int, pad: Int) {
        clearSeed(id)
        for (i in 0 until count) fake.injectRow(id, if (i % 2 == 0) "user" else "assistant", marker(n, i) + " " + "x".repeat(pad))
    }

    private fun markers(vm: PhoneViewModel) = vm.state.value.history.map { it.text.substringBefore(' ') }

    /** Opens [id] and loads older pages until all [count] rows are shown once. */
    private fun showAll(vm: PhoneViewModel, n: Int, id: String, count: Int) {
        fun shown() = vm.state.value.history.count { it.text.startsWith("r99m-$n-") }
        vm.open(owned(id))
        until("the newest page of conversation $n is shown") {
            vm.state.value.selected?.storedSessionId == id && !vm.state.value.opening && shown() == minOf(count, 50)
        }
        var calls = 0
        while (shown() < count) {
            if (++calls > count / 50 + 3) throw R99Setup("older pages of conversation $n did not load")
            val before = shown()
            vm.loadOlder()
            until("an older page of conversation $n is shown") { shown() > before && !vm.state.value.olderLoading }
        }
    }

    /** Every later UI history read waits for the returned latch (those [offsets] refuses fail with 503 instead). */
    private fun held(entered: AtomicInteger, offsets: (Int) -> Boolean = { true }): CountDownLatch {
        val release = CountDownLatch(1); latches += release
        fake.messagesHook = { _, offset, _ ->
            if (offsets(offset)) { entered.incrementAndGet(); check(release.await(30, TimeUnit.SECONDS)); 0 } else 503
        }
        return release
    }

    private fun recentPageHolds(text: String) = app.localStore.getString("conversation_bodies_v1")?.contains(text) == true

    @Test fun D01_messagesShownFromMoreThanFourLongConversationsOverOneMebibyteComeBackFromDiskInAColdApp() {
        val ids = (0 until 6).map { n -> titled("Kept $n", "kept-r99-$n") }
        ids.forEachIndexed { n, id -> serve(n, id, 60, 3_000) }
        val vm = model()
        ids.forEachIndexed { n, id -> showAll(vm, n, id, 60) }
        // Reopened last, its newest page is the latest write: once it is saved, every earlier write was made before it.
        vm.open(owned(ids[0]))
        until("the reopened first conversation's newest page is saved") { recentPageHolds(marker(0, 59)) }
        settle()
        val entered = AtomicInteger(); held(entered)
        val next = coldApp()
        ids.forEachIndexed { n, id ->
            val restored = model(next)
            val before = entered.get()
            restored.open(owned(id))
            until("the cold app's own read of conversation $n waits for the server") { entered.get() > before }
            assertEquals("every message of conversation $n shown once is back from disk before any server answer",
                (0 until 60).map { marker(n, it) }, markers(restored))
        }
        assertTrue("restoring never submits anything", fake.prompts.isEmpty())
    }

    @Test fun D02_olderPagesShownOnceAreReadFromDiskWhenTheServerCannotAnswer() {
        val id = titled("Long", "long-r99")
        serve(0, id, 250, 40)
        val vm = model()
        showAll(vm, 0, id, 250)
        val other = titled("Other", "other-r99")
        serve(1, other, 4, 10)
        showAll(vm, 1, other, 4)
        until("the last opened conversation's page is saved") { recentPageHolds(marker(1, 3)) }
        settle()
        val entered = AtomicInteger(); held(entered) { offset -> offset == 0 }
        val next = coldApp()
        val restored = model(next)
        restored.open(owned(id))
        until("the cold app's newest read waits for the server") { entered.get() > 0 }
        var calls = 0
        while (restored.state.value.history.size < 250 && calls < 12) {
            calls++
            restored.loadOlder()
            await(5_000) { !restored.state.value.olderLoading }
        }
        assertEquals("every message shown once, older pages included, is readable again from this phone while the server cannot answer",
            (0 until 250).map { marker(0, it) }, markers(restored))
        assertTrue(fake.prompts.isEmpty())
    }

    @Test fun D03_signingInAgainAsTheSameAccountRestoresStoredMessagesThatAnotherAccountNeverSees() {
        val id = titled("Mine", "mine-r99")
        serve(0, id, 6, 20)
        val session = owned(id)
        val vm = model()
        showAll(vm, 0, id, 6)
        until("the page is saved") { recentPageHolds(marker(0, 5)) }
        settle()
        vm.signOut()
        settle()
        app.tokens.save(HermesBearerSession(fake.accessToken, fake.refreshToken, null, "basic", "r99-other-account"))
        val entered = AtomicInteger(); held(entered)
        val other = model()
        val first = entered.get()
        other.open(session)
        until("the other account's read waits for the server") { entered.get() > first }
        assertTrue("another account is never shown this account's stored messages", other.state.value.history.isEmpty())
        app.tokens.clear()
        app.tokens.save(HermesBearerSession(fake.accessToken, fake.refreshToken, null, "basic", "jun"))
        val again = model()
        val second = entered.get()
        again.open(session)
        until("the same account's read waits for the server") { entered.get() > second }
        assertEquals("the same account signed in again sees its stored messages from disk", (0 until 6).map { marker(0, it) }, markers(again))
        assertTrue(fake.prompts.isEmpty())
    }

    @Test fun D04_aRowTheServerLaterNamesInternalNeverComesBackFromDiskWhileAQuoteOfItStays() {
        val id = titled("Typed later", "typed-r99")
        clearSeed(id)
        val notice = "[ASYNC DELEGATION BATCH COMPLETE — deleg_r99synthetic] r99-notice"
        val quote = "quoting it: $notice"
        fake.injectRow(id, "user", "r99-question")
        fake.injectRow(id, "user", notice)
        fake.injectRow(id, "user", quote)
        fake.injectRow(id, "assistant", "r99-answer")
        val session = owned(id)
        val vm = model()
        vm.open(session)
        until("all four rows are shown") { vm.state.value.history.size == 4 && !vm.state.value.opening }
        val rows = fake.rows.getValue(id).messages
        synchronized(rows) { rows.first { it.getLong("id") == 2L }.put("display_kind", "internal_notification") }
        vm.openOrResume(session)
        until("the server's newest page names it internal") { vm.state.value.history.size == 3 }
        until("the newest page without it is saved") {
            app.localStore.getString("conversation_bodies_v1")?.let { it.contains("r99-answer") && !it.contains("\"text\":\"[ASYNC DELEGATION") } == true
        }
        settle()
        val entered = AtomicInteger(); held(entered)
        val next = coldApp()
        val restored = model(next)
        restored.open(session)
        until("the cold app's read waits for the server") { entered.get() > 0 }
        val texts = restored.state.value.history.map { it.text }
        assertFalse("a row the server named internal is not shown again from disk", texts.contains(notice))
        assertEquals("the person's quote and the other rows stay, in order", listOf("r99-question", quote, "r99-answer"), texts)
    }

    @Test fun D05_aLegacyRecentPageIsMigratedSoItOutlivesSignOutOfTheSameAccount() {
        val id = titled("Legacy", "legacy-r99")
        clearSeed(id)
        val session = owned(id)
        val ns = app.bodyScope() ?: throw R99Setup("not signed in")
        val texts = (1..3).map { "r99-legacy-$it" }
        val messages = JSONArray()
        texts.forEachIndexed { i, text ->
            messages.put(JSONObject().put("id", i + 1).put("role", if (i % 2 == 0) "user" else "assistant").put("text", text)
                .put("truncated", false).put("timestamp", 1_700_000_000.0 + i).put("uid", "").put("finish", "").put("tools", false))
        }
        val page = JSONObject().put("id", id).put("returned", 3).put("raw_ids", JSONArray().put(1).put(2).put(3))
            .put("has_older", false).put("messages", messages)
        if (!app.localStore.commitString("conversation_bodies_v1", JSONObject().put("v", 1).put("scope", ns).put("pages", JSONArray().put(page)).toString())) {
            throw R99Setup("legacy page not written")
        }
        val entered = AtomicInteger(); held(entered)
        val first = coldApp()
        val shown = model(first)
        shown.open(session)
        until("the first cold app's read waits for the server") { entered.get() > 0 }
        if (markers(shown) != texts) throw R99Setup("the legacy page was not shown: ${markers(shown)}")
        settle()
        shown.signOut()
        settle()
        first.tokens.save(HermesBearerSession(fake.accessToken, fake.refreshToken, null, "basic", "jun"))
        val second = coldApp()
        val again = model(second)
        val before = entered.get()
        again.open(session)
        until("the second cold app's read waits for the server") { entered.get() > before }
        assertEquals("the legacy page now lives in the durable store and outlives a sign-out of the same account", texts, markers(again))
    }
}
