package com.rumi.hermesvoice.watch

import android.content.res.AssetManager
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.rumi.hermesvoice.core.live.WatchDirectLive
import org.json.JSONObject
import org.junit.Test
import org.junit.runner.RunWith
import java.io.DataInputStream

@RunWith(AndroidJUnit4::class)
class WatchPublicCueLabMTest {
    @Test
    fun publicCue() = WatchLabJRun(WatchLabReceiptTrial.M).publicCue()
}

private const val M_BARE_WAKE_SHA = "3307b62ec060b5b84bfc4e1e92f47c7dd907dfbae7cd19d71fb1871cbb5d418b"
private const val M_REQUEST_WAKE_SHA = "d532304d3102aa101ef8a0594bce443e34682a572ed10607b87761788fd94442"

internal enum class WatchLabMSlot(
    val arg: String,
    val mode: WatchLabHMode,
    val cueSha: String,
    val wakeSha: String,
    val cueBytes: Int,
) {
    SEED("seed", WatchLabHMode.BARE, "35908d394ae6eddf367b7a22ead1cd56f0e83204cecfe7198700c1021ca03747", M_BARE_WAKE_SHA, 960_000),
    RECALL("recall", WatchLabHMode.BARE, "ca9cf32d476cb62ba9e794837d42cd9175bcec3a92fac8721ee50efe21893b7c", M_BARE_WAKE_SHA, 960_000),
    REQUEST("request", WatchLabHMode.REQUEST, "none", M_REQUEST_WAKE_SHA, 0);

    fun readCue(assets: AssetManager): ByteArray = if (this == REQUEST) byteArrayOf()
        else readCue(assets, "watch-public-cue/${WatchLabReceiptTrial.M.id}/$arg.pcm", cueBytes, cueSha)
}

internal fun readCue(assets: AssetManager, path: String, size: Int, sha: String): ByteArray =
    ByteArray(size).also { bytes ->
        DataInputStream(assets.open(path)).use {
            it.readFully(bytes)
            check(it.read() == -1) { "Unexpected public cue length" }
        }
        check(labSha256(bytes) == sha) { "Public cue hash mismatch" }
    }

internal fun checkLabMOffline() {
    val probe = WatchLabIProviderProbe(0, reportSemantics = true)
    val relay = WatchDirectLive.EventRelay(0, normalizeTranscripts = true)
    fun observe(event: JSONObject, allowed: Boolean = true) {
        if (!allowed) return
        val upstream = relay.forwardAll(event.toString(), 1)
        check(upstream.all(WatchDirectLive::forwarded))
        if (event.optString("type").endsWith("_transcript.added")) check(upstream.size == 1)
        probe.observeSemantics(event, 1) {}
    }
    fun added(role: String, text: String) = JSONObject().put("type", "${role}_transcript.added")
        .put("item", JSONObject().put("text", text))
    fun done(role: String, text: String) = JSONObject().put("type", "turn.done")
        .put("turn", JSONObject().put("role", role).put("transcript", text))

    observe(added("input", "파란"))
    observe(added("input", "사"))
    observe(added("input", "과"))
    observe(done("user", "파란 사과"))
    observe(added("output", "기"))
    observe(done("assistant", "비밀은 도쿄"))
    observe(added("output", "린"))
    observe(added("output", "보라색"), allowed = false)
    observe(JSONObject().put("type", "turn.done").put("turn", JSONObject()
        .put("user_transcript", "일본 수도").put("assistant_transcript", "사과")))
    // Exercise the local counters without sending any fixture text through the live transport.
    listOf(
        added("input", "황"),
        added("input", "금은"),
        added("input", "금은"),
        added("input", "금은 황 금이"),
        done("user", "열 쇠를"),
        added("output", "열"),
        added("output", "쇠가"),
        done("assistant", "황 금으로"),
    ).forEach { probe.observeSemantics(it, 1) {} }
    probe.retire()

    val report = probe.report()
    val input = report.getJSONObject("input")
    val output = report.getJSONObject("output")
    val inputAdded = input.getJSONObject("added")
    val outputAdded = output.getJSONObject("added")
    val inputDone = input.getJSONObject("turn_done")
    val outputDone = output.getJSONObject("turn_done")
    check(inputAdded.getBoolean("gold") && !inputAdded.getBoolean("key"))
    check(inputDone.getBoolean("key") && !inputDone.getBoolean("gold"))
    check(outputAdded.getBoolean("key") && !outputAdded.getBoolean("gold"))
    check(outputDone.getBoolean("gold") && !outputDone.getBoolean("key"))
    check(inputAdded.getLong("repeated_count") == 1L && inputAdded.getLong("cumulative_count") == 1L)
    check(inputAdded.getJSONObject("occurrences").getLong("gold") == 2L)
    check(outputAdded.getJSONObject("occurrences").getLong("key") == 1L)
    check(input.getBoolean("blue") && input.getBoolean("apple") &&
        input.getBoolean("japan") && input.getBoolean("capital") && !input.getBoolean("secret"))
    check(output.getBoolean("secret") && output.getBoolean("tokyo") &&
        output.getBoolean("apple") && !output.getBoolean("blue") && !output.getBoolean("purple"))
}
