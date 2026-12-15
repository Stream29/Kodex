@file:OptIn(kotlin.time.ExperimentalTime::class)

package io.github.stream29.kodex.app.cloudbackend

import com.github.ajalt.clikt.core.CoreCliktCommand
import com.github.ajalt.clikt.core.Context
import com.github.ajalt.clikt.core.UsageError
import com.github.ajalt.clikt.core.context
import com.github.ajalt.clikt.core.main as cliktMain
import com.github.ajalt.clikt.core.subcommands
import com.github.ajalt.clikt.parameters.options.default
import com.github.ajalt.clikt.parameters.options.flag
import com.github.ajalt.clikt.parameters.options.option
import com.github.ajalt.clikt.parameters.options.required
import com.github.ajalt.clikt.parameters.options.split
import com.github.ajalt.clikt.parameters.types.int
import com.github.ajalt.clikt.parameters.types.long
import io.github.oshai.kotlinlogging.KotlinLogging
import io.github.stream29.kodex.agentstorage.postgres.PostgresConfig
import io.github.stream29.kodex.agentstorage.postgres.PostgresCredentials
import io.github.stream29.kodex.agentstorage.postgres.PostgresDatabase
import io.github.stream29.kodex.agentstorage.postgres.PostgresSslMode
import io.github.stream29.kodex.agentstorage.postgres.canGrantReadOnlySqlRole
import io.github.stream29.kodex.agentstorage.postgres.eventrouter.PostgresListenHub
import io.github.stream29.kodex.agentstorage.postgres.grantReadOnlySqlRole
import io.github.stream29.kodex.agentstorage.postgres.verifyReadOnlySqlRole
import io.github.stream29.kodex.agentturn.core.asTurnWakeupSource
import io.github.stream29.kodex.agentturn.redis.RedisTurnStore
import io.github.stream29.kodex.backend.http.businessProtocolVersion
import io.github.stream29.kodex.env.protocol.EnvironmentId
import io.github.stream29.kodex.env.protocol.TokenRole
import io.github.stream29.kodex.openai.client.OpenAiClient
import io.github.stream29.kodex.openai.client.OpenAiClientConfig
import io.github.stream29.kodex.openai.client.OpenAiTransportObserver
import io.github.stream29.kodex.openai.client.contract.OpenAiAuthStore
import io.github.stream29.kodex.openai.client.contract.OpenAiClient as ModelClient
import io.github.stream29.kodex.rpc.server.withBackendServicesWithPersistence
import io.github.stream29.kodex.rpc.server.StreamingContentReader
import io.github.stream29.kodex.agentruntime.contract.AcpBridgeRegistry
import io.github.stream29.kodex.utils.redis.RedisConnectionConfig
import io.github.stream29.kodex.utils.redis.RedisTlsConfig
import io.github.stream29.kodex.utils.redis.RedisTurnWakeups
import io.github.stream29.kodex.utils.redis.SharedRedisClient
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.runBlocking
import kotlinx.io.files.Path
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.io.File
import java.util.UUID
import java.util.concurrent.CountDownLatch
import kotlin.time.Clock
import kotlin.time.Duration.Companion.days

private val cliLogger by lazy { KotlinLogging.logger {} }

@OptIn(ExperimentalSerializationApi::class)
private val CliJson: Json = Json {
    prettyPrint = true
    encodeDefaults = true
    explicitNulls = false
}

/** CLI entrypoint for `kodex-cloud-backend` (`serve`, `user`, `token`, `env`). */
public fun main(args: Array<String>) {
    buildCloudBackendCli().cliktMain(args)
}

internal fun buildCloudBackendCli(serve: ServeCommand = ServeCommand()): CoreCliktCommand =
    KodexCloudBackendCommand().subcommands(
        serve,
        UserCommand().subcommands(UserInitCommand(), UserResetPasswordCommand()),
        TokenCommand().subcommands(
            TokenCreateCommand(),
            TokenListCommand(),
            TokenRevokeCommand(),
        ),
        EnvCommand().subcommands(
            EnvListCommand(),
            EnvRevokeCommand(),
        ),
    )

internal class KodexCloudBackendCommand : CoreCliktCommand(name = "kodex-cloud-backend") {
    init {
        context {
            readEnvvar = { name -> System.getenv(name) }
            echoMessage = { _, message, newline, err ->
                val stream = if (err) System.err else System.out
                if (newline) stream.println(message) else stream.print(message)
            }
            exitProcess = { status -> kotlin.system.exitProcess(status) }
        }
    }

