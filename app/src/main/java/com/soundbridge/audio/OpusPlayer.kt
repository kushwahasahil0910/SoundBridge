package com.soundbridge.audio

import android.media.*
import android.os.SystemClock
import com.soundbridge.core.FRAME_SAMPLES
import com.soundbridge.core.JitterBuffer
import com.soundbridge.core.SAMPLE_RATE
import java.nio.ByteBuffer
import java.nio.ByteOrder

private const val PRE_SKIP = 312

/** Pulls frames from the jitter buffer, decodes them and plays them. The blocking write sets the pace. */
class OpusPlayer(private val channels: Int, private val jitter: JitterBuffer, private val onError: (String) -> Unit) {
    private val track: AudioTrack
    @Volatile private var running = true
    @Volatile private var muted = false
    private val thread: Thread

    init {
        val mask = if (channels == 2) AudioFormat.CHANNEL_OUT_STEREO else AudioFormat.CHANNEL_OUT_MONO
        val min = AudioTrack.getMinBufferSize(SAMPLE_RATE, mask, AudioFormat.ENCODING_PCM_16BIT)
        track = AudioTrack.Builder()
            .setAudioAttributes(AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA)
                .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC).build())
            .setAudioFormat(AudioFormat.Builder().setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                .setSampleRate(SAMPLE_RATE).setChannelMask(mask).build())
            .setPerformanceMode(AudioTrack.PERFORMANCE_MODE_LOW_LATENCY)
            .setBufferSizeInBytes(min.coerceAtLeast(FRAME_SAMPLES * channels * 2 * 2))
            .build()
        track.play()
        thread = Thread(::run, "playback").apply { start() }
    }

    val outputLatencyMs get() = track.bufferSizeInFrames * 1000 / SAMPLE_RATE

    val outputName: String get() = when (track.routedDevice?.type) {
        AudioDeviceInfo.TYPE_WIRED_HEADPHONES, AudioDeviceInfo.TYPE_WIRED_HEADSET -> "Wired (3.5 mm)"
        AudioDeviceInfo.TYPE_USB_DEVICE, AudioDeviceInfo.TYPE_USB_HEADSET -> "USB audio"
        AudioDeviceInfo.TYPE_BLUETOOTH_A2DP, AudioDeviceInfo.TYPE_BLE_HEADSET, AudioDeviceInfo.TYPE_BLE_SPEAKER -> "Bluetooth"
        AudioDeviceInfo.TYPE_BUILTIN_SPEAKER -> "Phone speaker"
        null -> "Starting"
        else -> "External output"
    }

    fun setMuted(value: Boolean) {
        muted = value
        track.setVolume(if (value) 0f else 1f)
    }

    private fun newDecoder(): MediaCodec {
        val head = ByteBuffer.allocate(19).order(ByteOrder.LITTLE_ENDIAN).apply {
            put("OpusHead".toByteArray()); put(1); put(channels.toByte())
            putShort(PRE_SKIP.toShort()); putInt(SAMPLE_RATE); putShort(0); put(0)
            flip()
        }
        fun nanos(value: Long) = ByteBuffer.allocate(8).order(ByteOrder.nativeOrder()).putLong(value).apply { flip() }
        val format = MediaFormat.createAudioFormat(MediaFormat.MIMETYPE_AUDIO_OPUS, SAMPLE_RATE, channels).apply {
            setByteBuffer("csd-0", head)
            setByteBuffer("csd-1", nanos(PRE_SKIP * 1_000_000_000L / SAMPLE_RATE))
            setByteBuffer("csd-2", nanos(80_000_000L))
        }
        return MediaCodec.createDecoderByType(MediaFormat.MIMETYPE_AUDIO_OPUS).apply {
            configure(format, null, null, 0)
            start()
        }
    }

    private fun run() {
        var codec: MediaCodec? = null
        try {
            val decoder = newDecoder().also { codec = it }
            val silence = ShortArray(FRAME_SAMPLES * channels)
            val info = MediaCodec.BufferInfo()
            var pts = 0L
            while (running) {
                val next = jitter.poll()
                if (next !is JitterBuffer.Next.Packet) {
                    if (track.write(silence, 0, silence.size) <= 0) SystemClock.sleep(20)
                    continue
                }
                val inIndex = decoder.dequeueInputBuffer(10_000)
                if (inIndex >= 0) {
                    decoder.getInputBuffer(inIndex)!!.apply { clear(); put(next.data) }
                    decoder.queueInputBuffer(inIndex, 0, next.data.size, pts, 0)
                    pts += 20_000
                }
                var wait = 10_000L
                while (running) {
                    val out = decoder.dequeueOutputBuffer(info, wait)
                    if (out == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) continue
                    if (out < 0) break
                    val buffer = decoder.getOutputBuffer(out)!!
                    buffer.position(info.offset)
                    buffer.limit(info.offset + info.size)
                    track.write(buffer, info.size, AudioTrack.WRITE_BLOCKING)
                    decoder.releaseOutputBuffer(out, false)
                    wait = 0
                }
            }
        } catch (e: Exception) {
            if (running) onError("Playback stopped: ${e.message}")
        } finally {
            codec?.release()
        }
    }

    fun stop() {
        running = false
        runCatching { track.pause(); track.flush() }
        thread.join(1000)
        track.release()
    }
}
