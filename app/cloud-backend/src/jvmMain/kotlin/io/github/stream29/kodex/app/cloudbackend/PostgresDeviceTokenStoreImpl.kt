@file:OptIn(kotlin.time.ExperimentalTime::class)
@file:Suppress("EXPECT_ACTUAL_CLASSIFIERS_ARE_IN_BETA_WARNING")

package io.github.stream29.kodex.app.cloudbackend

import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.postgres.PostgresDatabase
import io.github.stream29.kodex.agentstorage.postgres.initializeKodexPostgresSchema
import io.github.stream29.kodex.agentstorage.postgres.requireKodexPostgresSchema
import io.github.stream29.kodex.env.protocol.AuthenticatedTokenContext
import io.github.stream29.kodex.env.protocol.BackendInstanceId
import io.github.stream29.kodex.env.protocol.EnvironmentCapabilities
import io.github.stream29.kodex.env.protocol.EnvironmentControlJson
import io.github.stream29.kodex.env.protocol.EnvironmentId
import io.github.stream29.kodex.env.protocol.OsPlatform
import io.github.stream29.kodex.env.protocol.TokenRole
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

private val KodexCoreTables: Set<String> = setOf(
    "agents",
    "agent_commits",
    "session_catalog_view",
    "session_groups",
    "schedules",
)

public actual fun ensureCloudAuthSchema(database: PostgresDatabase) {
    val initialBackendInstanceId = UUID.randomUUID().toString()
    val now = Clock.System.now()
    database.transaction { tx ->
        tx.execute(
            """
            CREATE TABLE IF NOT EXISTS cloud_backend_metadata (
                singleton_key INTEGER PRIMARY KEY CHECK (singleton_key = 1),
                backend_instance_id TEXT NOT NULL,
                created_at TIMESTAMPTZ NOT NULL
            )
            """.trimIndent(),
        )
        tx.execute(
            """
            INSERT INTO cloud_backend_metadata (singleton_key, backend_instance_id, created_at)
            VALUES (1, ?, ?)
            ON CONFLICT (singleton_key) DO NOTHING
            """.trimIndent(),
            listOf(initialBackendInstanceId, now),
        )
        tx.execute(
            """
            CREATE TABLE IF NOT EXISTS cloud_environments (
                environment_id TEXT PRIMARY KEY,
                display_name TEXT NOT NULL,
                os_platform TEXT NOT NULL,
                hostname TEXT NOT NULL,
                capabilities_json TEXT NOT NULL,
                revoked_at TIMESTAMPTZ,
                last_heartbeat_at TIMESTAMPTZ,
                created_at TIMESTAMPTZ NOT NULL
            )
            """.trimIndent(),
        )
        tx.execute(
            """
            CREATE TABLE IF NOT EXISTS cloud_device_tokens (
                token_id TEXT PRIMARY KEY,
                label TEXT NOT NULL,
                token_hash TEXT NOT NULL UNIQUE,
                role TEXT NOT NULL DEFAULT 'FrontendClient',
                bound_environment_id TEXT,
                created_at TIMESTAMPTZ NOT NULL,
                expires_at TIMESTAMPTZ,
                revoked_at TIMESTAMPTZ,
                last_used_at TIMESTAMPTZ
            )
            """.trimIndent(),
        )
        tx.execute(
            "ALTER TABLE cloud_device_tokens ADD COLUMN IF NOT EXISTS role TEXT NOT NULL DEFAULT 'FrontendClient'",
        )
        tx.execute(
            "ALTER TABLE cloud_device_tokens ADD COLUMN IF NOT EXISTS bound_environment_id TEXT",
        )
        tx.execute(
            "CREATE INDEX IF NOT EXISTS idx_cloud_device_tokens_bound_env ON cloud_device_tokens(bound_environment_id)",
        )
        tx.execute(
            """
            CREATE TABLE IF NOT EXISTS cloud_browser_sessions (
                session_id_hash TEXT PRIMARY KEY,
                token_id TEXT NOT NULL REFERENCES cloud_device_tokens(token_id) ON DELETE CASCADE,
                created_at TIMESTAMPTZ NOT NULL,
                expires_at TIMESTAMPTZ NOT NULL,
                revoked_at TIMESTAMPTZ
            )
            """.trimIndent(),
        )
        tx.execute(
            "CREATE INDEX IF NOT EXISTS idx_cloud_browser_sessions_token_id ON cloud_browser_sessions(token_id)",
        )
    }
}

