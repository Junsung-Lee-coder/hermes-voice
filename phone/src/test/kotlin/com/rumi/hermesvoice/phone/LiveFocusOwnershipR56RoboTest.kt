package com.rumi.hermesvoice.phone

import android.Manifest
import android.content.Intent
import android.media.*
import android.os.Handler
import android.os.Looper
import androidx.core.app.ServiceCompat
import com.rumi.hermesvoice.core.diag.DiagEvent
import com.rumi.hermesvoice.core.headset.*
import com.rumi.hermesvoice.core.live.*
import com.rumi.hermesvoice.phone.live.*
import io.mockk.*
import org.json.JSONObject
import org.junit.*
import org.junit.Assert.*
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.nio.ByteBuffer
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger

/**
 * Test-only model of the platform audio focus stack (frameworks/base MediaFocusControl and FocusRequester), limited to what these
 * calls reach. A client is the requesting AudioManager plus the request's listener (AudioManager.getIdForAudioFocusListener), so two
 * listeners of ONE app are two clients. A grant first removes the requester's own earlier entry without telling it, then gives every
 * other entry focusLossForGainRequest(gain) whenever that changes its loss (GAIN: LOSS, which also removes it; GAIN_TRANSIENT or
 * GAIN_TRANSIENT_EXCLUSIVE: LOSS_TRANSIENT unless already LOSS; GAIN_TRANSIENT_MAY_DUCK: LOSS_TRANSIENT_CAN_DUCK unless already a
 * stronger loss). The same top client asking again for the same gain is granted with no change. Abandoning the top gives
 * AUDIOFOCUS_GAIN to the new top; abandoning any other entry tells nobody. A refusal (canReassignAudioFocus false, as during a phone
 * call) grants and changes nothing. Changes reach a listener asynchronously on its request's handler. Not modelled: framework-side
 * ducking without a callback, delayed gain, focus followers or policies, exclusive locks. The log keeps platform order:
 * "request WHO GAIN granted|failed", "change WHO CODE" (the server-side handleLoss/handleGain), "abandon WHO".
 */
class R56FocusArbiter {
    class Client(val key: Any, val who: String, val gain: Int, val listener: AudioManager.OnAudioFocusChangeListener?, val handler: Handler, var loss: Int = 0)
    val stack = ArrayList<Client>()
    val log = CopyOnWriteArrayList<String>()
    /** Every client that was ever granted, oldest first (a listener stays reachable after it left the stack). */
    val granted = CopyOnWriteArrayList<Client>()
    var refuse: (AudioFocusRequest) -> Boolean = { false }
    private val foreign = java.util.Collections.newSetFromMap(java.util.IdentityHashMap<AudioFocusRequest, Boolean>())
    private val anonymous = Any()
    private fun hidden(r: AudioFocusRequest, name: String): Any? =
        runCatching { AudioFocusRequest::class.java.getDeclaredMethod(name).apply { isAccessible = true }.invoke(r) }.getOrNull()
    fun listenerOf(r: AudioFocusRequest) = hidden(r, "getOnAudioFocusChangeListener") as? AudioManager.OnAudioFocusChangeListener
    private fun handlerOf(r: AudioFocusRequest) = (hidden(r, "getOnAudioFocusChangeListenerHandler") as? Handler) ?: Handler(Looper.getMainLooper())
    fun who(r: AudioFocusRequest): String = if (r in foreign) "foreign" else when (r.audioAttributes.usage) {
        AudioAttributes.USAGE_VOICE_COMMUNICATION -> "route"
        AudioAttributes.USAGE_MEDIA -> "output"
        else -> "usage" + r.audioAttributes.usage
    }
    fun lossFor(gain: Int, current: Int): Int = when (gain) {
        AudioManager.AUDIOFOCUS_GAIN -> AudioManager.AUDIOFOCUS_LOSS
        AudioManager.AUDIOFOCUS_GAIN_TRANSIENT, AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_EXCLUSIVE ->
            if (current == AudioManager.AUDIOFOCUS_LOSS) AudioManager.AUDIOFOCUS_LOSS else AudioManager.AUDIOFOCUS_LOSS_TRANSIENT
        AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK ->
            if (current == AudioManager.AUDIOFOCUS_LOSS || current == AudioManager.AUDIOFOCUS_LOSS_TRANSIENT) current else AudioManager.AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK
        else -> current
    }
    private fun change(c: Client, code: Int) {
        log += "change ${c.who} $code"
        val l = c.listener ?: return
        c.handler.post { l.onAudioFocusChange(code) }
    }
    @Synchronized fun request(r: AudioFocusRequest): Int {
        val listener = listenerOf(r)
        val key: Any = listener ?: anonymous
        val who = who(r)
        if (refuse(r)) { log += "request $who ${r.focusGain} failed"; return AudioManager.AUDIOFOCUS_REQUEST_FAILED }
        log += "request $who ${r.focusGain} granted"
        val top = stack.lastOrNull()
        if (top != null && top.key === key && top.gain == r.focusGain) return AudioManager.AUDIOFOCUS_REQUEST_GRANTED
        stack.removeAll { it.key === key }
        val definitive = ArrayList<Client>()
        for (c in stack) {
            val loss = lossFor(r.focusGain, c.loss)
            if (loss != c.loss) { c.loss = loss; change(c, loss) }
            if (loss == AudioManager.AUDIOFOCUS_LOSS) definitive += c
        }
        stack.removeAll(definitive)
        val client = Client(key, who, r.focusGain, listener, handlerOf(r))
        stack += client; granted += client
        return AudioManager.AUDIOFOCUS_REQUEST_GRANTED
    }
    @Synchronized fun abandon(r: AudioFocusRequest): Int {
        val key: Any = listenerOf(r) ?: anonymous
        log += "abandon ${who(r)}"
        val wasTop = stack.lastOrNull()?.key === key
        stack.removeAll { it.key === key }
        if (wasTop) stack.lastOrNull()?.let { it.loss = 0; change(it, AudioManager.AUDIOFOCUS_GAIN) }
        return AudioManager.AUDIOFOCUS_REQUEST_GRANTED
    }
    /** Another app's request: a distinct client that reaches only the shared focus stack, never this app's AudioManager. */
    fun foreign(gain: Int, heard: MutableList<Int> = CopyOnWriteArrayList()): AudioFocusRequest {
        val r = AudioFocusRequest.Builder(gain)
            .setAudioAttributes(AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA).setContentType(AudioAttributes.CONTENT_TYPE_MUSIC).build())
            .setOnAudioFocusChangeListener({ heard.add(it) }, Handler(Looper.getMainLooper())).build()
        foreign.add(r)
        request(r)
        return r
    }
    fun requests() = log.filter { it.startsWith("request ") }
    fun abandons() = log.filter { it.startsWith("abandon ") }
    fun changes(who: String) = log.filter { it.startsWith("change $who ") }
    fun lastListener(who: String) = granted.lastOrNull { it.who == who }?.listener
}

