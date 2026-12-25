@file:OptIn(kotlin.time.ExperimentalTime::class, kotlin.uuid.ExperimentalUuidApi::class)

package io.github.stream29.kodex.app.backend.persistence

import io.github.oshai.kotlinlogging.KotlinLogging
import io.github.stream29.kodex.agentstorage.postgres.PostgresDatabase
import io.github.stream29.kodex.agentstorage.postgres.PostgresErrorKind
import io.github.stream29.kodex.agentstorage.postgres.PostgresFailure
import io.github.stream29.kodex.app.settings.contract.ProviderCapability
import io.github.stream29.kodex.app.settings.contract.ProviderCompactionStrategy
import io.github.stream29.kodex.app.settings.contract.ProviderHealth
import io.github.stream29.kodex.app.settings.contract.ProviderImageModelPatch
import io.github.stream29.kodex.app.settings.contract.ProviderProtocol
import io.github.stream29.kodex.app.settings.contract.UpdateProviderRequest
import io.github.stream29.kodex.app.settings.contract.UpsertApiKeyProviderRequest
import io.github.stream29.kodex.app.settings.contract.maxCapabilities
import io.github.stream29.kodex.eventbus.postgres.normalizeToPostgresMicros
import io.github.stream29.kodex.eventbus.postgres.pgClockTimestamp
import io.github.stream29.kodex.eventbus.postgres.pgNotifyChannel
import io.github.stream29.kodex.openai.OpenAiModelId
import io.github.stream29.kodex.openai.OpenAiSubscriptionPlan
import io.github.stream29.kodex.openai.OpenAiSubscriptionTokens
import io.github.stream29.kodex.openai.ProviderModelOverrideRule
import io.github.stream29.kodex.provider.CredentialWritePayload
import io.github.stream29.kodex.provider.OAuthRefreshClaim
import io.github.stream29.kodex.provider.OAuthRefreshClaimResult
import io.github.stream29.kodex.provider.OAuthRefreshCoordinationStatus
import io.github.stream29.kodex.provider.OAuthRefreshFailureRecord
import io.github.stream29.kodex.provider.OAuthRefreshInspection
import io.github.stream29.kodex.provider.OAuthRefreshLeaseExpiredDiagnostic
import io.github.stream29.kodex.provider.OAuthRefreshWriteResult
import io.github.stream29.kodex.provider.ProviderMutationResult
import io.github.stream29.kodex.provider.ProviderStore
import io.github.stream29.kodex.provider.StoredProvider
import io.github.stream29.kodex.provider.oauthCredentialFingerprint
import io.github.stream29.kodex.provider.subscriptionRefreshAt
import io.github.stream29.kodex.provider.validatePatch
import io.github.stream29.kodex.rpc.models.OAuthTarget
import io.github.stream29.kodex.rpc.models.OpenAiOAuthTarget
import io.github.stream29.kodex.utils.redis.SharedRedisClient
import java.security.MessageDigest
import java.sql.Connection
import java.sql.SQLException
import java.sql.Types
import java.time.OffsetDateTime
import java.time.ZoneOffset
import java.util.HexFormat
import kotlin.time.Duration
import kotlin.time.Duration.Companion.days
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant
import kotlin.time.TimeSource
import kotlin.time.toKotlinInstant
import kotlin.uuid.Uuid
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.Serializable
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
import org.jetbrains.exposed.v1.jdbc.insertReturning
import org.jetbrains.exposed.v1.jdbc.selectAll
import org.jetbrains.exposed.v1.jdbc.updateReturning
import org.postgresql.PGConnection

private val ProviderJson = Json {
    encodeDefaults = true
    ignoreUnknownKeys = true
}

private val CapabilitySetSerializer = SetSerializer(ProviderCapability.serializer())
private val ExtraModelIdListSerializer = ListSerializer(OpenAiModelId.serializer())
private val ModelOverrideRuleListSerializer = ListSerializer(ProviderModelOverrideRule.serializer())

internal fun JdbcTransaction.lockChatGptOAuthProvider(id: String): Boolean =
    (connection.connection as Connection).prepareStatement(
        "SELECT protocol FROM cloud_providers WHERE id = ? FOR SHARE",
    ).use { statement ->
        statement.setString(1, id)
        statement.executeQuery().use { rows ->
            rows.next() && rows.getString(1) == ProviderProtocol.ChatGptOAuth.dbValue
        }
    }

