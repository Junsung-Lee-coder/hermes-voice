package com.rumi.hermesvoice.watch

import androidx.test.ext.junit.runners.AndroidJUnit4
import com.rumi.hermesvoice.core.live.LiveDialogue
import com.rumi.hermesvoice.core.live.LiveEvent
import com.rumi.hermesvoice.core.live.WatchDirectLive
import org.json.JSONObject
import org.junit.Test
import org.junit.runner.RunWith
import java.util.Base64

@RunWith(AndroidJUnit4::class)
class WatchPublicCueLabJTest {
    @Test
    fun publicCue() = WatchLabJRun().publicCue()
}

/** In-memory parser and wire assertions. Live never calls this fixture. */
internal fun checkLabJOffline() {
    val origin = 100L
    val probe = WatchLabIProviderProbe(origin)
    val sink = LiveDialogue("offline-call", "offline-scope")
    var received = 0L
    var allowed = true
    fun observe(json: JSONObject) {
        received += 10
        probe.observe(json, origin + received, { allowed }) { fragment ->
            val wire = fragment.toWireEvent()
            check(wire.keys().asSequence().toSet() == setOf("type", "event_id", "delta", "start_ms", "end_ms"))
            check(WatchDirectLive.forwarded(wire.toString()))
            check((sink.receive(wire.toString()) as? LiveEvent.Transcript)?.fragment?.text == fragment.text)
            true
        }
    }
    fun event(type: String) = JSONObject().put("type", type)
    fun item(type: String, text: String) = event(type).put("item", JSONObject().put("text", text))
    observe(event("session.started"))
    observe(event("session.input_transcript.delta").put("event_id", "official-offline-event")
        .put("delta", "일").put("start_ms", 2).put("end_ms", 3).put("extra", "private-fixture"))
    observe(event("session.input_transcript.delta").put("event_id", "official-offline-second")
        .put("delta", "본의 수도").put("start_ms", 4).put("end_ms", 5))
    observe(item("output_transcript.added", "도"))
    observe(item("output_transcript.added", "쿄"))
    observe(event("turn.done").put("turn", JSONObject().put("role", "assistant").put("transcript", "도쿄")))
    observe(item("output_transcript.added", ""))
    observe(event("input_transcript.added").put("item", JSONObject().put("text", 12)))
    observe(item("private-fixture", "private-fixture"))
    allowed = false
    observe(event("response.output_audio_transcript.delta").put("item_id", "offline-item")
        .put("delta", "private-fixture"))
    probe.retire()
    allowed = true
    observe(item("output_transcript.added", "private-fixture"))

    val report = probe.report()
    val schemas = report.getJSONObject("schemas")
    check(schemas.getJSONObject("output_transcript.added.item_text").getInt("count") == 3)
    check(schemas.getJSONObject("session.input_transcript.delta.timed_delta").getLong("first_ms") == 20L)
    check(schemas.getJSONObject("input_transcript.added.invalid_schema").getInt("count") == 1)
    check(schemas.getJSONObject("response.output_audio_transcript.delta.delta").getLong("first_ms") == 100L)
    val relay = report.getJSONObject("watch_relay")
    check(relay.getJSONObject("input").let { it.getInt("count") == 2 && it.getBoolean("japan") && it.getBoolean("capital") })
    check(relay.getJSONObject("output").let { it.getInt("count") == 2 && it.getBoolean("tokyo") })
    check(!report.toString().contains("private-fixture") && !report.toString().contains("도쿄"))

    val mode = WatchLabHMode.REQUEST
    val trial = WatchLabReceiptTrial.J
    val nonce = "a".repeat(32)
    val wake = "루미야, 일본의 수도".toByteArray(Charsets.UTF_8)
    val digest = labSha256(wake)
    val encoded = Base64.getEncoder().encodeToString(wake)
    val approval = labSha256("watch46-public-live-v67-j:request:$nonce:none:$digest".toByteArray()).take(24)
    val approved = WatchLabHInput.authorized(mode, nonce, encoded, digest, approval, trial)
    check(approved.text.toByteArray(Charsets.UTF_8).contentEquals(wake))
    check(runCatching { WatchLabHInput.authorized(mode, nonce, encoded, digest, approval) }.isFailure)
}
