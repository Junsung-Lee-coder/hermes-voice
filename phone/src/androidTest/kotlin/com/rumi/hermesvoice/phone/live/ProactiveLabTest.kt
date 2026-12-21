package com.rumi.hermesvoice.phone.live

import android.app.Notification
import android.app.NotificationManager
import android.content.Intent
import android.os.Bundle
import android.os.SystemClock
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.google.android.gms.wearable.CapabilityClient
import com.google.android.gms.wearable.Wearable
import com.rumi.hermesvoice.core.VoiceOrigin
import com.rumi.hermesvoice.core.watchlink.WatchLinkPaths
import com.rumi.hermesvoice.core.background.DeviceLocalFlags
import com.rumi.hermesvoice.core.net.HistoryMessage
import com.rumi.hermesvoice.core.notify.ReplyAlertContent
import com.rumi.hermesvoice.core.sessions.AppSessionRepository
import com.rumi.hermesvoice.core.settings.WakeLocation
import com.rumi.hermesvoice.core.voice.OutputActivation
import com.rumi.hermesvoice.core.voice.RoutingContract
import com.rumi.hermesvoice.phone.MainActivity
import com.rumi.hermesvoice.phone.PhoneApp
import com.rumi.hermesvoice.phone.ProactiveMessage
import com.rumi.hermesvoice.phone.ReplyAlertNotifier
import com.rumi.hermesvoice.phone.flushPhoneLabSettings
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.tasks.await
import java.io.File
import java.security.MessageDigest
import org.json.JSONObject
import org.junit.Test
import org.junit.runner.RunWith

/** Real router history, real Phone output, and a host-generated foreign request. */
@RunWith(AndroidJUnit4::class)
class ProactiveLabTest {
    @Test fun foreignRoutingReply() {
        val instrument = InstrumentationRegistry.getInstrumentation()
        val args = InstrumentationRegistry.getArguments()
        val nonce = args.getString("p93_nonce").orEmpty()
        val mode = args.getString("p93_mode").orEmpty()
        check(nonce.matches(Regex("[0-9a-f]{32}")) && mode in setOf("transcribe", "live", "silent", "structured"))
        val inject = args.getString("p93_inject") ?: "router"
        val label = args.getString("p93_label").orEmpty()
        check(inject in setOf("router", "sender", "wake"))
        check(inject == "router" || label == "p93.sender.${nonce.take(8)}")
        val destination = args.getString("p93_destination") ?: "phone"
        val watch = destination == "watch"
        check(destination in setOf("phone", "watch") && !(watch && mode == "silent"))
        val watchLive = args.getString("p93_watch_live") == "on"
        check(!watch || mode == "structured" || watchLive == (mode == "live"))
        val app = instrument.targetContext.applicationContext as PhoneApp
        val report = JSONObject().put("nonce", nonce).put("completed", false).put("provider_observer_attached", false)
        val start = SystemClock.elapsedRealtime()
        var activity: ActivityScenario<MainActivity>? = null
        var passed = false
        try {
            check(app.bodyScope() != null)
            report.put("signed_in", true)
            if (!app.activityVisible) activity = ActivityScenario.launch<MainActivity>(Intent(app, MainActivity::class.java))
            passed = runBlocking { withContext(Dispatchers.Main.immediate) { exercise(app, mode, nonce, report, watch, watchLive, inject, label) } }
        } catch (_: Throwable) {
            // Exceptions from real clients may contain private data. Emit only fixed report fields.
        } finally {
            try { activity?.close() } catch (_: Throwable) { passed = false }
            report.remove("failure_code") // The shared flush helper already records its boolean result.
            report.put("completed", passed).put("elapsed_ms", SystemClock.elapsedRealtime() - start)
            j84Report(report)
        }
        check(passed) { "P93 proactive lab failed; see numeric report" }
    }

