package com.rumi.hermesvoice.watch

import androidx.test.ext.junit.runners.AndroidJUnit4
import com.rumi.hermesvoice.lab.J96Lab
import com.rumi.hermesvoice.lab.exerciseReplyAlerts
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class J96WatchReplyAlertLabTest {
    @Test fun sessionReplacement() {
        WatchReplyAlertNotifier.createChannel(J96Lab.context)
        val notifier = WatchReplyAlertNotifier(J96Lab.context)
        exerciseReplyAlerts(notifier, notifier::cancel, WatchReplyAlertNotifier.Companion::openIntent,
            R.drawable.ic_stat_voice, watch = true) { notifier.showProactive(it, "Synthetic proactive", true) }
    }
}
