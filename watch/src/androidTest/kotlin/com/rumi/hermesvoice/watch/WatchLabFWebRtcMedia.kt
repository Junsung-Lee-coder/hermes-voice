package com.rumi.hermesvoice.watch

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.MediaRecorder
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.SystemClock
import com.rumi.hermesvoice.core.live.LivePcmFrame
import com.rumi.hermesvoice.core.live.LiveWire
import com.rumi.hermesvoice.core.live.LiveTranscriptNormalizer as RuntimeTranscriptNormalizer
import com.rumi.hermesvoice.watch.lab67j.LiveTranscriptNormalizer
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONObject
import org.webrtc.*
import org.webrtc.audio.JavaAudioDeviceModule
import java.nio.ByteBuffer
import java.nio.charset.CodingErrorAction
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.abs

/** Test-only derivative of WatchWebRtcMedia. Negotiation and runtime callbacks use the same path. */
internal class WatchLabFWebRtcMedia(
    private val context: Context,
    private val pcm: PublicCueFAudio,
    private val providerProbe: WatchLabIProviderProbe,
    private val runtimeTranscriptRelay: Boolean,
    private val controllerOwnsInvalidRequest: Boolean = false,
    private val authorized: () -> Boolean,
) : WatchLiveMedia {
    @Volatile override var setupStep: WatchLiveSetupStep? = null
        private set
    @Volatile var peerCreated = false
        private set
    @Volatile var remoteDescriptionApplied = false
        private set
    @Volatile var providerError: PublicCueFProviderError? = null
        private set
    var closeAttempted = false
        private set
    var closeSent = false
        private set
    @Volatile var providerClosedObserved = false
        private set
    private val closed = AtomicBoolean()
    private val ice = CompletableDeferred<Unit>()
    private val sessionClosed = CompletableDeferred<Boolean>()
    private var factory: PeerConnectionFactory? = null
    private var module: JavaAudioDeviceModule? = null
    private var peer: PeerConnection? = null
    private var source: AudioSource? = null
    private var input: AudioTrack? = null
    private var data: DataChannel? = null
    private var remoteTrack: AudioTrack? = null

    @Volatile private var deliver: ((String) -> Unit)? = null
    @Volatile private var activity: ((Boolean) -> Unit)? = null
    @Volatile private var microphone: ((Boolean) -> Unit)? = null
    @Volatile private var inputMuted = false
    @Volatile private var interrupted = false
    @Volatile private var silenced = false
    @Volatile private var outputEnabled = false
    @Volatile private var dropped = false
    @Volatile private var gracefulClosing = false
    private val lastActivity = AtomicLong()

    private fun mediaAllowed() = !closed.get() && !silenced && !dropped && authorized()

    private val remoteSink = AudioTrackSink { buffer, bits, rate, channels, frames, _ ->
        pcm.receive(false, buffer, bits, rate, channels, frames, ::mediaAllowed)
    }

    private fun attachRemote(receiver: RtpReceiver) {
        val track = receiver.track() as? AudioTrack ?: return
        synchronized(this) {
            if (closed.get() || remoteTrack === track) return
            remoteTrack?.removeSink(remoteSink)
            remoteTrack = track
            track.addSink(remoteSink)
        }
    }

    override fun observeActivity(listener: (Boolean) -> Unit) { activity = listener }
    override fun observeMicrophone(listener: (Boolean) -> Unit) { microphone = listener }

    // Preserve the stock activity callback and its shared throttling. Evidence taps are independent.
    private fun samples(samples: JavaAudioDeviceModule.AudioSamples, outgoing: Boolean) {
        if (closed.get() || silenced || interrupted || (outgoing && inputMuted) ||
            (!outgoing && !outputEnabled) || samples.audioFormat != AudioFormat.ENCODING_PCM_16BIT
        ) return
        val bytes = samples.data
        if (bytes.size < 2) return
        var energy = 0L
        for (i in 0 until bytes.size - 1 step 2) {
            val value = (bytes[i].toInt() and 255) or (bytes[i + 1].toInt() shl 8)
            energy += abs(value.toShort().toInt())
        }
        if (energy / (bytes.size / 2) < 120) return
        val now = SystemClock.elapsedRealtime()
        val previous = lastActivity.get()
        if (now - previous >= 250 && lastActivity.compareAndSet(previous, now)) activity?.invoke(outgoing)
    }

    override suspend fun connect(signal: suspend (String) -> String, event: (String) -> Unit) = withTimeout(60_000) {
        setupStep = WatchLiveSetupStep.DIRECT_NETWORK
        check(mediaAllowed() && !pcm.stopped())
        deliver = event
        val connectivity = context.getSystemService(ConnectivityManager::class.java)
        val capabilities = connectivity?.activeNetwork?.let { connectivity.getNetworkCapabilities(it) }
        check(capabilities != null && capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) &&
            capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED))
        setupStep = WatchLiveSetupStep.DIRECT_PEER
        PeerConnectionFactory.initialize(PeerConnectionFactory.InitializationOptions.builder(context.applicationContext)
            .setEnableInternalTracer(false).setInjectableLogger({ _, _, _ -> }, Logging.Severity.LS_VERBOSE)
            .createInitializationOptions())
        check(mediaAllowed() && !pcm.stopped())
        val adm = JavaAudioDeviceModule.builder(context.applicationContext)
            .setAudioSource(MediaRecorder.AudioSource.VOICE_COMMUNICATION)
            .setAudioAttributes(AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_VOICE_COMMUNICATION)
                .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH).build())
            .setUseHardwareAcousticEchoCanceler(JavaAudioDeviceModule.isBuiltInAcousticEchoCancelerSupported())
            .setUseHardwareNoiseSuppressor(JavaAudioDeviceModule.isBuiltInNoiseSuppressorSupported())
            .setAudioRecordStateCallback(object : JavaAudioDeviceModule.AudioRecordStateCallback {
                override fun onWebRtcAudioRecordStart() {
                    if (!closed.get()) microphone?.invoke(!interrupted && !inputMuted && !silenced && !dropped)
                }
                override fun onWebRtcAudioRecordStop() {
                    if (!closed.get()) microphone?.invoke(false)
                }
            })
            .setSamplesReadyCallback { samples(it, true) }
            .setPlaybackSamplesReadyCallback {
                val bytes = it.data
                val channels = it.channelCount
                val bits = if (it.audioFormat == AudioFormat.ENCODING_PCM_16BIT) 16 else 0
                val frames = if (channels in 1..2) bytes.size / (channels * 2) else 0
                pcm.receive(true, ByteBuffer.wrap(bytes), bits, it.sampleRate, channels, frames, ::mediaAllowed)
                samples(it, false)
            }
            .setEnableVolumeLogger(false).setStopRecordingOnMute(true)
            .setInputSampleRate(PublicCueFAudio.RATE).setUseStereoInput(false)
            .setAudioBufferCallback { buffer, format, channels, rate, bytesRead, _ ->
                pcm.fill(buffer, format, channels, rate, bytesRead, ::mediaAllowed)
            }
            .createAudioDeviceModule()
        module = adm
        adm.setAudioRecordEnabled(false)
        adm.setSpeakerMute(true)
        adm.setMicrophoneMute(inputMuted || interrupted)
        factory = PeerConnectionFactory.builder().setAudioDeviceModule(adm).createPeerConnectionFactory()

        val config = PeerConnection.RTCConfiguration(emptyList()).apply { sdpSemantics = PeerConnection.SdpSemantics.UNIFIED_PLAN }
        val connection = checkNotNull(factory!!.createPeerConnection(config, object : PeerConnection.Observer {
            override fun onSignalingChange(s: PeerConnection.SignalingState) = Unit
            override fun onIceConnectionChange(s: PeerConnection.IceConnectionState) {
                if (s == PeerConnection.IceConnectionState.FAILED || s == PeerConnection.IceConnectionState.DISCONNECTED) {
                    if (!closed.get() && !silenced) {
                        pcm.revoke("ice_lost")
                        emit("{\"type\":\"error\"}")
                    }
                }
            }
            override fun onIceConnectionReceivingChange(receiving: Boolean) = Unit
            override fun onIceGatheringChange(s: PeerConnection.IceGatheringState) {
                if (s == PeerConnection.IceGatheringState.COMPLETE) ice.complete(Unit)
            }
            override fun onIceCandidate(c: IceCandidate) = Unit
            override fun onIceCandidatesRemoved(c: Array<out IceCandidate>) = Unit
            override fun onAddStream(stream: MediaStream) = Unit
            override fun onRemoveStream(stream: MediaStream) = Unit
            override fun onDataChannel(channel: DataChannel) = Unit
            override fun onRenegotiationNeeded() = Unit
            override fun onAddTrack(receiver: RtpReceiver, streams: Array<out MediaStream>) = attachRemote(receiver)
            override fun onTrack(transceiver: RtpTransceiver) = attachRemote(transceiver.receiver)
        }))
        peer = connection
        peerCreated = true
        source = factory!!.createAudioSource(MediaConstraints().apply {
            mandatory.add(MediaConstraints.KeyValuePair("googEchoCancellation", "true"))
            mandatory.add(MediaConstraints.KeyValuePair("googNoiseSuppression", "true"))
        })
        input = factory!!.createAudioTrack("hermes-live-input", source)
        input!!.setEnabled(!inputMuted && !interrupted)
        connection.addTrack(input, listOf("hermes-live"))
        data = connection.createDataChannel("oai-events", DataChannel.Init()).also { channel ->
            channel.registerObserver(object : DataChannel.Observer {
                override fun onBufferedAmountChange(previousAmount: Long) = Unit
                override fun onStateChange() = Unit
                override fun onMessage(buffer: DataChannel.Buffer) {
                    if (closed.get() || buffer.binary || buffer.data.remaining() > 65_536) return
                    val receivedAtMs = SystemClock.elapsedRealtime()
                    val bytes = ByteArray(buffer.data.remaining())
                    buffer.data.get(bytes)
                    val raw = runCatching {
                        Charsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT)
                            .decode(ByteBuffer.wrap(bytes)).toString()
                    }.getOrNull() ?: return
                    val event = runCatching { JSONObject(raw) }.getOrNull() ?: return
                    val type = event.opt("type") as? String ?: return
                    providerProbe.observeInboundType(type, event)
                    if (runtimeTranscriptRelay) {
                        if (RuntimeTranscriptNormalizer.isTranscriptType(type)) {
                            // Hands the original envelope to WatchLiveVoiceRuntime's ordered EventRelay.
                            if (transcriptAllowed() && emit(raw) && transcriptAllowed()) {
                                providerProbe.observeSemantics(event, receivedAtMs, pcm::transcriptObserved)
                            }
                            return
                        }
                    } else {
                        providerProbe.observe(event, receivedAtMs, ::transcriptAllowed) { fragment ->
                            emit(fragment.toWireEvent().toString()).also { sent ->
                                if (sent) pcm.transcriptObserved(fragment.input)
                            }
                        }
                        if (LiveTranscriptNormalizer.isTranscriptType(type)) return
                    }
                    when (type) {
                        "session.started" -> pcm.started()
                        "session.closed" -> {
                            pcm.stop()
                            providerClosedObserved = true
                            // Keep normal Phone event custody before the owner ends its Watch control.
                            emit(raw)
                            sessionClosed.complete(true)
                            return
                        }
                        "error" -> {
                            if (providerError == null) providerError = PublicCueFProviderError.from(event)
                            if (!controllerOwnsInvalidRequest ||
                                event.optJSONObject("error")?.opt("type") != "invalid_request_error"
                            ) pcm.revoke("provider_error")
                        }
                    }
                    emit(raw)
                }
            })
        }
        val offer = CompletableDeferred<SessionDescription>()
        connection.createOffer(object : SdpAdapter() {
            override fun onCreateSuccess(sdp: SessionDescription) { offer.complete(sdp) }
            override fun onCreateFailure(error: String) { offer.completeExceptionally(IllegalStateException("WebRTC offer failed")) }
        }, MediaConstraints())
        setDescription(connection, local = true, offer.await())
        withTimeout(12_000) { ice.await() }
        check(mediaAllowed() && !pcm.stopped())
        val local = connection.localDescription.description
        setupStep = WatchLiveSetupStep.ANSWER
        val answer = signal(local)
        setupStep = WatchLiveSetupStep.DIRECT_ANSWER_RECEIVED
        check(mediaAllowed() && !pcm.stopped())
        setupStep = WatchLiveSetupStep.DIRECT_REMOTE_DESCRIPTION
        setDescription(connection, local = false, SessionDescription(SessionDescription.Type.ANSWER, answer))
        setupStep = WatchLiveSetupStep.DIRECT_REMOTE_DESCRIPTION_APPLIED
        remoteDescriptionApplied = true
    }

    private suspend fun setDescription(connection: PeerConnection, local: Boolean, sdp: SessionDescription) {
        val ready = CompletableDeferred<Unit>()
        val observer = object : SdpAdapter() {
            override fun onSetSuccess() { ready.complete(Unit) }
            override fun onSetFailure(error: String) { ready.completeExceptionally(IllegalStateException("WebRTC description failed")) }
        }
        check(!closed.get())
        if (local) connection.setLocalDescription(observer, sdp) else connection.setRemoteDescription(observer, sdp)
        ready.await()
    }

    // An authorized graceful close keeps the channel open for final transcript events.
    private fun transcriptAllowed() = !closed.get() && !providerClosedObserved && !dropped &&
        (!silenced || gracefulClosing) && pcm.failure() == null && authorized()

    private fun emit(raw: String): Boolean {
        if (closed.get()) return false
        val receiver = deliver ?: return false
        receiver(raw)
        return true
    }

    override fun send(json: String): Boolean = (!closed.get() && sendToChannel(json)).also { sent ->
        if (sent) providerProbe.observeOutboundType(json)
    }

    private fun sendToChannel(json: String): Boolean {
        val channel = data ?: return false
        return channel.state() == DataChannel.State.OPEN && channel.bufferedAmount() < 65_536 &&
            channel.send(DataChannel.Buffer(ByteBuffer.wrap(json.toByteArray(Charsets.UTF_8)), false))
    }

    override fun holdInput(held: Boolean): Boolean {
        if (held) {
            pcm.revoke("input_hold_requested")
            error("Public cue requires ordinary Watch input")
        }
        return false
    }

    override fun privateOutput(listener: ((LivePcmFrame) -> Unit)?) {
        if (listener != null) {
            pcm.revoke("private_output_requested")
            silence()
            error("Public cue requires ordinary Watch output")
        }
    }

    override fun dropMicrophone() {
        dropped = true
        pcm.revoke("microphone_dropped")
        mute(true)
        peer?.setAudioRecording(false)
    }

    override fun mute(muted: Boolean) {
        if ((silenced || dropped || closed.get()) && !muted) return
        pcm.mute(muted)
        inputMuted = muted
        input?.setEnabled(!muted && !interrupted)
        module?.setMicrophoneMute(muted || interrupted)
    }

    override fun output(enabled: Boolean) {
        val allowed = enabled && mediaAllowed() && !pcm.stopped()
        if (enabled && !allowed && !pcm.stopped()) pcm.revoke("output_not_authorized")
        if (!allowed) pcm.output(false)
        outputEnabled = allowed
        if (allowed && pcm.captureFromStartup) pcm.output(true)
        module?.setSpeakerMute(!allowed || interrupted)
        peer?.setAudioPlayout(allowed && !interrupted)
        if (allowed && !pcm.captureFromStartup) pcm.output(true)
    }

    override fun focusPaused(paused: Boolean) {
        if (closed.get() || silenced || interrupted == paused) return
        if (paused) pcm.focusPaused(true)
        interrupted = paused
        input?.setEnabled(!inputMuted && !paused && !dropped)
        module?.setMicrophoneMute(inputMuted || paused || dropped)
        module?.setSpeakerMute(paused || !outputEnabled || pcm.stopped())
        peer?.setAudioPlayout(!paused && outputEnabled && !pcm.stopped())
        if (paused) microphone?.invoke(false) else pcm.focusPaused(false)
    }

    override fun silence() {
        pcm.stopFromRuntime()
        pcm.output(false)
        silenced = true
        outputEnabled = false
        mute(true)
        module?.setSpeakerMute(true)
        peer?.setAudioPlayout(false)
        peer?.setAudioRecording(false)
    }

    fun settle(): Boolean = pcm.settle(::mediaAllowed)

    /** Main-thread owner only. Silence media now and keep the ordered channel alive for the receipt. */
    fun beginGracefulClose(): Boolean {
        if (closed.get() || providerClosedObserved || !mediaAllowed()) return false
        gracefulClosing = true
        silence()
        return sendSessionClose()
    }

    suspend fun awaitSessionClosed(): Boolean = withTimeoutOrNull(3_000) { sessionClosed.await() } == true

    private fun sendSessionClose(): Boolean {
        if (closeAttempted || providerClosedObserved || !pcm.sessionStarted()) return false
        closeAttempted = true
        closeSent = sendToChannel(LiveWire.close())
        return closeSent
    }

    override fun close() {
        if (!closed.compareAndSet(false, true)) return
        sessionClosed.complete(providerClosedObserved)
        deliver = null
        providerProbe.retire()
        activity = null
        microphone = null
        synchronized(this) {
            runCatching { remoteTrack?.removeSink(remoteSink) }
            remoteTrack = null
        }
        runCatching { silence() }
        runCatching { sendSessionClose() }
        runCatching { data?.unregisterObserver(); data?.close(); data?.dispose() }
        data = null
        runCatching { peer?.close(); peer?.dispose() }
        peer = null
        runCatching { input?.dispose() }
        input = null
        runCatching { source?.dispose() }
        source = null
        runCatching { factory?.dispose() }
        factory = null
        runCatching { module?.release() }
        module = null
        ice.cancel()
    }

    private open class SdpAdapter : SdpObserver {
        override fun onCreateSuccess(sdp: SessionDescription) = Unit
        override fun onSetSuccess() = Unit
        override fun onCreateFailure(error: String) = Unit
        override fun onSetFailure(error: String) = Unit
    }
}