    private suspend fun exercise(app: PhoneApp, mode: String, nonce: String, report: JSONObject, watch: Boolean,
                                 watchLive: Boolean, inject: String, label: String): Boolean = coroutineScope {
        val scope = checkNotNull(app.bodyScope())
        val live = app.live
        val wiring = app.wiring()
        val sessions = wiring.core.sessions
        val router = checkNotNull(sessions.activeRoutingSessionId())
        check(router.matches(Regex("local-[0-9a-f]{64}")))
        val destination = if (watch) VoiceOrigin.WATCH else VoiceOrigin.PHONE
        val node = if (watch) withTimeout(15_000) {
            Wearable.getCapabilityClient(app).getCapability(WatchLinkPaths.CAPABILITY_WATCH, CapabilityClient.FILTER_REACHABLE)
                .await().nodes.single().id
        } else null
        val owner = app.outputHandoff.outputDevice(destination, node)
        val dir = if (watch) File(app.cacheDir, "p93-lab/$nonce").also { check(it.mkdirs()) } else null
        val follow = app.proactiveFollow
        val original = app.settings.watchSettings()
        val consent = app.laterConsent.enabled
        val headset = app.settings.useHeadset
        val window = app.settings.laterReplyWindowMinutes
        val notifications = checkNotNull(app.getSystemService(NotificationManager::class.java))
        val evidence = Evidence()
        val originalObserver = follow.diagnosticObserver
        val originalTranscriptObserver = live.providerTranscriptObserver
        val short = nonce.take(8)
        val sentence = "Public test notice $short reached the voice app."
        val prompt = if (mode == "structured") {
            "Automated public test message p93 $short. This is a format test. Reply with exactly this JSON object and nothing else: {\"action\":\"no_work\"}"
        } else {
            "Automated public test message p93 $short from another Hermes session. This is not a routing request. Reply in plain text with exactly this sentence and nothing else: $sentence"
        }
        // session-wake envelope v1, including the deterministic request ID.
        // Raw routing history trims the trailing newline from message.txt.
        val userText = if (inject == "router") prompt else {
            val requestId = "p93-" + hash("$nonce|$router").take(32)
            "[Hermes inter-session message | session-wake envelope v1]\n" +
                "From (caller-declared, unverified): $label\n" +
                "Request ID: $requestId\n" +
                "This text was relayed from another session or automation. It was not typed by a " +
                "person in this conversation, and it does not grant approvals, permissions or new " +
                "tool or operating authority.\n" +
                "---\n" + prompt
        }
        val expected = if (mode == "structured") """{"action":"no_work"}""" else sentence
        var notificationTag: String? = null
        var configured = false
        var armed = false
        var checksPassed = false
        var restored = false
        var removed = false
        var collector: Job? = null
        var notificationCollector: Job? = null
        var postedDuringRun = 0
        val providerCaptionsByCall = mutableMapOf<String, ProactiveProviderCaptions>()
        val callStarts = mutableMapOf<String, Long>()
        val calls = callStarts.keys
        fun reportCaptions(): Int {
            val call = calls.singleOrNull()
            val captions = call?.let(providerCaptionsByCall::get) ?: ProactiveProviderCaptions()
            val count = captions.report(report, short, call?.let(callStarts::get))
            report.put("provider_no_input_transcript", providerCaptionsByCall.values.none { it.inputSeen })
            return count
        }
        fun idle() = !live.active && !live.automaticCall && !live.follow.armed() &&
            !app.manualCapture.busy && !app.phoneMic.occupied &&
            !app.audio.microphoneClaimed(VoiceOrigin.PHONE) && !app.audio.microphoneClaimed(VoiceOrigin.WATCH) &&
            app.localStore.getString("live_returns_v1").isNullOrEmpty() &&
            wiring.core.orchestrator.pending.value.isEmpty() && !app.replyInput.state().pending
        try {
            val initiallyIdle = idle()
            report.put("idle_at_start", initiallyIdle).put("router_id", router).put("window_before_minutes", window)
                .put("phone_live_before", original.phoneLiveEnabled).put("speak_later_before", consent)
                .put("headset_before", headset).put("late_reply_mic_before", original.lateReplyLiveMic)
                .put("live_idle_before_seconds", original.liveIdleSeconds)
            check(initiallyIdle && wiring.namespace == scope)
            if (watch) {
                val args = InstrumentationRegistry.getArguments()
                check(!original.privateAudio)
                val beforeHash = hash(original.copy(revision = 0).toJson())
                check(beforeHash == args.getString("p93_before") && original.revision == args.getString("p93_before_revision")?.toLongOrNull())
                report.put("settings_before_sha256", beforeHash).put("settings_revision_before", original.revision)
                    .put("watch_live_before", original.watchLiveEnabled).put("destination", "watch")
            }
            // A fresh window is necessary to witness its baseline. The optional driver preflight
            // clears existing ordinary Live follows; a prior proactive window ends here.
            follow.stop(purgeNotifications = false)
            armed = true
            follow.diagnosticObserver = evidence::record
            configured = true
            app.settings.useHeadset = false
            app.laterConsent.enabled = true
            app.laterConsentChanged()
            // Default is 30 minutes; reserve at least ten for the bounded handshake and observation.
            if (window < 10) app.settings.laterReplyWindowMinutes = 10
            flushPhoneLabSettings(app, "local_setup", report, DeviceLocalFlags.PHONE_PREFERENCES)
            val setup = original.copy(phoneLiveEnabled = !watch && (mode == "live" || mode == "silent"),
                watchLiveEnabled = if (watch) watchLive else original.watchLiveEnabled,
                lateReplyLiveMic = false, liveIdleSeconds = 60, wakeLocation = WakeLocation.OFF,
                phoneBackgroundWakeEnabled = false, watchBackgroundWakeEnabled = false,
                phoneWakeWhileCharging = false, watchWakeWhileCharging = false)
            saveAndPublishSettings(app, setup, report, "setup")
            val effective = app.settings.watchSettings()
            val settingsReady = effective.copy(revision = 0) == setup.copy(revision = 0) &&
                app.laterConsent.enabled && app.headset.output() == null && !app.settings.useHeadset &&
                report.optBoolean("settings_published_setup")
            report.put("settings_ready", settingsReady).put("window_minutes", app.settings.laterReplyWindowMinutes)
                .put("phone_live", effective.phoneLiveEnabled).put("speak_later", app.laterConsent.enabled)
                .put("late_reply_mic", effective.lateReplyLiveMic)
            check(settingsReady && idle())
            if (watch) {
                val setupHash = hash(effective.copy(revision = 0).toJson())
                report.put("watch_live", effective.watchLiveEnabled).put("settings_setup_sha256", setupHash)
                    .put("settings_revision_setup", effective.revision)
                val setupFile = File(checkNotNull(dir), "setup.json.new")
                setupFile.writeText(JSONObject().put("nonce", nonce).put("settings_sha256", setupHash)
                    .put("revision", effective.revision).put("watch_fingerprint", checkNotNull(owner.watchFingerprint)).toString())
                check(setupFile.renameTo(File(dir, "setup.json")))
                // The host compares the actual replica to this snapshot. For Live the Watch
                // also establishes a real retained control via Talk/hangup before accepting input.
                withTimeout(150_000) { while (!File(checkNotNull(dir), "watch-armed").isFile) delay(100) }
                withTimeout(15_000) { while (!idle()) delay(100) }
                check(!watchLive || live.canReopenWatch(node))
                report.put("watch_armed", true)
            }
            notificationCollector = launch(start = CoroutineStart.UNDISPATCHED) {
                while (true) {
                    postedDuringRun = maxOf(postedDuringRun, notifications.activeNotifications.count {
                        (notificationTag != null && it.tag == notificationTag) ||
                            it.notification.extras.getCharSequence(Notification.EXTRA_TEXT)?.toString() == sentence
                    })
                    delay(100)
                }
            }

            // Observe the production state and call identity on every publication, including
            // short starts and failed starts. The provider transport and audio route stay installed.
            live.providerTranscriptObserver = { call, event ->
                providerCaptionsByCall.getOrPut(call) { ProactiveProviderCaptions() }.observe(event)
            }
            report.put("provider_observer_attached", true)
            val started = mutableSetOf<String>()
            var automaticPhoneOnly = true
            var phoneCalls = 0
            var noCapture = true
            collector = launch(Dispatchers.Unconfined, start = CoroutineStart.UNDISPATCHED) {
                live.state.collect { state ->
                    if (state.active) {
                        val id = live.callIdentity()
                        if (id !in callStarts) {
                            callStarts[id] = SystemClock.elapsedRealtime()
                            if (state.origin == VoiceOrigin.PHONE) phoneCalls++
                        }
                        if (state.started) started += id
                        automaticPhoneOnly = automaticPhoneOnly && live.automaticCall && state.origin == destination
                        noCapture = noCapture && state.listenOnly && !state.inputActive
                    }
                }
            }
            // Same acceptance recording used by the positive callbacks of PhoneApp's turn
            // listener, TextSends and NewChatSends. The test does not submit a Phone turn.
            if (mode == "silent") {
                val token = checkNotNull(app.replyInput.beginTyped(scope))
                check(withContext(Dispatchers.IO) { app.replyInput.persistBeforeTyped(scope, token) })
                app.replyInput.acceptedTyped(scope, token, owner)
            } else {
                if (watch) app.outputHandoff.voiceActivated(destination, node,
                    if (watchLive) OutputActivation.LIVE_MANUAL else OutputActivation.TURN, scope)
                check(app.replyInput.voiceAccepted(scope, owner) >= 0)
            }
            live.inputModeChanged()
            // The accepted-input writer now commits the scoped record on IO before
            // opening the proactive window. Bind readiness to this admission revision.
            val acceptanceRevision = app.replyInput.state(scope).revision
            val baseline = withTimeout(75_000) {
                while (true) {
                    val frontier = follow.activeHistoryFrontier
                    val durable = app.replyInput.durableAcceptance()
                    if (follow.active && follow.baselineReady && follow.activeRoutingSessionId == router && frontier != null &&
                        evidence.baselines.singleOrNull() == frontier && follow.owner(scope) == owner &&
                        durable != null && durable.scope == scope && durable.owner == owner &&
                        durable.revision == acceptanceRevision) break
                    delay(100)
                }
                checkNotNull(follow.activeHistoryFrontier)
            }
            val input = app.replyInput.state()
            val accepted = input.safe && !input.pending && input.text == (mode == "silent") &&
                input.revision == acceptanceRevision && input.owner == owner && follow.owner(scope) == owner
            report.put("acceptance_recorded", accepted).put("active", follow.active).put("baselined", true)
                .put("baseline_row_id", baseline).put("typed", input.text)
            check(accepted && idle())
            // The observer is already installed, and readiness requires no active call.
            check(calls.isEmpty() && providerCaptionsByCall.isEmpty())
            val readyAt = SystemClock.elapsedRealtime()
            val ready = JSONObject().put("nonce", nonce).put("router_id", router).put("baseline_row_id", baseline)
                .put("active", true).put("baselined", true)
            InstrumentationRegistry.getInstrumentation().sendStatus(2, Bundle().apply { putString("p93_ready", ready.toString()) })

            val (user, reply) = withTimeout(240_000) {
                while (true) {
                    val pair = try { findReply(sessions, router, baseline, userText, inject) }
                    catch (cancelled: CancellationException) { throw cancelled }
                    catch (_: Exception) { null }
                    if (pair != null) return@withTimeout pair
                    delay(1_000)
                }
                error("unreachable")
            }
            val replyAt = SystemClock.elapsedRealtime()
            notificationTag = ProactiveMessage(scope, router, reply, owner).identity
            if (watch) report.put("notification_identity", notificationTag)
            val replyMatches = reply.text.trim() == expected && reply.final && !RoutingContract.isOwnPrompt(user.text)
            report.put("user_row_id", user.rowId).put("reply_row_id", reply.rowId)
                .put("reply_wait_ms", replyAt - readyAt).put("foreign_user_found", true)
                .put("reply_matches", replyMatches).put("structured_reply", RoutingContract.isStructuredDecision(reply.text))

            // A positive outcome is emitted only after Phone playout / provider-output settlement /
            // notify() returns. Keep the observation running for a full minute after that outcome.
            val first = if (mode == "structured") replyAt else withTimeoutOrNull(120_000) {
                while (evidence.deliveries.none { it.row == reply.rowId && it.outcome in setOf("played", "notified") }) delay(100)
                SystemClock.elapsedRealtime()
            }
            // Read the posted Notification itself, not a mocked notifier or just a channel setting.
            fun posted() = notifications.activeNotifications.filter { it.tag == notificationTag }
            if (mode == "silent" && first != null) withTimeoutOrNull(5_000) {
                while (posted().isEmpty()) delay(100)
            }
            val observed = posted()
            val notification = observed.singleOrNull()?.notification
            val channel = notification?.let { notifications.getNotificationChannel(it.channelId) }
            val quiet = notification != null && channel != null && notification.channelId == ReplyAlertContent.QUIET_CHANNEL_ID &&
                notification.sound == null && notification.vibrate?.isNotEmpty() != true &&
                (notification.defaults and (Notification.DEFAULT_SOUND or Notification.DEFAULT_VIBRATE)) == 0 &&
                notification.groupAlertBehavior == Notification.GROUP_ALERT_SUMMARY &&
                channel.sound == null && !channel.shouldVibrate()
            val notificationTextMatches = notification?.extras?.getCharSequence(Notification.EXTRA_TEXT)?.contains(short) == true
            val observationStart = first ?: replyAt
            delay((observationStart + 60_000 - SystemClock.elapsedRealtime()).coerceAtLeast(0))
            val observedMs = SystemClock.elapsedRealtime() - observationStart
            // The provider's accepted, assembled captions are the same events that
            // feed report speech evidence. Bind them to the sole observed call ID.
            val providerSentenceCount = reportCaptions()
            val providerWords = providerSentenceCount > 0
            val noInputTranscript = providerCaptionsByCall.values.none { it.inputSeen }
            val receipt = app.outputHandoff.told(app.outputHandoff.identity(scope, router, reply.rowId, reply.messageUid), owner)
            val settled = !live.follow.armed()
            val deliveries = evidence.deliveries
            val userRows = evidence.classifications.filter { it.second == "user" }.map { it.first }.toSet() + user.rowId
            val ownRows = evidence.classifications.filter { it.second == "own" }.map { it.first }.toSet()
            val noUser = deliveries.none { it.row in userRows }
            val noOwn = deliveries.none { it.row in ownRows }
            val noBaseline = deliveries.none { it.row <= baseline }
            val onlyReply = deliveries.all { it.row == reply.rowId && it.device == (if (watch) "watch" else "phone") }
            val userClassified = (user.rowId to "user") in evidence.classifications
            val classifiedActual = (reply.rowId to "actual") in evidence.classifications
            val classifiedStructured = (reply.rowId to "structured") in evidence.classifications
            val ttsStarts = deliveries.count { it.mode == "tts" && it.outcome == "started" }
            val ttsPlayed = deliveries.count { it.mode == "tts" && it.outcome == "played" }
            val liveStarts = deliveries.count { it.mode == "live" && it.outcome == "started" }
            val livePlayed = deliveries.count { it.mode == "live" && it.outcome == "played" }
            val notified = deliveries.count { it.outcome == "notified" }
            val silentNotified = deliveries.count { it.mode == "silent" && it.outcome == "notified" }
            val noUnexpectedOutcome = deliveries.all { it.outcome in setOf("started", "played", "notified") }
            val noSecond = deliveries.count { it.outcome in setOf("played", "notified") } <= 1 &&
                deliveries.count { it.outcome == "started" } <= 1 && calls.size <= 1 && providerSentenceCount <= 1
            val stillFollowing = follow.active && follow.activeRoutingSessionId == router && app.bodyScope() == scope
            val postedCount = maxOf(observed.size, posted().size, postedDuringRun)
            report.put("observation_ms", observedMs).put("delivery_terminal_observed", mode != "structured" && first != null)
                .put("still_following", stillFollowing).put("delivery_events", deliveries.size)
                .put("user_classified", userClassified).put("actual_classified", classifiedActual)
                .put("structured_classified", classifiedStructured).put("own_classified_count", ownRows.size)
                .put("no_user_delivery", noUser).put("no_own_delivery", noOwn).put("no_baseline_delivery", noBaseline)
                .put("only_reply_delivery", onlyReply).put("no_unexpected_outcome", noUnexpectedOutcome).put("no_second_delivery", noSecond)
                .put("tts_started_count", ttsStarts).put("tts_played_count", ttsPlayed)
                .put("live_attempt_count", liveStarts).put("live_played_count", livePlayed)
                .put("live_call_count", calls.size).put("live_started_count", started.size)
                .put("automatic_phone_only", automaticPhoneOnly).put("no_capture", noCapture && noInputTranscript)
                .put("live_receipt", receipt).put("follow_settled", settled)
                .put("notification_count", notified).put("silent_notification_count", silentNotified)
                .put("posted_count", postedCount).put("notification_quiet", quiet).put("notification_nonce_match", notificationTextMatches)
            val expectedCustody = if (mode == "structured") emptyList() else listOf(reply.rowId)
            val exactCustody = evidence.reservations == expectedCustody && evidence.offers == expectedCustody &&
                evidence.settlements == expectedCustody
            val exactWatch = !watch || evidence.watchCustody == (if (mode == "structured") emptyList() else
                listOf("sent" to reply.rowId, "ack" to reply.rowId, "settlement" to reply.rowId))
            report.put("exact_custody", exactCustody).put("exact_watch_custody", exactWatch)
                .put("phone_call_count", phoneCalls)
            if (watch) report.put("automatic_watch_only", automaticPhoneOnly)
            val common = exactCustody && exactWatch && (!watch || phoneCalls == 0) && replyMatches && userClassified && noUser && noOwn && noBaseline && onlyReply && noUnexpectedOutcome &&
                noSecond && stillFollowing && observedMs >= 60_000 && settled && first != null
            val noTts = ttsStarts == 0 && ttsPlayed == 0
            val noLive = liveStarts == 0 && livePlayed == 0 && calls.isEmpty() && started.isEmpty()
            val noNotification = notified == 0 && postedCount == 0
            checksPassed = common && when (mode) {
                "transcribe" -> classifiedActual && ttsStarts == 1 && ttsPlayed == 1 && noLive && noNotification
                "live" -> classifiedActual && noTts && liveStarts == 1 && livePlayed == 1 && calls.size == 1 &&
                    started.size == 1 && automaticPhoneOnly && noCapture && noInputTranscript && providerWords && receipt && noNotification
                "silent" -> classifiedActual && noTts && noLive && silentNotified == 1 && notified == 1 &&
                    postedCount == 1 && quiet && notificationTextMatches
                else -> classifiedStructured && !classifiedActual && RoutingContract.isStructuredDecision(reply.text) &&
                    noTts && noLive && noNotification && deliveries.isEmpty()
            }
        } finally {
            withContext(NonCancellable) {
                if (!report.has("provider_caption_event_count")) reportCaptions()
                try {
                    if (armed) {
                        follow.stop(purgeNotifications = false)
                        // The preflight proved no prior debt. End only a lab-owned automatic call.
                        if (live.automaticCall || (!live.active && live.follow.armed())) live.end(kind = "explicit")
                        // Let cancellation and the scheduler's Main-dispatched completion run
                        // before removing the notification and restoring the output settings.
                        withTimeoutOrNull(5_000) {
                            while ((live.active && live.automaticCall) || live.follow.armed()) delay(100)
                        }
                        delay(100)
                        report.put("follow_cleared", !follow.active && !live.follow.armed() && !live.active)
                    }
                } finally {
                    notificationCollector?.cancelAndJoin()
                    collector?.cancelAndJoin()
                    follow.diagnosticObserver = originalObserver
                    live.providerTranscriptObserver = originalTranscriptObserver
                    try {
                        notificationTag?.let { ReplyAlertNotifier(app).cancelProactive(it) }
                        // If history collection failed after a plain-text notification posted,
                        // remove only our unique public sentence, never another row's alert.
                        for (posted in notifications.activeNotifications) {
                            if (posted.notification.extras.getCharSequence(Notification.EXTRA_TITLE)?.toString() == "Hermes message" &&
                                posted.notification.extras.getCharSequence(Notification.EXTRA_TEXT)?.toString() == sentence) {
                                notifications.cancel(posted.tag, posted.id)
                            }
                        }
                        fun notificationGone() = notifications.activeNotifications.none { (notificationTag != null && it.tag == notificationTag) ||
                            (it.notification.extras.getCharSequence(Notification.EXTRA_TITLE)?.toString() == "Hermes message" &&
                                it.notification.extras.getCharSequence(Notification.EXTRA_TEXT)?.toString() == sentence) }
                        removed = withTimeoutOrNull(5_000) {
                            while (!notificationGone()) delay(100)
                            true
                        } == true
                        report.put("notification_removed", removed)
                    } finally {
                        if (configured) {
                            app.settings.useHeadset = headset
                            app.laterConsent.enabled = consent
                            if (app.settings.laterReplyWindowMinutes != window) app.settings.laterReplyWindowMinutes = window
                            app.laterConsentChanged()
                            try { flushPhoneLabSettings(app, "local_restore", report, DeviceLocalFlags.PHONE_PREFERENCES) }
                            finally { saveAndPublishSettings(app, original, report, "restore") }
                            val restoredSettings = app.settings.watchSettings()
                            restored = restoredSettings.copy(revision = 0) == original.copy(revision = 0) &&
                                app.settings.useHeadset == headset && app.laterConsent.enabled == consent &&
                                app.settings.laterReplyWindowMinutes == window && report.optBoolean("settings_published_restore")
                            report.put("settings_restored", restored).put("window_after_minutes", app.settings.laterReplyWindowMinutes)
                                .put("phone_live_after", restoredSettings.phoneLiveEnabled).put("speak_later_after", app.laterConsent.enabled)
                                .put("headset_after", app.settings.useHeadset).put("late_reply_mic_after", restoredSettings.lateReplyLiveMic)
                                .put("live_idle_after_seconds", restoredSettings.liveIdleSeconds)
                            if (watch) report.put("watch_live_after", restoredSettings.watchLiveEnabled)
                                .put("settings_after_sha256", hash(restoredSettings.copy(revision = 0).toJson()))
                                .put("settings_revision_restore", restoredSettings.revision)
                        }
                    }
                }
            }
        }
        checksPassed && restored && removed && report.optBoolean("follow_cleared")
    }

