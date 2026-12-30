@file:OptIn(kotlin.time.ExperimentalTime::class, kotlin.uuid.ExperimentalUuidApi::class)

package io.github.stream29.kodex.provider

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
import io.github.stream29.kodex.identity.ResourceOwner
import io.github.stream29.kodex.identity.ResourceScope
import io.github.stream29.kodex.identity.UserContext
import io.github.stream29.kodex.identity.canWriteBy
import io.github.stream29.kodex.identity.isVisibleTo
import io.github.stream29.kodex.provider.catalog.ProviderRejectionReason
import io.github.stream29.kodex.provider.catalog.providerRejection
import io.github.stream29.kodex.openai.OpenAiModelId
import io.github.stream29.kodex.openai.OpenAiSubscriptionPlan
import io.github.stream29.kodex.openai.OpenAiSubscriptionTokens
import io.github.stream29.kodex.openai.ProviderModelOverrideRule
import io.github.stream29.kodex.openai.ProviderTarget
import java.security.MessageDigest
import java.util.HexFormat
import kotlin.time.Duration
import kotlin.time.Instant
import kotlin.uuid.Uuid
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emptyFlow

/** Complete persisted cloud provider record, including backend-private tokens / API keys. */
public data class StoredProvider(
    public val owner: ResourceOwner,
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
    public val createdAt: Instant,
    public val updatedAt: Instant,
    public val geminiStore: Boolean? = null,
    public val bindingGeneration: String,
) {
    init {
        require(bindingGeneration.isNotEmpty() && '\u0000' !in bindingGeneration && bindingGeneration.none(Char::isWhitespace)) {
            "bindingGeneration must be non-empty without NUL or whitespace."
        }
    }

    override fun toString(): String = "StoredProvider(id=$id, protocol=$protocol)"

    /** Admission compares current values, including credentials, not the history of intervening writes. */
    public fun matchesForAdmission(other: StoredProvider): Boolean = this == other.copy(updatedAt = updatedAt)

    internal fun summary(): ProviderSummary = ProviderSummary(
        owner = owner,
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
        val mode = when (compactionStrategy) {
            ProviderCompactionStrategy.RemoteV2 -> ResponsesCompactionMode.RemoteV2
            is ProviderCompactionStrategy.LocalSummary -> ResponsesCompactionMode.LocalSummary()
            ProviderCompactionStrategy.Disabled -> ResponsesCompactionMode.Disabled
        }
        return ProviderExecutionTarget(
            providerId = id,
            target = target,
            compactionMode = mode,
            modelOverrides = modelOverrides,
            privateBindingGeneration = bindingGeneration,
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

public fun UserContext.providerOwner(scope: ResourceScope?): ResourceOwner = when (scope) {
    ResourceScope.Tenant -> ResourceOwner.Tenant(tenantId)
    ResourceScope.User, null -> ResourceOwner.User(userId, tenantId)
}

internal fun ResourceOwner.requireProviderWriter(caller: UserContext) {
    if (!canWriteBy(caller)) throw providerRejection(ProviderRejectionReason.CREDENTIAL_NOT_FOUND, "Provider unavailable.")
}

internal fun ResourceOwner.canReadUsage(caller: UserContext): Boolean =
    this != ResourceOwner.Platform && isVisibleTo(caller)

/** Both list and catalog projections use this boundary. Never send even key fragments to a reader. */
internal fun ProviderSummary.forCaller(caller: UserContext): ProviderSummary? {
    val owner = owner?.takeIf { it.isVisibleTo(caller) } ?: return null
    if (owner.canWriteBy(caller)) return this
    val platform = owner == ResourceOwner.Platform
    return copy(
        readOnly = true, baseUrl = null, apiKeyMasked = null, accountId = null, email = null, planType = null,
        lastError = null, lastRefreshAt = null,
        health = if (platform) ProviderHealth.Active else health,
        updatedAt = if (platform) Instant.fromEpochSeconds(0) else updatedAt,
    )
}

private fun Instant.normalizeMicrosHalfUp(): Instant {
    val nanos = nanosecondsOfSecond
    val remainder = nanos % 1_000
    if (remainder == 0) return this
    val rounded = nanos - remainder + if (remainder >= 500) 1_000 else 0
    return if (rounded >= 1_000_000_000) {
        Instant.fromEpochSeconds(epochSeconds + 1, 0)
    } else {
        Instant.fromEpochSeconds(epochSeconds, rounded)
    }
}

/** Length-prefixed SHA-256 hex digest identifying one OAuth credential generation without exposing raw tokens. */
public fun oauthCredentialFingerprint(
    providerId: String,
    accessToken: String,
    refreshToken: String,
    lastRefreshAt: Instant,
): String {
    val digest = MessageDigest.getInstance("SHA-256")
    val normalized = lastRefreshAt.normalizeMicrosHalfUp()
    val fields = listOf(
        providerId,
        accessToken,
        refreshToken,
        "${normalized.epochSeconds}.${normalized.nanosecondsOfSecond / 1_000}",
    )
    for (field in fields) {
        val bytes = field.encodeToByteArray()
        digest.update("${bytes.size}:".encodeToByteArray())
        digest.update(bytes)
    }
    return HexFormat.of().formatHex(digest.digest())
}

public fun StoredProvider.oauthCredentialFingerprint(): String? {
    if (protocol != ProviderProtocol.ChatGptOAuth) return null
    val currentTokens = tokens ?: return null
    return oauthCredentialFingerprint(
        providerId = id,
        accessToken = currentTokens.accessToken,
        refreshToken = currentTokens.refreshToken,
        lastRefreshAt = lastRefreshAt ?: createdAt,
    )
}

public fun CredentialWritePayload.oauthCredentialFingerprint(providerId: String): String =
    oauthCredentialFingerprint(
        providerId = providerId,
        accessToken = tokens.accessToken,
        refreshToken = tokens.refreshToken,
        lastRefreshAt = lastRefreshAt,
    )

internal fun maskApiKey(key: String): String {
    val trimmed = key.trim()
    if (trimmed.length <= 10) return "****"
    val prefix = if (trimmed.startsWith("sk-")) trimmed.take(6) else trimmed.take(3)
    return "$prefix…${trimmed.takeLast(4)}"
}

public sealed interface ProviderMutationResult {
    public data class Success(public val record: StoredProvider) : ProviderMutationResult
    public data object NotFound : ProviderMutationResult
    public data object Forbidden : ProviderMutationResult
    public data object LabelConflict : ProviderMutationResult
    public data class Invalid(public val message: String) : ProviderMutationResult
}

/** Short-lived lease claim guarding one single-shot upstream OAuth token refresh. */
public data class OAuthRefreshClaim(
    public val providerId: String,
    public val claimToken: String,
    public val credentialFingerprint: String,
    public val previousFailureCount: Int,
) {
    override fun toString(): String =
        "OAuthRefreshClaim(providerId=$providerId, previousFailureCount=$previousFailureCount)"
}

public sealed interface OAuthRefreshClaimResult {
    public data class Claimed(
        public val record: StoredProvider,
        public val claim: OAuthRefreshClaim,
    ) : OAuthRefreshClaimResult

    public data class Skip(
        public val providerUpdated: Boolean,
    ) : OAuthRefreshClaimResult
}

public sealed interface OAuthRefreshFailureRecord {
    public data class Retryable(
        public val backoff: Duration,
    ) : OAuthRefreshFailureRecord

    public data object TerminalCredentialInvalid : OAuthRefreshFailureRecord

    public data object OutcomeUnknown : OAuthRefreshFailureRecord
}

public sealed interface OAuthRefreshWriteResult {
    public data class Updated(public val record: StoredProvider) : OAuthRefreshWriteResult
    public data class Unchanged(public val record: StoredProvider) : OAuthRefreshWriteResult
    public data object Superseded : OAuthRefreshWriteResult
    public data object NotFound : OAuthRefreshWriteResult
}

public enum class OAuthRefreshCoordinationStatus {
    Exchanging,
    Backoff,
    TerminalInvalid,
    OutcomeUnknown,
}

public sealed interface OAuthRefreshInspection {
    public data object NotFound : OAuthRefreshInspection

    public data class Present(
        public val currentFingerprint: String?,
        public val coordinationStatus: OAuthRefreshCoordinationStatus?,
        public val claimMatches: Boolean,
    ) : OAuthRefreshInspection
}

/**
 * Persistence contract for `cloud_providers` supporting OAuth and API key
 * providers with capability upper-bound enforcement, row-locked updates, and unique labels.
 */
public interface ProviderStore {
    /**
     * Wakeup signals emitted after committed provider mutations across replicas, plus listener
     * subscribe/reconnect and fallback resync pulses.
     */
    public val changes: Flow<Unit>
        get() = emptyFlow()

    /** Backend cache and refresh sweeps only; client reads must go through ProviderManager. */
    public suspend fun listForMaintenance(): List<StoredProvider>
    public suspend fun labelTaken(caller: UserContext, label: String): Boolean
    public suspend fun isCurrent(caller: UserContext, record: StoredProvider): Boolean
    public suspend fun requireWritableProvider(caller: UserContext, record: StoredProvider)
    public suspend fun isWritableChatGptOAuthProvider(caller: UserContext, owner: ResourceOwner, id: String): Boolean

    public suspend fun createOAuth(
        caller: UserContext,
        owner: ResourceOwner,
        id: String = Uuid.random().toString(),
        label: String,
        payload: CredentialWritePayload,
        now: Instant,
    ): ProviderMutationResult

    public suspend fun commitOAuthRelogin(
        caller: UserContext,
        owner: ResourceOwner,
        id: String,
        payload: CredentialWritePayload,
        now: Instant,
    ): StoredProvider?

    public suspend fun tryClaimOAuthRefresh(
        id: String,
        now: Instant,
    ): OAuthRefreshClaimResult

    public suspend fun commitOAuthRefresh(
        claim: OAuthRefreshClaim,
        payload: CredentialWritePayload,
        now: Instant,
    ): OAuthRefreshWriteResult

    public suspend fun recordOAuthRefreshFailure(
        claim: OAuthRefreshClaim,
        outcome: OAuthRefreshFailureRecord,
        error: String,
        failedAt: Instant,
    ): OAuthRefreshWriteResult

    public suspend fun inspectOAuthRefreshState(
        id: String,
        claimToken: String,
    ): OAuthRefreshInspection

    public suspend fun upsertApiKey(
        caller: UserContext,
        request: UpsertApiKeyProviderRequest,
        now: Instant,
    ): ProviderMutationResult

    public suspend fun updateProvider(
        caller: UserContext,
        request: UpdateProviderRequest,
        now: Instant,
    ): ProviderMutationResult

    public suspend fun delete(caller: UserContext, owner: ResourceOwner, id: String): Boolean

    public suspend fun transferScope(
        caller: UserContext,
        id: String,
        targetScope: ResourceScope,
        now: Instant,
    ): ProviderMutationResult
}

/** Shared post-merge validation for both persistence engines. */
public fun StoredProvider.validatePatch(request: UpdateProviderRequest): ProviderMutationResult.Invalid? {
    val caps = request.capabilities ?: capabilities
    return try {
        if (protocol == ProviderProtocol.GeminiInteractions) {
            val baseUrl = request.baseUrl
            require(baseUrl == null || baseUrl.trim() == protocol.defaultBaseUrl) {
                "Gemini Interactions uses a fixed Google endpoint; Vertex AI and proxies are not supported."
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
