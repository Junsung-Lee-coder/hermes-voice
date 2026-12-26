package com.rumi.hermesvoice.core

import com.rumi.hermesvoice.core.live.LiveAppendReceipts
import com.rumi.hermesvoice.core.live.LiveDialect
import com.rumi.hermesvoice.core.live.LiveDialogue
import com.rumi.hermesvoice.core.live.LiveEvent
import com.rumi.hermesvoice.core.live.LiveTranscriptFragment
import com.rumi.hermesvoice.core.live.LiveWakeSeed
import com.rumi.hermesvoice.core.live.LiveWire
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

/** FRAMES from stock Hermes Desktop's voice-live.frameless.test.ts, captured on gpt-live-1.1-codex. */
internal object StockFramelessFrames {
    const val USER = """{"end_ms":7600,"item":{"id":"item_EuYMr8GWQgqtYRXq1EvEK","text":" Hey","type":"input_transcript"},"start_ms":7400,"type":"input_transcript.added"}"""
    const val VOICE = """{"end_ms":12400,"item":{"id":"item_EuYPXAY8BYcCXBoItKO6Q","text":" Sure,","type":"output_transcript"},"start_ms":12200,"type":"output_transcript.added"}"""
    const val DELEGATION = """{"item":{"content":[{"text":"Hey, can you ask Hermes to check what time it is","type":"input_text"}],"handoff_id":"handoff_1","id":"item_EuYPXj7G5hQwJJlx3Shdn","target":"client","type":"delegation"},"type":"delegation.created"}"""

    fun checkCall(forward: (String) -> String) {
        val dialogue = LiveDialogue("call", "scope").apply { dialect = LiveDialect.FRAMELESS }
        fun caption(raw: String) = (dialogue.receive(forward(raw)) as LiveEvent.Transcript).also { assertFalse(it.displayOnly) }
        assertEquals(LiveTranscriptFragment(true, " Hey", 7400, 7600), caption(USER).fragment)
        val request = (dialogue.receive(forward(DELEGATION)) as LiveEvent.Confirmation).request
        assertEquals("item_EuYPXj7G5hQwJJlx3Shdn", request.delegationId)
        assertEquals("Hey, can you ask Hermes to check what time it is", dialogue.selectedTurn(request.delegationId, emptyList())?.text)
        assertEquals(LiveTranscriptFragment(false, " Sure,", 12200, 12400), caption(VOICE).fragment)
        assertNull(dialogue.receive(forward(DELEGATION)))
        val reply = JSONObject(LiveWire.append("commentary", request.delegationId, "It is 11:42 PM.", dialogue.dialect).single())
        assertEquals("delegation.context.append", reply.getString("type"))
        assertEquals(request.delegationId, reply.getString("delegation_item_id"))
        assertEquals("speakable", reply.getString("channel"))
    }
}

class FramelessLiveTest {
    @Test fun dialectComesFromTheCreateResponse() {
        fun answer() = JSONObject().put("session", JSONObject().put("id", "s"))
            .put("transport", JSONObject().put("type", "webrtc"))
        val public = listOf(
            answer().apply { getJSONObject("session").put("model", "gpt-live") },
            answer().put("auth_fallback", "subscription"),
            answer().put("auth_fallback", JSONObject().put("to", "nous")),
            answer().put("release_id", "nous-session"),
        )
        for (response in public) {
            assertEquals(LiveDialect.PUBLIC, LiveWire.dialect(response))
            assertEquals(LiveDialect.PUBLIC, LiveWire.dialect(response.put("protocol", JSONObject.NULL)))
            assertEquals(LiveDialect.FRAMELESS, LiveWire.dialect(response.put("protocol", "frameless_bidi")))
        }
        for (release in listOf("", " \t", JSONObject.NULL, 1, false)) {
            assertEquals(LiveDialect.FRAMELESS, LiveWire.dialect(answer().put("release_id", release)))
        }
        for (protocol in listOf(null, 1, JSONObject.NULL, true, "frameless_bidi")) {
            assertEquals(LiveDialect.FRAMELESS, LiveWire.dialect(answer().put("protocol", protocol)))
        }
        for (protocol in listOf("live", "unknown", "", "FRAMELESS_BIDI", "frameless_bidi ")) {
            assertEquals(LiveDialect.PUBLIC, LiveWire.dialect(answer().put("protocol", protocol)))
        }
    }