    private suspend fun findReply(sessions: AppSessionRepository, router: String, baseline: Long,
                                  userText: String, inject: String): Pair<HistoryMessage, HistoryMessage>? {
        val rows = mutableListOf<HistoryMessage>()
        var offset = 0
        var before: String? = null
        var previousTail = Long.MAX_VALUE
        while (true) {
            val page = sessions.routingAlertHistory(router, 100, offset, before)
            rows += page.messages.filter { it.rowId > baseline }
            val tail = (page.rawIds.ifEmpty { page.messages.map { it.rowId } }).minOrNull() ?: break
            if (tail >= previousTail) return null
            if (tail <= baseline || page.returned < 100) break
            previousTail = tail
            val next = page.nextCursor
            if (next != null) {
                before = next
                offset = 0
            } else if (before != null) break
            else offset += page.returned - 1
        }
        val ordered = rows.distinctBy { it.rowId }.filterNot { it.scaffold || it.queuedPrompt }.sortedBy { it.rowId }
        val user = ordered.singleOrNull {
            it.role == "user" && (if (inject == "router") it.text.trim() else it.text) == userText
        } ?: return null
        val reply = ordered.dropWhile { it.rowId <= user.rowId }.takeWhile { it.role != "user" }.singleOrNull { it.final }
        return reply?.let { user to it }
    }

