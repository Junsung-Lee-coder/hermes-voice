package com.rumi.hermesvoice.core

import com.rumi.hermesvoice.core.headset.VoiceOutput
import com.rumi.hermesvoice.core.settings.WatchSettings
import kotlinx.coroutines.*
import org.junit.Test
import org.junit.Assert.*

class LiveSpeechAdmissionTest {
    @Test fun phoneAndWatchLiveSwitchesDoNotSuppressTypedDelivery() = runBlocking {
        HeadsetRig(this, FakeDevices()).use { h ->
            val id = h.existing("work", "Answer")
            h.settings.voiceOutput = VoiceOutput.Phone
            val chat = h.core.chat
            try {
                for (phone in listOf(false, true)) for (watch in listOf(false, true)) {
                    h.settings.saveWatchSettings(WatchSettings(phoneLiveEnabled = phone, watchLiveEnabled = watch))
                    val before = h.sink.played.size
                    assertTrue(chat.send(id, "text $phone $watch") is ChatSendResult.Replied)
                    withTimeout(8000) { while (h.sink.played.size == before) delay(10) }
                    assertEquals(before + 1, h.sink.played.size)
                }
                assertTrue(chat.sendLive(id, "voice work", "User: voice work") is ChatSendResult.Replied)
                assertEquals(4, h.fake.speakRequests.get())
                assertEquals(5, h.fake.prompts.size)
            } finally { h.core.orchestrator.stopFollowing() }
        }
    }

    @Test fun changingLiveModeDuringASendDoesNotSuppressOrResubmitIt() = runBlocking {
        HeadsetRig(this, FakeDevices()).use { h ->
            val id = h.existing("work", "Answer")
            h.fake.turnBehavior = { "hold" }
            h.settings.voiceOutput = VoiceOutput.Phone
            try {
                val send = async(Dispatchers.Default) { h.core.chat.send(id, "already admitted") }
                withTimeout(8000) { while (!h.fake.heldTurns.containsKey(id)) delay(10) }
                h.settings.saveWatchSettings(WatchSettings(phoneLiveEnabled = true))
                h.fake.finishHeldTurn(id)
                assertTrue(withTimeout(8000) { send.await() } is ChatSendResult.Replied)
                withTimeout(8000) { while (h.sink.played.isEmpty()) delay(10) }
                assertEquals(listOf("FINAL:Answer"), h.sink.played.toList())
                assertEquals(1, h.fake.prompts.size)
            } finally { h.core.orchestrator.stopFollowing() }
        }
    }
}
