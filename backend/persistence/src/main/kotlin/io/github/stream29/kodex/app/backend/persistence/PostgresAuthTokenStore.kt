@file:OptIn(kotlin.time.ExperimentalTime::class)

package io.github.stream29.kodex.app.backend.persistence

import io.github.oshai.kotlinlogging.KotlinLogging
import io.github.stream29.kodex.agentstorage.postgres.PostgresDatabase
import io.github.stream29.kodex.auth.AuthTokenStore
import io.github.stream29.kodex.auth.AuthTransaction
import io.github.stream29.kodex.auth.BrowserAuthMethod
import io.github.stream29.kodex.auth.VerifiedBrowserSession
import io.github.stream29.kodex.auth.acceptsBrowserSession
import io.github.stream29.kodex.auth.issueDeviceToken
import io.github.stream29.kodex.auth.randomUrlSafeToken
import io.github.stream29.kodex.auth.sha256Hex
import io.github.stream29.kodex.backend.http.DeviceTokenRecord
import io.github.stream29.kodex.backend.http.DeviceTokenTarget
import io.github.stream29.kodex.backend.http.IssuedDeviceToken
import io.github.stream29.kodex.backend.http.credentialFailure
import io.github.stream29.kodex.env.protocol.BackendInstanceId
import io.github.stream29.kodex.env.protocol.EnvironmentId
import io.github.stream29.kodex.env.protocol.TokenRole
import io.github.stream29.kodex.environment.host.ActiveConnectionAuthCheck
import kotlin.time.Clock
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import org.jetbrains.exposed.v1.core.ResultRow
import org.jetbrains.exposed.v1.core.SortOrder
import org.jetbrains.exposed.v1.core.and
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.core.greater
import org.jetbrains.exposed.v1.core.inList
import org.jetbrains.exposed.v1.core.isNotNull
import org.jetbrains.exposed.v1.core.isNull
import org.jetbrains.exposed.v1.core.leftJoin
import org.jetbrains.exposed.v1.core.lessEq
import org.jetbrains.exposed.v1.core.neq
import org.jetbrains.exposed.v1.core.or
import org.jetbrains.exposed.v1.jdbc.JdbcTransaction
import org.jetbrains.exposed.v1.jdbc.deleteWhere
import org.jetbrains.exposed.v1.jdbc.insert
import org.jetbrains.exposed.v1.jdbc.select
import org.jetbrains.exposed.v1.jdbc.update
import org.jetbrains.exposed.v1.jdbc.updateReturning

