package com.rumi.hermesvoice.phone

import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelStore
import com.rumi.hermesvoice.core.ChatSendResult
import com.rumi.hermesvoice.core.chat.DispatchedSend
import java.io.File
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.LooperMode



/** Test-source draft only: BASELINE_COMPILE_UNVERIFIED / NOT_EXECUTED.
 * Fresh repository objects read real fixture disk; this is not an OS-process restart test.
 * A later public retain operation witnesses the same serialized writer completing dismissal.
 */
@RunWith(RobolectricTestRunner::class)
@LooperMode(LooperMode.Mode.PAUSED)
@Config(sdk = [34])
class DismissRetentionC128RoboTest : PhoneRoboBase() {
    class C128Setup(message: String) : IllegalStateException(message)
    private val models = ArrayList<ViewModelStore>()

    @Before fun setUp() { baseSetUp() }
    @After fun tearDown() {
        models.forEach { it.clear() }
        try { closeFixture130(app) { pump() } } finally { baseTearDown() }
    }

    private fun until(what: String, done: () -> Boolean) {
        if (!await(15_000, done)) throw C128Setup("not reached: $what")
    }

    private fun model(): PhoneViewModel {
        val store = ViewModelStore().also { models += it }
        val vm = ViewModelProvider(store, ViewModelProvider.AndroidViewModelFactory(app))[PhoneViewModel::class.java]
        until("signed-in model") { vm.state.value.signedIn }
        return vm
    }

    private fun disk() = MessageArchive(File(app.noBackupFilesDir, "messages_v1"))

    /** No private writer API: retain queues a later, real public store operation.
     * Failure to observe the sentinel is setup/incomplete evidence, never behavioral RED.
     */
    private fun afterQueuedWrites() {
        val sentinel = NewChatTurn(90_128L, "c128 causal sentinel", NewChatPhase.NOT_SENT)
        app.newChatSends.retain(listOf(sentinel), app.asyncActionOrigin(app.wiring()))
        until("later public retain committed") { disk().keptTurns().any { it.id == sentinel.id } }
    }

    private fun observer() = object : TextSends.Screen {
        override fun accepted(send: DispatchedSend, origin: PhoneApp.AsyncActionOrigin) = Unit
        override fun finished(send: DispatchedSend, result: ChatSendResult, origin: PhoneApp.AsyncActionOrigin) = Unit
    }

    @Test fun D01_newDismissHidesWithoutDeletingBodyOrReofferingAfterRepositoryReopen() {
        val vm = model()
        val id = 80_128L
        val text = "c128 displayed New request must remain archived"
        app.newChatSends.retain(listOf(NewChatTurn(id, text, NewChatPhase.NOT_SENT)), app.asyncActionOrigin(app.wiring()))
        until("original New record committed") { disk().keptTurns().any { it.id == id && it.text == text } }
        vm.startNewChat()
        until("real model projects the retained request") { vm.state.value.newChat?.turns?.any { it.id == id } == true }
        val prompts = fake.rawPrompts.size
        vm.dismissNewChat(id)
        afterQueuedWrites()
        assertFalse("dismiss hides the current projection", vm.state.value.newChat!!.turns.any { it.id == id })
        assertTrue("reopening disk retains the displayed body", disk().keptTurns().any { it.id == id && it.text == text })
        val reopened = NewChatSends(app.appScope, app)
        assertFalse("cold repository never offers Dismissed as Retry", reopened.takeRetained { app.asyncActionCurrent(it) }.any { it.id == id })
        assertEquals("restoration sends nothing", prompts, fake.rawPrompts.size)
    }

    @Test fun D02_typedDismissRetainsBodyWithoutRestoringAFailedSendOffer() {
        val id = 81_128L
        val text = "c128 displayed typed request must remain archived"
        val stable = app.sessionListScope() ?: throw C128Setup("no stable account")
        val generation = app.bodyScope() ?: throw C128Setup("no authenticated generation")
        if (!app.messageArchive.keepSend(MessageArchive.KeptSend(id, stable, generation, "c128-synthetic-session", text, MessageArchive.NOT_SENT))) {
            throw C128Setup("typed fixture did not commit")
        }
        val vm = model()
        until("model shows the cold restored failed send") { vm.state.value.failedSends.any { it.send.id == id } }
        val prompts = fake.rawPrompts.size
        vm.dismissFailedSend(id)
        afterQueuedWrites()
        assertFalse("typed Dismiss hides the offer", vm.state.value.failedSends.any { it.send.id == id })
        assertTrue("typed body survives fresh disk repository", disk().keptSends().any { it.id == id && it.text == text })
        val reopened = TextSends(app.appScope, app)
        val screen = observer()
        val snapshot = reopened.attach(screen) { app.asyncActionCurrent(it) }
        try {
            assertFalse("cold repository does not reoffer Dismissed", snapshot.failed.any { it.send.id == id })
            assertTrue("restored requests do not dispatch", snapshot.active.isEmpty())
            assertEquals(prompts, fake.rawPrompts.size)
        } finally { reopened.detach(screen) }
    }
}
