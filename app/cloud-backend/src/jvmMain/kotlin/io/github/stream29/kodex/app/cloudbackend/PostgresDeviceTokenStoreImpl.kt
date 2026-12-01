@file:OptIn(kotlin.time.ExperimentalTime::class)
@file:Suppress("EXPECT_ACTUAL_CLASSIFIERS_ARE_IN_BETA_WARNING")

package io.github.stream29.kodex.app.cloudbackend

import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.postgres.PostgresDatabase
import io.github.stream29.kodex.agentstorage.postgres.ensureKodexPostgresSchema
import io.github.stream29.kodex.env.protocol.AuthenticatedTokenContext
import io.github.stream29.kodex.env.protocol.BackendInstanceId
import io.github.stream29.kodex.env.protocol.BuiltInLocalEnvironmentId
import io.github.stream29.kodex.env.protocol.BuiltInLocalEnvironmentIdValue
import io.github.stream29.kodex.env.protocol.EnvironmentCapabilities
import io.github.stream29.kodex.env.protocol.EnvironmentControlJson
import io.github.stream29.kodex.env.protocol.EnvironmentId
import io.github.stream29.kodex.env.protocol.OsPlatform
import io.github.stream29.kodex.env.protocol.TokenRole
import org.jetbrains.exposed.v1.core.ResultRow
import org.jetbrains.exposed.v1.core.SortOrder
import org.jetbrains.exposed.v1.core.VarCharColumnType
import org.jetbrains.exposed.v1.core.and
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.core.inSubQuery
import org.jetbrains.exposed.v1.core.innerJoin
import org.jetbrains.exposed.v1.core.isNull
import org.jetbrains.exposed.v1.jdbc.SchemaUtils
import org.jetbrains.exposed.v1.jdbc.exists
import org.jetbrains.exposed.v1.jdbc.insert
import org.jetbrains.exposed.v1.jdbc.insertIgnore
import org.jetbrains.exposed.v1.jdbc.select
import org.jetbrains.exposed.v1.jdbc.selectAll
import org.jetbrains.exposed.v1.jdbc.update
import org.jetbrains.exposed.v1.jdbc.upsertReturning
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64
import java.util.HexFormat
import java.util.UUID
import kotlin.time.Clock
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant

private val TokenRandom = SecureRandom()
private val HexFormatter: HexFormat = HexFormat.of()
private val UrlSafeBase64: Base64.Encoder = Base64.getUrlEncoder().withoutPadding()