    override val printHelpOnEmptyArgs: Boolean = true

    override fun help(context: Context): String =
        "Kodex Cloud JVM Backend (Ktor Jetty + Pre-compressed Wasm + PostgreSQL + Redis)."

    override fun run() = Unit
}

internal abstract class PostgresCliCommand(name: String) : CoreCliktCommand(name = name) {
    protected val pgHost: String by option("--pg-host", envvar = "KODEX_PG_HOST", help = "PostgreSQL host")
        .default("127.0.0.1")
    protected val pgPort: Int by option("--pg-port", envvar = "KODEX_PG_PORT", help = "PostgreSQL port")
        .int()
        .default(5432)
    protected val pgDatabase: String by option("--pg-database", envvar = "KODEX_PG_DATABASE", help = "PostgreSQL database name")
        .default("kodex")
    protected val pgSchema: String by option("--pg-schema", envvar = "KODEX_PG_SCHEMA", help = "PostgreSQL schema")
        .default("public")
    protected val pgUser: String by option("--pg-user", envvar = "KODEX_PG_USER", help = "PostgreSQL app role username")
        .default("kodex_app")
    protected val pgPassword: String by option("--pg-password", envvar = "KODEX_PG_PASSWORD", help = "PostgreSQL app role password")
        .default("")
    protected val pgRoUser: String? by option("--pg-ro-user", envvar = "KODEX_PG_RO_USER", help = "Optional PostgreSQL read-only role username")
    protected val pgRoPassword: String? by option("--pg-ro-password", envvar = "KODEX_PG_RO_PASSWORD", help = "Optional PostgreSQL read-only role password")
    protected val pgSslMode: String by option(
        "--pg-ssl-mode",
        envvar = "KODEX_PG_SSL_MODE",
        help = "PostgreSQL sslmode (disable, require, verify-ca, verify-full)",
    ).default("disable")
    protected val pgSslRootCert: String? by option(
        "--pg-ssl-root-cert",
        envvar = "KODEX_PG_SSL_ROOT_CERT",
        help = "Optional CA certificate path for PostgreSQL TLS",
    )

    protected fun openPostgresDatabase(includeReadOnly: Boolean = true): PostgresDatabase {
        val ssl = parsePostgresSslMode(pgSslMode)
        val config = PostgresConfig(
            host = pgHost,
            port = pgPort,
            database = pgDatabase,
            schema = pgSchema,
            sslMode = ssl,
            sslRootCert = pgSslRootCert,
        )
        val appCreds = PostgresCredentials(username = pgUser, password = pgPassword)
        val roCreds = if (includeReadOnly) {
            pgRoUser?.takeIf { it.isNotBlank() }?.let { user ->
                PostgresCredentials(username = user, password = pgRoPassword.orEmpty())
            }
        } else {
            null
        }
        return PostgresDatabase.open(
            config = config,
            appCredentials = appCreds,
            readOnlyCredentials = roCreds,
        )
    }

    protected fun redactCliSecrets(text: String): String {
        var result = text
        val secrets = listOfNotNull(
            pgPassword.takeIf { it.isNotEmpty() },
            pgRoPassword?.takeIf { it.isNotEmpty() },
        )
        for (secret in secrets) {
            result = result.replace(secret, "<redacted>")
        }
        return result
    }
}

internal class UserCommand : CoreCliktCommand(name = "user") {
    override val printHelpOnEmptyArgs: Boolean = true
    override fun help(context: Context): String = "Initialize or recover the single cloud administrator."
    override fun run() = Unit
}

internal abstract class AdminPasswordCommand(name: String) : PostgresCliCommand(name) {
    private val passwordStdin: Boolean by option(
        "--password-stdin", help = "Read one password line from standard input (never pass the password as an argument).",
    ).flag()

