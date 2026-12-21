package com.rumi.hermesvoice.watch

import android.media.AudioDeviceInfo
import com.rumi.hermesvoice.core.headset.AudioEndpoint
import io.mockk.every
import io.mockk.mockk
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class WatchCaptureRouteIdentityRoboTest {
    private val expected = AudioEndpoint(10, AudioDeviceInfo.TYPE_BLUETOOTH_SCO, "01:23:45:67:89:AB")

    private fun source(endpoint: AudioEndpoint): AudioDeviceInfo = mockk {
        every { isSource } returns true
        every { id } returns endpoint.id
        every { type } returns endpoint.type
        every { address } returns endpoint.address
    }

    @Test fun ordinaryCaptureLeavesTheBuiltInMicToAndroid() {
        val builtInMic = source(AudioEndpoint(2, AudioDeviceInfo.TYPE_BUILTIN_MIC, ""))
        val inputs = listOf(builtInMic)
        assertNull(watchCaptureTarget(inputs, binding = null, preferred = null, useBuiltInMic = false))
        assertEquals(builtInMic, watchCaptureTarget(inputs, binding = null, preferred = null, useBuiltInMic = true))
    }

    @Test fun perFrameCheckAcceptsTheSamePhysicalMicWithANewAttachedId() {
        val reattached = source(expected.copy(id = 11))
        assertTrue(watchCaptureMatches(expected, reattached, arrayOf(reattached)))
        assertFalse(watchCaptureMatches(expected, reattached, arrayOf(source(expected))))
    }

    @Test fun perFrameCheckRejectsAnotherMicAndCannotRebindAnAnonymousMic() {
        val other = source(expected.copy(id = 11, address = "01:23:45:67:89:CD"))
        assertFalse(watchCaptureMatches(expected, other, arrayOf(other)))
        val blank = expected.copy(address = "")
        val anonymous = source(blank.copy(id = 11))
        assertFalse(watchCaptureMatches(blank, anonymous, arrayOf(anonymous)))
    }
}
