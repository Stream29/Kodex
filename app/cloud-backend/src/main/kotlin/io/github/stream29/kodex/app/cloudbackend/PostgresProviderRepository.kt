@file:OptIn(kotlin.time.ExperimentalTime::class, kotlin.uuid.ExperimentalUuidApi::class)

package io.github.stream29.kodex.app.cloudbackend

import io.github.stream29.kodex.agentstorage.postgres.PostgresDatabase
import io.github.stream29.kodex.app.settings.contract.ProviderCapability
import io.github.stream29.kodex.app.settings.contract.ProviderCompactionStrategy
import io.github.stream29.kodex.app.settings.contract.ProviderHealth
import io.github.stream29.kodex.app.settings.contract.ProviderProtocol
import io.github.stream29.kodex.app.settings.contract.UpdateProviderRequest
import io.github.stream29.kodex.app.settings.contract.UpsertCodexApiProviderRequest
import io.github.stream29.kodex.app.settings.contract.maxCapabilities
import io.github.stream29.kodex.cli.auth.CredentialWritePayload
import io.github.stream29.kodex.cli.auth.ProviderMutationResult
import io.github.stream29.kodex.cli.auth.ProviderRepository
import io.github.stream29.kodex.cli.auth.StoredProvider
import io.github.stream29.kodex.cli.auth.validateProviderCapabilities
import io.github.stream29.kodex.cli.auth.validateProviderModelConfig
import io.github.stream29.kodex.openai.OpenAiModelId
import io.github.stream29.kodex.openai.OpenAiSubscriptionPlan
import io.github.stream29.kodex.openai.OpenAiSubscriptionTokens
import io.github.stream29.kodex.openai.ProviderModelOverrideRule
import kotlinx.coroutines.withContext
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.builtins.SetSerializer
import kotlinx.serialization.json.Json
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
import kotlin.uuid.Uuid

private val ProviderJson = Json {
    encodeDefaults = true
    ignoreUnknownKeys = true
}

private val CapabilitySetSerializer = SetSerializer(ProviderCapability.serializer())
private val ExtraModelIdListSerializer = ListSerializer(OpenAiModelId.serializer())
private val ModelOverrideRuleListSerializer = ListSerializer(ProviderModelOverrideRule.serializer())

/**
 * PostgreSQL-backed [ProviderRepository] over `cloud_providers`.
 */
