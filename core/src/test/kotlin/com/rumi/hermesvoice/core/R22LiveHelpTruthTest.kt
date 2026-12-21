package com.rumi.hermesvoice.core

import com.rumi.hermesvoice.core.settings.SettingsHelp
import java.io.File
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Three sentences of the help and the Live guide against what the app does: who chooses a conversation, what a default reopen needs and which path ordinary Watch media takes. They read text; they prove no behaviour. */
class R22LiveHelpTruthTest {
    private val root: File = generateSequence(File(System.getProperty("user.dir")).absoluteFile) { it.parentFile }.first { File(it, "settings.gradle.kts").isFile }
    private val guide = File(root, "LIVE.ko.md").readText()
    @Test fun watchHelpSaysTheRoutingAgentChoosesTheConversation() {
        val help = SettingsHelp.live("Watch").toString()
        assertFalse(help.contains("Say the conversation for a request; Phone checks it and sends it."))
        assertTrue(help.contains("You don't need to name a conversation or use a set sentence; the routing agent chooses it and Phone rechecks that choice before sending."))
    }
    @Test fun laterRepliesHelpDoesNotMakeADefaultReopenNeedTheMicrophone() {
        val help = SettingsHelp.laterReplies(30).toString()
        assertFalse(help.contains("Reopening also needs Android to allow the microphone at that moment, which isn't guaranteed."))
        assertTrue(help.contains("Reopening also needs Android's admission and the audio route at that moment, which isn't guaranteed. By default it plays with no Live microphone."))
    }
    @Test fun theGuidesGreetingParagraphDoesNotSendOrdinaryWatchMediaThroughTheRelay() {
        assertFalse(guide.contains("Watch 통화에서는 기존 Phone 중계 경로를 통해 Watch 출력이나 선택된 Phone 개인 출력으로 전달됩니다."))
        assertTrue(guide.contains("일반 Watch 통화에서는 Watch 자체 WebRTC 연결로 Watch 출력에, 개인 출력·헤드셋 경로의 Watch 통화에서는 Phone 중계로 Watch 출력이나 선택된 Phone 개인 출력에 전달됩니다."))
    }
}
