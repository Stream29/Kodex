package io.github.stream29.kodex.app.cloudbackend

import io.github.stream29.kodex.agentstorage.postgres.PostgresCredentials
import de.infix.testBalloon.framework.core.TestCompartment
import de.infix.testBalloon.framework.core.TestConfig
import de.infix.testBalloon.framework.core.aroundEachTest
import de.infix.testBalloon.framework.core.invocation
import de.infix.testBalloon.framework.core.testScope
import io.github.stream29.kodex.agentstorage.postgres.PostgresDatabase
import io.github.stream29.kodex.agentstorage.postgres.PostgresPoolConfig
import io.github.stream29.kodex.agentstorage.postgres.ensureKodexPostgresSchema
import io.github.stream29.kodex.agentstorage.postgres.grantReadOnlySqlRole
import io.github.stream29.kodex.openai.OpenAiAuthorizationCodeExchange
import io.github.stream29.kodex.openai.OpenAiLoginAuthorization
import io.github.stream29.kodex.openai.OpenAiLoginResult
import io.github.stream29.kodex.openai.OpenAiSubscriptionTokenRefresh
import io.github.stream29.kodex.openai.OpenAiSubscriptionTokens
import io.github.stream29.kodex.openai.client.contract.OpenAiLoginClient
import io.github.stream29.kodex.rpc.client.http.OAuthAttemptBusiness
import io.github.stream29.kodex.rpc.models.AttemptRef
import io.github.stream29.kodex.rpc.models.OAuthTarget
import io.github.stream29.kodex.utils.redis.RedisConnectionConfig
import io.github.stream29.kodex.utils.redis.SharedRedisClient
import io.github.stream29.kodex.utils.redis.awaitRedisCancellable
import io.ktor.client.HttpClient
import io.ktor.client.engine.cio.CIO
import io.ktor.client.plugins.websocket.WebSockets
import io.lettuce.core.ScanArgs
import io.lettuce.core.ScanCursor
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import java.io.ByteArrayInputStream
import java.io.File
import java.nio.file.Files
import java.security.KeyStore
import java.security.cert.CertificateFactory
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger
import javax.net.ssl.SSLContext
import javax.net.ssl.TrustManagerFactory
import javax.net.ssl.X509TrustManager
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext

internal const val CloudStorageSlotsProperty: String = "kodex.cloud.slots"
internal const val MaxCloudStorageSlots: Int = 4
internal const val SubscriptionMuxRedisRootForTest: String = "kodex:sse-mux:v1"
internal const val EnvironmentConnectRedisRootForTest: String = "kodex:env-connect"

internal fun resolveCloudStorageSlots(raw: String? = System.getProperty(CloudStorageSlotsProperty)): Int {
    val trimmed = raw?.trim()?.takeIf(String::isNotEmpty) ?: return 1
    val parsed = trimmed.toIntOrNull()
        ?: error("Invalid -D$CloudStorageSlotsProperty='$trimmed': expected an integer in 1..$MaxCloudStorageSlots.")
    require(parsed in 1..MaxCloudStorageSlots) {
        "Invalid -D$CloudStorageSlotsProperty=$parsed: allowed range is 1..$MaxCloudStorageSlots."
    }
    return parsed
}

internal val CloudStorageSlots: Int = resolveCloudStorageSlots()
private val CloudStorageDispatchSemaphore: Semaphore = Semaphore(CloudStorageSlots)
private val CloudStorageSemaphore: Semaphore = Semaphore(CloudStorageSlots)

/**
 * Real-time TestBalloon compartment for isolated cloud storage suites.
 *
 * Unlike `TestCompartment.Concurrent` (which keeps virtual-time `testScope` enabled and launches
 * every test's `withTimeout` clock simultaneously at t=0), this compartment disables virtual-time
 * `testScope`, runs sequentially when `CloudStorageSlots == 1`, and gates concurrent test entry
 * through [CloudStorageDispatchSemaphore] BEFORE each test body starts its own `withTimeout` clock.
 */
internal val CloudStorageConcurrentCompartment: TestCompartment by lazy {
    TestCompartment(
        name = "CloudStorageConcurrent",
        testConfig = TestConfig
            .invocation(
                if (CloudStorageSlots <= 1) TestConfig.Invocation.Sequential
                else TestConfig.Invocation.Concurrent,
            )
            .testScope(isEnabled = false)
            .aroundEachTest { elementAction ->
                CloudStorageDispatchSemaphore.withPermit {
                    elementAction()
                }
            },
    )
}
private val ActiveCloudStorageSlots = AtomicInteger(0)
private val PeakCloudStorageSlots = AtomicInteger(0)

