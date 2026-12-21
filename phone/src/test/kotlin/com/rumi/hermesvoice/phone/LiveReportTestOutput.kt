package com.rumi.hermesvoice.phone

import org.json.JSONObject
import org.json.JSONTokener

/** Synthetic output for tests of delivered history/late completion rows and notices. ACK-only
 * scenarios can omit this callback, and current delegation ACKs remain independent. */
internal fun speakTestReport(packet: JSONObject, receive: ((String) -> Unit)?) {
    if (packet.optString("type") != "session.commentary.append" || !packet.isNull("delegation_id")) return
    val text = packet.optString("content")
    val aggregate = Regex("^\\d+ earlier Live updates? (was|were) not kept;").containsMatchIn(text)
    if (!text.startsWith("Session assistant") && !text.startsWith("A reply from conversation") &&
        !text.startsWith("Hermes returned a long answer") && !text.startsWith("Conversation ") &&
        !text.startsWith("Your message reached Hermes, but ") &&
        !text.startsWith("This request ended without a complete answer.") &&
        !text.startsWith("Hermes accepted this request") &&
        !text.startsWith("Hermes accepted the request;") &&
        !text.startsWith("sent, but ") &&
        !text.startsWith("Live work delivery could not be established") &&
        !text.startsWith("The app restarted while the routing agent") &&
        !text.startsWith("Nothing was submitted") && !aggregate) return
    val acceptance = "Hermes accepted this request for conversation "
    val spoken = if (text.startsWith(acceptance)) {
        val alias = JSONTokener(text.removePrefix(acceptance)).nextValue()
        "Request handed to $alias; its result comes separately"
    } else if (aggregate) text.removeSuffix(" Tell the user.") else text
    receive?.invoke(JSONObject().put("type", "session.output_transcript.delta")
        .put("event_id", "speech-" + packet.getString("event_id"))
        .put("delta", spoken).put("start_ms", 0).put("end_ms", 1).toString())
}
