package com.soundbridge.core

import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.nio.ByteBuffer

const val SAMPLE_RATE = 48_000
const val FRAME_MS = 20
const val FRAME_SAMPLES = SAMPLE_RATE * FRAME_MS / 1000

/** Datagram layout: 8-byte sequence number, then the Opus packet sealed with that number as nonce. */
class AudioSender(key: ByteArray, private val host: InetAddress, private val port: Int) : AutoCloseable {
    private val socket = DatagramSocket()
    private val aead = Aead(key)
    private var seq = 0L

    fun send(opus: ByteArray, length: Int = opus.size) {
        val sealed = aead.seal(seq, opus, 0, length)
        val bytes = ByteBuffer.allocate(8 + sealed.size).putLong(seq).put(sealed).array()
        seq++
        socket.send(DatagramPacket(bytes, bytes.size, host, port))
    }

    override fun close() = socket.close()
}

/** Call [receive] from one thread. Datagrams that fail authentication are ignored. */
class AudioReceiver(key: ByteArray) : AutoCloseable {
    private val socket = DatagramSocket(0).apply { receiveBufferSize = 256 * 1024 }
    private val aead = Aead(key)
    private val buffer = ByteArray(4096)

    val port get() = socket.localPort

    /** Returns sequence number and Opus packet, or null once closed. */
    fun receive(): Pair<Long, ByteArray>? {
        val packet = DatagramPacket(buffer, buffer.size)
        while (!socket.isClosed) {
            try {
                packet.length = buffer.size
                socket.receive(packet)
                if (packet.length <= 8) continue
                val seq = ByteBuffer.wrap(buffer, 0, 8).long
                return seq to aead.open(seq, buffer, 8, packet.length - 8)
            } catch (e: java.security.GeneralSecurityException) {
                continue
            } catch (e: java.io.IOException) {
                if (socket.isClosed) break else continue
            }
        }
        return null
    }

    override fun close() = socket.close()
}