internal fun cloudStorageActiveSlots(): Int = ActiveCloudStorageSlots.get()
internal fun cloudStoragePeakSlots(): Int = PeakCloudStorageSlots.get()

private class HeldCloudStoragePermit(val owner: String) : AbstractCoroutineContextElement(Key) {
    companion object Key : CoroutineContext.Key<HeldCloudStoragePermit>
}

internal suspend fun <T> withCloudStorageSlot(
    owner: String,
    semaphore: Semaphore = CloudStorageSemaphore,
    block: suspend () -> T,
): T {
    val existing = currentCoroutineContext()[HeldCloudStoragePermit]
    check(existing == null) {
        "Re-entrant cloud storage slot acquisition is forbidden (already held by '${existing?.owner}', attempted by '$owner'). " +
            "Pass already-acquired database, Redis, or lease resources into nested helpers instead."
    }
    return semaphore.withPermit {
        val active = ActiveCloudStorageSlots.incrementAndGet()
        PeakCloudStorageSlots.accumulateAndGet(active, ::maxOf)
        try {
            withContext(HeldCloudStoragePermit(owner)) {
                block()
            }
        } finally {
            ActiveCloudStorageSlots.decrementAndGet()
        }
    }
}

private suspend fun <T> withCleanupPreservingPrimary(
    cleanupContext: CoroutineContext = NonCancellable,
    cleanup: suspend () -> Unit,
    block: suspend () -> T,
): T {
    var primaryFailure: Throwable? = null
    return try {
        block()
    } catch (failure: Throwable) {
        primaryFailure = failure
        throw failure
    } finally {
        try {
            withContext(cleanupContext) {
                cleanup()
            }
        } catch (cleanupFailure: Throwable) {
            if (primaryFailure == null) {
                throw cleanupFailure
            }
            primaryFailure.addSuppressed(cleanupFailure)
        }
    }
}

private fun sanitizeTestIdentifier(raw: String, maxLength: Int = 20): String {
    val cleaned = raw.lowercase().replace(Regex("[^a-z0-9_]"), "_").trim('_')
    val nonEmpty = cleaned.ifEmpty { "cloud" }
    val prefixed = if (nonEmpty.first().isLetter()) nonEmpty else "t_$nonEmpty"
    return prefixed.take(maxLength)
}

internal fun freshIsolatedSchemaName(prefix: String = "cloud_test"): String {
    val safePrefix = sanitizeTestIdentifier(prefix, maxLength = 22).let { candidate ->
        if (candidate.startsWith("pg_")) "t_$candidate" else candidate
    }
    return "${safePrefix}_${UUID.randomUUID().toString().replace("-", "")}"
}

private fun validateSchemaIdentifier(schema: String) {
    require(schema.matches(Regex("[A-Za-z_][A-Za-z0-9_]{0,62}"))) {
        "Invalid PostgreSQL schema identifier: '$schema'."
    }
    require(!schema.equals("public", ignoreCase = true)) {
        "Isolated test schemas must never target 'public'."
    }
    require(!schema.startsWith("pg_", ignoreCase = true)) {
        "Isolated test schemas must not start with PostgreSQL reserved prefix 'pg_': '$schema'."
    }
}

/**
 * Dual-namespace Redis isolation lease covering both [turnKeyPrefix] (turns, controls, wakeups,
 * streaming, terminals) and [commandAdmissionNamespace] (admission, IP limits, subscription mux
 * and enrollment). AgentCli, environment routing, ACP and byte streams can use either lease root.
 */
