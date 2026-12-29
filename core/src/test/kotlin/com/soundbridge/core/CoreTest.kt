package com.soundbridge.core

import org.junit.Assert.*
import org.junit.Test
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

class CoreTest {
    private val sender = Identity("sender-id", "Phone A")
    private val receiver = Identity("receiver-id", "Phone B")

    private fun pair(
        mode: AuthMode,
        clientSecret: ByteArray?,
        serverSecret: ByteArray?,
        approve: (String?) -> Boolean = { true },
        codes: MutableList<String> = mutableListOf(),
    ): Pair<Result<Session>, Result<Session>> {
        val pool = Executors.newFixedThreadPool(2)
        ServerSocket(0, 1, InetAddress.getLoopbackAddress()).use { server ->
            val s = pool.submit<Result<Session>> {
                val socket = server.accept()
                runCatching {
                    Handshake.accept(socket, receiver, { _, _ -> serverSecret }) { _, _, code ->
                        code?.let { synchronized(codes) { codes.add(it) } }
                        approve(code)
                    }
                }.onFailure { socket.close() }
            }
            val c = pool.submit<Result<Session>> {
                val socket = Socket(server.inetAddress, server.localPort)
                runCatching {
                    Handshake.connect(socket, sender, mode, clientSecret) { code, _ ->
                        synchronized(codes) { codes.add(code) }; true
                    }
                }.onFailure { socket.close() }
            }
            val result = c.get(20, TimeUnit.SECONDS) to s.get(20, TimeUnit.SECONDS)
            pool.shutdown()
            return result
        }
    }

    @Test fun hkdfMatchesRfc5869() {
        fun hex(s: String) = s.chunked(2).map { it.toInt(16).toByte() }.toByteArray()
        val okm = Crypto.hkdf(ByteArray(22) { 0x0b }, hex("000102030405060708090a0b0c"), hex("f0f1f2f3f4f5f6f7f8f9"), 42)
        assertArrayEquals(hex("3cb25f25faacd57a90434f64d0362f2a2d2d0a90cf1a5a4c5db02d56ecc4c5bf34007208d5b887185865"), okm)
    }

    @Test fun qrPairingThenReconnectWithStoredKey() {
        val secret = Crypto.randomBytes(32)
        val (c, s) = pair(AuthMode.QR, secret, secret)
        val client = c.getOrThrow(); val server = s.getOrThrow()
        assertArrayEquals(client.pairingKey, server.pairingKey)
        client.send(Message.SetVolume(42)); client.send(Message.SetMute(true))
        assertEquals(Message.SetVolume(42), server.receive())
        assertEquals(Message.SetMute(true), server.receive())
        server.send(Message.ReceiverState(42, true, "Wired headphones", 100, 40, 0.5f))
        assertEquals(42, (client.receive() as Message.ReceiverState).volumePercent)

        val (c2, s2) = pair(AuthMode.PAIRED, client.pairingKey, server.pairingKey)
        assertEquals("Phone B", c2.getOrThrow().peer.name)
        assertFalse("session keys must be fresh", c2.getOrThrow().audioKey.contentEquals(client.audioKey))
        assertArrayEquals(client.pairingKey, s2.getOrThrow().pairingKey)
    }

    @Test fun wrongSecretIsRejected() {
        val (c, s) = pair(AuthMode.QR, Crypto.randomBytes(32), Crypto.randomBytes(32))
        assertTrue(c.isFailure); assertTrue(s.isFailure)
    }

    @Test fun unknownPeerIsRefused() {
        val (c, s) = pair(AuthMode.PAIRED, Crypto.randomBytes(32), null)
        assertTrue(c.exceptionOrNull() is AuthException); assertTrue(s.isFailure)
    }

    @Test fun codePairingShowsSameDigitsAndCanBeDeclined() {
        val codes = mutableListOf<String>()
        val (c, s) = pair(AuthMode.CODE, null, null, codes = codes)
        assertTrue(c.isSuccess && s.isSuccess)
        assertEquals(2, codes.size); assertEquals(codes[0], codes[1]); assertEquals(6, codes[0].length)
        val (c2, s2) = pair(AuthMode.CODE, null, null, approve = { false })
        assertTrue(c2.isFailure && s2.isFailure)
    }

