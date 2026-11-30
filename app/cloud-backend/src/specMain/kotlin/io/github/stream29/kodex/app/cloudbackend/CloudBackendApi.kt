@file:OptIn(kotlin.time.ExperimentalTime::class)
@file:Suppress("EXPECT_ACTUAL_CLASSIFIERS_ARE_IN_BETA_WARNING")

package io.github.stream29.kodex.app.cloudbackend

import io.github.stream29.kodex.agentsession.contract.KodexAgentDependencies
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.postgres.DefaultSessionEnvironmentId
import io.github.stream29.kodex.agentstorage.postgres.PostgresDatabase
import io.github.stream29.kodex.agentturn.contract.TurnStore
import io.github.stream29.kodex.agentturn.core.TurnAgentSnapshot
import io.github.stream29.kodex.env.protocol.AuthenticatedTokenContext
import io.github.stream29.kodex.env.protocol.BackendInstanceId
import io.github.stream29.kodex.env.protocol.EnvironmentCapabilities
import io.github.stream29.kodex.env.protocol.EnvironmentId
import io.github.stream29.kodex.env.protocol.OsPlatform
import io.github.stream29.kodex.env.protocol.TokenRole
import io.github.stream29.kodex.rpc.models.OAuthTarget
import io.github.stream29.kodex.rpc.server.BackendPersistence
import io.github.stream29.kodex.rpc.server.BackendServices
import io.github.stream29.kodex.utils.mq.MqBroker
import io.github.stream29.kodex.utils.oauthloopback.OAuthLoopbackListener
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.IO
import kotlin.time.Clock
import kotlin.time.Duration
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Instant

/**
 * Idempotently ensures `cloud_backend_metadata`, `cloud_environments`, `cloud_device_tokens`,
 * and `cloud_browser_sessions` tables (including role/environment columns) exist in PostgreSQL.
 */
public expect fun ensureCloudAuthSchema(database: PostgresDatabase): Unit

/**
 * Ensures both the Kodex PostgreSQL storage schema (initializing on a fresh empty database or
 * verifying an existing schema) and the cloud auth tables exist.
 */
public expect fun ensureKodexCloudPostgresSchema(database: PostgresDatabase): Unit

/**
 * PostgreSQL-backed store for backend instance identity, role-scoped device tokens, browser
 * cookie sessions (SHA-256 hashes only), and registered execution environments.
 */
public expect class PostgresDeviceTokenStore(
    database: PostgresDatabase,
    clock: Clock = Clock.System,
) {
    /** Returns the immutable UUIDv4 [BackendInstanceId] persisted in `cloud_backend_metadata`. */
    public fun getBackendInstanceId(): BackendInstanceId

    public fun createToken(
        label: String,
        role: TokenRole = TokenRole.FrontendClient,
        boundEnvironmentId: EnvironmentId? = null,
        expiresAt: Instant? = null,
    ): IssuedDeviceToken

    public fun listTokens(): List<DeviceTokenRecord>
    public fun revokeToken(tokenId: String): Boolean
    public fun verifyDeviceToken(plaintextToken: String): DeviceTokenRecord?

    /**
     * Verifies [rawToken] and returns its role-scoped [AuthenticatedTokenContext].
     *
     * Returns `null` when unknown or expired; returns a context with `revoked = true` when the
     * token exists and has been revoked.
     */
    public fun verifyTokenContext(rawToken: String): AuthenticatedTokenContext?

    /**
     * Issues a short-lived [TokenRole.AgentCli] token bound to [environmentId] for injection into
     * remote Agent PTY environments.
     */
    public fun issueShortLivedAgentCliToken(
        agentId: AgentId,
        environmentId: EnvironmentId,
        ttl: Duration = 15.minutes,
    ): IssuedDeviceToken

    /** Inserts or updates environment registration metadata in `cloud_environments`. */
    public fun upsertEnvironment(
        environmentId: EnvironmentId,
        displayName: String,
        osPlatform: OsPlatform,
        hostname: String,
        capabilities: EnvironmentCapabilities,
    ): PersistedEnvironmentRecord

    /** Updates `last_heartbeat_at` for [environmentId] in `cloud_environments`. */
    public fun updateEnvironmentHeartbeat(
        environmentId: EnvironmentId,
        heartbeatAt: Instant? = null,
    ): Boolean

    /** Returns whether [environmentId] has been revoked in `cloud_environments`. */
    public fun isEnvironmentRevoked(environmentId: EnvironmentId): Boolean

    /** Lists all persisted execution environment records from `cloud_environments`. */
    public fun listEnvironments(): List<PersistedEnvironmentRecord>

    /** Loads a single persisted execution environment record, or `null` if unregistered. */
    public fun getEnvironment(environmentId: EnvironmentId): PersistedEnvironmentRecord?

    /**
     * Marks [environmentId] as revoked in `cloud_environments` and revokes all tokens bound to
     * [environmentId].
     */
    public fun revokeEnvironment(environmentId: EnvironmentId): Boolean

    public fun createBrowserSession(tokenId: String, ttlSeconds: Long): String
    public fun verifyBrowserSession(sessionId: String): DeviceTokenRecord?
    public fun revokeBrowserSession(sessionId: String): Boolean
}