/**
 * R56: Phone-origin Live private output plays under the call's own route focus. Reproduced through the real public route ->
 * transport -> first decoded PCM seam: the actual controller opens the actual LiveAudioRoute, the actual PhoneDeviceLiveTransport
 * and WebRTC adapter deliver a decoded frame to the actual PhonePrivateLivePcm. Only Android/OS/provider leaves are synthetic: the
 * focus stack ([R56FocusArbiter]), AudioRecord/AudioTrack natives, devices and the WebRTC natives of the existing relay fixture.
 * The typed audio attribution is read only through the existing diagnostics ring, its retained journal and its export.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class LiveFocusOwnershipR56RoboTest {
    private lateinit var w: WatchPhoneRelayDefaultRoboTest
    private lateinit var audio: AudioManager
    private lateinit var record: AudioRecord
    private lateinit var track: AudioTrack
    private lateinit var out: AudioDeviceInfo
    private lateinit var source: AudioDeviceInfo
    private lateinit var comm: AudioDeviceInfo
    private lateinit var speaker: AudioDeviceInfo
    private val arbiter = R56FocusArbiter()
    @Volatile private var headsetOutputs = listOf<AudioEndpoint>()
    private val deviceCallbacks = CopyOnWriteArrayList<AudioDeviceCallback>()
    @Volatile private var routing: AudioRouting.OnRoutingChangedListener? = null
    @Volatile private var routed: AudioDeviceInfo? = null
    private val builds = AtomicInteger()
    private val played = AtomicInteger()
    private val releases = AtomicInteger()
    private val starts = AtomicInteger()
    private val pcm = ByteArray(960) { ((it % 89) + 1).toByte() }

    private fun endpoint(id: Int, type: Int, input: Boolean, address: String = "earbud"): AudioDeviceInfo {
        val d = mockk<AudioDeviceInfo>(); every { d.id } returns id; every { d.type } returns type
        every { d.address } returns address; every { d.isSource } returns input; every { d.isSink } returns !input
        every { d.productName } returns "synthetic"; return d
    }
    /** R144: the endpoint inspected INSIDE a MockK matcher must not itself be a mock.
     * Reuse R10CommunicationEndpointTest's real SDK34 handle recipe; the assertion and the
     * frozen Phase-A bytes stay intact, including exact device-id verification. */
    private fun communicationEndpoint(): AudioDeviceInfo {
        val info = org.robolectric.shadows.AudioDeviceInfoBuilder.newBuilder().setType(AudioDeviceInfo.TYPE_BLUETOOTH_SCO).build()
        val port = org.robolectric.util.ReflectionHelpers.getField<Any>(info, "mPort")
        val handle = org.robolectric.util.ReflectionHelpers.getField<Any>(port, "mHandle")
        org.robolectric.util.ReflectionHelpers.setField(handle, "mId", 903)
        org.robolectric.util.ReflectionHelpers.setField(port, "mRole", 2)
        org.robolectric.util.ReflectionHelpers.setField(port, "mAddress", "earbud")
        check(info.id == 903 && info.isSink && info.type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO)
        return info
    }

    @Before fun setup() {
        w = WatchPhoneRelayDefaultRoboTest(); w.setup()
        shadowOf(w.app).grantPermissions(Manifest.permission.RECORD_AUDIO, Manifest.permission.BLUETOOTH_CONNECT)
        audio = w.app.getSystemService(AudioManager::class.java); mockkObject(audio)
        out = endpoint(901, AudioDeviceInfo.TYPE_BLUETOOTH_A2DP, false)
        source = endpoint(902, AudioDeviceInfo.TYPE_BLUETOOTH_SCO, true)
        comm = communicationEndpoint()
        speaker = endpoint(2002, AudioDeviceInfo.TYPE_BUILTIN_SPEAKER, false, "")
        headsetOutputs = listOf(AudioEndpoint(out.id, out.type, out.address))
        every { audio.getDevices(AudioManager.GET_DEVICES_INPUTS) } answers { arrayOf(source) }
        every { audio.getDevices(AudioManager.GET_DEVICES_OUTPUTS) } answers { if (headsetOutputs.isEmpty()) arrayOf(speaker) else arrayOf(out, comm, speaker) }
        every { audio.availableCommunicationDevices } returns listOf(comm)
        every { audio.setCommunicationDevice(any()) } returns true
        every { audio.communicationDevice } returns comm
        every { audio.mode } returns AudioManager.MODE_NORMAL; every { audio.mode = any() } just Runs
        every { audio.requestAudioFocus(any<AudioFocusRequest>()) } answers { arbiter.request(firstArg()) }
        every { audio.abandonAudioFocusRequest(any()) } answers { arbiter.abandon(firstArg()) }
        every { audio.registerAudioDeviceCallback(any(), any()) } answers { deviceCallbacks += firstArg<AudioDeviceCallback>(); Unit }
        every { audio.unregisterAudioDeviceCallback(any()) } answers { deviceCallbacks.remove(firstArg<AudioDeviceCallback>()); Unit }
        val devices = object : HeadsetDevices {
            override fun outputs() = headsetOutputs
            override fun inputs() = audio.getDevices(AudioManager.GET_DEVICES_INPUTS).map { AudioEndpoint(it.id, it.type, it.address) }
            override fun watch(onChange: () -> Unit) = AutoCloseable {}
        }
        w.app.settings.useHeadset = true
        PhoneApp::class.java.getDeclaredField("headset\$delegate").apply { isAccessible = true }.set(w.app, lazyOf(HeadsetPolicy({ w.app.settings.useHeadset }, devices)))
        Class.forName("android.media.AudioRecord"); mockkStatic(AudioRecord::class)
        every { AudioRecord.getMinBufferSize(any(), any(), any()) } returns 1920
        mockkConstructor(AudioRecord.Builder::class); record = mockk(relaxed = true)
        every { anyConstructed<AudioRecord.Builder>().setAudioSource(any()) } answers { self as AudioRecord.Builder }
        every { anyConstructed<AudioRecord.Builder>().setAudioFormat(any()) } answers { self as AudioRecord.Builder }
        every { anyConstructed<AudioRecord.Builder>().setBufferSizeInBytes(any()) } answers { self as AudioRecord.Builder }
        every { anyConstructed<AudioRecord.Builder>().build() } returns record
        every { record.state } returns AudioRecord.STATE_INITIALIZED; every { record.recordingState } returns AudioRecord.RECORDSTATE_RECORDING
        every { record.setPreferredDevice(any()) } returns true; every { record.routedDevice } answers { source }
        every { record.startRecording() } answers { starts.incrementAndGet(); Unit }
        every { record.read(any<ByteArray>(), any(), any(), any()) } answers { thirdArg<Int>() }
        Class.forName("android.media.AudioTrack"); mockkStatic(AudioTrack::class)
        every { AudioTrack.getMinBufferSize(any(), any(), any()) } returns 1920
        mockkConstructor(AudioTrack.Builder::class); track = mockk(relaxed = true)
        every { anyConstructed<AudioTrack.Builder>().setAudioAttributes(any()) } answers { self as AudioTrack.Builder }
        every { anyConstructed<AudioTrack.Builder>().setAudioFormat(any()) } answers { self as AudioTrack.Builder }
        every { anyConstructed<AudioTrack.Builder>().setTransferMode(any()) } answers { self as AudioTrack.Builder }
        every { anyConstructed<AudioTrack.Builder>().setBufferSizeInBytes(any()) } answers { self as AudioTrack.Builder }
        every { anyConstructed<AudioTrack.Builder>().build() } answers { builds.incrementAndGet(); track }
        routed = comm
        every { track.routedDevice } answers { routed }
        every { track.setPreferredDevice(any()) } returns true
        every { track.write(any<ByteArray>(), any(), any(), any()) } answers {
            if (firstArg<ByteArray>().any { it != 0.toByte() }) played.incrementAndGet(); thirdArg<Int>()
        }
        every { track.addOnRoutingChangedListener(any<AudioRouting.OnRoutingChangedListener>(), any()) } answers { routing = firstArg(); Unit }
        every { track.release() } answers { releases.incrementAndGet(); Unit }
        mockkStatic(ServiceCompat::class); every { ServiceCompat.startForeground(any(), any(), any(), any()) } just Runs
        every { ServiceCompat.stopForeground(any(), any()) } just Runs
    }

    @After fun cleanup() { w.app.live.end(); w.cleanup() }

    private fun sink() = w.javaClass.getDeclaredField("remoteSink").apply { isAccessible = true }.get(w) as org.webrtc.AudioTrackSink
    /** One 10 ms decoded provider frame through the real WebRTC remote sink, then the main looper runs. */
    private fun frame() { sink().onData(ByteBuffer.wrap(pcm), 16, 48000, 1, 480, 0); w.settle() }
    private fun phoneCall() {
        w.app.settings.saveWatchSettings(w.app.settings.watchSettings().copy(phoneLiveEnabled = true))
        w.conversation("phone-alpha"); assertTrue(w.app.live.start())
        assertTrue("the provider started over the confirmed private route", w.await { w.app.live.state.value.started })
        assertEquals("only the probe before input demand", 1, starts.get())
        val callback = w.javaClass.getDeclaredField("inputCallback").apply { isAccessible = true }.get(w) as org.webrtc.audio.JavaAudioDeviceModule.AudioBufferCallback
        val buffer = ByteBuffer.allocateDirect(960)
        callback.onBuffer(buffer, AudioFormat.ENCODING_PCM_16BIT, 1, 48000, 0, 0)
        assertTrue("the verified headset capture reopened", w.await { starts.get() == 2 && w.app.live.state.value.inputActive })
    }
    private val route1 = "request route ${AudioManager.AUDIOFOCUS_GAIN_TRANSIENT} granted"
    private fun status() = w.app.live.state.value.status
    private fun noSpeaker() { verify(exactly = 0) { audio.isSpeakerphoneOn = true } }

    // ---- typed audio attribution, read only through the existing diagnostics ring, journal and export ----
    private fun audioRecords() = w.app.diagnostics.log.snapshot().filter { it.code.wire.startsWith("live_audio_") }
    private fun shape(e: DiagEvent) = e.code.wire.removePrefix("live_audio_") + ":" + e.n + (e.status?.let { ":$it" } ?: "") +
        (e.fail?.let { ":" + it.wire } ?: "") + "@" + e.stage?.wire
    private fun shapes() = audioRecords().map(::shape)
    private fun journalQuiet(): Boolean {
        val journal = w.app.diagnostics.journal
        fun pending(name: String) = (com.rumi.hermesvoice.core.diag.DiagJournal::class.java.getDeclaredField(name).apply { isAccessible = true }.get(journal) as java.util.concurrent.atomic.AtomicBoolean).get()
        return !pending("scheduled") && !pending("urgent")
    }
    private fun journalFile() = java.io.File(java.io.File(w.app.noBackupFilesDir, "diag-journal"), "hv-diag-journal.json")
    private fun persisted() = journalFile().takeIf { it.isFile }?.let { runCatching { it.readText() }.getOrDefault("") }.orEmpty()

    @Test fun F00_theFocusModelReplaysTheRetainedSameAppNativeOrderAndAndroidLossRules() {
        val heard = HashMap<String, MutableList<Int>>()
        fun req(usage: Int, gain: Int, name: String) = AudioFocusRequest.Builder(gain).setAudioAttributes(AudioAttributes.Builder().setUsage(usage).build())
            .setOnAudioFocusChangeListener({ heard.getOrPut(name) { mutableListOf() }.add(it) }, Handler(Looper.getMainLooper())).build()
        val a = req(AudioAttributes.USAGE_VOICE_COMMUNICATION, AudioManager.AUDIOFOCUS_GAIN_TRANSIENT, "a")
        val b = req(AudioAttributes.USAGE_MEDIA, AudioManager.AUDIOFOCUS_GAIN_TRANSIENT, "b")
        assertNotNull("the request's own listener is readable (client identity)", arbiter.listenerOf(a))
        assertEquals(AudioManager.AUDIOFOCUS_REQUEST_GRANTED, arbiter.request(a)); assertEquals(AudioManager.AUDIOFOCUS_REQUEST_GRANTED, arbiter.request(b)); w.settle()
        assertEquals("a second client of the same app takes the first one's focus", listOf(-2), heard["a"]); assertNull(heard["b"])
        assertEquals(AudioManager.AUDIOFOCUS_REQUEST_GRANTED, arbiter.request(b)); w.settle()
        assertEquals("the same top client asking again changes nothing", listOf(-2), heard["a"])
        arbiter.abandon(b); w.settle(); assertEquals("the new top regains", listOf(-2, 1), heard["a"])
        arbiter.abandon(a)
        assertEquals("the retained device order 09:42:54.392 .. 59.917", listOf("request route 2 granted", "request output 2 granted", "change route -2",
            "request output 2 granted", "abandon output", "change route 1", "abandon route"), arbiter.log.toList())
        val c = req(AudioAttributes.USAGE_MEDIA, AudioManager.AUDIOFOCUS_GAIN_TRANSIENT, "c"); arbiter.request(c)
        val d = req(AudioAttributes.USAGE_GAME, AudioManager.AUDIOFOCUS_GAIN, "d"); arbiter.request(d); w.settle()
        assertEquals("a permanent gain is a permanent loss", listOf(-1), heard["c"]); assertEquals("and leaves the stack", 1, arbiter.stack.size)
        arbiter.abandon(d); w.settle(); assertEquals("nobody regains after a permanent loss", listOf(-1), heard["c"])
        val e = req(AudioAttributes.USAGE_MEDIA, AudioManager.AUDIOFOCUS_GAIN_TRANSIENT, "e"); arbiter.request(e)
        arbiter.request(req(AudioAttributes.USAGE_ASSISTANT, AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK, "f")); w.settle()
        assertEquals("a may-duck request is a can-duck loss", listOf(-3), heard["e"])
        arbiter.refuse = { true }
        assertEquals(AudioManager.AUDIOFOCUS_REQUEST_FAILED, arbiter.request(req(AudioAttributes.USAGE_GAME, AudioManager.AUDIOFOCUS_GAIN, "g"))); w.settle()
        assertEquals("a refusal changes nobody", listOf(-3), heard["e"]); assertNull(heard["g"])
    }

    @Test fun R01_theFirstDecodedPhoneFrameSharesTheCallsRouteFocusSoItsOwnAppNeverTakesItAway() {
        phoneCall()
        assertEquals("the route owns this call's one focus", listOf(route1), arbiter.requests())
        frame()
        assertEquals("the decoded frame played on the confirmed private sink", 1, played.get())
        assertEquals("no second focus client of this app", listOf(route1), arbiter.requests())
        assertTrue("no loss reached the route", arbiter.changes("route").isEmpty())
        assertTrue(status(), w.app.live.active); assertFalse(status(), status().contains("focus lost"))
        frame(); assertEquals("playback goes on", 2, played.get()); assertEquals("one private sink", 1, builds.get())
        noSpeaker()
    }

    @Test fun R02_hangUpGivesBackOnlyTheRouteFocusOnceAndThePrivateOutputAbandonsNothing() {
        phoneCall(); frame()
        w.app.live.end(); w.settle()
        assertEquals(listOf("abandon route"), arbiter.abandons()); assertTrue(arbiter.stack.isEmpty())
        assertEquals("the private sink was released", 1, releases.get())
        w.app.live.end(); w.settle(); assertEquals("a repeated end gives back nothing more", listOf("abandon route"), arbiter.abandons())
        assertEquals(listOf(route1), arbiter.requests())
    }

    @Test fun R03_aForeignFocusRequestAfterTheFirstFrameStillEndsSilentlyWithTheRouteFocusWordsAndNoSpeaker() {
        phoneCall(); frame(); assertTrue("the call is up after its first frame", w.app.live.active)
        // R144: terminal attribution remains strict for permanent loss; transient pause/resume is covered separately.
        arbiter.foreign(AudioManager.AUDIOFOCUS_GAIN); w.settle()
        assertEquals(listOf("change route -1"), arbiter.changes("route"))
        assertTrue(w.await { !w.app.live.active })
        assertTrue(status(), status().startsWith("Live audio route/focus lost; no speaker fallback")); assertTrue(w.app.live.state.value.endFailed)
        assertEquals(1, releases.get())
        val before = played.get(); sink().onData(ByteBuffer.wrap(pcm), 16, 48000, 1, 480, 0); w.settle()
        assertEquals("nothing plays after the loss", before, played.get()); assertEquals(1, builds.get())
        assertEquals(listOf("abandon route"), arbiter.abandons()); noSpeaker()
    }

    @Test fun R04_aForeignFocusRequestBeforeAnyFrameEndsTheCallAndALateFrameOpensNoOutputOrFocus() {
        phoneCall()
        arbiter.foreign(AudioManager.AUDIOFOCUS_GAIN); w.settle()
        assertTrue(w.await { !w.app.live.active }); assertTrue(status(), status().startsWith("Live audio route/focus lost; no speaker fallback"))
        sink().onData(ByteBuffer.wrap(pcm), 16, 48000, 1, 480, 0); w.settle()
        assertEquals(0, builds.get()); assertEquals(0, played.get())
        assertEquals(listOf(route1, "request foreign 1 granted"), arbiter.requests()); assertEquals(listOf("abandon route"), arbiter.abandons()); noSpeaker()
    }

    @Test fun R05_aRefusedRouteFocusIsStillTheRouteUnavailableSetupEndWithNoOutputCaptureOrAbandon() {
        arbiter.refuse = { it.audioAttributes.usage == AudioAttributes.USAGE_VOICE_COMMUNICATION }
        w.app.settings.saveWatchSettings(w.app.settings.watchSettings().copy(phoneLiveEnabled = true))
        w.conversation("phone-alpha"); assertTrue(w.app.live.start())
        assertTrue(w.await { !w.app.live.active }); assertTrue(status(), status().startsWith("Live audio route unavailable"))
        assertEquals(listOf("request route 2 failed"), arbiter.requests()); assertTrue(arbiter.abandons().isEmpty())
        assertEquals(0, builds.get()); assertEquals(0, starts.get())
        val setup = w.app.diagnostics.log.snapshot().filter { it.code.wire == "live_setup_failed" }
        assertEquals(1, setup.size); assertEquals("live_route", setup.single().stage?.wire)
    }

    @Test fun R06_becomingNoisyPausesPrivatePcmThenResumesTheStillVerifiedRoute() {
        phoneCall(); frame(); assertTrue("the call is up after its first frame", w.app.live.active)
        assertEquals(1, played.get())
        w.app.sendBroadcast(Intent(AudioManager.ACTION_AUDIO_BECOMING_NOISY))
        shadowOf(Looper.getMainLooper()).idle()
        assertTrue(w.app.live.active); assertTrue(w.app.live.state.value.focusPaused)
        assertEquals(1, releases.get())
        assertEquals(listOf(route1), arbiter.requests()); assertTrue(arbiter.abandons().isEmpty())

        frame()
        assertTrue(w.app.live.active); assertTrue(w.app.live.state.value.focusPaused)
        verify(exactly = 1) { track.write(any<ByteArray>(), any(), any(), AudioTrack.WRITE_NON_BLOCKING) }

        w.idle(LiveRouteRecovery.CONVERGENCE_WAIT_MS)
        assertTrue(w.app.live.active); assertFalse(w.app.live.state.value.focusPaused)
        frame()
        assertEquals(2, played.get()); noSpeaker()
    }

    @Test fun R07_theSinkRoutedElsewhereDuringPlaybackFailsClosedAndIsNeverRepinned() {
        phoneCall(); frame(); assertTrue("the call is up after its first frame", w.app.live.active); assertNotNull(routing)
        routed = speaker; routing!!.onRoutingChanged(track); w.settle()
        assertTrue(w.await { !w.app.live.active }); assertTrue(status(), status().contains("route lost"))
        assertEquals(listOf("stage=PHONE_MEDIA reason=OUTPUT_ROUTING"),
            org.robolectric.shadows.ShadowLog.getLogsForTag(PHONE_LIVE_DIAGNOSTICS_TAG).map { it.msg }.filter { it.startsWith("stage=PHONE_MEDIA ") })
        assertEquals(1, played.get()); verify(exactly = 1) { track.setPreferredDevice(any()) }
        assertEquals(listOf(route1), arbiter.requests()); assertEquals(listOf("abandon route"), arbiter.abandons()); noSpeaker()
    }

    @Test fun R08_theHeadsetRemovedDuringPlaybackFailsClosedThroughTheRealDeviceCallbacks() {
        phoneCall(); frame(); assertTrue("the call is up after its first frame", w.app.live.active)
        headsetOutputs = emptyList(); routed = speaker
        deviceCallbacks.toList().forEach { it.onAudioDevicesRemoved(arrayOf(comm, out)) }; w.settle()
        assertTrue(w.await { !w.app.live.active }); assertTrue(w.app.live.state.value.endFailed)
        assertEquals(listOf(route1), arbiter.requests()); assertEquals(listOf("abandon route"), arbiter.abandons()); noSpeaker()
    }

    @Test fun appearance_phonePrivatePcmKeepsWritingToAWhenPolicyPrefersB() {
        phoneCall(); frame(); assertEquals(1, played.get())
        val other = endpoint(904, AudioDeviceInfo.TYPE_BLE_HEADSET, false, "other-earbud")
        val otherOutput = AudioEndpoint(other.id, other.type, other.address)
        headsetOutputs = headsetOutputs + otherOutput
        every { audio.getDevices(AudioManager.GET_DEVICES_OUTPUTS) } returns arrayOf(out, comm, other, speaker)
        assertEquals(otherOutput, w.app.headset.output())
        deviceCallbacks.toList().forEach { it.onAudioDevicesAdded(arrayOf(other)) }
        frame()
        assertTrue(w.app.live.active); assertFalse(w.app.live.state.value.focusPaused)
        assertEquals(2, played.get()); assertEquals(1, builds.get()); assertEquals(0, releases.get())
        verify(exactly = 1) { track.setPreferredDevice(comm) }
        verify(exactly = 1) { track.setPreferredDevice(any()) }
        noSpeaker()
    }

    @Test fun existingEnd_removingAWhileBIsPresentStopsPrivatePcmWithoutSwitching() {
        phoneCall(); frame(); assertEquals(1, played.get())
        val other = endpoint(904, AudioDeviceInfo.TYPE_BLE_HEADSET, false, "other-earbud")
        val otherOutput = AudioEndpoint(other.id, other.type, other.address)
        headsetOutputs = headsetOutputs + otherOutput
        every { audio.getDevices(AudioManager.GET_DEVICES_OUTPUTS) } returns arrayOf(out, comm, other, speaker)
        deviceCallbacks.toList().forEach { it.onAudioDevicesAdded(arrayOf(other)) }; w.settle()
        assertTrue(w.app.live.active)

        headsetOutputs = listOf(otherOutput); routed = other
        every { audio.getDevices(AudioManager.GET_DEVICES_OUTPUTS) } returns arrayOf(other, speaker)
        deviceCallbacks.toList().forEach { it.onAudioDevicesRemoved(arrayOf(comm, out)) }
        assertTrue(w.await { !w.app.live.active }); assertTrue(w.app.live.state.value.endFailed)
        assertTrue(status(), status().startsWith("Live audio route/focus lost; no speaker fallback"))
        frame()
        assertEquals(1, played.get()); assertEquals(1, releases.get()); assertEquals(1, builds.get())
        verify(exactly = 1) { track.setPreferredDevice(any()) }
        noSpeaker()
    }

    @Test fun existingEnd_disablingHeadsetStopsPrivatePcmWithTheHeadsetStillAttached() {
        phoneCall(); frame(); assertEquals(1, played.get())
        PhoneViewModel(w.app).setUseHeadset(false)
        assertTrue(w.await { !w.app.live.active })
        assertTrue(status(), status().contains("Headset policy changed; start Live again to confirm the new route"))
        frame()
        assertEquals(1, played.get()); assertEquals(1, releases.get()); assertEquals(1, builds.get())
        noSpeaker()
    }

    @Test fun R09_aLateReplyWithoutMicrophoneSharesTheRouteFocusAndOpensNoCapture() {
        w.app.settings.saveWatchSettings(w.app.settings.watchSettings().copy(phoneLiveEnabled = true, lateReplyLiveMic = false))
        w.app.live.backgroundMicAdmitted = { true }
        w.conversation("phone-alpha"); assertTrue(w.app.live.resumeFromIdle(null))
        assertTrue(w.await { w.app.live.state.value.started }); assertTrue(w.app.live.state.value.listenOnly)
        routed = out // output only: no capture, so the private sink is the selected headset output itself (red1 fixture correction)
        frame()
        assertEquals(1, played.get()); assertEquals(listOf(route1), arbiter.requests())
        assertTrue(status(), w.app.live.active); assertEquals("output only: no capture", 0, starts.get()); assertFalse(w.app.phoneMic.occupied)
    }

    @Test fun R10_aRelayOutputWithNoCallFocusOwnerKeepsItsOwnFocusAndGivesItBackOnce() {
        val lost = AtomicInteger()
        val output = PhonePrivateLivePcm(w.app, comm.id, { true }, { lost.incrementAndGet() }, selectedPolicy = { true })
        assertTrue(output.write(LivePcmFrame(1, 48000, 1, pcm)))
        assertEquals(listOf("request output 2 granted"), arbiter.requests()); assertEquals(1, played.get())
        output.close(); output.close(); w.settle()
        assertEquals(listOf("abandon output"), arbiter.abandons()); assertEquals(0, lost.get())
        assertFalse("closed output never plays", output.write(LivePcmFrame(2, 48000, 1, pcm))); assertEquals(1, played.get())
    }

    @Test fun R11_aRelayOutputLosingItsOwnFocusStopsOnceAndALaterChangeIsInert() {
        val lost = AtomicInteger()
        val output = PhonePrivateLivePcm(w.app, comm.id, { true }, { lost.incrementAndGet() }, selectedPolicy = { true })
        assertTrue(output.write(LivePcmFrame(1, 48000, 1, pcm)))
        val other = arbiter.foreign(AudioManager.AUDIOFOCUS_GAIN); w.settle() // permanent loss; transient survival has its own witnesses
        assertEquals(1, lost.get()); assertEquals(listOf("abandon output"), arbiter.abandons())
        arbiter.abandon(other); w.settle()
        assertEquals("abandoned focus is never regained", 1, lost.get()); assertFalse(output.write(LivePcmFrame(2, 48000, 1, pcm))); assertEquals(1, played.get())
    }

    @Test fun R13_aFrameThatMeetsTheReturningFocusIsDiscardedNotRefused() {
        val lost = AtomicInteger(); val reads = AtomicInteger()
        // The gain lands between the output's two reads: not held at the first, no longer paused at the second, held from then on.
        val returning = object : LiveFocusHold { override fun held() = reads.getAndIncrement() > 0; override fun paused() = false }
        val output = PhonePrivateLivePcm(w.app, comm.id, { true }, { lost.incrementAndGet() }, selectedPolicy = { true }, callFocus = returning)
        assertTrue("a returning focus is not a lost one", output.write(LivePcmFrame(1, 48000, 1, pcm))); w.settle()
        assertEquals(0, lost.get()); assertEquals("the frame that met the pause is not played", 0, played.get())
        assertTrue(output.write(LivePcmFrame(2, 48000, 1, pcm))); assertEquals("the next one is", 1, played.get())
        output.close(); w.settle(); assertEquals(0, lost.get())
    }

    @Test fun R14_aFrameWithoutTheFocusAndWithoutAPauseIsStillRefused() {
        val lost = AtomicInteger()
        val gone = object : LiveFocusHold { override fun held() = false; override fun paused() = false }
        val output = PhonePrivateLivePcm(w.app, comm.id, { true }, { lost.incrementAndGet() }, selectedPolicy = { true }, callFocus = gone)
        assertFalse(output.write(LivePcmFrame(1, 48000, 1, pcm))); w.settle(); assertEquals(1, lost.get()); assertEquals(0, played.get())
    }

    @Test fun R12_aDecodedFrameAfterHangUpRequestsNoFocusAndBuildsNoOutput() {
        phoneCall(); w.app.live.end(); w.settle()
        sink().onData(ByteBuffer.wrap(pcm), 16, 48000, 1, 480, 0); w.settle()
        assertEquals(0, builds.get()); assertEquals(listOf(route1), arbiter.requests()); assertEquals(listOf("abandon route"), arbiter.abandons())
    }

    // ---- attribution (typed, bounded, content-free), through the same real seam ----

    @Test fun L01_aSharedFocusCallRecordsItsAudioStepsInOrderAndEndsWithNoAudioCause() {
        phoneCall(); frame(); w.app.live.end(); w.settle()
        assertEquals(listOf("step:0@live_route", "step:2@playback", "step:5@playback", "step:7@playback", "step:8@playback", "end:10@playback"), shapes())
        val ms = audioRecords().map { it.ms ?: -1L }
        assertTrue("time since this call's Talk, never decreasing: $ms", ms.all { it >= 0 } && ms.zipWithNext().all { (a, b) -> a <= b })
        assertTrue(audioRecords().all { it.origin?.wire == "phone" && it.ref == null && it.cause == null })
    }

    @Test fun L02_aForeignFocusLossIsTheFirstAcceptedRouteFocusCauseWithItsRawCodeBeforeSilenceAndClose() {
        phoneCall(); frame()
        arbiter.foreign(AudioManager.AUDIOFOCUS_GAIN); w.settle(); assertTrue(w.await { !w.app.live.active })
        assertEquals(listOf("step:0@live_route", "step:2@playback", "signal:0:-1@playback", "step:5@playback", "step:7@playback", "step:8@playback",
            "end:0:-1@playback"), shapes())
    }

    @Test fun L03_aForeignFocusLossBeforeAnyFrameIsAttributedToTheStartedPhaseWithNoOutputSteps() {
        phoneCall()
        arbiter.foreign(AudioManager.AUDIOFOCUS_GAIN); w.settle(); assertTrue(w.await { !w.app.live.active })
        assertEquals(listOf("step:0@live_route", "signal:0:-1@live_start", "step:5@live_start", "step:8@live_start", "end:0:-1@live_start"), shapes())
    }

    @Test fun L04_aFocusChangeQueuedBeforeHangUpReachesTheClosedRouteAsStaleAndIsNotTheCause() {
        phoneCall(); frame()
        arbiter.foreign(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT) // its change is still on the way to the route
        w.app.live.end(); w.settle()
        assertTrue(status(), status().startsWith("Live ended")); assertFalse(w.app.live.state.value.endFailed)
        assertEquals(listOf("step:0@live_route", "step:2@playback", "step:5@playback", "step:7@playback", "step:8@playback", "end:10@playback",
            "signal:0:-2:stale@playback"), shapes())
    }

    @Test fun L05_aBurstOfRepeatedConcurrentAndStaleSignalsKeepsOneFirstCauseAndStaysBounded() {
        phoneCall(); frame()
        val route = arbiter.lastListener("route"); assertNotNull(route)
        routed = speaker
        listOf(-2, -2, -1, -3, 1, 0, 7).forEach { route!!.onAudioFocusChange(it) }
        routing?.onRoutingChanged(track)
        repeat(3) { w.app.sendBroadcast(Intent(AudioManager.ACTION_AUDIO_BECOMING_NOISY)) }
        w.settle(); assertTrue(w.await { !w.app.live.active })
        listOf(-2, -1, -3, 1).forEach { route!!.onAudioFocusChange(it) }; w.settle()
        val s = shapes()
        assertEquals("one end, naming the first terminal cause (not the temporary pause): $s", listOf("end:0:-1@playback"), s.filter { it.startsWith("end:") })
        assertEquals("identical repeats are kept once: $s", s.size, s.toSet().size)
        assertTrue("signals are bounded per call: $s", s.count { it.startsWith("signal:") } in 1..8)
        assertTrue("only allowed raw focus codes are kept: $s", audioRecords().all { it.status == null || it.status in setOf(-3, -2, -1, 1) })
        assertTrue("the route still gave its focus back once: $s", s.contains("step:8@playback")); assertEquals(listOf("abandon route"), arbiter.abandons())
    }

    @Test fun L06_theOutputRoutedElsewhereIsAttributedAsTheOutputRoutingCause() {
        phoneCall(); frame()
        routed = speaker; routing?.onRoutingChanged(track); w.settle(); assertTrue(w.await { !w.app.live.active })
        assertEquals(listOf("step:0@live_route", "step:2@playback", "signal:5@playback", "step:7@playback", "step:5@playback", "step:8@playback",
            "end:5@playback"), shapes())
    }

    @Test fun L07_aRefusedRouteFocusIsRecordedAsTheRefusedStepWithNoCause() {
        arbiter.refuse = { it.audioAttributes.usage == AudioAttributes.USAGE_VOICE_COMMUNICATION }
        w.app.settings.saveWatchSettings(w.app.settings.watchSettings().copy(phoneLiveEnabled = true))
        w.conversation("phone-alpha"); assertTrue(w.app.live.start()); assertTrue(w.await { !w.app.live.active })
        assertEquals(listOf("step:1@live_route", "end:10@live_route"), shapes())
    }

    @Test fun L08_theRetainedJournalAndTheExportCarryOnlyFixedWordsAndNumbersForTheAttribution() {
        phoneCall(); frame()
        arbiter.foreign(AudioManager.AUDIOFOCUS_GAIN); w.settle(); assertTrue(w.await { !w.app.live.active })
        // Passive recovery of a failed trial: the app-private journal file read as it is (no app action, no logcat).
        assertTrue("the attribution is retained", w.await { journalQuiet() && persisted().contains("live_audio_end") })
        val stored = JSONObject(persisted()).getJSONArray("events")
        val audioStored = (0 until stored.length()).map { stored.getJSONObject(it) }.filter { it.optString("c").startsWith("live_audio_") }
        assertEquals(shapes().size, audioStored.size)
        val end = audioStored.single { it.getString("c") == "live_audio_end" }
        assertEquals(0, end.getInt("n")); assertEquals(-1, end.getInt("st")); assertEquals("playback", end.getString("s"))
        for (e in audioStored) assertTrue(e.toString(), e.keys().asSequence().toSet().all { it in setOf("w", "c", "o", "n", "ms", "f", "s", "st", "cn") })
        val report = JSONObject((kotlinx.coroutines.runBlocking { w.app.diagnostics.export() } as com.rumi.hermesvoice.core.diag.DiagExportResult.Ready).file.readText())
        val events = report.getJSONObject("phone").getJSONArray("events")
        val exported = (0 until events.length()).map { events.getJSONObject(it) }.filter { it.optString("code").startsWith("live_audio_") }
        assertEquals(shapes().size, exported.size)
        for (e in exported) assertTrue(e.toString(), e.keys().asSequence().toSet().all { it in setOf("age_ms", "code", "origin", "n", "ms", "fail", "stage", "status", "conn") })
        val secrets = listOf("earbud", "synthetic", "Phone-alpha", "phone-alpha", "PHONE-OWNED", w.fake.accessToken, w.fake.refreshToken, w.fake.baseUrl.removeSuffix("/"))
        val text = persisted() + "\n" + exported.joinToString("\n")
        for (s in secrets) assertFalse("no private text: $s", text.contains(s))
        val ids = setOf(out.id, source.id, comm.id, speaker.id)
        assertTrue("no device id as a number", audioRecords().none { it.n in ids || it.status in ids })
    }

    @Test fun L09_aFailingAttributionWriteNeverDelaysOrPreventsTheSafetyTeardown() {
        phoneCall(); frame(); assertTrue("the call is up after its first frame", w.app.live.active)
        val log = w.app.diagnostics.log; mockkObject(log)
        every { log.record(match { it.wire.startsWith("live_audio_") }, any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any()) } throws IllegalStateException("synthetic diagnostics failure")
        arbiter.foreign(AudioManager.AUDIOFOCUS_GAIN); w.settle()
        assertTrue(w.await { !w.app.live.active }); assertTrue(status(), status().startsWith("Live audio route/focus lost; no speaker fallback"))
        assertEquals(1, releases.get()); assertEquals(listOf("abandon route"), arbiter.abandons()); noSpeaker()
        val before = played.get(); sink().onData(ByteBuffer.wrap(pcm), 16, 48000, 1, 480, 0); w.settle(); assertEquals(before, played.get())
    }
}
