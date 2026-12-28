package com.rumi.hermesvoice.phone

import android.content.Context
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import com.google.android.gms.common.api.ApiException
import com.google.android.gms.common.api.Status
import com.google.android.gms.tasks.Task
import com.google.android.gms.tasks.Tasks
import com.google.android.gms.wearable.CapabilityClient
import com.google.android.gms.wearable.CapabilityInfo
import com.google.android.gms.wearable.MessageClient
import com.google.android.gms.wearable.MessageEvent
import com.google.android.gms.wearable.Node
import com.google.android.gms.wearable.Wearable
import com.google.android.gms.wearable.WearableStatusCodes
import com.rumi.hermesvoice.core.watchlink.StorageDeleteRequest
import com.rumi.hermesvoice.core.watchlink.StorageDeleteResult
import com.rumi.hermesvoice.core.watchlink.WatchLinkPaths
import io.mockk.every
import io.mockk.mockk
import java.util.Collections
import java.util.UUID
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.annotation.LooperMode

/**
 * Settings > Manage saved chats: the Phone and Watch buttons each ask first and delete only their own device's chats, and the page says of the
 * Watch only what the Watch itself answered. The real MainActivity, PhoneViewModel, PhoneApp and PhoneWatchListenerService; the Data Layer
 * is simulated.
 */
@RunWith(RobolectricTestRunner::class)
@LooperMode(LooperMode.Mode.PAUSED)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], qualifiers = "w411dp-h891dp")
class PhoneSavedChatsPageRoboTest : PhoneNavRoboBase() {
    /** Storage messages sent to a Watch (node, request). */
    private val asked: MutableList<Pair<String, StorageDeleteRequest>> = Collections.synchronizedList(mutableListOf())
    private var sending: () -> Task<Int> = { Tasks.forResult(1) }

    private fun watch(connected: Boolean = true) {
        val node = mockk<Node>(); every { node.id } returns WATCH; every { node.isNearby } returns true; every { node.displayName } returns "watch"
        val info = mockk<CapabilityInfo>(); every { info.nodes } returns if (connected) setOf(node) else emptySet(); every { info.name } returns WatchLinkPaths.CAPABILITY_WATCH
        val capability = mockk<CapabilityClient>(relaxed = true); every { capability.getCapability(any(), any()) } returns Tasks.forResult(info)
        val messages = mockk<MessageClient>()
        every { messages.sendMessage(any(), any(), any()) } answers {
            if (secondArg<String>() == WatchLinkPaths.STORAGE_DELETE) { asked += firstArg<String>() to StorageDeleteRequest.decode(thirdArg<ByteArray>())!!; sending() } else Tasks.forResult(1)
        }
        every { Wearable.getCapabilityClient(any<Context>()) } returns capability
        every { Wearable.getMessageClient(any<Context>()) } returns messages
    }

    private fun answer(id: String, deleted: Boolean, node: String = WATCH) {
        val event = mockk<MessageEvent>()
        every { event.path } returns WatchLinkPaths.STORAGE_RESULT; every { event.sourceNodeId } returns node
        every { event.data } returns StorageDeleteResult(id, deleted).encode()
        Robolectric.buildService(PhoneWatchListenerService::class.java).create().get().onMessageReceived(event)
        settle()
    }