/** Creates a PostgreSQL-backed [BackendPersistence] borrowing caller-owned [database] and [broker]. */
public expect suspend fun createPostgresBackendPersistence(
    owner: CoroutineScope,
    database: PostgresDatabase,
    dependencies: KodexAgentDependencies,
    broker: MqBroker,
    checkAdmission: () -> Unit = {},
    environmentId: String = DefaultSessionEnvironmentId,
    dispatcher: CoroutineDispatcher = Dispatchers.IO,
    environmentHub: EnvironmentConnectionHub? = null,
): BackendPersistence

/** Gateway abstraction for OpenAI Device Code Auth so production HTTP and test mocks share one contract. */
public interface OpenAiDeviceAuthGateway {
    public suspend fun startDeviceAuth(): OpenAiDeviceAuthStartResponse
    public suspend fun pollDeviceAuth(deviceAuthId: String, userCode: String? = null): OpenAiDeviceAuthPollResponse
}

/**
 * Coordinates cloud HTTPS OAuth callbacks (`/oauth/mcp/callback` and `/oauth/openai/callback`)
 * through the [OAuthLoopbackListener] contract with atomic single-use state admission.
 */
public expect class CloudOAuthCallbackHub() {
    public fun candidateRedirectUris(publicBaseUrl: String, target: OAuthTarget): List<String>

    public fun openListener(
        scope: CoroutineScope,
        target: OAuthTarget,
        candidates: List<String>,
    ): OAuthLoopbackListener

    public suspend fun handleCallback(
        path: String,
        query: Map<String, List<String>>,
        rawQuery: String,
    ): Boolean
}

/**
 * Performs a pure-read inspection of [agentId] directly against PostgreSQL without opening or
 * loading a resident session into memory. Returns `null` if [agentId] does not exist.
 */
public expect suspend fun inspectPostgresAgentSnapshot(
    database: PostgresDatabase,
    agentId: AgentId,
    dispatcher: CoroutineDispatcher = Dispatchers.IO,
): TurnAgentSnapshot?

/**
 * Starts the Ktor Netty Cloud Backend server serving static pre-compressed Wasm assets,
 * health/readiness probes, role-scoped device-token / cookie authentication, same-origin kRPC
 * WebSocket (`/rpc/v1`), Environment Agent execution control WebSocket (`/agent/v1/connect`),
 * environment management APIs, and Cloud OAuth endpoints, and stops it cleanly when [block] completes.
 */
public expect suspend fun <R> withCloudBackendServer(
    config: CloudBackendServerConfig,
    database: PostgresDatabase,
    tokenStore: PostgresDeviceTokenStore,
    services: BackendServices,
    oauthCallbackHub: CloudOAuthCallbackHub,
    checkRedisReady: suspend () -> Boolean,
    checkRabbitMqReady: suspend () -> Boolean,
    openAiDeviceAuthGateway: OpenAiDeviceAuthGateway? = null,
    environmentHub: EnvironmentConnectionHub? = null,
    turnStore: TurnStore? = null,
    mqBroker: MqBroker? = null,
    enableTurnWakeupWorker: Boolean = true,
    enableTurnWatchdog: Boolean = true,
    block: suspend CoroutineScope.(CloudBackendHandle) -> R,
): R
