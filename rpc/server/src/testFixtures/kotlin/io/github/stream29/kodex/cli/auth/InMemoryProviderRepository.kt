package io.github.stream29.kodex.cli.auth

import io.github.stream29.kodex.app.settings.contract.ProviderCompactionStrategy
import io.github.stream29.kodex.app.settings.contract.ProviderHealth
import io.github.stream29.kodex.app.settings.contract.ProviderProtocol
import io.github.stream29.kodex.app.settings.contract.UpdateProviderRequest
import io.github.stream29.kodex.app.settings.contract.UpsertApiKeyProviderRequest
import io.github.stream29.kodex.app.settings.contract.maxCapabilities
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlin.time.Instant
import kotlin.uuid.Uuid

@OptIn(kotlin.uuid.ExperimentalUuidApi::class)
public class InMemoryProviderRepository : ProviderRepository {
    private val mutex = Mutex()
    private val rows = linkedMapOf<String, StoredProvider>()

    override suspend fun listAll(): List<StoredProvider> = mutex.withLock {
        rows.values.sortedWith(compareBy<StoredProvider> { it.createdAt }.thenBy { it.id })
    }
    override suspend fun findById(id: String): StoredProvider? = mutex.withLock { rows[id] }
    override suspend fun findByLabel(label: String): StoredProvider? = mutex.withLock {
        rows.values.firstOrNull { it.label == label }
    }

    override suspend fun createOAuth(
        id: String,
        label: String,
        payload: CredentialWritePayload,
        now: Instant,
    ): ProviderMutationResult = mutex.withLock {
        val trimmed = label.trim()
        if (id.isBlank() || trimmed.isBlank()) return@withLock ProviderMutationResult.Invalid("id and label must not be blank.")
        if (id in rows || labelUsed(trimmed)) return@withLock ProviderMutationResult.LabelConflict
        save(StoredProvider(
            id = id, label = trimmed, protocol = ProviderProtocol.ChatGptOAuth,
            capabilities = ProviderProtocol.ChatGptOAuth.maxCapabilities(),
            compactionStrategy = ProviderCompactionStrategy.RemoteV2,
            baseUrl = null, apiKey = null, imageModel = null, extraModelIds = emptyList(), modelOverrides = emptyList(),
            accountId = payload.accountId, email = payload.email, planType = payload.planType, tokens = payload.tokens,
            expiresAt = payload.expiresAt, lastRefreshAt = payload.lastRefreshAt, health = ProviderHealth.Active,
            lastError = null, generation = 0, createdAt = now, updatedAt = now,
        ))
    }

    override suspend fun commitOAuthRelogin(id: String, payload: CredentialWritePayload, now: Instant): StoredProvider? =
        changeOAuth(id, null) { it.withCredentials(payload, now) }

    override suspend fun commitOAuthRefresh(
        id: String, expectedGeneration: Long, payload: CredentialWritePayload, now: Instant,
    ): StoredProvider? = changeOAuth(id, expectedGeneration) { it.withCredentials(payload, now) }

    override suspend fun markOAuthRefreshFailed(
        id: String, expectedGeneration: Long, error: String, failedAt: Instant,
    ): StoredProvider? = changeOAuth(id, expectedGeneration) {
        it.copy(health = ProviderHealth.RefreshFailed, lastError = error, generation = it.generation + 1, updatedAt = failedAt)
    }