internal data class CloudRedisNamespaces(
    val leaseId: String,
    val turnKeyPrefix: String,
    val wakeupStreamKey: String,
    val wakeupConsumerGroup: String,
    val streamingKeyPrefix: String,
    val terminalKeyPrefix: String,
    val commandAdmissionNamespace: String,
) {
    init {
        val normalizedTurn = turnKeyPrefix.trimEnd(':')
        require(normalizedTurn.matches(Regex("kodex:test:[A-Za-z0-9_-]+:turn"))) {
            "Redis cleanup requires a literal, isolated test turn prefix."
        }
        require(normalizedTurn != CloudBackendServerConfig.DefaultTurnKeyPrefix) {
            "Isolated cloud tests must never use default turnKeyPrefix '${CloudBackendServerConfig.DefaultTurnKeyPrefix}'."
        }
        require(commandAdmissionNamespace.matches(Regex("[A-Za-z0-9_-]{1,31}_[a-f0-9]{32}"))) {
            "Invalid commandAdmissionNamespace: '$commandAdmissionNamespace'."
        }
        require(commandAdmissionNamespace != "default") {
            "Isolated cloud tests must never use default commandAdmissionNamespace 'default'."
        }
        val commandPrefix = "$CommandAdmissionRedisRoot:$commandAdmissionNamespace"
        require(
            normalizedTurn != commandPrefix &&
                !commandPrefix.startsWith("$normalizedTurn:") &&
                !normalizedTurn.startsWith("$commandPrefix:"),
        ) {
            "Redis turnKeyPrefix ('$turnKeyPrefix') and commandAdmissionNamespace ('$commandAdmissionNamespace') must not overlap."
        }
        require(wakeupStreamKey.isNotBlank() && wakeupConsumerGroup.isNotBlank()) {
            "wakeupStreamKey and wakeupConsumerGroup must not be blank."
        }
    }

    fun cleanupKeyPatterns(): List<String> {
        val turnRoot = turnKeyPrefix.trimEnd(':')
        return listOf(
            "$turnRoot:*",
            "$commandAdmissionNamespace:*",
            "$CommandAdmissionRedisRoot:$commandAdmissionNamespace:*",
            "$SubscriptionMuxRedisRootForTest:$commandAdmissionNamespace:*",
            "$EnvironmentConnectRedisRootForTest:$commandAdmissionNamespace:*",
        )
    }

    fun serverConfig(
        host: String = "127.0.0.1",
        port: Int = 0,
        tls: CloudTlsConfig? = null,
        trustedProxies: List<String> = emptyList(),
        insecureHttp: Boolean = tls == null && trustedProxies.isEmpty(),
        publicBaseUrl: String? = null,
        staticDir: String? = null,
        cliAssetsDir: String? = null,
        cliReleaseBaseUrl: String? = null,
        sessionTtlSeconds: Long = CloudBackendServerConfig.DefaultBrowserSessionTtlSeconds,
        environmentHub: EnvironmentHubConfig = EnvironmentHubConfig(),
        turnLeaseTtlMs: Long = CloudBackendServerConfig.DefaultTurnLeaseTtlMs,
        turnClaimTtlMs: Long = CloudBackendServerConfig.DefaultTurnClaimTtlMs,
        turnWatchdogIntervalMs: Long = CloudBackendServerConfig.DefaultTurnWatchdogIntervalMs,
        turnWakeupPrefetch: Int = CloudBackendServerConfig.DefaultTurnWakeupPrefetch,
        authReverifyIntervalMs: Long = CloudBackendServerConfig.DefaultAuthReverifyIntervalMs,
        injectKodexSystemPrompt: Boolean = true,
        sseMaxPerCredential: Int = CloudBackendServerConfig.DefaultSseMaxPerCredential,
        sseMaxPerInstance: Int = CloudBackendServerConfig.DefaultSseMaxPerInstance,
    ): CloudBackendServerConfig = CloudBackendServerConfig(
        host = host,
        port = port,
        tls = tls,
        trustedProxies = trustedProxies,
        insecureHttp = insecureHttp,
        publicBaseUrl = publicBaseUrl,
        staticDir = staticDir,
        cliAssetsDir = cliAssetsDir,
        cliReleaseBaseUrl = cliReleaseBaseUrl,
        sessionTtlSeconds = sessionTtlSeconds,
        environmentHub = environmentHub,
        turnKeyPrefix = turnKeyPrefix,
        turnLeaseTtlMs = turnLeaseTtlMs,
        turnClaimTtlMs = turnClaimTtlMs,
        turnWatchdogIntervalMs = turnWatchdogIntervalMs,
        turnWakeupPrefetch = turnWakeupPrefetch,
        authReverifyIntervalMs = authReverifyIntervalMs,
        commandAdmissionNamespace = commandAdmissionNamespace,
        injectKodexSystemPrompt = injectKodexSystemPrompt,
        sseMaxPerCredential = sseMaxPerCredential,
        sseMaxPerInstance = sseMaxPerInstance,
    )

    companion object {
        fun fresh(prefix: String = "cloud"): CloudRedisNamespaces {
            val safePrefix = sanitizeTestIdentifier(prefix, maxLength = 20)
            val token = UUID.randomUUID().toString().replace("-", "")
            val leaseId = "${safePrefix}_$token"
            val turnPrefix = "kodex:test:$leaseId:turn"
            return CloudRedisNamespaces(
                leaseId = leaseId,
                turnKeyPrefix = turnPrefix,
                wakeupStreamKey = "$turnPrefix:wakeups",
                wakeupConsumerGroup = "kodex-workers-$leaseId",
                streamingKeyPrefix = "$turnPrefix:streaming",
                terminalKeyPrefix = "$turnPrefix:env-terminal",
                commandAdmissionNamespace = leaseId,
            )
        }
    }
}

private object ActiveRedisNamespaceLeases {
    private val activeTurnPrefixes = ConcurrentHashMap.newKeySet<String>()
    private val activeAdmissionNamespaces = ConcurrentHashMap.newKeySet<String>()