    @Test fun tamperedFrameFailsAuthentication() {
        val aead = Aead(Crypto.randomBytes(32))
        val sealed = aead.seal(1, "hello".toByteArray())
        sealed[0] = (sealed[0] + 1).toByte()
        assertThrows(Exception::class.java) { aead.open(1, sealed) }
    }

    @Test fun messagesRoundTripAndClamp() {
        listOf(
            Message.StreamConfig(2, 128_000), Message.StreamReady(5000), Message.AdjustVolume(-1),
            Message.Ping(123L), Message.Pong(123L), Message.Bye,
        ).forEach { assertEquals(it, Message.fromBytes(it.toBytes())) }
        assertEquals(Message.SetVolume(100), Message.fromBytes(Message.SetVolume(200).toBytes()))
    }

    @Test fun encryptedAudioOverUdp() {
        val key = Crypto.randomBytes(32)
        AudioReceiver(key).use { rx ->
            AudioSender(Crypto.randomBytes(32), InetAddress.getLoopbackAddress(), rx.port).use {
                it.send(byteArrayOf(9, 9, 9)) // wrong key: must be ignored
            }
            AudioSender(key, InetAddress.getLoopbackAddress(), rx.port).use { tx ->
                repeat(3) { tx.send(byteArrayOf(it.toByte(), 2, 3)) }
                repeat(3) {
                    val (seq, data) = rx.receive()!!
                    assertEquals(it.toLong(), seq); assertEquals(it.toByte(), data[0])
                }
            }
        }
    }

    private fun JitterBuffer.add(seq: Long) = offer(seq, byteArrayOf(seq.toByte()), seq * 20.0)
    private fun JitterBuffer.value() = (poll() as JitterBuffer.Next.Packet).data[0].toInt()

    @Test fun jitterBufferReordersAndReportsLoss() {
        val b = JitterBuffer()
        listOf(0L, 2, 1, 4).forEach { b.add(it) }
        assertTrue(b.poll() is JitterBuffer.Next.Buffering)
        b.add(5)
        assertEquals(listOf(0, 1, 2), List(3) { b.value() })
        assertTrue(b.poll() is JitterBuffer.Next.Lost) // 3 never arrived
        b.add(3) // too late
        assertEquals(4, b.value())
        assertEquals(20f, b.takeLossPercent(), 0.01f)
    }

    @Test fun jitterBufferGrowsAfterRunningDry() {
        val b = JitterBuffer()
        val start = b.targetFrames
        repeat(start) { b.add(it.toLong()) }
        repeat(start) { b.value() }
        assertTrue(b.poll() is JitterBuffer.Next.Buffering)
        assertEquals(start + 2, b.targetFrames)
    }

    @Test fun jitterBufferShrinksOnCalmNetworkAndBoundsLatency() {
        val b = JitterBuffer(calmFramesBeforeShrink = 10)
        repeat(5) { b.add(it.toLong()) }
        for (i in 5L until 60L) { b.poll(); b.add(i) }
        assertEquals(3, b.targetFrames)
        for (i in 60L until 200L) b.add(i)
        assertTrue(b.depthFrames <= 25)
    }

    @Test fun qrTextRoundTrip() {
        val qr = PairingQr("192.168.1.20", 45678, "abc", Crypto.randomBytes(32))
        val parsed = PairingQr.parse(qr.encodeText())!!
        assertEquals(qr.host, parsed.host); assertArrayEquals(qr.secret, parsed.secret)
        assertNull(PairingQr.parse("https://example.com"))
    }

    @Test fun blockedCaptureAndLevels() {
        val d = BlockedCaptureDetector(100)
        repeat(4) { assertFalse(d.update(silent = true, playing = true)) }
        assertTrue(d.update(silent = true, playing = true))
        assertFalse(d.update(silent = true, playing = false))
        assertTrue(isDigitalSilence(ShortArray(10)))
        assertEquals(0f, audioLevel(ShortArray(10)), 0f)
        assertEquals(1f, audioLevel(ShortArray(10) { Short.MIN_VALUE }), 0.001f)
    }
}