private val logger = KotlinLogging.logger {}
public class PostgresAuthTokenStore(
    private val database: PostgresDatabase,
    private val clock: Clock = Clock.System,
    touchMinIntervalMillis: Long = 60_000L,
    private val onRevoked: () -> Unit = {},
) : AuthTokenStore {
    private val touchInterval = touchMinIntervalMillis.coerceAtLeast(0).milliseconds
    private val tokens = CloudDeviceTokensTable
    private val sessions = CloudBrowserSessionsTable
    private val tokenFields = tokens.columns - tokens.tokenHash
    private val sessionFields = tokenFields + with(sessions) { listOf(tokenId, authMethod, expiresAt, revokedAt, lastSeenAt) }

    public val ioDispatcher: CoroutineDispatcher get() = database.ioDispatcher

    public fun getBackendInstanceId(): BackendInstanceId = database.transaction {
        val raw = CloudBackendMetadataTable
            .select(CloudBackendMetadataTable.backendInstanceId)
            .where { CloudBackendMetadataTable.singletonKey eq 1 }
            .singleOrNull()
            ?.get(CloudBackendMetadataTable.backendInstanceId)
            ?: error("Missing backend identity in cloud_backend_metadata.")
        BackendInstanceId(raw)
    }

    public fun createBrowserSession(tokenId: String, ttlSeconds: Long): String = database.transaction {
        insertBrowserSession(this, tokenId, BrowserAuthMethod.DeviceToken, ttlSeconds)
    }

    private fun insertToken(
        transaction: JdbcTransaction,
        label: String,
        role: TokenRole,
        boundEnvironmentId: EnvironmentId?,
        expiresAt: Instant? = null,
    ): IssuedDeviceToken = with(transaction) {
        val issued = issueDeviceToken(DeviceTokenTarget(role, label, boundEnvironmentId), clock.now(), expiresAt)
        val record = issued.record
        tokens.insert {
            it[tokens.tokenId] = record.tokenId
            it[tokens.label] = record.label
            it[tokens.tokenHash] = sha256Hex(issued.plaintextToken)
            it[tokens.role] = role.name
            it[tokens.boundEnvironmentId] = boundEnvironmentId?.value
            it[tokens.createdAt] = record.createdAt
            it[tokens.expiresAt] = expiresAt
        }
        issued
    }

    internal fun createEnrolledEnvironmentTokens(
        environmentId: EnvironmentId,
        displayName: String,
    ): Pair<IssuedDeviceToken, IssuedDeviceToken> = database.transaction {
        val name = displayName.trim().take(64).ifEmpty { environmentId.value.take(64) }
        val agent = insertToken(this, "env-$name", TokenRole.EnvironmentAgent, environmentId)
        val client = insertToken(this, "env-client-$name", TokenRole.FrontendClient, environmentId)
        agent to client
    }

    override fun issueToken(tx: AuthTransaction?, target: DeviceTokenTarget, expiresAt: Instant?): IssuedDeviceToken =
        if (tx == null) database.transaction { insertToken(this, target.label, target.role, target.environmentId, expiresAt) }
        else insertToken(tx.jdbc, target.label, target.role, target.environmentId, expiresAt)

    override fun issueSession(tx: AuthTransaction, method: BrowserAuthMethod, ttlSeconds: Long): String =
        insertBrowserSession(tx.jdbc, null, method, ttlSeconds)

    override fun listTokens(): List<DeviceTokenRecord> = database.transaction {
        tokens.select(tokenFields)
            .where { tokens.role neq TokenRole.AgentCli.name }
            .orderBy(tokens.createdAt to SortOrder.DESC, tokens.tokenId to SortOrder.ASC)
            .map(::record)
    }

    public fun isTokenActive(tokenId: String, now: Instant = clock.now()): Boolean {
        val id = tokenId.trim()
        if (id.isEmpty()) return false
        return database.transaction {
            tokens.select(tokens.tokenId).where {
                (tokens.tokenId eq id) and tokens.revokedAt.isNull() and
                    (tokens.expiresAt.isNull() or (tokens.expiresAt greater now))
            }.singleOrNull() != null
        }
    }

    public fun findRevokedConnections(
        connections: Collection<ActiveConnectionAuthCheck>,
        now: Instant = clock.now(),
    ): Set<ActiveConnectionAuthCheck> {
        if (connections.isEmpty()) return emptySet()
        return database.transaction {
            val envIds = connections.map { it.environmentId.value }.distinct()
            val revokedEnvIds = CloudEnvironmentsTable
                .select(CloudEnvironmentsTable.environmentId)
                .where { (CloudEnvironmentsTable.environmentId inList envIds) and CloudEnvironmentsTable.revokedAt.isNotNull() }
                .mapTo(HashSet()) { it[CloudEnvironmentsTable.environmentId] }
            val remainingTokenIds = connections
                .asSequence()
                .filter { it.environmentId.value !in revokedEnvIds }
                .mapNotNull { it.tokenId.trim().takeIf(String::isNotEmpty) }
                .distinct()
                .toList()
            val activeTokenIds = if (remainingTokenIds.isEmpty()) {
                emptySet()
            } else {
                tokens
                    .select(tokens.tokenId)
                    .where {
                        (tokens.tokenId inList remainingTokenIds) and tokens.revokedAt.isNull() and
                            (tokens.expiresAt.isNull() or (tokens.expiresAt greater now))
                    }
                    .mapTo(HashSet()) { it[tokens.tokenId] }
            }
            connections.filterTo(LinkedHashSet()) { check ->
                check.environmentId.value in revokedEnvIds ||
                    check.tokenId.trim().let { id -> id.isEmpty() || id !in activeTokenIds }
            }
        }
    }

    override fun revokeToken(tokenId: String): Boolean {
        val id = tokenId.trim()
        if (id.isEmpty()) return false
        return database.transaction {
            val now = clock.now()
            val changed = tokens.update({ (tokens.tokenId eq id) and tokens.revokedAt.isNull() }) {
                it[revokedAt] = now
            }
            if (changed > 0) revokeSessions(listOf(id), now)
            changed > 0
        }.also { if (it) onRevoked() }
    }

    internal fun revokeBoundTokens(transaction: JdbcTransaction, environmentId: EnvironmentId, now: Instant): List<String> =
        with(transaction) {
            val ids = tokens.updateReturning(listOf(tokens.tokenId), where = {
                (tokens.boundEnvironmentId eq environmentId.value) and tokens.revokedAt.isNull()
            }) {
                it[revokedAt] = now
            }.map { it[tokens.tokenId] }
            if (ids.isNotEmpty()) revokeSessions(ids, now)
            ids
        }

    private fun JdbcTransaction.revokeSessions(ids: List<String>, now: Instant) {
        sessions.update({ (sessions.tokenId inList ids) and sessions.revokedAt.isNull() }) { it[revokedAt] = now }
    }

    override fun lookupToken(hash: String): DeviceTokenRecord? {
        return database.transaction {
            val now = clock.now()
            val token = tokens.select(tokenFields).where { tokens.tokenHash eq hash }
                .singleOrNull()?.let(::record) ?: return@transaction null
            if (token.expiresAt?.let { it <= now } == true) return@transaction null
            if (token.revokedAt != null) return@transaction token
            touchToken(token, now)
            token.copy(lastUsedAt = now)
        }
    }

    private fun JdbcTransaction.touchToken(token: DeviceTokenRecord, now: Instant) {
        val cutoff = now - touchInterval
        // Skip the round trip on a fresh read; PostgreSQL arbitrates simultaneous touches across replicas.
        if (token.lastUsedAt?.let { it > cutoff } == true) return
        tokens.update({
            (tokens.tokenId eq token.tokenId) and tokens.revokedAt.isNull() and
                (tokens.lastUsedAt.isNull() or (tokens.lastUsedAt lessEq cutoff))
        }) { it[lastUsedAt] = now }
    }

    private fun insertBrowserSession(
        transaction: JdbcTransaction,
        tokenId: String?,
        method: BrowserAuthMethod,
        ttlSeconds: Long,
    ): String = with(transaction) {
        require(ttlSeconds > 0L) { "Session TTL must be positive: $ttlSeconds" }
        require((tokenId != null) == (method == BrowserAuthMethod.DeviceToken))
        val now = clock.now()
        val sessionId = randomUrlSafeToken(32)
        sessions.insert {
            it[sessionIdHash] = sha256Hex(sessionId)
            it[sessions.tokenId] = tokenId
            it[authMethod] = method.wireName
            it[createdAt] = now
            it[expiresAt] = now + ttlSeconds.seconds
            it[lastSeenAt] = now
        }
        sessionId
    }

    override fun lookupBrowserSession(hash: String): VerifiedBrowserSession? {
        return database.transaction {
            val now = clock.now()
            val row = sessions.leftJoin(tokens, { tokenId }, { tokenId })
                .select(sessionFields)
                .where {
                    (sessions.sessionIdHash eq hash) and sessions.revokedAt.isNull() and (sessions.expiresAt greater now)
                }.singleOrNull() ?: return@transaction null
            val method = BrowserAuthMethod.entries.firstOrNull { it.wireName == row[sessions.authMethod] }
                ?: return@transaction null
            val tokenId = row[sessions.tokenId]
            if ((tokenId != null) != (method == BrowserAuthMethod.DeviceToken)) return@transaction null
            val token = if (tokenId != null) {
                if (row.getOrNull(tokens.tokenId) == null) return@transaction null
                record(row).also {
                    if (!it.acceptsBrowserSession(now)) return@transaction null
                    touchToken(it, now)
                }
            } else {
                null
            }
            val cutoff = now - touchInterval
            if (row[sessions.lastSeenAt]?.let { it > cutoff } != true) {
                sessions.update({
                    (sessions.sessionIdHash eq hash) and sessions.revokedAt.isNull() and
                        (sessions.lastSeenAt.isNull() or (sessions.lastSeenAt lessEq cutoff))
                }) { it[lastSeenAt] = now }
            }
            VerifiedBrowserSession(method, token, row[sessions.expiresAt])
        }
    }

    override fun revokeBrowserSession(sessionId: String): Boolean {
        if (sessionId.isBlank()) return false
        val hash = sha256Hex(sessionId)
        return database.transaction {
            sessions.update({ (sessions.sessionIdHash eq hash) and sessions.revokedAt.isNull() }) {
                it[revokedAt] = clock.now()
            } > 0
        }.also { if (it) onRevoked() }
    }

    private fun JdbcTransaction.deleteExpiredSessions(now: Instant): Int = sessions.deleteWhere {
        (sessions.expiresAt lessEq now) or sessions.revokedAt.isNotNull()
    }

    private suspend fun pruneExpiredRows() = database.suspendTransaction {
        val now = clock.now()
        deleteExpiredSessions(now)
        tokens.deleteWhere {
            (tokens.role eq TokenRole.AgentCli.name) and
                ((tokens.expiresAt lessEq now) or tokens.revokedAt.isNotNull())
        }
    }

    public suspend fun runExpiryCleanup() {
        while (currentCoroutineContext().isActive) {
            delay(5.minutes)
            try {
                pruneExpiredRows()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                logger.warn(credentialFailure("Pruning expired browser sessions and CLI tokens", failure)) {
                    "Periodic authentication cleanup failed."
                }
            }
        }
    }

    private fun record(row: ResultRow): DeviceTokenRecord {
        val role = row[tokens.role].trim()
        return DeviceTokenRecord(
            tokenId = row[tokens.tokenId],
            label = row[tokens.label],
            role = TokenRole.entries.firstOrNull { it.name.equals(role, ignoreCase = true) }
                ?: error("Unknown token role in cloud_device_tokens: '$role'"),
            boundEnvironmentId = row[tokens.boundEnvironmentId]?.let(::EnvironmentId),
            createdAt = row[tokens.createdAt],
            expiresAt = row[tokens.expiresAt],
            revokedAt = row[tokens.revokedAt],
            lastUsedAt = row[tokens.lastUsedAt],
        )
    }
}
