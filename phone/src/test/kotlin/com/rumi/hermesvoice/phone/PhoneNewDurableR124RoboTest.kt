package com.rumi.hermesvoice.phone

import android.Manifest
import android.content.Context
import android.content.ContextWrapper
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextInput
import com.rumi.hermesvoice.core.FakeHermesDashboard
import com.rumi.hermesvoice.core.auth.HermesBearerSession
import com.rumi.hermesvoice.core.sessions.AppSources
import java.io.File
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import org.json.JSONObject
import kotlinx.coroutines.runBlocking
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
 * R124 (R121 F01/F06, Owner94): every New chat request and outcome this phone showed or owes the user stays on its private disk until the
 * user's own "Delete chat messages": one the New chat showed on screen (a router's question) is kept with its request; an unsent request
 * comes back to the same account after it signs in again (another account never gets it); more outcomes than one line shows are all said
 * in turn, none lost behind the newest; and a request typed before a delete does not store its words after it. Nothing is routed, created
 * or sent again on its own. The real MainActivity, PhoneViewModel, NewChatSends and PhoneApp against the dashboard contract double; the
 * routing agent is a synthetic stand-in that decides by the request's own words. Synthetic data only.
 */
@RunWith(RobolectricTestRunner::class)
@LooperMode(LooperMode.Mode.PAUSED)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], qualifiers = "w411dp-h1280dp")
class PhoneNewDurableR124RoboTest : PhoneNavRoboBase() {
    /** A precondition of the scenario that did not hold: a setup failure, never a behavioural result. */
    class R124Setup(message: String) : IllegalStateException(message)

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
        // Decides by the request's own words: "ask r124 n=K" and "ask r124 garden" are asked back, anything else has no work.
        fake.sourceScripts[AppSources.ROUTER] = { prompt ->
            val ref = refOf(prompt)
            val n = Regex("ask r124 n=(\\d+)").find(prompt)?.groupValues?.get(1)
            val decision = when {
                n != null -> JSONObject().put("ref", ref).put("action", "clarify").put("question", "Which r124 item $n do you mean?")
                prompt.contains("ask r124 garden") -> JSONObject().put("ref", ref).put("action", "clarify").put("question", "Which r124 garden beds do you mean?")
                else -> JSONObject().put("ref", ref).put("action", "no_work")
            }
            listOf(FakeHermesDashboard.complete(decision.toString()))
        }
    }

    @After fun r124Close() {
        latches.forEach { it.countDown() }
        colds.forEach { cold ->
            runCatching { cold.onTerminate() }
            runCatching { cold.appScope.coroutineContext[kotlinx.coroutines.Job]?.cancel() }
            runCatching { cold.mainScope.coroutineContext[kotlinx.coroutines.Job]?.cancel() }
        }
    }

    private fun until(what: String, timeoutMs: Long = 30_000, done: () -> Boolean) {
        if (!await(timeoutMs, done)) throw R124Setup("not reached: $what")
    }

    /** A fresh application object over this app's files that is its own application context: what a new process builds. */
    private fun coldApp(): PhoneApp {
        storeWritten()
        val fresh = PhoneApp()
        val context = object : ContextWrapper(app.baseContext) { override fun getApplicationContext(): Context = fresh }
        ReflectionHelpers.callInstanceMethod<Void>(fresh, "attach", ReflectionHelpers.ClassParameter.from(Context::class.java, context))
        if (PhoneApp.from(fresh) !== fresh) throw R124Setup("the cold application is not its own application context")
        fresh.onCreate()
        colds += fresh
        return fresh
    }

    private fun textShown(part: String) = rule.onAllNodes(SemanticsMatcher("text contains $part") { node ->
        node.config.getOrNull(SemanticsProperties.Text)?.any { it.text.contains(part) } == true
    }, useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty()

    /** [text] is in this phone's ordinary message store (positive presence, polled: a file being replaced is read on the next poll). */
    private fun storeHolds(text: String): Boolean {
        val needle = String(text.toByteArray(Charsets.UTF_8), Charsets.ISO_8859_1)
        return File(app.noBackupFilesDir, "messages_v1").walkTopDown().filter { it.isFile }.any { f ->
            runCatching { String(f.readBytes(), Charsets.ISO_8859_1).contains(needle) }.getOrDefault(false)
        }
    }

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

    /** A New chat request that ends definitely unsent, left behind so the application keeps it for a later New chat. */
    private fun unsentAndLeft(model: PhoneViewModel, text: String) {
        fake.turnBehavior = { stored -> if (isRouter(stored)) "not_owned" else "start_first" }
        openNew(model)
        sendTyped(text)
        until("the request ended definitely unsent") { model.state.value.newChat?.turns?.any { it.text == text && it.phase == NewChatPhase.NOT_SENT } == true }
        leave()
        until("it is kept on this phone's disk") { storeHolds(text) }
        fake.turnBehavior = { "start_first" }
    }

    @Test fun N01_aRoutersQuestionShownOnTheNewChatIsKeptOnThisPhonesDiskWithItsRequest() {
        val alpha = titled("Synthetic alpha", "alpha")
        val model = showWith(alpha)
        val creates = conversationCreates()
        openNew(model)
        sendTyped("ask r124 garden beds please")
        until("the router's question is shown on the New chat") { model.state.value.newChat?.turns?.any { it.phase == NewChatPhase.CLARIFY } == true }
        settle()
        assertTrue("the shown request and the router's question are kept on this phone's disk",
            await(10_000) { storeHolds("ask r124 garden beds please") && storeHolds("Which r124 garden beds do you mean?") })
        assertEquals("nothing was created", creates, conversationCreates())
        assertEquals("asked once", 1, routerPrompts().size)
    }

    @Test fun N02_anUnsentRequestComesBackToTheSameAccountAfterItSignsInAgain() {
        val alpha = titled("Synthetic alpha", "alpha")
        val model = showWith(alpha)
        unsentAndLeft(model, "r124 my unsent words for later")
        val asked = routerPrompts().size
        model.signOut(); settle()
        app.tokens.save(HermesBearerSession(fake.accessToken, fake.refreshToken, null, "basic", "jun")); settle()
        val next = coldApp()
        val kept = next.newChatSends.takeRetained { next.asyncActionCurrent(it) }
        assertTrue("the same account signed in again gets its unsent request back: $kept", kept.any { it.text == "r124 my unsent words for later" })
        assertTrue("and it is still on this phone's disk", storeHolds("r124 my unsent words for later"))
        idle(1_000); settle()
        assertEquals("nothing is routed again on its own", asked, routerPrompts().size)
    }

    @Test fun N03_moreOutcomesThanOneLineShowsAreAllSaidInTurnAndNoneIsLostBehindTheNewest() {
        val alpha = titled("Synthetic alpha", "alpha")
        val model = showWith(alpha)
        val (arrived, release) = holdRouterCreation()
        openNew(model)
        sendTyped("ask r124 n=1 first")
        until("the routing session is being prepared") { arrived.count == 0L }
        for (n in 2..6) sendTyped("ask r124 n=$n next")
        until("six requests are on screen") { model.state.value.newChat?.turns?.size == 6 }
        leave()
        controller!!.get().viewModelStore.clear()
        release.countDown()
        until("all six reached the router") { routerPrompts().size == 6 }
        until("all six outcomes are kept, as no screen said them") { app.messageArchive.unsaidLines().size == 6 }
        val next = coldApp()
        val said = listOfNotNull(next.newChatSends.takeUnsaid { next.asyncActionCurrent(it) }, next.newChatSends.takeUnsaid { next.asyncActionCurrent(it) })
            .joinToString("\n")
        val missing = (1..6).filterNot { said.contains("Which r124 item $it do you mean?") }
        assertTrue("every outcome no screen said is still said, none lost behind the newest few: missing $missing in [$said]", missing.isEmpty())
        assertEquals("nothing was asked again", 6, routerPrompts().size)
    }

    @Test fun N04_anOutcomeOfARequestTypedBeforeADeleteDoesNotStoreItsWordsAfterIt() {
        val alpha = titled("Synthetic alpha", "alpha")
        val model = showWith(alpha)
        val (arrived, release) = holdRouterCreation()
        openNew(model)
        sendTyped("r124 typed before the delete")
        until("the routing session is being prepared") { arrived.count == 0L }
        leave()
        fake.turnBehavior = { stored -> if (isRouter(stored)) "not_owned" else "start_first" }
        rule.onNodeWithTag("settings_button").performClick(); settle()
        rule.onNodeWithTag("manage_saved_chats").performScrollTo().performClick(); settle()
        rule.onNodeWithTag("saved_chats_phone").performScrollTo().performClick(); settle()
        rule.onNodeWithTag("delete_chat_messages_confirm").performScrollTo().performClick(); settle()
        until("the delete is said") { textShown("Chat messages stored on this phone were deleted.") }
        release.countDown()
        until("the router refused it before acceptance") { fake.notOwnedRefusals.isNotEmpty() }
        idle(1_000); settle()
        assertFalse("the words typed before the delete are not stored after it", await(3_000) { storeHolds("r124 typed before the delete") })
        fake.turnBehavior = { "start_first" }
    }

    @Test fun N06_aRequestWhoseSignInExpiresBeforeItLeavesIsSaidAndComesBackToTheSameAccount() {
        val alpha = titled("Synthetic alpha", "alpha")
        val model = showWith(alpha)
        openNew(model)
        val words = "r124 typed as the sign-in expires"
        val wiring = app.wiring()
        // Its own input record waits for this monitor, so the login ends after the tap and before anything of it leaves.
        synchronized(app.replyInput) {
            sendTyped(words)
            fake.refreshAccepted = false; fake.rejectAccessTokens = setOf(fake.accessToken)
            Thread { runCatching { runBlocking { wiring.core.sessions.listConversations(false) } } }.apply { start(); join(20_000) }
            if (app.tokens.load() != null) throw R124Setup("the rejected refresh did not clear the login")
            if (app.wiring() === wiring) throw R124Setup("the signed-out state has no wiring of its own")
        }
        assertTrue("the New chat says the request was not sent and why",
            await(20_000) { model.state.value.newChat?.turns?.any { it.text == words && it.phase == NewChatPhase.NOT_SENT && it.reply == NewChatSends.SIGN_IN_AGAIN } == true })
        assertTrue("it is kept on this phone's disk as unsent", await(10_000) { app.messageArchive.pendingTurns().any { app.messageArchive.keptTurn(it.id)?.let { t -> t.text == words && t.phase == NewChatPhase.NOT_SENT.name } == true } })
        fake.rejectAccessTokens = emptySet(); fake.refreshAccepted = true
        app.tokens.save(HermesBearerSession(fake.accessToken, fake.refreshToken, null, "basic", "jun")); settle()
        val next = coldApp()
        val kept = next.newChatSends.takeRetained { next.asyncActionCurrent(it) }
        assertTrue("the same account signed in again gets it back: $kept", kept.any { it.text == words })
        assertTrue("nothing was routed", routerPrompts().isEmpty())
    }

    @Test fun N05_anotherAccountNeverGetsTheKeptRequests() {
        val alpha = titled("Synthetic alpha", "alpha")
        val model = showWith(alpha)
        unsentAndLeft(model, "r124 words of the first account")
        model.signOut(); settle()
        app.tokens.save(HermesBearerSession(fake.accessToken, fake.refreshToken, null, "basic", "r124-other-account")); settle()
        val other = coldApp()
        assertTrue("another account never gets them", other.newChatSends.takeRetained { other.asyncActionCurrent(it) }.none { it.text == "r124 words of the first account" })
        assertFalse("nor is it told of them", other.newChatSends.takeUnsaid { other.asyncActionCurrent(it) }.orEmpty().contains("r124 words of the first account"))
    }
}
