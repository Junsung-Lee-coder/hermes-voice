package com.rumi.hermesvoice.phone

import kotlin.coroutines.ContinuationInterceptor
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.annotation.LooperMode

/**
 * SCRATCH HARNESS (never packaged). The application-scope job [launch] started for one Phone text send: TextSends dispatches it on the
 * application scope's own dispatcher. Children other owners start at the same time are not it and are told apart by identity, not guessed:
 * every Dispatchers.IO launch (receive, body, title and invalidation stores) and FinalRecovery's own loop and reconcile jobs. Anything still
 * ambiguous is refused (IllegalStateException), never resolved by picking the first or last one.
 */
internal fun sendJobOf(app: PhoneApp, launch: () -> Unit): Job {
    val root = app.appScope.coroutineContext[Job] ?: error("the application scope has no job")
    val before = root.children.toSet()
    launch()
    val after = root.children.filter { it !in before && !onIo(it) }.toList()
    var candidates = after
    // FinalRecovery publishes its reconcile job right after launching it: read that identity again, briefly, before refusing.
    for (attempt in 0 until 5) {
        val background = finalRecoveryJobs(app)
        candidates = after.filter { it !in background }
        if (candidates.size == 1) return candidates.single()
        Thread.sleep(20)
    }
    error("expected exactly one new send job, found ${candidates.size}")
}

private fun onIo(job: Job): Boolean = (job as? CoroutineScope)?.coroutineContext?.get(ContinuationInterceptor) === Dispatchers.IO

private fun finalRecoveryJobs(app: PhoneApp): Set<Job> = listOf("loop", "requestedRecovery").mapNotNull { name ->
    runCatching { FinalRecovery::class.java.getDeclaredField(name).also { it.isAccessible = true }.get(app.finalRecovery) as? Job }.getOrNull()
}.toSet()

@RunWith(RobolectricTestRunner::class)
@LooperMode(LooperMode.Mode.PAUSED)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], qualifiers = "w411dp-h1280dp")
class SendJobIdentityR99RoboTest : PhoneNavRoboBase() {
    @Test fun J01_theSendJobIsFoundEvenWhenAnIoJobStartsBesideIt() {
        val a = titled("Identity", "r99-identity")
        seed(a, 2, "identity")
        fake.scripts[a] = { listOf(com.rumi.hermesvoice.core.FakeHermesDashboard.complete("identity answer")) }
        val m = showWith(a); openSettled(m, a)
        var beside: Job? = null
        val job = sendJobOf(app) {
            m.setDraft("r99 identity text"); m.send()
            beside = app.appScope.launch(Dispatchers.IO) { delay(2_000) }
        }
        assertFalse("the IO job beside the send is not taken for it", job === beside)
        waitFor("the found job is the send: it completes with the request sent") { job.isCompleted && fake.prompts.any { it.second.contains("r99 identity text") } }
        assertEquals(1, fake.prompts.count { it.second.contains("r99 identity text") })
        beside?.cancel()
    }

    @Test fun J02_twoUnexplainedJobsAreRefusedRatherThanGuessed() {
        val jobs = ArrayList<Job>()
        val refused = assertThrows(IllegalStateException::class.java) {
            sendJobOf(app) {
                jobs += app.appScope.launch { delay(2_000) }
                jobs += app.appScope.launch { delay(2_000) }
            }
        }
        assertTrue(refused.message.orEmpty().contains("exactly one"))
        jobs.forEach { it.cancel() }
    }
}
