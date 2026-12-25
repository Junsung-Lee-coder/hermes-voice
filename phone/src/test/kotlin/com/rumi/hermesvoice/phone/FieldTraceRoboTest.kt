package com.rumi.hermesvoice.phone

import android.os.SystemClock
import com.google.android.gms.common.api.ApiException
import com.google.android.gms.common.api.Status
import com.rumi.hermesvoice.core.*
import com.rumi.hermesvoice.core.diag.DiagSource
import com.rumi.hermesvoice.core.diag.FieldTrace
import com.rumi.hermesvoice.core.headset.HeadsetPolicy
import com.rumi.hermesvoice.core.settings.AppSettings
import com.rumi.hermesvoice.core.voice.PlaybackCue
import com.rumi.hermesvoice.core.watchlink.*
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

internal fun capturePhoneTrace(block: () -> Unit): List<JSONObject> {
    val folder = kotlin.io.path.createTempDirectory("phone-field").toFile()
    val old = FieldTrace.current
    val trace = FieldTrace(folder, DiagSource.PHONE, SystemClock::elapsedRealtime,
        apiStatus = { (it as? ApiException)?.statusCode })
    FieldTrace.current = trace
    try {
        block()
        trace.close()
        assertTrue(trace.awaitClosed())
        return folder.resolve("trace-0.jsonl").readLines().map { JSONObject(it) }
    } finally {
        FieldTrace.current = old
        trace.close()
        folder.deleteRecursively()
    }
}

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class FieldTraceRoboTest {
    @Test fun realSinkRecordsDeliveryRefusalsTimeoutAndPlayServicesFailure() {
        val trace = capturePhoneTrace {
            runBlocking {
                val registry = WatchAckRegistry()
                val id = "sensitive-turn"
                val transport = object : WatchTransport {
                    override val nodeId = "sensitive-node"
                    override suspend fun sendMessage(path: String, bytes: ByteArray) {}
                    override suspend fun sendChannel(path: String, bytes: ByteArray) {
                        when (val clip = path.substringAfterLast('/').toInt()) {
                            1, 2 -> registry.onPlayedMessage(nodeId, PlayedAck(id, clip, clip == 1,
                                if (clip == 1) "" else "private_headset").encode())
                            4 -> throw ApiException(Status(17, "sensitive-error"))
                        }
                    }
                }
                val sink = WatchPlaybackSink(transport, registry, ackTimeoutMs = { 50L })
                for (clip in 1..4) {
                    val cue = PlaybackCue(id, VoiceOrigin.WATCH, SpokenRole.FINAL, clip, "sensitive-text")
                    val result = runCatching { sink.play(SpokenAudio(byteArrayOf(1, 2, 3), "audio/mpeg"), cue) }
                    if (clip == 1) assertTrue(result.isSuccess) else assertTrue(result.exceptionOrNull() is HermesPlaybackException)
                }
            }
        }
        assertEquals(listOf("clip_offer","ack","clip_offer","ack","clip_offer","ack_timeout","clip_offer","send_failed"),
            trace.map { it.getString("ev") })
        assertTrue(trace[1].getBoolean("ok"))
        assertEquals("private_headset", trace[3].getString("reason"))
        assertEquals(17, trace.last().getInt("api"))
        assertFalse(trace.toString().contains("sensitive"))
    }

    @Test fun headsetAndPrivateStateFollowTheExistingPolicy() = runBlocking {
        val settings = AppSettings(InMemoryKeyValueStore())
        val devices = FakeDevices(listOf(Gear.speaker, Gear.a2dp))
        val hub = PrivateAudioHub(settings, HeadsetPolicy({ settings.useHeadset }, devices), this, {}, {})
        val rows = capturePhoneTrace {
            hub.refresh()
            settings.useHeadset = true
            hub.refresh()
            val receipt = PrivateAudioReceipt(settings.watchSettings().revision, true)
            assertTrue(hub.onReceipt(receipt.toJson().toByteArray()))
            devices.disconnectAll()
            hub.close()
        }
        fun states(name: String) = rows.filter { it.getString("ev") == name }.map { it.getBoolean("value") }
        assertEquals(listOf(false, true), states("use_headset"))
        assertEquals(listOf(false, true, false), states("private_output"))
        assertEquals(listOf(true), states("private_receipt"))
    }
}
