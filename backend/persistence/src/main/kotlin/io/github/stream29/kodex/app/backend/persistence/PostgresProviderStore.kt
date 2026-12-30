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
import io.github.stream29.kodex.eventbus.postgres.instantWithTimeZone
import io.github.stream29.kodex.identity.ResourceOwner
import io.github.stream29.kodex.identity.ResourceScope
import io.github.stream29.kodex.identity.UserContext
import io.github.stream29.kodex.identity.isVisibleTo
import io.github.stream29.kodex.identity.resolveResourceScopeTransfer
import io.github.stream29.kodex.eventbus.postgres.pgClockTimestamp
import io.github.stream29.kodex.scheduler.postgres.hintAfterCommit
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
import io.github.stream29.kodex.provider.catalog.ProviderRejectionReason
import io.github.stream29.kodex.provider.catalog.providerRejection
import io.github.stream29.kodex.provider.oauthCredentialFingerprint
import io.github.stream29.kodex.provider.providerOwner
import io.github.stream29.kodex.provider.subscriptionRefreshAt
import io.github.stream29.kodex.provider.validatePatch
import io.github.stream29.kodex.rpc.models.OAuthTarget
import io.github.stream29.kodex.rpc.models.OpenAiOAuthTarget
import io.github.stream29.kodex.utils.redis.SharedRedisClient
import java.sql.Connection
import java.sql.PreparedStatement
import java.sql.Types
import java.time.OffsetDateTime
import java.time.ZoneOffset
import kotlin.time.Duration
import kotlin.time.Duration.Companion.days
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant
import kotlin.time.toKotlinInstant
import kotlin.uuid.Uuid
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.Serializable
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.builtins.SetSerializer
import kotlinx.serialization.json.Json
import org.jetbrains.exposed.v1.core.ResultRow
import org.jetbrains.exposed.v1.core.SortOrder
import org.jetbrains.exposed.v1.core.Table
import org.jetbrains.exposed.v1.core.and
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.core.exists
import org.jetbrains.exposed.v1.core.isNull
import org.jetbrains.exposed.v1.core.or
import org.jetbrains.exposed.v1.core.statements.UpdateBuilder
import org.jetbrains.exposed.v1.jdbc.JdbcTransaction
import org.jetbrains.exposed.v1.jdbc.insertReturning
import org.jetbrains.exposed.v1.jdbc.select
import org.jetbrains.exposed.v1.jdbc.selectAll
import org.jetbrains.exposed.v1.jdbc.updateReturning

private val ProviderJson = Json {
    encodeDefaults = true
    ignoreUnknownKeys = true
}

private val CapabilitySetSerializer = SetSerializer(ProviderCapability.serializer())
private val ExtraModelIdListSerializer = ListSerializer(OpenAiModelId.serializer())
private val ModelOverrideRuleListSerializer = ListSerializer(ProviderModelOverrideRule.serializer())

private object OwnedProvidersTable : Table("cloud_providers") {
    val id = text("id")
    val ownerKind = text("owner_kind")
    val tenantId = text("tenant_id").nullable()
    val userId = text("user_id").nullable()
    val label = text("label")
    val protocol = text("protocol")
    val capabilitiesJson = text("capabilities_json")
    val compactionStrategyJson = text("compaction_strategy_json")
    val baseUrl = text("base_url").nullable()
    val apiKey = text("api_key").nullable()
    val geminiStore = bool("gemini_store").nullable()
    val bindingGeneration = text("binding_generation")
    val imageModel = text("image_model").nullable()
    val extraModelsJson = text("extra_models_json").default("[]")
    val modelOverridesJson = text("model_overrides_json").default("[]")
    val accountId = text("account_id").nullable()
    val email = text("email").nullable()
    val subscriptionPlan = text("subscription_plan").nullable()
    val accessToken = text("access_token").nullable()
    val refreshToken = text("refresh_token").nullable()
    val idToken = text("id_token").nullable()
    val expiresAt = instantWithTimeZone("expires_at").nullable()
    val lastRefreshAt = instantWithTimeZone("last_refresh_at").nullable()
    val health = text("health").default("active")
    val lastError = text("last_error").nullable()
    val createdAt = instantWithTimeZone("created_at")
    val updatedAt = instantWithTimeZone("updated_at")
    override val primaryKey = PrimaryKey(id)

    fun owned(id: String, owner: ResourceOwner) = (this.id eq id) and (ownerKind eq owner.dbKind) and
        (tenantId eq owner.dbTenantId) and (userId eq owner.dbUserId)
}

/** bindResources already holds FOR SHARE on this row. Keep SQL failures visible to the transaction. */
internal fun JdbcTransaction.readLockedProvider(id: String, owner: ResourceOwner): StoredProvider {
    val row = requireNotNull(OwnedProvidersTable.selectAll().where { OwnedProvidersTable.owned(id, owner) }.singleOrNull())
    return credentialOperation("Decoding provider") { row.toStoredProvider() }
}

