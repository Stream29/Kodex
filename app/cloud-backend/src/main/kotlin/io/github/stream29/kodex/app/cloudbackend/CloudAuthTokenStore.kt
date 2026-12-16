@file:OptIn(kotlin.time.ExperimentalTime::class)

package io.github.stream29.kodex.app.cloudbackend

import io.github.oshai.kotlinlogging.KotlinLogging
import io.github.stream29.kodex.agentstorage.postgres.PostgresDatabase
import io.github.stream29.kodex.env.protocol.AuthenticatedTokenContext
import io.github.stream29.kodex.env.protocol.EnvironmentId
import io.github.stream29.kodex.env.protocol.TokenRole
import io.github.stream29.kodex.rpc.server.credentialFailure
import kotlinx.coroutines.CancellationException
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
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64
import java.util.HexFormat
import kotlin.time.Clock
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant

private val logger = KotlinLogging.logger {}
private val TokenRandom = SecureRandom()
private val HexFormatter = HexFormat.of()
private val UrlSafeBase64 = Base64.getUrlEncoder().withoutPadding()

internal class CloudAuthTokenStore(
    private val database: PostgresDatabase,
    private val clock: Clock,
    touchMinIntervalMillis: Long,
    private val onRevoked: () -> Unit = {},
) {
    private val touchInterval = touchMinIntervalMillis.coerceAtLeast(0).milliseconds
    private val tokens = CloudDeviceTokensTable
    private val sessions = CloudBrowserSessionsTable
    private val tokenFields = tokens.columns - tokens.tokenHash
    private val sessionFields = tokenFields + with(sessions) { listOf(tokenId, authMethod, expiresAt, revokedAt, lastSeenAt) }

    fun insertToken(
        transaction: JdbcTransaction,
        label: String,
        role: TokenRole,
        boundEnvironmentId: EnvironmentId?,
        expiresAt: Instant? = null,
    ): IssuedDeviceToken = with(transaction) {
        val name = label.trim()
        require(name.isNotEmpty()) { "Device token label must not be blank." }
        require(role != TokenRole.EnvironmentAgent || boundEnvironmentId != null) {
            "boundEnvironmentId is required when creating an EnvironmentAgent token."
        }
        val now = clock.now()
        require(expiresAt == null || expiresAt > now) { "Device token expiration must be in the future." }
        val id = "tok_${HexFormatter.formatHex(TokenRandom.generateBytes(12))}"
        val plaintext = "kdx_${randomUrlSafeToken(32)}"
        tokens.insert {
            it[tokens.tokenId] = id
            it[tokens.label] = name
            it[tokens.tokenHash] = sha256Hex(plaintext)
            it[tokens.role] = role.name
            it[tokens.boundEnvironmentId] = boundEnvironmentId?.value
            it[tokens.createdAt] = now
            it[tokens.expiresAt] = expiresAt
        }
        IssuedDeviceToken(DeviceTokenRecord(id, name, role, boundEnvironmentId, now, expiresAt), plaintext)
    }

    fun createEnrolledEnvironmentTokens(
        environmentId: EnvironmentId,
        displayName: String,
    ): Pair<IssuedDeviceToken, IssuedDeviceToken> = database.transaction {
        val name = displayName.trim().take(64).ifEmpty { environmentId.value.take(64) }
        val agent = insertToken(this, "env-$name", TokenRole.EnvironmentAgent, environmentId)
        val client = insertToken(this, "env-client-$name", TokenRole.FrontendClient, environmentId)
        agent to client
    }

    fun listTokens(): List<DeviceTokenRecord> = database.transaction {
        tokens.select(tokenFields)
            .where { tokens.role neq TokenRole.AgentCli.name }
            .orderBy(tokens.createdAt to SortOrder.DESC, tokens.tokenId to SortOrder.ASC)
            .map(::record)
    }

    fun isTokenActive(tokenId: String, now: Instant): Boolean {
        val id = tokenId.trim()
        if (id.isEmpty()) return false
        return database.transaction {
            tokens.select(tokens.tokenId).where {
                (tokens.tokenId eq id) and tokens.revokedAt.isNull() and
                    (tokens.expiresAt.isNull() or (tokens.expiresAt greater now))
            }.singleOrNull() != null
        }
    }

    fun revokeToken(tokenId: String): Boolean {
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

    fun revokeBoundTokens(transaction: JdbcTransaction, environmentId: EnvironmentId, now: Instant): List<String> =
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

    fun verifyDeviceToken(plaintextToken: String): DeviceTokenRecord? =
        lookupToken(plaintextToken)?.takeIf { it.revokedAt == null }

    fun verifyTokenContext(rawToken: String): AuthenticatedTokenContext? = lookupToken(rawToken)?.let {
        AuthenticatedTokenContext(
            tokenId = it.tokenId,
            role = it.role,
            boundEnvironmentId = it.boundEnvironmentId,
            revoked = it.revokedAt != null,
        )
    }

    private fun lookupToken(rawToken: String): DeviceTokenRecord? {
        if (rawToken.isBlank()) return null
        val hash = sha256Hex(rawToken)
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

    fun insertBrowserSession(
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

    fun verifyBrowserSession(sessionId: String): VerifiedBrowserSession? {
        if (sessionId.isBlank()) return null
        val hash = sha256Hex(sessionId)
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
                    if (it.revokedAt != null || it.expiresAt?.let { expiry -> expiry <= now } == true ||
                        it.role != TokenRole.FrontendClient
                    ) return@transaction null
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

    fun revokeBrowserSession(sessionId: String): Boolean {
        if (sessionId.isBlank()) return false
        val hash = sha256Hex(sessionId)
        return database.transaction {
            sessions.update({ (sessions.sessionIdHash eq hash) and sessions.revokedAt.isNull() }) {
                it[revokedAt] = clock.now()
            } > 0
        }.also { if (it) onRevoked() }
    }

    fun pruneExpiredBrowserSessions(now: Instant): Int = database.transaction { deleteExpiredSessions(now) }

    private fun JdbcTransaction.deleteExpiredSessions(now: Instant): Int = sessions.deleteWhere {
        (sessions.expiresAt lessEq now) or sessions.revokedAt.isNotNull()
    }

    suspend fun pruneExpiredRows() = database.suspendTransaction {
        val now = clock.now()
        deleteExpiredSessions(now)
        tokens.deleteWhere {
            (tokens.role eq TokenRole.AgentCli.name) and
                ((tokens.expiresAt lessEq now) or tokens.revokedAt.isNotNull())
        }
    }

    suspend fun runExpiryCleanup() {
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

internal enum class BrowserAuthMethod(val wireName: String) {
    DeviceToken("device_token"),
    Password("password"),
    Passkey("passkey"),
}

internal data class VerifiedBrowserSession(
    val method: BrowserAuthMethod,
    val token: DeviceTokenRecord?,
    val expiresAt: Instant,
)

internal fun sha256Hex(input: String): String =
    HexFormatter.formatHex(MessageDigest.getInstance("SHA-256").digest(input.toByteArray(Charsets.UTF_8)))

internal fun constantTimeEquals(a: String, b: String): Boolean =
    MessageDigest.isEqual(a.toByteArray(Charsets.UTF_8), b.toByteArray(Charsets.UTF_8))

private fun SecureRandom.generateBytes(size: Int): ByteArray = ByteArray(size).also { nextBytes(it) }

internal fun randomUrlSafeToken(byteCount: Int): String = UrlSafeBase64.encodeToString(TokenRandom.generateBytes(byteCount))
