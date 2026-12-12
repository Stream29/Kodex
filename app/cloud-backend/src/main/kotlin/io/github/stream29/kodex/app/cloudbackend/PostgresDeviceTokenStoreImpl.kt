@file:OptIn(kotlin.time.ExperimentalTime::class)

package io.github.stream29.kodex.app.cloudbackend

import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.postgres.PostgresDatabase
import io.github.stream29.kodex.agentstorage.postgres.ensureKodexPostgresSchema
import io.github.stream29.kodex.env.protocol.AuthenticatedTokenContext
import io.github.stream29.kodex.env.protocol.BackendInstanceId
import io.github.stream29.kodex.env.protocol.EnvironmentCapabilities
import io.github.stream29.kodex.env.protocol.EnvironmentControlJson
import io.github.stream29.kodex.env.protocol.EnvironmentId
import io.github.stream29.kodex.env.protocol.OsPlatform
import io.github.stream29.kodex.env.protocol.TokenRole
import io.github.stream29.kodex.rpc.models.EnvironmentShellCatalog
import io.github.stream29.kodex.utils.shellclient.AutoDetectedShell
import io.github.stream29.kodex.utils.shellclient.ResolvedShellSpec
import kotlinx.coroutines.CoroutineDispatcher
import org.jetbrains.exposed.v1.core.ResultRow
import org.jetbrains.exposed.v1.core.SortOrder
import org.jetbrains.exposed.v1.core.VarCharColumnType
import org.jetbrains.exposed.v1.core.and
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.core.inSubQuery
import org.jetbrains.exposed.v1.core.leftJoin
import org.jetbrains.exposed.v1.core.isNotNull
import org.jetbrains.exposed.v1.core.isNull
import org.jetbrains.exposed.v1.core.lessEq
import org.jetbrains.exposed.v1.core.neq
import org.jetbrains.exposed.v1.core.or
import org.jetbrains.exposed.v1.jdbc.SchemaUtils
import org.jetbrains.exposed.v1.jdbc.deleteWhere
import org.jetbrains.exposed.v1.jdbc.exists
import org.jetbrains.exposed.v1.jdbc.insert
import org.jetbrains.exposed.v1.jdbc.insertIgnore
import org.jetbrains.exposed.v1.jdbc.select
import org.jetbrains.exposed.v1.jdbc.selectAll
import org.jetbrains.exposed.v1.jdbc.update
import org.jetbrains.exposed.v1.jdbc.upsertReturning
import org.jetbrains.exposed.v1.jdbc.JdbcTransaction
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64
import java.util.HexFormat
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong
import kotlin.time.Clock
import kotlin.time.Duration
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant

private val TokenRandom = SecureRandom()
private val HexFormatter: HexFormat = HexFormat.of()
private val UrlSafeBase64: Base64.Encoder = Base64.getUrlEncoder().withoutPadding()
internal const val DefaultTokenTouchMinIntervalMillis: Long = 60_000L
private const val DefaultOpportunisticPruneIntervalMillis: Long = 60_000L

/**
 * Idempotently creates and migrates the private cloud identity, token and environment tables.
 */
