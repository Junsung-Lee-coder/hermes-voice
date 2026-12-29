package com.rumi.hermesvoice.core

import com.rumi.hermesvoice.core.chat.DispatchedSend
import com.rumi.hermesvoice.core.chat.PendingSend
import com.rumi.hermesvoice.core.chat.PendingSends
import com.rumi.hermesvoice.core.net.HistoryMessage
import com.rumi.hermesvoice.core.net.OutgoingAttachment
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** How a message shown the instant it was sent is replaced by the server's own row: one for one, never by text alone. */
class PendingSendsTest {
    private fun send(id: Long, text: String, session: String = "sA", attachments: List<OutgoingAttachment> = emptyList()) =
        DispatchedSend(id, session, text, attachments)

    private fun pending(id: Long, text: String, baseline: Long = 10, session: String = "sA", delivered: Boolean = false, attachments: List<OutgoingAttachment> = emptyList()) =
        PendingSend(send(id, text, session, attachments), baseline, delivered)

    private fun row(id: Long, role: String, text: String) = HistoryMessage(id, role, text, id.toDouble())

    private fun ids(list: List<PendingSend>) = list.map { it.send.id }

    @Test fun `a user row beyond the baseline with the same text replaces its pending bubble`() {
        val left = PendingSends.reconcile(listOf(pending(1, "hello there")), "sA", listOf(row(11, "user", "hello there")))
        assertTrue(left.isEmpty())
    }

    @Test fun `a canonical row replaces an accepted send while its reply remains in flight`() {
        val accepted = pending(1, "ok", delivered = true)
        val submitting = pending(2, "ok")
        val other = pending(3, "ok", session = "sB", delivered = true)
        val history = listOf(row(10, "user", "ok"), row(11, "user", "ok"))
        val active = setOf(1L, 2L, 3L)
        assertEquals(listOf(submitting.copy(claimedRowIds = setOf(11L)), other),
            PendingSends.reconcile(listOf(accepted, submitting, other), "sA", history, active))
        val beforeAcceptance = accepted.copy(delivered = false)
        assertEquals(listOf(beforeAcceptance, submitting, other), PendingSends.reconcile(listOf(beforeAcceptance, submitting, other), "sA", history, active))
    }

    @Test fun `the same text already in history before the send does not claim it`() {
        val history = listOf(row(10, "user", "ok"), row(9, "assistant", "ok"))
        assertEquals(listOf(1L), ids(PendingSends.reconcile(listOf(pending(1, "ok", baseline = 10)), "sA", history)))
    }

    @Test fun `only a user row can replace a pending bubble`() {
        assertEquals(listOf(1L), ids(PendingSends.reconcile(listOf(pending(1, "ok")), "sA", listOf(row(11, "assistant", "ok")))))
    }

    @Test fun `identical consecutive sends are matched one to one in order`() {
        val two = listOf(pending(1, "ok"), pending(2, "ok"))
        assertEquals(listOf(2L), ids(PendingSends.reconcile(two, "sA", listOf(row(11, "user", "ok")))))
        assertTrue(PendingSends.reconcile(two, "sA", listOf(row(11, "user", "ok"), row(12, "assistant", "sure"), row(13, "user", "ok"))).isEmpty())
    }

    @Test fun `a different text in the history does not claim a pending bubble`() {
        assertEquals(listOf(1L, 2L), ids(PendingSends.reconcile(listOf(pending(1, "first"), pending(2, "second")), "sA", listOf(row(11, "user", "third")))))
    }

    @Test fun `out of order or partial history claims only what it contains`() {
        val three = listOf(pending(1, "one"), pending(2, "two"), pending(3, "three"))
        assertEquals(listOf(1L, 3L), ids(PendingSends.reconcile(three, "sA", listOf(row(12, "user", "two")))))
        assertEquals(listOf(1L), ids(PendingSends.reconcile(listOf(pending(1, "one"), pending(2, "two"), pending(3, "three")), "sA", listOf(row(14, "user", "three"), row(12, "user", "two")))))
    }

    @Test fun `another conversation's history never claims or removes a pending bubble`() {
        val mixed = listOf(pending(1, "ok", session = "sA"), pending(2, "ok", session = "sB"))
        assertEquals(listOf(1L), ids(PendingSends.reconcile(mixed, "sB", listOf(row(11, "user", "ok")))))
    }

    @Test fun `the server may wrap the typed text with attachment references`() {
        val left = PendingSends.reconcile(listOf(pending(1, "see this")), "sA", listOf(row(11, "user", "@file:attachments/a.txt\nsee this")))
        assertTrue(left.isEmpty())
    }