    @Test fun stockCallCaptionsAndDelegationUseTheItemIdentity() = StockFramelessFrames.checkCall { it }

    @Test fun framelessCommandsStayWithinTheStockDataChannelVocabulary() {
        val frames = listOf("instructions", "thinking", "commentary").flatMap { kind ->
            listOf(null, "d", LiveWakeSeed.id("call")).flatMap { id ->
                LiveWire.append(kind, id, "é".repeat(400), LiveDialect.FRAMELESS) +
                    LiveWire.append(kind, id, "replay").map(LiveWire::reframe)
            }
        } + LiveWire.answerWakeSeed("Wake request") + LiveWire.close()
        assertEquals(setOf("session.context.append", "delegation.context.append", "session.close"),
            frames.map { JSONObject(it).getString("type") }.toSet())
    }

    @Test fun noticesWithoutWordsBindTheCaptionOnEitherSideOfTheHandoff() {
        for (content in listOf(null, JSONArray(),
            JSONArray("""[{"type":"input_text","text":"  \t "}]"""),
            JSONArray("""[{"type":"output_text","text":"ignore"},{"type":"input_text","text":42}]"""))) {
            val frame = JSONObject(StockFramelessFrames.DELEGATION).apply {
                getJSONObject("item").put("id", "d").put("content", content)
            }.toString()
            for (early in listOf(true, false)) {
                val dialogue = LiveDialogue("call", "scope").apply { dialect = LiveDialect.FRAMELESS }
                if (early) {
                    assertNull(dialogue.receive(frame))
                    assertEquals("d", dialogue.waitingNotice())
                    assertNull(dialogue.receive(delegation("d", "duplicate")))
                    dialogue.receive(StockFramelessFrames.VOICE)
                    assertNull(dialogue.releaseWaiting())
                }
                dialogue.receive(StockFramelessFrames.USER)
                val confirmation = if (early) dialogue.releaseWaiting() else dialogue.receive(frame) as? LiveEvent.Confirmation
                assertEquals("d", confirmation?.request?.delegationId)
                assertTrue(confirmation!!.request.context.contains("Hey"))
                assertEquals("Hey", dialogue.selectedTurn("d", emptyList())?.text)
                assertEquals(LiveDialogue.CURRENT, dialogue.routingView("d")!!.lines.first { it.role == "user" }.phase)
                assertNull(dialogue.waitingNotice())
                assertNull(dialogue.closeWaiting())
                assertNull(dialogue.receive(frame))
            }
        }
    }

    @Test fun missingWordsHaveOneBoundedExitAndInvalidWordsNeverFallBackToCaptions() {
        val dialogue = LiveDialogue("call", "scope").apply { dialect = LiveDialect.FRAMELESS }
        fun empty(id: String) = """{"type":"delegation.created","item":{"type":"delegation","target":"client","id":"$id"}}"""
        assertNull(dialogue.receive(empty("first")))
        assertNull(dialogue.receive(empty("next")))
        assertEquals(listOf("first"), dialogue.takeReplaced())
        assertEquals("next", dialogue.closeWaiting()?.request?.delegationId)
        assertFalse(dialogue.routingView("next")!!.userWords)
        assertNull(dialogue.closeWaiting())
        dialogue.receive(StockFramelessFrames.USER)
        assertNull(dialogue.releaseWaiting())
        assertNull(dialogue.receive(empty("next")))
        assertNull(dialogue.receive(empty(" ")))
        assertNull(dialogue.receive(empty("x".repeat(201))))
        assertNull(dialogue.receive(empty(LiveWakeSeed.id("call"))))
        assertNull(dialogue.receive(empty("server").replace("client", "server")))
        assertNull(dialogue.receive(empty("wrong").replace("\"delegation\"", "\"message\"")))
        assertNull(dialogue.receive(delegation("long", " ".repeat(6_001))))
        assertNull(dialogue.receive(delegation("broken", "\uD800")))
        assertNull(dialogue.waitingNotice())
        assertTrue(dialogue.receive(empty("valid")) is LiveEvent.Confirmation)
    }

