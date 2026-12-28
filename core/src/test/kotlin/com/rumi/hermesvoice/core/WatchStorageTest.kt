package com.rumi.hermesvoice.core

import com.rumi.hermesvoice.core.watchlink.StorageDeleteRequest
import com.rumi.hermesvoice.core.watchlink.StorageDeleteResult
import com.rumi.hermesvoice.core.watchlink.WatchStorageClient
import com.rumi.hermesvoice.core.watchlink.WatchStorageOutcome
import com.rumi.hermesvoice.core.watchlink.WatchStorageResponder
import java.util.UUID
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** The Phone deletes the Watch's saved chats only through the Watch's own answer: nothing unanswered is called deleted. */
@OptIn(ExperimentalCoroutinesApi::class)
class WatchStorageTest {
    private val id = UUID.randomUUID().toString()

    @Test fun messagesRoundTripAndAnythingElseIsRefused() {
        assertEquals(id, StorageDeleteRequest.decode(StorageDeleteRequest(id).encode())?.id)
        for (deleted in listOf(true, false)) assertEquals(StorageDeleteResult(id, deleted), StorageDeleteResult.decode(StorageDeleteResult(id, deleted).encode()))
        for (bad in listOf("", "{}", "[]", """{"v":2,"id":"$id","deleted":true}""", """{"v":1,"id":"x","deleted":true}""", """{"v":1,"deleted":true}""", "{\"v\":1,\"id\":\"$id\"" + " ".repeat(300) + "}")) {
            assertNull(bad.take(40), StorageDeleteRequest.decode(bad.toByteArray()))
            assertNull(bad.take(40), StorageDeleteResult.decode(bad.toByteArray()))
        }
        assertNull("a result needs a real yes or no", StorageDeleteResult.decode("""{"v":1,"id":"$id","deleted":"true"}""".toByteArray()))
    }

    @Test fun onlyTheAskedWatchsAnswerToThisRequestCounts() = runTest {
        val sent = mutableListOf<StorageDeleteRequest>()
        val client = WatchStorageClient({ "watch" }) { node, bytes -> assertEquals("watch", node); sent += StorageDeleteRequest.decode(bytes)!!; true }
        for ((deleted, outcome) in listOf(true to WatchStorageOutcome.DELETED, false to WatchStorageOutcome.FAILED)) {
            val result = async { client.delete() }
            runCurrent()
            val asked = sent.last().id
            client.onResult("other", StorageDeleteResult(asked, !deleted).encode())
            client.onResult("watch", StorageDeleteResult(id, !deleted).encode())
            client.onResult("watch", "junk".toByteArray())
            runCurrent()
            assertFalse("still waiting", result.isCompleted)
            client.onResult("watch", StorageDeleteResult(asked, deleted).encode())
            assertEquals(outcome, result.await())
        }
        assertEquals("each press is its own request", 2, sent.map { it.id }.distinct().size)
    }

    @Test fun noWatchNoAnswerAndAFailedSendAreToldApart() = runTest {
        var sends = 0
        assertEquals(WatchStorageOutcome.UNREACHABLE, WatchStorageClient({ null }) { _, _ -> sends++; true }.delete())
        assertEquals("nothing is sent without a Watch", 0, sends)
        assertEquals(WatchStorageOutcome.UNREACHABLE, WatchStorageClient({ CompletableDeferred<String?>().await() }) { _, _ -> sends++; true }.delete())
        assertEquals(0, sends)
        assertEquals(WatchStorageOutcome.UNREACHABLE, WatchStorageClient({ "watch" }) { _, _ -> false }.delete())
        assertEquals(WatchStorageOutcome.UNCONFIRMED, WatchStorageClient({ "watch" }) { _, _ -> error("link") }.delete())
        val from = currentTime
        val silent = WatchStorageClient({ "watch" }) { _, _ -> true }
        assertEquals("sent, but nobody said it was done", WatchStorageOutcome.UNCONFIRMED, silent.delete())
        assertEquals(15_000L, currentTime - from)
        silent.onResult("watch", StorageDeleteResult(id, true).encode())
    }

    @Test fun aRepeatedRequestDeletesOnceAndTwoRequestsNeverOverlap() = runTest {
        var runs = 0; var inside = 0
        val gate = CompletableDeferred<Unit>()
        val watch = WatchStorageResponder { runs++; inside++; assertEquals(1, inside); gate.await(); inside--; runs == 1 }
        val first = async { watch.answer(StorageDeleteRequest(id)) }
        val repeated = async { watch.answer(StorageDeleteRequest(id)) }
        launch { gate.complete(Unit) }
        assertTrue(first.await().deleted)
        assertEquals("the repeat gets the first one's answer", first.await(), repeated.await())
        assertEquals(1, runs)
        assertFalse("a new request deletes again and tells its own outcome", watch.answer(StorageDeleteRequest(UUID.randomUUID().toString())).deleted)
        assertEquals(2, runs)
        assertFalse("a delete that throws is not a delete", WatchStorageResponder { error("disk") }.answer(StorageDeleteRequest(id)).deleted)
    }
}
