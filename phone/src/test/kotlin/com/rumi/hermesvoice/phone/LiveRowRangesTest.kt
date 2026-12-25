package com.rumi.hermesvoice.phone

import com.rumi.hermesvoice.phone.live.LiveRowRanges
import kotlin.random.Random
import org.junit.Assert.assertEquals
import org.junit.Test

class LiveRowRangesTest {
    @Test fun retiringASnapshotPreservesInsertionsInsideAndOutsideItsBounds() {
        val pending = LiveRowRanges()
        pending.add(38)
        pending.add(40, 45)
        val admitted = pending.snapshot()
        pending.add(39)
        pending.add(46)
        pending.exclude(admitted)
        assertEquals(listOf(39L, 46L), (1L..50L).filter { it in pending })
        assertEquals(emptyList<Long>(), (-2L..0L).filter { it in pending })
        assertEquals(39L, pending.low)
        assertEquals(46L, pending.high)
    }

    @Test fun splitsMergesAndCheckpointsMatchTheIndividualRowIds() {
        val random = Random(96)
        val pending = LiveRowRanges()
        val expected = sortedSetOf<Long>()
        repeat(1000) {
            val low = random.nextLong(1, 100)
            val high = low + random.nextLong(0, 15)
            when (random.nextInt(4)) {
                0 -> { pending.remove(1, high); expected.removeAll(1L..high) }
                1 -> { pending.remove(low, high); expected.removeAll(low..high) }
                else -> { pending.add(low, high); expected.addAll(low..high) }
            }
            assertEquals(expected.toList(), (1L..114L).filter { it in pending })
            assertEquals(expected.firstOrNull(), pending.low)
            assertEquals(expected.lastOrNull() ?: 0L, pending.high)
        }
    }
}
