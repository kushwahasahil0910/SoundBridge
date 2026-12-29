package com.soundbridge.core

import java.util.TreeMap
import kotlin.math.ceil

/**
 * Reorders packets and keeps just enough of them queued to hide network jitter.
 * The target grows quickly when playback runs dry and shrinks slowly on a calm network.
 * Depth is counted in frames of [FRAME_MS] milliseconds.
 */
class JitterBuffer(
    private val minFrames: Int = 3,
    private val maxFrames: Int = 20,
    private val calmFramesBeforeShrink: Int = 500,
) {
    sealed class Next {
        class Packet(val data: ByteArray) : Next()
        /** This frame never arrived: play a short gap. */
        data object Lost : Next()
        /** Not enough queued yet: play silence and wait. */
        data object Buffering : Next()
    }

    private val queue = TreeMap<Long, ByteArray>()
    private var nextSeq = -1L
    private var buffering = true
    private var calm = 0
    private var lastArrivalMs = -1.0
    private var lastSeq = -1L
    private var jitterMs = 0.0
    private var played = 0
    private var lost = 0

    var targetFrames = minFrames + 2
        private set

    @get:Synchronized
    val depthFrames get() = queue.size

    @Synchronized
    fun offer(seq: Long, data: ByteArray, arrivalMs: Double) {
        if (nextSeq >= 0 && seq < nextSeq) return // too late, or a replay
        if (queue.putIfAbsent(seq, data) != null) return
        if (lastSeq in 0 until seq) {
            val deviation = kotlin.math.abs((arrivalMs - lastArrivalMs) - (seq - lastSeq) * FRAME_MS)
            jitterMs += (deviation - jitterMs) / 16.0 // RFC 3550 style smoothing
        }
        if (seq > lastSeq) { lastSeq = seq; lastArrivalMs = arrivalMs }
        // After a stall, packets can arrive in a burst. Drop the oldest to keep latency bounded.
        while (queue.size > maxFrames + 5) queue.pollFirstEntry()?.let { nextSeq = it.key + 1 }
    }

    @Synchronized
    fun poll(): Next {
        if (buffering) {
            if (queue.size < targetFrames) return Next.Buffering
            buffering = false
            nextSeq = queue.firstKey()
        }
        if (queue.isEmpty()) {
            // Ran dry: allow more headroom and refill.
            buffering = true
            calm = 0
            targetFrames = (targetFrames + 2).coerceAtMost(maxFrames)
            return Next.Buffering
        }
        if (++calm >= calmFramesBeforeShrink) {
            calm = 0
            val needed = (ceil(3 * jitterMs / FRAME_MS).toInt() + 1).coerceAtLeast(minFrames)
            if (targetFrames > needed) targetFrames--
        }
        // Sender clock slightly faster than ours, or target lowered: skip one frame to catch up.
        if (queue.size > targetFrames + 4) {
            queue.remove(nextSeq)
            nextSeq++
        }
        val data = queue.remove(nextSeq)
        nextSeq++
        played++
        return if (data != null) Next.Packet(data) else { lost++; Next.Lost }
    }

    /** Percentage of frames lost since the previous call. */
    @Synchronized
    fun takeLossPercent(): Float {
        val result = if (played == 0) 0f else lost * 100f / played
        played = 0
        lost = 0
        return result
    }
}
