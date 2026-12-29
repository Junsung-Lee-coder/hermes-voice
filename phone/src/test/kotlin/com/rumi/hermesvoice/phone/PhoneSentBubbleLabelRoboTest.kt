package com.rumi.hermesvoice.phone

import android.content.Context
import android.content.ContextWrapper
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelStore
import com.rumi.hermesvoice.core.FakeHermesDashboard
import kotlinx.coroutines.Job
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.annotation.LooperMode
import org.robolectric.util.ReflectionHelpers

/** Shared-thread history through the phone's real kept-send store, conversation reader and composer. */
@RunWith(RobolectricTestRunner::class)
@LooperMode(LooperMode.Mode.PAUSED)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], qualifiers = "w411dp-h1280dp")
class PhoneSentBubbleLabelRoboTest : PhoneNavRoboBase() {
    private val store = ViewModelStore()
    private var cold: PhoneApp? = null

    @After fun closeColdApp() {
        store.clear()
        cold?.let {
            it.onTerminate()
            it.appScope.coroutineContext[Job]?.cancel()
            it.mainScope.coroutineContext[Job]?.cancel()
        }
    }

    /** The records v100 left behind, written before the new screen's TextSends reads them. */
    private fun keepDelivered(session: String, vararg words: String) {
        val stable = checkNotNull(app.sessionListScope())
        val generation = checkNotNull(app.bodyScope())
        words.forEachIndexed { index, text ->
            assertTrue(app.messageArchive.keepSend(MessageArchive.KeptSend(101L + index, stable, generation, session,
                text, MessageArchive.DELIVERED)))
        }
        assertEquals(words.toList(), app.messageArchive.keptSends().map { it.text })
    }

    @Test fun L01_aColdStartRetiresTheV100CopiesFromScreenAndDiskAndKeepsEveryServerRow() {
        val id = conversation("label-restored")
        val words = "오, 되네? 최고!!"
        keepDelivered(id, words, "ok", "ok")
        val rows = listOf("user" to "[Sam] $words", "assistant" to "first answer",
            "user" to "[Sam] ok", "assistant" to "second answer", "user" to "[Sam] ok")
        rows.forEach { (role, text) -> fake.injectRow(id, role, text) }

        // As in PhoneTypedDurableR124RoboTest, a fresh application over the same private files.
        storeWritten()
        val fresh = PhoneApp()
        val context = object : ContextWrapper(app.baseContext) { override fun getApplicationContext(): Context = fresh }
        ReflectionHelpers.callInstanceMethod<Void>(fresh, "attach", ReflectionHelpers.ClassParameter.from(Context::class.java, context))
        assertTrue(PhoneApp.from(fresh) === fresh)
        fresh.onCreate()
        cold = fresh
        val model = ViewModelProvider(store, ViewModelProvider.AndroidViewModelFactory(fresh))[PhoneViewModel::class.java]
        assertEquals(listOf(101L, 102L, 103L), model.state.value.pendingSends.filter { it.delivered }.map { it.send.id })
        model.open(checkNotNull(app.wiring().core.sessions.registry.find(id)))
        waitFor("the conversation's own rows replaced the kept sends") {
            !model.state.value.opening && model.state.value.history.isNotEmpty() && model.state.value.pendingSends.isEmpty()
        }
        assertEquals(rows, model.state.value.history.map { it.role to it.text })
        storeWritten(fresh)
        assertTrue(fresh.messageArchive.keptSends().isEmpty())
        assertTrue("opening never resubmits the words", fake.rawPrompts.isEmpty())
    }

    @Test fun L02_oneLabelledRowLeavesTheSecondOfTwoEqualKeptBubblesOnScreen() {
        val id = conversation("label-twice")
        keepDelivered(id, "ok", "ok")
        fake.injectRow(id, "user", "[Sam] ok")
        val model = showWith(id)
        assertEquals(listOf(101L, 102L), model.state.value.pendingSends.map { it.send.id })
        openSettled(model, id)
        assertEquals(listOf("[Sam] ok"), model.state.value.history.map { it.text })
        assertEquals(listOf(102L), model.state.value.pendingSends.map { it.send.id })
        assertEquals(0, count("pending_send_101"))
        assertEquals(1, count("pending_send_102"))
        assertEquals(1, count("message_1"))
    }

    @Test fun L03_aNewSendHasOnlyItsLabelledUserRowAfterTheAnswer() {
        val id = conversation("label-now")
        val model = showWith(id)
        openSettled(model, id)
        fake.storedPromptPrefix = "[Sam | Slack user <@U123>] "
        fake.scripts[id] = { listOf(FakeHermesDashboard.complete("answer")) }
        model.setDraft("hello now")
        model.send()
        val sent = model.state.value.pendingSends.single().send
        waitFor("the answer is in history") {
            model.state.value.sendsInFlight == 0 && model.state.value.history.any { it.role == "assistant" && it.text == "answer" }
        }
        assertEquals(listOf(id to "hello now"), fake.rawPrompts.toList())
        assertEquals(listOf("[Sam | Slack user <@U123>] hello now"), model.state.value.history.filter { it.role == "user" }.map { it.text })
        assertTrue(model.state.value.pendingSends.isEmpty())
        assertEquals(0, count("pending_send_${sent.id}"))
    }
}
