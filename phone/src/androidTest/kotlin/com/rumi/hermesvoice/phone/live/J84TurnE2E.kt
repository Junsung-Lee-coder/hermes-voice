package com.rumi.hermesvoice.phone.live

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.rumi.hermesvoice.core.SpokenRole
import com.rumi.hermesvoice.core.VoiceOrigin
import com.rumi.hermesvoice.core.audio.PcmCaptureLoop
import com.rumi.hermesvoice.core.sessions.AppSources
import com.rumi.hermesvoice.core.sessions.RouterRuntime
import com.rumi.hermesvoice.core.voice.AssembledRoute
import com.rumi.hermesvoice.core.voice.PlaybackSink
import com.rumi.hermesvoice.core.voice.ResponseDecision
import com.rumi.hermesvoice.core.voice.VoiceTurnListener
import com.rumi.hermesvoice.core.voice.VoiceTurnOutcome
import com.rumi.hermesvoice.core.voice.VoiceTurnRequest
import com.rumi.hermesvoice.core.voice.VoiceTurnStage
import com.rumi.hermesvoice.phone.PhoneApp
import com.rumi.hermesvoice.phone.flushPhoneLabSettings
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Test
import org.junit.runner.RunWith
import java.util.UUID

@RunWith(AndroidJUnit4::class)
class J84TurnE2E {
    @Test fun talk() {
        val report = JSONObject().put("variant", "turn_e2e")
            .put("input_gate", "NOT_REACHED").put("stt_length", 0)
            .put("stt_has_gold", false).put("stt_has_key", false)
            .put("reply_length", 0).put("reply_received", false).put("prompt_accepted", false)
        var infrastructureFailure: String? = null
        try {
            val instrument = InstrumentationRegistry.getInstrumentation()
            check(InstrumentationRegistry.getArguments().getString("j84_variant") == "turn_e2e")
            val wav = checkNotNull(PcmCaptureLoop.wav(readJ84Cue(instrument.context.assets), sampleRate = J84_CUE_RATE))
            val app = instrument.targetContext.applicationContext as PhoneApp
            runBlocking { withContext(Dispatchers.Main.immediate) { runTurn(app, wav, report) } }
        } catch (error: Exception) {
            infrastructureFailure = liveSessionFailureCause(error)
            report.put("failure_code", infrastructureFailure)
        } finally {
            j84Report(report)
        }
        check(infrastructureFailure == null) { "J84 Turn E2E failed ($infrastructureFailure)" }
    }

