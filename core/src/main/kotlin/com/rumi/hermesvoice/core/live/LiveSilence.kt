package com.rumi.hermesvoice.core.live

import java.nio.ByteBuffer
import java.util.concurrent.locks.LockSupport

/** Zero PCM for the pinned ADM's external input of an output-only call, paced to real 10 ms media time: that thread has no AudioRecord.read to pace it, and there is no recorder here. */
class LiveSilence {
    private var nextFrameNs = 0L
    fun fill(buffer: ByteBuffer): Long {
        val wait = nextFrameNs - System.nanoTime()
        if (wait > 0) LockSupport.parkNanos(minOf(wait, 10_000_000L))
        nextFrameNs = maxOf(nextFrameNs + 10_000_000L, System.nanoTime())
        buffer.clear(); buffer.put(ByteArray(buffer.capacity())); buffer.rewind()
        return System.nanoTime()
    }
}
