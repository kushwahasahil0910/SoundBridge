package com.soundbridge.core

import java.math.BigInteger
import java.security.*
import java.security.interfaces.ECPublicKey
import java.security.spec.*
import javax.crypto.Cipher
import javax.crypto.KeyAgreement
import javax.crypto.Mac
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

/** Standard primitives only: ECDH P-256, HMAC-SHA256, HKDF (RFC 5869), AES-256-GCM. */
object Crypto {
    private val random = SecureRandom()

    fun randomBytes(n: Int) = ByteArray(n).also(random::nextBytes)

    fun sha256(vararg parts: ByteArray): ByteArray =
        MessageDigest.getInstance("SHA-256").apply { parts.forEach(::update) }.digest()

    fun hmac(key: ByteArray, vararg parts: ByteArray): ByteArray =
        Mac.getInstance("HmacSHA256").run {
            init(SecretKeySpec(key, "HmacSHA256"))
            parts.forEach(::update)
            doFinal()
        }

    fun hkdf(ikm: ByteArray, salt: ByteArray, info: ByteArray, length: Int = 32): ByteArray {
        val prk = hmac(if (salt.isEmpty()) ByteArray(32) else salt, ikm)
        var block = ByteArray(0)
        var out = ByteArray(0)
        var i = 1
        while (out.size < length) {
            block = hmac(prk, block, info, byteArrayOf(i++.toByte()))
            out += block
        }
        return out.copyOf(length)
    }

    fun newKeyPair(): KeyPair =
        KeyPairGenerator.getInstance("EC").run {
            initialize(ECGenParameterSpec("secp256r1"), random)
            generateKeyPair()
        }

    /** ECDH with the peer's X.509-encoded public key. Rejects points that are not on P-256. */
    fun agree(own: KeyPair, peerEncoded: ByteArray): ByteArray {
        val peer = KeyFactory.getInstance("EC").generatePublic(X509EncodedKeySpec(peerEncoded)) as ECPublicKey
        val curve = (own.public as ECPublicKey).params.curve
        val p = (curve.field as ECFieldFp).p
        val w = peer.w
        require(w != ECPoint.POINT_INFINITY) { "invalid peer key" }
        val left = w.affineY.modPow(BigInteger.valueOf(2), p)
        val right = w.affineX.modPow(BigInteger.valueOf(3), p).add(curve.a.multiply(w.affineX)).add(curve.b).mod(p)
        require(left == right) { "invalid peer key" }
        return KeyAgreement.getInstance("ECDH").run {
            init(own.private)
            doPhase(peer, true)
            generateSecret()
        }
    }
}

/**
 * AES-GCM where the 96-bit nonce is a counter. Each key is used in one direction for one session,
 * and a counter value must never be reused for sealing. Not thread safe.
 */
class Aead(key: ByteArray) {
    private val keySpec = SecretKeySpec(key, "AES")
    private val cipher = Cipher.getInstance("AES/GCM/NoPadding")

    private fun nonce(counter: Long) = ByteArray(12).also {
        for (i in 0 until 8) it[11 - i] = (counter ushr (8 * i)).toByte()
    }

    fun seal(counter: Long, plain: ByteArray, offset: Int = 0, length: Int = plain.size): ByteArray {
        cipher.init(Cipher.ENCRYPT_MODE, keySpec, GCMParameterSpec(128, nonce(counter)))
        return cipher.doFinal(plain, offset, length)
    }

    /** Throws if the data was modified or the key or counter is wrong. */
    fun open(counter: Long, sealed: ByteArray, offset: Int = 0, length: Int = sealed.size): ByteArray {
        cipher.init(Cipher.DECRYPT_MODE, keySpec, GCMParameterSpec(128, nonce(counter)))
        return cipher.doFinal(sealed, offset, length)
    }
}
