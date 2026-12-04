@file:OptIn(kotlin.time.ExperimentalTime::class)

package io.github.stream29.kodex.app.cloudbackend

import io.github.stream29.kodex.agentstorage.postgres.PostgresDatabase
import io.github.stream29.kodex.app.settings.contract.CloudOpenAiCredentialStatus
import io.github.stream29.kodex.cli.auth.CreateCredentialResult
import io.github.stream29.kodex.cli.auth.CredentialWritePayload
import io.github.stream29.kodex.cli.auth.OpenAiCredentialRepository
import io.github.stream29.kodex.cli.auth.RenameCredentialResult
import io.github.stream29.kodex.cli.auth.StoredOpenAiCredential
import io.github.stream29.kodex.openai.OpenAiSubscriptionPlan
import io.github.stream29.kodex.openai.OpenAiSubscriptionTokens
import kotlinx.coroutines.withContext
import org.jetbrains.exposed.v1.core.ResultRow
import org.jetbrains.exposed.v1.core.SortOrder
import org.jetbrains.exposed.v1.core.and
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.jdbc.deleteWhere
import org.jetbrains.exposed.v1.jdbc.insert
import org.jetbrains.exposed.v1.jdbc.selectAll
import org.jetbrains.exposed.v1.jdbc.update
import java.sql.SQLException
import kotlin.time.Instant

/**
 * Postgres-backed [OpenAiCredentialRepository] storing subscription credentials in `cloud_openai_credentials`
 * with row-level `generation` CAS and `UNIQUE` label enforcement.
 */
internal class PostgresOpenAiCredentialRepository(
    private val database: PostgresDatabase,
) : OpenAiCredentialRepository {
    override suspend fun listAll(): List<StoredOpenAiCredential> = withContext(database.ioDispatcher) {
        database.transaction {
            CloudOpenAiCredentialsTable
                .selectAll()
                .orderBy(CloudOpenAiCredentialsTable.createdAt to SortOrder.ASC, CloudOpenAiCredentialsTable.id to SortOrder.ASC)
                .map { it.toStoredCredential() }
        }
    }

    override suspend fun findById(id: String): StoredOpenAiCredential? = withContext(database.ioDispatcher) {
        database.transaction {
            findByIdLocked(id)
        }
    }

    override suspend fun findByLabel(label: String): StoredOpenAiCredential? = withContext(database.ioDispatcher) {
        database.transaction {
            CloudOpenAiCredentialsTable
                .selectAll()
                .where { CloudOpenAiCredentialsTable.label eq label }
                .limit(1)
                .singleOrNull()
                ?.toStoredCredential()
        }
    }

    override suspend fun createNew(
        id: String,
        label: String,
        payload: CredentialWritePayload,
        now: Instant,
    ): CreateCredentialResult = withContext(database.ioDispatcher) {
        require(id.isNotBlank()) { "id must not be blank." }
        require(label.isNotBlank()) { "label must not be blank." }
        try {
            val inserted = database.transaction {
                CloudOpenAiCredentialsTable.insert {
                    it[CloudOpenAiCredentialsTable.id] = id
                    it[CloudOpenAiCredentialsTable.label] = label
                    it[authMode] = payload.authMode
                    it[accountId] = payload.accountId
                    it[email] = payload.email
                    it[subscriptionPlan] = payload.planType?.rawValue
                    it[accessToken] = payload.tokens.accessToken
                    it[refreshToken] = payload.tokens.refreshToken
                    it[idToken] = payload.tokens.idToken
                    it[expiresAt] = payload.expiresAt
                    it[lastRefreshAt] = payload.lastRefreshAt
                    it[status] = CloudOpenAiCredentialStatus.Active.dbValue
                    it[lastError] = null
                    it[generation] = 0L
                    it[createdAt] = now
                    it[updatedAt] = now
                }
                checkNotNull(findByIdLocked(id))
            }
            CreateCredentialResult.Success(inserted)
        } catch (failure: Throwable) {
            if (failure.isUniqueConstraintViolation()) CreateCredentialResult.LabelConflict else throw failure
        }
    }

    override suspend fun commitRelogin(
        id: String,
        payload: CredentialWritePayload,
        now: Instant,
    ): StoredOpenAiCredential? = withContext(database.ioDispatcher) {
        database.transaction {
            val existing = findByIdLocked(id) ?: return@transaction null
            val updated = CloudOpenAiCredentialsTable.update({
                (CloudOpenAiCredentialsTable.id eq id) and
                    (CloudOpenAiCredentialsTable.generation eq existing.generation)
            }) {
                it[authMode] = payload.authMode
                it[accountId] = payload.accountId
                it[email] = payload.email
                it[subscriptionPlan] = payload.planType?.rawValue
                it[accessToken] = payload.tokens.accessToken
                it[refreshToken] = payload.tokens.refreshToken
                it[idToken] = payload.tokens.idToken
                it[expiresAt] = payload.expiresAt
                it[lastRefreshAt] = payload.lastRefreshAt
                it[status] = CloudOpenAiCredentialStatus.Active.dbValue
                it[lastError] = null
                it[generation] = existing.generation + 1L
                it[updatedAt] = now
            }
            if (updated == 0) return@transaction null
            findByIdLocked(id)
        }
    }

    override suspend fun commitRefresh(
        id: String,
        expectedGeneration: Long,
        payload: CredentialWritePayload,
        now: Instant,
    ): StoredOpenAiCredential? = withContext(database.ioDispatcher) {
        database.transaction {
            val updated = CloudOpenAiCredentialsTable.update({
                (CloudOpenAiCredentialsTable.id eq id) and
                    (CloudOpenAiCredentialsTable.generation eq expectedGeneration)
            }) {
                it[authMode] = payload.authMode
                it[accountId] = payload.accountId
                it[email] = payload.email
                it[subscriptionPlan] = payload.planType?.rawValue
                it[accessToken] = payload.tokens.accessToken
                it[refreshToken] = payload.tokens.refreshToken
                it[idToken] = payload.tokens.idToken
                it[expiresAt] = payload.expiresAt
                it[lastRefreshAt] = payload.lastRefreshAt
                it[status] = CloudOpenAiCredentialStatus.Active.dbValue
                it[lastError] = null
                it[generation] = expectedGeneration + 1L
                it[updatedAt] = now
            }
            if (updated == 0) null else findByIdLocked(id)
        }
    }

    override suspend fun markRefreshFailed(
        id: String,
        expectedGeneration: Long,
        error: String,
        failedAt: Instant,
    ): StoredOpenAiCredential? = withContext(database.ioDispatcher) {
        database.transaction {
            val updated = CloudOpenAiCredentialsTable.update({
                (CloudOpenAiCredentialsTable.id eq id) and
                    (CloudOpenAiCredentialsTable.generation eq expectedGeneration)
            }) {
                it[status] = CloudOpenAiCredentialStatus.RefreshFailed.dbValue
                it[lastError] = error
                it[generation] = expectedGeneration + 1L
                it[updatedAt] = failedAt
            }
            if (updated == 0) null else findByIdLocked(id)
        }
    }

    override suspend fun rename(
        id: String,
        newLabel: String,
        now: Instant,
    ): RenameCredentialResult = withContext(database.ioDispatcher) {
        val trimmed = newLabel.trim()
        require(trimmed.isNotBlank()) { "label must not be blank." }
        try {
            database.transaction {
                val updated = CloudOpenAiCredentialsTable.update({
                    CloudOpenAiCredentialsTable.id eq id
                }) {
                    it[label] = trimmed
                    it[updatedAt] = now
                }
                if (updated == 0) {
                    RenameCredentialResult.NotFound
                } else {
                    RenameCredentialResult.Success(checkNotNull(findByIdLocked(id)))
                }
            }
        } catch (failure: Throwable) {
            if (failure.isUniqueConstraintViolation()) RenameCredentialResult.LabelConflict else throw failure
        }
    }

    override suspend fun delete(id: String): Boolean = withContext(database.ioDispatcher) {
        database.transaction {
            CloudOpenAiCredentialsTable.deleteWhere { CloudOpenAiCredentialsTable.id eq id } > 0
        }
    }

    private fun findByIdLocked(id: String): StoredOpenAiCredential? =
        CloudOpenAiCredentialsTable
            .selectAll()
            .where { CloudOpenAiCredentialsTable.id eq id }
            .limit(1)
            .singleOrNull()
            ?.toStoredCredential()
}