    private suspend fun runTurn(app: PhoneApp, wav: ByteArray, report: JSONObject) {
        check(!app.live.state.value.active && !app.manualCapture.busy)
        val routing = app.settings.routingEnabled
        val headset = app.settings.useHeadset
        val selection = app.selectedConversationId
        val stages = JSONArray()
        report.put("stages", stages)
        var lastStage = "INPUT_GATE"
        try {
            app.settings.routingEnabled = true
            app.settings.useHeadset = false
            flushPhoneLabSettings(app, "setup", report)
            app.selectedConversationId = null
            val capture = checkNotNull(app.voiceCapture())
            val wiring = capture.wiring
            val registry = wiring.core.sessions.registry
            val previousRouter = registry.router()?.storedSessionId
            val listener = object : VoiceTurnListener {
                override fun onAccepted(turnId: String, origin: VoiceOrigin) {
                    report.put("input_gate", "USABLE")
                    lastStage = "ROUTER_ENSURE"
                    stages.put(lastStage)
                }

                override fun onStage(turnId: String, stage: VoiceTurnStage) {
                    stages.put(stage.name)
                    if (stage == VoiceTurnStage.CREATING) report.put("routing_action", "create")
                    if (stage == VoiceTurnStage.TRANSCRIBING) report.put("stt_started", true)
                    lastStage = stage.name
                }

                override fun onTranscribed(turnId: String, text: String) {
                    report.put("stt_length", text.length).put("stt_has_gold", "황금" in text).put("stt_has_key", "열쇠" in text)
                }

                override fun onRouted(route: AssembledRoute) {
                    report.put("routing_action", if (route.created) "create" else "route")
                        .put("destination_ready", true).put("destination_created", route.created)
                }

                override fun onSubmitted(route: AssembledRoute) { report.put("prompt_accepted", true) }

                override fun onResponse(turnId: String, decision: ResponseDecision) {
                    if (decision.role == SpokenRole.FINAL)
                        report.put("reply_received", true).put("reply_length", decision.text.length)
                }
            }
            val outcome = withTimeoutOrNull(180_000) {
                wiring.core.orchestrator.run(VoiceTurnRequest(UUID.randomUUID().toString(), VoiceOrigin.PHONE, wav,
                    "audio/wav", PlaybackSink { _, _ -> }, listener = listener, routing = capture.routing,
                    deliveryCurrent = { capture.isCurrent() }))
            }
            when (outcome) {
                null -> report.put("failure_stage", lastStage).put("failure_code", "TIMEOUT")
                VoiceTurnOutcome.NoSpeech -> {
                    if (report.optString("input_gate") != "USABLE") report.put("input_gate", "REFUSED")
                    report.put("failure_stage", lastStage).put("failure_code", "NO_SPEECH")
                }
                is VoiceTurnOutcome.NotAdmitted -> report.put("failure_stage", lastStage).put("failure_code", "ADMISSION_REFUSED")
                is VoiceTurnOutcome.NotDelivered -> {
                    val code = failureCode(outcome.reason) ?: outcome.diagCause?.name ?: "NOT_DELIVERED"
                    report.put("failure_stage", lastStage).put("failure_code", code)
                        .put("diag_stage", outcome.diagStage?.name ?: JSONObject.NULL)
                        .put("http_status", outcome.diagStatus ?: JSONObject.NULL)
                }
                is VoiceTurnOutcome.RoutingRejected -> report.put("routing_action", "rejected")
                    .put("failure_stage", "ROUTING").put("failure_code", failureCode(outcome.reason) ?: "ROUTING_REJECTED")
                is VoiceTurnOutcome.DeliveredUnattributed ->
                    report.put("failure_stage", "RECEIVE").put("failure_code", "UNATTRIBUTED")
                is VoiceTurnOutcome.DeliveredResponseFailed -> report.put("failure_stage", outcome.diagStage?.name ?: "RECEIVE")
                    .put("failure_code", outcome.diagCause?.name ?: "RESPONSE_FAILED")
                is VoiceTurnOutcome.Completed -> report.put("completed", true)
                VoiceTurnOutcome.Stopped -> report.put("failure_stage", lastStage).put("failure_code", "STOPPED")
                is VoiceTurnOutcome.Duplicate -> report.put("failure_stage", lastStage).put("failure_code", "DUPLICATE")
            }
            val router = registry.router()
            report.put("router", if (router == null) "ABSENT" else if (router.storedSessionId == previousRouter) "REUSED" else "CREATED")
            report.put("router_model_pinned", router?.modelSpec == RouterRuntime.LUNA_LOW.key)
            if (router != null) {
                val source = withTimeoutOrNull(5_000) {
                    runCatching { wiring.dashboard.getSession(router.storedSessionId)?.createdSource }.getOrNull()
                }
                report.put("router_created_source", when (source) {
                    AppSources.ROUTER, AppSources.CANONICAL_ROUTER, "tool" -> source
                    null -> JSONObject.NULL
                    else -> "OTHER"
                })
            }
        } finally {
            app.settings.routingEnabled = routing
            app.settings.useHeadset = headset
            app.selectedConversationId = selection
            flushPhoneLabSettings(app, "restore", report)
        }
    }

    private fun failureCode(reason: String): String? = listOf(
        "router_create_refused", "router_create_unknown", "router_create_failed",
        "routing_reply_missing", "routing_invalid_json", "routing_action_unknown",
        "create_ambiguous", "create_failed", "create_unverified", "create_limit", "create_unavailable",
    ).firstOrNull { it in reason }
}