    protected fun readNewPasswordHash(): String {
        val password = if (passwordStdin) {
            System.`in`.bufferedReader(Charsets.UTF_8).readLine()?.toCharArray()
        } else {
            val console = System.console()
                ?: throw UsageError("No interactive console. Use --password-stdin.")
            val value = console.readPassword("New administrator password: ")
                ?: throw UsageError("No password was read.")
            val confirmed = console.readPassword("Confirm password: ")
            try {
                if (confirmed == null || !value.contentEquals(confirmed)) {
                    value.fill('\u0000')
                    throw UsageError("Passwords did not match.")
                }
            } finally {
                confirmed?.fill('\u0000')
            }
            value
        } ?: throw UsageError("No password was read.")
        return try {
            if (!AdminPasswordHash.isValidNewPassword(password)) {
                throw UsageError("Password must be 12–1024 characters and not blank.")
            }
            AdminPasswordHash.hash(password)
        } finally {
            password.fill('\u0000')
        }
    }
}

internal class UserInitCommand : AdminPasswordCommand(name = "init") {
    override fun help(context: Context): String = "Initialize the administrator account once."
    private val username: String by option("--username", help = "Administrator username").required()

    override fun run() {
        if (!validAdminUsername(username)) {
            throw UsageError("Username must be 1–128 characters with no spaces or control characters.")
        }
        val hash = readNewPasswordHash()
        openPostgresDatabase(includeReadOnly = false).use { database ->
            ensureCloudAuthSchema(database)
            if (!CloudAdminStore(database).initialize(username, hash)) {
                throw UsageError("An administrator already exists; use user reset-password.")
            }
        }
        echo("Administrator initialized.")
    }
}

internal class UserResetPasswordCommand : AdminPasswordCommand(name = "reset-password") {
    override fun help(context: Context): String = "Reset the administrator password and revoke all browser sessions."

    override fun run() {
        val hash = readNewPasswordHash()
        openPostgresDatabase(includeReadOnly = false).use { database ->
            ensureCloudAuthSchema(database)
            if (!CloudAdminStore(database).resetPassword(hash)) {
                throw UsageError("No administrator exists; use user init.")
            }
        }
        echo("Administrator password reset. Browser sessions revoked.")
    }
}

