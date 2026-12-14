@file:OptIn(kotlin.time.ExperimentalTime::class, kotlin.uuid.ExperimentalUuidApi::class)

package io.github.stream29.kodex.cli.auth

import io.github.stream29.kodex.agentstate.contract.ProviderExecutionTarget
import io.github.stream29.kodex.agentstate.contract.ResponsesCompactionMode
import io.github.stream29.kodex.agentstate.contract.ResponsesProviderProtocol
import io.github.stream29.kodex.app.settings.contract.ProviderCapability
import io.github.stream29.kodex.app.settings.contract.ProviderCompactionStrategy
import io.github.stream29.kodex.app.settings.contract.ProviderHealth
import io.github.stream29.kodex.app.settings.contract.ProviderProtocol
import io.github.stream29.kodex.app.settings.contract.ProviderSummary
import io.github.stream29.kodex.app.settings.contract.UpdateProviderRequest
import io.github.stream29.kodex.app.settings.contract.UpsertCodexApiProviderRequest
import io.github.stream29.kodex.app.settings.contract.maxCapabilities
import io.github.stream29.kodex.openai.OpenAiAuthState
import io.github.stream29.kodex.openai.OpenAiModelId
import io.github.stream29.kodex.openai.OpenAiSubscriptionAuthState
import io.github.stream29.kodex.openai.OpenAiSubscriptionPlan
import io.github.stream29.kodex.openai.OpenAiSubscriptionTokens
import io.github.stream29.kodex.openai.ProviderModelOverrideRule
import io.github.stream29.kodex.openai.ProviderTarget
import io.github.stream29.kodex.openai.validateExtraModelIds
import io.github.stream29.kodex.openai.validateModelOverrideRules
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlin.time.Instant
import kotlin.uuid.Uuid