    override suspend fun upsertApiKey(request: UpsertApiKeyProviderRequest, now: Instant): ProviderMutationResult = mutex.withLock {
        val label = request.label.trim()
        val base = request.resolvedBaseUrl
        val id = request.id?.trim()?.takeIf(String::isNotBlank)
        val key = request.apiKey?.trim()?.takeIf(String::isNotBlank)
        if (id == null) {
            if (key == null) return@withLock ProviderMutationResult.Invalid("API key is required on creation.")
            if (labelUsed(label)) return@withLock ProviderMutationResult.LabelConflict
            return@withLock save(StoredProvider(
                id = Uuid.random().toString(), label = label, protocol = request.protocol, capabilities = request.capabilities,
                compactionStrategy = request.compactionStrategy, baseUrl = base, apiKey = key,
                imageModel = request.imageModel?.trim()?.takeIf(String::isNotBlank), extraModelIds = request.extraModelIds,
                modelOverrides = request.modelOverrides, accountId = null, email = null, planType = null, tokens = null,
                expiresAt = null, lastRefreshAt = null, health = ProviderHealth.Active, lastError = null, generation = 0,
                createdAt = now, updatedAt = now,
            ))
        }
        val old = rows[id] ?: return@withLock ProviderMutationResult.NotFound
        if (old.protocol != request.protocol) return@withLock ProviderMutationResult.Invalid("Provider protocol cannot be changed.")
        val expected = request.expectedGeneration
            ?: return@withLock ProviderMutationResult.Invalid("Updating an existing provider requires expectedGeneration.")
        if (expected != old.generation) return@withLock ProviderMutationResult.GenerationConflict
        if (labelUsed(label, id)) return@withLock ProviderMutationResult.LabelConflict
        val resolvedKey = key ?: old.apiKey
        if (resolvedKey.isNullOrBlank()) return@withLock ProviderMutationResult.Invalid("API key must not be blank.")
        save(old.copy(
            label = label, capabilities = request.capabilities, compactionStrategy = request.compactionStrategy,
            baseUrl = base, apiKey = resolvedKey, imageModel = request.imageModel?.trim()?.takeIf(String::isNotBlank),
            extraModelIds = request.extraModelIds, modelOverrides = request.modelOverrides, generation = old.generation + 1,
            updatedAt = now,
        ))
    }

    override suspend fun updateProvider(request: UpdateProviderRequest, now: Instant): ProviderMutationResult = mutex.withLock {
        val old = rows[request.id] ?: return@withLock ProviderMutationResult.NotFound
        if (old.generation != request.expectedGeneration) return@withLock ProviderMutationResult.GenerationConflict
        old.validatePatch(request)?.let { return@withLock it }
        val label = request.label?.trim() ?: old.label
        if (label.isBlank()) return@withLock ProviderMutationResult.Invalid("Provider label must not be blank.")
        if (labelUsed(label, old.id)) return@withLock ProviderMutationResult.LabelConflict
        if (old.protocol == ProviderProtocol.ChatGptOAuth) {
            if (request.baseUrl != null) return@withLock ProviderMutationResult.Invalid("ChatGptOAuth providers do not support custom baseUrl.")
            if (request.apiKey != null) return@withLock ProviderMutationResult.Invalid("ChatGptOAuth providers do not use an API key.")
        }
        save(old.copy(
            label = label, capabilities = request.capabilities ?: old.capabilities,
            compactionStrategy = request.compactionStrategy ?: old.compactionStrategy,
            baseUrl = request.baseUrl?.trim() ?: old.baseUrl,
            apiKey = request.apiKey?.trim()?.takeIf(String::isNotBlank) ?: old.apiKey,
            imageModel = if (request.imageModel == null) old.imageModel else request.imageModel?.value?.trim()?.takeIf(String::isNotBlank),
            extraModelIds = request.extraModelIds ?: old.extraModelIds, modelOverrides = request.modelOverrides ?: old.modelOverrides,
            generation = old.generation + 1, updatedAt = now,
        ))
    }

    override suspend fun delete(id: String): Boolean = mutex.withLock { rows.remove(id) != null }

    private suspend fun changeOAuth(
        id: String, expected: Long?, change: (StoredProvider) -> StoredProvider,
    ): StoredProvider? = mutex.withLock {
        val old = rows[id]?.takeIf { it.protocol == ProviderProtocol.ChatGptOAuth } ?: return@withLock null
        if (expected != null && old.generation != expected) return@withLock null
        change(old).also { rows[id] = it }
    }

    private fun StoredProvider.withCredentials(payload: CredentialWritePayload, now: Instant): StoredProvider = copy(
        accountId = payload.accountId, email = payload.email, planType = payload.planType, tokens = payload.tokens,
        expiresAt = payload.expiresAt, lastRefreshAt = payload.lastRefreshAt, health = ProviderHealth.Active,
        lastError = null, generation = generation + 1, updatedAt = now,
    )

    private fun labelUsed(label: String, except: String? = null): Boolean =
        rows.values.any { it.id != except && it.label == label }

    private fun save(provider: StoredProvider): ProviderMutationResult.Success {
        rows[provider.id] = provider
        return ProviderMutationResult.Success(provider)
    }
}