internal open class ServeCommand(
    private val createClient: ((OpenAiAuthStore) -> ModelClient)? = null,
    private val enableTurnWakeupWorker: Boolean = true,
    private val enableTurnWatchdog: Boolean = true,
    private val telemetryQueueSize: Int = 2048,
    private val telemetryMetricInterval: java.time.Duration = java.time.Duration.ofSeconds(10),
) : PostgresCliCommand(name = "serve") {
    override fun help(context: Context): String = "Start the Kodex Cloud JVM Backend server."

    private val host: String by option("--host", envvar = "KODEX_HOST", help = "Bind host").default("127.0.0.1")
    private val port: Int by option("--port", envvar = "KODEX_PORT", help = "Bind port").int().default(8443)
    private val tlsCert: String? by option("--tls-cert", envvar = "KODEX_TLS_CERT", help = "PEM certificate chain path for direct TLS")
    private val tlsKey: String? by option("--tls-key", envvar = "KODEX_TLS_KEY", help = "PEM private key path for direct TLS")
    private val tlsKeyPassword: String? by option("--tls-key-password", envvar = "KODEX_TLS_KEY_PASSWORD", help = "Optional password for encrypted PKCS#8 key")
    private val trustedProxies: List<String> by option(
        "--trusted-proxies",
        envvar = "KODEX_TRUSTED_PROXIES",
        help = "Comma-separated trusted reverse proxy IPs or CIDRs",
    ).split(",").default(emptyList())
    private val insecureHttp: Boolean by option(
        "--insecure-http",
        envvar = "KODEX_INSECURE_HTTP",
        help = "Explicitly allow plain HTTP without TLS or reverse proxy",
    ).flag(default = false)
    private val publicBaseUrl: String? by option(
        "--public-base-url",
        envvar = "KODEX_PUBLIC_BASE_URL",
        help = "Optional canonical public origin (e.g. https://kodex.example.com)",
    )
    private val staticDir: String? by option(
        "--static-dir",
        envvar = "KODEX_STATIC_DIR",
        help = "Optional external directory for Wasm static files (overrides embedded static/web)",
    )
    private val cliAssetsDir: String? by option(
        "--cli-assets-dir",
        envvar = "KODEX_CLI_ASSETS_DIR",
        help = "Optional local directory for Kodex launcher archives, SHA256SUMS.txt, and core binaries (omit to serve embedded JAR assets only)",
    )
    private val cliReleaseBaseUrl: String by option(
        "--cli-release-base-url",
        envvar = "KODEX_CLI_RELEASE_BASE_URL",
        help = "Upstream release base URL used to fetch and cache CLI archives when --cli-assets-dir is set (empty to disable)",
    ).default(defaultCliReleaseBaseUrl())
    private val redisUri: String by option("--redis-uri", envvar = "KODEX_REDIS_URI", help = "Redis connection URI")
        .default("redis://127.0.0.1:6379")
    private val redisPassword: String? by option("--redis-password", envvar = "KODEX_REDIS_PASSWORD", help = "Optional Redis password")
    private val redisTlsCaCert: String? by option(
        "--redis-tls-ca-cert",
        envvar = "KODEX_REDIS_TLS_CA_CERT",
        help = "Optional CA certificate path for Redis TLS (rediss://)",
    )
    private val redisTlsInsecure: Boolean by option(
        "--redis-tls-insecure",
        envvar = "KODEX_REDIS_TLS_INSECURE",
        help = "Disable peer certificate verification for Redis TLS (local dev only)",
    ).flag(default = false)
    private val sessionTtlSeconds: Long by option(
        "--session-ttl-seconds",
        envvar = "KODEX_SESSION_TTL_SECONDS",
        help = "Browser cookie session TTL in seconds",
    ).long().default(CloudBackendServerConfig.DefaultBrowserSessionTtlSeconds)
    private val sseMaxPerCredential: Int by option(
        "--sse-max-per-credential",
        envvar = "KODEX_SSE_MAX_PER_CREDENTIAL",
        help = "Maximum concurrent SSE streams per credential (positive and no greater than the instance limit)",
    ).int().default(CloudBackendServerConfig.DefaultSseMaxPerCredential)
    private val sseMaxPerInstance: Int by option(
        "--sse-max-per-instance",
        envvar = "KODEX_SSE_MAX_PER_INSTANCE",
        help = "Maximum concurrent SSE streams per backend instance",
    ).int().default(CloudBackendServerConfig.DefaultSseMaxPerInstance)
    private val turnKeyPrefix: String by option(
        "--turn-key-prefix",
        envvar = "KODEX_TURN_KEY_PREFIX",
        help = "Redis key prefix for distributed TurnStore state and control queues",
    ).default(CloudBackendServerConfig.DefaultTurnKeyPrefix)
    private val commandAdmissionNamespace: String by option(
        "--command-admission-namespace",
        envvar = "KODEX_COMMAND_ADMISSION_NAMESPACE",
        help = "Stable deployment namespace for the Redis frontend command admission ledger",
    ).default("default")
    private val turnLeaseTtlMs: Long by option(
        "--turn-lease-ttl-ms",
        envvar = "KODEX_TURN_LEASE_TTL_MS",
        help = "Redis Turn lease TTL in milliseconds",
    ).long().default(CloudBackendServerConfig.DefaultTurnLeaseTtlMs)
    private val turnClaimTtlMs: Long by option(
        "--turn-claim-ttl-ms",
        envvar = "KODEX_TURN_CLAIM_TTL_MS",
        help = "Redis Watchdog claim TTL in milliseconds",
    ).long().default(CloudBackendServerConfig.DefaultTurnClaimTtlMs)
    private val turnWatchdogIntervalMs: Long by option(
        "--turn-watchdog-interval-ms",
        envvar = "KODEX_TURN_WATCHDOG_INTERVAL_MS",
        help = "TurnWatchdog reconciliation sweep interval in milliseconds",
    ).long().default(CloudBackendServerConfig.DefaultTurnWatchdogIntervalMs)
    private val turnWakeupPrefetch: Int by option(
        "--turn-wakeup-prefetch",
        envvar = "KODEX_TURN_WAKEUP_PREFETCH",
        help = "Redis Streams TurnWakeupWorker prefetch concurrency",
    ).int().default(CloudBackendServerConfig.DefaultTurnWakeupPrefetch)
    private val injectKodexSystemPrompt: Boolean by option(
        "--inject-kodex-system-prompt",
        help = "Append Kodex CLI guidance on supported ACP clients.",
    ).flag("--no-inject-kodex-system-prompt", default = true)
    private val openAiWsV2Raw: String? by option(
        "--openai-ws-v2",
        envvar = EnvOpenAiWsV2,
        help = "Enable ChatGPT OAuth Responses WebSocket v2 transport (true or false; default true)",
    )

    internal var openAiWsV2Enabled: Boolean = true
        private set

    override fun run() {
        openAiWsV2Enabled = parseOpenAiWsV2Enabled(openAiWsV2Raw)
        val tls = when {
            tlsCert != null && tlsKey != null -> CloudTlsConfig(
                certificatePath = requireNotNull(tlsCert),
                privateKeyPath = requireNotNull(tlsKey),
                privateKeyPassword = tlsKeyPassword,
            )
            tlsCert != null || tlsKey != null -> throw IllegalArgumentException(
                "Both --tls-cert and --tls-key must be supplied together.",
            )
            else -> null
        }

        val serverConfig = CloudBackendServerConfig(
            host = host,
            port = port,
            tls = tls,
            trustedProxies = trustedProxies.filter { it.isNotBlank() },
            insecureHttp = insecureHttp,
            publicBaseUrl = publicBaseUrl,
            staticDir = staticDir,
            cliAssetsDir = cliAssetsDir?.trim()?.takeIf { it.isNotEmpty() },
            cliReleaseBaseUrl = cliReleaseBaseUrl.trim().takeIf { it.isNotEmpty() },
            sessionTtlSeconds = sessionTtlSeconds,
            turnKeyPrefix = turnKeyPrefix,
            commandAdmissionNamespace = commandAdmissionNamespace,
            turnLeaseTtlMs = turnLeaseTtlMs,
            turnClaimTtlMs = turnClaimTtlMs,
            turnWatchdogIntervalMs = turnWatchdogIntervalMs,
            turnWakeupPrefetch = turnWakeupPrefetch,
            injectKodexSystemPrompt = injectKodexSystemPrompt,
            sseMaxPerCredential = sseMaxPerCredential,
            sseMaxPerInstance = sseMaxPerInstance,
        )
        validateTransportConfig(serverConfig)
        val logging = CloudBackendLogging.install(env = { name -> currentContext.readEnvvar(name) })
        try {
            serve(serverConfig)
        } finally {
            logging.close()
        }
    }

    protected open fun serve(serverConfig: CloudBackendServerConfig) {
        val redisConnectionConfig = RedisConnectionConfig(
            uri = redisUri,
            password = redisPassword,
            tls = RedisTlsConfig(
                caCertificatePath = redisTlsCaCert,
                verifyPeer = !redisTlsInsecure,
            ),
        )
        val wakeupStreamKey = "${serverConfig.turnKeyPrefix.trimEnd(':')}:wakeups"

        cliLogger.info {
            "Starting kodex-cloud-backend host=$host port=$port tls=${serverConfig.tls != null} " +
                "trustedProxies=${serverConfig.trustedProxies.size} insecureHttp=$insecureHttp " +
                "sseMaxPerCredential=${serverConfig.sseMaxPerCredential} sseMaxPerInstance=${serverConfig.sseMaxPerInstance} " +
                "pg=$pgHost:$pgPort/$pgDatabase redis=$redisConnectionConfig " +
                "turnKeyPrefix=${serverConfig.turnKeyPrefix} wakeupStreamKey=$wakeupStreamKey " +
                "openAiWsV2=$openAiWsV2Enabled"
        }

        val telemetryEnabled = System.getenv("KODEX_OTEL_ENABLED").equals("true", ignoreCase = true)
        val telemetry = if (telemetryEnabled) CloudTelemetry.create(
            enabled = true,
            endpoint = System.getenv("KODEX_OTEL_EXPORTER_OTLP_ENDPOINT"),
            bearerToken = System.getenv("KODEX_OTEL_EXPORTER_OTLP_BEARER_TOKEN"),
            version = CloudBackendBuildInfo.version,
            environment = System.getenv("KODEX_DEPLOYMENT_ENVIRONMENT")?.takeIf { it.isNotBlank() } ?: "unknown",
            diagnosticDirectory = java.nio.file.Path.of(
                System.getenv("KODEX_OTEL_DIAGNOSTIC_DIR")
                    ?: "${System.getProperty("user.home")}/.kodex/otel-diagnostics",
            ),
            rootSampleRatio = System.getenv("KODEX_OTEL_ROOT_SAMPLE_RATIO")?.toDouble() ?: 1.0,
            spanQueueSize = telemetryQueueSize,
            metricInterval = telemetryMetricInterval,
        ) else null
        // Serve owns shutdown; Ktor's independent hook can disconnect tools before their turns drain.
        System.setProperty("io.ktor.server.engine.ShutdownHook", "false")
        val shutdownSignal = CompletableDeferred<Unit>()
        val shutdownComplete = CountDownLatch(1)
        val hook = Thread({
            shutdownSignal.complete(Unit)
            // The JVM may halt as soon as its hooks return, even if the server is still draining.
            shutdownComplete.await()
        }, "kodex-cloud-shutdown")
        Runtime.getRuntime().addShutdownHook(hook)

        try {
            openPostgresDatabase().use { database ->
                ensureKodexCloudPostgresSchema(database)
                runBlocking { migrateCloudProvidersAndSettingsBeforeLoad(database) }
                pgRoUser?.takeIf { it.isNotBlank() }?.let { roUser ->
                    val cloudPrivateTables = CloudAuthTables.mapTo(linkedSetOf()) { it.tableName }
                    if (canGrantReadOnlySqlRole(database, roUser, enforceReadOnlyRole = false)) {
                        grantReadOnlySqlRole(
                            database = database,
                            roleName = roUser,
                            enforceReadOnlyRole = false,
                            additionalPrivateTables = cloudPrivateTables,
                        )
                    }
                    verifyReadOnlySqlRole(
                        database = database,
                        roleName = roUser,
                        additionalPrivateTables = cloudPrivateTables,
                    )
                }
                val tokenStore = PostgresDeviceTokenStore(database)
                val oauthHub = CloudOAuthCallbackHub()
                SharedRedisClient.open(redisConnectionConfig).use { sharedRedis ->
                    RedisTurnStore(
                        client = sharedRedis,
                        keyPrefix = serverConfig.turnKeyPrefix,
                        wakeupStreamKey = wakeupStreamKey,
                        leaseTtlMs = serverConfig.turnLeaseTtlMs,
                        claimTtlMs = serverConfig.turnClaimTtlMs,
                    ).use { turnStore ->
                        RedisTurnWakeups(
                            sharedClient = sharedRedis,
                            streamKey = wakeupStreamKey,
                        ).use { turnWakeups ->
                            runBlocking {
                                turnStore.reconcileLegacyStateOnStartup()
                                val effectiveBase = publicBaseUrl?.trimEnd('/') ?: run {
                                    val scheme = if (serverConfig.tls != null) "https" else "http"
                                    "$scheme://$host:$port"
                                }
                                val agentCliRegistry = AgentCliCredentialRegistry()
                                val environmentBridge = CloudEnvironmentRuntimeBridge(
                                    dispatcher = database.ioDispatcher,
                                    sharedRedis = sharedRedis,
                                    database = database,
                                )
                                val streamingStore = RedisStreamingStore(
                                    sharedRedis, turnStore, keyPrefix = "${serverConfig.turnKeyPrefix.trimEnd(':')}:streaming",
                                )
                                val streaming = CloudTurnStreaming(streamingStore)
                                val effectiveCreateClient: (OpenAiAuthStore) -> ModelClient = createClient ?: { authStore ->
                                    createCloudOpenAiClient(
                                        authStore = authStore,
                                        responsesWebSocketEnabled = openAiWsV2Enabled,
                                        transportObserver = CloudTelemetry.active()?.transportObserver,
                                    )
                                }
                                var acpBridges: AcpBridgeRegistry? = null
                                var listenHub: PostgresListenHub? = null
                                try {
                                    withBackendServicesWithPersistence(
                                        createClient = effectiveCreateClient,
                                        checkAdmission = { check(!shutdownSignal.isCompleted) { "Backend is stopping." } },
                                        turnStore = turnStore,
                                        mcpRuntime = environmentBridge.cloudMcpRuntime(tokenStore),
                                        providerRepository = PostgresProviderRepository(database),
                                        executeFrontendErrorHook = environmentBridge::invokeEnvironmentHook,
                                        settingsPersistence = PostgresUnifiedSettingsPersistence(database),
                                        streamingContentReader = StreamingContentReader(streamingStore::follow),
                                        oauthCandidates = { target -> oauthHub.candidateRedirectUris(effectiveBase, target) },
                                        openOAuthListener = { scope, target, candidates ->
                                            oauthHub.openListener(scope, target, candidates)
                                        },
                                        createPersistence = { owner, dependencies, checkAdmission ->
                                            createPostgresBackendPersistence(
                                                owner = owner,
                                                database = database,
                                                dependencies = dependencies,
                                                checkAdmission = checkAdmission,
                                                environmentBridge = environmentBridge,
                                                injectKodexSystemPromptForAcp = serverConfig.injectKodexSystemPrompt,
                                                streamPublisher = streaming,
                                            ).also { persistence ->
                                                acpBridges = persistence.acpBridgeRegistry
                                                listenHub = (persistence as? PostgresBackendPersistence)?.listenHub
                                            }
                                        },
                                    ) { services ->
                                        withCloudBackendServerInternal(
                                            protocolVersion = businessProtocolVersion(CloudBackendBuildInfo.version),
                                            config = serverConfig,
                                            database = database,
                                            tokenStore = tokenStore,
                                            services = services,
                                            oauthCallbackHub = oauthHub,
                                            checkRedisReady = CloudRedisReadiness(sharedRedis)::check,
                                            sharedRedis = sharedRedis,
                                            environmentBridge = environmentBridge,
                                            agentCliRegistry = agentCliRegistry,
                                            turnStore = turnStore,
                                            turnWakeupSource = turnWakeups.asTurnWakeupSource(),
                                            enableTurnWakeupWorker = enableTurnWakeupWorker,
                                            enableTurnWatchdog = enableTurnWatchdog,
                                            drainSessionsOnShutdown = services::shutdownSessions,
                                            acpBridges = acpBridges,
                                            turnStreaming = streaming,
                                            listenHub = listenHub,
                                        ) { handle ->
                                            cliLogger.info {
                                                "kodex-cloud-backend listening on ${if (handle.isTls) "https" else "http"}://$host:${handle.boundPort}"
                                            }
                                            shutdownSignal.await()
                                        }
                                    }
                                } finally {
                                    streaming.close()
                                    streamingStore.close()
                                }
                            }
                        }
                    }
                }
            }
        } finally {
            try {
                telemetry?.close()
            } finally {
                shutdownComplete.countDown()
                runCatching { Runtime.getRuntime().removeShutdownHook(hook) }
            }
        }
    }
}