    fun acquire(namespaces: CloudRedisNamespaces) {
        val normalizedTurn = namespaces.turnKeyPrefix.trimEnd(':')
        check(activeTurnPrefixes.add(normalizedTurn)) {
            "Concurrent Redis turnKeyPrefix collision detected: '$normalizedTurn' is already leased by another active test."
        }
        if (!activeAdmissionNamespaces.add(namespaces.commandAdmissionNamespace)) {
            activeTurnPrefixes.remove(normalizedTurn)
            error(
                "Concurrent Redis commandAdmissionNamespace collision detected: " +
                    "'${namespaces.commandAdmissionNamespace}' is already leased by another active test.",
            )
        }
    }

    fun release(namespaces: CloudRedisNamespaces) {
        activeTurnPrefixes.remove(namespaces.turnKeyPrefix.trimEnd(':'))
        activeAdmissionNamespaces.remove(namespaces.commandAdmissionNamespace)
    }
}

internal suspend fun cleanupRedisKeys(
    redis: SharedRedisClient,
    patterns: Iterable<String>,
    batchSize: Long = 200L,
): Long {
    return scanRedisKeys(redis, patterns, batchSize, unlink = true)
}

internal suspend fun countRedisKeys(
    redis: SharedRedisClient,
    patterns: Iterable<String>,
    batchSize: Long = 200L,
): Long {
    return scanRedisKeys(redis, patterns, batchSize, unlink = false)
}

private suspend fun scanRedisKeys(
    redis: SharedRedisClient,
    patterns: Iterable<String>,
    batchSize: Long,
    unlink: Boolean,
): Long {
    val commands = redis.connectStrings().async()
    var count = 0L
    for (pattern in patterns.distinct()) {
        var cursor: ScanCursor = ScanCursor.INITIAL
        while (!cursor.isFinished) {
            val page = commands.scan(cursor, ScanArgs.Builder.matches(pattern).limit(batchSize)).awaitRedisCancellable()
            count += if (unlink && page.keys.isNotEmpty()) {
                commands.unlink(*page.keys.toTypedArray()).awaitRedisCancellable()
            } else {
                page.keys.size.toLong()
            }
            cursor = page
        }
    }
    return count
}

/**
 * Suite-owned PostgreSQL admin pool targeting `public` strictly for `CREATE SCHEMA` / `DROP SCHEMA`.
 * Always bound to a suite-level `testFixture { openCloudPostgresAdminPool() } closeWith { closeAsync() }`.
 */