private fun ResultRow.toStoredCredential(): StoredOpenAiCredential {
    val rawStatus = this[CloudOpenAiCredentialsTable.status]
    val status = when (rawStatus) {
        "ACTIVE" -> CloudOpenAiCredentialStatus.Active
        "REFRESH_FAILED" -> CloudOpenAiCredentialStatus.RefreshFailed
        else -> error("Unknown OpenAI credential status '$rawStatus'.")
    }
    return StoredOpenAiCredential(
        id = this[CloudOpenAiCredentialsTable.id],
        label = this[CloudOpenAiCredentialsTable.label],
        authMode = this[CloudOpenAiCredentialsTable.authMode],
        accountId = this[CloudOpenAiCredentialsTable.accountId],
        email = this[CloudOpenAiCredentialsTable.email],
        planType = this[CloudOpenAiCredentialsTable.subscriptionPlan]?.let(OpenAiSubscriptionPlan::fromRawValue),
        tokens = OpenAiSubscriptionTokens(
            idToken = this[CloudOpenAiCredentialsTable.idToken].orEmpty(),
            accessToken = this[CloudOpenAiCredentialsTable.accessToken],
            refreshToken = this[CloudOpenAiCredentialsTable.refreshToken],
            accountId = this[CloudOpenAiCredentialsTable.accountId],
        ),
        expiresAt = this[CloudOpenAiCredentialsTable.expiresAt],
        lastRefreshAt = this[CloudOpenAiCredentialsTable.lastRefreshAt],
        status = status,
        lastError = this[CloudOpenAiCredentialsTable.lastError],
        generation = this[CloudOpenAiCredentialsTable.generation],
        createdAt = this[CloudOpenAiCredentialsTable.createdAt],
        updatedAt = this[CloudOpenAiCredentialsTable.updatedAt],
    )
}

private val CloudOpenAiCredentialStatus.dbValue: String
    get() = when (this) {
        CloudOpenAiCredentialStatus.Active -> "ACTIVE"
        CloudOpenAiCredentialStatus.RefreshFailed -> "REFRESH_FAILED"
    }

private fun Throwable.isUniqueConstraintViolation(): Boolean =
    generateSequence<Throwable>(this) { it.cause }
        .filterIsInstance<SQLException>()
        .any { it.sqlState == "23505" }
