package com.rumi.hermesvoice.phone

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioRecord
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import com.rumi.hermesvoice.core.HermesPlaybackException
import com.rumi.hermesvoice.core.HermesPlaybackTransientException
import com.rumi.hermesvoice.core.SpokenAudio
import com.rumi.hermesvoice.core.diag.FieldTrace
import com.rumi.hermesvoice.core.headset.HeadsetDevices
import com.rumi.hermesvoice.core.headset.HeadsetText
import com.rumi.hermesvoice.core.headset.MicPlan
import com.rumi.hermesvoice.core.headset.MicReport
import com.rumi.hermesvoice.core.voice.PlaybackCue
import com.rumi.hermesvoice.core.voice.PlaybackSink
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext

/**
 * 16 kHz mono PCM16 capture into an in-memory WAV (the format `/api/audio/transcribe` accepts as audio/wav).
 * With a [MicPlan] (the "Use headset" choice made when this capture was prepared) it asks Android for the headset input as the
 * preferred device and reports the source Android's readback confirms after the first audio ([start]'s `onSource`).
 */
class WavRecorder(private val maxSeconds: Int = 120, private val records: RecordFactory) {
    private var record: RecordPort? = null
    private var worker: Thread? = null
    private var plan: MicPlan? = null
    private val pcm = ByteArrayOutputStream()
    private val running = AtomicBoolean(false)
    private var terminalWav: ByteArray? = null

    val isRecording: Boolean get() = running.get()

    @Volatile private var admitted = true

    /** From here on what the microphone hears is kept; before it (see [start]'s `admitted`) it is read and dropped. */
    fun admit() {
        admitted = true
    }

    /**
     * [onSource] runs once, on the recorder thread, when [plan] is given. A failure to open throws and releases [plan].
     * With [admitted] false the microphone is open but nothing is kept until [admit] (used while a private cue plays).
     */
    @Synchronized
    fun start(plan: MicPlan? = null, admitted: Boolean = true, onTerminal: () -> Unit = { finishAutomatically() }, onSource: (MicReport) -> Unit = {}) {
        if (running.get()) {
            plan?.release()
            return
        }
        terminalWav = null
        this.admitted = admitted
        val minBuffer = AudioRecord.getMinBufferSize(SAMPLE_RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)
        val recorder = records.create(minBuffer.coerceAtLeast(FRAME_BYTES))
        if (recorder == null || !recorder.initialized) {
            recorder?.release()
            plan?.release()
            throw IllegalStateException("microphone unavailable")
        }
        plan?.preferred?.let { recorder.setPreferredDevice(it.id) }
        pcm.reset()
        record = recorder
        this.plan = plan
        running.set(true)
        if (!recorder.start()) {
            running.set(false)
            record = null
            this.plan = null
            recorder.release()
            plan?.release()
            throw IllegalStateException("microphone unavailable")
        }
        val limit = SAMPLE_RATE * 2L * maxSeconds
        worker = Thread({
            val buffer = ByteArray(FRAME_BYTES)
            var reported = plan == null
            while (running.get() && pcm.size() < limit) {
                val keep = this.admitted
                val read = recorder.read(buffer, 0, buffer.size)
                if (read > 0) {
                    if (!reported) {
                        reported = true
                        plan?.let { onSource(it.report(recorder.routedDeviceId())) }
                    }
                    if (keep) synchronized(pcm) { pcm.write(buffer, 0, read) }
                } else if (read < 0) break
            }
            // Storage cap or native input failure is a terminal resource boundary, not an idle open microphone.
            if (running.get()) onTerminal()
        }, "hermes-voice-recorder").apply { start() }
    }

    /** Auto-terminal cleanup retains the completed WAV for one later stop/read, never automatic submission. */
    @Synchronized private fun finishAutomatically() {
        if (running.get()) terminalWav = stop()
    }

    /** Stops and returns the WAV once, including an automatically ended capture. */
    @Synchronized
    fun stop(): ByteArray? {
        if (!running.getAndSet(false)) return terminalWav.also { terminalWav = null }
        runCatching { record?.stop() }
        runCatching { worker?.takeIf { it !== Thread.currentThread() }?.join(1_500) }
        runCatching { record?.release() }
        // The headset link and audio mode this capture took are given back here, on every way a capture ends.
        runCatching { plan?.release() }
        record = null
        plan = null
        worker = null
        val data = synchronized(pcm) { pcm.toByteArray() }
        return if (data.size < SAMPLE_RATE / 5) null else wav(data)
    }