public fun ensureCloudAuthSchema(database: PostgresDatabase) {
    val initialBackendInstanceId = UUID.randomUUID().toString()
    val now = Clock.System.now()
    val schema = database.config.schema
    val schemaIdent = quotePgIdentifier(schema)
    val tableList = CloudAuthTables.joinToString(", ") { "$schemaIdent.${quotePgIdentifier(it.tableName)}" }

    database.transaction {
        if (CloudEnvironmentsTable.exists()) {
            exec("ALTER TABLE cloud_environments ADD COLUMN IF NOT EXISTS custom_display_name TEXT")
            exec("ALTER TABLE cloud_environments ADD COLUMN IF NOT EXISTS auto_detected_shells_json TEXT NOT NULL DEFAULT '[]'")
            exec("ALTER TABLE cloud_environments ADD COLUMN IF NOT EXISTS host_default_shell TEXT")
            exec("ALTER TABLE cloud_environments ADD COLUMN IF NOT EXISTS default_shell_override TEXT")
        }
        if (CloudDeviceTokensTable.exists()) {
            exec("ALTER TABLE cloud_device_tokens ADD COLUMN IF NOT EXISTS role TEXT NOT NULL DEFAULT 'FrontendClient'")
            exec("ALTER TABLE cloud_device_tokens ADD COLUMN IF NOT EXISTS bound_environment_id TEXT")
        }
        if (CloudBrowserSessionsTable.exists()) {
            exec("ALTER TABLE cloud_browser_sessions ADD COLUMN IF NOT EXISTS last_seen_at TIMESTAMPTZ")
            exec("ALTER TABLE cloud_browser_sessions ALTER COLUMN token_id DROP NOT NULL")
            exec("ALTER TABLE cloud_browser_sessions ADD COLUMN IF NOT EXISTS auth_method TEXT NOT NULL DEFAULT 'device_token'")
            exec("CREATE INDEX IF NOT EXISTS idx_cloud_browser_sessions_expires_at ON cloud_browser_sessions(expires_at)")
        }
        SchemaUtils.create(*CloudAuthTables.toTypedArray())
        CloudBackendMetadataTable.insertIgnore {
            it[singletonKey] = 1
            it[backendInstanceId] = initialBackendInstanceId
            it[createdAt] = now
        }
        exec("REVOKE ALL PRIVILEGES ON TABLE $tableList FROM PUBLIC")
        val readOnlyGrantees = exec(
            """
            SELECT DISTINCT g.grantee::text
            FROM information_schema.role_table_grants AS g
            WHERE g.table_schema = ? AND g.table_name = 'agents'
              AND g.grantee <> current_user AND g.grantee <> 'PUBLIC'
            """.trimIndent(),
            listOf(VarCharColumnType() to schema),
        ) { rs ->
            buildList {
                while (rs.next()) rs.getString(1)?.let(::add)
            }
        }.orEmpty()
        for (grantee in readOnlyGrantees) {
            exec("REVOKE ALL PRIVILEGES ON TABLE $tableList FROM ${quotePgIdentifier(grantee)}")
        }
    }
}

/**
 * Ensures both the Kodex PostgreSQL storage schema (initializing on a fresh empty database or
 * verifying an existing schema) and the cloud auth tables exist.
 */
public fun ensureKodexCloudPostgresSchema(database: PostgresDatabase) {
    ensureKodexPostgresSchema(database)
    ensureCloudAuthSchema(database)
}

/**
 * PostgreSQL-backed store for backend instance identity, role-scoped device tokens, browser
 * cookie sessions (SHA-256 hashes only), and registered execution environments.
 */
