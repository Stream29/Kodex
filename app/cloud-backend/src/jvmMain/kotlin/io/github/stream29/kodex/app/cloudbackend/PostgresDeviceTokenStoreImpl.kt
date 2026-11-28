@file:OptIn(kotlin.time.ExperimentalTime::class)
@file:Suppress("EXPECT_ACTUAL_CLASSIFIERS_ARE_IN_BETA_WARNING")

package io.github.stream29.kodex.app.cloudbackend

import io.github.stream29.kodex.agentstorage.postgres.PostgresDatabase
import io.github.stream29.kodex.agentstorage.postgres.initializeKodexPostgresSchema
import io.github.stream29.kodex.agentstorage.postgres.requireKodexPostgresSchema
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64
import java.util.HexFormat
import kotlin.time.Clock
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
    database.transaction { tx ->
        tx.execute(
            """
            CREATE TABLE IF NOT EXISTS cloud_device_tokens (
                token_id TEXT PRIMARY KEY,
                label TEXT NOT NULL,
                token_hash TEXT NOT NULL UNIQUE,
                created_at TIMESTAMPTZ NOT NULL,
                expires_at TIMESTAMPTZ,
                revoked_at TIMESTAMPTZ,
                last_used_at TIMESTAMPTZ
            )
            """.trimIndent(),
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
    public actual fun createToken(label: String, expiresAt: Instant?): IssuedDeviceToken {
        val trimmedLabel = label.trim()
        require(trimmedLabel.isNotEmpty()) { "Device token label must not be blank." }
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
                INSERT INTO cloud_device_tokens (token_id, label, token_hash, created_at, expires_at)
                VALUES (?, ?, ?, ?, ?)
                """.trimIndent(),
                listOf(tokenId, trimmedLabel, tokenHash, now, expiresAt),
            )
        }
        return IssuedDeviceToken(
            record = DeviceTokenRecord(
                tokenId = tokenId,
                label = trimmedLabel,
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
            SELECT token_id, label, created_at, expires_at, revoked_at, last_used_at
            FROM cloud_device_tokens
            ORDER BY created_at DESC, token_id ASC
            """.trimIndent(),
        ).map { row ->
            DeviceTokenRecord(
                tokenId = row[0] as String,
                label = row[1] as String,
                createdAt = row[2] as Instant,
                expiresAt = row[3] as Instant?,
                revokedAt = row[4] as Instant?,
                lastUsedAt = row[5] as Instant?,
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
                SELECT token_id, label, token_hash, created_at, expires_at, revoked_at, last_used_at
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
            val expiresAt = row[4] as Instant?
            val revokedAt = row[5] as Instant?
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
                createdAt = row[3] as Instant,
                expiresAt = expiresAt,
                revokedAt = null,
                lastUsedAt = now,
            )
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
                       t.token_id, t.label, t.created_at, t.expires_at, t.revoked_at, t.last_used_at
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
            val tokenExpiresAt = row[6] as Instant?
            val tokenRevokedAt = row[7] as Instant?
            if (tokenRevokedAt != null || (tokenExpiresAt != null && tokenExpiresAt <= now)) {
                return@withConnection null
            }
            DeviceTokenRecord(
                tokenId = row[3] as String,
                label = row[4] as String,
                createdAt = row[5] as Instant,
                expiresAt = tokenExpiresAt,
                revokedAt = null,
                lastUsedAt = row[8] as Instant?,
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