    companion object {
        const val SAMPLE_RATE = 16_000
        private const val FRAME_BYTES = 5_120

        /** Largest absolute PCM16 sample after the 44-byte header (0 means digital silence); for logs only. */
        fun peak(wav: ByteArray): Int {
            var peak = 0
            var i = 44
            while (i + 1 < wav.size) {
                val sample = (wav[i].toInt() and 0xFF) or (wav[i + 1].toInt() shl 8)
                peak = maxOf(peak, kotlin.math.abs(sample.toShort().toInt()))
                i += 2
            }
            return peak
        }

        fun wav(pcm: ByteArray, sampleRate: Int = SAMPLE_RATE): ByteArray {
            val header = ByteBuffer.allocate(44).order(ByteOrder.LITTLE_ENDIAN).apply {
                put("RIFF".toByteArray()); putInt(36 + pcm.size); put("WAVE".toByteArray())
                put("fmt ".toByteArray()); putInt(16); putShort(1); putShort(1)
                putInt(sampleRate); putInt(sampleRate * 2); putShort(2); putShort(16)
                put("data".toByteArray()); putInt(pcm.size)
            }
            return header.array() + pcm
        }
    }
}

/**
 * Plays on the Phone speaker; returns when playback ends; cancellation stops playback immediately.
 * It asks for audio focus like any player (transient, others may duck): without it (a call, or the
 * app is closed with no background relay running) the utterance is not played and fails as a
 * playback error; losing it ends the utterance the same way. Volume and Do Not Disturb are the system's.
 *
 * A cue that carries a [PlaybackCue.headset] plays on THAT output only. It fails (nothing played, focus, player
 * and file released) when the device is not connected at the start, when Android won't take it as the preferred output, when
 * Android's readback shows the player on a different output, and when the device disconnects while it plays
 * ([HeadsetDevices.watch], registered only around the clip). It never falls back to the speaker. The app does not touch
 * the audio mode or Bluetooth SCO for playback: a headset's media output is chosen by Android.
 */
