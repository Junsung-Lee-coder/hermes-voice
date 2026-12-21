package com.rumi.hermesvoice.core

import java.io.File
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Source-text contracts for reply playback, the Watch replay protocol, and where replay controls appear. */
class ReplayWiringContractTest {
    private val root: File = generateSequence(File(System.getProperty("user.dir")).absoluteFile) { it.parentFile }
        .first { File(it, "settings.gradle.kts").isFile }

    private fun source(path: String) = File(root, path).readText()
    private val phone = "phone/src/main/kotlin/com/rumi/hermesvoice/phone"
    private val watch = "watch/src/main/kotlin/com/rumi/hermesvoice/watch"

    @Test
    fun `the Phone grants playback focus eligibility only to the visible app or its foreground services on Android 15`() {
        val app = source("$phone/PhoneApp.kt")
        assertTrue(app.contains("focusEligible = ::playbackFocusEligible"))
        // Live's service counts too: it publishes running only after the platform accepted it (LiveSameSessionR54RoboTest's G02 exercises that).
        assertTrue(app.contains("focusEligible(android.os.Build.VERSION.SDK_INT, activityVisible, PhoneRelayService.foregroundActive || com.rumi.hermesvoice.phone.live.PhoneLiveVoiceService.running != null, PhoneWakeService.foregroundActive)"))
        assertFalse("object existence is not foreground admission", app.contains("PhoneRelayService.running != null"))
        assertTrue(source("$phone/PhoneAudio.kt").contains("if (focusEligible()) continuation.resumeWithException(HermesPlaybackTransientException"))
    }

    @Test
    fun `the Phone still routes Watch replay requests but the Watch draws no Play again control`() {
        assertTrue(source("$phone/PhoneWatchBridge.kt").contains("WatchLinkPaths.REPLAY ->"))
        assertTrue(source("$phone/PhoneWatchBridge.kt").contains("watchIntake.replayReply("))
        assertTrue(source("$watch/WatchApp.kt").contains("WatchLinkPaths.REPLAY"))
        val activity = source("$watch/WatchActivity.kt")
        assertFalse(activity.contains("onReplay"))
        assertFalse(activity.contains("replayReply"))
        val reader = source("$watch/ReaderUi.kt")
        assertFalse(reader.contains("play_again"))
        assertFalse(reader.contains("PlayAgainChip"))
        assertFalse(reader.contains("\"Play again\""))
    }

    @Test
    fun `the Phone shows a real Play again for every reply that did not play`() {
        // In the reply's own conversation chat (parent HOLD I1); a reply without a stored conversation is in every chat.
        assertTrue(source("$phone/MainActivity.kt").contains("UnplayedRepliesList(unplayed, onPlayAgain)"))
        assertTrue(source("$phone/MainActivity.kt").contains("it.storedSessionId.isEmpty() || it.storedSessionId == conversation.storedSessionId"))
        assertTrue(source("$phone/MainActivity.kt").contains("ConversationVoiceActions(state, selected, model::stopPending, model::playAgain, onBackgroundAnswers)"))
        assertTrue("the stored conversation of the tapped reply is what the replay is checked against",
            source("$phone/PhoneViewModel.kt").contains("app.replayReply(reply.identity, reply.storedSessionId.takeIf { it.isNotEmpty() }) { heard, detail ->"))
        assertTrue(source("$phone/MainActivity.kt").contains("onClick = { onPlayAgain(reply) }"))
        assertTrue(source("$phone/PhoneApp.kt").contains("core.orchestrator.unplayedReplies.collect"))
    }

    @Test
    fun `a foreground service counts only after the platform accepted startForeground and stops counting when it ends`() {
        for (file in listOf("PhoneRelayService.kt", "PhoneWakeService.kt")) {
            val text = source("$phone/$file")
            val entered = text.indexOf("ServiceCompat.startForeground(this, NOTIFICATION_ID")
            val flagged = text.indexOf("foregroundActive = true")
            assertTrue("$file sets the flag", flagged > entered && entered > 0)
            assertTrue("$file clears it in finish", text.substringAfter("fun finish()").substringBefore("override fun onDestroy").contains("foregroundActive = false"))
            assertTrue("$file clears it on destroy", text.substringAfter("override fun onDestroy").substringBefore("companion object").contains("foregroundActive = false"))
        }
    }
}