internal class PostgresProviderRepository(
    private val database: PostgresDatabase,
) : ProviderRepository {
    private suspend fun <T> providerIo(operation: String, action: () -> T): T =
        withContext(database.ioDispatcher) { credentialOperation(operation, action) }

    override suspend fun listAll(): List<StoredProvider> = providerIo("Listing stored providers") {
        database.transaction {
            CloudProvidersTable
                .selectAll()
                .orderBy(CloudProvidersTable.createdAt to SortOrder.ASC, CloudProvidersTable.id to SortOrder.ASC)
                .map { it.toStoredProvider() }
        }
    }

    override suspend fun findById(id: String): StoredProvider? = providerIo("Looking up stored provider ID") {
        database.transaction { findByIdLocked(id) }
    }

    override suspend fun findByLabel(label: String): StoredProvider? = providerIo("Looking up stored provider label") {
        database.transaction {
            CloudProvidersTable
                .selectAll()
                .where { CloudProvidersTable.label eq label }
                .limit(1)
                .singleOrNull()
                ?.toStoredProvider()
        }
    }

    override suspend fun createOAuth(
        id: String,
        label: String,
        payload: CredentialWritePayload,
        now: Instant,
    ): ProviderMutationResult = providerIo("Creating OAuth provider") {
        val trimmed = label.trim()
        if (id.isBlank() || trimmed.isBlank()) {
            return@providerIo ProviderMutationResult.Invalid("id and label must not be blank.")
        }
        try {
            val inserted = database.transaction {
                CloudProvidersTable.insert {
                    it[CloudProvidersTable.id] = id
                    it[CloudProvidersTable.label] = trimmed
                    it[protocol] = ProviderProtocol.ChatGptOAuth.dbValue
                    it[capabilitiesJson] = ProviderJson.encodeToString(
                        CapabilitySetSerializer,
                        ProviderProtocol.ChatGptOAuth.maxCapabilities(),
                    )
                    it[compactionStrategyJson] = ProviderJson.encodeToString(
                        ProviderCompactionStrategy.serializer(),
                        ProviderCompactionStrategy.RemoteV2,
                    )
                    it[baseUrl] = null
                    it[apiKey] = null
                    it[imageModel] = null
                    it[extraModelsJson] = "[]"
                    it[modelOverridesJson] = "[]"
                    it[accountId] = payload.accountId
                    it[email] = payload.email
                    it[subscriptionPlan] = payload.planType?.rawValue
                    it[accessToken] = payload.tokens.accessToken
                    it[refreshToken] = payload.tokens.refreshToken
                    it[idToken] = payload.tokens.idToken
                    it[expiresAt] = payload.expiresAt
                    it[lastRefreshAt] = payload.lastRefreshAt
                    it[health] = ProviderHealth.Active.dbValue
                    it[lastError] = null
                    it[generation] = 0L
                    it[createdAt] = now
                    it[updatedAt] = now
                }
                checkNotNull(findByIdLocked(id))
            }
            ProviderMutationResult.Success(inserted)
        } catch (failure: Throwable) {
            if (failure.isPgUniqueViolation()) ProviderMutationResult.LabelConflict else throw failure
        }
    }

    override suspend fun commitOAuthRelogin(
        id: String,
        payload: CredentialWritePayload,
        now: Instant,
    ): StoredProvider? = providerIo("Committing OAuth provider relogin") {
        database.transaction {
            val existing = findByIdLocked(id)?.takeIf { it.protocol == ProviderProtocol.ChatGptOAuth }
                ?: return@transaction null
            val updated = CloudProvidersTable.update({
                (CloudProvidersTable.id eq id) and (CloudProvidersTable.generation eq existing.generation)
            }) {
                it[accountId] = payload.accountId
                it[email] = payload.email
                it[subscriptionPlan] = payload.planType?.rawValue
                it[accessToken] = payload.tokens.accessToken
                it[refreshToken] = payload.tokens.refreshToken
                it[idToken] = payload.tokens.idToken
                it[expiresAt] = payload.expiresAt
                it[lastRefreshAt] = payload.lastRefreshAt
                it[health] = ProviderHealth.Active.dbValue
                it[lastError] = null
                it[generation] = existing.generation + 1L
                it[updatedAt] = now
            }
            if (updated == 0) null else findByIdLocked(id)
        }
    }

    override suspend fun commitOAuthRefresh(
        id: String,
        expectedGeneration: Long,
        payload: CredentialWritePayload,
        now: Instant,
    ): StoredProvider? = providerIo("Committing OAuth provider refresh") {
        database.transaction {
            val updated = CloudProvidersTable.update({
                (CloudProvidersTable.id eq id) and
                    (CloudProvidersTable.protocol eq ProviderProtocol.ChatGptOAuth.dbValue) and
                    (CloudProvidersTable.generation eq expectedGeneration)
            }) {
                it[accountId] = payload.accountId
                it[email] = payload.email
                it[subscriptionPlan] = payload.planType?.rawValue
                it[accessToken] = payload.tokens.accessToken
                it[refreshToken] = payload.tokens.refreshToken
                it[idToken] = payload.tokens.idToken
                it[expiresAt] = payload.expiresAt
                it[lastRefreshAt] = payload.lastRefreshAt
                it[health] = ProviderHealth.Active.dbValue
                it[lastError] = null
                it[generation] = expectedGeneration + 1L
                it[updatedAt] = now
            }
            if (updated == 0) null else findByIdLocked(id)
        }
    }

    override suspend fun markOAuthRefreshFailed(
        id: String,
        expectedGeneration: Long,
        error: String,
        failedAt: Instant,
    ): StoredProvider? = providerIo("Recording OAuth provider refresh failure") {
        database.transaction {
            val updated = CloudProvidersTable.update({
                (CloudProvidersTable.id eq id) and
                    (CloudProvidersTable.protocol eq ProviderProtocol.ChatGptOAuth.dbValue) and
                    (CloudProvidersTable.generation eq expectedGeneration)
            }) {
                it[health] = ProviderHealth.RefreshFailed.dbValue
                it[lastError] = error
                it[generation] = expectedGeneration + 1L
                it[updatedAt] = failedAt
            }
            if (updated == 0) null else findByIdLocked(id)
        }
    }

    override suspend fun upsertCodexApi(
        request: UpsertCodexApiProviderRequest,
        now: Instant,
    ): ProviderMutationResult = providerIo("Saving API provider") {
        validateProviderCapabilities(ProviderProtocol.CodexApi, request.capabilities)?.let {
            return@providerIo ProviderMutationResult.Invalid(it)
        }
        validateProviderModelConfig(request.extraModelIds, request.modelOverrides)?.let {
            return@providerIo ProviderMutationResult.Invalid(it)
        }
        val trimmedLabel = request.label.trim()
        val trimmedBaseUrl = request.baseUrl.trim()
        val existingId = request.id?.trim()?.takeIf(String::isNotBlank)
        try {
            database.transaction {
                if (existingId != null) {
                    val existing = findByIdLocked(existingId) ?: return@transaction ProviderMutationResult.NotFound
                    if (existing.protocol != ProviderProtocol.CodexApi) {
                        return@transaction ProviderMutationResult.Invalid("Provider '$existingId' is not a CodexApi provider.")
                    }
                    val expectedGeneration = request.expectedGeneration
                        ?: return@transaction ProviderMutationResult.Invalid("Updating an existing provider requires expectedGeneration.")
                    if (existing.generation != expectedGeneration) {
                        return@transaction ProviderMutationResult.GenerationConflict
                    }
                    val resolvedKey = request.apiKey?.trim()?.takeIf(String::isNotBlank) ?: existing.apiKey
                    if (resolvedKey.isNullOrBlank()) {
                        return@transaction ProviderMutationResult.Invalid("API key must not be blank.")
                    }
                    val updatedRows = CloudProvidersTable.update({
                        (CloudProvidersTable.id eq existingId) and (CloudProvidersTable.generation eq expectedGeneration)
                    }) {
                        it[label] = trimmedLabel
                        it[capabilitiesJson] = ProviderJson.encodeToString(CapabilitySetSerializer, request.capabilities)
                        it[compactionStrategyJson] = ProviderJson.encodeToString(
                            ProviderCompactionStrategy.serializer(),
                            request.compactionStrategy,
                        )
                        it[baseUrl] = trimmedBaseUrl
                        it[apiKey] = resolvedKey
                        it[imageModel] = request.imageModel?.trim()?.takeIf(String::isNotBlank)
                        it[extraModelsJson] = ProviderJson.encodeToString(ExtraModelIdListSerializer, request.extraModelIds)
                        it[modelOverridesJson] = ProviderJson.encodeToString(ModelOverrideRuleListSerializer, request.modelOverrides)
                        it[generation] = expectedGeneration + 1L
                        it[updatedAt] = now
                    }
                    if (updatedRows == 0) ProviderMutationResult.GenerationConflict
                    else ProviderMutationResult.Success(checkNotNull(findByIdLocked(existingId)))
                } else {
                    val apiKey = request.apiKey?.trim()?.takeIf(String::isNotBlank)
                        ?: return@transaction ProviderMutationResult.Invalid("API key is required when creating a CodexApi provider.")
                    val newId = Uuid.random().toString()
                    CloudProvidersTable.insert {
                        it[id] = newId
                        it[label] = trimmedLabel
                        it[protocol] = ProviderProtocol.CodexApi.dbValue
                        it[capabilitiesJson] = ProviderJson.encodeToString(CapabilitySetSerializer, request.capabilities)
                        it[compactionStrategyJson] = ProviderJson.encodeToString(
                            ProviderCompactionStrategy.serializer(),
                            request.compactionStrategy,
                        )
                        it[baseUrl] = trimmedBaseUrl
                        it[CloudProvidersTable.apiKey] = apiKey
                        it[imageModel] = request.imageModel?.trim()?.takeIf(String::isNotBlank)
                        it[extraModelsJson] = ProviderJson.encodeToString(ExtraModelIdListSerializer, request.extraModelIds)
                        it[modelOverridesJson] = ProviderJson.encodeToString(ModelOverrideRuleListSerializer, request.modelOverrides)
                        it[health] = ProviderHealth.Active.dbValue
                        it[generation] = 0L
                        it[createdAt] = now
                        it[updatedAt] = now
                    }
                    ProviderMutationResult.Success(checkNotNull(findByIdLocked(newId)))
                }
            }
        } catch (failure: Throwable) {
            if (failure.isPgUniqueViolation()) ProviderMutationResult.LabelConflict else throw failure
        }
    }

    override suspend fun updateProvider(
        request: UpdateProviderRequest,
        now: Instant,
    ): ProviderMutationResult = providerIo("Updating stored provider") {
        try {
            database.transaction {
                val existing = findByIdLocked(request.id) ?: return@transaction ProviderMutationResult.NotFound
                if (existing.generation != request.expectedGeneration) {
                    return@transaction ProviderMutationResult.GenerationConflict
                }
                val nextCaps = request.capabilities ?: existing.capabilities
                validateProviderCapabilities(existing.protocol, nextCaps)?.let {
                    return@transaction ProviderMutationResult.Invalid(it)
                }
                val nextExtraModelIds = request.extraModelIds ?: existing.extraModelIds
                val nextModelOverrides = request.modelOverrides ?: existing.modelOverrides
                validateProviderModelConfig(nextExtraModelIds, nextModelOverrides)?.let {
                    return@transaction ProviderMutationResult.Invalid(it)
                }
                val nextLabel = request.label?.trim() ?: existing.label
                if (nextLabel.isBlank()) return@transaction ProviderMutationResult.Invalid("Provider label must not be blank.")
                val reqBaseUrl = request.baseUrl
                val nextBaseUrl = when {
                    existing.protocol == ProviderProtocol.ChatGptOAuth && reqBaseUrl != null ->
                        return@transaction ProviderMutationResult.Invalid("ChatGptOAuth providers do not support custom baseUrl.")
                    reqBaseUrl != null -> reqBaseUrl.trim()
                    else -> existing.baseUrl
                }
                val reqApiKey = request.apiKey
                val nextApiKey = when {
                    existing.protocol == ProviderProtocol.ChatGptOAuth && reqApiKey != null ->
                        return@transaction ProviderMutationResult.Invalid("ChatGptOAuth providers do not use an API key.")
                    !reqApiKey.isNullOrBlank() -> reqApiKey.trim()
                    else -> existing.apiKey
                }
                val nextImageModel = when (val patch = request.imageModel) {
                    null -> existing.imageModel
                    else -> patch.value?.trim()?.takeIf(String::isNotBlank)
                }
                val updatedRows = CloudProvidersTable.update({
                    (CloudProvidersTable.id eq existing.id) and (CloudProvidersTable.generation eq request.expectedGeneration)
                }) {
                    it[label] = nextLabel
                    it[capabilitiesJson] = ProviderJson.encodeToString(CapabilitySetSerializer, nextCaps)
                    it[compactionStrategyJson] = ProviderJson.encodeToString(
                        ProviderCompactionStrategy.serializer(),
                        request.compactionStrategy ?: existing.compactionStrategy,
                    )
                    it[baseUrl] = nextBaseUrl
                    it[apiKey] = nextApiKey
                    it[imageModel] = nextImageModel
                    it[extraModelsJson] = ProviderJson.encodeToString(ExtraModelIdListSerializer, nextExtraModelIds)
                    it[modelOverridesJson] = ProviderJson.encodeToString(ModelOverrideRuleListSerializer, nextModelOverrides)
                    it[generation] = request.expectedGeneration + 1L
                    it[updatedAt] = now
                }
                if (updatedRows == 0) ProviderMutationResult.GenerationConflict
                else ProviderMutationResult.Success(checkNotNull(findByIdLocked(existing.id)))
            }
        } catch (failure: Throwable) {
            if (failure.isPgUniqueViolation()) ProviderMutationResult.LabelConflict else throw failure
        }
    }

    override suspend fun delete(id: String): Boolean = providerIo("Deleting stored provider") {
        database.transaction {
            CloudProvidersTable.deleteWhere { CloudProvidersTable.id eq id } > 0
        }
    }

    private fun findByIdLocked(id: String): StoredProvider? =
        CloudProvidersTable
            .selectAll()
            .where { CloudProvidersTable.id eq id }
            .limit(1)
            .singleOrNull()
            ?.toStoredProvider()
}