public actual fun ensureCloudAuthSchema(database: PostgresDatabase) {
    val initialBackendInstanceId = UUID.randomUUID().toString()
    val now = Clock.System.now()
    val schema = database.config.schema
    val schemaIdent = quotePgIdentifier(schema)
    val tableList = CloudAuthTables.joinToString(", ") { "$schemaIdent.${quotePgIdentifier(it.tableName)}" }

    database.transaction {
        if (CloudDeviceTokensTable.exists()) {
            exec("ALTER TABLE cloud_device_tokens ADD COLUMN IF NOT EXISTS role TEXT NOT NULL DEFAULT 'FrontendClient'")
            exec("ALTER TABLE cloud_device_tokens ADD COLUMN IF NOT EXISTS bound_environment_id TEXT")
        }
        SchemaUtils.create(
            CloudBackendMetadataTable,
            CloudEnvironmentsTable,
            CloudDeviceTokensTable,
            CloudBrowserSessionsTable,
        )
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

public actual fun ensureKodexCloudPostgresSchema(database: PostgresDatabase) {
    ensureKodexPostgresSchema(database)
    ensureCloudAuthSchema(database)
}

public actual class PostgresDeviceTokenStore actual constructor(
    private val database: PostgresDatabase,
    private val clock: Clock,
) {
    public actual fun getBackendInstanceId(): BackendInstanceId = database.transaction {
        val raw = CloudBackendMetadataTable
            .select(CloudBackendMetadataTable.backendInstanceId)
            .where { CloudBackendMetadataTable.singletonKey eq 1 }
            .limit(1)
            .singleOrNull()
            ?.get(CloudBackendMetadataTable.backendInstanceId)
            ?: error("cloud_backend_metadata is not initialized; call ensureCloudAuthSchema(database) first.")
        BackendInstanceId(raw)
    }

    public actual fun createToken(
        label: String,
        role: TokenRole,
        boundEnvironmentId: EnvironmentId?,
        expiresAt: Instant?,
    ): IssuedDeviceToken {
        val trimmedLabel = label.trim()
        require(trimmedLabel.isNotEmpty()) { "Device token label must not be blank." }
        when (role) {
            TokenRole.EnvironmentAgent -> require(boundEnvironmentId != null) {
                "boundEnvironmentId is required when creating an EnvironmentAgent token."
            }
            TokenRole.FrontendClient -> require(boundEnvironmentId == null) {
                "boundEnvironmentId must be null when creating a FrontendClient token."
            }
            TokenRole.AgentCli -> Unit
        }
        val now = clock.now()
        if (expiresAt != null) {
            require(expiresAt > now) { "Device token expiration must be in the future." }
        }
        val tokenId = "tok_${randomHex(12)}"
        val plaintextToken = "kdx_${randomUrlSafeToken(32)}"
        val tokenHash = sha256Hex(plaintextToken)
        database.transaction {
            CloudDeviceTokensTable.insert {
                it[CloudDeviceTokensTable.tokenId] = tokenId
                it[CloudDeviceTokensTable.label] = trimmedLabel
                it[CloudDeviceTokensTable.tokenHash] = tokenHash
                it[CloudDeviceTokensTable.role] = role.name
                it[CloudDeviceTokensTable.boundEnvironmentId] = boundEnvironmentId?.value
                it[CloudDeviceTokensTable.createdAt] = now
                it[CloudDeviceTokensTable.expiresAt] = expiresAt
            }
        }
        return IssuedDeviceToken(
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

    public actual fun listTokens(): List<DeviceTokenRecord> = database.transaction {
        CloudDeviceTokensTable
            .selectAll()
            .orderBy(
                CloudDeviceTokensTable.createdAt to SortOrder.DESC,
                CloudDeviceTokensTable.tokenId to SortOrder.ASC,
            )
            .map(::rowToDeviceTokenRecord)
    }

    public actual fun revokeToken(tokenId: String): Boolean {
        val trimmedId = tokenId.trim()
        if (trimmedId.isEmpty()) return false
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

    public actual fun verifyDeviceToken(plaintextToken: String): DeviceTokenRecord? {
        if (plaintextToken.isBlank()) return null
        val candidateHash = sha256Hex(plaintextToken)
        val now = clock.now()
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
            CloudDeviceTokensTable.update({ CloudDeviceTokensTable.tokenId eq id }) {
                it[lastUsedAt] = now
            }
            rowToDeviceTokenRecord(row).copy(revokedAt = null, lastUsedAt = now)
        }
    }

    public actual fun verifyTokenContext(rawToken: String): AuthenticatedTokenContext? {
        if (rawToken.isBlank()) return null
        val candidateHash = sha256Hex(rawToken)
        val now = clock.now()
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
            CloudDeviceTokensTable.update({ CloudDeviceTokensTable.tokenId eq tokenId }) {
                it[lastUsedAt] = now
            }
            AuthenticatedTokenContext(
                tokenId = tokenId,
                role = role,
                boundEnvironmentId = boundEnv,
                revoked = false,
            )
        }
    }

    public actual fun issueShortLivedAgentCliToken(
        agentId: AgentId,
        environmentId: EnvironmentId,
        ttl: Duration,
    ): IssuedDeviceToken {
        require(ttl.isPositive()) { "AgentCli token TTL must be positive: $ttl" }
        val expiresAt = clock.now() + ttl
        return createToken(
            label = "agent-cli:${agentId.value}:${environmentId.value}",
            role = TokenRole.AgentCli,
            boundEnvironmentId = environmentId,
            expiresAt = expiresAt,
        )
    }

    public actual fun upsertEnvironment(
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
        return database.transaction {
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
                it[CloudEnvironmentsTable.osPlatform] = osPlatform.name
                it[CloudEnvironmentsTable.hostname] = trimmedHost
                it[CloudEnvironmentsTable.capabilitiesJson] = capabilitiesJson
                it[CloudEnvironmentsTable.revokedAt] = null
                it[CloudEnvironmentsTable.lastHeartbeatAt] = now
                it[CloudEnvironmentsTable.createdAt] = now
            }.single().let(::rowToPersistedEnvironment)
        }
    }

    public actual fun updateEnvironmentHeartbeat(
        environmentId: EnvironmentId,
        heartbeatAt: Instant?,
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

    public actual fun isEnvironmentRevoked(environmentId: EnvironmentId): Boolean = database.transaction {
        CloudEnvironmentsTable
            .select(CloudEnvironmentsTable.revokedAt)
            .where { CloudEnvironmentsTable.environmentId eq environmentId.value }
            .limit(1)
            .singleOrNull()
            ?.get(CloudEnvironmentsTable.revokedAt) != null
    }

    public actual fun listEnvironments(): List<PersistedEnvironmentRecord> = database.transaction {
        CloudEnvironmentsTable
            .selectAll()
            .orderBy(
                CloudEnvironmentsTable.createdAt to SortOrder.ASC,
                CloudEnvironmentsTable.environmentId to SortOrder.ASC,
            )
            .map(::rowToPersistedEnvironment)
    }

    public actual fun getEnvironment(environmentId: EnvironmentId): PersistedEnvironmentRecord? =
        database.transaction {
            CloudEnvironmentsTable
                .selectAll()
                .where { CloudEnvironmentsTable.environmentId eq environmentId.value }
                .limit(1)
                .singleOrNull()
                ?.let(::rowToPersistedEnvironment)
        }

    public actual fun revokeEnvironment(environmentId: EnvironmentId): Boolean {
        if (environmentId == BuiltInLocalEnvironmentId || environmentId.value.trim() == BuiltInLocalEnvironmentIdValue) {
            return false
        }
        val now = clock.now()
        return database.transaction {
            val envRow = CloudEnvironmentsTable
                .select(CloudEnvironmentsTable.revokedAt)
                .where { CloudEnvironmentsTable.environmentId eq environmentId.value }
                .limit(1)
                .singleOrNull()

            val tokensRevoked = CloudDeviceTokensTable.update({
                (CloudDeviceTokensTable.boundEnvironmentId eq environmentId.value) and
                    CloudDeviceTokensTable.revokedAt.isNull()
            }) {
                it[revokedAt] = now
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
                        EnvironmentCapabilities(capabilities = emptySet()),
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

            envUpdated || tokensRevoked > 0
        }
    }

    public actual fun createBrowserSession(tokenId: String, ttlSeconds: Long): String {
        require(ttlSeconds > 0L) { "Session TTL must be positive: $ttlSeconds" }
        val now = clock.now()
        val expiresAt = now + ttlSeconds.seconds
        val sessionId = randomUrlSafeToken(32)
        val sessionIdHash = sha256Hex(sessionId)
        database.transaction {
            CloudBrowserSessionsTable.insert {
                it[CloudBrowserSessionsTable.sessionIdHash] = sessionIdHash
                it[CloudBrowserSessionsTable.tokenId] = tokenId
                it[createdAt] = now
                it[CloudBrowserSessionsTable.expiresAt] = expiresAt
            }
        }
        return sessionId
    }

    public actual fun verifyBrowserSession(sessionId: String): DeviceTokenRecord? {
        if (sessionId.isBlank()) return null
        val candidateHash = sha256Hex(sessionId)
        val now = clock.now()
        return database.transaction {
            val row = CloudBrowserSessionsTable
                .innerJoin(CloudDeviceTokensTable, { tokenId }, { tokenId })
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
            val tokenExpiresAt = row[CloudDeviceTokensTable.expiresAt]
            val tokenRevokedAt = row[CloudDeviceTokensTable.revokedAt]
            if (tokenRevokedAt != null || (tokenExpiresAt != null && tokenExpiresAt <= now)) {
                return@transaction null
            }
            rowToDeviceTokenRecord(row).copy(revokedAt = null)
        }
    }

    public actual fun revokeBrowserSession(sessionId: String): Boolean {
        if (sessionId.isBlank()) return false
        val sessionHash = sha256Hex(sessionId)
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

private fun rowToPersistedEnvironment(row: ResultRow): PersistedEnvironmentRecord = PersistedEnvironmentRecord(
    environmentId = EnvironmentId(row[CloudEnvironmentsTable.environmentId]),
    displayName = row[CloudEnvironmentsTable.displayName],
    osPlatform = parseOsPlatformColumn(row[CloudEnvironmentsTable.osPlatform]),
    hostname = row[CloudEnvironmentsTable.hostname],
    capabilities = EnvironmentControlJson.decodeFromString(
        EnvironmentCapabilities.serializer(),
        row[CloudEnvironmentsTable.capabilitiesJson],
    ),
    revokedAt = row[CloudEnvironmentsTable.revokedAt],
    lastHeartbeatAt = row[CloudEnvironmentsTable.lastHeartbeatAt],
    createdAt = row[CloudEnvironmentsTable.createdAt],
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

private fun randomUrlSafeToken(byteCount: Int): String {
    val bytes = ByteArray(byteCount)
    TokenRandom.nextBytes(bytes)
    return UrlSafeBase64.encodeToString(bytes)
}

private fun randomHex(byteCount: Int): String {
    val bytes = ByteArray(byteCount)
    TokenRandom.nextBytes(bytes)
    return HexFormatter.formatHex(bytes)
}
