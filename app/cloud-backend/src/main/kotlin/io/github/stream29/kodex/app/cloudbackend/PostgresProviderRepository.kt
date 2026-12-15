@file:OptIn(kotlin.time.ExperimentalTime::class, kotlin.uuid.ExperimentalUuidApi::class)

package io.github.stream29.kodex.app.cloudbackend

import io.github.stream29.kodex.agentstorage.postgres.PostgresDatabase
import io.github.stream29.kodex.agentstorage.postgres.PostgresErrorKind
import io.github.stream29.kodex.agentstorage.postgres.PostgresFailure
import io.github.stream29.kodex.app.settings.contract.ProviderCapability
import io.github.stream29.kodex.app.settings.contract.ProviderCompactionStrategy
import io.github.stream29.kodex.app.settings.contract.ProviderHealth
import io.github.stream29.kodex.app.settings.contract.ProviderImageModelPatch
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
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.builtins.SetSerializer
import kotlinx.serialization.json.Json
import org.jetbrains.exposed.v1.core.ResultRow
import org.jetbrains.exposed.v1.core.SortOrder
import org.jetbrains.exposed.v1.core.and
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.core.plus
import org.jetbrains.exposed.v1.core.statements.UpdateBuilder
import org.jetbrains.exposed.v1.jdbc.JdbcTransaction
import org.jetbrains.exposed.v1.jdbc.deleteWhere
import org.jetbrains.exposed.v1.jdbc.insertReturning
import org.jetbrains.exposed.v1.jdbc.selectAll
import org.jetbrains.exposed.v1.jdbc.updateReturning
import kotlin.time.Instant
import kotlin.uuid.Uuid

private val ProviderJson = Json {
    encodeDefaults = true
    ignoreUnknownKeys = true
}

private val CapabilitySetSerializer = SetSerializer(ProviderCapability.serializer())
private val ExtraModelIdListSerializer = ListSerializer(OpenAiModelId.serializer())
private val ModelOverrideRuleListSerializer = ListSerializer(ProviderModelOverrideRule.serializer())

