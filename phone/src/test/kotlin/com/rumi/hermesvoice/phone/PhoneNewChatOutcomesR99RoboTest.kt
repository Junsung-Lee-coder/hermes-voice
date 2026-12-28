package com.rumi.hermesvoice.phone

import android.Manifest
import android.content.Context
import android.content.ContextWrapper
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextInput
import androidx.lifecycle.ViewModelProvider
import com.rumi.hermesvoice.core.FakeHermesDashboard
import com.rumi.hermesvoice.core.sessions.AppSources
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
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
import org.robolectric.annotation.GraphicsMode
import org.robolectric.annotation.LooperMode
import org.robolectric.util.ReflectionHelpers

/**
 * R99 (R89-L01/I01/I02, R83-I05, Owner94): New chat outcomes that arrive after the user left are all said, with the screen or without it;
 * unsent requests and unsaid outcomes outlive the app process and nothing is ever sent or created again for them; a ninth kept request is
 * not dropped and the overflow is said; an unsent reason uses fixed words, never the server's message; and the line says the request waits
 * for the next New chat. The real MainActivity, PhoneViewModel, NewChatSends and PhoneApp against the dashboard contract double; the routing
 * agent is a synthetic stand-in that decides by the request's own words. No device, provider or real network.
 */
@RunWith(RobolectricTestRunner::class)
@LooperMode(LooperMode.Mode.PAUSED)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], qualifiers = "w411dp-h1280dp")
class PhoneNewChatOutcomesR99RoboTest : PhoneNavRoboBase() {
    class R99Setup(message: String) : IllegalStateException(message)

    private val latches = CopyOnWriteArrayList<CountDownLatch>()
    private val colds = ArrayList<PhoneApp>()

    private fun refOf(prompt: String) = Regex("\"ref\":\"([^\"]+)\"").find(prompt)?.groupValues?.get(1).orEmpty()
    private fun isRouter(stored: String) = fake.rows[stored]?.source == AppSources.ROUTER
    private fun routerPrompts() = fake.rawPrompts.toList().filter { isRouter(it.first) }.map { it.second }
    private fun conversationCreates() = fake.rpcLog.toList().count {
        it.optString("method") == "session.create" && !it.getJSONObject("params").getBoolean("hidden")
    }

    @Before fun routerStandIn() {
        shadowOf(app).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
        // Decides by the request's own words: "ask r99" is asked back, anything else has no work.
        fake.sourceScripts[AppSources.ROUTER] = { prompt ->
            val ref = refOf(prompt)
            val decision = if (prompt.contains("ask r99")) JSONObject().put("ref", ref).put("action", "clarify").put("question", "Which garden do you mean r99?")
                else JSONObject().put("ref", ref).put("action", "no_work")
            listOf(FakeHermesDashboard.complete(decision.toString()))
        }
    }

    @After fun r99Close() {
        latches.forEach { it.countDown() }
        colds.forEach { cold ->
            runCatching { cold.onTerminate() }
            runCatching { cold.appScope.coroutineContext[kotlinx.coroutines.Job]?.cancel() }
            runCatching { cold.mainScope.coroutineContext[kotlinx.coroutines.Job]?.cancel() }
        }
    }

    private fun until(what: String, timeoutMs: Long = 30_000, done: () -> Boolean) {
        if (!await(timeoutMs, done)) throw R99Setup("not reached: $what")
    }

    /** R102 fixture repair: a fresh application object over this app's files that is its own application context (R29's construction),
     *  so everything made from it ([PhoneApp.from]) uses only it and what it reads from disk, never the first object's memory. */
    private fun coldApp(): PhoneApp {
        val fresh = PhoneApp()
        val context = object : ContextWrapper(app.baseContext) { override fun getApplicationContext(): Context = fresh }
        ReflectionHelpers.callInstanceMethod<Void>(fresh, "attach", ReflectionHelpers.ClassParameter.from(Context::class.java, context))
        if (PhoneApp.from(fresh) !== fresh) throw R99Setup("the cold application is not its own application context")
        fresh.onCreate()
        colds += fresh
        return fresh
    }