internal class CloudPostgresAdminPool(
    val postgres: CloudTestPostgres,
    private val adminDatabase: PostgresDatabase,
) : AutoCloseable {
    val poolName: String get() = adminDatabase.config.appPool.poolName

    suspend fun createSchema(schema: String) = withContext(Dispatchers.IO) {
        validateSchemaIdentifier(schema)
        adminDatabase.transaction {
            exec("""CREATE SCHEMA "$schema"""")
        }
    }

    suspend fun dropSchema(schema: String) = withContext(Dispatchers.IO) {
        validateSchemaIdentifier(schema)
        adminDatabase.transaction {
            exec("""DROP SCHEMA IF EXISTS "$schema" CASCADE""")
        }
    }

    suspend fun schemaExists(schema: String): Boolean = withContext(Dispatchers.IO) {
        validateSchemaIdentifier(schema)
        adminDatabase.transaction {
            exec(
                """SELECT 1 FROM information_schema.schemata WHERE schema_name = '$schema'""",
            ) { rs -> rs.next() } ?: false
        }
    }

    suspend fun closeAsync() = withContext(NonCancellable + Dispatchers.IO) {
        close()
    }

    override fun close() {
        adminDatabase.close()
    }
}

internal suspend fun openCloudPostgresAdminPool(
    postgres: CloudTestPostgres = requireCloudTestPostgres(),
    maxPoolSize: Int = 2,
): CloudPostgresAdminPool = withContext(Dispatchers.IO) {
    val suffix = UUID.randomUUID().toString().replace("-", "").take(12)
    val adminConfig = postgres.config.copy(
        schema = "public",
        appPool = PostgresPoolConfig(
            poolName = "kodex-test-admin-$suffix",
            maximumPoolSize = maxPoolSize,
            minimumIdle = 0,
        ),
        readOnlyPool = PostgresPoolConfig(
            poolName = "kodex-test-admin-ro-$suffix",
            maximumPoolSize = 1,
            minimumIdle = 0,
        ),
    )
    CloudPostgresAdminPool(
        postgres = postgres,
        adminDatabase = PostgresDatabase.open(adminConfig, postgres.credentials),
    )
}

/**
 * Suite-owned [SharedRedisClient] container. Consumers borrow the underlying client exclusively
 * through [withBorrowedRedis], which fails loudly if any consumer closes the shared handle.
 */
internal class CloudSharedRedisFixture(
    val redisUri: String,
    private val client: SharedRedisClient,
) : AutoCloseable {
    val isClosed: Boolean get() = client.isClosed

    suspend fun <T> withBorrowedRedis(block: suspend (SharedRedisClient) -> T): T {
        check(!client.isClosed) { "Suite-owned SharedRedisClient is already closed before borrow." }
        return withCleanupPreservingPrimary(
            cleanup = {
                check(!client.isClosed) {
                    "Borrowed suite-owned SharedRedisClient was closed by a test consumer; " +
                        "consumers must never call .close() or .use {} on a borrowed SharedRedisClient."
                }
            },
            block = { block(client) },
        )
    }

    suspend fun closeAsync() = withContext(NonCancellable + Dispatchers.IO) {
        close()
    }

    override fun close() {
        client.close()
    }
}

internal suspend fun openCloudSharedRedis(
    redisUri: String = requireCloudTestRedis(),
): CloudSharedRedisFixture = withContext(Dispatchers.IO) {
    CloudSharedRedisFixture(
        redisUri = redisUri,
        client = SharedRedisClient.open(RedisConnectionConfig(uri = redisUri)),
    )
}

internal data class IsolatedCloudStorageLease(
    val schema: String,
    val database: PostgresDatabase,
    val redis: SharedRedisClient,
    val namespaces: CloudRedisNamespaces,
    val tempDir: File,
    val postgres: CloudTestPostgres,
    val redisUri: String,
) {
    val turnKeyPrefix: String get() = namespaces.turnKeyPrefix
    val wakeupStreamKey: String get() = namespaces.wakeupStreamKey
    val wakeupConsumerGroup: String get() = namespaces.wakeupConsumerGroup
    val streamingKeyPrefix: String get() = namespaces.streamingKeyPrefix
    val terminalKeyPrefix: String get() = namespaces.terminalKeyPrefix
    val commandAdmissionNamespace: String get() = namespaces.commandAdmissionNamespace

    fun agentCliRegistry(replicaId: String) = AgentCliCredentialRegistry(redis, commandAdmissionNamespace, replicaId)
}

internal suspend fun <T> withIsolatedPostgresSchemaOnHeldSlot(
    adminPool: CloudPostgresAdminPool? = null,
    postgres: CloudTestPostgres = adminPool?.postgres ?: requireCloudTestPostgres(),
    schemaPrefix: String = "cloud_test",
    enableReadOnlyPool: Boolean = false,
    maxAppPoolSize: Int = 4,
    maxReadOnlyPoolSize: Int = 2,
    initializeSchema: suspend (PostgresDatabase) -> Unit = {},
    block: suspend (PostgresDatabase, String) -> T,
): T {
    val activeAdmin = adminPool ?: openCloudPostgresAdminPool(postgres)
    return withCleanupPreservingPrimary(
        cleanupContext = NonCancellable + Dispatchers.IO,
        cleanup = { if (adminPool == null) activeAdmin.close() },
    ) {
        val schema = freshIsolatedSchemaName(schemaPrefix)
        activeAdmin.createSchema(schema)
        withCleanupPreservingPrimary(
            cleanupContext = NonCancellable + Dispatchers.IO,
            cleanup = { activeAdmin.dropSchema(schema) },
        ) {
            val isolatedConfig = postgres.config.copy(
                schema = schema,
                appPool = PostgresPoolConfig(
                    poolName = "kodex-test-app-$schema",
                    maximumPoolSize = maxAppPoolSize,
                    minimumIdle = 0,
                ),
                readOnlyPool = PostgresPoolConfig(
                    poolName = "kodex-test-ro-$schema",
                    maximumPoolSize = maxReadOnlyPoolSize,
                    minimumIdle = 0,
                ),
            )
            val database = withContext(Dispatchers.IO) {
                PostgresDatabase.open(
                    config = isolatedConfig,
                    appCredentials = postgres.credentials,
                    readOnlyCredentials = postgres.readOnlyCredentials.takeIf { enableReadOnlyPool },
                )
            }
            withCleanupPreservingPrimary(
                cleanupContext = NonCancellable + Dispatchers.IO,
                cleanup = { database.close() },
            ) {
                initializeSchema(database)
                block(database, schema)
            }
        }
    }
}

internal suspend fun <T> withIsolatedPostgresSchema(
    adminPool: CloudPostgresAdminPool? = null,
    postgres: CloudTestPostgres = adminPool?.postgres ?: requireCloudTestPostgres(),
    schemaPrefix: String = "cloud_test",
    enableReadOnlyPool: Boolean = false,
    maxAppPoolSize: Int = 4,
    maxReadOnlyPoolSize: Int = 2,
    semaphore: Semaphore = CloudStorageSemaphore,
    initializeSchema: suspend (PostgresDatabase) -> Unit = {},
    block: suspend (PostgresDatabase, String) -> T,
): T = withCloudStorageSlot("pg:$schemaPrefix", semaphore) {
    withIsolatedPostgresSchemaOnHeldSlot(
        adminPool = adminPool,
        postgres = postgres,
        schemaPrefix = schemaPrefix,
        enableReadOnlyPool = enableReadOnlyPool,
        maxAppPoolSize = maxAppPoolSize,
        maxReadOnlyPoolSize = maxReadOnlyPoolSize,
        initializeSchema = initializeSchema,
        block = block,
    )
}

internal suspend fun <T> withIsolatedCloudPostgresSchema(
    adminPool: CloudPostgresAdminPool? = null,
    postgres: CloudTestPostgres = adminPool?.postgres ?: requireCloudTestPostgres(),
    schemaPrefix: String = "cloud_pg",
    enableReadOnlyPool: Boolean = false,
    maxAppPoolSize: Int = 4,
    maxReadOnlyPoolSize: Int = 2,
    semaphore: Semaphore = CloudStorageSemaphore,
    block: suspend (PostgresDatabase, String) -> T,
): T = withIsolatedPostgresSchema(
    adminPool = adminPool,
    postgres = postgres,
    schemaPrefix = schemaPrefix,
    enableReadOnlyPool = enableReadOnlyPool,
    maxAppPoolSize = maxAppPoolSize,
    maxReadOnlyPoolSize = maxReadOnlyPoolSize,
    semaphore = semaphore,
    initializeSchema = { database ->
        withContext(Dispatchers.IO) {
            ensureKodexPostgresSchema(database)
            if (enableReadOnlyPool) {
                grantReadOnlySqlRole(database, postgres.roUser, enforceReadOnlyRole = false)
            }
        }
    },
    block = block,
)

/**
 * Async `Dispatchers.IO` auth schema fixture replacing the former blocking `openCloudAuthTestDatabase()`.
 * Uses an isolated UUID schema with a bounded `minimumIdle = 0` app pool and no read-only pool.
 */
internal suspend fun <T> withIsolatedAuthDatabase(
    adminPool: CloudPostgresAdminPool? = null,
    postgres: CloudTestPostgres = adminPool?.postgres ?: requireCloudTestPostgres(),
    semaphore: Semaphore = CloudStorageSemaphore,
    block: suspend (PostgresDatabase) -> T,
): T = withIsolatedPostgresSchema(
    adminPool = adminPool,
    postgres = postgres,
    schemaPrefix = "auth_test",
    enableReadOnlyPool = false,
    maxAppPoolSize = 4,
    semaphore = semaphore,
    initializeSchema = { database ->
        withContext(Dispatchers.IO) {
            ensureKodexPostgresSchema(database)
        }
    },
) { database, _ ->
    block(database)
}

internal suspend fun <T> withIsolatedRedisNamespacesOnHeldSlot(
    sharedRedis: CloudSharedRedisFixture? = null,
    redisUri: String = sharedRedis?.redisUri ?: requireCloudTestRedis(),
    prefix: String = "redis",
    dedicatedRedis: Boolean = sharedRedis == null,
    namespaces: CloudRedisNamespaces = CloudRedisNamespaces.fresh(prefix),
    block: suspend (SharedRedisClient, CloudRedisNamespaces) -> T,
): T {
    ActiveRedisNamespaceLeases.acquire(namespaces)
    return withCleanupPreservingPrimary(
        cleanup = { ActiveRedisNamespaceLeases.release(namespaces) },
    ) {
        if (!dedicatedRedis && sharedRedis != null) {
            sharedRedis.withBorrowedRedis { redis ->
                withCleanupPreservingPrimary(
                    cleanupContext = NonCancellable + Dispatchers.IO,
                    cleanup = {
                        if (!redis.isClosed) {
                            cleanupRedisKeys(redis, namespaces.cleanupKeyPatterns())
                        } else {
                            SharedRedisClient.open(RedisConnectionConfig(uri = sharedRedis.redisUri)).use { scrubber ->
                                cleanupRedisKeys(scrubber, namespaces.cleanupKeyPatterns())
                            }
                        }
                    },
                ) {
                    block(redis, namespaces)
                }
            }
        } else {
            val dedicated = withContext(Dispatchers.IO) {
                SharedRedisClient.open(RedisConnectionConfig(uri = redisUri))
            }
            withCleanupPreservingPrimary(
                cleanupContext = NonCancellable + Dispatchers.IO,
                cleanup = {
                    try {
                        if (!dedicated.isClosed) {
                            cleanupRedisKeys(dedicated, namespaces.cleanupKeyPatterns())
                        } else if (sharedRedis != null && !sharedRedis.isClosed) {
                            sharedRedis.withBorrowedRedis { borrowed ->
                                cleanupRedisKeys(borrowed, namespaces.cleanupKeyPatterns())
                            }
                        } else {
                            SharedRedisClient.open(RedisConnectionConfig(uri = redisUri)).use { scrubber ->
                                cleanupRedisKeys(scrubber, namespaces.cleanupKeyPatterns())
                            }
                        }
                    } finally {
                        dedicated.close()
                    }
                },
            ) {
                block(dedicated, namespaces)
            }
        }
    }
}

internal suspend fun <T> withIsolatedRedisNamespaces(
    sharedRedis: CloudSharedRedisFixture? = null,
    redisUri: String = sharedRedis?.redisUri ?: requireCloudTestRedis(),
    prefix: String = "redis",
    dedicatedRedis: Boolean = sharedRedis == null,
    namespaces: CloudRedisNamespaces = CloudRedisNamespaces.fresh(prefix),
    semaphore: Semaphore = CloudStorageSemaphore,
    block: suspend (SharedRedisClient, CloudRedisNamespaces) -> T,
): T = withCloudStorageSlot("redis:$prefix", semaphore) {
    withIsolatedRedisNamespacesOnHeldSlot(
        sharedRedis = sharedRedis,
        redisUri = redisUri,
        prefix = prefix,
        dedicatedRedis = dedicatedRedis,
        namespaces = namespaces,
        block = block,
    )
}

internal suspend fun <T> withIsolatedTempDir(
    prefix: String = "kodex-cloud-test-",
    block: suspend (File) -> T,
): T {
    val dir = withContext(Dispatchers.IO) {
        Files.createTempDirectory(prefix).toRealPath().toFile()
    }
    return withCleanupPreservingPrimary(
        cleanupContext = NonCancellable + Dispatchers.IO,
        cleanup = { dir.deleteRecursively() },
    ) {
        block(dir)
    }
}

/**
 * Single-permit isolated cloud storage lease combining:
 * 1) worker-level coroutine [Semaphore] permit (acquired once, non-reentrant),
 * 2) isolated temporary directory,
 * 3) isolated UUID PostgreSQL schema with bounded `minimumIdle = 0` app pool and optional RO pool,
 * 4) dual Redis namespaces (`turnKeyPrefix` + `commandAdmissionNamespace`) with active-lease
 *    collision enforcement and lease-scoped key scrubbing on teardown.
 */
internal suspend fun <T> withIsolatedCloudStorage(
    adminPool: CloudPostgresAdminPool? = null,
    sharedRedis: CloudSharedRedisFixture? = null,
    services: CloudTestServices? = null,
    prefix: String = "cloud",
    enableReadOnlyPool: Boolean = false,
    maxAppPoolSize: Int = 6,
    maxReadOnlyPoolSize: Int = 2,
    initializeCloudSchema: Boolean = true,
    dedicatedRedis: Boolean = sharedRedis == null,
    namespaces: CloudRedisNamespaces = CloudRedisNamespaces.fresh(prefix),
    tempDirPrefix: String = "kodex-$prefix-",
    semaphore: Semaphore = CloudStorageSemaphore,
    block: suspend (IsolatedCloudStorageLease) -> T,
): T {
    val postgres = adminPool?.postgres ?: services?.postgres ?: requireCloudTestPostgres()
    val redisUri = sharedRedis?.redisUri ?: services?.redisUri ?: requireCloudTestRedis()
    return withCloudStorageSlot("cloud:$prefix", semaphore) {
        withIsolatedTempDir(tempDirPrefix) { tempDir ->
            withIsolatedPostgresSchemaOnHeldSlot(
                adminPool = adminPool,
                postgres = postgres,
                schemaPrefix = prefix,
                enableReadOnlyPool = enableReadOnlyPool,
                maxAppPoolSize = maxAppPoolSize,
                maxReadOnlyPoolSize = maxReadOnlyPoolSize,
                initializeSchema = { database ->
                    if (initializeCloudSchema) {
                        withContext(Dispatchers.IO) {
                            ensureKodexPostgresSchema(database)
                            if (enableReadOnlyPool) {
                                grantReadOnlySqlRole(database, postgres.roUser, enforceReadOnlyRole = false)
                            }
                        }
                    }
                },
            ) { database, schema ->
                withIsolatedRedisNamespacesOnHeldSlot(
                    sharedRedis = sharedRedis,
                    redisUri = redisUri,
                    prefix = prefix,
                    dedicatedRedis = dedicatedRedis,
                    namespaces = namespaces,
                ) { redis, activeNamespaces ->
                    block(
                        IsolatedCloudStorageLease(
                            schema = schema,
                            database = database,
                            redis = redis,
                            namespaces = activeNamespaces,
                            tempDir = tempDir,
                            postgres = postgres,
                            redisUri = redisUri,
                        ),
                    )
                }
            }
        }
    }
}

internal suspend fun openBoundedReadOnlyCopy(
    database: PostgresDatabase,
    appCredentials: PostgresCredentials,
    readOnlyCredentials: PostgresCredentials = appCredentials,
): PostgresDatabase = withContext(Dispatchers.IO) {
    val suffix = "${database.config.schema}_${UUID.randomUUID().toString().replace("-", "").take(8)}"
    val bounded = database.config.copy(
        appPool = PostgresPoolConfig(
            poolName = "kodex-test-copy-app-$suffix",
            maximumPoolSize = 2,
            minimumIdle = 0,
        ),
        readOnlyPool = PostgresPoolConfig(
            poolName = "kodex-test-copy-ro-$suffix",
            maximumPoolSize = 2,
            minimumIdle = 0,
        ),
    )
    PostgresDatabase.open(bounded, appCredentials, readOnlyCredentials = readOnlyCredentials)
}

internal data class LoopbackTlsCert(
    val certFile: File,
    val keyFile: File,
    val tlsConfig: CloudTlsConfig,
)

internal fun generateLoopbackSelfSignedCert(certFile: File, keyFile: File) {
    runOpenSsl(
        "req", "-x509", "-newkey", "rsa:2048", "-nodes",
        "-keyout", keyFile.absolutePath,
        "-out", certFile.absolutePath,
        "-days", "1",
        "-subj", "/CN=127.0.0.1",
        "-addext", "subjectAltName=IP:127.0.0.1,DNS:localhost",
    )
}

internal suspend fun createLoopbackTlsCert(dir: File, name: String = "server"): LoopbackTlsCert =
    withContext(Dispatchers.IO) {
        val certFile = File(dir, "$name.crt")
        val keyFile = File(dir, "$name.key")
        generateLoopbackSelfSignedCert(certFile, keyFile)
        LoopbackTlsCert(
            certFile = certFile,
            keyFile = keyFile,
            tlsConfig = CloudTlsConfig(
                certificatePath = certFile.absolutePath,
                privateKeyPath = keyFile.absolutePath,
            ),
        )
    }

internal fun loadTrustingTrustManager(certFile: File): X509TrustManager {
    val cert = ByteArrayInputStream(certFile.readBytes()).use { stream ->
        CertificateFactory.getInstance("X.509").generateCertificate(stream)
    }
    val trustStore = KeyStore.getInstance(KeyStore.getDefaultType()).apply {
        load(null, null)
        setCertificateEntry("test-server", cert)
    }
    val tmf = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm()).apply {
        init(trustStore)
    }
    return tmf.trustManagers.filterIsInstance<X509TrustManager>().first()
}