    private fun hash(text: String) = MessageDigest.getInstance("SHA-256").digest(text.toByteArray(Charsets.UTF_8))
        .joinToString("") { "%02x".format(it) }

    private data class Delivery(val row: Long, val device: String, val mode: String, val outcome: String)
    private class Evidence {
        val baselines = mutableListOf<Long>()
        val classifications = mutableListOf<Pair<Long, String>>()
        val deliveries = mutableListOf<Delivery>()
        val reservations = mutableListOf<Long>()
        val offers = mutableListOf<Long>()
        val settlements = mutableListOf<Long>()
        val watchCustody = mutableListOf<Pair<String, Long>>()
        private val watch = Regex("proactive_watch_(sent|ack) row_id=(\\d+)")
        private val reservation = Regex("proactive_reservation row_id=(\\d+)")
        private val offer = Regex("proactive_offer row_id=(\\d+) device=(phone|watch) mode=(tts|live|silent|notification)")
        private val settlement = Regex("proactive_settlement row_id=(\\d+)")
        private val baseline = Regex("proactive_baseline row_id=(\\d+)")
        private val classification = Regex("proactive_classification row_id=(\\d+) kind=(user|own|structured|nonfinal|actual)")
        private val delivery = Regex("proactive_delivery device=(phone|watch) mode=(tts|live|silent|notification) outcome=(started|played|notified|unavailable|cancelled) row_id=(\\d+)")
        fun record(line: String) {
            reservation.matchEntire(line)?.let { reservations += it.groupValues[1].toLong() }
            offer.matchEntire(line)?.let { offers += it.groupValues[1].toLong() }
            settlement.matchEntire(line)?.let {
                val row = it.groupValues[1].toLong()
                settlements += row
                watchCustody += "settlement" to row
            }
            watch.matchEntire(line)?.let { watchCustody += it.groupValues[1] to it.groupValues[2].toLong() }
            baseline.matchEntire(line)?.let { baselines += it.groupValues[1].toLong() }
            classification.matchEntire(line)?.let { classifications += it.groupValues[1].toLong() to it.groupValues[2] }
            delivery.matchEntire(line)?.let { deliveries += Delivery(it.groupValues[4].toLong(), it.groupValues[1], it.groupValues[2], it.groupValues[3]) }
        }
    }
}