internal class TokenCommand : CoreCliktCommand(name = "token") {
    override val printHelpOnEmptyArgs: Boolean = true

    override fun help(context: Context): String = "Manage cloud backend device tokens."

    override fun run() = Unit
}

internal class TokenCreateCommand : PostgresCliCommand(name = "create") {
    override fun help(context: Context): String = "Create a new device token and print its plaintext secret once."

    private val label: String by option("--label", help = "Human-readable token label").required()
    private val roleOption: String by option(
        "--role",
        help = "Token role (frontend or agent)",
    ).default("frontend")
    private val boundEnvironmentIdOption: String? by option(
        "--environment-id",
        help = "Environment ID bound to an agent token (auto-generated UUIDv4 when omitted for --role agent)",
    )
    private val expiresDays: Long? by option("--expires-days", help = "Optional lifetime in days").long()

    override fun run() {
        val role = parseCliTokenRole(roleOption)
        val boundEnvironmentId = when (role) {
            TokenRole.EnvironmentAgent -> EnvironmentId(
                boundEnvironmentIdOption?.trim()?.takeIf { it.isNotEmpty() } ?: UUID.randomUUID().toString(),
            )
            TokenRole.FrontendClient -> boundEnvironmentIdOption?.trim()?.takeIf { it.isNotEmpty() }?.let(::EnvironmentId)
            TokenRole.AgentCli -> error("AgentCli tokens are issued dynamically and cannot be created via CLI.")
        }
        val expiresAt = expiresDays?.let { days ->
            require(days > 0L) { "--expires-days must be positive." }
            Clock.System.now() + days.days
        }
        openPostgresDatabase().use { database ->
            ensureCloudAuthSchema(database)
            val store = PostgresDeviceTokenStore(database)
            val issued = store.createToken(
                label = label,
                role = role,
                boundEnvironmentId = boundEnvironmentId,
                expiresAt = expiresAt,
            )
            echo(CliJson.encodeToString(IssuedDeviceToken.serializer(), issued))
        }
    }
}