internal class PostgresProviderRepository(
    private val database: PostgresDatabase,
) : ProviderRepository {
    private suspend fun <T> providerTransaction(operation: String, block: JdbcTransaction.() -> T): T =
        credentialOperation(operation) { database.suspendTransaction(block) }

    override suspend fun listAll(): List<StoredProvider> = providerTransaction("Listing stored providers") {
        CloudProvidersTable.selectAll()
            .orderBy(CloudProvidersTable.createdAt to SortOrder.ASC, CloudProvidersTable.id to SortOrder.ASC)
            .map { it.toStoredProvider() }
    }

    override suspend fun findById(id: String): StoredProvider? = providerTransaction("Looking up stored provider ID") {
        CloudProvidersTable.selectAll().where { CloudProvidersTable.id eq id }.singleOrNull()?.toStoredProvider()
    }

    override suspend fun findByLabel(label: String): StoredProvider? = providerTransaction("Looking up stored provider label") {
        CloudProvidersTable.selectAll().where { CloudProvidersTable.label eq label }.singleOrNull()?.toStoredProvider()
    }

    override suspend fun createOAuth(
        id: String,
        label: String,
        payload: CredentialWritePayload,
        now: Instant,
    ): ProviderMutationResult {
        val trimmed = label.trim()
        if (id.isBlank() || trimmed.isBlank()) {
            return ProviderMutationResult.Invalid("id and label must not be blank.")
        }
        val oauthCommit = currentCoroutineContext()[OAuthCommit]?.takeIf { !it.mcp }
        return providerTransaction("Creating OAuth provider") {
            val inserted = CloudProvidersTable.insertReturning(ignoreErrors = true) {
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
                it.setOAuthCredentials(payload)
                it[createdAt] = now
                it[updatedAt] = now
            }.singleOrNull()?.toStoredProvider() ?: return@providerTransaction ProviderMutationResult.LabelConflict
            oauthCommit?.complete(this)
            ProviderMutationResult.Success(inserted)
        }
    }

    override suspend fun commitOAuthRelogin(
        id: String,
        payload: CredentialWritePayload,
        now: Instant,
    ): StoredProvider? {
        val oauthCommit = currentCoroutineContext()[OAuthCommit]?.takeIf { !it.mcp }
        return providerTransaction("Committing OAuth provider relogin") {
            val updated = updateOAuth(id, null, now) { it.setOAuthCredentials(payload) }
            if (updated != null) oauthCommit?.complete(this)
            updated
        }
    }

    override suspend fun commitOAuthRefresh(
        id: String,
        expectedGeneration: Long,
        payload: CredentialWritePayload,
        now: Instant,
    ): StoredProvider? = providerTransaction("Committing OAuth provider refresh") {
        updateOAuth(id, expectedGeneration, now) { it.setOAuthCredentials(payload) }
    }

    override suspend fun markOAuthRefreshFailed(
        id: String,
        expectedGeneration: Long,
        error: String,
        failedAt: Instant,
    ): StoredProvider? = providerTransaction("Recording OAuth provider refresh failure") {
        updateOAuth(id, expectedGeneration, failedAt) {
            it[CloudProvidersTable.health] = ProviderHealth.RefreshFailed.dbValue
            it[CloudProvidersTable.lastError] = error
        }
    }

    private fun updateOAuth(
        id: String,
        expectedGeneration: Long?,
        now: Instant,
        write: (UpdateBuilder<*>) -> Unit,
    ): StoredProvider? = CloudProvidersTable.updateReturning(where = {
        val target = (CloudProvidersTable.id eq id) and
            (CloudProvidersTable.protocol eq ProviderProtocol.ChatGptOAuth.dbValue)
        if (expectedGeneration == null) target else target and (CloudProvidersTable.generation eq expectedGeneration)
    }) {
        write(it)
        it[generation] = generation + 1L
        it[updatedAt] = now
    }.singleOrNull()?.toStoredProvider()

    override suspend fun upsertCodexApi(
        request: UpsertCodexApiProviderRequest,
        now: Instant,
    ): ProviderMutationResult {
        val protocol = ProviderProtocol.CodexApi
        val baseUrl = request.baseUrl.trim()
        val existingId = request.id?.trim()
        val imageModel = request.imageModel?.trim()?.takeIf(String::isNotBlank)
        if (existingId != null) {
            return updateConfiguration(
                UpdateProviderRequest(
                    id = existingId,
                    expectedGeneration = requireNotNull(request.expectedGeneration),
                    label = request.label,
                    baseUrl = baseUrl,
                    apiKey = request.apiKey,
                    capabilities = request.capabilities,
                    compactionStrategy = request.compactionStrategy,
                    imageModel = ProviderImageModelPatch(imageModel),
                    extraModelIds = request.extraModelIds,
                    modelOverrides = request.modelOverrides,
                ),
                now,
                requiredProtocol = protocol,
            )
        }
        val key = request.apiKey?.trim()?.takeIf(String::isNotBlank)
            ?: return ProviderMutationResult.Invalid("API key is required when creating a CodexApi provider.")
        return providerTransaction("Creating API provider") {
            val inserted = CloudProvidersTable.insertReturning(ignoreErrors = true) {
                it[id] = Uuid.random().toString()
                it[CloudProvidersTable.protocol] = protocol.dbValue
                it.setConfiguration(
                    request.label.trim(), baseUrl, key, request.capabilities, request.compactionStrategy,
                    imageModel, request.extraModelIds, request.modelOverrides,
                )
                it[createdAt] = now
                it[updatedAt] = now
            }.singleOrNull()?.toStoredProvider() ?: return@providerTransaction ProviderMutationResult.LabelConflict
            ProviderMutationResult.Success(inserted)
        }
    }

    override suspend fun updateProvider(
        request: UpdateProviderRequest,
        now: Instant,
    ): ProviderMutationResult = updateConfiguration(request, now, requiredProtocol = null)

    private suspend fun updateConfiguration(
        request: UpdateProviderRequest,
        now: Instant,
        requiredProtocol: ProviderProtocol?,
    ): ProviderMutationResult = try {
        providerTransaction("Updating stored provider") {
            val existing = CloudProvidersTable.selectAll().where { CloudProvidersTable.id eq request.id }
                .forUpdate().singleOrNull()?.toStoredProvider() ?: return@providerTransaction ProviderMutationResult.NotFound
            if (requiredProtocol != null && existing.protocol != requiredProtocol) {
                return@providerTransaction ProviderMutationResult.Invalid("Provider protocol cannot be changed.")
            }
            if (existing.generation != request.expectedGeneration) {
                return@providerTransaction ProviderMutationResult.GenerationConflict
            }
            val nextCaps = request.capabilities ?: existing.capabilities
            val nextExtraModelIds = request.extraModelIds ?: existing.extraModelIds
            val nextModelOverrides = request.modelOverrides ?: existing.modelOverrides
            validateProviderCapabilities(existing.protocol, nextCaps)?.let {
                return@providerTransaction ProviderMutationResult.Invalid(it)
            }
            validateProviderModelConfig(nextExtraModelIds, nextModelOverrides)?.let {
                return@providerTransaction ProviderMutationResult.Invalid(it)
            }
            if (existing.protocol == ProviderProtocol.ChatGptOAuth) {
                if (request.baseUrl != null) {
                    return@providerTransaction ProviderMutationResult.Invalid("ChatGptOAuth providers do not support custom baseUrl.")
                }
                if (request.apiKey != null) {
                    return@providerTransaction ProviderMutationResult.Invalid("ChatGptOAuth providers do not use an API key.")
                }
            }
            val nextKey = request.apiKey?.trim()?.takeIf(String::isNotBlank) ?: existing.apiKey
            if (existing.protocol != ProviderProtocol.ChatGptOAuth && nextKey.isNullOrBlank()) {
                return@providerTransaction ProviderMutationResult.Invalid("API key must not be blank.")
            }
            val nextImageModel = when (val patch = request.imageModel) {
                null -> existing.imageModel
                else -> patch.value?.trim()?.takeIf(String::isNotBlank)
            }
            val updated = CloudProvidersTable.updateReturning(where = {
                (CloudProvidersTable.id eq existing.id) and (CloudProvidersTable.generation eq request.expectedGeneration)
            }) {
                it.setConfiguration(
                    request.label?.trim() ?: existing.label, request.baseUrl?.trim() ?: existing.baseUrl,
                    nextKey, nextCaps, request.compactionStrategy ?: existing.compactionStrategy,
                    nextImageModel, nextExtraModelIds, nextModelOverrides,
                )
                it[generation] = request.expectedGeneration + 1L
                it[updatedAt] = now
            }.singleOrNull()?.toStoredProvider() ?: return@providerTransaction ProviderMutationResult.GenerationConflict
            ProviderMutationResult.Success(updated)
        }
    } catch (failure: PostgresFailure) {
        if (failure.kind == PostgresErrorKind.UniqueViolation) ProviderMutationResult.LabelConflict else throw failure
    }

    override suspend fun delete(id: String): Boolean = providerTransaction("Deleting stored provider") {
        CloudProvidersTable.deleteWhere { CloudProvidersTable.id eq id } > 0
    }
}

