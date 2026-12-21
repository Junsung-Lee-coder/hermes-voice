package com.rumi.hermesvoice.watch

import com.rumi.hermesvoice.core.watchlink.LiveAccountItem
import com.rumi.hermesvoice.core.watchlink.ProactiveAlertMessage
import org.junit.Assert.*
import org.junit.Test

@org.junit.runner.RunWith(org.robolectric.RobolectricTestRunner::class)
@org.robolectric.annotation.Config(sdk = [34])
class ProactiveAccountFenceTest {
    @Test fun unknownAndOlderBodyGenerationsCannotAuthorizeNotification() {
        val account = "a".repeat(64)
        val old = "b".repeat(64)
        val fresh = "c".repeat(64)
        val message = ProactiveAlertMessage("alert", account, "actual", true, old, 42)
        assertFalse(LiveAccountItem(true, 1).authorizes(message))
        assertFalse(LiveAccountItem(false, 2, account, old).authorizes(message))
        assertFalse(LiveAccountItem(true, 3, account, fresh).authorizes(message))
        assertFalse(LiveAccountItem(true, 4, "d".repeat(64), old).authorizes(message))
        val matching = LiveAccountItem(true, 5, account, old)
        assertTrue(LiveAccountItem.parse(matching.toJson())!!.authorizes(message))
        assertEquals(message, ProactiveAlertMessage.decode(message.encode()))
    }
}