internal class EnvCommand : CoreCliktCommand(name = "env") {
    override val printHelpOnEmptyArgs: Boolean = true

    override fun help(context: Context): String = "Inspect and revoke registered cloud execution environments."

    override fun run() = Unit
}

internal class EnvListCommand : PostgresCliCommand(name = "list") {
    override fun help(context: Context): String = "List registered execution environments from PostgreSQL."

    override fun run() {
        openPostgresDatabase().use { database ->
            ensureCloudAuthSchema(database)
            val store = PostgresDeviceTokenStore(database)
            val environments = store.listEnvironments()
            echo(CliJson.encodeToString(ListSerializer(PersistedEnvironmentRecord.serializer()), environments))
        }
    }
}

internal class EnvRevokeCommand : PostgresCliCommand(name = "revoke") {
    override fun help(context: Context): String =
        "Revoke an execution environment and all EnvironmentAgent tokens bound to it."

    private val environmentId: String by option("--id", help = "Environment ID to revoke").required()

    override fun run() {
        val envId = EnvironmentId(environmentId.trim())
        openPostgresDatabase().use { database ->
            ensureCloudAuthSchema(database)
            val store = PostgresDeviceTokenStore(database)
            val revoked = store.revokeEnvironment(envId)
            echo(
                CliJson.encodeToString(
                    kotlinx.serialization.json.JsonObject.serializer(),
                    buildJsonObject {
                        put("environment_id", envId.value)
                        put("revoked", revoked)
                    },
                ),
            )
        }
    }
}

