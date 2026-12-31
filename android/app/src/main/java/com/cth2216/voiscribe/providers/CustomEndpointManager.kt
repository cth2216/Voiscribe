package com.cth2216.voiscribe.providers

import com.cth2216.voiscribe.security.SecretVault
import com.cth2216.voiscribe.storage.CustomEndpoint
import com.cth2216.voiscribe.storage.SettingsRepository
import java.util.UUID
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/** Keeps each custom endpoint and its API key together, so a stored key only ever reaches the server it was saved for. */
class CustomEndpointManager(
    private val settings: SettingsRepository,
    private val vault: SecretVault,
) {
    // The overlay and settings screen can have different manager instances.
    private companion object {
        val lock = Mutex()
    }

    suspend fun polisherKey(endpoint: CustomEndpoint): String = lock.withLock {
        // Dictation settings may predate a deletion or an address change.
        require(settings.current().selectedCustomEndpoint == endpoint)
        vault.getCustomEndpointKey(endpoint.id).orEmpty()
    }

    /** Adds the endpoint when its ID is empty, otherwise replaces it. A blank [apiKeyInput] leaves the stored key as it is. */
    suspend fun save(endpoint: CustomEndpoint, apiKeyInput: String): CustomEndpoint = lock.withLock {
        val name = endpoint.name.trim()
        val model = endpoint.model.trim()
        if (name.isEmpty()) throw ProviderException.Invalid("커스텀 엔드포인트 이름을 입력해 주세요.")
        CustomServerUrl.parse(endpoint.baseUrl)
        if (model.isEmpty()) throw ProviderException.Invalid("모델을 선택하거나 모델명을 직접 입력해 주세요.")
        val previous = endpoint.id.takeIf { it.isNotEmpty() }?.let { savedFor(it, endpoint.baseUrl) }
        val next = CustomEndpoint(
            id = previous?.id ?: UUID.randomUUID().toString(),
            name = name,
            baseUrl = endpoint.baseUrl.trim(),
            model = model,
        )
        // The address goes first: a failed save must not leave the new key bound to the old server.
        settings.saveCustomEndpoint(next)
        if (apiKeyInput.isNotBlank()) {
            try {
                vault.saveCustomEndpointKey(next.id, apiKeyInput)
            } catch (e: Exception) {
                if (previous != null) settings.saveCustomEndpoint(previous) else settings.deleteCustomEndpoint(next.id)
                throw e
            }
        }
        next
    }

    /** The key goes first, so a failure never leaves a key without an endpoint to delete it from. */
    suspend fun delete(id: String) = lock.withLock {
        vault.saveCustomEndpointKey(id, "")
        settings.deleteCustomEndpoint(id)
    }

    suspend fun deleteKey(id: String) = lock.withLock { vault.saveCustomEndpointKey(id, "") }

    /** Tests the server without saving anything. Uses the typed key, or the one stored for this exact server. */
    suspend fun loadModels(id: String, baseUrl: String, apiKeyInput: String): List<String> {
        val key = lock.withLock {
            if (id.isNotEmpty()) savedFor(id, baseUrl)
            apiKeyInput.ifBlank { if (id.isEmpty()) "" else vault.getCustomEndpointKey(id).orEmpty() }
        }
        return fetchCustomModels(baseUrl, key)
    }

    /** The saved endpoint; throws when [baseUrl] is another server than the one its stored key belongs to. */
    private suspend fun savedFor(id: String, baseUrl: String): CustomEndpoint {
        val saved = settings.current().customEndpoints.firstOrNull { it.id == id }
            ?: throw ProviderException.Invalid("커스텀 엔드포인트를 찾을 수 없습니다. 목록을 다시 확인해 주세요.")
        val sameServer = runCatching { CustomServerUrl.apiRoot(saved.baseUrl) }.getOrNull() == CustomServerUrl.apiRoot(baseUrl)
        if (!sameServer && vault.hasCustomEndpointKey(id)) {
            throw ProviderException.Invalid("서버 주소를 변경하려면 먼저 이 엔드포인트의 API 키를 삭제해 주세요.")
        }
        return saved
    }
}
