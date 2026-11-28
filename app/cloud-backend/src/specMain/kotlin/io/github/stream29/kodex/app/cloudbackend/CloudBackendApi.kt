@file:OptIn(kotlin.time.ExperimentalTime::class)
@file:Suppress("EXPECT_ACTUAL_CLASSIFIERS_ARE_IN_BETA_WARNING")

package io.github.stream29.kodex.app.cloudbackend

import io.github.stream29.kodex.agentsession.contract.KodexAgentDependencies
import io.github.stream29.kodex.agentstorage.postgres.DefaultSessionEnvironmentId
import io.github.stream29.kodex.agentstorage.postgres.PostgresDatabase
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
import kotlin.time.Instant

/** Idempotently ensures `cloud_device_tokens` and `cloud_browser_sessions` tables exist in PostgreSQL. */
public expect fun ensureCloudAuthSchema(database: PostgresDatabase): Unit

/**
 * Ensures both the Kodex PostgreSQL storage schema (initializing on a fresh empty database or
 * verifying an existing schema) and the cloud auth tables exist.
 */
public expect fun ensureKodexCloudPostgresSchema(database: PostgresDatabase): Unit

/** PostgreSQL-backed store for device tokens and browser cookie sessions (SHA-256 hashes only). */
public expect class PostgresDeviceTokenStore(
    database: PostgresDatabase,
    clock: Clock = Clock.System,
) {
    public fun createToken(label: String, expiresAt: Instant? = null): IssuedDeviceToken
    public fun listTokens(): List<DeviceTokenRecord>
    public fun revokeToken(tokenId: String): Boolean
    public fun verifyDeviceToken(plaintextToken: String): DeviceTokenRecord?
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
 * Starts the Ktor Netty Cloud Backend server serving static pre-compressed Wasm assets,
 * health/readiness probes, device-token / cookie authentication, same-origin kRPC WebSocket
 * (`/rpc/v1`), and Cloud OAuth endpoints, and stops it cleanly when [block] completes.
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
    block: suspend CoroutineScope.(CloudBackendHandle) -> R,
): R
