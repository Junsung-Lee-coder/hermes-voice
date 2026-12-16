package com.rumi.hermesvoice.phone

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/** The Android callback branches have no device-free pre-v49 diagnostic seam. Check their production wiring. */
class LiveFailureWiringR49Test {
    private fun source(name: String): String {
        val root = generateSequence(File(System.getProperty("user.dir")).absoluteFile) { it.parentFile }
            .first { File(it, "settings.gradle.kts").isFile }
        return File(root, "phone/src/main/kotlin/com/rumi/hermesvoice/phone/live/$name.kt").readText()
    }

    @Test fun providerRejectionAndLocalCatalogueSendRefusalHaveSeparateTerminalSubstages() {
        val controller = source("PhoneLiveVoiceController")
        val failure = controller.substringAfter("LiveEvent.Failure ->").substringBefore("null -> Unit")
        val settle = controller.substringAfter("private fun settle(").substringBefore("private fun openRoute(")
        assertTrue("provider errors must end with the provider substage", failure.contains("LiveFailureStage.PROVIDER_ERROR"))
        assertTrue("verified catalogue sends refused locally must end with their own substage", settle.contains("LiveFailureStage.CATALOG_SEND_REFUSED"))
        assertTrue("use a separate Android tag for the terminal substage", controller.contains("tag: String = PHONE_LIVE_DIAGNOSTICS_TAG"))
    }

    @Test fun bothWatchMediaPathsAttributeSequenceQueueTransportAndRemoteTermination() {
        for (name in listOf("WatchDirectLiveTransport", "WatchLiveTransport")) {
            val source = source(name)
            for (stage in listOf("WATCH_SEQUENCE", "WATCH_CONTROL_QUEUE", "WATCH_CONTROL_TRANSPORT", "WATCH_REFUSED", "WATCH_END")) {
                assertTrue("$name must identify $stage at its failure producer", source.contains("LiveFailureStage.$stage"))
            }
            assertTrue("$name must pass its substage through to the owning call", source.contains("app.live.endFailure(message, substage)"))
        }
    }

    @Test fun startupAndFirstNonblankOutputUseTheSeparateTagWithoutChangingTheLegacyEndLine() {
        val controller = source("PhoneLiveVoiceController")
        val connect = controller.substringAfter("private fun connectMedia(").substringBefore("private fun catalogueUnavailable(")
        assertTrue("record serialized startup metadata before media can deliver events",
            connect.indexOf("observeStartup(if (origin == VoiceOrigin.WATCH) LiveMediaPath.WATCH_RELAY else LiveMediaPath.PHONE, known != null, startup)") in
                0 until connect.indexOf("t.connect(history, profile)"))
        assertTrue(connect.contains("liveDiagnostic(it + offerStats)"))
        val transcript = controller.substringAfter("is LiveEvent.Transcript ->").substringBefore("is LiveEvent.Confirmation")
        assertTrue("sample output admission at the accepted nonblank delta", transcript.contains("callDiagnostics.firstOutput("))
        assertTrue(controller.contains("Log.i(PHONE_LIVE_TAG, \"media ended kind=\$meant started=\${mutable.value.started}\")"))
        assertFalse(transcript.contains("Log.i(PHONE_LIVE_TAG"))
    }
}
