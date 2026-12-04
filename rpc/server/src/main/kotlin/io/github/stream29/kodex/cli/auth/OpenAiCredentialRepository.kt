@file:OptIn(kotlin.time.ExperimentalTime::class, kotlin.uuid.ExperimentalUuidApi::class)

package io.github.stream29.kodex.cli.auth

import io.github.stream29.kodex.app.settings.contract.CloudOpenAiCredentialStatus
import io.github.stream29.kodex.app.settings.contract.CloudOpenAiCredentialSummary
import io.github.stream29.kodex.openai.OpenAiSubscriptionAuthState
import io.github.stream29.kodex.openai.OpenAiSubscriptionPlan
import io.github.stream29.kodex.openai.OpenAiSubscriptionTokens
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlin.time.Instant
import kotlin.uuid.Uuid

/** Complete persisted cloud OpenAI credential record, including backend-private tokens [tokens]. */
public data class StoredOpenAiCredential(
    public val id: String,
    public val label: String,
    public val authMode: String,
    public val accountId: String?,
    public val email: String?,
    public val planType: OpenAiSubscriptionPlan?,
    public val tokens: OpenAiSubscriptionTokens,
    public val expiresAt: Instant?,
    public val lastRefreshAt: Instant,
    public val status: CloudOpenAiCredentialStatus,
    public val lastError: String?,
    public val generation: Long,
    public val createdAt: Instant,
    public val updatedAt: Instant,
) {
    /** Forgetting functor projection dropping all secret token material. */
    public fun toSummary(): CloudOpenAiCredentialSummary = CloudOpenAiCredentialSummary(
        id = id,
        label = label,
        authMode = authMode,
        accountId = accountId,
        email = email,
        planType = planType,
        status = status,
        lastError = lastError,
        lastRefreshAt = lastRefreshAt,
        updatedAt = updatedAt,
    )

    internal fun toPublicAuthState(): OpenAiSubscriptionAuthState {
        val claims = tokens.idToken.subscriptionJwtClaims()
        return OpenAiSubscriptionAuthState(
            accessToken = tokens.accessToken,
            accountId = accountId?.takeIf(String::isNotBlank)
                ?: tokens.accountId?.takeIf(String::isNotBlank)
                ?: claims.accountId,
            planType = planType ?: claims.planType,
            email = email?.takeIf(String::isNotBlank) ?: claims.email,
            credentialId = id,
        )
    }

    internal fun toActiveSubscriptionAuth(): ActiveSubscriptionAuth =
        ActiveSubscriptionAuth(tokens = tokens, lastRefresh = lastRefreshAt)
}

/** Derived write payload when inserting, relogging, or refreshing an OpenAI credential. */
public data class CredentialWritePayload(
    public val authMode: String,
    public val accountId: String?,
    public val email: String?,
    public val planType: OpenAiSubscriptionPlan?,
    public val tokens: OpenAiSubscriptionTokens,
    public val expiresAt: Instant?,
    public val lastRefreshAt: Instant,
) {
    public companion object {
        public fun fromTokens(tokens: OpenAiSubscriptionTokens, refreshAt: Instant): CredentialWritePayload {
            val idClaims = tokens.idToken.subscriptionJwtClaims()
            val accessClaims = tokens.accessToken.subscriptionJwtClaims()
            return CredentialWritePayload(
                authMode = "chatgpt",
                accountId = tokens.accountId?.takeIf(String::isNotBlank) ?: idClaims.accountId,
                email = idClaims.email?.takeIf(String::isNotBlank),
                planType = idClaims.planType,
                tokens = tokens,
                expiresAt = accessClaims.expiresAt,
                lastRefreshAt = refreshAt,
            )
        }
    }
}

public sealed interface CreateCredentialResult {
    public data class Success(public val record: StoredOpenAiCredential) : CreateCredentialResult
    public data object LabelConflict : CreateCredentialResult
}

public sealed interface RenameCredentialResult {
    public data class Success(public val record: StoredOpenAiCredential) : RenameCredentialResult
    public data object NotFound : RenameCredentialResult
    public data object LabelConflict : RenameCredentialResult
}

/**
 * Persistence contract for cloud OpenAI credentials with atomic [StoredOpenAiCredential.generation]
 * compare-and-set and unique label enforcement.
 */
public interface OpenAiCredentialRepository {
    public suspend fun listAll(): List<StoredOpenAiCredential>
    public suspend fun findById(id: String): StoredOpenAiCredential?
    public suspend fun findByLabel(label: String): StoredOpenAiCredential?
    public suspend fun createNew(
        id: String = Uuid.random().toString(),
        label: String,
        payload: CredentialWritePayload,
        now: Instant,
    ): CreateCredentialResult

    public suspend fun commitRelogin(
        id: String,
        payload: CredentialWritePayload,
        now: Instant,
    ): StoredOpenAiCredential?

