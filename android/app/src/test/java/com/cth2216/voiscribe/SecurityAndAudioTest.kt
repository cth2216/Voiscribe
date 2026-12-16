package com.cth2216.voiscribe

import com.cth2216.voiscribe.audio.AudioSafetyRules
import com.cth2216.voiscribe.security.DataStoreSecretVault
import com.cth2216.voiscribe.security.InMemoryEncryptedSecretVault
import com.cth2216.voiscribe.security.JvmAesGcmCrypto
import com.cth2216.voiscribe.security.SecretRedactor
import com.cth2216.voiscribe.security.StoredPairingRecord
import java.io.File
import java.nio.file.Files
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SecurityAndAudioTest {

    @Test
    fun aesGcmCryptoRoundTripUsesUniqueIvAndSeparatesVaultKeys() = runTest {
        val crypto = JvmAesGcmCrypto()
        val c1 = crypto.encrypt("AIzaSyFakeSecretValue123456789")
        val c2 = crypto.encrypt("AIzaSyFakeSecretValue123456789")
        assertNotEquals("Each AES-GCM encryption must use a fresh random IV", c1, c2)
        assertEquals("AIzaSyFakeSecretValue123456789", crypto.decrypt(c1))
        assertEquals("AIzaSyFakeSecretValue123456789", crypto.decrypt(c2))

        val vault = InMemoryEncryptedSecretVault(crypto)
        vault.saveGeminiApiKey("AIzaSyTestGeminiKey1234567890")
        vault.saveSyncBearerToken("0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef")

        assertEquals("AIzaSyTestGeminiKey1234567890", vault.getGeminiApiKey())
        assertEquals(
            "0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef",
            vault.getSyncBearerToken(),
        )
        // Stored ciphertext must never contain plaintext
        assertFalse(vault.rawCiphertextForTest("gemini")!!.contains("AIzaSy"))
        assertFalse(vault.rawCiphertextForTest("sync")!!.contains("0123456789abcdef"))

        // Clearing Gemini key must NOT affect Sync token
        vault.clearGeminiApiKey()
        assertNull(vault.getGeminiApiKey())
        assertEquals(
            "0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef",
            vault.getSyncBearerToken(),
        )

        // AAD slot isolation: substituting sync ciphertext into gemini slot MUST fail decryption
        val syncCipher = vault.rawCiphertextForTest("sync")!!
        vault.overwriteRawCiphertextForTest("gemini", syncCipher)
        assertNull("Cross-slot ciphertext substitution must fail AAD check", vault.getGeminiApiKey())

        // Legacy no-AAD ciphertext migrates transparently to AAD-bound ciphertext on read
        val legacyNoAadCipher = crypto.encrypt("AIzaSyLegacyKey1234567890", ByteArray(0))
        vault.overwriteRawCiphertextForTest("gemini", legacyNoAadCipher)
        assertEquals("AIzaSyLegacyKey1234567890", vault.getGeminiApiKey())
        val upgradedCipher = vault.rawCiphertextForTest("gemini")!!
        assertNotEquals("Legacy ciphertext must be re-encrypted with slot AAD", legacyNoAadCipher, upgradedCipher)
        assertTrue(
            "Upgraded ciphertext must fail empty-AAD decryption",
            runCatching { crypto.decrypt(upgradedCipher, ByteArray(0)) }.isFailure,
        )

        // Single-slot atomic pairing record (host + port + token + peerDeviceId) with dedicated AAD
        val rec1 = StoredPairingRecord("100.100.1.10", 48215, "token-host-A-1234567890", "win-a")
        val rec2 = StoredPairingRecord("100.100.2.20", 48216, "token-host-B-0987654321", "win-b")
        vault.savePairingRecord(rec1)
        assertEquals(rec1, vault.getPairingRecord())
        assertFalse(vault.rawCiphertextForTest("pairing")!!.contains("token-host-A"))

        // Atomic replacement updates host, port, and token together — never mixes old host + new token
        vault.savePairingRecord(rec2)
        val loaded = vault.getPairingRecord()!!
        assertEquals(rec2, loaded)
        assertEquals("100.100.2.20", loaded.host)
        assertEquals("token-host-B-0987654321", loaded.token)

        // Cross-slot substitution into pairing slot must fail dedicated AAD verification
        vault.overwriteRawCiphertextForTest("pairing", syncCipher)
        assertNull("Cross-slot ciphertext into pairing slot must fail AAD check", vault.getPairingRecord())
    }

    @Test
    fun pairingSlotRejectsValidPairingJsonEncryptedWithDifferentSlotAad() = runTest {
        val crypto = JvmAesGcmCrypto()
        val vault = InMemoryEncryptedSecretVault(crypto)
        val json = Json { ignoreUnknownKeys = false; encodeDefaults = true }
        val validRecord = StoredPairingRecord(
            host = "100.100.3.30",
            port = 48215,
            token = "valid-pairing-token-0123456789abcdef",
            peerDeviceId = "win-vivo-aad-test",
        )
        val validPairingJson = json.encodeToString(validRecord)

        // Encrypt the EXACT valid pairing JSON with OTHER slot AADs (sync, gemini, empty)
        val cipherWithSyncAad = crypto.encrypt(validPairingJson, DataStoreSecretVault.AAD_SYNC_BEARER_TOKEN)
        val cipherWithGeminiAad = crypto.encrypt(validPairingJson, DataStoreSecretVault.AAD_GEMINI_API_KEY)
        val cipherWithEmptyAad = crypto.encrypt(validPairingJson, ByteArray(0))

        // Confirm the ciphertext indeed decrypts to valid StoredPairingRecord JSON under its own AAD
        assertEquals(
            validRecord,
            json.decodeFromString<StoredPairingRecord>(
                crypto.decrypt(cipherWithSyncAad, DataStoreSecretVault.AAD_SYNC_BEARER_TOKEN),
            ),
        )

        // Writing any wrong-AAD ciphertext into the pairing slot MUST be rejected by AAD verification
        for (wrongAadCipher in listOf(cipherWithSyncAad, cipherWithGeminiAad, cipherWithEmptyAad)) {
            vault.overwriteRawCiphertextForTest("pairing", wrongAadCipher)
            assertNull(
                "Valid pairing JSON encrypted with non-pairing AAD must be rejected",
                vault.getPairingRecord(),
            )
        }

        // Control check: the exact same JSON encrypted with AAD_PAIRING_CONFIG succeeds
        val cipherWithPairingAad = crypto.encrypt(validPairingJson, DataStoreSecretVault.AAD_PAIRING_CONFIG)
        vault.overwriteRawCiphertextForTest("pairing", cipherWithPairingAad)
        assertEquals(validRecord, vault.getPairingRecord())
    }

    @Test
    fun secretRedactorMasksApiKeysBearerTokensAndQueryParams() {
        val fakeKey = "AIzaSyFakeTestKey1234567890abcd"
        val fakeToken = "abcdef0123456789abcdef0123456789abcdef0123456789abcdef0123456789"
        val raw = "Failed x-goog-api-key=$fakeKey Authorization: Bearer $fakeToken url=https://ex.com?key=secret123&token=tok999"
        val cleaned = SecretRedactor.redact(raw, fakeKey, fakeToken)

        assertFalse(cleaned.contains(fakeKey))
        assertFalse(cleaned.contains(fakeToken))
        assertFalse(cleaned.contains("secret123"))
        assertFalse(cleaned.contains("tok999"))
        assertTrue(cleaned.contains("[REDACTED_KEY]"))
        assertTrue(cleaned.contains("key=[REDACTED]"))
        assertTrue(cleaned.contains("token=[REDACTED]"))

        assertTrue(SecretRedactor.friendlyHttpError(401).contains("API 키"))
        assertTrue(SecretRedactor.friendlyHttpError(403).contains("API 키"))
        assertTrue(SecretRedactor.friendlyHttpError(429).contains("한도"))
        assertTrue(SecretRedactor.friendlyHttpError(503).contains("불안정"))
        assertTrue(SecretRedactor.friendlyNetworkError(true).contains("시간"))
        assertTrue(SecretRedactor.friendlyNetworkError(false).contains("네트워크"))
    }

    @Test
    fun audioSafetyRulesSkipShortOrSilentAndPurgeOrphanedCacheFiles() {
        assertTrue(AudioSafetyRules.shouldSkipAsSilent(durationSec = 0.35, maxAmplitude = 5000))
        assertTrue(AudioSafetyRules.shouldSkipAsSilent(durationSec = 2.0, maxAmplitude = 100))
        assertFalse(AudioSafetyRules.shouldSkipAsSilent(durationSec = 1.2, maxAmplitude = 2000))

        assertNull(AudioSafetyRules.computeCountdownRemaining(elapsedSec = 100, maxRecordingSec = 180))
        assertEquals(10, AudioSafetyRules.computeCountdownRemaining(elapsedSec = 170, maxRecordingSec = 180))
        assertEquals(1, AudioSafetyRules.computeCountdownRemaining(elapsedSec = 179, maxRecordingSec = 180))

        val tempDir = Files.createTempDirectory("voiscribe_audio_test").toFile()
        try {
            val rec1 = File(tempDir, "${AudioSafetyRules.CACHE_FILE_PREFIX}1.m4a").apply { writeBytes(ByteArray(128) { 7 }) }
            val rec2 = File(tempDir, "${AudioSafetyRules.CACHE_FILE_PREFIX}2.m4a").apply { writeBytes(ByteArray(64) { 9 }) }
            val keep = File(tempDir, "other_file.txt").apply { writeText("keep") }

            val removed = AudioSafetyRules.purgeOrphanedRecordings(tempDir)
            assertEquals(2, removed)
            assertFalse(rec1.exists())
            assertFalse(rec2.exists())
            assertTrue(keep.exists())
        } finally {
            tempDir.deleteRecursively()
        }
    }
}