internal class TokenListCommand : PostgresCliCommand(name = "list") {
    override fun help(context: Context): String = "List cloud device token metadata (never displays token secrets or hashes)."

    override fun run() {
        openPostgresDatabase().use { database ->
            ensureCloudAuthSchema(database)
            val store = PostgresDeviceTokenStore(database)
            val tokens = store.listTokens()
            echo(CliJson.encodeToString(ListSerializer(DeviceTokenRecord.serializer()), tokens))
        }
    }
}

internal class TokenRevokeCommand : PostgresCliCommand(name = "revoke") {
    override fun help(context: Context): String = "Revoke a device token by ID and invalidate all derived browser sessions."

    private val tokenId: String by option("--id", help = "Device token ID to revoke").required()

    override fun run() {
        openPostgresDatabase().use { database ->
            ensureCloudAuthSchema(database)
            val store = PostgresDeviceTokenStore(database)
            val revoked = store.revokeToken(tokenId)
            echo(
                CliJson.encodeToString(
                    kotlinx.serialization.json.JsonObject.serializer(),
                    buildJsonObject {
                        put("token_id", tokenId)
                        put("revoked", revoked)
                    },
                ),
            )
        }
    }
}

internal fun parseCliTokenRole(raw: String): TokenRole = when (raw.trim().lowercase()) {
    "frontend", "frontendclient" -> TokenRole.FrontendClient
    "agent", "environmentagent" -> TokenRole.EnvironmentAgent
    else -> throw IllegalArgumentException(
        "Invalid token role '$raw'; expected 'frontend' or 'agent'.",
    )
}