class PhoneSpeakerSink(
    private val context: Context,
    private val devices: HeadsetDevices = AndroidHeadsetDevices(context),
    private val players: PlayerFactory = AndroidPlayers.factory(context),
    private val focusEligible: () -> Boolean = { true },
) : PlaybackSink {
    override suspend fun play(audio: SpokenAudio, cue: PlaybackCue) = playConfirmed(audio, cue) {}

    /**
     * [finished] runs from the player's own completion callback (main thread), only while this call
     * is still waiting for it, and before this call resumes: never after a stop, an error or a lost focus.
     */
    override suspend fun playConfirmed(audio: SpokenAudio, cue: PlaybackCue, finished: () -> Unit) {
        val gate = (context.applicationContext as? PhoneApp)?.liveAudioGate
        val lease = gate?.playback()
        if (gate != null && lease == null) throw com.rumi.hermesvoice.core.HermesPlaybackBusyException("Phone audio is owned by Live")
        try { playOwned(audio, cue, finished) } finally { lease?.close() }
    }

    private suspend fun playOwned(audio: SpokenAudio, cue: PlaybackCue, finished: () -> Unit) {
        val extension = when {
            audio.mimeType.contains("ogg") -> "ogg"
            audio.mimeType.contains("wav") -> "wav"
            audio.mimeType.contains("flac") -> "flac"
            else -> "mp3"
        }
        val bound = cue.headset
        // Only fixed codes cross the trace boundary. Keep the original exception and retry semantics.
        fun failure(detail: String, reason: String, transient: Boolean = false): HermesPlaybackException {
            if (bound != null) FieldTrace.current?.clip("headset_play_failed", cue.turnId, cue.sequence,
                "role" to cue.role.name.lowercase(), "origin" to cue.origin.name.lowercase(), "reason" to reason)
            return if (transient) HermesPlaybackTransientException(detail) else HermesPlaybackException(detail)
        }
        val file = File(context.cacheDir, "hv-${cue.turnId.hashCode().toUInt()}-${cue.sequence}${if (cue.part > 0) "-p${cue.part}" else ""}.$extension")
        withContext(Dispatchers.IO) { file.writeBytes(audio.bytes) }
        val attributes = AudioAttributes.Builder()
            .setUsage(AudioAttributes.USAGE_ASSISTANT)
            .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
            .build()
        val audioManager = context.getSystemService(AudioManager::class.java)
        var focus: AudioFocusRequest? = null
        var watch: AutoCloseable? = null
        var routeWatch: AutoCloseable? = null
        val main = Handler(Looper.getMainLooper())
        var tick: Runnable? = null
        var deadline: Runnable? = null
        var player: PlayerPort? = null
        var closed = false
        // A bound clip is silenced first; every end of the player goes through here once.
        fun closePlayer(stop: Boolean) {
            val current = player ?: return
            if (closed) return
            closed = true
            if (bound != null) runCatching { current.setMuted(true) }
            if (stop) runCatching { current.stop() }
            runCatching { current.release() }
        }
        try {
            withContext(Dispatchers.Main) {
                try {
                    suspendCancellableCoroutine { continuation ->
                        if (bound != null && devices.outputs().none { it.sameDevice(bound) }) {
                            continuation.resumeWithException(failure(HeadsetText.PLAYBACK_LOST, "headset_lost"))
                            return@suspendCancellableCoroutine
                        }
                        val created = players.create(attributes)
                        player = created
                        // [transient]: nothing was heard and the output is still there, so asking again can work (see AudioFailureClassifier).
                        fun fail(detail: String, reason: String, transient: Boolean = false) {
                            if (!continuation.isActive) return
                            closePlayer(stop = true)
                            continuation.resumeWithException(failure(detail, reason, transient))
                        }
                        fun notPlayable(error: Throwable) {
                            closePlayer(stop = false)
                            val io = error is java.io.IOException
                            continuation.resumeWithException(failure("phone playback failed: ${error.javaClass.simpleName}", if (io) "player_io" else "player_error", transient = io))
                        }
                        continuation.invokeOnCancellation {
                            if (Looper.myLooper() == Looper.getMainLooper()) closePlayer(stop = true) else main.post { closePlayer(stop = true) }
                        }
                        val request = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK)
                            .setAudioAttributes(attributes)
                            .setOnAudioFocusChangeListener { change ->
                                if ((change == AudioManager.AUDIOFOCUS_LOSS || change == AudioManager.AUDIOFOCUS_LOSS_TRANSIENT) && continuation.isActive) {
                                    fail("phone playback stopped: audio focus lost", "focus_lost")
                                }
                            }.build()
                        focus = request
                        if (audioManager.requestAudioFocus(request) != AudioManager.AUDIOFOCUS_REQUEST_GRANTED) {
                            closePlayer(stop = false)
                            // Android 15 (target 35) grants focus only to the top app or a foreground service: retrying that never helps.
                            if (focusEligible()) continuation.resumeWithException(failure("phone playback refused: audio focus denied", "focus_denied", transient = true))
                            else continuation.resumeWithException(failure(HeadsetText.BACKGROUND_FOCUS, "background_focus"))
                            return@suspendCancellableCoroutine
                        }
                        var started = false
                        var confirmed = false
                        // The personal output is proven (Android's readback names exactly it) before the clip is made audible, and is
                        // watched for as long as it plays: any other route, a missing one or the output going away ends it, muted.
                        fun evaluate() {
                            if (bound == null || !continuation.isActive || closed) return
                            if (devices.outputs().none { it.sameDevice(bound) }) return fail(HeadsetText.PLAYBACK_LOST, "headset_lost")
                            val routed = created.routedDeviceId()
                            if (routed != null && routed != bound.id) return fail(HeadsetText.PLAYBACK_UNROUTED, "route_mismatch", transient = !confirmed)
                            if (confirmed && routed == null) return fail(HeadsetText.PLAYBACK_UNROUTED, "unrouted")
                            if (confirmed || !started || routed == null) return
                            confirmed = true
                            deadline?.let { main.removeCallbacks(it) }
                            tick?.let { main.removeCallbacks(it) }
                            if (devices.mediaSilent(bound)) return fail(HeadsetText.VOLUME_ZERO, "volume_zero")
                            if (cue.beforeOffer?.invoke() == false) return fail("audio offer revoked", "revoked")
                            if (runCatching { created.setMuted(false) }.isFailure) fail(HeadsetText.PLAYBACK_UNROUTED, "unrouted")
                        }
                        if (bound != null) {
                            if (runCatching { created.setMuted(true) }.isFailure) return@suspendCancellableCoroutine fail(HeadsetText.PLAYBACK_UNROUTED, "unrouted")
                            // The clip comes before the output: a player without a source takes neither an output nor a route watch.
                            runCatching { created.open(file.absolutePath) }.exceptionOrNull()?.let { return@suspendCancellableCoroutine notPlayable(it) }
                            if (!created.setPreferredDevice(bound.id)) return@suspendCancellableCoroutine fail(HeadsetText.PLAYBACK_UNROUTED, "route_rejected", transient = true)
                            watch = devices.watch { evaluate() }
                            // It may have gone between the first check and the watch.
                            if (devices.outputs().none { it.sameDevice(bound) }) return@suspendCancellableCoroutine fail(HeadsetText.PLAYBACK_LOST, "headset_lost")
                            routeWatch = runCatching { created.watchRoute({ evaluate() }, {
                                if (bound.type != android.media.AudioDeviceInfo.TYPE_BUILTIN_SPEAKER) fail(HeadsetText.PLAYBACK_LOST, "headset_lost")
                            }) }.getOrNull()
                                ?: return@suspendCancellableCoroutine fail(HeadsetText.PLAYBACK_UNROUTED, "unrouted")
                            // A loss delivered while the subscription was being made already ended it: nothing may start after it.
                            if (closed || !continuation.isActive) return@suspendCancellableCoroutine
                            val poll = object : Runnable {
                                override fun run() {
                                    evaluate()
                                    if (!confirmed && continuation.isActive && !closed) main.postDelayed(this, ROUTE_POLL_MS)
                                }
                            }
                            tick = poll
                            main.postDelayed(poll, ROUTE_POLL_MS)
                            val limit = Runnable { if (!confirmed) fail(HeadsetText.PLAYBACK_UNROUTED, "route_timeout", transient = true) }
                            deadline = limit
                            main.postDelayed(limit, ROUTE_CONFIRM_MS)
                        }
                        try {
                            fun startPlayer(onStarted: () -> Unit, onCompleted: () -> Unit, onError: (Int, Int) -> Unit) {
                                val authorize = cue.beforeOffer
                                if (bound == null && authorize != null) {
                                    created.playAuthorized(file.absolutePath,
                                        { continuation.isActive && !closed && authorize() },
                                        { fail("audio offer revoked", "revoked") }, onStarted, onCompleted, onError)
                                } else created.play(file.absolutePath, onStarted, onCompleted, onError)
                            }
                            startPlayer(onStarted = {
                                started = true
                                evaluate()
                            }, onCompleted = {
                                if (bound != null && !confirmed && continuation.isActive) {
                                    // Finished before the requested output was ever confirmed: nothing was audible, so it did not play.
                                    fail(HeadsetText.PLAYBACK_UNROUTED, "unrouted", transient = true)
                                } else {
                                    closePlayer(stop = false)
                                    if (continuation.isActive) {
                                        finished()
                                        continuation.resume(Unit)
                                    }
                                }
                            }, onError = { what, extra ->
                                closePlayer(stop = false)
                                if (continuation.isActive) {
                                    val message = "phone playback error $what/$extra"
                                    continuation.resumeWithException(failure(message, "player_error", transientPlayerError(what, extra)))
                                }
                            })
                        } catch (error: Exception) {
                            notPlayable(error)
                        }
                    }
                } finally {
                    // Every ending (done, error, focus, route, cancel) passes here: mute and stop first, then drop what listens.
                    closePlayer(stop = true)
                    tick?.let { main.removeCallbacks(it) }
                    deadline?.let { main.removeCallbacks(it) }
                    runCatching { routeWatch?.close() }
                    runCatching { watch?.close() }
                    focus?.let { runCatching { audioManager.abandonAudioFocusRequest(it) } }
                }
            }
        } finally {
            file.delete()
            PhoneApp.from(context).lastPhonePlaybackEndedAtMs = SystemClock.elapsedRealtime()
        }
    }

    companion object {
        const val ROUTE_POLL_MS = 100L
        const val ROUTE_CONFIRM_MS = 3000L

        /** MEDIA_ERROR_UNKNOWN / SERVER_DIED are worth another try; a malformed or unsupported file (MEDIA_ERROR_MALFORMED -1007, UNSUPPORTED -1010) is not. */
        internal fun transientPlayerError(what: Int, extra: Int): Boolean = (what == 1 || what == 100) && extra != -1007 && extra != -1010
    }
}
