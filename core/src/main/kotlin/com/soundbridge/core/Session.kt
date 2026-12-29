package com.soundbridge.core

import java.io.*
import java.net.Socket
import java.security.MessageDigest

/** How the two phones prove who they are. */
enum class AuthMode {
    /** A 256-bit one-time secret read from the receiver's QR code. */
    QR,
    /** A long-term key stored by a previous pairing. */
    PAIRED,
    /** No shared secret yet: both users compare a 6-digit code. */
    CODE,
}

data class Identity(val deviceId: String, val name: String)

class AuthException(message: String) : IOException(message)

/** An authenticated, encrypted connection. [send] is thread safe; call [receive] from one thread. */
class Session(
    val peer: Identity,
    val mode: AuthMode,
    /** Store this to reconnect later with [AuthMode.PAIRED]. */
    val pairingKey: ByteArray,
    val audioKey: ByteArray,
    private val socket: Socket,
    private val input: DataInputStream,
    private val output: DataOutputStream,
    sendKey: ByteArray,
    receiveKey: ByteArray,
) : Closeable {
    private val sealer = Aead(sendKey)
    private val opener = Aead(receiveKey)
    private var sendCounter = 0L
    private var receiveCounter = 0L

    val remoteAddress get() = socket.inetAddress

    @Synchronized
    fun send(message: Message) = output.writeFrame(sealer.seal(sendCounter++, message.toBytes()))

    /** Blocks until a message arrives. Replayed, reordered or altered frames throw. */
    fun receive(): Message = Message.fromBytes(opener.open(receiveCounter++, input.readFrame()))

    override fun close() = socket.close()
}

object Handshake {
    private const val HANDSHAKE_TIMEOUT_MS = 90_000
    private const val IDLE_TIMEOUT_MS = 6_000

    /**
     * Sender side. [secret] is the QR secret or stored pairing key (ignored for CODE).
     * [confirmCode] is only called in CODE mode and may block while the user compares digits.
     */
    fun connect(
        socket: Socket,
        me: Identity,
        mode: AuthMode,
        secret: ByteArray?,
        confirmCode: (code: String, peer: Identity) -> Boolean = { _, _ -> false },
    ): Session {
        socket.soTimeout = HANDSHAKE_TIMEOUT_MS
        val input = DataInputStream(BufferedInputStream(socket.getInputStream()))
        val output = DataOutputStream(BufferedOutputStream(socket.getOutputStream()))
        val keys = Crypto.newKeyPair()
        val nonce = Crypto.randomBytes(32)

        // Committing to our key before seeing theirs stops a man in the middle from
        // searching for keys that make both 6-digit codes match.
        val hello = encode {
            writeByte(PROTOCOL_VERSION); writeByte(mode.ordinal)
            writeUTF(me.deviceId); writeUTF(me.name.take(40))
            writeBlob(Crypto.sha256(keys.public.encoded, nonce))
        }
        output.writeFrame(hello)

        val challenge = input.readFrame()
        val c = challenge.reader()
        if (!c.readBoolean()) throw AuthException("Receiver refused: ${c.readUTF()}")
        val peer = Identity(c.readUTF(), c.readUTF())
        val peerPublic = c.readBlob()
        c.readBlob() // receiver nonce, covered by the transcript

        val reveal = encode { writeBlob(keys.public.encoded); writeBlob(nonce) }
        output.writeFrame(reveal)

        val k = Keys(Crypto.agree(keys, peerPublic), mode, secret, Crypto.sha256(hello, challenge, reveal))
        if (mode == AuthMode.CODE && !confirmCode(k.code, peer)) throw AuthException("Pairing cancelled")

        output.writeFrame(k.clientProof)
        val proof = try { input.readFrame() } catch (e: EOFException) {
            throw AuthException("Receiver rejected the pairing")
        }
        if (!MessageDigest.isEqual(proof, k.serverProof)) throw AuthException("Receiver failed authentication")

        socket.soTimeout = IDLE_TIMEOUT_MS
        return Session(peer, mode, k.pairing, k.audio, socket, input, output, k.clientToServer, k.serverToClient)
    }

