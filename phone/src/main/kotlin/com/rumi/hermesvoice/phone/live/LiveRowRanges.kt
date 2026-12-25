package com.rumi.hermesvoice.phone.live

import org.json.JSONArray
import java.util.TreeMap

/** Exact row IDs compressed into consecutive runs. A gap may be an unfinished row. */
internal class LiveRowRanges {
    private val runs = TreeMap<Long, Long>()
    val low: Long? get() = runs.firstEntry()?.key
    val high: Long get() = runs.lastEntry()?.value ?: 0L
    operator fun contains(row: Long) = row > 0 && (runs.floorEntry(row)?.value ?: 0L) >= row

    fun add(first: Long, last: Long = first) {
        if (first <= 0 || last < first) return
        var start = first
        var end = last
        val before = runs.floorEntry(first)
        if (before != null && before.value >= first - 1) {
            start = before.key
            end = maxOf(end, before.value)
        }
        while (true) {
            val next = runs.higherEntry(start) ?: break
            if (next.key - 1 > end) break
            end = maxOf(end, next.value)
            runs.remove(next.key)
        }
        runs[start] = end
    }

    fun remove(first: Long, last: Long = first) {
        if (last < first) return
        while (true) {
            val (start, end) = runs.floorEntry(last) ?: return
            if (end < first) return
            runs.remove(start)
            if (end > last) runs[last + 1] = end
            if (start < first) runs[start] = first - 1
        }
    }

    fun clear() = runs.clear()
    fun include(other: LiveRowRanges) = other.runs.forEach { (start, end) -> add(start, end) }
    fun exclude(other: LiveRowRanges) = other.runs.forEach { (start, end) -> remove(start, end) }
    fun snapshot() = LiveRowRanges().also { it.include(this) }
    fun encode() = JSONArray().also { rows -> runs.forEach { (a, b) -> rows.put(JSONArray().put(a).put(b)) } }
    fun restore(rows: JSONArray) {
        for (i in 0 until rows.length()) rows.getJSONArray(i).let { add(it.getLong(0), it.getLong(1)) }
    }
}
