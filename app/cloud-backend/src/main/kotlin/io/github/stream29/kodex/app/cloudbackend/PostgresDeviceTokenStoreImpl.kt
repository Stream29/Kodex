@file:OptIn(kotlin.time.ExperimentalTime::class)

package io.github.stream29.kodex.app.cloudbackend

import io.github.stream29.kodex.environment.host.PersistedEnvironmentRecord
import io.github.stream29.kodex.agentstorage.postgres.PostgresDatabase
import io.github.stream29.kodex.auth.BrowserAuthMethod
import io.github.stream29.kodex.auth.VerifiedBrowserSession
import io.github.stream29.kodex.auth.verifyBrowserSession
import io.github.stream29.kodex.auth.verifyDeviceToken
import io.github.stream29.kodex.backend.http.DeviceTokenRecord
import io.github.stream29.kodex.backend.http.IssuedDeviceToken
import io.github.stream29.kodex.env.protocol.BackendInstanceId
import io.github.stream29.kodex.env.protocol.EnvironmentId
import io.github.stream29.kodex.env.protocol.OsPlatform
import io.github.stream29.kodex.env.protocol.TokenRole
import io.github.stream29.kodex.rpc.models.EnvironmentShellCatalog
import io.github.stream29.kodex.utils.shellclient.AutoDetectedShell
import kotlin.time.Clock
import kotlin.time.Instant
import kotlinx.coroutines.CoroutineDispatcher
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.jdbc.JdbcTransaction
import org.jetbrains.exposed.v1.jdbc.select

internal const val DefaultTokenTouchMinIntervalMillis: Long = 60_000L

/** Shared entry point for cloud authentication and execution environment operations. */
public class PostgresDeviceTokenStore(
    private val database: PostgresDatabase,
    private val clock: Clock = Clock.System,
    touchMinIntervalMillis: Long = DefaultTokenTouchMinIntervalMillis,
    private val onRevoked: () -> Unit = {},
) {
    internal val tokens = CloudAuthTokenStore(database, clock, touchMinIntervalMillis, onRevoked)
    internal val environments = CloudEnvironmentRepository(database, clock)
    private val shells = EnvironmentShellRepository(database, clock)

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
    ): IssuedDeviceToken = tokens.insertToken(transaction, label, role, boundEnvironmentId, expiresAt)

    public fun listTokens(): List<DeviceTokenRecord> = tokens.listTokens()
    public fun isTokenActive(tokenId: String, now: Instant = clock.now()): Boolean = tokens.isTokenActive(tokenId, now)
    public fun revokeToken(tokenId: String): Boolean = tokens.revokeToken(tokenId)
    public fun verifyDeviceToken(plaintextToken: String): DeviceTokenRecord? = tokens.verifyDeviceToken(plaintextToken)

    public fun createBrowserSession(tokenId: String, ttlSeconds: Long): String = database.transaction {
        insertBrowserSession(this, tokenId, BrowserAuthMethod.DeviceToken, ttlSeconds)
    }

    internal fun insertBrowserSession(
        transaction: JdbcTransaction,
        tokenId: String?,
        method: BrowserAuthMethod,
        ttlSeconds: Long,
    ): String = tokens.insertBrowserSession(transaction, tokenId, method, ttlSeconds)

    internal fun verifyBrowserSession(sessionId: String): VerifiedBrowserSession? = tokens.verifyBrowserSession(sessionId)
    public fun revokeBrowserSession(sessionId: String): Boolean = tokens.revokeBrowserSession(sessionId)
    public fun pruneExpiredBrowserSessions(now: Instant = clock.now()): Int = tokens.pruneExpiredBrowserSessions(now)
    internal suspend fun runExpiryCleanup() = tokens.runExpiryCleanup()

    public fun upsertEnvironment(
        environmentId: EnvironmentId,
        displayName: String,
        osPlatform: OsPlatform,
        hostname: String,
    ): PersistedEnvironmentRecord = environments.upsertEnvironment(environmentId, displayName, osPlatform, hostname)

    public fun renameEnvironment(environmentId: EnvironmentId, displayName: String): PersistedEnvironmentRecord? =
        environments.renameEnvironment(environmentId, displayName)

    public fun syncAutoDetectedShells(
        environmentId: EnvironmentId,
        discoveredShells: List<AutoDetectedShell>,
        hostDefaultShell: String?,
    ): EnvironmentShellCatalog = shells.syncAutoDetectedShellsBlocking(environmentId, discoveredShells, hostDefaultShell)

    public fun resolveShellLaunch(environmentId: EnvironmentId, requestedShell: String?, command: String): LoweredShellLaunch =
        shells.resolveShellLaunchBlocking(environmentId, requestedShell, command)

    public fun updateEnvironmentHeartbeat(environmentId: EnvironmentId, heartbeatAt: Instant? = null): Boolean =
        environments.updateEnvironmentHeartbeat(environmentId, heartbeatAt ?: clock.now())

    public fun isEnvironmentRevoked(environmentId: EnvironmentId): Boolean = environments.isEnvironmentRevoked(environmentId)
    public fun listEnvironments(): List<PersistedEnvironmentRecord> = environments.listEnvironments()
    public fun getEnvironment(environmentId: EnvironmentId): PersistedEnvironmentRecord? = environments.getEnvironment(environmentId)
    internal suspend fun isMcpStdioEnvironmentAvailable(value: String): Boolean = environments.isMcpStdioEnvironmentAvailable(value)

    public fun createEnrolledEnvironmentTokens(
        environmentId: EnvironmentId,
        displayName: String,
    ): Pair<IssuedDeviceToken, IssuedDeviceToken> = tokens.createEnrolledEnvironmentTokens(environmentId, displayName)

    public fun revokeEnvironment(environmentId: EnvironmentId): Boolean =
        revokeEnvironmentAndCollectTokenIds(environmentId).first

    public fun revokeEnvironmentAndCollectTokenIds(environmentId: EnvironmentId): Pair<Boolean, List<String>> =
        database.transaction {
            val now = clock.now()
            val updated = environments.revokeEnvironment(this, environmentId, now)
            val revoked = tokens.revokeBoundTokens(this, environmentId, now)
            (updated || revoked.isNotEmpty()) to revoked
        }.also { if (it.first) onRevoked() }
}