/** Same fixed buckets as Phone Live diagnostics. No provider strings or identifiers survive classification. */
internal class PublicCueFProviderError private constructor(
    private val category: Category,
    private val commandCorrelated: Boolean,
    private val field: Field,
    private val code: Code,
) {
    private enum class Category { INVALID_REQUEST, UNKNOWN }
    private enum class Field { SESSION_INPUT, DELEGATION_ID, CONTENT, TYPE, SESSION_DELEGATION_TYPE, OTHER, ABSENT }
    private enum class Code { IMMUTABLE_FIELD_UPDATE, INVALID_VALUE, UNKNOWN_PARAMETER, UNSUPPORTED_VALUE, OTHER, ABSENT }

    fun report(): JSONObject = JSONObject().put("provider_class", category.name)
        .put("command_correlated", commandCorrelated).put("provider_field", field.name)
        .put("provider_code", code.name)

    companion object {
        private fun absent(value: Any?) = value == null || value === JSONObject.NULL ||
            (value is String && value.isBlank())

        fun from(event: JSONObject): PublicCueFProviderError {
            val error = event.optJSONObject("error")
            val category = if (error?.opt("type") == "invalid_request_error") Category.INVALID_REQUEST else Category.UNKNOWN
            val field = when (val param = error?.opt("param")) {
                "session.input" -> Field.SESSION_INPUT
                "delegation_id" -> Field.DELEGATION_ID
                "content" -> Field.CONTENT
                "type" -> Field.TYPE
                "session.delegation.type" -> Field.SESSION_DELEGATION_TYPE
                else -> if (absent(param)) Field.ABSENT else Field.OTHER
            }
            val code = when (val value = error?.opt("code")) {
                "immutable_field_update" -> Code.IMMUTABLE_FIELD_UPDATE
                "invalid_value" -> Code.INVALID_VALUE
                "unknown_parameter" -> Code.UNKNOWN_PARAMETER
                "unsupported_value" -> Code.UNSUPPORTED_VALUE
                else -> if (absent(value)) Code.ABSENT else Code.OTHER
            }
            return PublicCueFProviderError(category,
                (error?.opt("client_event_id") as? String)?.isNotBlank() == true, field, code)
        }
    }
}
