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
        val audio = source("$phone/PhoneAudio.kt")
        // The trace helper must preserve the retry distinction between these two denials.
        assertTrue(audio.contains("""if (focusEligible()) continuation.resumeWithException(failure("phone playback refused: audio focus denied", "focus_denied", transient = true))"""))
        assertTrue(audio.contains("""else continuation.resumeWithException(failure(HeadsetText.BACKGROUND_FOCUS, "background_focus"))"""))
        assertTrue(audio.contains("return if (transient) HermesPlaybackTransientException(detail) else HermesPlaybackException(detail)"))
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
    fun `Phone chat keeps pending Stop without replay actions or their warning space`() {
        val chat = source("$phone/MainActivity.kt")
        assertTrue(chat.contains("ConversationVoiceActions(state, selected, model::stopPending)"))
        assertTrue(chat.contains("if (pending.isEmpty()) return"))
        for (removed in listOf("UnplayedRepliesList", "unplayed_", "Play again", "onPlayAgain", "reply was not played"))
            assertFalse(removed, chat.contains(removed))
        assertFalse(source("$phone/PhoneViewModel.kt").contains("playAgain"))
        val app = source("$phone/PhoneApp.kt")
        assertFalse(app.contains("fun replayReply("))
        assertFalse(app.contains("orchestrator.unplayedReplies.collect"))
        assertTrue(app.contains("orchestrator?.revokeUnplayed()"))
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