private val ProviderPersistenceLogger = KotlinLogging.logger {}
private const val RefreshStatusExchanging: String = "EXCHANGING"
private const val RefreshStatusBackoff: String = "BACKOFF"
private const val RefreshStatusTerminalInvalid: String = "TERMINAL_INVALID"
private const val RefreshStatusOutcomeUnknown: String = "OUTCOME_UNKNOWN"
private val ProviderRefreshLeaseDuration: Duration = 2.minutes
private const val ProviderRefreshRetentionDays: Long = 36_500L
private const val ProviderListenMinPoolSize: Int = 4
private const val ProviderListenSocketWaitMillis: Int = 1_000
private val DefaultProviderListenReconnectDelay: Duration = 1.seconds
private val DefaultProviderPollFallbackInterval: Duration = 1.seconds
private val DefaultProviderFallbackResyncInterval: Duration = 30.seconds
private val PostgresChannelNamePattern: Regex = Regex("[a-z_][a-z0-9_]{0,62}")

/** Schema-scoped PostgreSQL `NOTIFY`/`LISTEN` channel for committed `cloud_providers` mutations. */
public fun cloudProvidersChannel(schema: String): String {
    val hash = HexFormat.of().formatHex(
        MessageDigest.getInstance("SHA-256").digest(schema.encodeToByteArray()),
    ).take(24)
    return "kodex_providers_$hash"
}

@Serializable
private data class ProviderRefreshContext(
    val claimToken: String,
    val credentialFingerprint: String,
    val failureCount: Int = 0,
)

private data class ProviderRefreshRow(
    val status: String,
    val context: ProviderRefreshContext?,
    val nextPollAt: Instant?,
)

