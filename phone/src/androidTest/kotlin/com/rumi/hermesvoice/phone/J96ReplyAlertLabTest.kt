package com.rumi.hermesvoice.phone

import androidx.test.ext.junit.runners.AndroidJUnit4
import com.rumi.hermesvoice.lab.J96Lab
import com.rumi.hermesvoice.lab.exerciseReplyAlerts
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class J96ReplyAlertLabTest {
    @Test fun sessionReplacement() {
        ReplyAlertNotifier.createChannel(J96Lab.context)
        val notifier = ReplyAlertNotifier(J96Lab.context)
        exerciseReplyAlerts(notifier, notifier::cancel, ReplyAlertNotifier.Companion::openIntent,
            R.drawable.ic_stat_voice, watch = false) { notifier.showProactive(it, "Synthetic proactive", true) }
    }
}
