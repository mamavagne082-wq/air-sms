package com.airhybrid.app.core

import android.util.Base64
import java.security.KeyFactory
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.MessageDigest
import java.security.PrivateKey
import java.security.PublicKey
import java.security.SecureRandom
import java.security.Signature
import java.security.spec.ECGenParameterSpec
import java.security.spec.PKCS8EncodedKeySpec
import java.security.spec.X509EncodedKeySpec
import javax.crypto.Cipher
import javax.crypto.KeyAgreement
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * End-to-End Encryption utilities using AES-256-GCM and ECDH (secp256r1) key agreement.
 * Relayed packets remain opaque ciphertext; intermediate nodes never hold peer session keys.
 */
object CryptoManager {
    private const val ALGORITHM = "AES/GCM/NoPadding"
    private const val KEY_ALGORITHM = "AES"
    private const val TAG_LENGTH = 128
    private const val IV_LENGTH = 12
    private const val KEY_LENGTH = 32 // 256-bit AES
    private const val EC_CURVE = "secp256r1"
    private val secureRandom = SecureRandom()

    fun encrypt(plainText: String, keyBytes: ByteArray): String {
        val encrypted = encryptBytes(plainText.toByteArray(Charsets.UTF_8), keyBytes)
        return Base64.encodeToString(encrypted, Base64.NO_WRAP)
    }

    fun decrypt(encryptedBase64: String, keyBytes: ByteArray): String {
        val combined = Base64.decode(encryptedBase64, Base64.NO_WRAP)
        return String(decryptBytes(combined, keyBytes), Charsets.UTF_8)
    }

    fun encryptBytes(plainBytes: ByteArray, keyBytes: ByteArray, aad: ByteArray? = null): ByteArray {
        val key = normalizeKey(keyBytes)
        val iv = ByteArray(IV_LENGTH).apply { secureRandom.nextBytes(this) }
        val cipher = Cipher.getInstance(ALGORITHM)
        cipher.init(
            Cipher.ENCRYPT_MODE,
            SecretKeySpec(key, KEY_ALGORITHM),
            GCMParameterSpec(TAG_LENGTH, iv)
        )
        if (aad != null && aad.isNotEmpty()) {
            cipher.updateAAD(aad)
        }
        val cipherText = cipher.doFinal(plainBytes)
        val output = ByteArray(IV_LENGTH + cipherText.size)
        System.arraycopy(iv, 0, output, 0, IV_LENGTH)
        System.arraycopy(cipherText, 0, output, IV_LENGTH, cipherText.size)
        return output
    }

    fun decryptBytes(combined: ByteArray, keyBytes: ByteArray, aad: ByteArray? = null): ByteArray {
        require(combined.size > IV_LENGTH) { "Invalid ciphertext length" }
        val key = normalizeKey(keyBytes)
        val iv = combined.copyOfRange(0, IV_LENGTH)
        val cipherText = combined.copyOfRange(IV_LENGTH, combined.size)
        val cipher = Cipher.getInstance(ALGORITHM)
        cipher.init(
            Cipher.DECRYPT_MODE,
            SecretKeySpec(key, KEY_ALGORITHM),
            GCMParameterSpec(TAG_LENGTH, iv)
        )
        if (aad != null && aad.isNotEmpty()) {
            cipher.updateAAD(aad)
        }
        return cipher.doFinal(cipherText)
    }

    fun generateIdentityKeyPair(): KeyPair {
        val generator = KeyPairGenerator.getInstance("EC")
        generator.initialize(ECGenParameterSpec(EC_CURVE), secureRandom)
        return generator.generateKeyPair()
    }

    fun encodePublicKey(publicKey: PublicKey): String =
        Base64.encodeToString(publicKey.encoded, Base64.NO_WRAP)

    fun encodePrivateKey(privateKey: PrivateKey): String =
        Base64.encodeToString(privateKey.encoded, Base64.NO_WRAP)

