@file:OptIn(kotlin.time.ExperimentalTime::class)

package io.github.stream29.kodex.app.backend.persistence

import io.github.oshai.kotlinlogging.KotlinLogging
import io.github.stream29.kodex.agentstorage.postgres.PostgresDatabase
import io.github.stream29.kodex.utils.coroutines.StorageHandoff
import io.github.stream29.kodex.auth.AuthTokenStore
import io.github.stream29.kodex.auth.AuthTransaction
import io.github.stream29.kodex.auth.BrowserAuthMethod
import io.github.stream29.kodex.auth.DeviceRegistration
import io.github.stream29.kodex.auth.AuthReason
import io.github.stream29.kodex.auth.AuthRejected
import io.github.stream29.kodex.auth.VerifiedBrowserSession
import io.github.stream29.kodex.auth.VerifiedDeviceToken
import io.github.stream29.kodex.auth.acceptsBrowserSession
import io.github.stream29.kodex.auth.approvedOwner
import io.github.stream29.kodex.auth.issueDeviceToken
import io.github.stream29.kodex.auth.randomUrlSafeToken
import io.github.stream29.kodex.auth.sha256Hex
import io.github.stream29.kodex.backend.http.DeviceTokenRecord
import io.github.stream29.kodex.backend.http.DeviceTokenTarget
import io.github.stream29.kodex.backend.http.IssuedDeviceToken
import io.github.stream29.kodex.backend.http.credentialFailure
import io.github.stream29.kodex.env.protocol.BackendInstanceId
import io.github.stream29.kodex.env.protocol.EnvironmentId
import io.github.stream29.kodex.env.protocol.OsPlatform
import io.github.stream29.kodex.env.protocol.TokenRole
import io.github.stream29.kodex.environment.host.ActiveConnectionAuthCheck
import io.github.stream29.kodex.identity.ResourceOwner
import io.github.stream29.kodex.identity.ResourceScope
import io.github.stream29.kodex.identity.TenantId
import io.github.stream29.kodex.identity.UserContext
import io.github.stream29.kodex.identity.UserId
import java.sql.Connection
import kotlin.time.Clock
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.nanoseconds
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import org.jetbrains.exposed.v1.core.Column
import org.jetbrains.exposed.v1.core.Expression
import org.jetbrains.exposed.v1.core.QueryBuilder
import org.jetbrains.exposed.v1.core.QueryParameter
import org.jetbrains.exposed.v1.core.ResultRow
import org.jetbrains.exposed.v1.core.SortOrder
import org.jetbrains.exposed.v1.core.and
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.core.greater
import org.jetbrains.exposed.v1.core.inList
import org.jetbrains.exposed.v1.core.innerJoin
import org.jetbrains.exposed.v1.core.isNotNull
import org.jetbrains.exposed.v1.core.isNull
import org.jetbrains.exposed.v1.core.leftJoin
import org.jetbrains.exposed.v1.core.lessEq
import org.jetbrains.exposed.v1.core.or
import org.jetbrains.exposed.v1.core.vendors.ForUpdateOption
import org.jetbrains.exposed.v1.jdbc.JdbcTransaction
import org.jetbrains.exposed.v1.jdbc.UnionAll
import org.jetbrains.exposed.v1.jdbc.deleteWhere
import org.jetbrains.exposed.v1.jdbc.insert
import org.jetbrains.exposed.v1.jdbc.select
import org.jetbrains.exposed.v1.jdbc.unionAll
import org.jetbrains.exposed.v1.jdbc.update
import org.jetbrains.exposed.v1.jdbc.updateReturning

