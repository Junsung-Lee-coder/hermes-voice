package com.rumi.hermesvoice.core

import java.io.File
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * R99 (R89-I03): the Korean guide's New conversation step names a conversation and gives it a voice alias only when the routing session
 * creates it, as the English guide already says; placing a message in an existing conversation renames nothing.
 */
class GuideNamingR99Test {
    private class Setup(message: String) : IllegalStateException(message)

    private fun root(): File {
        var dir: File? = File(System.getProperty("user.dir")).absoluteFile
        while (dir != null) {
            if (File(dir, "README.md").isFile && File(dir, "README.ko.md").isFile && File(dir, "settings.gradle.kts").isFile) return dir
            dir = dir.parentFile
        }
        throw Setup("source root with both guides not found above " + System.getProperty("user.dir"))
    }

    private fun step(file: String, heading: String, marker: String): String {
        val lines = File(root(), file).readLines()
        val from = lines.indexOf(heading)
        if (from < 0) throw Setup("$file has no '$heading' section")
        val to = (from + 1 until lines.size).firstOrNull { lines[it].startsWith("## ") } ?: lines.size
        return lines.subList(from + 1, to).firstOrNull { it.contains(marker) } ?: throw Setup("$file has no step with '$marker'")
    }

    @Test fun K01_theKoreanGuideNamesAConversationOnlyWhenTheRouterCreatesIt() {
        val step = step("README.ko.md", "## 시작하기", "New conversation")
        assertTrue("naming and the voice alias apply only to a conversation the router creates: $step", step.contains("새 대화를 만들 때만"))
        assertTrue("the routing session still places the first message: $step", step.contains("라우팅 세션") && step.contains("기존 대화"))
    }

    @Test fun K02_theEnglishGuideKeepsItsMeaning() {
        val step = step("README.md", "## Getting started", "New conversation")
        assertTrue(step, step.contains("puts it in one of your conversations or creates a new one, names it and gives it a voice alias"))
        assertFalse(step, step.contains("Create a conversation and give it a voice alias"))
    }
}