    fun decodePublicKey(encoded: String): PublicKey? = runCatching {
        val bytes = Base64.decode(encoded, Base64.NO_WRAP)
        KeyFactory.getInstance("EC").generatePublic(X509EncodedKeySpec(bytes))
    }.getOrNull()

    fun decodePrivateKey(encoded: String): PrivateKey? = runCatching {
        val bytes = Base64.decode(encoded, Base64.NO_WRAP)
        KeyFactory.getInstance("EC").generatePrivate(PKCS8EncodedKeySpec(bytes))
    }.getOrNull()

    /**
     * Derives a 256-bit shared AES key via ECDH + domain-separated SHA-256 KDF.
     */
    fun deriveSharedKey(myPrivateKey: PrivateKey, peerPublicKey: PublicKey): ByteArray {
        val agreement = KeyAgreement.getInstance("ECDH")
        agreement.init(myPrivateKey)
        agreement.doPhase(peerPublicKey, true)
        val sharedSecret = agreement.generateSecret()
        return sha256("AirHybrid-AES256-GCM-v1|".toByteArray(Charsets.UTF_8) + sharedSecret)
    }

    /**
     * Deterministic fallback pairwise key when a peer's ECDH public key has not been exchanged yet.
     * Replaced immediately once a HANDSHAKE packet carrying the peer's public key is received.
     */
    fun deriveBootstrapKey(idA: String, idB: String): ByteArray {
        val ordered = if (idA <= idB) "$idA|$idB" else "$idB|$idA"
        return sha256("AirHybrid-Bootstrap-v1|$ordered".toByteArray(Charsets.UTF_8))
    }

    fun deriveDeviceId(publicKey: PublicKey): String {
        val digest = sha256(publicKey.encoded)
        return digest.take(8).joinToString("") { "%02x".format(it) }
    }

    fun sha256(input: ByteArray): ByteArray =
        MessageDigest.getInstance("SHA-256").digest(input)

    fun randomBytes(size: Int = KEY_LENGTH): ByteArray =
        ByteArray(size).apply { secureRandom.nextBytes(this) }

    fun signEcdsa(privateKey: PrivateKey, data: String): String = runCatching {
        val sig = Signature.getInstance("SHA256withECDSA")
        sig.initSign(privateKey, secureRandom)
        sig.update(data.toByteArray(Charsets.UTF_8))
        Base64.encodeToString(sig.sign(), Base64.NO_WRAP)
    }.getOrDefault("")

    fun verifyEcdsa(publicKeyBase64: String, data: String, signatureBase64: String): Boolean = runCatching {
        if (publicKeyBase64.isBlank() || signatureBase64.isBlank()) return@runCatching false
        val pub = decodePublicKey(publicKeyBase64) ?: return@runCatching false
        val sigBytes = Base64.decode(signatureBase64, Base64.NO_WRAP)
        val sig = Signature.getInstance("SHA256withECDSA")
        sig.initVerify(pub)
        sig.update(data.toByteArray(Charsets.UTF_8))
        sig.verify(sigBytes)
    }.getOrDefault(false)

    private val staffSealKey: ByteArray by lazy {
        sha256("AMAirSms-Staff-Seal-v1|0000000001|alaminislam3829".toByteArray(Charsets.UTF_8))
    }

    fun sealModerationToken(plainJson: String): String =
        encrypt(plainJson, staffSealKey)

    fun unsealModerationToken(sealed: String): String =
        runCatching { decrypt(sealed, staffSealKey) }.getOrDefault("")

    fun encodeBase64(bytes: ByteArray): String =
        Base64.encodeToString(bytes, Base64.NO_WRAP)

    fun decodeBase64(str: String): ByteArray =
        Base64.decode(str, Base64.NO_WRAP)

    private fun normalizeKey(keyBytes: ByteArray): ByteArray {
        return if (keyBytes.size == KEY_LENGTH) keyBytes else sha256(keyBytes)
    }
}
