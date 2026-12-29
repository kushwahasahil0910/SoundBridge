package com.soundbridge.audio

import android.annotation.SuppressLint
import android.media.*
import android.media.projection.MediaProjection
import com.soundbridge.core.FRAME_SAMPLES
import com.soundbridge.core.SAMPLE_RATE

/** Captures other apps' playback and encodes 20 ms Opus frames on its own thread. */
class CaptureEncoder(
    projection: MediaProjection,
    @Volatile var bitrate: Int,
    private val onFrame: (ByteArray) -> Unit,
    private val onPcm: (ShortArray) -> Unit,
    private val onError: (String) -> Unit,
) {
    private val record: AudioRecord
    val channels: Int
    @Volatile private var running = true
    private val thread: Thread

    init {
        val config = AudioPlaybackCaptureConfiguration.Builder(projection)
            .addMatchingUsage(AudioAttributes.USAGE_MEDIA)
            .addMatchingUsage(AudioAttributes.USAGE_GAME)
            .addMatchingUsage(AudioAttributes.USAGE_UNKNOWN)
            .build()
        val stereo = runCatching { create(config, AudioFormat.CHANNEL_IN_STEREO) }.getOrNull()
        record = stereo ?: create(config, AudioFormat.CHANNEL_IN_MONO)
        channels = if (stereo != null) 2 else 1
        record.startRecording()
        thread = Thread(::run, "capture").apply { start() }
    }

    @SuppressLint("MissingPermission") // the activity requests RECORD_AUDIO before starting the service
    private fun create(config: AudioPlaybackCaptureConfiguration, mask: Int): AudioRecord {
        val format = AudioFormat.Builder().setEncoding(AudioFormat.ENCODING_PCM_16BIT)
            .setSampleRate(SAMPLE_RATE).setChannelMask(mask).build()
        val min = AudioRecord.getMinBufferSize(SAMPLE_RATE, mask, AudioFormat.ENCODING_PCM_16BIT)
        val record = AudioRecord.Builder().setAudioFormat(format).setBufferSizeInBytes(min.coerceAtLeast(FRAME_SAMPLES * 16))
            .setAudioPlaybackCaptureConfig(config).build()
        if (record.state != AudioRecord.STATE_INITIALIZED) {
            record.release()
            error("AudioRecord failed to initialise")
        }
        return record
    }

    private fun newCodec(rate: Int): MediaCodec {
        val format = MediaFormat.createAudioFormat(MediaFormat.MIMETYPE_AUDIO_OPUS, SAMPLE_RATE, channels).apply {
            setInteger(MediaFormat.KEY_BIT_RATE, rate)
            setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, FRAME_SAMPLES * channels * 2)
        }
        return MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_AUDIO_OPUS).apply {
            configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
            start()
        }
    }

    private fun run() {
        var codec: MediaCodec? = null
        try {
            var rate = bitrate
            var encoder = newCodec(rate).also { codec = it }
            val pcm = ShortArray(FRAME_SAMPLES * channels)
            val info = MediaCodec.BufferInfo()
            var frames = 0L
            while (running) {
                var filled = 0
                while (running && filled < pcm.size) {
                    val n = record.read(pcm, filled, pcm.size - filled)
                    check(n >= 0) { "audio read error $n" }
                    filled += n
                }
                if (!running) break
                onPcm(pcm)
                if (rate != bitrate) {
                    rate = bitrate
                    encoder.release()
                    encoder = newCodec(rate).also { codec = it }
                }
                val inIndex = encoder.dequeueInputBuffer(10_000)
                if (inIndex >= 0) {
                    val input = encoder.getInputBuffer(inIndex)!!
                    input.clear()
                    input.asShortBuffer().put(pcm)
                    encoder.queueInputBuffer(inIndex, 0, pcm.size * 2, frames++ * 20_000, 0)
                }
                while (true) {
                    val out = encoder.dequeueOutputBuffer(info, 0)
                    if (out == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) continue
                    if (out < 0) break
                    if (info.size > 0 && info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG == 0) {
                        val buffer = encoder.getOutputBuffer(out)!!
                        buffer.position(info.offset)
                        onFrame(ByteArray(info.size).also { buffer.get(it) })
                    }
                    encoder.releaseOutputBuffer(out, false)
                }
            }
        } catch (e: Exception) {
            if (running) onError("Audio capture stopped: ${e.message}")
        } finally {
            codec?.release()
        }
    }

    fun stop() {
        running = false
        runCatching { record.stop() }
        thread.join(1000)
        record.release()
    }
}
