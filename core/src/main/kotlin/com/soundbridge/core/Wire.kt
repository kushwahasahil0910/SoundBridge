package com.soundbridge.core

import java.io.*

const val PROTOCOL_VERSION = 1
const val SERVICE_TYPE = "_soundbridge._tcp."
private const val MAX_FRAME = 4096

/** Length-prefixed frame with a hard size limit, so an unauthenticated peer cannot exhaust memory. */
internal fun DataOutputStream.writeFrame(bytes: ByteArray) {
    require(bytes.size <= MAX_FRAME)
    writeShort(bytes.size)
    write(bytes)
    flush()
}

internal fun DataInputStream.readFrame(): ByteArray {
    val n = readUnsignedShort()
    if (n > MAX_FRAME) throw IOException("frame too large: $n")
    return ByteArray(n).also { readFully(it) }
}

internal fun encode(block: DataOutputStream.() -> Unit): ByteArray =
    ByteArrayOutputStream().also { DataOutputStream(it).apply(block).flush() }.toByteArray()

internal fun ByteArray.reader() = DataInputStream(ByteArrayInputStream(this))

internal fun DataOutputStream.writeBlob(b: ByteArray) { writeShort(b.size); write(b) }
internal fun DataInputStream.readBlob(): ByteArray = ByteArray(readUnsignedShort()).also { readFully(it) }

/** Messages on the encrypted control channel. */
sealed class Message {
    /** Sender to receiver: audio format that will follow. */
    data class StreamConfig(val channels: Int, val bitrate: Int) : Message()
    /** Receiver to sender: UDP port ready for audio. */
    data class StreamReady(val udpPort: Int) : Message()
    data class SetVolume(val percent: Int) : Message()
    data class AdjustVolume(val direction: Int) : Message()
    data class SetMute(val muted: Boolean) : Message()
    data class ReceiverState(
        val volumePercent: Int,
        val muted: Boolean,
        val output: String,
        val bufferMs: Int,
        val outputMs: Int,
        val lossPercent: Float,
    ) : Message()
    data class Ping(val sentAtNanos: Long) : Message()
    data class Pong(val sentAtNanos: Long) : Message()
    /** Deliberate disconnect: the peer must not reconnect automatically. */
    data object Bye : Message()

    fun toBytes(): ByteArray = encode {
        when (val m = this@Message) {
            is StreamConfig -> { writeByte(1); writeByte(m.channels); writeInt(m.bitrate) }
            is StreamReady -> { writeByte(2); writeInt(m.udpPort) }
            is SetVolume -> { writeByte(3); writeByte(m.percent) }
            is AdjustVolume -> { writeByte(4); writeByte(m.direction) }
            is SetMute -> { writeByte(5); writeBoolean(m.muted) }
            is ReceiverState -> {
                writeByte(6); writeByte(m.volumePercent); writeBoolean(m.muted); writeUTF(m.output.take(80))
                writeInt(m.bufferMs); writeInt(m.outputMs); writeFloat(m.lossPercent)
            }
            is Ping -> { writeByte(7); writeLong(m.sentAtNanos) }
            is Pong -> { writeByte(8); writeLong(m.sentAtNanos) }
            Bye -> writeByte(9)
        }
    }

    companion object {
        fun fromBytes(bytes: ByteArray): Message = bytes.reader().run {
            when (val type = readUnsignedByte()) {
                1 -> StreamConfig(readUnsignedByte().coerceIn(1, 2), readInt().coerceIn(16_000, 320_000))
                2 -> StreamReady(readInt())
                3 -> SetVolume(readUnsignedByte().coerceIn(0, 100))
                4 -> AdjustVolume(readByte().toInt().coerceIn(-1, 1))
                5 -> SetMute(readBoolean())
                6 -> ReceiverState(readUnsignedByte(), readBoolean(), readUTF(), readInt(), readInt(), readFloat())
                7 -> Ping(readLong())
                8 -> Pong(readLong())
                9 -> Bye
                else -> throw IOException("unknown message $type")
            }
        }
    }
}
