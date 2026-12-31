package com.cth2216.voiscribe

import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.mutablePreferencesOf
import androidx.datastore.preferences.core.stringPreferencesKey
import com.cth2216.voiscribe.providers.CustomEndpointManager
import com.cth2216.voiscribe.providers.PolishRequest
import com.cth2216.voiscribe.providers.ProviderException
import com.cth2216.voiscribe.providers.ProviderFactory
import com.cth2216.voiscribe.security.ApiKeySlot
import com.cth2216.voiscribe.security.DataStoreSecretVault
import com.cth2216.voiscribe.security.InMemoryEncryptedSecretVault
import com.cth2216.voiscribe.security.JvmAesGcmCrypto
import com.cth2216.voiscribe.storage.CustomEndpoint
import com.cth2216.voiscribe.storage.CustomEndpointsMigration
import com.cth2216.voiscribe.storage.PolishMode
import com.cth2216.voiscribe.storage.PolisherModel
import com.cth2216.voiscribe.storage.SettingsRepository
import com.sun.net.httpserver.HttpServer
import java.io.File
import java.net.InetSocketAddress
import java.nio.file.Files
import java.util.concurrent.CopyOnWriteArrayList
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class CustomEndpointsTest {
    private data class Captured(val path: String, val authorization: String?, val body: String)

    private val dir = Files.createTempDirectory("endpoints").toFile()
    private val storeScope = CoroutineScope(Dispatchers.IO + Job())
    private val captured = CopyOnWriteArrayList<Captured>()
    private val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
        createContext("/") { exchange ->
            captured.add(
                Captured(
                    exchange.requestURI.path,
                    exchange.requestHeaders.getFirst("Authorization"),
                    String(exchange.requestBody.readBytes()),
                ),
            )
            val bytes = """{"data":[{"id":"m"}],"choices":[{"message":{"content":"교정"}}]}""".toByteArray()
            exchange.sendResponseHeaders(200, bytes.size.toLong())
            exchange.responseBody.use { it.write(bytes) }
        }
        start()
    }
    private val base get() = "http://127.0.0.1:${server.address.port}"

    private val settings = SettingsRepository(dataStore("settings"))
    private val vault = InMemoryEncryptedSecretVault()
    private val manager = CustomEndpointManager(settings, vault)

    private fun dataStore(name: String): DataStore<Preferences> = PreferenceDataStoreFactory.create(
        scope = storeScope,
        produceFile = { File(dir, "$name.preferences_pb") },
    )

    private fun endpoint(baseUrl: String, id: String = "", name: String = "내 Ollama", model: String = "qwen3:8b") =
        CustomEndpoint(id, name, baseUrl, model)

    private fun assertInvalid(block: suspend () -> Unit) {
        assertThrows(ProviderException.Invalid::class.java) { runBlocking { block() } }
    }

    @After
    fun tearDown() {
        server.stop(0)
        storeScope.coroutineContext[Job]!!.cancel()
        dir.deleteRecursively()
    }

    @Test
    fun endpointsCanBeAddedEditedAndDeletedWithTheirKeys() = runBlocking {
        assertInvalid { manager.save(endpoint(base, name = " "), "") }
        assertInvalid { manager.save(endpoint(base, model = " "), "") }
        assertInvalid { manager.save(endpoint("http://llm.example.com/v1"), "") }
        assertInvalid { manager.save(endpoint(base, id = "missing"), "") }

        val first = manager.save(endpoint(" $base "), "")
        val second = manager.save(endpoint("https://a.example.com/v1", name = "OpenRouter"), "sk-fake-a")
        assertEquals(base, first.baseUrl)
        assertEquals(listOf(first, second), settings.current().customEndpoints)
        assertEquals(first, settings.current().selectedCustomEndpoint)
        assertNull(vault.getCustomEndpointKey(first.id))
        assertEquals("sk-fake-a", vault.getCustomEndpointKey(second.id))

        val renamed = manager.save(second.copy(name = "Groq LLM"), "")
        assertEquals(listOf(first, renamed), settings.current().customEndpoints)
        assertEquals("sk-fake-a", vault.getCustomEndpointKey(second.id))

        manager.delete(second.id)
        assertNull(vault.getCustomEndpointKey(second.id))
        assertEquals(listOf(first), settings.current().customEndpoints)
        manager.delete(first.id)
        assertTrue(settings.current().customEndpoints.isEmpty())
        assertNull(settings.current().selectedCustomEndpointId)
    }

    @Test
    fun storedKeyNeverFollowsAChangedServer() = runBlocking {
        val saved = manager.save(endpoint("https://a.example.com"), "sk-fake-a")
        // A bare host and its /v1 root are the same server.
        manager.save(saved.copy(baseUrl = "https://a.example.com/v1/"), "")

        assertInvalid { manager.loadModels(saved.id, base, "") }
        assertInvalid { manager.save(saved.copy(baseUrl = base), "sk-fake-b") }
        assertTrue(captured.isEmpty())
        assertEquals("sk-fake-a", vault.getCustomEndpointKey(saved.id))

        assertEquals(listOf("m"), manager.loadModels("", base, ""))
        assertNull(captured.last().authorization)

        manager.deleteKey(saved.id)
        manager.save(saved.copy(baseUrl = base), "sk-fake-b")
        manager.loadModels(saved.id, "$base/v1", "")
        assertEquals("Bearer sk-fake-b", captured.last().authorization)
        manager.loadModels(saved.id, base, "sk-typed")
        assertEquals("Bearer sk-typed", captured.last().authorization)
    }

    @Test
    fun polishingUsesTheSelectedEndpointAndItsOwnKey() = runBlocking {
        manager.save(endpoint("https://a.example.com/v1"), "sk-fake-a")
        val second = manager.save(endpoint(base, model = "model-b"), "sk-fake-b")
        settings.updatePolishMode(PolishMode.LIGHT)
        settings.selectCustomEndpoint(second.id)
        val current = settings.current()
        assertEquals(PolisherModel.CUSTOM, current.selectedModel)

        val request = PolishRequest("원문", PolishMode.LIGHT, PolisherModel.CUSTOM)
        assertEquals("교정", ProviderFactory.polisher(current, vault, manager)!!.polish(request).polishedText)
        val sent = captured.single()
        assertEquals("/v1/chat/completions", sent.path)
        assertEquals("Bearer sk-fake-b", sent.authorization)
        assertTrue(sent.body.contains("\"model-b\""))

        // Deleting the selected endpoint must not send text to the remaining one.
        manager.deleteKey(second.id)
        manager.save(second.copy(baseUrl = "https://other.example.com"), "sk-new")
        assertNull(ProviderFactory.polisher(current, vault, manager))
        manager.delete(second.id)
        manager.save(endpoint(base), "")
        manager.save(settings.current().customEndpoints.first(), "")
        assertNull(ProviderFactory.polisher(settings.current(), vault, manager))
    }

    @Test
    fun singleCustomServerMigratesOnceAndKeepsItsKey() = runBlocking {
        val oldUrl = stringPreferencesKey("custom_polisher_base_url")
        val oldModel = stringPreferencesKey("custom_polisher_model")
        val migration = CustomEndpointsMigration()
        assertFalse(migration.shouldMigrate(mutablePreferencesOf()))
        val store = PreferenceDataStoreFactory.create(
            migrations = listOf(migration),
            scope = storeScope,
            produceFile = { File(dir, "old.preferences_pb") },
        )
        val migrated = migration.migrate(mutablePreferencesOf(oldUrl to base, oldModel to "gemma3"))
        assertFalse(migration.shouldMigrate(migrated))
        store.edit { it += migrated }

        val repository = SettingsRepository(store)
        val legacy = CustomEndpoint("legacy-custom", "커스텀", base, "gemma3")
        assertEquals(listOf(legacy), repository.current().customEndpoints)
        assertEquals(legacy, repository.current().selectedCustomEndpoint)

        vault.saveApiKey(ApiKeySlot.CUSTOM_POLISHER, "sk-old")
        assertEquals("sk-old", vault.getCustomEndpointKey(legacy.id))
        CustomEndpointManager(repository, vault).delete(legacy.id)
        assertNull(vault.getApiKey(ApiKeySlot.CUSTOM_POLISHER))
        assertTrue(repository.current().customEndpoints.isEmpty())
        assertFalse(migration.shouldMigrate(store.data.first()))
    }

    @Test
    fun endpointKeysAreEncryptedWithTheirOwnAadAndSafeIds() = runBlocking {
        val crypto = JvmAesGcmCrypto()
        val store = dataStore("vault")
        val dataVault = DataStoreSecretVault(store, crypto)
        dataVault.saveCustomEndpointKey("a", " sk-fake-a ")
        assertEquals("sk-fake-a", dataVault.getCustomEndpointKey("a"))

        val slot = { id: String -> stringPreferencesKey("enc_api_key_custom_endpoint_$id") }
        val encrypted = store.data.first()[slot("a")]!!
        assertEquals("sk-fake-a", crypto.decrypt(encrypted, "api_key_custom_endpoint_a".toByteArray()))
        store.edit { it[slot("b")] = encrypted }
        assertNull(dataVault.getCustomEndpointKey("b"))
        assertTrue(dataVault.hasCustomEndpointKey("b"))
        settings.saveCustomEndpoint(endpoint(base, id = "b"))
        assertInvalid {
            CustomEndpointManager(settings, dataVault).save(endpoint("https://other.example.com", id = "b"), "")
        }

        dataVault.saveCustomEndpointKey("a", "")
        assertFalse(slot("a") in store.data.first())
        listOf("", "../x", "UPPER", "a b", "a".repeat(65)).forEach { id ->
            assertThrows(id, IllegalArgumentException::class.java) {
                runBlocking { dataVault.saveCustomEndpointKey(id, "sk") }
            }
        }
    }
}