    @Test fun `Discord and Slack sender labels leave the original words`() {
        val words = "오, 되네? 최고!!"
        for (label in listOf("[Sam] ", "[Sam | Slack user <@U123>] ", "[홍 길동] ")) {
            assertTrue(label, PendingSends.reconcile(listOf(pending(1, words)), "sA", listOf(row(11, "user", label + words))).isEmpty())
        }
    }

    @Test fun `files with and without words match past the reference warnings and attached context`() {
        val file = OutgoingAttachment("note.txt", "text/plain", "note".toByteArray())
        val warnings = "\n\n--- Context Warnings ---\n- truncated"
        for (label in listOf("", "[Sam] ")) for (warning in listOf("", warnings)) {
            for (words in listOf("see file", "")) {
                val ref = if (words.isEmpty()) "@file:attachments/note-2.txt" else "@file:attachments/note.txt"
                val body = if (words.isEmpty()) ref else "$ref\n$words"
                val stored = "$label$body$warning\n\n--- Attached Context ---\n\n📄 $ref (1 tokens)\n```\nnote\n```"
                val sent = pending(1, words, attachments = listOf(file))
                assertTrue(stored, PendingSends.reconcile(listOf(sent), "sA", listOf(row(11, "user", stored))).isEmpty())
            }
        }
    }

    @Test fun `images with and without words match the trailing image line even below a label alone`() {
        val image = OutgoingAttachment("x.png", "image/png", byteArrayOf(1))
        val ref = "@image:/uploads/upload_x.png"
        for ((words, stored) in listOf("see image" to "see image\n$ref", "see image" to "[Sam] see image\n$ref",
            "" to ref, "" to "[Sam] \n$ref")) {
            val sent = pending(1, words, attachments = listOf(image))
            assertTrue(stored, PendingSends.reconcile(listOf(sent), "sA", listOf(row(11, "user", stored))).isEmpty())
        }
    }

    @Test fun `only outer references and full context headings are removed`() {
        val words = "first\n@file:literal\nlast --- Attached Context ---"
        val stored = "[Sam] @file:one\n@file:two\n$words\n@image:three\n@image:four\n\n--- Context Warnings ---\n- warning"
        val sends = listOf(pending(1, "first last"), pending(2, words))
        assertEquals(listOf(1L), ids(PendingSends.reconcile(sends, "sA", listOf(row(11, "user", stored)))))
    }

    @Test fun `exact rows are reserved across all sends before reducing labels in either order`() {
        val sends = listOf(pending(1, "foo"), pending(2, "[x] foo"))
        for (order in listOf(sends, sends.reversed())) {
            assertEquals(listOf(1L), ids(PendingSends.reconcile(order, "sA", listOf(row(11, "user", "[x] foo")))))
            for (texts in listOf(listOf("[x] foo", "[Sam] foo"), listOf("[Sam] foo", "[x] foo"))) {
                val history = listOf(row(11, "user", texts[0]), row(12, "user", texts[1]))
                assertTrue(PendingSends.reconcile(order, "sA", history).isEmpty())
            }
        }
    }

    @Test fun `only one valid label is removed and typed references survive a label`() {
        for (words in listOf("[x] foo", "@file:literal words", "@file:literal\nfoo")) {
            val history = listOf(row(11, "user", "[Sam] $words"))
            assertTrue(words, PendingSends.reconcile(listOf(pending(1, words)), "sA", history).isEmpty())
        }
        for (stored in listOf("[Sam] [x] foo", "[x|y] foo", "[x\ny] foo", "[[x]] foo", "[x]foo", "before [x] foo")) {
            assertEquals(stored, listOf(1L), ids(PendingSends.reconcile(listOf(pending(1, "foo")), "sA", listOf(row(11, "user", stored)))))
        }
    }

    @Test fun `a labelled row still has to be a newer user row in this conversation`() {
        val sends = listOf(pending(1, "ok"), pending(2, "ok", session = "sB"))
        val old = listOf(row(10, "user", "[Sam] ok"), row(11, "assistant", "[Sam] ok"))
        assertEquals(sends, PendingSends.reconcile(sends, "sA", old))
        assertEquals(listOf(2L), ids(PendingSends.reconcile(sends, "sA", old + row(12, "user", "[Sam] ok"))))
    }