internal fun parsePostgresSslMode(raw: String): PostgresSslMode = when (raw.trim().lowercase()) {
    "disable" -> PostgresSslMode.Disable
    "require" -> PostgresSslMode.Require
    "verify-ca" -> PostgresSslMode.VerifyCa
    "verify-full" -> PostgresSslMode.VerifyFull
    else -> throw IllegalArgumentException(
        "Invalid PostgreSQL sslmode '$raw'; expected disable, require, verify-ca, or verify-full.",
    )
}

internal const val EnvOpenAiWsV2: String = "KODEX_OPENAI_WS_V2"

internal fun parseOpenAiWsV2Enabled(raw: String?): Boolean {
    if (raw == null) return true
    return when (raw.trim().lowercase()) {
        "true" -> true
        "false" -> false
        else -> throw IllegalArgumentException(
            "Invalid $EnvOpenAiWsV2 value '${raw.take(64)}'; expected 'true' or 'false'.",
        )
    }
}

internal fun createCloudOpenAiClientConfig(
    responsesWebSocketEnabled: Boolean = true,
): OpenAiClientConfig = OpenAiClientConfig(
    responsesWebSocketEnabled = responsesWebSocketEnabled,
)

internal fun createCloudOpenAiClient(
    authStore: OpenAiAuthStore,
    responsesWebSocketEnabled: Boolean = true,
    transportObserver: OpenAiTransportObserver? = null,
): OpenAiClient = OpenAiClient(
    authStore = authStore,
    config = createCloudOpenAiClientConfig(responsesWebSocketEnabled = responsesWebSocketEnabled),
    transportObserver = transportObserver,
)