private fun UpdateBuilder<*>.setOAuthCredentials(payload: CredentialWritePayload) {
    this[CloudProvidersTable.accountId] = payload.accountId
    this[CloudProvidersTable.email] = payload.email
    this[CloudProvidersTable.subscriptionPlan] = payload.planType?.rawValue
    this[CloudProvidersTable.accessToken] = payload.tokens.accessToken
    this[CloudProvidersTable.refreshToken] = payload.tokens.refreshToken
    this[CloudProvidersTable.idToken] = payload.tokens.idToken
    this[CloudProvidersTable.expiresAt] = payload.expiresAt
    this[CloudProvidersTable.lastRefreshAt] = payload.lastRefreshAt
    this[CloudProvidersTable.health] = ProviderHealth.Active.dbValue
    this[CloudProvidersTable.lastError] = null
}

private fun UpdateBuilder<*>.setConfiguration(
    label: String,
    baseUrl: String?,
    apiKey: String?,
    capabilities: Set<ProviderCapability>,
    compactionStrategy: ProviderCompactionStrategy,
    imageModel: String?,
    extraModelIds: List<OpenAiModelId>,
    modelOverrides: List<ProviderModelOverrideRule>,
) {
    this[CloudProvidersTable.label] = label
    this[CloudProvidersTable.baseUrl] = baseUrl
    this[CloudProvidersTable.apiKey] = apiKey
    this[CloudProvidersTable.capabilitiesJson] = ProviderJson.encodeToString(CapabilitySetSerializer, capabilities)
    this[CloudProvidersTable.compactionStrategyJson] =
        ProviderJson.encodeToString(ProviderCompactionStrategy.serializer(), compactionStrategy)
    this[CloudProvidersTable.imageModel] = imageModel
    this[CloudProvidersTable.extraModelsJson] = ProviderJson.encodeToString(ExtraModelIdListSerializer, extraModelIds)
    this[CloudProvidersTable.modelOverridesJson] = ProviderJson.encodeToString(ModelOverrideRuleListSerializer, modelOverrides)
}

private fun ResultRow.toStoredProvider(): StoredProvider {
    val protocol = protocolsByName.getValue(this[CloudProvidersTable.protocol])
    val health = healthByName.getValue(this[CloudProvidersTable.health])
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

private val ProviderProtocol.dbValue: String get() = ProviderProtocol.serializer().descriptor.getElementName(ordinal)
private val ProviderHealth.dbValue: String get() = ProviderHealth.serializer().descriptor.getElementName(ordinal)
private val protocolsByName = ProviderProtocol.entries.associateBy { it.dbValue }
private val healthByName = ProviderHealth.entries.associateBy { it.dbValue }