/** Complete persisted cloud provider record, including backend-private tokens / API keys. */
public data class StoredProvider(
    public val id: String,
    public val label: String,
    public val protocol: ProviderProtocol,
    public val capabilities: Set<ProviderCapability>,
    public val compactionStrategy: ProviderCompactionStrategy,
    public val baseUrl: String?,
    public val apiKey: String?,
    public val imageModel: String?,
    public val extraModelIds: List<OpenAiModelId>,
    public val modelOverrides: List<ProviderModelOverrideRule>,
    public val accountId: String?,
    public val email: String?,
    public val planType: OpenAiSubscriptionPlan?,
    public val tokens: OpenAiSubscriptionTokens?,
    public val expiresAt: Instant?,
    public val lastRefreshAt: Instant?,
    public val health: ProviderHealth,
    public val lastError: String?,
    public val generation: Long,
    public val createdAt: Instant,
    public val updatedAt: Instant,
) {
    /** Forgetting functor projection dropping all raw tokens and plaintext API keys. */
    public fun toSummary(): ProviderSummary = ProviderSummary(
        id = id,
        label = label,
        protocol = protocol,
        capabilities = capabilities,
        compactionStrategy = compactionStrategy,
        baseUrl = baseUrl,
        apiKeyMasked = apiKey?.let(::maskApiKey),
        imageModel = imageModel,
        extraModelIds = extraModelIds,
        modelOverrides = modelOverrides,
        accountId = accountId,
        email = email,
        planType = planType,
        health = health,
        lastError = lastError,
        lastRefreshAt = lastRefreshAt,
        generation = generation,
        updatedAt = updatedAt,
    )

    /** Builds a per-request [ProviderTarget], or `null` if credentials are unavailable/unhealthy. */
    public fun toProviderTarget(
        defaultChatGptBaseUrl: String,
        defaultChatGptAccountBaseUrl: String,
    ): ProviderTarget? = when (protocol) {
        ProviderProtocol.ChatGptOAuth -> {
            if (health != ProviderHealth.Active) null
            else {
                val accessToken = tokens?.accessToken?.takeIf(String::isNotBlank) ?: return null
                val claims = tokens.idToken.subscriptionJwtClaims()
                val resolvedAccountId = accountId?.takeIf(String::isNotBlank)
                    ?: tokens.accountId?.takeIf(String::isNotBlank)
                    ?: claims.accountId
                ProviderTarget(
                    baseUrl = baseUrl?.takeIf(String::isNotBlank) ?: defaultChatGptBaseUrl,
                    bearerToken = accessToken,
                    chatGptAccountId = resolvedAccountId,
                    accountBaseUrl = defaultChatGptAccountBaseUrl,
                )
            }
        }
        ProviderProtocol.CodexApi -> {
            val url = baseUrl?.takeIf(String::isNotBlank) ?: return null
            val key = apiKey?.takeIf(String::isNotBlank) ?: return null
            ProviderTarget(
                baseUrl = url,
                bearerToken = key,
                chatGptAccountId = null,
                accountBaseUrl = null,
            )
        }
    }

    /** Resolves an LLM [ProviderExecutionTarget], or `null` if `Llm` is disabled or target unavailable. */
    public fun toLlmExecutionTarget(
        defaultChatGptBaseUrl: String,
        defaultChatGptAccountBaseUrl: String,
    ): ProviderExecutionTarget? {
        if (ProviderCapability.Llm !in capabilities) return null
        val target = toProviderTarget(defaultChatGptBaseUrl, defaultChatGptAccountBaseUrl) ?: return null
        val mode = when (val strategy = compactionStrategy) {
            ProviderCompactionStrategy.RemoteV2 -> ResponsesCompactionMode.RemoteV2
            is ProviderCompactionStrategy.LocalSummary -> ResponsesCompactionMode.LocalSummary(strategy.summaryModel)
            ProviderCompactionStrategy.Disabled -> ResponsesCompactionMode.Disabled
        }
        val executionProtocol = when (protocol) {
            ProviderProtocol.ChatGptOAuth -> ResponsesProviderProtocol.ChatGptOAuth
            ProviderProtocol.CodexApi -> ResponsesProviderProtocol.CodexApi
        }
        return ProviderExecutionTarget(
            providerId = id,
            target = target,
            compactionMode = mode,
            protocol = executionProtocol,
        )
    }

    internal fun toOpenAiAuthState(): OpenAiAuthState {
        if (protocol != ProviderProtocol.ChatGptOAuth) return OpenAiAuthState.Unavailable.NotSelected
        if (health != ProviderHealth.Active) return OpenAiAuthState.Unavailable.RefreshFailed
        val currentTokens = tokens ?: return OpenAiAuthState.Unavailable.CredentialsNotFound
        val claims = currentTokens.idToken.subscriptionJwtClaims()
        return OpenAiAuthState.Authenticated(
            OpenAiSubscriptionAuthState(
                accessToken = currentTokens.accessToken,
                accountId = accountId ?: currentTokens.accountId ?: claims.accountId,
                planType = planType ?: claims.planType,
                email = email ?: claims.email,
                credentialId = id,
            ),
        )
    }

    internal fun toActiveSubscriptionAuth(): ActiveSubscriptionAuth? {
        val currentTokens = tokens ?: return null
        return ActiveSubscriptionAuth(
            tokens = currentTokens,
            lastRefresh = lastRefreshAt ?: createdAt,
        )
    }
}

internal fun maskApiKey(key: String): String {
    val trimmed = key.trim()
    if (trimmed.length <= 8) return "****"
    val prefix = if (trimmed.startsWith("sk-")) trimmed.take(6) else trimmed.take(3)
    return "$prefix…${trimmed.takeLast(4)}"
}

public sealed interface ProviderMutationResult {
    public data class Success(public val record: StoredProvider) : ProviderMutationResult
    public data object NotFound : ProviderMutationResult
    public data object LabelConflict : ProviderMutationResult
    public data object GenerationConflict : ProviderMutationResult
    public data class Invalid(public val message: String) : ProviderMutationResult
}