    public suspend fun commitRefresh(
        id: String,
        expectedGeneration: Long,
        payload: CredentialWritePayload,
        now: Instant,
    ): StoredOpenAiCredential?

    public suspend fun markRefreshFailed(
        id: String,
        expectedGeneration: Long,
        error: String,
        failedAt: Instant,
    ): StoredOpenAiCredential?

    public suspend fun rename(
        id: String,
        newLabel: String,
        now: Instant,
    ): RenameCredentialResult

    public suspend fun delete(id: String): Boolean
}

/** In-memory [OpenAiCredentialRepository] enforcing identical CAS, unique label, and delete invariants. */
public class InMemoryOpenAiCredentialRepository : OpenAiCredentialRepository {
    private val mutex = Mutex()
    private val rows = linkedMapOf<String, StoredOpenAiCredential>()

    override suspend fun listAll(): List<StoredOpenAiCredential> = mutex.withLock {
        rows.values.sortedWith(compareBy<StoredOpenAiCredential> { it.createdAt }.thenBy { it.id })
    }

    override suspend fun findById(id: String): StoredOpenAiCredential? = mutex.withLock { rows[id] }

    override suspend fun findByLabel(label: String): StoredOpenAiCredential? = mutex.withLock {
        rows.values.firstOrNull { it.label == label }
    }

    override suspend fun createNew(
        id: String,
        label: String,
        payload: CredentialWritePayload,
        now: Instant,
    ): CreateCredentialResult = mutex.withLock {
        require(id.isNotBlank()) { "id must not be blank." }
        require(label.isNotBlank()) { "label must not be blank." }
        if (rows.containsKey(id) || rows.values.any { it.label == label }) {
            return@withLock CreateCredentialResult.LabelConflict
        }
        val created = StoredOpenAiCredential(
            id = id,
            label = label,
            authMode = payload.authMode,
            accountId = payload.accountId,
            email = payload.email,
            planType = payload.planType,
            tokens = payload.tokens,
            expiresAt = payload.expiresAt,
            lastRefreshAt = payload.lastRefreshAt,
            status = CloudOpenAiCredentialStatus.Active,
            lastError = null,
            generation = 0L,
            createdAt = now,
            updatedAt = now,
        )
        rows[id] = created
        CreateCredentialResult.Success(created)
    }

    override suspend fun commitRelogin(
        id: String,
        payload: CredentialWritePayload,
        now: Instant,
    ): StoredOpenAiCredential? = mutex.withLock {
        val current = rows[id] ?: return@withLock null
        val updated = current.copy(
            authMode = payload.authMode,
            accountId = payload.accountId,
            email = payload.email,
            planType = payload.planType,
            tokens = payload.tokens,
            expiresAt = payload.expiresAt,
            lastRefreshAt = payload.lastRefreshAt,
            status = CloudOpenAiCredentialStatus.Active,
            lastError = null,
            generation = current.generation + 1L,
            updatedAt = now,
        )
        rows[id] = updated
        updated
    }

    override suspend fun commitRefresh(
        id: String,
        expectedGeneration: Long,
        payload: CredentialWritePayload,
        now: Instant,
    ): StoredOpenAiCredential? = mutex.withLock {
        val current = rows[id] ?: return@withLock null
        if (current.generation != expectedGeneration) return@withLock null
        val updated = current.copy(
            authMode = payload.authMode,
            accountId = payload.accountId,
            email = payload.email,
            planType = payload.planType,
            tokens = payload.tokens,
            expiresAt = payload.expiresAt,
            lastRefreshAt = payload.lastRefreshAt,
            status = CloudOpenAiCredentialStatus.Active,
            lastError = null,
            generation = current.generation + 1L,
            updatedAt = now,
        )
        rows[id] = updated
        updated
    }

    override suspend fun markRefreshFailed(
        id: String,
        expectedGeneration: Long,
        error: String,
        failedAt: Instant,
    ): StoredOpenAiCredential? = mutex.withLock {
        val current = rows[id] ?: return@withLock null
        if (current.generation != expectedGeneration) return@withLock null
        val updated = current.copy(
            status = CloudOpenAiCredentialStatus.RefreshFailed,
            lastError = error,
            generation = current.generation + 1L,
            updatedAt = failedAt,
        )
        rows[id] = updated
        updated
    }

    override suspend fun rename(
        id: String,
        newLabel: String,
        now: Instant,
    ): RenameCredentialResult = mutex.withLock {
        val trimmed = newLabel.trim()
        require(trimmed.isNotBlank()) { "label must not be blank." }
        val current = rows[id] ?: return@withLock RenameCredentialResult.NotFound
        if (rows.values.any { it.id != id && it.label == trimmed }) {
            return@withLock RenameCredentialResult.LabelConflict
        }
        val updated = current.copy(label = trimmed, updatedAt = now)
        rows[id] = updated
        RenameCredentialResult.Success(updated)
    }

    override suspend fun delete(id: String): Boolean = mutex.withLock {
        rows.remove(id) != null
    }
}