public class PostgresDeviceTokenStore(
    private val database: PostgresDatabase,
    private val clock: Clock = Clock.System,
    private val touchMinIntervalMillis: Long = DefaultTokenTouchMinIntervalMillis,
) {
    private val lastTokenTouchEpochMs: ConcurrentHashMap<String, Long> = ConcurrentHashMap()
    private val lastSessionTouchEpochMs: ConcurrentHashMap<String, Long> = ConcurrentHashMap()
    private val lastOpportunisticPruneEpochMs: AtomicLong = AtomicLong(Long.MIN_VALUE)

    /** Managed Java 25 Virtual Thread dispatcher shared with [database]. */
    public val ioDispatcher: CoroutineDispatcher
        get() = database.ioDispatcher

    private fun shouldPersistTouch(
        cache: ConcurrentHashMap<String, Long>,
        key: String,
        nowMs: Long,
    ): Boolean {
        if (touchMinIntervalMillis <= 0L) return true
        var shouldWrite = false
        cache.compute(key) { _, prev ->
            if (prev == null || nowMs - prev >= touchMinIntervalMillis) {
                shouldWrite = true
                nowMs
            } else {
                prev
            }
        }
        return shouldWrite
    }

    private fun shouldRunOpportunisticPrune(nowMs: Long): Boolean {
        val prev = lastOpportunisticPruneEpochMs.get()
        if (prev != Long.MIN_VALUE && nowMs - prev < DefaultOpportunisticPruneIntervalMillis) {
            return false
        }
        return lastOpportunisticPruneEpochMs.compareAndSet(prev, nowMs)
    }

    public fun getBackendInstanceId(): BackendInstanceId = database.transaction {
        val raw = CloudBackendMetadataTable
            .select(CloudBackendMetadataTable.backendInstanceId)
            .where { CloudBackendMetadataTable.singletonKey eq 1 }
            .limit(1)
            .singleOrNull()
            ?.get(CloudBackendMetadataTable.backendInstanceId)
            ?: error("cloud_backend_metadata is not initialized; call ensureCloudAuthSchema(database) first.")
        BackendInstanceId(raw)
    }

    public fun createToken(
        label: String,
        role: TokenRole = TokenRole.FrontendClient,
        boundEnvironmentId: EnvironmentId? = null,
        expiresAt: Instant? = null,
    ): IssuedDeviceToken = database.transaction {
        insertToken(this, label, role, boundEnvironmentId, expiresAt)
    }

    internal fun insertToken(
        transaction: JdbcTransaction,
        label: String,
        role: TokenRole,
        boundEnvironmentId: EnvironmentId?,
        expiresAt: Instant? = null,
    ): IssuedDeviceToken = with(transaction) {
        val trimmedLabel = label.trim()
        require(trimmedLabel.isNotEmpty()) { "Device token label must not be blank." }
        when (role) {
            TokenRole.EnvironmentAgent -> require(boundEnvironmentId != null) {
                "boundEnvironmentId is required when creating an EnvironmentAgent token."
            }
            // FrontendClient may bind 1:1 to an enrolled EnvironmentId or stay null (pure frontend).
            TokenRole.FrontendClient -> Unit
            TokenRole.AgentCli -> Unit
        }
        val now = clock.now()
        if (expiresAt != null) {
            require(expiresAt > now) { "Device token expiration must be in the future." }
        }
        val tokenId = "tok_${randomHex(12)}"
        val plaintextToken = "kdx_${randomUrlSafeToken(32)}"
        val tokenHash = sha256Hex(plaintextToken)
        CloudDeviceTokensTable.insert {
            it[CloudDeviceTokensTable.tokenId] = tokenId
            it[CloudDeviceTokensTable.label] = trimmedLabel
            it[CloudDeviceTokensTable.tokenHash] = tokenHash
            it[CloudDeviceTokensTable.role] = role.name
            it[CloudDeviceTokensTable.boundEnvironmentId] = boundEnvironmentId?.value
            it[CloudDeviceTokensTable.createdAt] = now
            it[CloudDeviceTokensTable.expiresAt] = expiresAt
        }
        IssuedDeviceToken(
            record = DeviceTokenRecord(
                tokenId = tokenId,
                label = trimmedLabel,
                role = role,
                boundEnvironmentId = boundEnvironmentId,
                createdAt = now,
                expiresAt = expiresAt,
                revokedAt = null,
                lastUsedAt = null,
            ),
            plaintextToken = plaintextToken,
        )
    }

    public fun listTokens(): List<DeviceTokenRecord> = database.transaction {
        CloudDeviceTokensTable
            .selectAll()
            .where { CloudDeviceTokensTable.role neq TokenRole.AgentCli.name }
            .orderBy(
                CloudDeviceTokensTable.createdAt to SortOrder.DESC,
                CloudDeviceTokensTable.tokenId to SortOrder.ASC,
            )
            .map(::rowToDeviceTokenRecord)
    }

    /** Checks whether a persisted device token [tokenId] is still unrevoked and unexpired in PG. */
    public fun isTokenActive(tokenId: String, now: Instant = clock.now()): Boolean {
        val trimmedId = tokenId.trim()
        if (trimmedId.isEmpty()) return false
        return database.transaction {
            val row = CloudDeviceTokensTable
                .selectAll()
                .where { CloudDeviceTokensTable.tokenId eq trimmedId }
                .singleOrNull()
                ?: return@transaction false
            if (row[CloudDeviceTokensTable.revokedAt] != null) return@transaction false
            val expiresAt = row[CloudDeviceTokensTable.expiresAt]
            expiresAt == null || expiresAt > now
        }
    }

    /** Prunes expired or revoked rows from `cloud_browser_sessions`, returning the number of deleted rows. */
    public fun pruneExpiredBrowserSessions(now: Instant = clock.now()): Int = database.transaction {
        val deleted = CloudBrowserSessionsTable.deleteWhere {
            (CloudBrowserSessionsTable.expiresAt lessEq now) or
                CloudBrowserSessionsTable.revokedAt.isNotNull()
        }
        if (deleted > 0 && lastSessionTouchEpochMs.size > 1_024) {
            lastSessionTouchEpochMs.clear()
        }
        deleted
    }

    private fun org.jetbrains.exposed.v1.jdbc.JdbcTransaction.pruneExpiredRowsInTransaction(now: Instant) {
        CloudBrowserSessionsTable.deleteWhere {
            (CloudBrowserSessionsTable.expiresAt lessEq now) or
                CloudBrowserSessionsTable.revokedAt.isNotNull()
        }
        CloudDeviceTokensTable.deleteWhere {
            (CloudDeviceTokensTable.role eq TokenRole.AgentCli.name) and
                (
                    (CloudDeviceTokensTable.expiresAt lessEq now) or
                        CloudDeviceTokensTable.revokedAt.isNotNull()
                    )
        }
    }

    public fun revokeToken(tokenId: String): Boolean {
        val trimmedId = tokenId.trim()
        if (trimmedId.isEmpty()) return false
        lastTokenTouchEpochMs.remove(trimmedId)
        val now = clock.now()
        return database.transaction {
            val updated = CloudDeviceTokensTable.update({
                (CloudDeviceTokensTable.tokenId eq trimmedId) and CloudDeviceTokensTable.revokedAt.isNull()
            }) {
                it[revokedAt] = now
            }
            if (updated > 0) {
                CloudBrowserSessionsTable.update({
                    (CloudBrowserSessionsTable.tokenId eq trimmedId) and CloudBrowserSessionsTable.revokedAt.isNull()
                }) {
                    it[revokedAt] = now
                }
            }
            updated > 0
        }
    }

    public fun verifyDeviceToken(plaintextToken: String): DeviceTokenRecord? {
        if (plaintextToken.isBlank()) return null
        val candidateHash = sha256Hex(plaintextToken)
        val now = clock.now()
        val nowMs = now.toEpochMilliseconds()
        return database.transaction {
            val row = CloudDeviceTokensTable
                .selectAll()
                .where { CloudDeviceTokensTable.tokenHash eq candidateHash }
                .limit(1)
                .singleOrNull() ?: return@transaction null

            if (!constantTimeEquals(row[CloudDeviceTokensTable.tokenHash], candidateHash)) {
                return@transaction null
            }
            val expiresAt = row[CloudDeviceTokensTable.expiresAt]
            val revokedAt = row[CloudDeviceTokensTable.revokedAt]
            if (revokedAt != null) return@transaction null
            if (expiresAt != null && expiresAt <= now) return@transaction null

            val id = row[CloudDeviceTokensTable.tokenId]
            if (shouldPersistTouch(lastTokenTouchEpochMs, id, nowMs)) {
                CloudDeviceTokensTable.update({ CloudDeviceTokensTable.tokenId eq id }) {
                    it[lastUsedAt] = now
                }
            }
            rowToDeviceTokenRecord(row).copy(revokedAt = null, lastUsedAt = now)
        }
    }

    public fun verifyTokenContext(rawToken: String): AuthenticatedTokenContext? {
        if (rawToken.isBlank()) return null
        val candidateHash = sha256Hex(rawToken)
        val now = clock.now()
        val nowMs = now.toEpochMilliseconds()
        return database.transaction {
            val row = CloudDeviceTokensTable
                .select(
                    CloudDeviceTokensTable.tokenId,
                    CloudDeviceTokensTable.tokenHash,
                    CloudDeviceTokensTable.role,
                    CloudDeviceTokensTable.boundEnvironmentId,
                    CloudDeviceTokensTable.expiresAt,
                    CloudDeviceTokensTable.revokedAt,
                )
                .where { CloudDeviceTokensTable.tokenHash eq candidateHash }
                .limit(1)
                .singleOrNull() ?: return@transaction null

            if (!constantTimeEquals(row[CloudDeviceTokensTable.tokenHash], candidateHash)) {
                return@transaction null
            }
            val tokenId = row[CloudDeviceTokensTable.tokenId]
            val role = parseTokenRoleColumn(row[CloudDeviceTokensTable.role])
            val boundEnv = row[CloudDeviceTokensTable.boundEnvironmentId]?.let(::EnvironmentId)
            val expiresAt = row[CloudDeviceTokensTable.expiresAt]
            val revokedAt = row[CloudDeviceTokensTable.revokedAt]
            if (expiresAt != null && expiresAt <= now) {
                return@transaction null
            }
            if (revokedAt != null) {
                return@transaction AuthenticatedTokenContext(
                    tokenId = tokenId,
                    role = role,
                    boundEnvironmentId = boundEnv,
                    revoked = true,
                )
            }
            if (shouldPersistTouch(lastTokenTouchEpochMs, tokenId, nowMs)) {
                CloudDeviceTokensTable.update({ CloudDeviceTokensTable.tokenId eq tokenId }) {
                    it[lastUsedAt] = now
                }
            }
            AuthenticatedTokenContext(
                tokenId = tokenId,
                role = role,
                boundEnvironmentId = boundEnv,
                revoked = false,
            )
        }
    }

    public fun upsertEnvironment(
        environmentId: EnvironmentId,
        displayName: String,
        osPlatform: OsPlatform,
        hostname: String,
        capabilities: EnvironmentCapabilities,
    ): PersistedEnvironmentRecord {
        val trimmedName = displayName.trim()
        val trimmedHost = hostname.trim()
        require(trimmedName.isNotEmpty()) { "Environment displayName must not be blank." }
        require(trimmedHost.isNotEmpty()) { "Environment hostname must not be blank." }
        val now = clock.now()
        val capabilitiesJson = EnvironmentControlJson.encodeToString(
            EnvironmentCapabilities.serializer(),
            capabilities,
        )
        val rawRow = database.transaction {
            CloudEnvironmentsTable.upsertReturning(
                CloudEnvironmentsTable.environmentId,
                returning = CloudEnvironmentsTable.columns,
                onUpdate = {
                    it[CloudEnvironmentsTable.displayName] = trimmedName
                    it[CloudEnvironmentsTable.osPlatform] = osPlatform.name
                    it[CloudEnvironmentsTable.hostname] = trimmedHost
                    it[CloudEnvironmentsTable.capabilitiesJson] = capabilitiesJson
                    it[CloudEnvironmentsTable.lastHeartbeatAt] = now
                },
            ) {
                it[CloudEnvironmentsTable.environmentId] = environmentId.value
                it[CloudEnvironmentsTable.displayName] = trimmedName
                it[CloudEnvironmentsTable.customDisplayName] = null
                it[CloudEnvironmentsTable.osPlatform] = osPlatform.name
                it[CloudEnvironmentsTable.hostname] = trimmedHost
                it[CloudEnvironmentsTable.capabilitiesJson] = capabilitiesJson
                it[CloudEnvironmentsTable.revokedAt] = null
                it[CloudEnvironmentsTable.lastHeartbeatAt] = now
                it[CloudEnvironmentsTable.createdAt] = now
            }.single().let(::rowToRawPersistedEnvironment)
        }
        return decodePersistedEnvironment(rawRow)
    }

    public fun renameEnvironment(
        environmentId: EnvironmentId,
        displayName: String,
    ): PersistedEnvironmentRecord? {
        val trimmedName = displayName.trim()
        require(trimmedName.isNotEmpty()) { "Environment displayName must not be blank." }
        require(trimmedName.length <= 128) { "Environment displayName exceeds maximum length of 128: ${trimmedName.length}" }
        val updated = database.transaction {
            CloudEnvironmentsTable.update({
                (CloudEnvironmentsTable.environmentId eq environmentId.value) and
                    CloudEnvironmentsTable.revokedAt.isNull()
            }) {
                it[customDisplayName] = trimmedName
            }
        }
        if (updated == 0) return null
        return getEnvironment(environmentId)
    }

    public fun syncAutoDetectedShells(
        environmentId: EnvironmentId,
        discoveredShells: List<AutoDetectedShell>,
        hostDefaultShell: String?,
    ): EnvironmentShellCatalog =
        EnvironmentShellRepository(database, clock).syncAutoDetectedShellsBlocking(
            environmentId = environmentId,
            discoveredShells = discoveredShells,
            hostDefaultShell = hostDefaultShell,
        )

    public fun resolveShell(
        environmentId: EnvironmentId,
        requestedShell: String? = null,
    ): ResolvedShellSpec =
        EnvironmentShellRepository(database, clock).resolveShellBlocking(
            environmentId = environmentId,
            requestedShell = requestedShell,
        )

    public fun updateEnvironmentHeartbeat(
        environmentId: EnvironmentId,
        heartbeatAt: Instant? = null,
    ): Boolean {
        val ts = heartbeatAt ?: clock.now()
        return database.transaction {
            CloudEnvironmentsTable.update({
                CloudEnvironmentsTable.environmentId eq environmentId.value
            }) {
                it[lastHeartbeatAt] = ts
            } > 0
        }
    }

    public fun isEnvironmentRevoked(environmentId: EnvironmentId): Boolean = database.transaction {
        CloudEnvironmentsTable
            .select(CloudEnvironmentsTable.revokedAt)
            .where { CloudEnvironmentsTable.environmentId eq environmentId.value }
            .limit(1)
            .singleOrNull()
            ?.get(CloudEnvironmentsTable.revokedAt) != null
    }

    public fun listEnvironments(): List<PersistedEnvironmentRecord> {
        val rawRows = database.transaction {
            CloudEnvironmentsTable
                .selectAll()
                .orderBy(
                    CloudEnvironmentsTable.createdAt to SortOrder.ASC,
                    CloudEnvironmentsTable.environmentId to SortOrder.ASC,
                )
                .map(::rowToRawPersistedEnvironment)
        }
        return rawRows.map(::decodePersistedEnvironment)
    }

    public fun getEnvironment(environmentId: EnvironmentId): PersistedEnvironmentRecord? {
        val rawRow = database.transaction {
            CloudEnvironmentsTable
                .selectAll()
                .where { CloudEnvironmentsTable.environmentId eq environmentId.value }
                .limit(1)
                .singleOrNull()
                ?.let(::rowToRawPersistedEnvironment)
        }
        return rawRow?.let(::decodePersistedEnvironment)
    }

    internal suspend fun isMcpStdioEnvironmentAvailable(value: String): Boolean {
        val id = runCatching { EnvironmentId(value) }.getOrElse { return false }
        return kotlinx.coroutines.withContext(ioDispatcher) {
            getEnvironment(id)?.let { it.revokedAt == null } == true
        }
    }

    public fun createEnrolledEnvironmentTokens(
        environmentId: EnvironmentId,
        displayName: String,
    ): Pair<IssuedDeviceToken, IssuedDeviceToken> = database.transaction {
        val cleanName = displayName.trim().take(64).ifEmpty { environmentId.value.take(64) }
        val agentToken = insertToken(
            this,
            label = "env-$cleanName",
            role = TokenRole.EnvironmentAgent,
            boundEnvironmentId = environmentId,
        )
        val clientToken = insertToken(
            this,
            label = "env-client-$cleanName",
            role = TokenRole.FrontendClient,
            boundEnvironmentId = environmentId,
        )
        agentToken to clientToken
    }

    public fun revokeEnvironment(environmentId: EnvironmentId): Boolean =
        revokeEnvironmentAndCollectTokenIds(environmentId).first

    public fun revokeEnvironmentAndCollectTokenIds(environmentId: EnvironmentId): Pair<Boolean, List<String>> {
        val now = clock.now()
        return database.transaction {
            val envRow = CloudEnvironmentsTable
                .select(CloudEnvironmentsTable.revokedAt)
                .where { CloudEnvironmentsTable.environmentId eq environmentId.value }
                .limit(1)
                .singleOrNull()

            val activeBoundTokenIds = CloudDeviceTokensTable
                .select(CloudDeviceTokensTable.tokenId)
                .where {
                    (CloudDeviceTokensTable.boundEnvironmentId eq environmentId.value) and
                        CloudDeviceTokensTable.revokedAt.isNull()
                }
                .map { it[CloudDeviceTokensTable.tokenId] }

            val tokensRevoked = if (activeBoundTokenIds.isNotEmpty()) {
                CloudDeviceTokensTable.update({
                    (CloudDeviceTokensTable.boundEnvironmentId eq environmentId.value) and
                        CloudDeviceTokensTable.revokedAt.isNull()
                }) {
                    it[revokedAt] = now
                }
            } else {
                0
            }
            if (tokensRevoked > 0) {
                val boundTokensQuery = CloudDeviceTokensTable
                    .select(CloudDeviceTokensTable.tokenId)
                    .where { CloudDeviceTokensTable.boundEnvironmentId eq environmentId.value }
                CloudBrowserSessionsTable.update({
                    CloudBrowserSessionsTable.revokedAt.isNull() and
                        (CloudBrowserSessionsTable.tokenId inSubQuery boundTokensQuery)
                }) {
                    it[revokedAt] = now
                }
            }

            val envUpdated = when {
                envRow == null && tokensRevoked > 0 -> {
                    val emptyCapsJson = EnvironmentControlJson.encodeToString(
                        EnvironmentCapabilities.serializer(),
                        EnvironmentCapabilities(),
                    )
                    CloudEnvironmentsTable.insert {
                        it[CloudEnvironmentsTable.environmentId] = environmentId.value
                        it[displayName] = environmentId.value
                        it[osPlatform] = OsPlatform.Linux.name
                        it[hostname] = "revoked"
                        it[capabilitiesJson] = emptyCapsJson
                        it[revokedAt] = now
                        it[lastHeartbeatAt] = null
                        it[createdAt] = now
                    }
                    true
                }
                envRow != null && envRow[CloudEnvironmentsTable.revokedAt] == null -> {
                    CloudEnvironmentsTable.update({
                        (CloudEnvironmentsTable.environmentId eq environmentId.value) and
                            CloudEnvironmentsTable.revokedAt.isNull()
                    }) {
                        it[revokedAt] = now
                    } > 0
                }
                else -> false
            }

            (envUpdated || tokensRevoked > 0) to activeBoundTokenIds
        }
    }

    public fun createBrowserSession(tokenId: String, ttlSeconds: Long): String = database.transaction {
        insertBrowserSession(this, tokenId, BrowserAuthMethod.DeviceToken, ttlSeconds)
    }

    internal fun insertBrowserSession(
        transaction: JdbcTransaction,
        tokenId: String?,
        method: BrowserAuthMethod,
        ttlSeconds: Long,
    ): String = with(transaction) {
        require(ttlSeconds > 0L) { "Session TTL must be positive: $ttlSeconds" }
        require((tokenId != null) == (method == BrowserAuthMethod.DeviceToken))
        val now = clock.now()
        val expiresAt = now + ttlSeconds.seconds
        val sessionId = randomUrlSafeToken(32)
        val sessionIdHash = sha256Hex(sessionId)
        pruneExpiredRowsInTransaction(now)
        CloudBrowserSessionsTable.insert {
            it[CloudBrowserSessionsTable.sessionIdHash] = sessionIdHash
            it[CloudBrowserSessionsTable.tokenId] = tokenId
            it[CloudBrowserSessionsTable.authMethod] = method.wireName
            it[createdAt] = now
            it[CloudBrowserSessionsTable.expiresAt] = expiresAt
            it[CloudBrowserSessionsTable.lastSeenAt] = now
        }
        lastSessionTouchEpochMs[sessionIdHash] = now.toEpochMilliseconds()
        sessionId
    }

    internal fun verifyBrowserSession(sessionId: String): VerifiedBrowserSession? {
        if (sessionId.isBlank()) return null
        val candidateHash = sha256Hex(sessionId)
        val now = clock.now()
        val nowMs = now.toEpochMilliseconds()
        return database.transaction {
            if (shouldRunOpportunisticPrune(nowMs)) {
                pruneExpiredRowsInTransaction(now)
            }
            val row = CloudBrowserSessionsTable
                .leftJoin(CloudDeviceTokensTable, { tokenId }, { tokenId })
                .selectAll()
                .where { CloudBrowserSessionsTable.sessionIdHash eq candidateHash }
                .limit(1)
                .singleOrNull() ?: return@transaction null

            if (!constantTimeEquals(row[CloudBrowserSessionsTable.sessionIdHash], candidateHash)) {
                return@transaction null
            }
            val sessionExpiresAt = row[CloudBrowserSessionsTable.expiresAt]
            val sessionRevokedAt = row[CloudBrowserSessionsTable.revokedAt]
            if (sessionRevokedAt != null || sessionExpiresAt <= now) {
                return@transaction null
            }
            val method = BrowserAuthMethod.entries.firstOrNull { it.wireName == row[CloudBrowserSessionsTable.authMethod] }
                ?: return@transaction null
            val tokenId = row[CloudBrowserSessionsTable.tokenId]
            if ((tokenId != null) != (method == BrowserAuthMethod.DeviceToken)) return@transaction null
            val token = if (tokenId != null) {
                if (row.getOrNull(CloudDeviceTokensTable.tokenId) == null) return@transaction null
                rowToDeviceTokenRecord(row).also {
                    if (it.revokedAt != null || it.expiresAt?.let { expiry -> expiry <= now } == true ||
                        it.role != TokenRole.FrontendClient
                    ) return@transaction null
                }
            } else {
                null
            }
            if (shouldPersistTouch(lastSessionTouchEpochMs, candidateHash, nowMs)) {
                CloudBrowserSessionsTable.update({ CloudBrowserSessionsTable.sessionIdHash eq candidateHash }) {
                    it[lastSeenAt] = now
                }
            }
            if (tokenId != null && shouldPersistTouch(lastTokenTouchEpochMs, tokenId, nowMs)) {
                CloudDeviceTokensTable.update({ CloudDeviceTokensTable.tokenId eq tokenId }) {
                    it[lastUsedAt] = now
                }
            }
            VerifiedBrowserSession(method, token, sessionExpiresAt)
        }
    }

    public fun revokeBrowserSession(sessionId: String): Boolean {
        if (sessionId.isBlank()) return false
        val sessionHash = sha256Hex(sessionId)
        lastSessionTouchEpochMs.remove(sessionHash)
        val now = clock.now()
        return database.transaction {
            CloudBrowserSessionsTable.update({
                (CloudBrowserSessionsTable.sessionIdHash eq sessionHash) and
                    CloudBrowserSessionsTable.revokedAt.isNull()
            }) {
                it[revokedAt] = now
            } > 0
        }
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

private fun parseTokenRoleColumn(raw: String): TokenRole =
    TokenRole.entries.firstOrNull { it.name.equals(raw.trim(), ignoreCase = true) }
        ?: error("Unknown token role in cloud_device_tokens: '$raw'")

private fun parseOsPlatformColumn(raw: String): OsPlatform =
    OsPlatform.entries.firstOrNull { it.name.equals(raw.trim(), ignoreCase = true) }
        ?: error("Unknown os_platform in cloud_environments: '$raw'")

private fun rowToDeviceTokenRecord(row: ResultRow): DeviceTokenRecord = DeviceTokenRecord(
    tokenId = row[CloudDeviceTokensTable.tokenId],
    label = row[CloudDeviceTokensTable.label],
    role = parseTokenRoleColumn(row[CloudDeviceTokensTable.role]),
    boundEnvironmentId = row[CloudDeviceTokensTable.boundEnvironmentId]?.let(::EnvironmentId),
    createdAt = row[CloudDeviceTokensTable.createdAt],
    expiresAt = row[CloudDeviceTokensTable.expiresAt],
    revokedAt = row[CloudDeviceTokensTable.revokedAt],
    lastUsedAt = row[CloudDeviceTokensTable.lastUsedAt],
)

private data class RawPersistedEnvironmentRow(
    val environmentId: String,
    val displayName: String,
    val osPlatform: String,
    val hostname: String,
    val capabilitiesJson: String,
    val revokedAt: Instant?,
    val lastHeartbeatAt: Instant?,
    val createdAt: Instant,
)

private fun rowToRawPersistedEnvironment(row: ResultRow): RawPersistedEnvironmentRow = RawPersistedEnvironmentRow(
    environmentId = row[CloudEnvironmentsTable.environmentId],
    displayName = row[CloudEnvironmentsTable.customDisplayName]?.trim()?.takeIf { it.isNotEmpty() }
        ?: row[CloudEnvironmentsTable.displayName],
    osPlatform = row[CloudEnvironmentsTable.osPlatform],
    hostname = row[CloudEnvironmentsTable.hostname],
    capabilitiesJson = row[CloudEnvironmentsTable.capabilitiesJson],
    revokedAt = row[CloudEnvironmentsTable.revokedAt],
    lastHeartbeatAt = row[CloudEnvironmentsTable.lastHeartbeatAt],
    createdAt = row[CloudEnvironmentsTable.createdAt],
)

private val LenientCapabilitiesJson = kotlinx.serialization.json.Json {
    ignoreUnknownKeys = true
}

private fun decodePersistedEnvironment(row: RawPersistedEnvironmentRow): PersistedEnvironmentRecord = PersistedEnvironmentRecord(
    environmentId = EnvironmentId(row.environmentId),
    displayName = row.displayName,
    osPlatform = parseOsPlatformColumn(row.osPlatform),
    hostname = row.hostname,
    capabilities = LenientCapabilitiesJson.decodeFromString(
        EnvironmentCapabilities.serializer(),
        row.capabilitiesJson,
    ),
    revokedAt = row.revokedAt,
    lastHeartbeatAt = row.lastHeartbeatAt,
    createdAt = row.createdAt,
)

private fun quotePgIdentifier(identifier: String): String {
    require(identifier.isNotBlank() && '\u0000' !in identifier) {
        "Invalid PostgreSQL identifier: '$identifier'"
    }
    return "\"" + identifier.replace("\"", "\"\"") + "\""
}

internal fun sha256Hex(input: String): String {
    val digest = MessageDigest.getInstance("SHA-256").digest(input.toByteArray(Charsets.UTF_8))
    return HexFormatter.formatHex(digest)
}

internal fun constantTimeEquals(a: String, b: String): Boolean =
    MessageDigest.isEqual(a.toByteArray(Charsets.UTF_8), b.toByteArray(Charsets.UTF_8))

internal fun randomUrlSafeToken(byteCount: Int): String {
    val bytes = ByteArray(byteCount)
    TokenRandom.nextBytes(bytes)
    return UrlSafeBase64.encodeToString(bytes)
}

private fun randomHex(byteCount: Int): String {
    val bytes = ByteArray(byteCount)
    TokenRandom.nextBytes(bytes)
    return HexFormatter.formatHex(bytes)
}