/**
 * Persistence contract for `cloud_providers` supporting both `ChatGptOAuth` and `CodexApi`
 * providers with capability upper-bound enforcement, atomic `generation` CAS, and unique labels.
 */
public interface ProviderRepository {
    public suspend fun listAll(): List<StoredProvider>
    public suspend fun findById(id: String): StoredProvider?
    public suspend fun findByLabel(label: String): StoredProvider?

    public suspend fun createOAuth(
        id: String = Uuid.random().toString(),
        label: String,
        payload: CredentialWritePayload,
        now: Instant,
    ): ProviderMutationResult

    public suspend fun commitOAuthRelogin(
        id: String,
        payload: CredentialWritePayload,
        now: Instant,
    ): StoredProvider?

    public suspend fun commitOAuthRefresh(
        id: String,
        expectedGeneration: Long,
        payload: CredentialWritePayload,
        now: Instant,
    ): StoredProvider?

    public suspend fun markOAuthRefreshFailed(
        id: String,
        expectedGeneration: Long,
        error: String,
        failedAt: Instant,
    ): StoredProvider?

    public suspend fun upsertCodexApi(
        request: UpsertCodexApiProviderRequest,
        now: Instant,
    ): ProviderMutationResult

    public suspend fun updateProvider(
        request: UpdateProviderRequest,
        now: Instant,
    ): ProviderMutationResult

    public suspend fun delete(id: String): Boolean
}

public fun validateProviderCapabilities(
    protocol: ProviderProtocol,
    capabilities: Set<ProviderCapability>,
): String? {
    if (capabilities.isEmpty()) return "Provider must enable at least one capability."
    val allowed = protocol.maxCapabilities()
    val disallowed = capabilities - allowed
    if (disallowed.isNotEmpty()) {
        return "Capabilities $disallowed are not supported by protocol $protocol."
    }
    return null
}