    private fun tagged(prefix: String) = rule.onAllNodes(SemanticsMatcher("tag starts with $prefix") { node ->
        node.config.getOrNull(SemanticsProperties.TestTag)?.startsWith(prefix) == true
    }).fetchSemanticsNodes().size

    private fun textShown(part: String) = rule.onAllNodes(SemanticsMatcher("text contains $part") { node ->
        node.config.getOrNull(SemanticsProperties.Text)?.any { it.text.contains(part) } == true
    }, useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty()

    private fun openNew(model: PhoneViewModel) {
        rule.onNodeWithTag("new_conversation_button").performClick()
        settle()
        until("New shows the existing chat surface with its composer") { exists("chat_list") && exists("composer") && exists("send") && model.state.value.newChat != null }
    }

    private fun sendTyped(text: String) {
        rule.onNodeWithTag("composer").performTextInput(text)
        rule.onNodeWithTag("send").performClick()
        settle()
    }

    private fun leave() {
        rule.onNodeWithTag("back_button").performClick()
        until("the list is shown") { exists("new_conversation_button") && !exists("chat_list") }
    }

    /** The routing session's own create waits: requests typed now stay before their acceptance boundary until released. */
    private fun holdRouterCreation(): Pair<CountDownLatch, CountDownLatch> {
        val arrived = CountDownLatch(1); val release = CountDownLatch(1); latches += release
        fake.createBehavior = { params ->
            if (params.getBoolean("hidden")) { arrived.countDown(); release.await(30, TimeUnit.SECONDS) }
            "ok"
        }
        return arrived to release
    }

    /** Two requests typed into one New chat that both end after the user left: one asked back, one with no work. */
    private fun twoOutcomesAfterLeaving(model: PhoneViewModel, beforeRelease: () -> Unit) {
        val (arrived, release) = holdRouterCreation()
        openNew(model)
        sendTyped("ask r99 about my garden")
        until("the routing session is being prepared") { arrived.count == 0L }
        sendTyped("nothing to do r99")
        until("both requests are on screen") { model.state.value.newChat?.turns?.size == 2 }
        leave()
        beforeRelease()
        release.countDown()
        until("both requests reached the router") { routerPrompts().size == 2 }
        idle(1_000); settle()
    }

    private val asked = "Which garden do you mean r99?"
    private val nothing = "found nothing in this message"

    @Test fun O01_twoOutcomesArrivingAfterTheUserLeftAreBothSaidWhileTheScreenExists() {
        val alpha = titled("Synthetic alpha", "alpha")
        val model = showWith(alpha)
        val creates = conversationCreates()
        twoOutcomesAfterLeaving(model) {}
        until("an outcome is said beside Talk") { model.state.value.failure.orEmpty().let { it.contains(asked) || it.contains(nothing) } }
        await(10_000) { model.state.value.failure.orEmpty().let { it.contains(asked) && it.contains(nothing) } }
        val line = model.state.value.failure.orEmpty()
        assertTrue("the earlier outcome is not hidden by the later one: $line", line.contains(asked) && line.contains(nothing))
        assertEquals("nothing was created", creates, conversationCreates())
        assertEquals("nothing was asked again", 2, routerPrompts().size)
    }

    @Test fun O02_twoOutcomesArrivingWithNoScreenAreBothSaidByTheNextScreen() {
        val alpha = titled("Synthetic alpha", "alpha")
        val model = showWith(alpha)
        twoOutcomesAfterLeaving(model) { controller!!.get().viewModelStore.clear() }
        val next = ViewModelProvider(controller!!.get())[PhoneViewModel::class.java]
        settle()
        val line = next.state.value.failure.orEmpty()
        assertTrue("both outcomes that reached no screen are said by the next one: $line", line.contains(asked) && line.contains(nothing))
        assertEquals("nothing was asked again", 2, routerPrompts().size)
    }

    @Test fun O03_anUnsentRequestAndItsUnsaidOutcomeOutliveTheAppProcessAndNothingIsSentAgain() {
        val alpha = titled("Synthetic alpha", "alpha")
        val model = showWith(alpha)
        val creates = conversationCreates()
        val (arrived, release) = holdRouterCreation()
        openNew(model)
        sendTyped("r99 keep my unsent words")
        until("the routing session is being prepared") { arrived.count == 0L }
        leave()
        controller!!.get().viewModelStore.clear()
        fake.turnBehavior = { stored -> if (isRouter(stored)) "not_owned" else "start_first" }
        release.countDown()
        until("the router refused it before acceptance") { fake.notOwnedRefusals.isNotEmpty() }
        until("its outcome is kept, as no screen said it") { app.messageArchive.unsaidLines().isNotEmpty() }
        fake.turnBehavior = { "start_first" }
        val next = coldApp()
        val kept = next.newChatSends.takeRetained { next.asyncActionCurrent(it) }
        assertTrue("the unsent request and its words are still on this phone after the process: $kept", kept.any { it.text == "r99 keep my unsent words" })
        val said = next.newChatSends.takeUnsaid { next.asyncActionCurrent(it) }.orEmpty()
        assertTrue("its outcome is still owed to the user: $said", said.contains("wasn't sent"))
        idle(1_000); settle()
        assertEquals("nothing is sent again on its own", 0, routerPrompts().size)
        assertEquals("nothing is created", creates, conversationCreates())
    }

    @Test fun O04_aNinthKeptUnsentRequestIsNotDroppedAndTheOverflowIsSaid() {
        val alpha = titled("Synthetic alpha", "alpha")
        val model = showWith(alpha)
        val origin = app.asyncActionOrigin(app.wiring())
        app.newChatSends.retain((1..9).map { NewChatTurn(9_000L + it, "r99 kept $it", NewChatPhase.NOT_SENT, "synthetic reason") }, origin)
        openNew(model)
        val first = model.state.value.newChat?.turns.orEmpty()
        assertEquals("the oldest eight are offered first, none dropped", (1..8).map { "r99 kept $it" }, first.map { it.text })
        assertTrue("the ninth is said to be kept: ${model.state.value.failure}", model.state.value.failure.orEmpty().contains("1 more unsent request"))
        rule.onNodeWithTag("dismiss_${first.first().id}").performClick()
        settle()
        leave()
        openNew(model)
        val second = model.state.value.newChat?.turns.orEmpty().map { it.text }
        assertTrue("the ninth is offered once there is room: $second", "r99 kept 9" in second)
        assertFalse("the dismissed one is gone", "r99 kept 1" in second)
        assertEquals("nothing is sent on its own", 0, routerPrompts().size)
    }

    @Test fun O05_anUnsentLineUsesFixedWordsNotTheServersMessageAndSaysItWaitsForTheNextNewChat() {
        val alpha = titled("Synthetic alpha", "alpha")
        val model = showWith(alpha)
        val (arrived, release) = holdRouterCreation()
        openNew(model)
        sendTyped("r99 my words stay mine")
        until("the routing session is being prepared") { arrived.count == 0L }
        leave()
        fake.turnBehavior = { stored -> if (isRouter(stored)) "not_owned" else "start_first" }
        release.countDown()
        until("the unsent outcome is said beside Talk") { model.state.value.failure.orEmpty().contains("wasn't sent") }
        val line = model.state.value.failure.orEmpty()
        assertFalse("the server's own message is not shown: $line", line.contains("another Hermes window"))
        assertTrue("it says the request waits for the next New chat: $line", line.contains("next New chat"))
        fake.turnBehavior = { "start_first" }
        openNew(model)
        until("the kept request is offered") { tagged("failed_send_") == 1 && textShown("r99 my words stay mine") }
        assertFalse("the offered row shows no server message either", textShown("another Hermes window"))
    }
}
