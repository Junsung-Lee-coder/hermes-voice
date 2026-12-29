package com.rumi.hermesvoice.core

import com.rumi.hermesvoice.core.background.BackgroundNotice
import com.rumi.hermesvoice.core.background.BackgroundStatus
import com.rumi.hermesvoice.core.background.BackgroundText
import com.rumi.hermesvoice.core.background.NotificationCapability
import com.rumi.hermesvoice.core.background.PhoneWakeStatus
import com.rumi.hermesvoice.core.diag.DiagCause
import com.rumi.hermesvoice.core.diag.DiagLabels
import com.rumi.hermesvoice.core.diag.DiagStage
import com.rumi.hermesvoice.core.headset.HeadsetText
import com.rumi.hermesvoice.core.l10n.AppLanguage
import com.rumi.hermesvoice.core.l10n.L10n
import com.rumi.hermesvoice.core.notify.ReplyAlertContent
import com.rumi.hermesvoice.core.settings.SettingsHelp
import com.rumi.hermesvoice.core.voice.AssembledRoute
import com.rumi.hermesvoice.core.voice.DestinationEntry
import com.rumi.hermesvoice.core.voice.TurnRouting
import com.rumi.hermesvoice.core.voice.VoiceTurnOutcome
import com.rumi.hermesvoice.core.voice.VoiceTurnStage
import com.rumi.hermesvoice.core.wake.WakeLoop
import com.rumi.hermesvoice.core.watchlink.TurnStateMessage
import com.rumi.hermesvoice.core.watchlink.TurnTrigger
import com.rumi.hermesvoice.core.watchlink.VoiceOutcomeText
import com.rumi.hermesvoice.core.watchlink.WatchTalkState
import com.rumi.hermesvoice.core.watchlink.WatchTurnIntake
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * Every Settings help page, and every line of a voice request, a Live call's setup or the background session, is shown whole in each of
 * the three languages: it has a row, and nothing of the English sentence is left in it.
 */
class L10nWatchTextsTest {
    private val languages = AppLanguage.values().filter { it != AppLanguage.ENGLISH }
    private val missing = mutableListOf<String>()

    /** Words of an English sentence, or a slot that was not filled. Product names, file names and codes have none of them. */
    private val leftover = Regex("""(?<![A-Za-z_])(?:the|is|are|was|not|and|while|for|to|with|your|until)(?![A-Za-z_])|\{\d""", RegexOption.IGNORE_CASE)

    @Before fun listen() { L10n.onMissing = { missing += it } }
    @After fun stopListening() { L10n.onMissing = null }

    private fun assertWhole(texts: Collection<String>) {
        val problems = mutableListOf<String>()
        for (language in languages) for (text in texts.toSet()) {
            missing.clear()
            val shown = L10n.text(text, language)
            if (missing.isNotEmpty()) problems += "$language, no row: $missing"
            else if (leftover.containsMatchIn(shown)) problems += "$language, English left: $shown"
        }
        assertEquals(emptyList<String>(), problems)
    }

    private fun route(name: String, created: Boolean = false) =
        AssembledRoute("turn-1", VoiceOrigin.WATCH, "synthetic words", DestinationEntry(name, "work_session"), "ack", created)

    @Test fun everyHelpPageIsWholeInEachLanguage() {
        // Windows of days, hours and minutes, one and several of each.
        val windows = listOf(1, 2, 30, 60, 61, 90, 120, 121, 150, 1440, 1441, 1442, 1500, 1501, 1565, 1620, 2880, 2941, 3065, 4320)
        val topics = windows.flatMap { SettingsHelp.all(it) } + SettingsHelp.liveIdle() + SettingsHelp.lateReplyLiveMic() +
            SettingsHelp.live("Phone") + SettingsHelp.live("Watch")
        assertWhole(topics.flatMap { listOf(it.title, it.contentDescription) + it.paragraphs })
    }

    @Test fun theLaterReplyWindowIsNamedExactly() {
        val expected = mapOf(AppLanguage.KOREAN to "1일 2시간 5분", AppLanguage.JAPANESE to "1日2時間5分", AppLanguage.CHINESE_SIMPLIFIED to "1 天 2 小时 5 分钟")
        val paragraphs = SettingsHelp.laterReplies(1565).paragraphs.filter { "1 day 2 hours 5 minutes" in it }
        assertTrue(paragraphs.isNotEmpty())
        for ((language, window) in expected) for (text in paragraphs) assertTrue("$language: $text", window in L10n.text(text, language))
    }

    @Test fun everyLineOfAVoiceRequestIsWhole() {
        val recording = WatchTalkState().startRecording("turn-1", TurnTrigger.PUSH_TO_TALK)
        val sending = recording.sending()
        val progress = listOf("transcribing", "stt_recovering", "audio_recovering", "routing", "creating", "routed", "acknowledging", "delivering", "queued", "responding")
            .map { sending.onPhoneState(TurnStateMessage("turn-1", it, "Garden notes", false)).line }
        val replay = sending.onPhoneState(TurnStateMessage("turn-1", "done", WatchTurnIntake.REPLAYED, true, replay = true)).replayRequested()
        assertWhole(progress + listOf(recording.line, sending.line, replay.line, WatchTalkState().playing("turn-2").line,
            WatchTalkState.PLAYING_OTHER, WatchTalkState.NOT_SENT, WatchTalkState.NOT_DELIVERED, WatchTalkState.ACCEPTANCE_UNCERTAIN,
            WatchTalkState.QUEUED, WatchTalkState.STT_RECOVERING, WatchTalkState.AUDIO_RECOVERING, WatchTalkState.REPLAY_REQUESTED, WatchTalkState.TOO_MANY))
    }