/** In-memory [ProviderRepository] enforcing identical capability, CAS, and label invariants. */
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
        if (rows.containsKey(id) || rows.values.any { it.label == trimmed }) {
            return@withLock ProviderMutationResult.LabelConflict
        }
        val created = StoredProvider(
            id = id,
            label = trimmed,
            protocol = ProviderProtocol.ChatGptOAuth,
            capabilities = ProviderProtocol.ChatGptOAuth.maxCapabilities(),
            compactionStrategy = ProviderCompactionStrategy.RemoteV2,
            baseUrl = null,
            apiKey = null,
            imageModel = null,
            extraModelIds = emptyList(),
            modelOverrides = emptyList(),
            accountId = payload.accountId,
            email = payload.email,
            planType = payload.planType,
            tokens = payload.tokens,
            expiresAt = payload.expiresAt,
            lastRefreshAt = payload.lastRefreshAt,
            health = ProviderHealth.Active,
            lastError = null,
            generation = 0L,
            createdAt = now,
            updatedAt = now,
        )
        rows[id] = created
        ProviderMutationResult.Success(created)
    }

    override suspend fun commitOAuthRelogin(
        id: String,
        payload: CredentialWritePayload,
        now: Instant,
    ): StoredProvider? = mutex.withLock {
        val current = rows[id]?.takeIf { it.protocol == ProviderProtocol.ChatGptOAuth } ?: return@withLock null
        val updated = current.copy(
            accountId = payload.accountId,
            email = payload.email,
            planType = payload.planType,
            tokens = payload.tokens,
            expiresAt = payload.expiresAt,
            lastRefreshAt = payload.lastRefreshAt,
            health = ProviderHealth.Active,
            lastError = null,
            generation = current.generation + 1L,
            updatedAt = now,
        )
        rows[id] = updated
        updated
    }

    override suspend fun commitOAuthRefresh(
        id: String,
        expectedGeneration: Long,
        payload: CredentialWritePayload,
        now: Instant,
    ): StoredProvider? = mutex.withLock {
        val current = rows[id]?.takeIf { it.protocol == ProviderProtocol.ChatGptOAuth } ?: return@withLock null
        if (current.generation != expectedGeneration) return@withLock null
        val updated = current.copy(
            accountId = payload.accountId,
            email = payload.email,
            planType = payload.planType,
            tokens = payload.tokens,
            expiresAt = payload.expiresAt,
            lastRefreshAt = payload.lastRefreshAt,
            health = ProviderHealth.Active,
            lastError = null,
            generation = current.generation + 1L,
            updatedAt = now,
        )
        rows[id] = updated
        updated
    }

    override suspend fun markOAuthRefreshFailed(
        id: String,
        expectedGeneration: Long,
        error: String,
        failedAt: Instant,
    ): StoredProvider? = mutex.withLock {
        val current = rows[id]?.takeIf { it.protocol == ProviderProtocol.ChatGptOAuth } ?: return@withLock null
        if (current.generation != expectedGeneration) return@withLock null
        val updated = current.copy(
            health = ProviderHealth.RefreshFailed,
            lastError = error,
            generation = current.generation + 1L,
            updatedAt = failedAt,
        )
        rows[id] = updated
        updated
    }

    override suspend fun upsertCodexApi(
        request: UpsertCodexApiProviderRequest,
        now: Instant,
    ): ProviderMutationResult = mutex.withLock {
        validateProviderCapabilities(ProviderProtocol.CodexApi, request.capabilities)?.let {
            return@withLock ProviderMutationResult.Invalid(it)
        }
        validateProviderModelConfig(request.extraModelIds, request.modelOverrides)?.let {
            return@withLock ProviderMutationResult.Invalid(it)
        }
        val trimmedLabel = request.label.trim()
        val trimmedBaseUrl = request.baseUrl.trim()
        val existingId = request.id?.trim()?.takeIf(String::isNotBlank)
        if (existingId != null) {
            val existing = rows[existingId] ?: return@withLock ProviderMutationResult.NotFound
            if (existing.protocol != ProviderProtocol.CodexApi) {
                return@withLock ProviderMutationResult.Invalid("Provider '$existingId' is not a CodexApi provider.")
            }
            val expectedGeneration = request.expectedGeneration
                ?: return@withLock ProviderMutationResult.Invalid("Updating an existing provider requires expectedGeneration.")
            if (existing.generation != expectedGeneration) {
                return@withLock ProviderMutationResult.GenerationConflict
            }
            if (rows.values.any { it.id != existingId && it.label == trimmedLabel }) {
                return@withLock ProviderMutationResult.LabelConflict
            }
            val resolvedKey = request.apiKey?.trim()?.takeIf(String::isNotBlank) ?: existing.apiKey
            if (resolvedKey.isNullOrBlank()) {
                return@withLock ProviderMutationResult.Invalid("API key must not be blank.")
            }
            val updated = existing.copy(
                label = trimmedLabel,
                capabilities = request.capabilities,
                compactionStrategy = request.compactionStrategy,
                baseUrl = trimmedBaseUrl,
                apiKey = resolvedKey,
                imageModel = request.imageModel?.trim()?.takeIf(String::isNotBlank),
                extraModelIds = request.extraModelIds,
                modelOverrides = request.modelOverrides,
                generation = existing.generation + 1L,
                updatedAt = now,
            )
            rows[existingId] = updated
            ProviderMutationResult.Success(updated)
        } else {
            val apiKey = request.apiKey?.trim()?.takeIf(String::isNotBlank)
                ?: return@withLock ProviderMutationResult.Invalid("API key is required when creating a CodexApi provider.")
            if (rows.values.any { it.label == trimmedLabel }) {
                return@withLock ProviderMutationResult.LabelConflict
            }
            val newId = Uuid.random().toString()
            val created = StoredProvider(
                id = newId,
                label = trimmedLabel,
                protocol = ProviderProtocol.CodexApi,
                capabilities = request.capabilities,
                compactionStrategy = request.compactionStrategy,
                baseUrl = trimmedBaseUrl,
                apiKey = apiKey,
                imageModel = request.imageModel?.trim()?.takeIf(String::isNotBlank),
                extraModelIds = request.extraModelIds,
                modelOverrides = request.modelOverrides,
                accountId = null,
                email = null,
                planType = null,
                tokens = null,
                expiresAt = null,
                lastRefreshAt = null,
                health = ProviderHealth.Active,
                lastError = null,
                generation = 0L,
                createdAt = now,
                updatedAt = now,
            )
            rows[newId] = created
            ProviderMutationResult.Success(created)
        }
    }

    override suspend fun updateProvider(
        request: UpdateProviderRequest,
        now: Instant,
    ): ProviderMutationResult = mutex.withLock {
        val existing = rows[request.id] ?: return@withLock ProviderMutationResult.NotFound
        if (existing.generation != request.expectedGeneration) {
            return@withLock ProviderMutationResult.GenerationConflict
        }
        val nextCaps = request.capabilities ?: existing.capabilities
        validateProviderCapabilities(existing.protocol, nextCaps)?.let {
            return@withLock ProviderMutationResult.Invalid(it)
        }
        val nextExtraModelIds = request.extraModelIds ?: existing.extraModelIds
        val nextModelOverrides = request.modelOverrides ?: existing.modelOverrides
        validateProviderModelConfig(nextExtraModelIds, nextModelOverrides)?.let {
            return@withLock ProviderMutationResult.Invalid(it)
        }
        val nextLabel = request.label?.trim() ?: existing.label
        if (nextLabel.isBlank()) return@withLock ProviderMutationResult.Invalid("Provider label must not be blank.")
        if (rows.values.any { it.id != existing.id && it.label == nextLabel }) {
            return@withLock ProviderMutationResult.LabelConflict
        }
        val requestedBaseUrl = request.baseUrl
        val nextBaseUrl = when {
            existing.protocol == ProviderProtocol.ChatGptOAuth && requestedBaseUrl != null ->
                return@withLock ProviderMutationResult.Invalid("ChatGptOAuth providers do not support custom baseUrl.")
            requestedBaseUrl != null -> requestedBaseUrl.trim()
            else -> existing.baseUrl
        }
        val requestedApiKey = request.apiKey
        val nextApiKey = when {
            existing.protocol == ProviderProtocol.ChatGptOAuth && requestedApiKey != null ->
                return@withLock ProviderMutationResult.Invalid("ChatGptOAuth providers do not use an API key.")
            !requestedApiKey.isNullOrBlank() -> requestedApiKey.trim()
            else -> existing.apiKey
        }
        val nextImageModel = when (val patch = request.imageModel) {
            null -> existing.imageModel
            else -> patch.value?.trim()?.takeIf(String::isNotBlank)
        }
        val updated = existing.copy(
            label = nextLabel,
            capabilities = nextCaps,
            compactionStrategy = request.compactionStrategy ?: existing.compactionStrategy,
            baseUrl = nextBaseUrl,
            apiKey = nextApiKey,
            imageModel = nextImageModel,
            extraModelIds = nextExtraModelIds,
            modelOverrides = nextModelOverrides,
            generation = existing.generation + 1L,
            updatedAt = now,
        )
        rows[existing.id] = updated
        ProviderMutationResult.Success(updated)
    }

    override suspend fun delete(id: String): Boolean = mutex.withLock {
        rows.remove(id) != null
    }
}

public fun validateProviderModelConfig(
    extraModelIds: List<OpenAiModelId>,
    modelOverrides: List<ProviderModelOverrideRule>,
): String? = runCatching {
    validateExtraModelIds(extraModelIds)
    validateModelOverrideRules(modelOverrides)
}.exceptionOrNull()?.message