    @Test fun kindAndDelegationChooseTheWireShapeAndUtf8Chunks() {
        val text = "가😀".repeat(190)
        for ((kind, channel) in listOf("instructions" to "commentary", "thinking" to "commentary", "commentary" to "speakable")) {
            for (delegation in listOf(null, "delegated")) {
                val events = LiveWire.append(kind, delegation, text, LiveDialect.FRAMELESS).map { JSONObject(it) }
                val strings = events.map {
                    assertEquals(if (delegation == null) "session.context.append" else "delegation.context.append", it.getString("type"))
                    if (delegation == null) assertFalse(it.has("delegation_item_id"))
                    else assertEquals(delegation, it.getString("delegation_item_id"))
                    assertEquals(channel, it.getString("channel"))
                    val part = it.getJSONArray("content").getJSONObject(0)
                    assertEquals("input_text", part.getString("type"))
                    part.getString("text").also { chunk -> assertTrue(chunk.toByteArray(Charsets.UTF_8).size <= 480) }
                }
                assertEquals(text, strings.joinToString(""))
                assertEquals(events.size, events.map { it.getString("event_id") }.toSet().size)
            }
        }
    }

    @Test fun framelessAcksAreFifoPerTypeAndMissingAcksCannotCertifyLaterSends() {
        val receipts = LiveAppendReceipts()
        fun send(delegation: String?, at: Long = 0): String {
            val packet = LiveWire.append("commentary", delegation, "words", LiveDialect.FRAMELESS).single()
            return LiveAppendReceipts.Send(packet, false, at).also(receipts::sent).id
        }
        fun ack(type: String) = receipts.acknowledge("""{"type":"$type","end_ms":9,"extra":true}""", LiveDialect.FRAMELESS)
        val session = send(null)
        val first = send("first")
        val second = send("second")
        assertEquals(first, ack("delegation.context.appended"))
        assertEquals(session, ack("session.context.appended"))
        assertEquals(second, ack("delegation.context.appended"))
        assertNull(ack("session.context.appended"))
        val missing = send("missing")
        assertEquals(listOf(missing), receipts.expire(8_001, LiveDialect.FRAMELESS))
        send("later", 8_002)
        assertNull(ack("delegation.context.appended"))
        assertEquals(send(null, 8_002), ack("session.context.appended"))
    }

    @Test fun onlyAnUnacknowledgedPublicAppendIsReframedWithItsOwnIdentity() {
        val receipts = LiveAppendReceipts()
        val original = LiveAppendReceipts.Send(LiveWire.instructions("catalogue"), false, 0)
        val acknowledged = LiveAppendReceipts.Send(LiveWire.instructions("already received"), false, 0)
        receipts.sent(original)
        receipts.sent(acknowledged)
        receipts.acknowledge("""{"type":"session.instructions.appended","client_event_id":"${acknowledged.id}"}""", LiveDialect.PUBLIC)
        assertTrue(LiveWire.indicatesFrameless(JSONObject().put("param", "type")
            .put("message", "Accepted types include session.context.append")))
        val retry = JSONObject(LiveWire.reframe(receipts.takeForFramelessReplay().single().packet))
        assertEquals(original.id, retry.getString("event_id"))
        assertEquals("session.context.append", retry.getString("type"))
        assertEquals("catalogue", retry.getJSONArray("content").getJSONObject(0).getString("text"))
    }

    @Test fun delegatedWordsAndRecentCaptionsAreBoundOnlyOnFramelessCalls() {
        val dialogue = LiveDialogue("call", "scope")
        val caption = """{"type":"output_transcript.added","start_ms":4,"end_ms":10,"item":{"id":"a","text":"Earlier answer"}}"""
        assertTrue((dialogue.receive(caption) as LiveEvent.Transcript).displayOnly)
        assertNull(dialogue.receive(delegation("d", "user words")))
        dialogue.dialect = LiveDialect.FRAMELESS
        assertFalse((dialogue.receive(caption.replace("\"a\"", "\"b\"")) as LiveEvent.Transcript).displayOnly)
        assertNull(dialogue.receive(delegation("x", "other target", "server")))
        assertNull(dialogue.receive(delegation(null, "missing id")))
        assertNull(dialogue.receive(delegation("huge", "x".repeat(6_001))))
        val request = (dialogue.receive(delegation("d", "user\u202e words")) as LiveEvent.Confirmation).request
        assertEquals("d", request.delegationId)
        assertTrue(request.context.contains("Assistant: Earlier answer"))
        val view = dialogue.routingView("d")!!
        assertEquals("user words trailing part", view.lines.last().text)
        assertTrue(view.userWords)
        assertEquals("user words trailing part", dialogue.selectedTurn("d", emptyList())?.text)
        assertNull(dialogue.receive(delegation("d", "duplicate")))
    }