private val logger = KotlinLogging.logger {}
public class PostgresAuthTokenStore(
    private val database: PostgresDatabase,
    private val clock: Clock = Clock.System,
    touchMinIntervalMillis: Long = 60_000L,
    private val onRevoked: (UserId) -> Unit = {},
) : AuthTokenStore {
    private val touchInterval = touchMinIntervalMillis.coerceAtLeast(0).milliseconds
    private val tokens = AuthTokens
    private val sessions = AuthSessions
    private val env = AuthEnvironments
    private val tokenFields = tokens.columns - tokens.tokenHash
    private val createdAtOutputOrder = unqualifiedColumn(tokens.createdAt)
    private val tokenIdOutputOrder = unqualifiedColumn(tokens.tokenId)
    private val sessionFields = (tokenFields - tokens.userId) + with(sessions) { listOf(userId, authMethod, expiresAt, lastSeenAt) }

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

    public fun createBrowserSession(verified: VerifiedDeviceToken.Personal, ttlSeconds: Long): String = database.transaction {
        val caller = lockCaller(verified.user)
        val tokenId = verified.record.tokenId
        val row = tokens.select(tokenFields).where { (tokens.tokenId eq tokenId) and (tokens.userId eq caller.userId.value) }
            .forUpdate().singleOrNull()
        if (row == null || !record(row).acceptsBrowserSession(clock.now())) throw AuthRejected(AuthReason.UNAUTHENTICATED)
        insertBrowserSession(PostgresAuthTransaction(this, caller), tokenId, BrowserAuthMethod.DeviceToken, ttlSeconds)
    }

    private fun insertToken(
        tx: AuthTransaction,
        target: DeviceTokenTarget,
        expiresAt: Instant? = null,
    ): IssuedDeviceToken = with(tx.jdbc) {
        val issued = issueDeviceToken(target, clock.now(), expiresAt)
        val record = issued.record
        tokens.insert {
            it[tokens.tokenId] = record.tokenId
            it[tokens.label] = record.label
            it[tokens.tokenHash] = sha256Hex(issued.plaintextToken)
            it[tokens.role] = target.role.name
            it[tokens.userId] = if (record.isFrontend) tx.user.userId.value else null
            it[tokens.boundEnvironmentId] = target.environmentId?.value
            it[tokens.createdAt] = record.createdAt
            it[tokens.expiresAt] = expiresAt
        }
        issued
    }

    internal fun approverCreatedAt(caller: UserContext): Instant = database.transaction {
        lockCaller(caller)
        accountCreatedAt(caller.userId)
    }

    private fun accountCreatedAt(user: UserId): Instant = AuthUsers.select(AuthUsers.createdAt)
        .where { AuthUsers.userId eq user.value }.single()[AuthUsers.createdAt]

    internal fun createEnrolledEnvironmentTokens(
        caller: UserContext,
        createdAt: Instant,
        scope: ResourceScope,
        environmentId: EnvironmentId,
        displayName: String,
        platform: OsPlatform,
        hostname: String,
        expiresAt: Instant,
    ): Pair<IssuedDeviceToken, IssuedDeviceToken> = database.transaction {
        val current = activeUser(caller.userId, lock = ForUpdateOption.ForUpdate)?.takeIf { it.tenantId == caller.tenantId }
            ?: throw AuthRejected(AuthReason.FORBIDDEN)
        if (accountCreatedAt(current.userId) != createdAt) throw AuthRejected(AuthReason.FORBIDDEN)
        val name = displayName.trim().take(64).ifEmpty { environmentId.value.take(64) }
        val target = DeviceTokenTarget(TokenRole.EnvironmentAgent, "env-$name", environmentId)
        val owner = target.approvedOwner(current, scope) ?: throw AuthRejected(AuthReason.FORBIDDEN)
        if (expiresAt <= clock.now()) throw AuthRejected(AuthReason.UNAUTHENTICATED)
        val tx = PostgresAuthTransaction(this, current)
        if (!registerEnvironment(tx, owner, environmentId, displayName, DeviceRegistration(platform, hostname))) {
            throw AuthRejected(AuthReason.FORBIDDEN)
        }
        if (expiresAt <= clock.now()) throw AuthRejected(AuthReason.UNAUTHENTICATED)
        val agent = insertToken(tx, target)
        val client = insertToken(tx, DeviceTokenTarget(TokenRole.FrontendClient, "env-client-$name", null))
        agent to client
    }

    private fun registerEnvironment(
        tx: AuthTransaction, owner: ResourceOwner, id: EnvironmentId, displayName: String, registration: DeviceRegistration,
    ): Boolean = (tx.jdbc.connection.connection as Connection).prepareStatement(
        """INSERT INTO cloud_environments (environment_id, display_name, os_platform, hostname,
           created_at, owner_kind, tenant_id, user_id) VALUES (?, ?, ?, ?, statement_timestamp(), ?, ?, ?)
           ON CONFLICT DO NOTHING""",
    ).use { stmt ->
        stmt.setString(1, id.value)
        stmt.setString(2, displayName)
        stmt.setString(3, registration.osPlatform.name)
        stmt.setString(4, registration.hostname)
        stmt.setString(5, if (owner is ResourceOwner.User) "user" else "tenant")
        stmt.setString(6, tx.user.tenantId.value)
        stmt.setString(7, (owner as? ResourceOwner.User)?.userId?.value)
        stmt.executeUpdate() == 1
    }

    override fun issueToken(
        tx: AuthTransaction, target: DeviceTokenTarget, scope: ResourceScope?, expiresAt: Instant?,
        registration: DeviceRegistration?,
    ): IssuedDeviceToken? {
        val owner = target.approvedOwner(tx.user, scope) ?: return null
        val environmentId = target.environmentId
        if (registration != null) {
            if (environmentId == null || !registerEnvironment(tx, owner, environmentId, target.label, registration)) return null
        } else if (environmentId != null && environmentOwner(environmentId, lock = true) != owner) return null
        return insertToken(tx, target, expiresAt)
    }

    private fun environmentOwner(id: EnvironmentId, lock: Boolean = false): ResourceOwner? {
        val query = env.select(env.tenantId, env.userId).where { (env.environmentId eq id.value) and env.revokedAt.isNull() }
        val row = (if (lock) query.forUpdate() else query).singleOrNull() ?: return null
        val tenant = TenantId(row[env.tenantId])
        val user = row[env.userId]?.let(::UserId) ?: return ResourceOwner.Tenant(tenant)
        if (activeUser(user)?.tenantId != tenant) return null
        return ResourceOwner.User(user, tenant)
    }

    override fun issueSession(tx: AuthTransaction, method: BrowserAuthMethod, ttlSeconds: Long): String =
        insertBrowserSession(tx, null, method, ttlSeconds)

    private fun managedTokens(caller: UserContext, tokenId: String? = null): UnionAll {
        val personal = tokens.select(tokenFields).where {
            val own = tokens.userId eq caller.userId.value
            if (tokenId == null) own else own and (tokens.tokenId eq tokenId)
        }
        val environment = tokens.innerJoin(env, { boundEnvironmentId }, { environmentId }).select(tokenFields).where {
            val owned = if (caller.role.canManageTenant) (env.userId eq caller.userId.value) or env.userId.isNull()
                else env.userId eq caller.userId.value
            val scoped = (env.tenantId eq caller.tenantId.value) and owned
            if (tokenId == null) scoped else scoped and (tokens.tokenId eq tokenId)
        }
        return personal.unionAll(environment)
    }

    override fun listTokens(caller: UserContext): List<DeviceTokenRecord> = database.transaction {
        managedTokens(lockCaller(caller))
            .orderBy(createdAtOutputOrder to SortOrder.DESC, tokenIdOutputOrder to SortOrder.ASC)
            .map(::record)
    }

    private fun activeToken(tokenId: String): VerifiedDeviceToken? = database.transaction {
        tokens.select(tokenFields).where {
            (tokens.tokenId eq tokenId) and tokens.revokedAt.isNull() and
                (tokens.expiresAt.isNull() or (tokens.expiresAt greater clock.now()))
        }.singleOrNull()?.let { verified(it, record(it)) }
    }

    public fun tokenUser(tokenId: String): UserContext? = (activeToken(tokenId) as? VerifiedDeviceToken.Personal)?.user

    public fun isTokenActive(tokenId: String): Boolean = activeToken(tokenId) is VerifiedDeviceToken.Environment

    public fun findRevokedConnections(
        connections: Collection<ActiveConnectionAuthCheck>,
        now: Instant = clock.now(),
    ): Set<ActiveConnectionAuthCheck> {
        if (connections.isEmpty()) return emptySet()
        return database.transaction {
            val valid = tokens.leftJoin(env, { boundEnvironmentId }, { environmentId })
                .leftJoin(AuthUsers, { env.userId }, { userId })
                .select(tokens.tokenId, env.environmentId).where {
                    (tokens.tokenId inList connections.map { it.tokenId }) and tokens.revokedAt.isNull() and
                        (tokens.expiresAt.isNull() or (tokens.expiresAt greater now)) and
                        env.environmentId.isNotNull() and env.revokedAt.isNull() and AuthUsers.deletingAt.isNull()
                }.associate { it[tokens.tokenId] to it[env.environmentId] }
            connections.filterTo(LinkedHashSet()) { valid[it.tokenId] != it.environmentId.value }
        }
    }

    override fun revokeToken(caller: UserContext, tokenId: String): Boolean {
        val id = tokenId.trim()
        if (id.isEmpty()) return false
        return database.transaction {
            if (managedTokens(lockCaller(caller), tokenId = id).empty()) return@transaction false
            val now = clock.now()
            val changed = tokens.update({ (tokens.tokenId eq id) and tokens.revokedAt.isNull() }) {
                it[revokedAt] = now
            }
            if (changed > 0) revokeSessions(listOf(id), now)
            changed > 0
        }.also { if (it) onRevoked(caller.userId) }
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

    private fun verified(row: ResultRow, token: DeviceTokenRecord): VerifiedDeviceToken? = when (token.role) {
        TokenRole.FrontendClient -> row[tokens.userId]?.let { activeUser(UserId(it)) }?.let { VerifiedDeviceToken.Personal(token, it) }
        TokenRole.EnvironmentAgent -> token.boundEnvironmentId?.let { environmentOwner(it) }?.let { VerifiedDeviceToken.Environment(token, it) }
        TokenRole.AgentCli -> null
    }

    override fun lookupToken(hash: String): VerifiedDeviceToken? {
        return database.transaction {
            val now = clock.now()
            val row = tokens.select(tokenFields).where { tokens.tokenHash eq hash }.singleOrNull() ?: return@transaction null
            val token = record(row)
            if (token.expiresAt?.let { it <= now } == true) return@transaction null
            if (token.revokedAt != null) return@transaction verified(row, token)
            touchToken(token, now)
            verified(row, token.copy(lastUsedAt = now))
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
        tx: AuthTransaction,
        tokenId: String?,
        method: BrowserAuthMethod,
        ttlSeconds: Long,
    ): String = with(tx.jdbc) {
        require(ttlSeconds > 0L) { "Session TTL must be positive: $ttlSeconds" }
        require((tokenId != null) == (method == BrowserAuthMethod.DeviceToken))
        val now = clock.now()
        val sessionId = randomUrlSafeToken(32)
        sessions.insert {
            it[userId] = tx.user.userId.value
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
            // Session parameters round to microseconds; token expiry used to compare against the exact instant.
            val tokenNow = now - (now.nanosecondsOfSecond % 1_000).nanoseconds
            val row = sessions.withToken()
                .select(sessionFields)
                .where {
                    (sessions.sessionIdHash eq hash) and sessions.eligibleAt(
                        QueryParameter(now, sessions.expiresAt.columnType),
                        QueryParameter(tokenNow, tokens.expiresAt.columnType),
                    )
                }.singleOrNull() ?: return@transaction null
            val method = BrowserAuthMethod.entries.firstOrNull { it.wireName == row[sessions.authMethod] }
                ?: return@transaction null
            val user = activeUser(UserId(row[sessions.userId])) ?: return@transaction null
            val token = row.getOrNull(tokens.tokenId)?.let { record(row) }
            if (token != null) touchToken(token, now)
            val cutoff = now - touchInterval
            if (row[sessions.lastSeenAt]?.let { it > cutoff } != true) {
                sessions.update({
                    (sessions.sessionIdHash eq hash) and sessions.revokedAt.isNull() and
                        (sessions.lastSeenAt.isNull() or (sessions.lastSeenAt lessEq cutoff))
                }) { it[lastSeenAt] = now }
            }
            VerifiedBrowserSession(user, method, token, row[sessions.expiresAt])
        }
    }

    override fun revokeBrowserSession(sessionId: String): Boolean {
        if (sessionId.isBlank()) return false
        val hash = sha256Hex(sessionId)
        val revoked = database.transaction {
            sessions.updateReturning(listOf(sessions.userId), where = {
                (sessions.sessionIdHash eq hash) and sessions.revokedAt.isNull()
            }) {
                it[revokedAt] = clock.now()
            }.singleOrNull()?.get(sessions.userId)
        } ?: return false
        onRevoked(UserId(revoked))
        return true
    }

    private fun JdbcTransaction.deleteExpiredSessions(now: Instant): Int = sessions.deleteWhere {
        (sessions.expiresAt lessEq now) or sessions.revokedAt.isNotNull()
    }

    public suspend fun runExpiryCleanup() {
        while (currentCoroutineContext().isActive) {
            delay(5.minutes)
            try {
                database.suspendTransaction { deleteExpiredSessions(clock.now()) }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: StorageHandoff) {
                return
            } catch (failure: Exception) {
                logger.warn(credentialFailure("Pruning expired browser sessions", failure)) {
                    "Periodic authentication cleanup failed."
                }
            }
            try {
                cleanupEmailVerificationBatches(database) { batchSize -> deleteExpiredEmailChallengesBatch(batchSize) }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: StorageHandoff) {
                return
            } catch (failure: Exception) {
                logger.warn(credentialFailure("Pruning expired email verification challenges", failure)) {
                    "Periodic email challenge cleanup failed."
                }
            }
            try {
                cleanupEmailVerificationBatches(database) { batchSize -> deleteExpiredEmailSendLimitsBatch(batchSize) }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: StorageHandoff) {
                return
            } catch (failure: Exception) {
                logger.warn(credentialFailure("Pruning expired email send limits", failure)) {
                    "Periodic email send limit cleanup failed."
                }
            }
        }
    }

    private fun unqualifiedColumn(column: Column<*>): Expression<Any?> = object : Expression<Any?>() {
        override fun toQueryBuilder(queryBuilder: QueryBuilder) {
            queryBuilder.append(column.name)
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