private fun ResultRow.toStoredProvider(): StoredProvider {
    val protocol = when (val raw = this[CloudProvidersTable.protocol]) {
        "chatgpt_oauth" -> ProviderProtocol.ChatGptOAuth
        "codex_api" -> ProviderProtocol.CodexApi
        else -> error("Unknown provider protocol '$raw'.")
    }
    val health = when (val raw = this[CloudProvidersTable.health]) {
        "active" -> ProviderHealth.Active
        "refresh_failed" -> ProviderHealth.RefreshFailed
        else -> error("Unknown provider health '$raw'.")
    }
    val access = this[CloudProvidersTable.accessToken]
    val refresh = this[CloudProvidersTable.refreshToken]
    val tokens = if (protocol == ProviderProtocol.ChatGptOAuth && access != null && refresh != null) {
        OpenAiSubscriptionTokens(
            idToken = this[CloudProvidersTable.idToken].orEmpty(),
            accessToken = access,
            refreshToken = refresh,
            accountId = this[CloudProvidersTable.accountId],
        )
    } else null

    return StoredProvider(
        id = this[CloudProvidersTable.id],
        label = this[CloudProvidersTable.label],
        protocol = protocol,
        capabilities = ProviderJson.decodeFromString(CapabilitySetSerializer, this[CloudProvidersTable.capabilitiesJson]),
        compactionStrategy = ProviderJson.decodeFromString(
            ProviderCompactionStrategy.serializer(),
            this[CloudProvidersTable.compactionStrategyJson],
        ),
        baseUrl = this[CloudProvidersTable.baseUrl],
        apiKey = this[CloudProvidersTable.apiKey],
        imageModel = this[CloudProvidersTable.imageModel],
        extraModelIds = ProviderJson.decodeFromString(ExtraModelIdListSerializer, this[CloudProvidersTable.extraModelsJson]),
        modelOverrides = ProviderJson.decodeFromString(ModelOverrideRuleListSerializer, this[CloudProvidersTable.modelOverridesJson]),
        accountId = this[CloudProvidersTable.accountId],
        email = this[CloudProvidersTable.email],
        planType = this[CloudProvidersTable.subscriptionPlan]?.let(OpenAiSubscriptionPlan::fromRawValue),
        tokens = tokens,
        expiresAt = this[CloudProvidersTable.expiresAt],
        lastRefreshAt = this[CloudProvidersTable.lastRefreshAt],
        health = health,
        lastError = this[CloudProvidersTable.lastError],
        generation = this[CloudProvidersTable.generation],
        createdAt = this[CloudProvidersTable.createdAt],
        updatedAt = this[CloudProvidersTable.updatedAt],
    )
}

private val ProviderProtocol.dbValue: String
    get() = when (this) {
        ProviderProtocol.ChatGptOAuth -> "chatgpt_oauth"
        ProviderProtocol.CodexApi -> "codex_api"
    }

private val ProviderHealth.dbValue: String
    get() = when (this) {
        ProviderHealth.Active -> "active"
        ProviderHealth.RefreshFailed -> "refresh_failed"
    }

private fun Throwable.isPgUniqueViolation(): Boolean =
    generateSequence<Throwable>(this) { it.cause }
        .filterIsInstance<SQLException>()
        .any { it.sqlState == "23505" }