private fun UpdateBuilder<*>.setOwner(owner: ResourceOwner) {
    this[OwnedProvidersTable.ownerKind] = owner.dbKind
    this[OwnedProvidersTable.tenantId] = owner.dbTenantId
    this[OwnedProvidersTable.userId] = owner.dbUserId
}

private const val ProviderOwnerSql = "owner_kind = ? AND tenant_id = ? AND user_id IS NOT DISTINCT FROM ?"

private fun PreparedStatement.bindOwner(start: Int, owner: ResourceOwner) {
    check(owner != ResourceOwner.Platform)
    setString(start, owner.dbKind)
    setString(start + 1, owner.dbTenantId)
    setString(start + 2, owner.dbUserId)
}

internal fun JdbcTransaction.lockChatGptOAuthProvider(id: String, owner: ResourceOwner): Boolean =
    (connection.connection as Connection).prepareStatement(
        "SELECT protocol FROM cloud_providers WHERE id = ? AND $ProviderOwnerSql FOR SHARE",
    ).use { statement ->
        statement.setString(1, id)
        statement.bindOwner(2, owner)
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
private val DefaultProviderFallbackResyncInterval: Duration = 30.seconds

@Serializable
private data class ProviderRefreshContext(
    val claimToken: String,
    val credentialFingerprint: String,
    val failureCount: Int = 0,
)

@Serializable
private data class ProviderRefreshRow(
    val status: String,
    val context: ProviderRefreshContext,
    val nextPollAt: Instant?,
    val diagnostic: String? = null,
)

// v22 has no platform attempt owner. Keep the durable lease and diagnostic together on the
// locked provider row: an abandoned single-shot exchange must not be replayed after a crash.
private const val PlatformRefreshPrefix = "kodex-refresh-v1:"

private fun String?.platformState(): ProviderRefreshRow? = if (this != null && startsWith(PlatformRefreshPrefix)) {
    ProviderJson.decodeFromString(ProviderRefreshRow.serializer(), removePrefix(PlatformRefreshPrefix))
} else null

/** Only disable periodic recovery when the consuming Manager runs its own resync loop. */
public class PostgresProviderStore(
    private val database: PostgresDatabase,
    private val redis: SharedRedisClient? = null,
    private val namespace: String = "",
    private val externalChanges: Flow<Unit>? = null,
    private val fallbackResyncInterval: Duration = DefaultProviderFallbackResyncInterval,
) : ProviderStore {
    init {
        require(fallbackResyncInterval.isPositive())
    }

    override val changes: Flow<Unit> = flow {
        emit(Unit)
        coroutineScope {
            val signals = Channel<Unit>(Channel.CONFLATED)
            val forwarder = externalChanges?.let { changes ->
                launch {
                    var backoff = 1.seconds
                    while (isActive) {
                        try {
                            changes.collect { signals.trySend(Unit) }
                            break // A finite source must not close the periodic recovery path.
                        } catch (_: Exception) {
                            currentCoroutineContext().ensureActive()
                            ProviderPersistenceLogger.warn { "Provider change stream interrupted; retrying." }
                            signals.trySend(Unit)
                            delay(backoff)
                            backoff = minOf(30.seconds, backoff * 2)
                        }
                    }
                }
            }
            try {
                while (isActive) {
                    withTimeoutOrNull(fallbackResyncInterval) { signals.receive() }
                    emit(Unit)
                }
            } finally {
                forwarder?.cancel()
                signals.close()
            }
        }
    }

    private fun JdbcTransaction.notifyProvidersChanged() {
        hintAfterCommit(ConfigHint.Providers)
    }

    private suspend fun <T> providerTransaction(operation: String, block: JdbcTransaction.() -> T): T =
        credentialOperation(operation) { database.suspendTransaction(block) }

    override suspend fun listForMaintenance(): List<StoredProvider> = providerTransaction("Listing stored providers") {
        OwnedProvidersTable.selectAll()
            .orderBy(OwnedProvidersTable.createdAt to SortOrder.ASC, OwnedProvidersTable.id to SortOrder.ASC)
            .map { it.toStoredProvider() }
    }

    override suspend fun labelTaken(caller: UserContext, label: String): Boolean = providerTransaction("Checking provider label") {
        with(OwnedProvidersTable) {
            select(id).where {
                (this@with.label eq label) and ((tenantId eq caller.tenantId.value) or (ownerKind eq "platform"))
            }.any()
        }
    }

    override suspend fun isCurrent(caller: UserContext, record: StoredProvider): Boolean =
        record.owner.isVisibleTo(caller) && providerTransaction("Checking provider binding") {
            val member = AuthUsers.select(AuthUsers.userId).where {
                (AuthUsers.userId eq caller.userId.value) and (AuthUsers.tenantId eq caller.tenantId.value) and
                    AuthUsers.deletingAt.isNull()
            }
            OwnedProvidersTable.selectAll().where {
                OwnedProvidersTable.owned(record.id, record.owner) and exists(member)
            }.singleOrNull()?.toStoredProvider()?.matchesForAdmission(record) == true
        }

    override suspend fun requireWritableProvider(caller: UserContext, record: StoredProvider) {
        val found = providerTransaction("Authorizing provider operation") {
            requireResourceWrite(caller, record.owner)
            val current = OwnedProvidersTable.selectAll().where {
                OwnedProvidersTable.owned(record.id, record.owner)
            }.forUpdate().singleOrNull()?.toStoredProvider()
                ?: return@providerTransaction false
            require(current.matchesForAdmission(record)) { "Provider changed or unavailable." }
            true
        }
        if (!found) {
            throw providerRejection(ProviderRejectionReason.CREDENTIAL_NOT_FOUND, "Provider '${record.id}' does not exist.")
        }
    }

    override suspend fun isWritableChatGptOAuthProvider(
        caller: UserContext,
        owner: ResourceOwner,
        id: String,
    ): Boolean = providerTransaction("Authorizing provider account usage refresh") {
        requireResourceWrite(caller, owner)
        lockChatGptOAuthProvider(id, owner)
    }

    // A v22 cross-scope label conflict is raised by a BEFORE trigger, not handled by ON CONFLICT.
    private suspend fun mutate(
        operation: String, caller: UserContext, owner: ResourceOwner, block: JdbcTransaction.() -> ProviderMutationResult,
    ): ProviderMutationResult = try {
        providerTransaction(operation) {
            requireResourceWrite(caller, owner)
            block()
        }
    } catch (failure: PostgresFailure) {
        if (failure.kind == PostgresErrorKind.UniqueViolation) ProviderMutationResult.LabelConflict else throw failure
    }

    override suspend fun createOAuth(
        caller: UserContext,
        owner: ResourceOwner,
        id: String,
        label: String,
        payload: CredentialWritePayload,
        now: Instant,
    ): ProviderMutationResult {
        val trimmed = label.trim()
        if (id.isBlank() || trimmed.isBlank()) {
            return ProviderMutationResult.Invalid("id and label must not be blank.")
        }
        val oauthCommit = currentCoroutineContext()[OAuthCommit]
        if (oauthCommit != null) {
            check(oauthCommit.binding.permits(caller, owner, OAuthTarget.OpenAi(OpenAiOAuthTarget.CreateNew(trimmed))))
        }
        return mutate("Creating OAuth provider", caller, owner) {
            val inserted = OwnedProvidersTable.insertReturning(ignoreErrors = true) {
                it.setOwner(owner)
                it[OwnedProvidersTable.id] = id
                it[OwnedProvidersTable.label] = trimmed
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
                it[bindingGeneration] = Uuid.random().toString()
                it[createdAt] = now
                it[updatedAt] = now
            }.singleOrNull()?.toStoredProvider() ?: return@mutate ProviderMutationResult.LabelConflict
            deleteProviderRefreshState(id, owner)
            oauthCommit?.complete(this)
            notifyProvidersChanged()
            ProviderMutationResult.Success(inserted)
        }
    }

    override suspend fun commitOAuthRelogin(
        caller: UserContext,
        owner: ResourceOwner,
        id: String,
        payload: CredentialWritePayload,
        now: Instant,
    ): StoredProvider? {
        val oauthCommit = currentCoroutineContext()[OAuthCommit]
        if (oauthCommit != null) {
            check(oauthCommit.binding.permits(caller, owner, OAuthTarget.OpenAi(OpenAiOAuthTarget.Relogin(id))))
        }
        return providerTransaction("Committing OAuth provider relogin") {
            requireResourceWrite(caller, owner)
            val updated = OwnedProvidersTable.updateReturning(where = {
                OwnedProvidersTable.owned(id, owner) and
                    (OwnedProvidersTable.protocol eq ProviderProtocol.ChatGptOAuth.dbValue)
            }) {
                it.setOAuthCredentials(payload)
                it[bindingGeneration] = Uuid.random().toString()
                it[updatedAt] = now
            }.singleOrNull()?.toStoredProvider()
            if (updated != null) {
                deleteProviderRefreshState(id, owner)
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
        // Check/lock tenant fence before locking cloud_providers to match tenant deletion lock order.
        val peek = OwnedProvidersTable.select(OwnedProvidersTable.ownerKind, OwnedProvidersTable.tenantId)
            .where { OwnedProvidersTable.id eq id }.singleOrNull()
        val peekTenant = peek?.get(OwnedProvidersTable.tenantId)
        if (peek?.get(OwnedProvidersTable.ownerKind) == "tenant" && peekTenant != null && !isTenantActive(peekTenant, lock = true)) {
            return@providerTransaction OAuthRefreshClaimResult.Skip(providerUpdated = false)
        }
        // Lock order across all dual-table transactions: tenants (if tenant-owned) -> cloud_providers -> cloud_oauth_attempts.
        val current = OwnedProvidersTable.selectAll().where { OwnedProvidersTable.id eq id }
            .forUpdate().singleOrNull()?.toStoredProvider()
        if (current?.owner is ResourceOwner.Tenant && (current.owner as ResourceOwner.Tenant).tenantId.value != peekTenant) {
            return@providerTransaction OAuthRefreshClaimResult.Skip(providerUpdated = false)
        }
        val tokens = current?.tokens
        val fingerprint = current?.oauthCredentialFingerprint()
        if (current == null || current.protocol != ProviderProtocol.ChatGptOAuth || tokens == null || fingerprint == null) {
            return@providerTransaction OAuthRefreshClaimResult.Skip(providerUpdated = false)
        }

        val txNow = pgClockTimestamp()
        var existing = readProviderRefreshState(current, forUpdate = true)
        if (existing != null && existing.context.credentialFingerprint != fingerprint) {
            deleteProviderRefreshState(id, current.owner)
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
            val ctx = existing.context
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
                        current = current,
                        status = RefreshStatusOutcomeUnknown,
                        context = ctx,
                        nextPollAt = null,
                        txNow = txNow,
                        diagnostic = OAuthRefreshLeaseExpiredDiagnostic,
                    )
                    val didUpdateProvider = markProviderRefreshFailedIfChanged(
                        current = current,
                        error = OAuthRefreshLeaseExpiredDiagnostic,
                        failedAt = txNow,
                    ) != null
                    if (didUpdateProvider) notifyProvidersChanged()
                    return@providerTransaction OAuthRefreshClaimResult.Skip(providerUpdated = didUpdateProvider)
                }
                else -> error("Unknown provider refresh state.")
            }
        }

        val claimToken = Uuid.random().toString()
        val context = ProviderRefreshContext(
            claimToken = claimToken,
            credentialFingerprint = fingerprint,
            failureCount = previousFailureCount,
        )
        upsertProviderRefreshState(
            current = current,
            status = RefreshStatusExchanging,
            context = context,
            nextPollAt = txNow + ProviderRefreshLeaseDuration,
            txNow = txNow,
        )
        OAuthRefreshClaimResult.Claimed(
            record = current,
            claim = OAuthRefreshClaim(
                providerId = id,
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
        val peek = OwnedProvidersTable.select(OwnedProvidersTable.ownerKind, OwnedProvidersTable.tenantId)
            .where { OwnedProvidersTable.id eq claim.providerId }.singleOrNull()
        val peekTenant = peek?.get(OwnedProvidersTable.tenantId)
        if (peek?.get(OwnedProvidersTable.ownerKind) == "tenant" && peekTenant != null && !isTenantActive(peekTenant, lock = true)) {
            return@providerTransaction OAuthRefreshWriteResult.NotFound
        }
        // Lock order: tenants (if tenant-owned) -> cloud_providers -> cloud_oauth_attempts.
        val current = OwnedProvidersTable.selectAll().where { OwnedProvidersTable.id eq claim.providerId }
            .forUpdate().singleOrNull()?.toStoredProvider()
        if (current == null || current.protocol != ProviderProtocol.ChatGptOAuth) {
            return@providerTransaction OAuthRefreshWriteResult.NotFound
        }
        if (current.owner is ResourceOwner.Tenant && (current.owner as ResourceOwner.Tenant).tenantId.value != peekTenant) {
            return@providerTransaction OAuthRefreshWriteResult.NotFound
        }
        val currentFingerprint = current.oauthCredentialFingerprint()
        val coord = readProviderRefreshState(current, forUpdate = true)
        if (currentFingerprint != claim.credentialFingerprint ||
            coord == null ||
            coord.status != RefreshStatusExchanging ||
            coord.context.claimToken != claim.claimToken ||
            coord.context.credentialFingerprint != claim.credentialFingerprint
        ) {
            return@providerTransaction OAuthRefreshWriteResult.Superseded
        }
        val previousAccountId = current.accountId?.takeIf(String::isNotBlank)
            ?: current.tokens?.accountId?.takeIf(String::isNotBlank)
        val nextAccountId = payload.accountId?.takeIf(String::isNotBlank)
            ?: payload.tokens.accountId?.takeIf(String::isNotBlank)
        val updated = OwnedProvidersTable.updateReturning(where = {
            OwnedProvidersTable.owned(current.id, current.owner) and
                (OwnedProvidersTable.protocol eq ProviderProtocol.ChatGptOAuth.dbValue)
        }) {
            it.setOAuthCredentials(payload)
            if (nextAccountId != previousAccountId) {
                it[OwnedProvidersTable.bindingGeneration] = Uuid.random().toString()
            }
            it[updatedAt] = now
        }.single().toStoredProvider()
        if (current.owner != ResourceOwner.Platform) deleteProviderRefreshState(claim.providerId, current.owner)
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
        val current = OwnedProvidersTable.selectAll().where { OwnedProvidersTable.id eq claim.providerId }
            .forUpdate().singleOrNull()?.toStoredProvider()
        if (current == null || current.protocol != ProviderProtocol.ChatGptOAuth) {
            return@providerTransaction OAuthRefreshWriteResult.NotFound
        }
        val currentFingerprint = current.oauthCredentialFingerprint()
        val coord = readProviderRefreshState(current, forUpdate = true)
        if (currentFingerprint != claim.credentialFingerprint ||
            coord == null ||
            coord.status != RefreshStatusExchanging ||
            coord.context.claimToken != claim.claimToken ||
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
            current = current,
            status = nextStatus,
            diagnostic = error,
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
        val current = OwnedProvidersTable.selectAll().where { OwnedProvidersTable.id eq id }
            .forUpdate().singleOrNull()?.toStoredProvider()
            ?: return@providerTransaction OAuthRefreshInspection.NotFound
        val coord = readProviderRefreshState(current, forUpdate = false)
        val status = when (coord?.status) {
            RefreshStatusExchanging -> OAuthRefreshCoordinationStatus.Exchanging
            RefreshStatusBackoff -> OAuthRefreshCoordinationStatus.Backoff
            RefreshStatusTerminalInvalid -> OAuthRefreshCoordinationStatus.TerminalInvalid
            RefreshStatusOutcomeUnknown -> OAuthRefreshCoordinationStatus.OutcomeUnknown
            else -> null
        }
        val fingerprint = current.oauthCredentialFingerprint()
        OAuthRefreshInspection.Present(
            currentFingerprint = fingerprint,
            coordinationStatus = status,
            claimMatches = coord != null && coord.context.claimToken == claimToken &&
                coord.context.credentialFingerprint == fingerprint,
        )
    }

    override suspend fun upsertApiKey(
        caller: UserContext,
        request: UpsertApiKeyProviderRequest,
        now: Instant,
    ): ProviderMutationResult {
        val baseUrl = request.resolvedBaseUrl
        val existingId = request.id?.trim()
        val imageModel = request.imageModel?.trim()?.takeIf(String::isNotBlank)
        if (existingId != null) {
            return updateConfiguration(
                caller,
                UpdateProviderRequest(
                    scope = request.scope,
                    id = existingId,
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
        val owner = caller.providerOwner(request.scope)
        return mutate("Creating API provider", caller, owner) {
            val inserted = OwnedProvidersTable.insertReturning(ignoreErrors = true) {
                it.setOwner(owner)
                it[id] = Uuid.random().toString()
                it[protocol] = request.protocol.dbValue
                it.setConfiguration(
                    request.label.trim(), baseUrl, key, request.capabilities, request.compactionStrategy,
                    imageModel, request.extraModelIds, request.modelOverrides,
                )
                if (request.protocol == ProviderProtocol.GeminiInteractions) {
                    it[geminiStore] = request.geminiStore ?: true
                }
                it[bindingGeneration] = Uuid.random().toString()
                it[createdAt] = now
                it[updatedAt] = now
            }.singleOrNull()?.toStoredProvider() ?: return@mutate ProviderMutationResult.LabelConflict
            notifyProvidersChanged()
            ProviderMutationResult.Success(inserted)
        }
    }

    override suspend fun updateProvider(
        caller: UserContext,
        request: UpdateProviderRequest,
        now: Instant,
    ): ProviderMutationResult = updateConfiguration(caller, request, now, requiredProtocol = null)

    private suspend fun updateConfiguration(
        caller: UserContext,
        request: UpdateProviderRequest,
        now: Instant,
        requiredProtocol: ProviderProtocol?,
    ): ProviderMutationResult {
        val owner = caller.providerOwner(request.scope)
        return mutate("Updating stored provider", caller, owner) providerTransaction@{
            val existing = OwnedProvidersTable.selectAll().where { OwnedProvidersTable.owned(request.id, owner) }
                .forUpdate().singleOrNull()?.toStoredProvider() ?: return@providerTransaction ProviderMutationResult.NotFound
            if (requiredProtocol != null && existing.protocol != requiredProtocol) {
                return@providerTransaction ProviderMutationResult.Invalid("Provider protocol cannot be changed.")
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
            val nextBaseUrl = request.baseUrl?.trim() ?: existing.baseUrl
            val rotatesBinding = nextKey != existing.apiKey || nextBaseUrl != existing.baseUrl
            val updated = OwnedProvidersTable.updateReturning(where = {
                OwnedProvidersTable.owned(existing.id, owner)
            }) {
                it.setConfiguration(
                    request.label?.trim() ?: existing.label, nextBaseUrl,
                    nextKey, nextCaps, request.compactionStrategy ?: existing.compactionStrategy,
                    nextImageModel, nextExtraModelIds, nextModelOverrides,
                )
                it[geminiStore] = request.geminiStore ?: existing.geminiStore
                if (rotatesBinding) {
                    it[bindingGeneration] = Uuid.random().toString()
                }
                it[updatedAt] = now
            }.single().toStoredProvider()
            notifyProvidersChanged()
            ProviderMutationResult.Success(updated)
        }
    }

    override suspend fun delete(caller: UserContext, owner: ResourceOwner, id: String): Boolean {
        val (deleted, cancelledRefs) = providerTransaction("Deleting stored provider") {
            requireResourceWrite(caller, owner)
            val jdbc = connection.connection as Connection
            val deletedProtocol = jdbc.prepareStatement(
                "DELETE FROM cloud_providers WHERE id = ? AND $ProviderOwnerSql RETURNING protocol",
            ).use { statement ->
                statement.setString(1, id)
                statement.bindOwner(2, owner)
                statement.executeQuery().use { rows ->
                    if (rows.next()) rows.getString(1) else null
                }
            }
            if (deletedProtocol == null) {
                return@providerTransaction false to emptyList()
            }
            if (owner is ResourceOwner.Tenant) clearTenantProviderRoutes(owner, id)
            val cancelled = if (deletedProtocol == ProviderProtocol.ChatGptOAuth.dbValue) {
                deleteProviderRefreshState(id, owner)
                cancelLiveInteractiveAttempts(listOf(OAuthTarget.OpenAi(OpenAiOAuthTarget.Relogin(id))), owner)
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

    override suspend fun transferScope(
        caller: UserContext,
        id: String,
        targetScope: ResourceScope,
        now: Instant,
    ): ProviderMutationResult = try {
        providerTransaction("Transferring provider ownership") {
            if (!hasScopeTransferAuthority(caller)) return@providerTransaction ProviderMutationResult.Forbidden
            val current = OwnedProvidersTable.selectAll().where { OwnedProvidersTable.id eq id }
                .forUpdate().singleOrNull()?.toStoredProvider()
                ?: return@providerTransaction ProviderMutationResult.NotFound
            val nextOwner = resolveResourceScopeTransfer(caller, current.owner, targetScope)
                ?: return@providerTransaction ProviderMutationResult.Forbidden
            if (nextOwner == current.owner) return@providerTransaction ProviderMutationResult.Success(current)
            val nextBindingGeneration = Uuid.random().toString()
            val persistedUpdatedAt = OwnedProvidersTable.updateReturning(
                listOf(OwnedProvidersTable.updatedAt),
                where = { OwnedProvidersTable.owned(current.id, current.owner) },
            ) {
                it.setOwner(nextOwner)
                it[bindingGeneration] = nextBindingGeneration
                it[updatedAt] = now
            }.single()[OwnedProvidersTable.updatedAt]
            (connection.connection as Connection).prepareStatement(
                "UPDATE cloud_oauth_attempts SET owner_kind = ?, tenant_id = ?, user_id = ? " +
                    "WHERE attempt_id = ? AND $ProviderOwnerSql",
            ).use { statement ->
                statement.bindOwner(1, nextOwner)
                statement.setString(4, providerRefreshAttemptId(current.id))
                statement.bindOwner(5, current.owner)
                statement.executeUpdate()
            }
            notifyProvidersChanged()
            ProviderMutationResult.Success(
                current.copy(
                    owner = nextOwner,
                    bindingGeneration = nextBindingGeneration,
                    updatedAt = persistedUpdatedAt,
                ),
            )
        }
    } catch (failure: PostgresFailure) {
        if (failure.kind == PostgresErrorKind.UniqueViolation) ProviderMutationResult.LabelConflict else throw failure
    }

    private fun markProviderRefreshFailedIfChanged(
        current: StoredProvider,
        error: String,
        failedAt: Instant,
    ): StoredProvider? {
        if (current.health == ProviderHealth.RefreshFailed && current.lastError == error) {
            return null
        }
        return OwnedProvidersTable.updateReturning(where = {
            OwnedProvidersTable.owned(current.id, current.owner) and
                (OwnedProvidersTable.protocol eq ProviderProtocol.ChatGptOAuth.dbValue)
        }) {
            it[OwnedProvidersTable.health] = ProviderHealth.RefreshFailed.dbValue
            if (current.owner != ResourceOwner.Platform) it[OwnedProvidersTable.lastError] = error
            it[updatedAt] = failedAt
        }.single().toStoredProvider()
    }

    private fun JdbcTransaction.readProviderRefreshState(
        current: StoredProvider,
        forUpdate: Boolean,
    ): ProviderRefreshRow? {
        if (current.owner == ResourceOwner.Platform) {
            return OwnedProvidersTable.select(OwnedProvidersTable.lastError).where {
                OwnedProvidersTable.owned(current.id, current.owner)
            }.single()[OwnedProvidersTable.lastError].platformState()
        }
        val jdbc = connection.connection as Connection
        val sql = "SELECT status, context_json, next_poll_at FROM cloud_oauth_attempts " +
            "WHERE attempt_id = ? AND $ProviderOwnerSql" + if (forUpdate) " FOR UPDATE" else ""
        return jdbc.prepareStatement(sql).use { stmt ->
            stmt.setString(1, providerRefreshAttemptId(current.id))
            stmt.bindOwner(2, current.owner)
            stmt.executeQuery().use { rs ->
                if (!rs.next()) return null
                val status = rs.getString(1)
                val contextJson = rs.getString(2)
                val context = ProviderJson.decodeFromString(ProviderRefreshContext.serializer(), contextJson)
                val nextPollAt = rs.getObject(3, OffsetDateTime::class.java)
                    ?.toInstant()
                    ?.toKotlinInstant()
                    ?.normalizeToPostgresMicros()
                ProviderRefreshRow(status = status, context = context, nextPollAt = nextPollAt)
            }
        }
    }

    private fun JdbcTransaction.upsertProviderRefreshState(
        current: StoredProvider,
        status: String,
        context: ProviderRefreshContext,
        nextPollAt: Instant?,
        txNow: Instant,
        diagnostic: String? = current.lastError,
    ) {
        if (current.owner == ResourceOwner.Platform) {
            val state = ProviderRefreshRow(status, context, nextPollAt, diagnostic)
            writePlatformState(current.id, PlatformRefreshPrefix + ProviderJson.encodeToString(ProviderRefreshRow.serializer(), state))
            return
        }
        val jdbc = connection.connection as Connection
        val retentionUntil = txNow + ProviderRefreshRetentionDays.days
        jdbc.prepareStatement(
            """INSERT INTO cloud_oauth_attempts
               (attempt_id, state, target_json, context_json, status, result_json, next_poll_at, expires_at, updated_at,
                owner_kind, tenant_id, user_id)
               VALUES (?, NULL, '{}', ?, ?, NULL, ?, ?, ?, ?, ?, ?)
               ON CONFLICT (attempt_id) DO UPDATE SET
                   state = NULL,
                   target_json = '{}',
                   context_json = EXCLUDED.context_json,
                   status = EXCLUDED.status,
                   result_json = NULL,
                   next_poll_at = EXCLUDED.next_poll_at,
                   expires_at = EXCLUDED.expires_at,
                   updated_at = EXCLUDED.updated_at
               WHERE cloud_oauth_attempts.owner_kind = EXCLUDED.owner_kind
                 AND cloud_oauth_attempts.tenant_id = EXCLUDED.tenant_id
                 AND cloud_oauth_attempts.user_id IS NOT DISTINCT FROM EXCLUDED.user_id""",
        ).use { stmt ->
            stmt.setString(1, providerRefreshAttemptId(current.id))
            stmt.setString(2, ProviderJson.encodeToString(ProviderRefreshContext.serializer(), context))
            stmt.setString(3, status)
            if (nextPollAt != null) {
                stmt.setObject(4, nextPollAt.toUtcOffsetDateTime(), Types.TIMESTAMP_WITH_TIMEZONE)
            } else {
                stmt.setNull(4, Types.TIMESTAMP_WITH_TIMEZONE)
            }
            stmt.setObject(5, retentionUntil.toUtcOffsetDateTime(), Types.TIMESTAMP_WITH_TIMEZONE)
            stmt.setObject(6, txNow.toUtcOffsetDateTime(), Types.TIMESTAMP_WITH_TIMEZONE)
            stmt.bindOwner(7, current.owner)
            check(stmt.executeUpdate() == 1) { "Provider refresh owner changed." }
        }
    }

    private fun JdbcTransaction.writePlatformState(providerId: String, value: String?) {
        (connection.connection as Connection).prepareStatement(
            "UPDATE cloud_providers SET last_error = ? WHERE id = ? AND owner_kind = 'platform' AND protocol = 'chatgpt_oauth'",
        ).use { stmt ->
            stmt.setString(1, value)
            stmt.setString(2, providerId)
            check(stmt.executeUpdate() == 1)
        }
    }

    private fun JdbcTransaction.deleteProviderRefreshState(providerId: String, owner: ResourceOwner) {
        if (owner == ResourceOwner.Platform) return writePlatformState(providerId, null)
        val jdbc = connection.connection as Connection
        jdbc.prepareStatement("DELETE FROM cloud_oauth_attempts WHERE attempt_id = ? AND $ProviderOwnerSql").use { stmt ->
            stmt.setString(1, providerRefreshAttemptId(providerId))
            stmt.bindOwner(2, owner)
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
    this[OwnedProvidersTable.accountId] = payload.accountId
    this[OwnedProvidersTable.email] = payload.email
    this[OwnedProvidersTable.subscriptionPlan] = payload.planType?.rawValue
    this[OwnedProvidersTable.accessToken] = payload.tokens.accessToken
    this[OwnedProvidersTable.refreshToken] = payload.tokens.refreshToken
    this[OwnedProvidersTable.idToken] = payload.tokens.idToken
    this[OwnedProvidersTable.expiresAt] = payload.expiresAt
    this[OwnedProvidersTable.lastRefreshAt] = payload.lastRefreshAt
    this[OwnedProvidersTable.health] = ProviderHealth.Active.dbValue
    this[OwnedProvidersTable.lastError] = null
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
    this[OwnedProvidersTable.label] = label
    this[OwnedProvidersTable.baseUrl] = baseUrl
    this[OwnedProvidersTable.apiKey] = apiKey
    this[OwnedProvidersTable.capabilitiesJson] = ProviderJson.encodeToString(CapabilitySetSerializer, capabilities)
    this[OwnedProvidersTable.compactionStrategyJson] =
        ProviderJson.encodeToString(ProviderCompactionStrategy.serializer(), compactionStrategy)
    this[OwnedProvidersTable.imageModel] = imageModel
    this[OwnedProvidersTable.extraModelsJson] = ProviderJson.encodeToString(ExtraModelIdListSerializer, extraModelIds)
    this[OwnedProvidersTable.modelOverridesJson] = ProviderJson.encodeToString(ModelOverrideRuleListSerializer, modelOverrides)
}

private fun ResultRow.toStoredProvider(): StoredProvider {
    val protocol = protocolsByName.getValue(this[OwnedProvidersTable.protocol])
    val health = healthByName.getValue(this[OwnedProvidersTable.health])
    val access = this[OwnedProvidersTable.accessToken]
    val refresh = this[OwnedProvidersTable.refreshToken]
    val tokens = if (protocol == ProviderProtocol.ChatGptOAuth && access != null && refresh != null) {
        OpenAiSubscriptionTokens(
            idToken = this[OwnedProvidersTable.idToken].orEmpty(),
            accessToken = access,
            refreshToken = refresh,
            accountId = this[OwnedProvidersTable.accountId],
        )
    } else null

    val owner = resourceOwner(this[OwnedProvidersTable.ownerKind], this[OwnedProvidersTable.tenantId], this[OwnedProvidersTable.userId])
    val error = this[OwnedProvidersTable.lastError]
    return StoredProvider(
        owner = owner,
        id = this[OwnedProvidersTable.id],
        label = this[OwnedProvidersTable.label],
        protocol = protocol,
        capabilities = ProviderJson.decodeFromString(CapabilitySetSerializer, this[OwnedProvidersTable.capabilitiesJson]),
        compactionStrategy = ProviderJson.decodeFromString(
            ProviderCompactionStrategy.serializer(),
            this[OwnedProvidersTable.compactionStrategyJson],
        ),
        baseUrl = this[OwnedProvidersTable.baseUrl],
        apiKey = this[OwnedProvidersTable.apiKey],
        geminiStore = this[OwnedProvidersTable.geminiStore],
        imageModel = this[OwnedProvidersTable.imageModel],
        extraModelIds = ProviderJson.decodeFromString(ExtraModelIdListSerializer, this[OwnedProvidersTable.extraModelsJson]),
        modelOverrides = ProviderJson.decodeFromString(ModelOverrideRuleListSerializer, this[OwnedProvidersTable.modelOverridesJson]),
        accountId = this[OwnedProvidersTable.accountId],
        email = this[OwnedProvidersTable.email],
        planType = this[OwnedProvidersTable.subscriptionPlan]?.let(OpenAiSubscriptionPlan::fromRawValue),
        tokens = tokens,
        expiresAt = this[OwnedProvidersTable.expiresAt],
        lastRefreshAt = this[OwnedProvidersTable.lastRefreshAt],
        health = health,
        lastError = if (owner == ResourceOwner.Platform) error.platformState()?.diagnostic else error,
        createdAt = this[OwnedProvidersTable.createdAt],
        updatedAt = this[OwnedProvidersTable.updatedAt],
        bindingGeneration = this[OwnedProvidersTable.bindingGeneration],
    )
}

private val ProviderProtocol.dbValue: String get() = ProviderProtocol.serializer().descriptor.getElementName(ordinal)
private val ProviderHealth.dbValue: String get() = ProviderHealth.serializer().descriptor.getElementName(ordinal)
private val protocolsByName = ProviderProtocol.entries.associateBy { it.dbValue }
private val healthByName = ProviderHealth.entries.associateBy { it.dbValue }