internal fun loadTrustingSslContext(certFile: File): SSLContext =
    SSLContext.getInstance("TLS").apply {
        init(null, arrayOf(loadTrustingTrustManager(certFile)), null)
    }

internal fun newTrustingHttpsClient(certFile: File): HttpClient {
    val trustManager = loadTrustingTrustManager(certFile)
    return HttpClient(CIO) {
        followRedirects = false
        install(WebSockets)
        engine {
            https {
                this.trustManager = trustManager
            }
        }
    }
}

internal object StubOpenAiLoginClient : OpenAiLoginClient {
    override fun authorizationUrl(request: OpenAiLoginAuthorization): String = error("Unused in test")
    override suspend fun exchangeAuthorizationCode(
        request: OpenAiAuthorizationCodeExchange,
    ): OpenAiLoginResult<OpenAiSubscriptionTokens> = error("Unused in test")

    override suspend fun refreshSubscriptionTokens(
        refreshToken: String,
    ): OpenAiLoginResult<OpenAiSubscriptionTokenRefresh> = error("Unused in test")
}

internal object NoOpOAuthAttemptBusiness : OAuthAttemptBusiness {
    override suspend fun startOAuthAttempt(target: OAuthTarget) = error("Unused in test")
    override suspend fun getOAuthAttempt(ref: AttemptRef) = error("Unused in test")
    override fun observeOAuthAttempt(ref: AttemptRef) = error("Unused in test")
    override suspend fun releasePendingOAuthAttempt(ref: AttemptRef): Unit = error("Unused in test")
    override suspend fun cancelOAuthAttempt(ref: AttemptRef): Unit = error("Unused in test")
}