public actual fun ensureKodexCloudPostgresSchema(database: PostgresDatabase) {
    val existingTables = database.withConnection { conn ->
        conn.query(
            """
            SELECT table_name
            FROM information_schema.tables
            WHERE table_schema = ? AND table_type = 'BASE TABLE'
            """.trimIndent(),
            listOf(database.config.schema),
        ).mapNotNull { it.firstOrNull() as? String }.toSet()
    }
    if (existingTables.none { it in KodexCoreTables }) {
        initializeKodexPostgresSchema(database)
    }
    requireKodexPostgresSchema(database)
    ensureCloudAuthSchema(database)
}

public actual class PostgresDeviceTokenStore actual constructor(
    private val database: PostgresDatabase,
    private val clock: Clock,
) {
    public actual fun getBackendInstanceId(): BackendInstanceId = database.withConnection { conn ->
        val raw = conn.query(
            "SELECT backend_instance_id FROM cloud_backend_metadata WHERE singleton_key = 1 LIMIT 1",
        ).singleOrNull()?.firstOrNull() as? String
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
        database.transaction { tx ->
            tx.execute(
                """
                INSERT INTO cloud_device_tokens (
                    token_id, label, token_hash, role, bound_environment_id, created_at, expires_at
                ) VALUES (?, ?, ?, ?, ?, ?, ?)
                """.trimIndent(),
                listOf(tokenId, trimmedLabel, tokenHash, role.name, boundEnvironmentId?.value, now, expiresAt),
            )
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

    public actual fun listTokens(): List<DeviceTokenRecord> = database.withConnection { conn ->
        conn.query(
            """
            SELECT token_id, label, role, bound_environment_id, created_at, expires_at, revoked_at, last_used_at
            FROM cloud_device_tokens
            ORDER BY created_at DESC, token_id ASC
            """.trimIndent(),
        ).map { row ->
            DeviceTokenRecord(
                tokenId = row[0] as String,
                label = row[1] as String,
                role = parseTokenRoleColumn(row[2] as String),
                boundEnvironmentId = (row[3] as String?)?.let(::EnvironmentId),
                createdAt = row[4] as Instant,
                expiresAt = row[5] as Instant?,
                revokedAt = row[6] as Instant?,
                lastUsedAt = row[7] as Instant?,
            )
        }
    }

    public actual fun revokeToken(tokenId: String): Boolean {
        val trimmedId = tokenId.trim()
        if (trimmedId.isEmpty()) return false
        val now = clock.now()
        return database.transaction { tx ->
            val updated = tx.execute(
                """
                UPDATE cloud_device_tokens
                SET revoked_at = ?
                WHERE token_id = ? AND revoked_at IS NULL
                """.trimIndent(),
                listOf(now, trimmedId),
            )
            if (updated > 0) {
                tx.execute(
                    """
                    UPDATE cloud_browser_sessions
                    SET revoked_at = ?
                    WHERE token_id = ? AND revoked_at IS NULL
                    """.trimIndent(),
                    listOf(now, trimmedId),
                )
            }
            updated > 0
        }
    }

    public actual fun verifyDeviceToken(plaintextToken: String): DeviceTokenRecord? {
        if (plaintextToken.isBlank()) return null
        val candidateHash = sha256Hex(plaintextToken)
        val now = clock.now()
        return database.transaction { tx ->
            val row = tx.query(
                """
                SELECT token_id, label, token_hash, role, bound_environment_id,
                       created_at, expires_at, revoked_at, last_used_at
                FROM cloud_device_tokens
                WHERE token_hash = ?
                LIMIT 1
                """.trimIndent(),
                listOf(candidateHash),
            ).singleOrNull() ?: return@transaction null

            val storedHash = row[2] as String
            if (!constantTimeEquals(storedHash, candidateHash)) {
                return@transaction null
            }
            val expiresAt = row[6] as Instant?
            val revokedAt = row[7] as Instant?
            if (revokedAt != null) return@transaction null
            if (expiresAt != null && expiresAt <= now) return@transaction null

            val tokenId = row[0] as String
            tx.execute(
                "UPDATE cloud_device_tokens SET last_used_at = ? WHERE token_id = ?",
                listOf(now, tokenId),
            )
            DeviceTokenRecord(
                tokenId = tokenId,
                label = row[1] as String,
                role = parseTokenRoleColumn(row[3] as String),
                boundEnvironmentId = (row[4] as String?)?.let(::EnvironmentId),
                createdAt = row[5] as Instant,
                expiresAt = expiresAt,
                revokedAt = null,
                lastUsedAt = now,
            )
        }
    }

    public actual fun verifyTokenContext(rawToken: String): AuthenticatedTokenContext? {
        if (rawToken.isBlank()) return null
        val candidateHash = sha256Hex(rawToken)
        val now = clock.now()
        return database.transaction { tx ->
            val row = tx.query(
                """
                SELECT token_id, token_hash, role, bound_environment_id, expires_at, revoked_at
                FROM cloud_device_tokens
                WHERE token_hash = ?
                LIMIT 1
                """.trimIndent(),
                listOf(candidateHash),
            ).singleOrNull() ?: return@transaction null

            val storedHash = row[1] as String
            if (!constantTimeEquals(storedHash, candidateHash)) {
                return@transaction null
            }
            val tokenId = row[0] as String
            val role = parseTokenRoleColumn(row[2] as String)
            val boundEnv = (row[3] as String?)?.let(::EnvironmentId)
            val expiresAt = row[4] as Instant?
            val revokedAt = row[5] as Instant?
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
            tx.execute(
                "UPDATE cloud_device_tokens SET last_used_at = ? WHERE token_id = ?",
                listOf(now, tokenId),
            )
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
        return database.transaction { tx ->
            tx.execute(
                """
                INSERT INTO cloud_environments (
                    environment_id, display_name, os_platform, hostname, capabilities_json,
                    revoked_at, last_heartbeat_at, created_at
                ) VALUES (?, ?, ?, ?, ?, NULL, ?, ?)
                ON CONFLICT (environment_id) DO UPDATE SET
                    display_name = EXCLUDED.display_name,
                    os_platform = EXCLUDED.os_platform,
                    hostname = EXCLUDED.hostname,
                    capabilities_json = EXCLUDED.capabilities_json,
                    last_heartbeat_at = EXCLUDED.last_heartbeat_at
                """.trimIndent(),
                listOf(
                    environmentId.value,
                    trimmedName,
                    osPlatform.name,
                    trimmedHost,
                    capabilitiesJson,
                    now,
                    now,
                ),
            )
            val row = tx.query(
                """
                SELECT environment_id, display_name, os_platform, hostname, capabilities_json,
                       revoked_at, last_heartbeat_at, created_at
                FROM cloud_environments
                WHERE environment_id = ?
                LIMIT 1
                """.trimIndent(),
                listOf(environmentId.value),
            ).single()
            rowToPersistedEnvironment(row)
        }
    }

    public actual fun updateEnvironmentHeartbeat(
        environmentId: EnvironmentId,
        heartbeatAt: Instant?,
    ): Boolean {
        val ts = heartbeatAt ?: clock.now()
        return database.transaction { tx ->
            tx.execute(
                "UPDATE cloud_environments SET last_heartbeat_at = ? WHERE environment_id = ?",
                listOf(ts, environmentId.value),
            ) > 0
        }
    }

    public actual fun isEnvironmentRevoked(environmentId: EnvironmentId): Boolean = database.withConnection { conn ->
        val row = conn.query(
            "SELECT revoked_at FROM cloud_environments WHERE environment_id = ? LIMIT 1",
            listOf(environmentId.value),
        ).singleOrNull() ?: return@withConnection false
        row[0] != null
    }

    public actual fun listEnvironments(): List<PersistedEnvironmentRecord> = database.withConnection { conn ->
        conn.query(
            """
            SELECT environment_id, display_name, os_platform, hostname, capabilities_json,
                   revoked_at, last_heartbeat_at, created_at
            FROM cloud_environments
            ORDER BY created_at ASC, environment_id ASC
            """.trimIndent(),
        ).map(::rowToPersistedEnvironment)
    }

    public actual fun getEnvironment(environmentId: EnvironmentId): PersistedEnvironmentRecord? =
        database.withConnection { conn ->
            conn.query(
                """
                SELECT environment_id, display_name, os_platform, hostname, capabilities_json,
                       revoked_at, last_heartbeat_at, created_at
                FROM cloud_environments
                WHERE environment_id = ?
                LIMIT 1
                """.trimIndent(),
                listOf(environmentId.value),
            ).singleOrNull()?.let(::rowToPersistedEnvironment)
        }

    public actual fun revokeEnvironment(environmentId: EnvironmentId): Boolean {
        val now = clock.now()
        return database.transaction { tx ->
            val envRow = tx.query(
                "SELECT revoked_at FROM cloud_environments WHERE environment_id = ? LIMIT 1",
                listOf(environmentId.value),
            ).singleOrNull()

            val tokensRevoked = tx.execute(
                """
                UPDATE cloud_device_tokens
                SET revoked_at = ?
                WHERE bound_environment_id = ? AND revoked_at IS NULL
                """.trimIndent(),
                listOf(now, environmentId.value),
            )
            if (tokensRevoked > 0) {
                tx.execute(
                    """
                    UPDATE cloud_browser_sessions
                    SET revoked_at = ?
                    WHERE revoked_at IS NULL
                      AND token_id IN (
                          SELECT token_id FROM cloud_device_tokens WHERE bound_environment_id = ?
                      )
                    """.trimIndent(),
                    listOf(now, environmentId.value),
                )
            }

            val envUpdated = when {
                envRow == null && tokensRevoked > 0 -> {
                    val emptyCapsJson = EnvironmentControlJson.encodeToString(
                        EnvironmentCapabilities.serializer(),
                        EnvironmentCapabilities(capabilities = emptySet()),
                    )
                    tx.execute(
                        """
                        INSERT INTO cloud_environments (
                            environment_id, display_name, os_platform, hostname, capabilities_json,
                            revoked_at, last_heartbeat_at, created_at
                        ) VALUES (?, ?, ?, ?, ?, ?, NULL, ?)
                        """.trimIndent(),
                        listOf(
                            environmentId.value,
                            environmentId.value,
                            OsPlatform.Linux.name,
                            "revoked",
                            emptyCapsJson,
                            now,
                            now,
                        ),
                    ) > 0
                }
                envRow != null && envRow[0] == null -> {
                    tx.execute(
                        "UPDATE cloud_environments SET revoked_at = ? WHERE environment_id = ? AND revoked_at IS NULL",
                        listOf(now, environmentId.value),
                    ) > 0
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
        database.transaction { tx ->
            tx.execute(
                """
                INSERT INTO cloud_browser_sessions (session_id_hash, token_id, created_at, expires_at)
                VALUES (?, ?, ?, ?)
                """.trimIndent(),
                listOf(sessionIdHash, tokenId, now, expiresAt),
            )
        }
        return sessionId
    }

    public actual fun verifyBrowserSession(sessionId: String): DeviceTokenRecord? {
        if (sessionId.isBlank()) return null
        val candidateHash = sha256Hex(sessionId)
        val now = clock.now()
        return database.withConnection { conn ->
            val row = conn.query(
                """
                SELECT s.session_id_hash, s.expires_at, s.revoked_at,
                       t.token_id, t.label, t.role, t.bound_environment_id,
                       t.created_at, t.expires_at, t.revoked_at, t.last_used_at
                FROM cloud_browser_sessions AS s
                JOIN cloud_device_tokens AS t ON t.token_id = s.token_id
                WHERE s.session_id_hash = ?
                LIMIT 1
                """.trimIndent(),
                listOf(candidateHash),
            ).singleOrNull() ?: return@withConnection null

            val storedHash = row[0] as String
            if (!constantTimeEquals(storedHash, candidateHash)) {
                return@withConnection null
            }
            val sessionExpiresAt = row[1] as Instant
            val sessionRevokedAt = row[2] as Instant?
            if (sessionRevokedAt != null || sessionExpiresAt <= now) {
                return@withConnection null
            }
            val tokenExpiresAt = row[8] as Instant?
            val tokenRevokedAt = row[9] as Instant?
            if (tokenRevokedAt != null || (tokenExpiresAt != null && tokenExpiresAt <= now)) {
                return@withConnection null
            }
            DeviceTokenRecord(
                tokenId = row[3] as String,
                label = row[4] as String,
                role = parseTokenRoleColumn(row[5] as String),
                boundEnvironmentId = (row[6] as String?)?.let(::EnvironmentId),
                createdAt = row[7] as Instant,
                expiresAt = tokenExpiresAt,
                revokedAt = null,
                lastUsedAt = row[10] as Instant?,
            )
        }
    }

    public actual fun revokeBrowserSession(sessionId: String): Boolean {
        if (sessionId.isBlank()) return false
        val sessionHash = sha256Hex(sessionId)
        val now = clock.now()
        return database.transaction { tx ->
            tx.execute(
                """
                UPDATE cloud_browser_sessions
                SET revoked_at = ?
                WHERE session_id_hash = ? AND revoked_at IS NULL
                """.trimIndent(),
                listOf(now, sessionHash),
            ) > 0
        }
    }
}

private fun parseTokenRoleColumn(raw: String): TokenRole =
    TokenRole.entries.firstOrNull { it.name.equals(raw.trim(), ignoreCase = true) }
        ?: error("Unknown token role in cloud_device_tokens: '$raw'")

private fun parseOsPlatformColumn(raw: String): OsPlatform =
    OsPlatform.entries.firstOrNull { it.name.equals(raw.trim(), ignoreCase = true) }
        ?: error("Unknown os_platform in cloud_environments: '$raw'")

private fun rowToPersistedEnvironment(row: List<Any?>): PersistedEnvironmentRecord = PersistedEnvironmentRecord(
    environmentId = EnvironmentId(row[0] as String),
    displayName = row[1] as String,
    osPlatform = parseOsPlatformColumn(row[2] as String),
    hostname = row[3] as String,
    capabilities = EnvironmentControlJson.decodeFromString(
        EnvironmentCapabilities.serializer(),
        row[4] as String,
    ),
    revokedAt = row[5] as Instant?,
    lastHeartbeatAt = row[6] as Instant?,
    createdAt = row[7] as Instant,
)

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
