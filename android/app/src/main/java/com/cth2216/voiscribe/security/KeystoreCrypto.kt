package com.cth2216.voiscribe.security

import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import java.security.KeyStore
import java.security.SecureRandom
import java.util.Base64
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

interface CryptoEngine {
    fun encrypt(plaintext: String, aad: ByteArray = ByteArray(0)): String
    fun decrypt(ciphertext: String, aad: ByteArray = ByteArray(0)): String
}

/**
 * Android Keystore AES-256-GCM encryption wrapper with optional AAD slot binding.
 * Stores 12-byte GCM IV + ciphertext encoded as Base64.
 */
class AndroidKeystoreCrypto(
    private val keyAlias: String = DEFAULT_KEY_ALIAS,
) : CryptoEngine {

    private fun getOrCreateKey(): SecretKey {
        val keyStore = KeyStore.getInstance(ANDROID_KEYSTORE).apply { load(null) }
        val existing = keyStore.getKey(keyAlias, null) as? SecretKey
        if (existing != null) return existing

        val keyGenerator = KeyGenerator.getInstance(
            KeyProperties.KEY_ALGORITHM_AES,
            ANDROID_KEYSTORE,
        )
        val spec = KeyGenParameterSpec.Builder(
            keyAlias,
            KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT,
        )
            .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
            .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
            .setKeySize(256)
            .setRandomizedEncryptionRequired(true)
            .build()
        keyGenerator.init(spec)
        return keyGenerator.generateKey()
    }

    override fun encrypt(plaintext: String, aad: ByteArray): String {
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.ENCRYPT_MODE, getOrCreateKey())
        if (aad.isNotEmpty()) {
            cipher.updateAAD(aad)
        }
        val iv = cipher.iv
        require(iv.size == GCM_IV_LENGTH_BYTES) { "Unexpected GCM IV length: ${iv.size}" }
        val encrypted = cipher.doFinal(plaintext.toByteArray(Charsets.UTF_8))
        val combined = ByteArray(iv.size + encrypted.size)
        System.arraycopy(iv, 0, combined, 0, iv.size)
        System.arraycopy(encrypted, 0, combined, iv.size, encrypted.size)
        return Base64.getEncoder().encodeToString(combined)
    }

    override fun decrypt(ciphertext: String, aad: ByteArray): String {
        val combined = Base64.getDecoder().decode(ciphertext)
        require(combined.size > GCM_IV_LENGTH_BYTES) { "Invalid ciphertext payload" }
        val iv = combined.copyOfRange(0, GCM_IV_LENGTH_BYTES)
        val body = combined.copyOfRange(GCM_IV_LENGTH_BYTES, combined.size)
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.DECRYPT_MODE, getOrCreateKey(), GCMParameterSpec(GCM_TAG_LENGTH_BITS, iv))
        if (aad.isNotEmpty()) {
            cipher.updateAAD(aad)
        }
        val decrypted = cipher.doFinal(body)
        return String(decrypted, Charsets.UTF_8)
    }

    companion object {
        const val ANDROID_KEYSTORE = "AndroidKeyStore"
        const val DEFAULT_KEY_ALIAS = "voiscribe_master_aes_gcm_v1"
        const val TRANSFORMATION = "AES/GCM/NoPadding"
        const val GCM_IV_LENGTH_BYTES = 12
        const val GCM_TAG_LENGTH_BITS = 128
    }
}

/**
 * Pure JVM AES-256-GCM implementation for unit tests where AndroidKeyStore is unavailable.
 */
class JvmAesGcmCrypto(
    private val key: SecretKey = generateKey(),
) : CryptoEngine {
    private val random = SecureRandom()

    override fun encrypt(plaintext: String, aad: ByteArray): String {
        val iv = ByteArray(AndroidKeystoreCrypto.GCM_IV_LENGTH_BYTES)
        random.nextBytes(iv)
        val cipher = Cipher.getInstance(AndroidKeystoreCrypto.TRANSFORMATION)
        cipher.init(
            Cipher.ENCRYPT_MODE,
            key,
            GCMParameterSpec(AndroidKeystoreCrypto.GCM_TAG_LENGTH_BITS, iv),
        )
        if (aad.isNotEmpty()) {
            cipher.updateAAD(aad)
        }
        val encrypted = cipher.doFinal(plaintext.toByteArray(Charsets.UTF_8))
        val combined = ByteArray(iv.size + encrypted.size)
        System.arraycopy(iv, 0, combined, 0, iv.size)
        System.arraycopy(encrypted, 0, combined, iv.size, encrypted.size)
        return Base64.getEncoder().encodeToString(combined)
    }

    override fun decrypt(ciphertext: String, aad: ByteArray): String {
        val combined = Base64.getDecoder().decode(ciphertext)
        require(combined.size > AndroidKeystoreCrypto.GCM_IV_LENGTH_BYTES) { "Invalid ciphertext payload" }
        val iv = combined.copyOfRange(0, AndroidKeystoreCrypto.GCM_IV_LENGTH_BYTES)
        val body = combined.copyOfRange(AndroidKeystoreCrypto.GCM_IV_LENGTH_BYTES, combined.size)
        val cipher = Cipher.getInstance(AndroidKeystoreCrypto.TRANSFORMATION)
        cipher.init(
            Cipher.DECRYPT_MODE,
            key,
            GCMParameterSpec(AndroidKeystoreCrypto.GCM_TAG_LENGTH_BITS, iv),
        )
        if (aad.isNotEmpty()) {
            cipher.updateAAD(aad)
        }
        return String(cipher.doFinal(body), Charsets.UTF_8)
    }

    companion object {
        fun generateKey(): SecretKey {
            val gen = KeyGenerator.getInstance("AES")
            gen.init(256)
            return gen.generateKey()
        }
    }
}