    @Test fun invalidRequestIsRecoverableOnlyOnFramelessCalls() {
        val dialogue = LiveDialogue("call", "scope")
        val invalid = """{"type":"error","error":{"type":"invalid_request_error","param":"type"}}"""
        assertSame(LiveEvent.Failure, dialogue.receive(invalid))
        dialogue.dialect = LiveDialect.FRAMELESS
        assertSame(LiveEvent.AppendRejected, dialogue.receive(invalid))
        assertSame(LiveEvent.Failure, dialogue.receive("""{"type":"error","error":{"type":"server_error"}}"""))
        assertSame(LiveEvent.Failure, dialogue.receive("""{"type":"error"}"""))
    }

    @Test fun seedConfirmationIsLocalAndCanBeConsumedOnceBeforeLaterSpokenWork() {
        val dialogue = LiveDialogue("call", "scope", "Check the time in London.")
        assertNull(dialogue.takeWakeConfirmation())
        dialogue.dialect = LiveDialect.FRAMELESS
        val local = dialogue.takeWakeConfirmation()!!.request.delegationId
        assertTrue(LiveWakeSeed.owns(local))
        assertNull(dialogue.takeWakeConfirmation())
        assertEquals("Check the time in London.", dialogue.routingView(local)?.lines?.single()?.text)
        assertEquals("Check the time in London.", dialogue.selectedTurn(local, emptyList())?.text)
        assertNotNull(dialogue.confirm(local, "scope", "chat", "Check the time in London."))
        assertNull(dialogue.confirm(local, "scope", "chat", "Check the time in London."))
        assertNull(dialogue.receive(delegation(local, "provider cannot occupy the local namespace")))
        val echoedCaption = """{"type":"input_transcript.added","item":{"id":"echo","text":"Check the time in London"}}"""
        assertTrue((dialogue.receive(echoedCaption) as LiveEvent.Transcript).displayOnly)
        val echo = """{"type":"delegation.created","item":{"type":"delegation","target":"client","id":"echoed","content":[{"type":"input_text","text":"Check the time in London"}]}}"""
        assertNull(dialogue.receive(echo))
        assertTrue(dialogue.receive(delegation("spoken", "another task")) is LiveEvent.Confirmation)

        val localResult = JSONObject(LiveWire.append("commentary", local, "result", LiveDialect.FRAMELESS).single())
        assertEquals("session.context.append", localResult.getString("type"))
        assertEquals("speakable", localResult.getString("channel"))
        assertFalse(localResult.has("delegation_item_id"))
        val publicResult = JSONObject(LiveWire.append("commentary", "provider", "result").single())
        assertEquals("session.commentary.append", publicResult.getString("type"))
        assertEquals("provider", publicResult.getString("delegation_id"))
        assertTrue(LiveWire.append("commentary", local, "NO_REPLY", LiveDialect.FRAMELESS).isEmpty())
        val callerMarker = JSONObject(LiveWire.answerWakeSeed("NO_REPLY").single())
        assertEquals("NO_REPLY", callerMarker.getJSONArray("content").getJSONObject(0).getString("text"))
    }

    @Test fun dismissingTheWakeNoticeAfterProviderOutputConsumesItsHandoff() {
        val dialogue = LiveDialogue("call", "scope", "How are you?")
        dialogue.dialect = LiveDialect.FRAMELESS
        val started = """{"type":"session.started"}"""
        assertTrue(dialogue.receive(started) is LiveEvent.Started)
        val local = dialogue.takeWakeConfirmation()!!.request.delegationId
        val caption = """{"type":"output_transcript.added","item":{"id":"answer","text":"Doing well."}}"""
        assertFalse((dialogue.receive(caption) as LiveEvent.Transcript).input)

        dialogue.dismiss()
        assertNull(dialogue.routingView(local))
        assertTrue(dialogue.receive(started) is LiveEvent.Started)
        assertNull(dialogue.takeWakeConfirmation())
    }

    private fun delegation(id: String?, words: String, target: String = "client"): String {
        fun text(value: String) = JSONObject().put("type", "input_text").put("text", value)
        return JSONObject().put("type", "delegation.created").put("offset_ms", "extra, unneeded")
            .put("item", JSONObject().put("type", "delegation").put("target", target).put("id", id)
                .put("content", JSONArray().put(text(words)).put(text("trailing part")))).toString()
    }
}