    /**
     * Receiver side. [secretFor] returns the QR secret or stored key for this peer, or null to refuse.
     * [approve] may block while the user decides; [code] is non-null in CODE mode.
     */
    fun accept(
        socket: Socket,
        me: Identity,
        secretFor: (mode: AuthMode, peer: Identity) -> ByteArray?,
        approve: (peer: Identity, mode: AuthMode, code: String?) -> Boolean,
    ): Session {
        socket.soTimeout = 10_000
        val input = DataInputStream(BufferedInputStream(socket.getInputStream()))
        val output = DataOutputStream(BufferedOutputStream(socket.getOutputStream()))

        val hello = input.readFrame()
        val h = hello.reader()
        if (h.readUnsignedByte() != PROTOCOL_VERSION) refuse(output, "different app version")
        val mode = AuthMode.entries.getOrNull(h.readUnsignedByte()) ?: throw AuthException("bad mode")
        val peer = Identity(h.readUTF(), h.readUTF())
        val commitment = h.readBlob()
        val secret = if (mode == AuthMode.CODE) null else
            secretFor(mode, peer) ?: refuse(output, "not paired or QR code expired")

        val keys = Crypto.newKeyPair()
        val challenge = encode {
            writeBoolean(true); writeUTF(me.deviceId); writeUTF(me.name.take(40))
            writeBlob(keys.public.encoded); writeBlob(Crypto.randomBytes(32))
        }
        output.writeFrame(challenge)

        val reveal = input.readFrame()
        val r = reveal.reader()
        val peerPublic = r.readBlob()
        val peerNonce = r.readBlob()
        if (!MessageDigest.isEqual(commitment, Crypto.sha256(peerPublic, peerNonce))) {
            throw AuthException("commitment mismatch")
        }
        val k = Keys(Crypto.agree(keys, peerPublic), mode, secret, Crypto.sha256(hello, challenge, reveal))

        // QR and stored-key peers must prove knowledge of the secret before the user is asked anything.
        socket.soTimeout = HANDSHAKE_TIMEOUT_MS
        if (mode == AuthMode.CODE && !approve(peer, mode, k.code)) throw AuthException("Pairing declined")
        if (!MessageDigest.isEqual(input.readFrame(), k.clientProof)) throw AuthException("Sender failed authentication")
        if (mode != AuthMode.CODE && !approve(peer, mode, null)) throw AuthException("Connection declined")
        output.writeFrame(k.serverProof)

        socket.soTimeout = IDLE_TIMEOUT_MS
        return Session(peer, mode, k.pairing, k.audio, socket, input, output, k.serverToClient, k.clientToServer)
    }

    private fun refuse(output: DataOutputStream, reason: String): Nothing {
        output.writeFrame(encode { writeBoolean(false); writeUTF(reason) })
        throw AuthException(reason)
    }

    private class Keys(private val shared: ByteArray, mode: AuthMode, secret: ByteArray?, private val transcript: ByteArray) {
        private val salt = if (mode == AuthMode.CODE) ByteArray(0) else requireNotNull(secret)
        private fun derive(label: String) = Crypto.hkdf(shared, salt, label.toByteArray() + transcript)

        val clientToServer = derive("control c2s")
        val serverToClient = derive("control s2c")
        val audio = derive("audio")
        val clientProof = derive("proof client")
        val serverProof = derive("proof server")
        val pairing = if (mode == AuthMode.PAIRED) salt else derive("pairing")
        val code = derive("code").let {
            val v = it.take(4).fold(0L) { acc, b -> (acc shl 8) or (b.toLong() and 0xff) }
            "%06d".format(java.util.Locale.ROOT, v % 1_000_000)
        }
    }
}

/** Contents of the receiver's QR code. */
data class PairingQr(val host: String, val port: Int, val deviceId: String, val secret: ByteArray) {
    fun encodeText() = "soundbridge:$PROTOCOL_VERSION:$host:$port:$deviceId:" +
        java.util.Base64.getUrlEncoder().withoutPadding().encodeToString(secret)

    companion object {
        fun parse(text: String): PairingQr? = runCatching {
            val p = text.split(":")
            require(p.size == 6 && p[0] == "soundbridge" && p[1].toInt() == PROTOCOL_VERSION)
            val secret = java.util.Base64.getUrlDecoder().decode(p[5])
            require(secret.size == 32)
            PairingQr(p[2], p[3].toInt().also { require(it in 1..65535) }, p[4], secret)
        }.getOrNull()
    }
}
