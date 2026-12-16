package com.rumi.hermesvoice.phone

import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * R146 F5 narrow static acceptance substitute (see out/f5-static-substitute.md): the borrower-visible publication order inside the
 * actual bound LiveAudioRoute.focusChanged. No runtime seam exists between its two volatile stores, so the pre-edit interleaving cannot
 * be observed deterministically without changing production; this reads the source under test instead. Runtime controls stay in the
 * Phase-A B01/B02/C03/C04, R56 R08 and R146 F5_01/F5_02/F5_03/F6_02 nodes.
 */
class LiveAudioRouteFocusOrderR146Test {
    private class Setup(message: String) : IllegalStateException(message)
    private val source: String by lazy {
        val root = generateSequence(File(System.getProperty("user.dir")).absoluteFile) { it.parentFile }.firstOrNull { File(it, "settings.gradle.kts").isFile }
            ?: throw Setup("source root not found above " + System.getProperty("user.dir"))
        File(root, "phone/src/main/kotlin/com/rumi/hermesvoice/phone/live/LiveAudioRoute.kt").readText()
    }
    /** The brace-balanced body of `private fun [name](`. */
    private fun body(name: String): String {
        val start = source.indexOf("private fun $name(")
        if (start < 0) throw Setup("LiveAudioRoute.$name not found")
        val open = source.indexOf('{', start); var depth = 0
        for (i in open until source.length) {
            when (source[i]) { '{' -> depth++; '}' -> { depth--; if (depth == 0) return source.substring(open, i + 1) } }
        }
        throw Setup("unbalanced LiveAudioRoute.$name")
    }
    /** The offset of the first statement line containing [store], and that whole line (its guard). */
    private fun store(body: String, store: String): Pair<Int, String> {
        val at = body.indexOf(store); if (at < 0) throw Setup("focusChanged no longer contains `$store`; re-derive this substitute")
        val line = body.substring(body.lastIndexOf('\n', at) + 1, body.indexOf('\n', at).let { if (it < 0) body.length else it })
        return at to line
    }

    @Test fun F5_S01_aTemporaryLossPublishesPausedBeforeItClearsHeldAndBothBeforeItsObserver() {
        val b = body("focusChanged")
        val (paused, pausedLine) = store(b, "focusPaused = true")
        val (held, _) = store(b, "focusHeld = false")
        val (observer, _) = store(b, "focusObserver?.invoke(false)")
        if (!pausedLine.contains("temporary")) throw Setup("the paused store is no longer the temporary-loss branch: $pausedLine")
        assertTrue("R146 F5: a -2/-3 loss must publish focusPaused=true before focusHeld=false (a borrower reads held() then paused())", paused < held)
        assertTrue("both stores precede the controller's pause observer", paused < observer && held < observer)
    }

    @Test fun F5_S02_gainStillPublishesHeldBeforeClearingPausedAndPermanentLossStillEndsTheCall() {
        val b = body("focusChanged")
        val (heldTrue, _) = store(b, "focusHeld = true")
        val (pausedFalse, _) = store(b, "focusPaused = false")
        val lostAt = b.indexOf("lost()"); if (lostAt < 0) throw Setup("focusChanged no longer reports a permanent loss")
        assertTrue("a gain publishes held before it clears paused", b.indexOf("focusHeld = true; focusPaused = false") >= 0 || heldTrue < b.lastIndexOf("focusPaused = false"))
        assertTrue("a permanent -1 still clears paused and calls lost()", pausedFalse >= 0 && b.contains("if (loss && acting) lost()"))
    }
}
