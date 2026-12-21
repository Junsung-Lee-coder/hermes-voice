package com.rumi.hermesvoice.core

import com.rumi.hermesvoice.core.diag.DiagReport
import java.io.File
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Source85: the shipped words match what the app now does. R83-I03: the diagnostics consent's Included text names the bounded Live audio
 * route/focus record that a report can carry (its exclusions stay as they are). R83-L01: the guides' getting-started step describes the
 * title-free New flow, whose first message the routing session places and names, instead of the removed manual create-and-alias step.
 */
class DiagConsentAndGuideR85Test {
    private class Setup(message: String) : IllegalStateException(message)

    /** The checked-out source root: the directory holding both guides and the Gradle settings. */
    private fun root(): File {
        var dir: File? = File(System.getProperty("user.dir")).absoluteFile
        while (dir != null) {
            if (File(dir, "README.md").isFile && File(dir, "README.ko.md").isFile && File(dir, "settings.gradle.kts").isFile) return dir
            dir = dir.parentFile
        }
        throw Setup("source root with both guides not found above " + System.getProperty("user.dir"))
    }

    private fun gettingStarted(file: String, heading: String): String {
        val lines = File(root(), file).readLines()
        val from = lines.indexOf(heading)
        if (from < 0) throw Setup("$file has no '$heading' section")
        val to = (from + 1 until lines.size).firstOrNull { lines[it].startsWith("## ") } ?: lines.size
        return lines.subList(from + 1, to).joinToString("\n")
    }

    @Test fun I03_theIncludedConsentTextNamesTheBoundedLiveAudioRouteAndFocusRecord() {
        val included = DiagReport.CONTENT_LINES.joinToString(" ")
        assertTrue("Included names a Live call's audio route and focus record: $included", included.contains("audio route") && included.contains("focus"))
        val excluded = DiagReport.EXCLUDED_LINES.joinToString(" ")
        for (word in listOf("No audio", "what you said", "device names or ids", "error messages")) assertTrue("still excluded: $word", excluded.contains(word))
    }

    @Test fun L01_theEnglishGuideStartsANewConversationTitleFreeAndLetsTheRouterPlaceAndNameIt() {
        val steps = gettingStarted("README.md", "## Getting started")
        assertFalse("the removed manual create-and-alias step is gone: $steps", steps.contains("Create a conversation and give it a voice alias"))
        assertTrue("the + New conversation flow is described: $steps", steps.contains("New conversation") && steps.contains("routing session") && steps.contains("names"))
    }

    @Test fun L01_theKoreanGuideStartsANewConversationTitleFreeAndLetsTheRouterPlaceAndNameIt() {
        val steps = gettingStarted("README.ko.md", "## 시작하기")
        assertFalse("the removed manual create-and-alias step is gone: $steps", steps.contains("대화를 만들고 음성 별칭을 지정합니다"))
        assertTrue("the + New conversation flow is described: $steps", steps.contains("New conversation") && steps.contains("라우팅 세션") && steps.contains("이름"))
    }
}