    @Test fun everyOutcomeThePhoneSendsIsWhole() {
        val refused = VoiceTurnStage.values().flatMap { stage ->
            listOf(VoiceTurnOutcome.NotDelivered(stage, "synthetic", authRequired = true), VoiceTurnOutcome.NotDelivered(stage, "synthetic", possiblySent = true),
                VoiceTurnOutcome.NotDelivered(stage, TurnRouting.TARGET_UNAVAILABLE), VoiceTurnOutcome.NotDelivered(stage, TurnRouting.SELECTION_EXPIRED)) +
                DiagCause.values().flatMap { cause -> DiagStage.values().map { at ->
                    VoiceTurnOutcome.NotDelivered(stage, "synthetic").apply { diagCause = cause; diagStage = at }
                } }
        }
        val others = listOf(VoiceTurnOutcome.Completed(route("Garden notes"), emptyList()), VoiceTurnOutcome.Completed(route("Garden notes", created = true), emptyList()),
            VoiceTurnOutcome.Stopped, VoiceTurnOutcome.NoSpeech, VoiceTurnOutcome.Duplicate("turn-1"), VoiceTurnOutcome.RoutingRejected("synthetic words", "routing_reply_missing")) +
            listOf(TurnRouting.NO_TARGET, TurnRouting.SELECTION_EXPIRED, "wake_claim_missing", "wake_claim_expired", "pending_limit").map { VoiceTurnOutcome.NotAdmitted(it) }
        val unheard = listOf(HeadsetText.PLAYBACK_OFF, HeadsetText.OUTPUT_MISSING, HeadsetText.PLAYBACK_LOST, HeadsetText.PLAYBACK_UNROUTED, HeadsetText.NO_HEADSET, HeadsetText.VOLUME_ZERO, HeadsetText.NO_PRIVATE_SINK,
            HeadsetText.BACKGROUND_FOCUS, "play it again, or read the text").map { "Reply audio did not play: " + it.removePrefix("not played: ") }
        assertWhole((refused + others).map { VoiceOutcomeText.describe(it) } + unheard + listOf(WatchTurnIntake.STOPPED_ON_PHONE, WatchTurnIntake.NOT_SENT_STOPPED,
            WatchTurnIntake.NOT_SENT_FAILED, WatchTurnIntake.REPLAYED, WatchTurnIntake.REPLAY_UNAVAILABLE, "Recording transfer failed", "Bad recording"))
    }

    @Test fun everyLiveSetupFailureIsWhole() = assertWhole(DiagStage.values().map { DiagLabels.stage(it) }.flatMap { stage ->
        listOf("Live setup timed out while $stage; nothing is retried automatically", "Live connection failed while $stage (network path); no automatic reconnect",
            "Live connection failed while $stage; nothing is retried automatically", "Live connection failed while $stage (HTTP 503); nothing is retried automatically",
            "Watch Live setup timed out while $stage; microphone closed, no automatic retry", "Watch Live connection failed while $stage (network path); no automatic retry",
            "Watch Live setup timed out while $stage. Phone did not open Watch Live. Say a new wake phrase")
    })

    private val sessions = BackgroundNotice.values().flatMap { notice -> listOf(true, false).flatMap { running ->
        listOf(true, false).map { microphone -> BackgroundStatus(wanted = true, running = running, microphone = microphone, notice = notice) }
    } }

    @Test fun everyBackgroundLineOfTheWatchIsWhole() = assertWhole(sessions.flatMap { status ->
        WakeLoop.values().flatMap { loop -> listOfNotNull(BackgroundText.watchNotification(status, loop), BackgroundText.watchLabel(status, loop)) } +
            NotificationCapability.values().map { BackgroundText.watchAction(status, it) }
    } + listOf(ReplyAlertContent.CHANNEL_NAME, ReplyAlertContent.QUIET_CHANNEL_NAME, ReplyAlertContent.TITLE, ReplyAlertContent.BODY, ReplyAlertContent.PUBLIC_BODY))

    @Test fun everyBackgroundLineOfThePhoneIsWhole() = assertWhole(sessions.flatMap { status ->
        listOfNotNull(BackgroundText.phoneNotification(status)) + listOf(true, false).flatMap { shown ->
            listOf(BackgroundText.phoneStatus(status, shown)) + WakeLoop.values().flatMap { loop -> listOf(true, false).flatMap { listening ->
                val wake = PhoneWakeStatus(status, loop, listening)
                listOfNotNull(BackgroundText.phoneWakeNotification(wake), BackgroundText.phoneWakeStatus(wake, shown))
            } }
        }
    })

    @Test fun aConversationNamedLikeAppTextKeepsItsName() {
        for (language in languages) for (name in listOf("Live", "Stopped", "timed out", "New reply")) {
            val line = VoiceOutcomeText.describe(VoiceTurnOutcome.Completed(route(name), emptyList()))
            val shown = L10n.text(line, language)
            assertTrue("$language: $shown", name in shown && shown != line)
        }
        assertEquals(emptyList<String>(), missing)
    }
}