public class PostgresProviderStore(
    private val database: PostgresDatabase,
    private val redis: SharedRedisClient? = null,
    private val namespace: String = "",
    private val notifyChannel: String? = cloudProvidersChannel(database.schema),
    private val externalChanges: Flow<Unit>? = null,
    private val reconnectDelay: Duration = DefaultProviderListenReconnectDelay,
    private val pollFallbackInterval: Duration = DefaultProviderPollFallbackInterval,
    private val fallbackResyncInterval: Duration = DefaultProviderFallbackResyncInterval,
) : ProviderStore {
    init {
        if (notifyChannel != null) {
            require(notifyChannel.matches(PostgresChannelNamePattern)) {
                "Invalid PostgreSQL notify channel name: '$notifyChannel'."
            }
        }
        require(reconnectDelay.isFinite() && reconnectDelay.isPositive()) {
            "reconnectDelay must be finite and positive: $reconnectDelay"
        }
        require(pollFallbackInterval.isFinite() && pollFallbackInterval.isPositive()) {
            "pollFallbackInterval must be finite and positive: $pollFallbackInterval"
        }
        require(fallbackResyncInterval.isPositive()) {
            "fallbackResyncInterval must be positive: $fallbackResyncInterval"
        }
    }

    override val changes: Flow<Unit> = flow {
        if (externalChanges != null) {
            emit(Unit)
            coroutineScope {
                val signals = Channel<Unit>(Channel.CONFLATED)
                val forwarder = launch {
                    try {
                        externalChanges.collect { signals.trySend(Unit) }
                    } finally {
                        signals.close()
                    }
                }
                try {
                    while (currentCoroutineContext().isActive) {
                        val received = if (fallbackResyncInterval.isFinite()) {
                            withTimeoutOrNull(fallbackResyncInterval) { signals.receiveCatching() }
                        } else {
                            signals.receiveCatching()
                        }
                        if (received != null && received.isClosed) break
                        emit(Unit)
                    }
                } finally {
                    forwarder.cancel()
                    signals.close()
                }
            }
            return@flow
        }
        val channel = notifyChannel
        if (channel == null) {
            if (!fallbackResyncInterval.isFinite()) return@flow
            while (currentCoroutineContext().isActive) {
                delay(fallbackResyncInterval)
                emit(Unit)
            }
            return@flow
        }
        if (database.poolSize < ProviderListenMinPoolSize) {
            ProviderPersistenceLogger.info {
                "Provider PostgreSQL change listener using periodic polling (pool size ${database.poolSize} < $ProviderListenMinPoolSize)."
            }
            while (currentCoroutineContext().isActive) {
                emit(Unit)
                delay(pollFallbackInterval)
            }
            return@flow
        }
        while (currentCoroutineContext().isActive) {
            try {
                listenForProviderChanges(channel) { emit(Unit) }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                currentCoroutineContext().ensureActive()
                ProviderPersistenceLogger.warn(database.mapJdbcFailure(failure)) {
                    "Provider PostgreSQL LISTEN interrupted; reconnecting with resync pulse."
                }
                emit(Unit)
                delay(reconnectDelay)
            }
        }
    }.flowOn(database.ioDispatcher)

    private suspend fun listenForProviderChanges(
        channel: String,
        onSignal: suspend () -> Unit,
    ) {
        database.jdbcDataSource.connection.use { connection ->
            connection.autoCommit = true
            val pg = connection.unwrap(PGConnection::class.java)
            var subscribed = false
            try {
                connection.createStatement().use { stmt ->
                    stmt.execute("LISTEN $channel")
                    subscribed = true
                }
                // Resync immediately after LISTEN so mutations committed before subscribe are not missed.
                var lastEmit = TimeSource.Monotonic.markNow()
                onSignal()
                while (true) {
                    currentCoroutineContext().ensureActive()
                    val notifications = pg.getNotifications(ProviderListenSocketWaitMillis)
                    val matched = !notifications.isNullOrEmpty() && notifications.any { it.name == channel }
                    val fallbackDue = fallbackResyncInterval.isFinite() && lastEmit.elapsedNow() >= fallbackResyncInterval
                    if (matched || fallbackDue) {
                        lastEmit = TimeSource.Monotonic.markNow()
                        onSignal()
                    }
                }
            } finally {
                if (subscribed) {
                    try {
                        connection.createStatement().use { stmt ->
                            stmt.execute("UNLISTEN $channel")
                        }
                    } catch (_: SQLException) {
                        // Connection may already be broken; closing returns or discards it.
                    }
                }
            }
        }
    }

    private fun JdbcTransaction.notifyProvidersChanged() {
        val channel = notifyChannel ?: return
        pgNotifyChannel(channel)
    }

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
            deleteProviderRefreshState(id)
            oauthCommit?.complete(this)
            notifyProvidersChanged()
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
            val updated = CloudProvidersTable.updateReturning(where = {
                (CloudProvidersTable.id eq id) and
                    (CloudProvidersTable.protocol eq ProviderProtocol.ChatGptOAuth.dbValue)
            }) {
                it.setOAuthCredentials(payload)
                it[generation] = generation + 1L
                it[updatedAt] = now
            }.singleOrNull()?.toStoredProvider()
            if (updated != null) {
                deleteProviderRefreshState(id)
                oauthCommit?.complete(this)
                notifyProvidersChanged()
            }
            updated
        }
    }

    override suspend fun tryClaimOAuthRefresh(
        id: String,
        now: Instant,
    ): OAuthRefreshClaimResult = providerTransaction("Claiming OAuth provider refresh") {
        // Lock order across all dual-table transactions: cloud_providers -> cloud_oauth_attempts.
        val current = CloudProvidersTable.selectAll().where { CloudProvidersTable.id eq id }
            .forUpdate().singleOrNull()?.toStoredProvider()
        val tokens = current?.tokens
        val fingerprint = current?.oauthCredentialFingerprint()
        if (current == null || current.protocol != ProviderProtocol.ChatGptOAuth || tokens == null || fingerprint == null) {
            deleteProviderRefreshState(id)
            return@providerTransaction OAuthRefreshClaimResult.Skip(providerUpdated = false)
        }

        val txNow = pgClockTimestamp()
        var existing = readProviderRefreshState(id, forUpdate = true)
        if (existing != null && existing.context?.credentialFingerprint != fingerprint) {
            deleteProviderRefreshState(id)
            existing = null
        }

        val lastRefresh = current.lastRefreshAt ?: current.createdAt
        val refreshAt = subscriptionRefreshAt(tokens, lastRefresh)
        val isDue = current.health == ProviderHealth.RefreshFailed || refreshAt <= txNow
        if (!isDue) {
            return@providerTransaction OAuthRefreshClaimResult.Skip(providerUpdated = true)
        }

        var previousFailureCount = 0
        if (existing != null) {
            val ctx = checkNotNull(existing.context)
            when (existing.status) {
                RefreshStatusTerminalInvalid, RefreshStatusOutcomeUnknown -> {
                    return@providerTransaction OAuthRefreshClaimResult.Skip(providerUpdated = false)
                }
                RefreshStatusBackoff -> {
                    val nextPollAt = existing.nextPollAt
                    if (nextPollAt != null && nextPollAt > txNow) {
                        return@providerTransaction OAuthRefreshClaimResult.Skip(providerUpdated = false)
                    }
                    previousFailureCount = ctx.failureCount
                }
                RefreshStatusExchanging -> {
                    val leaseUntil = existing.nextPollAt
                    if (leaseUntil != null && leaseUntil > txNow) {
                        return@providerTransaction OAuthRefreshClaimResult.Skip(providerUpdated = false)
                    }
                    // Lease expired with identical credentials: upstream rotation outcome is unknown.
                    upsertProviderRefreshState(
                        providerId = id,
                        status = RefreshStatusOutcomeUnknown,
                        context = ctx,
                        nextPollAt = null,
                        txNow = txNow,
                    )
                    val didUpdateProvider = markProviderRefreshFailedIfChanged(
                        current = current,
                        error = OAuthRefreshLeaseExpiredDiagnostic,
                        failedAt = txNow,
                    ) != null
                    if (didUpdateProvider) notifyProvidersChanged()
                    return@providerTransaction OAuthRefreshClaimResult.Skip(providerUpdated = didUpdateProvider)
                }
                else -> {
                    deleteProviderRefreshState(id)
                }
            }
        }

        val claimToken = Uuid.random().toString()
        val context = ProviderRefreshContext(
            claimToken = claimToken,
            credentialFingerprint = fingerprint,
            failureCount = previousFailureCount,
        )
        upsertProviderRefreshState(
            providerId = id,
            status = RefreshStatusExchanging,
            context = context,
            nextPollAt = txNow + ProviderRefreshLeaseDuration,
            txNow = txNow,
        )
        OAuthRefreshClaimResult.Claimed(
            record = current,
            claim = OAuthRefreshClaim(
                providerId = id,
                expectedGeneration = current.generation,
                claimToken = claimToken,
                credentialFingerprint = fingerprint,
                previousFailureCount = previousFailureCount,
            ),
        )
    }

    override suspend fun commitOAuthRefresh(
        claim: OAuthRefreshClaim,
        payload: CredentialWritePayload,
        now: Instant,
    ): OAuthRefreshWriteResult = providerTransaction("Committing OAuth provider refresh") {
        // Lock order: cloud_providers -> cloud_oauth_attempts.
        val current = CloudProvidersTable.selectAll().where { CloudProvidersTable.id eq claim.providerId }
            .forUpdate().singleOrNull()?.toStoredProvider()
        if (current == null || current.protocol != ProviderProtocol.ChatGptOAuth) {
            deleteProviderRefreshState(claim.providerId)
            return@providerTransaction OAuthRefreshWriteResult.NotFound
        }
        val currentFingerprint = current.oauthCredentialFingerprint()
        val coord = readProviderRefreshState(claim.providerId, forUpdate = true)
        if (currentFingerprint != claim.credentialFingerprint ||
            coord == null ||
            coord.status != RefreshStatusExchanging ||
            coord.context?.claimToken != claim.claimToken ||
            coord.context.credentialFingerprint != claim.credentialFingerprint
        ) {
            return@providerTransaction OAuthRefreshWriteResult.Superseded
        }
        val updated = CloudProvidersTable.updateReturning(where = {
            (CloudProvidersTable.id eq current.id) and
                (CloudProvidersTable.protocol eq ProviderProtocol.ChatGptOAuth.dbValue) and
                (CloudProvidersTable.generation eq current.generation)
        }) {
            it.setOAuthCredentials(payload)
            it[generation] = current.generation + 1L
            it[updatedAt] = now
        }.singleOrNull()?.toStoredProvider()
            ?: return@providerTransaction OAuthRefreshWriteResult.Superseded
        deleteProviderRefreshState(claim.providerId)
        notifyProvidersChanged()
        OAuthRefreshWriteResult.Updated(updated)
    }

    override suspend fun recordOAuthRefreshFailure(
        claim: OAuthRefreshClaim,
        outcome: OAuthRefreshFailureRecord,
        error: String,
        failedAt: Instant,
    ): OAuthRefreshWriteResult = providerTransaction("Recording OAuth provider refresh failure") {
        // Lock order: cloud_providers -> cloud_oauth_attempts.
        val current = CloudProvidersTable.selectAll().where { CloudProvidersTable.id eq claim.providerId }
            .forUpdate().singleOrNull()?.toStoredProvider()
        if (current == null || current.protocol != ProviderProtocol.ChatGptOAuth) {
            deleteProviderRefreshState(claim.providerId)
            return@providerTransaction OAuthRefreshWriteResult.NotFound
        }
        val currentFingerprint = current.oauthCredentialFingerprint()
        val coord = readProviderRefreshState(claim.providerId, forUpdate = true)
        if (currentFingerprint != claim.credentialFingerprint ||
            coord == null ||
            coord.status != RefreshStatusExchanging ||
            coord.context?.claimToken != claim.claimToken ||
            coord.context.credentialFingerprint != claim.credentialFingerprint
        ) {
            return@providerTransaction OAuthRefreshWriteResult.Superseded
        }

        val txNow = pgClockTimestamp()
        val (nextStatus, nextFailureCount, nextPollAt) = when (outcome) {
            is OAuthRefreshFailureRecord.Retryable -> Triple(
                RefreshStatusBackoff,
                claim.previousFailureCount + 1,
                txNow + outcome.backoff,
            )
            OAuthRefreshFailureRecord.TerminalCredentialInvalid -> Triple(
                RefreshStatusTerminalInvalid,
                claim.previousFailureCount + 1,
                null,
            )
            OAuthRefreshFailureRecord.OutcomeUnknown -> Triple(
                RefreshStatusOutcomeUnknown,
                claim.previousFailureCount + 1,
                null,
            )
        }
        upsertProviderRefreshState(
            providerId = claim.providerId,
            status = nextStatus,
            context = ProviderRefreshContext(
                claimToken = claim.claimToken,
                credentialFingerprint = claim.credentialFingerprint,
                failureCount = nextFailureCount,
            ),
            nextPollAt = nextPollAt,
            txNow = txNow,
        )

        val updated = markProviderRefreshFailedIfChanged(
            current = current,
            error = error,
            failedAt = failedAt,
        )
        if (updated != null) {
            notifyProvidersChanged()
            OAuthRefreshWriteResult.Updated(updated)
        } else {
            OAuthRefreshWriteResult.Unchanged(current)
        }
    }

    override suspend fun inspectOAuthRefreshState(
        id: String,
        claimToken: String,
    ): OAuthRefreshInspection = providerTransaction("Inspecting OAuth provider refresh state") {
        val current = CloudProvidersTable.selectAll().where { CloudProvidersTable.id eq id }
            .singleOrNull()?.toStoredProvider()
            ?: return@providerTransaction OAuthRefreshInspection.NotFound
        val coord = readProviderRefreshState(id, forUpdate = false)
        val status = when (coord?.status) {
            RefreshStatusExchanging -> OAuthRefreshCoordinationStatus.Exchanging
            RefreshStatusBackoff -> OAuthRefreshCoordinationStatus.Backoff
            RefreshStatusTerminalInvalid -> OAuthRefreshCoordinationStatus.TerminalInvalid
            RefreshStatusOutcomeUnknown -> OAuthRefreshCoordinationStatus.OutcomeUnknown
            else -> null
        }
        OAuthRefreshInspection.Present(
            record = current,
            currentFingerprint = current.oauthCredentialFingerprint(),
            coordinationStatus = status,
            claimMatches = coord?.context?.claimToken == claimToken,
        )
    }

    override suspend fun upsertApiKey(
        request: UpsertApiKeyProviderRequest,
        now: Instant,
    ): ProviderMutationResult {
        val baseUrl = request.resolvedBaseUrl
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
                    geminiStore = request.geminiStore,
                ),
                now,
                requiredProtocol = request.protocol,
            )
        }
        val key = request.apiKey?.trim()?.takeIf(String::isNotBlank)
            ?: return ProviderMutationResult.Invalid("API key is required on creation.")
        return providerTransaction("Creating API provider") {
            val inserted = CloudProvidersTable.insertReturning(ignoreErrors = true) {
                it[id] = Uuid.random().toString()
                it[protocol] = request.protocol.dbValue
                it.setConfiguration(
                    request.label.trim(), baseUrl, key, request.capabilities, request.compactionStrategy,
                    imageModel, request.extraModelIds, request.modelOverrides,
                )
                if (request.protocol == ProviderProtocol.GeminiInteractions) {
                    it[geminiStore] = request.geminiStore ?: true
                }
                it[createdAt] = now
                it[updatedAt] = now
            }.singleOrNull()?.toStoredProvider() ?: return@providerTransaction ProviderMutationResult.LabelConflict
            notifyProvidersChanged()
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
            existing.validatePatch(request)?.let { return@providerTransaction it }
            val nextCaps = request.capabilities ?: existing.capabilities
            val nextExtraModelIds = request.extraModelIds ?: existing.extraModelIds
            val nextModelOverrides = request.modelOverrides ?: existing.modelOverrides
            if (existing.protocol == ProviderProtocol.ChatGptOAuth) {
                if (request.baseUrl != null) {
                    return@providerTransaction ProviderMutationResult.Invalid("ChatGptOAuth providers do not support custom baseUrl.")
                }
                if (request.apiKey != null) {
                    return@providerTransaction ProviderMutationResult.Invalid("ChatGptOAuth providers do not use an API key.")
                }
            }
            val nextKey = request.apiKey?.trim()?.takeIf(String::isNotBlank) ?: existing.apiKey
            if (existing.protocol.isApiKey && nextKey.isNullOrBlank()) {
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
                it[geminiStore] = request.geminiStore ?: existing.geminiStore
                it[generation] = request.expectedGeneration + 1L
                it[updatedAt] = now
            }.singleOrNull()?.toStoredProvider() ?: return@providerTransaction ProviderMutationResult.GenerationConflict
            notifyProvidersChanged()
            ProviderMutationResult.Success(updated)
        }
    } catch (failure: PostgresFailure) {
        if (failure.kind == PostgresErrorKind.UniqueViolation) ProviderMutationResult.LabelConflict else throw failure
    }

    override suspend fun delete(id: String): Boolean {
        val (deleted, cancelledRefs) = providerTransaction("Deleting stored provider") {
            val jdbc = connection.connection as Connection
            val deletedProtocol = jdbc.prepareStatement(
                "DELETE FROM cloud_providers WHERE id = ? RETURNING protocol",
            ).use { statement ->
                statement.setString(1, id)
                statement.executeQuery().use { rows ->
                    if (rows.next()) rows.getString(1) else null
                }
            }
            deleteProviderRefreshState(id)
            if (deletedProtocol == null) {
                return@providerTransaction false to emptyList()
            }
            val cancelled = if (deletedProtocol == ProviderProtocol.ChatGptOAuth.dbValue) {
                cancelLiveInteractiveAttempts(listOf(OAuthTarget.OpenAi(OpenAiOAuthTarget.Relogin(id))))
            } else {
                emptyList()
            }
            notifyProvidersChanged()
            true to cancelled
        }
        if (cancelledRefs.isNotEmpty()) {
            publishOAuthAttemptChanged(redis, namespace, cancelledRefs)
        }
        return deleted
    }

    private fun markProviderRefreshFailedIfChanged(
        current: StoredProvider,
        error: String,
        failedAt: Instant,
    ): StoredProvider? {
        if (current.health == ProviderHealth.RefreshFailed && current.lastError == error) {
            return null
        }
        return CloudProvidersTable.updateReturning(where = {
            (CloudProvidersTable.id eq current.id) and
                (CloudProvidersTable.protocol eq ProviderProtocol.ChatGptOAuth.dbValue) and
                (CloudProvidersTable.generation eq current.generation)
        }) {
            it[CloudProvidersTable.health] = ProviderHealth.RefreshFailed.dbValue
            it[CloudProvidersTable.lastError] = error
            it[generation] = current.generation + 1L
            it[updatedAt] = failedAt
        }.singleOrNull()?.toStoredProvider()
    }

    private fun JdbcTransaction.readProviderRefreshState(
        providerId: String,
        forUpdate: Boolean,
    ): ProviderRefreshRow? {
        val jdbc = connection.connection as Connection
        val sql = if (forUpdate) {
            "SELECT status, context_json, next_poll_at FROM cloud_oauth_attempts WHERE attempt_id = ? FOR UPDATE"
        } else {
            "SELECT status, context_json, next_poll_at FROM cloud_oauth_attempts WHERE attempt_id = ?"
        }
        return jdbc.prepareStatement(sql).use { stmt ->
            stmt.setString(1, providerRefreshAttemptId(providerId))
            stmt.executeQuery().use { rs ->
                if (!rs.next()) return null
                val status = rs.getString(1)
                val contextJson = rs.getString(2)
                val context = runCatching {
                    ProviderJson.decodeFromString(ProviderRefreshContext.serializer(), contextJson)
                }.getOrNull()
                val nextPollAt = rs.getObject(3, OffsetDateTime::class.java)
                    ?.toInstant()
                    ?.toKotlinInstant()
                    ?.normalizeToPostgresMicros()
                ProviderRefreshRow(status = status, context = context, nextPollAt = nextPollAt)
            }
        }
    }

    private fun JdbcTransaction.upsertProviderRefreshState(
        providerId: String,
        status: String,
        context: ProviderRefreshContext,
        nextPollAt: Instant?,
        txNow: Instant,
    ) {
        val jdbc = connection.connection as Connection
        val retentionUntil = txNow + ProviderRefreshRetentionDays.days
        jdbc.prepareStatement(
            """INSERT INTO cloud_oauth_attempts
               (attempt_id, state, target_json, context_json, status, result_json, next_poll_at, expires_at, updated_at)
               VALUES (?, NULL, '{}', ?, ?, NULL, ?, ?, ?)
               ON CONFLICT (attempt_id) DO UPDATE SET
                   state = NULL,
                   target_json = '{}',
                   context_json = EXCLUDED.context_json,
                   status = EXCLUDED.status,
                   result_json = NULL,
                   next_poll_at = EXCLUDED.next_poll_at,
                   expires_at = EXCLUDED.expires_at,
                   updated_at = EXCLUDED.updated_at""",
        ).use { stmt ->
            stmt.setString(1, providerRefreshAttemptId(providerId))
            stmt.setString(2, ProviderJson.encodeToString(ProviderRefreshContext.serializer(), context))
            stmt.setString(3, status)
            if (nextPollAt != null) {
                stmt.setObject(4, nextPollAt.toUtcOffsetDateTime(), Types.TIMESTAMP_WITH_TIMEZONE)
            } else {
                stmt.setNull(4, Types.TIMESTAMP_WITH_TIMEZONE)
            }
            stmt.setObject(5, retentionUntil.toUtcOffsetDateTime(), Types.TIMESTAMP_WITH_TIMEZONE)
            stmt.setObject(6, txNow.toUtcOffsetDateTime(), Types.TIMESTAMP_WITH_TIMEZONE)
            stmt.executeUpdate()
        }
    }

    private fun JdbcTransaction.deleteProviderRefreshState(providerId: String) {
        val jdbc = connection.connection as Connection
        jdbc.prepareStatement("DELETE FROM cloud_oauth_attempts WHERE attempt_id = ?").use { stmt ->
            stmt.setString(1, providerRefreshAttemptId(providerId))
            stmt.executeUpdate()
        }
    }
}

private fun providerRefreshAttemptId(providerId: String): String = "refresh:provider:$providerId"

private fun Instant.toUtcOffsetDateTime(): OffsetDateTime {
    val normalized = normalizeToPostgresMicros()
    return OffsetDateTime.ofInstant(
        java.time.Instant.ofEpochSecond(normalized.epochSeconds, normalized.nanosecondsOfSecond.toLong()),
        ZoneOffset.UTC,
    )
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
        geminiStore = this[CloudProvidersTable.geminiStore],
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
