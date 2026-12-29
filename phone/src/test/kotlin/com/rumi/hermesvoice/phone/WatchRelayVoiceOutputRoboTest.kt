package com.rumi.hermesvoice.phone

import com.rumi.hermesvoice.core.FakeDevices
import com.rumi.hermesvoice.core.Gear
import com.rumi.hermesvoice.core.headset.HeadsetPolicy
import com.rumi.hermesvoice.core.headset.VoiceOutput
import com.rumi.hermesvoice.core.live.WatchLiveWire
import com.rumi.hermesvoice.core.live.WatchRelayAudio
import org.json.JSONObject
import org.junit.*
import org.junit.Assert.*
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.webrtc.AudioTrackSink
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.nio.ByteBuffer
import java.util.concurrent.atomic.AtomicInteger

/** The Phone's "Voice playback device" choice over a Watch call that the Phone relays. The fixture is [WatchPhoneRelayDefaultRoboTest]'s. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class WatchRelayVoiceOutputRoboTest {
    private val w = WatchPhoneRelayDefaultRoboTest()
    private val app get() = w.app
    private val headset = FakeDevices(listOf(Gear.wiredHeadset))

    @Before fun setup() {
        w.setup()
        // "Use headset" stays off: only the playback choice may select the earphones here.
        PhoneApp::class.java.getDeclaredField("headset\$delegate").apply { isAccessible = true }
            .set(app, lazyOf(HeadsetPolicy({ app.settings.useHeadset }, headset) { app.settings.voiceOutput }))
        assertFalse(app.settings.useHeadset)
    }
    @After fun cleanup() = w.cleanup()

    @Suppress("UNCHECKED_CAST")
    private fun <T> of(name: String) = WatchPhoneRelayDefaultRoboTest::class.java.getDeclaredField(name).apply { isAccessible = true }.get(w) as T
    private val packets get() = of<Collection<WatchLiveWire.Packet>>("packets").toList()
    private val providers get() = of<AtomicInteger>("factories").get()
    private val toWatch get() = of<ByteArrayOutputStream>("downlink").toByteArray()
    private fun choose(output: VoiceOutput) { app.settings.voiceOutput = output; app.voiceOutputChanged(); w.settle() }

    /** The Watch asks for a call. The Phone opens its relay, or refuses. */
    private fun ask() {
        w.conversation("alpha")
        app.liveWatch.receive("watch-node", JSONObject().put("v", 1).put("id", "ask").put("op", "start").put("probe", "p").toString().toByteArray())
    }
    private fun relayed() {
        WatchPhoneRelayDefaultRoboTest::class.java.getDeclaredMethod("start", Boolean::class.javaPrimitiveType).apply { isAccessible = true }.invoke(w, true)
        assertTrue("the Phone owns the provider connection", w.await { providers == 1 })
        WatchPhoneRelayDefaultRoboTest::class.java.getDeclaredMethod("incoming", String::class.java, String::class.java).apply { isAccessible = true }.invoke(w, "connected", "")
    }
    /** 40 ms of provider speech at its own 48 kHz. */
    private fun speech() {
        val sink = of<AudioTrackSink?>("remoteSink")
        assertNotNull("provider audio reaches the Phone", sink)
        repeat(4) { sink!!.onData(ByteBuffer.wrap(ByteArray(960) { (it % 101).toByte() }), 16, 48000, 1, 480, 0) }
        w.settle()
    }
    private fun refused(output: VoiceOutput) {
        choose(output); ask(); w.settle(); w.idle(2_000)
        assertTrue("$output opens no relay: ${packets.map { it.op }}", packets.none { it.op == "open" })
        assertEquals("$output starts no provider call", 0, providers)
        assertFalse(app.live.active)
        assertEquals(0, toWatch.size)
    }

    @Test fun watchChosenPlaysTheRelayedCallOnTheWatchAndNoneStopsItAtOnce() {
        choose(VoiceOutput.Watch); relayed()
        assertTrue(w.await { app.live.state.value.ready })
        assertFalse("the Watch speaker is the output", JSONObject(packets.last { it.op == "open" }.body).getBoolean("private"))
        speech()
        assertTrue("compact packets reach the Watch", w.await { toWatch.isNotEmpty() })
        val first = WatchRelayAudio.read(DataInputStream(ByteArrayInputStream(toWatch)), WatchRelayAudio.DOWNLINK)
        assertEquals(WatchRelayAudio.DOWNLINK_RATE, first.sampleRate)
        assertTrue("speech, not silence", first.pcm.any { it != 0.toByte() })
        choose(VoiceOutput.None)
        assertTrue("the call ends", w.await { !app.live.active })
        val sent = toWatch.size
        speech()
        assertEquals("nothing more reaches the Watch", sent, toWatch.size)
    }

    @Test fun earphonesChosenKeepsARelayedCallOffTheWatchSpeakerEvenAfterTheyAreLost() {
        choose(VoiceOutput.Headset); relayed()
        assertTrue("the Watch is told to stay silent", JSONObject(packets.last { it.op == "open" }.body).getBoolean("private"))
        assertTrue(w.await { of<AudioTrackSink?>("remoteSink") != null })
        speech()
        assertEquals("no speech for the Watch speaker", 0, toWatch.size)
        headset.disconnectAll(); app.liveWatch.privateChanged(); w.settle()
        speech()
        assertEquals("losing the earphones does not move it to the Watch", 0, toWatch.size)
    }

    @Test fun earphonesChosenWithNoneConnectedStartsNoRelay() { headset.disconnectAll(); refused(VoiceOutput.Headset) }
    @Test fun phoneChosenStartsNoRelay() = refused(VoiceOutput.Phone)
    @Test fun noneChosenStartsNoRelay() = refused(VoiceOutput.None)
}
