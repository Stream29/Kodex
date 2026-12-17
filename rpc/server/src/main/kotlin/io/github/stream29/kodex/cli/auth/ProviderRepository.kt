@file:OptIn(kotlin.time.ExperimentalTime::class, kotlin.uuid.ExperimentalUuidApi::class)

package io.github.stream29.kodex.cli.auth

import io.github.stream29.kodex.agentstate.contract.ProviderExecutionTarget
import io.github.stream29.kodex.agentstate.contract.ResponsesCompactionMode
import io.github.stream29.kodex.app.settings.contract.ProviderCapability
import io.github.stream29.kodex.app.settings.contract.ProviderCompactionStrategy
import io.github.stream29.kodex.app.settings.contract.ProviderHealth
import io.github.stream29.kodex.app.settings.contract.ProviderProtocol
import io.github.stream29.kodex.app.settings.contract.ProviderSummary
import io.github.stream29.kodex.app.settings.contract.UpdateProviderRequest
import io.github.stream29.kodex.app.settings.contract.UpsertApiKeyProviderRequest
import io.github.stream29.kodex.app.settings.contract.validateConfiguration
import io.github.stream29.kodex.openai.OpenAiAuthState
import io.github.stream29.kodex.openai.OpenAiModelId
import io.github.stream29.kodex.openai.OpenAiSubscriptionAuthState
import io.github.stream29.kodex.openai.OpenAiSubscriptionPlan
import io.github.stream29.kodex.openai.OpenAiSubscriptionTokens
import io.github.stream29.kodex.openai.ProviderModelOverrideRule
import io.github.stream29.kodex.openai.ProviderTarget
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
    public val geminiStore: Boolean? = null,
) {
    override fun toString(): String = "StoredProvider(id=$id, protocol=$protocol, generation=$generation)"

    /** Forgetting functor projection dropping all raw tokens and plaintext API keys. */
    public fun toSummary(): ProviderSummary = ProviderSummary(
        id = id,
        label = label,
        protocol = protocol,
        capabilities = capabilities,
        compactionStrategy = compactionStrategy,
        baseUrl = baseUrl,
        apiKeyMasked = apiKey?.let { if (protocol == ProviderProtocol.GeminiInteractions) "****" else maskApiKey(it) },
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
        geminiStore = geminiStore,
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
                    protocol = checkNotNull(protocol.responsesProtocol),
                )
            }
        }
        ProviderProtocol.CodexApi, ProviderProtocol.DeepSeekResponses -> {
            val url = baseUrl?.takeIf(String::isNotBlank) ?: return null
            val key = apiKey?.takeIf(String::isNotBlank) ?: return null
            ProviderTarget(
                baseUrl = url,
                bearerToken = key,
                chatGptAccountId = null,
                accountBaseUrl = null,
                protocol = checkNotNull(protocol.responsesProtocol),
            )
        }
        ProviderProtocol.GeminiInteractions -> null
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
        return ProviderExecutionTarget(
            providerId = id,
            target = target,
            compactionMode = mode,
            modelOverrides = modelOverrides,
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
    if (trimmed.length <= 10) return "****"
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
 * Persistence contract for `cloud_providers` supporting OAuth and API key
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

    public suspend fun upsertApiKey(
        request: UpsertApiKeyProviderRequest,
        now: Instant,
    ): ProviderMutationResult

    public suspend fun updateProvider(
        request: UpdateProviderRequest,
        now: Instant,
    ): ProviderMutationResult

    public suspend fun delete(id: String): Boolean
}

/** Shared post-merge validation for both persistence engines. */
public fun StoredProvider.validatePatch(request: UpdateProviderRequest): ProviderMutationResult.Invalid? {
    val caps = request.capabilities ?: capabilities
    return try {
        if (protocol == ProviderProtocol.GeminiInteractions) {
            val baseUrl = request.baseUrl
            require(baseUrl == null || baseUrl.trim() == protocol.defaultBaseUrl) {
                "Gemini Interactions only supports the official Google endpoint."
            }
        } else {
            require(request.geminiStore == null) { "Interaction storage is only configurable for Gemini Interactions." }
        }
        protocol.validateConfiguration(
            caps,
            request.compactionStrategy ?: compactionStrategy,
            if (request.imageModel == null) imageModel else request.imageModel?.value,
            request.extraModelIds ?: extraModelIds,
            request.modelOverrides ?: modelOverrides,
        )
        null
    } catch (invalid: IllegalArgumentException) {
        ProviderMutationResult.Invalid(invalid.message ?: "Invalid provider configuration.")
    }
}