    @Test fun `one labelled row replaces only the first equal send even on a second read`() {
        val sends = listOf(pending(1, "ok", delivered = true), pending(2, "ok", delivered = true))
        val history = listOf(row(11, "user", "[Sam] ok"))
        val left = PendingSends.reconcile(sends, "sA", history)
        assertEquals(listOf(2L), ids(left))
        assertEquals(left, PendingSends.reconcile(left, "sA", history))
        assertTrue(PendingSends.reconcile(left, "sA", history + row(12, "user", "[Sam] ok")).isEmpty())
    }

    @Test fun `acceptance preserves the first claim and an older page can supply the missing row`() {
        val sends = listOf(pending(1, "ok", delivered = true), pending(2, "ok"))
        val newest = listOf(row(12, "user", "[Sam] ok"))
        val left = PendingSends.reconcile(sends, "sA", newest, setOf(2L))
        val accepted = PendingSends.markDelivered(left, 2)
        assertEquals(setOf(12L), accepted.single().claimedRowIds)
        assertEquals(listOf(2L), ids(PendingSends.reconcile(accepted, "sA", newest)))
        assertTrue(PendingSends.reconcile(accepted, "sA", listOf(row(11, "user", "[Sam] ok")) + newest).isEmpty())
    }

    @Test fun `a submit awaiting acceptance reserves just one row across both matching passes`() {
        val sends = listOf(pending(1, "ok"), pending(2, "ok", delivered = true))
        val history = listOf(row(11, "user", "ok"), row(12, "user", "[Sam] ok"))
        val active = setOf(1L, 2L)
        assertEquals(sends, PendingSends.reconcile(sends, "sA", history.takeLast(1), active))
        assertEquals(listOf(1L), ids(PendingSends.reconcile(sends, "sA", history, active)))
    }

    @Test fun `a labelled literal file line goes to a text send before an attachment-only send`() {
        val file = OutgoingAttachment("a.txt", "text/plain", byteArrayOf(1))
        val sends = listOf(pending(1, "", attachments = listOf(file)), pending(2, "@file:attachments/a.txt"))
        val history = listOf(row(11, "user", "[Sam] @file:attachments/a.txt"))
        assertEquals(listOf(1L), ids(PendingSends.reconcile(sends, "sA", history)))
    }

    @Test fun `whitespace differences do not hide a match`() {
        assertTrue(PendingSends.reconcile(listOf(pending(1, "  a   b\n")), "sA", listOf(row(11, "user", "a b"))).isEmpty())
    }

    @Test fun `an attachment-only send is claimed by one unclaimed user row beyond the baseline`() {
        val file = OutgoingAttachment("a.txt", "text/plain", byteArrayOf(1))
        val one = listOf(pending(1, "", attachments = listOf(file)), pending(2, "", attachments = listOf(file)))
        assertEquals(listOf(2L), ids(PendingSends.reconcile(one, "sA", listOf(row(11, "user", "@file:attachments/a.txt")))))
    }

    @Test fun `text pendings take their own row before an attachment-only pending can`() {
        val file = OutgoingAttachment("a.txt", "text/plain", byteArrayOf(1))
        val both = listOf(pending(1, "", attachments = listOf(file)), pending(2, "words"))
        assertEquals(listOf(1L), ids(PendingSends.reconcile(both, "sA", listOf(row(11, "user", "words")))))
    }

    @Test fun `baseline is the newest row id loaded, zero for an empty conversation`() {
        assertEquals(0L, PendingSends.baseline(emptyList()))
        assertEquals(7L, PendingSends.baseline(listOf(row(3, "user", "a"), row(7, "assistant", "b"), row(5, "user", "c"))))
    }

    @Test fun `add keeps order, delivered marks without losing the content, remove drops one`() {
        var list = PendingSends.add(emptyList(), pending(1, "a"))
        list = PendingSends.add(list, pending(2, "b"))
        list = PendingSends.markDelivered(list, 1)
        assertEquals(listOf(1L, 2L), ids(list))
        assertEquals(listOf(true, false), list.map { it.delivered })
        assertEquals("a", list.first().send.text)
        assertEquals(listOf(2L), ids(PendingSends.remove(list, 1)))
    }

    @Test fun `the list is bounded but a send still in flight is never dropped`() {
        var list = emptyList<PendingSend>()
        repeat(PendingSends.MAX_PER_SESSION + 6) { list = PendingSends.add(list, pending(it.toLong(), "m$it", delivered = it < 10)) }
        assertTrue(list.size <= PendingSends.MAX_PER_SESSION + 6)
        assertTrue("in-flight sends survive the bound", list.filter { !it.delivered }.size == PendingSends.MAX_PER_SESSION + 6 - 10)
        assertTrue("delivered ones are the ones dropped", list.count { it.delivered } <= PendingSends.MAX_PER_SESSION)
    }
}