    private fun textShown(part: String) = rule.onAllNodes(SemanticsMatcher("text contains $part") { node ->
        node.config.getOrNull(SemanticsProperties.Text)?.any { it.text.contains(part) } == true
    }, useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty()
    private fun tap(tag: String) { rule.onNodeWithTag(tag).performScrollTo().performClick(); settle() }
    private fun openPage(): PhoneViewModel {
        val model = showing()
        tapGear(); tap("manage_saved_chats")
        assertTrue("the page is open", exists("saved_chats_page") && textShown("Manage saved chats"))
        return model
    }
    private fun tapGear() { rule.onNodeWithTag("settings_button").performClick(); settle() }
    private fun deleteWatch() { tap("saved_chats_watch"); tap("delete_watch_chats_confirm") }

    @Test fun M01_eachButtonAsksFirstAndCancelAndBackSendAndDeleteNothing() {
        watch()
        val model = openPage()
        assertTrue(exists("saved_chats_phone") && exists("saved_chats_watch"))
        tap("saved_chats_watch")
        for (line in listOf("Delete the watch's saved chats?", "stored on the watch are deleted", "Live sessions and transcripts are kept.", "Phone and server chats stay."))
            assertTrue("the question says '$line'", textShown(line))
        tap("delete_watch_chats_cancel")
        assertFalse(exists("delete_watch_chats_question"))
        tap("saved_chats_phone")
        assertTrue(exists("delete_chat_messages_question") && !exists("delete_watch_chats_question"))
        tap("delete_chat_messages_cancel")
        assertTrue("nothing is sent", asked.isEmpty())
        assertEquals(SavedChatsState(), model.state.value.phoneChats); assertEquals(SavedChatsState(), model.state.value.watchChats)
        systemBack(); settle()
        assertTrue("Back returns to Settings", !exists("saved_chats_page") && exists("manage_saved_chats"))
        systemBack(); settle()
        assertTrue("and then to the list", exists("settings_button"))
    }

    @Test fun M02_theWatchsOwnAnswerIsWhatThePageSays() {
        watch()
        val model = openPage()
        deleteWatch()
        assertEquals(listOf(WATCH), asked.map { it.first })
        assertTrue("it says it is working", textShown("Deleting…"))
        rule.onNodeWithTag("saved_chats_watch").assertIsNotEnabled()
        assertFalse("nothing is claimed yet", exists("delete_watch_chats_result"))
        answer(UUID.randomUUID().toString(), true); answer(asked[0].second.id, true, node = "another-node")
        assertTrue("another request's or node's answer does not count", model.state.value.watchChats.working)
        answer(asked[0].second.id, true)
        assertTrue(await(10_000) { textShown("Chat messages stored on the watch were deleted.") })
        assertEquals("the phone's own chats are not part of it", SavedChatsState(), model.state.value.phoneChats)
        deleteWatch()
        answer(asked[1].second.id, false)
        assertTrue(await(10_000) { textShown("The watch couldn't delete its saved chats.") })
        assertFalse("never a false success", textShown("Chat messages stored on the watch were deleted."))
    }

    @Test fun M03_anUnreachableOrSilentWatchIsNeverCalledDeleted() {
        watch(connected = false)
        openPage()
        deleteWatch()
        assertTrue(await(10_000) { textShown("Watch app not reachable. Nothing was deleted.") })
        assertTrue("nothing was sent", asked.isEmpty())
        watch()
        sending = { Tasks.forException(ApiException(Status(WearableStatusCodes.TARGET_NODE_NOT_CONNECTED))) }
        deleteWatch()
        assertTrue(await(10_000) { asked.size == 1 && textShown("Watch app not reachable. Nothing was deleted.") })
        sending = { Tasks.forResult(1) }
        deleteWatch()
        assertTrue(textShown("Deleting…"))
        idle(16_000); settle()
        assertTrue("no answer is said as no answer", textShown("The watch didn't confirm the delete."))
        answer(asked.last().second.id, true)
        assertTrue("a late answer changes nothing", textShown("The watch didn't confirm the delete."))
    }

    @Test fun M04_theDevicesAreIndependentAndARunningDeleteOutlivesThePage() {
        watch()
        val model = openPage()
        deleteWatch()
        tap("saved_chats_phone"); tap("delete_chat_messages_confirm")
        assertTrue("the phone's delete runs while the Watch's waits", await(20_000) { textShown("Chat messages stored on this phone were deleted.") })
        assertTrue(model.state.value.watchChats.working)
        systemBack(); settle()
        answer(asked.single().second.id, true)
        assertTrue(await(10_000) { !model.state.value.watchChats.working })
        tap("manage_saved_chats")
        assertTrue("the Watch's outcome waited for the page", textShown("Chat messages stored on the watch were deleted."))
        assertFalse("the phone's, already seen, is gone", textShown("Chat messages stored on this phone were deleted."))
    }

    private companion object { const val WATCH = "watch-node" }
}
