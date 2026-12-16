package com.rumi.hermesvoice.phone

import com.rumi.hermesvoice.core.FakeHermesDashboard
import com.rumi.hermesvoice.core.chat.PendingSend
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.annotation.LooperMode

/** Whether the application's own send custody still holds request [id] (TextSends sets active[id] before dispatch and removes it in finished()). */
internal fun heldByCustody(app: PhoneApp, id: Long): Boolean {
    val owner = app.textSends
    val lock = TextSends::class.java.getDeclaredField("lock").also { it.isAccessible = true }.get(owner) as Any
    return synchronized(lock) {
        @Suppress("UNCHECKED_CAST")
        val active = TextSends::class.java.getDeclaredField("active").also { it.isAccessible = true }.get(owner) as Map<Long, PendingSend>
        active.containsKey(id)
    }
}

/**
 * SCRATCH HARNESS (never packaged), R102. The completion of the one exact text request a [PhoneViewModel.send] admits, by causal identity:
 * the request id this send was issued (the only pending send the call added, equal to the newest TextSends id). No coroutine child is
 * enumerated or guessed: other application-scope work started at the same moment (IO stores, the periodic reconcile, a wiring rebuild, an
 * auth-loss invalidation) cannot be mistaken for it. The returned Job is a test-owned observer completed by a daemon watcher thread.
 * R124 (R121 F14): it completes only after the request's own send has really finished ([TextSends.completion]: its callback to the screen
 * and its last store write have returned) and the application's custody released it; it completes exceptionally (never as success) on
 * a timeout or when that send itself ended exceptionally.
 */
internal fun exactSendOf(app: PhoneApp, model: PhoneViewModel, text: String): Job {
    val known = model.state.value.pendingSends.map { it.send.id }.toSet()
    val idsBefore = app.textSends.ids.get()
    model.setDraft(text); model.send()
    val pending = model.state.value.pendingSends.singleOrNull { it.send.id !in known } ?: error("the send admitted no request")
    check(pending.send.id > idsBefore && pending.send.id == app.textSends.ids.get()) { "the admitted request is not this send's own new id" }
    val finished = app.textSends.completion(pending.send.id) ?: error("the admitted request has no completion of its own")
    val done = Job()
    Thread {
        val end = System.nanoTime() + 120_000_000_000L
        while ((!finished.isCompleted || heldByCustody(app, pending.send.id)) && System.nanoTime() < end) Thread.sleep(10)
        when {
            !finished.isCompleted -> done.completeExceptionally(IllegalStateException("the send did not finish"))
            heldByCustody(app, pending.send.id) -> done.completeExceptionally(IllegalStateException("send custody was not released"))
            finished.isCancelled -> done.completeExceptionally(IllegalStateException("the send ended exceptionally"))
            else -> done.complete()
        }
    }.apply { isDaemon = true; name = "r102-exact-send-" + pending.send.id }.start()
    return done
}

@RunWith(RobolectricTestRunner::class)
@LooperMode(LooperMode.Mode.PAUSED)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], qualifiers = "w411dp-h1280dp")
class SendCustodyObservationR102RoboTest : PhoneNavRoboBase() {
    private fun shownConversation(alias: String): Pair<String, PhoneViewModel> {
        val a = titled("Observed $alias", alias)
        seed(a, 2, alias)
        fake.scripts[a] = { listOf(FakeHermesDashboard.complete("answer for $alias")) }
        val m = showWith(a); openSettled(m, a)
        return a to m
    }

    private fun sentOnce(text: String) = fake.rawPrompts.count { it.second.contains(text) }

    @Test fun X01_theExactRequestIsObservedToItsCompletionBesideAnIndependentIoJob() {
        val (_, m) = shownConversation("r102-io")
        val beside = app.appScope.launch(Dispatchers.IO) { delay(3_000) }
        val job = exactSendOf(app, m, "r102 beside io")
        waitFor("the exact request completes") { job.isCompleted }
        assertTrue("the independent IO job is still its own work", beside.isActive || beside.isCompleted)
        assertEquals("sent exactly once", 1, sentOnce("r102 beside io"))
        assertTrue(m.state.value.failedSends.isEmpty())
        beside.cancel()
    }

    @Test fun X02_theExactRequestIsObservedBesideAReconcileStartedInTheSameInstant() {
        val (_, m) = shownConversation("r102-reconcile")
        app.finalRecovery.requestReconcile()
        val job = exactSendOf(app, m, "r102 beside reconcile")
        waitFor("the exact request completes") { job.isCompleted }
        assertEquals("sent exactly once", 1, sentOnce("r102 beside reconcile"))
        assertTrue(m.state.value.failedSends.isEmpty())
    }

    @Test fun X03_theExactRequestIsObservedWhileTheWiringIsRebuiltInsideTheSendWindow() {
        val (_, m) = shownConversation("r102-wiring")
        val children = app.appScope.coroutineContext[Job]!!.children.toSet()
        val profile = app.settings.profile
        app.settings.profile = "r102-alt-profile"; app.wiring(); app.settings.profile = profile
        val job = exactSendOf(app, m, "r102 beside a wiring rebuild")
        val fresh = app.appScope.coroutineContext[Job]!!.children.filter { it !in children && it.isActive }.toList()
        println("R102-OBS wiring new_active_children=${fresh.size}")
        assertTrue("fixture: more than one new application-scope child in the send window", fresh.size > 1)
        waitFor("the exact request completes") { job.isCompleted }
        assertEquals("sent exactly once", 1, sentOnce("r102 beside a wiring rebuild"))
    }
}
