package com.rumi.hermesvoice.watch

import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class WatchPublicCueLabPTest {
    @Test
    fun publicCue() = WatchLabJRun(WatchLabReceiptTrial.P).publicCue()
}
