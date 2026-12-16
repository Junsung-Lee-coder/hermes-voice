package com.rumi.hermesvoice.core

import com.rumi.hermesvoice.core.settings.SettingsHelp
import java.io.File
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** The help and guides say what the app does now: resident while Live is on, an optional late-reply microphone, and ordinary Watch-owned media. They read text; they prove no behaviour. */
class R10LiveHelpTruthTest {
    private val root: File = generateSequence(File(System.getProperty("user.dir")).absoluteFile) { it.parentFile }.first { File(it, "settings.gradle.kts").isFile }
    private fun doc(name: String) = File(root, name).readText()
    private fun help(device: String) = SettingsHelp.live(device).toString()
    @Test fun watchHelpSaysOrdinaryMediaIsTheWatchsOwn() {
        assertFalse(help("Watch").contains("The Phone owns provider media/network using Phone Wi-Fi or cellular; Watch does not need its own internet"))
        assertTrue(help("Watch").contains("its own WebRTC"))
    }
    @Test fun theReadmeNoLongerDeniesTheResidentItDescribes() {
        assertFalse(doc("README.md").contains("Nothing keeps the app running after the call"))
        assertFalse(doc("README.md").contains("Phone owns provider media/network over its Wi-Fi or cellular; Watch needs no internet of its own"))
    }
    @Test fun theKoreanReadmeSaysOrdinaryMediaIsTheWatchsOwn() {
        assertFalse(doc("README.ko.md").contains("Phone이 소유하는 제공자 미디어·네트워크 연결입니다"))
        assertTrue(doc("README.ko.md").contains("Watch 자체 WebRTC"))
    }
    @Test fun theLiveGuideNoLongerPromisesAMicrophoneOnEveryReturn() {
        assertFalse(doc("LIVE.ko.md").contains("릴레이나 호출어 서비스가 없으면 정식 기록으로만 오는 답변은 앱을 다시 열 때까지 확인하지 못할 수 있습니다"))
        assertFalse(doc("LIVE.ko.md").contains("Live 오디오는 Phone이 소유하는 WebRTC 연결로 OpenAI에 전송됩니다"))
        assertFalse(doc("LIVE.ko.md").contains("바로 답하거나 말을 끊을 수 있도록 하기 위한 동작입니다"))
    }
}
