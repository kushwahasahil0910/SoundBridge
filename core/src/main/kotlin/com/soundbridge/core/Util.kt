package com.soundbridge.core

import kotlin.math.abs
import kotlin.math.log10
import kotlin.math.sqrt

/** Peak-independent loudness of 16-bit PCM, mapped from -60..0 dBFS to 0..1. */
fun audioLevel(pcm: ShortArray, length: Int = pcm.size): Float {
    if (length <= 0) return 0f
    var sum = 0.0
    for (i in 0 until length) sum += pcm[i].toDouble() * pcm[i]
    val rms = sqrt(sum / length) / 32768.0
    if (rms <= 0.0) return 0f
    return ((20 * log10(rms) + 60) / 60).toFloat().coerceIn(0f, 1f)
}

fun isDigitalSilence(pcm: ShortArray, length: Int = pcm.size) = (0 until length).all { abs(pcm[it].toInt()) <= 1 }

/**
 * Apps that forbid capture deliver pure zeros while still reporting "playing".
 * Returns true once that has lasted [thresholdMs].
 */
class BlockedCaptureDetector(private val thresholdMs: Int = 4000) {
    private var silentMs = 0

    fun update(silent: Boolean, playing: Boolean, elapsedMs: Int = FRAME_MS): Boolean {
        silentMs = if (silent && playing) (silentMs + elapsedMs).coerceAtMost(thresholdMs) else 0
        return silentMs >= thresholdMs
    }
}

fun reconnectDelayMs(attempt: Int): Long = (1000L shl attempt.coerceIn(0, 3)).coerceAtMost(5000L)

enum class Quality { GOOD, FAIR, POOR }

fun quality(rttMs: Int, lossPercent: Float) = when {
    lossPercent > 8 || rttMs > 150 -> Quality.POOR
    lossPercent > 2 || rttMs > 50 -> Quality.FAIR
    else -> Quality.GOOD
}

/** Rough one-way estimate; acoustic latency of the output device is not measurable here. */
fun estimatedLatencyMs(rttMs: Int, bufferMs: Int, outputMs: Int) = 2 * FRAME_MS + rttMs / 2 + bufferMs + outputMs
