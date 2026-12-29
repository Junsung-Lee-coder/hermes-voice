package com.rumi.hermesvoice.phone

import kotlinx.coroutines.launch
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.annotation.LooperMode

@RunWith(RobolectricTestRunner::class)
@LooperMode(LooperMode.Mode.PAUSED)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], qualifiers = "w411dp-h1280dp")
class PhoneOpenChatRefreshRoboTest : PhoneNavRoboBase() {
    @Test fun aRecoveredDiscordUserRowRefreshesOnlyTheVisibleConversationQuietly() {
        val open = conversation("discordopen")
        val other = conversation("discordother")
        repeat(65) { fake.injectRow(open, "user", "older $it") }
        val model = showWith(open, other)
        openSettled(model, open)
        if (model.state.value.hasOlder) model.loadOlder()
        waitFor("older rows") { model.state.value.history.size == 65 && app.presence.isVisible(open) }
        readsSettled()
        model.setDraft("still editing")
        val before = model.state.value
        fake.injectRow(other, "user", "different conversation")
        fake.injectRow(open, "user", "[Discord] arrived")
        val job = app.appScope.launch { app.finalRecovery.reconcile() }
        waitFor("new user row without an assistant reply") {
            job.isCompleted && model.state.value.history.lastOrNull()?.text == "[Discord] arrived"
        }
        val after = model.state.value
        assertEquals(open, after.selected?.storedSessionId)
        assertEquals(before.history, after.history.dropLast(1))
        assertEquals(before.draft, after.draft)
        assertEquals(before.failure, after.failure)
        assertEquals(before.status, after.status)
    }
}
