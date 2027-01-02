package io.github.stream29.kodex.app.adminbackend

import com.github.ajalt.clikt.core.Context
import com.github.ajalt.clikt.core.CoreCliktCommand
import com.github.ajalt.clikt.core.context
import com.github.ajalt.clikt.core.main as cliktMain
import com.github.ajalt.clikt.core.subcommands
import com.github.ajalt.clikt.parameters.options.default
import com.github.ajalt.clikt.parameters.options.flag
import com.github.ajalt.clikt.parameters.options.option
import com.github.ajalt.clikt.parameters.options.split
import com.github.ajalt.clikt.parameters.types.int
import com.github.ajalt.clikt.parameters.types.long
import io.github.oshai.kotlinlogging.KotlinLogging
import io.github.stream29.kodex.admin.contract.AdminRoutes
import io.github.stream29.kodex.agentstorage.postgres.PostgresConfig
import io.github.stream29.kodex.agentstorage.postgres.PostgresCredentials
import io.github.stream29.kodex.agentstorage.postgres.PostgresDatabase
import io.github.stream29.kodex.agentstorage.postgres.PostgresPoolConfig
import io.github.stream29.kodex.agentstorage.postgres.PostgresSslMode
import io.github.stream29.kodex.agentturn.redis.RedisTurnStore
import io.github.stream29.kodex.app.backend.persistence.AdmissionPresealController
import io.github.stream29.kodex.app.backend.persistence.PostgresAdminStore
import io.github.stream29.kodex.app.backend.persistence.RedisEnvironmentOwnerDirectory
import io.github.stream29.kodex.app.backend.persistence.RedisIpAttemptLimiter
import io.github.stream29.kodex.app.backend.persistence.authRemovalPublisher
import io.github.stream29.kodex.app.backend.persistence.authRevocationAllPublisher
import io.github.stream29.kodex.app.backend.persistence.authRevocationPublisher
import io.github.stream29.kodex.app.backend.persistence.schema.requireKodexPostgresSchema
import io.github.stream29.kodex.app.backend.persistence.withAdminCommitHints
import io.github.stream29.kodex.auth.CloudTlsConfig
import io.github.stream29.kodex.utils.coroutines.use
import io.github.stream29.kodex.utils.redis.RedisConnectionConfig
import io.github.stream29.kodex.utils.redis.RedisTlsConfig
import io.github.stream29.kodex.utils.redis.SharedRedisClient
import io.github.stream29.kodex.utils.redis.awaitRedisCancellable
import java.util.concurrent.CountDownLatch
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.runBlocking

private val logger by lazy { KotlinLogging.logger {} }

/** Standalone CLI entrypoint for `kodex-admin-backend`. */
public fun main(args: Array<String>) {
    KodexAdminBackendCommand()
        .subcommands(AdminServeCommand())
        .cliktMain(args)
}

internal class KodexAdminBackendCommand : CoreCliktCommand(name = "kodex-admin-backend") {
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
        "Kodex isolated internal Admin Backend (Ktor Jetty + PostgreSQL app pool + Redis)."

    override fun run() = Unit
}

internal class AdminServeCommand : CoreCliktCommand(name = "serve") {
    override fun help(context: Context): String = "Start the isolated Kodex internal Admin Backend."

    private val host: String by option("--host", envvar = "KODEX_ADMIN_HOST", help = "Bind host")
        .default(AdminRoutes.DefaultHost)
    private val port: Int by option("--port", envvar = "KODEX_ADMIN_PORT", help = "Bind port")
        .int().default(AdminRoutes.DefaultPort)
    private val tlsCert: String? by option("--tls-cert", envvar = "KODEX_ADMIN_TLS_CERT")
    private val tlsKey: String? by option("--tls-key", envvar = "KODEX_ADMIN_TLS_KEY")
    private val tlsKeyPassword: String? by option("--tls-key-password", envvar = "KODEX_ADMIN_TLS_KEY_PASSWORD")
    private val trustedProxies: List<String> by option("--trusted-proxies", envvar = "KODEX_ADMIN_TRUSTED_PROXIES")
        .split(",").default(emptyList())
    private val insecureHttp: Boolean by option("--insecure-http", envvar = "KODEX_ADMIN_INSECURE_HTTP")
        .flag(default = false)
    private val publicBaseUrl: String? by option("--public-base-url", envvar = "KODEX_ADMIN_PUBLIC_BASE_URL")
    private val staticDir: String? by option("--static-dir", envvar = "KODEX_ADMIN_STATIC_DIR")
    private val sessionTtlSeconds: Long by option("--session-ttl-seconds", envvar = "KODEX_ADMIN_SESSION_TTL_SECONDS")
        .long().default(AdminRoutes.DefaultSessionTtlSeconds)
    // Note: keep token supply strictly via file or env var — never a CLI literal argument.
    private val adminTokenFile: String? by option("--admin-token-file", envvar = "KODEX_ADMIN_TOKEN_FILE")
    private val pgHost: String by option("--pg-host", envvar = "KODEX_PG_HOST").default("127.0.0.1")
    private val pgPort: Int by option("--pg-port", envvar = "KODEX_PG_PORT").int().default(5432)
    private val pgDatabase: String by option("--pg-database", envvar = "KODEX_PG_DATABASE").default("kodex")
    private val pgSchema: String by option("--pg-schema", envvar = "KODEX_PG_SCHEMA").default("public")
    private val pgUser: String by option("--pg-user", envvar = "KODEX_PG_USER").default("kodex_app")
    private val pgPassword: String by option("--pg-password", envvar = "KODEX_PG_PASSWORD").default("")
    private val pgSslMode: String by option("--pg-ssl-mode", envvar = "KODEX_PG_SSL_MODE").default("disable")
    private val pgSslRootCert: String? by option("--pg-ssl-root-cert", envvar = "KODEX_PG_SSL_ROOT_CERT")
    private val pgPoolMaxSize: Int by option("--pg-pool-max-size", envvar = "KODEX_ADMIN_PG_POOL_MAX_SIZE")
        .int().default(4)
    private val redisUri: String by option("--redis-uri", envvar = "KODEX_REDIS_URI").default("redis://127.0.0.1:6379")
    private val redisPassword: String? by option("--redis-password", envvar = "KODEX_REDIS_PASSWORD")
    private val redisTlsCaCert: String? by option("--redis-tls-ca-cert", envvar = "KODEX_REDIS_TLS_CA_CERT")
    private val redisTlsInsecure: Boolean by option("--redis-tls-insecure", envvar = "KODEX_REDIS_TLS_INSECURE")
        .flag(default = false)
    private val commandAdmissionNamespace: String by option(
        "--command-admission-namespace", envvar = "KODEX_COMMAND_ADMISSION_NAMESPACE",
    ).default("default")
    private val turnKeyPrefix: String by option("--turn-key-prefix", envvar = "KODEX_TURN_KEY_PREFIX")
        .default("kodex:turn")
    private val presealFile: String? by option(
        "--preseal-file",
        envvar = "KODEX_PRESEAL_FILE",
        help = "Optional read-only H3/maintenance pre-seal directive JSON file path (HU39 L50)",
    )
    private val presealStateFile: String? by option(
        "--preseal-state-file",
        envvar = "KODEX_PRESEAL_STATE_FILE",
        help = "Writable disk emptyDir path persisting highest pre-seal generation (required when --preseal-file is set)",
    )
    private val presealStatusFile: String? by option(
        "--preseal-status-file",
        envvar = "KODEX_PRESEAL_STATUS_FILE",
        help = "Optional local JSON status file path updated with pre-seal and in-flight join state",
    )
    private val presealImageDigest: String? by option(
        "--preseal-image-digest",
        envvar = "KODEX_PRESEAL_IMAGE_DIGEST",
        help = "Pinned image digest or artifact SHA-256 verified against pre-seal directives (required when --preseal-file is set)",
    )
    private val presealBootstrapFile: String? by option(
        "--preseal-bootstrap-file",
        envvar = "KODEX_PRESEAL_BOOTSTRAP_FILE",
        help = "Optional one-time trusted bootstrap anchor file path consumed on first clean idle initialization",
    )

    override fun run() {
        val adminToken = loadAdminBootstrapToken(adminTokenFile) { name -> currentContext.readEnvvar(name) }
        val tls = when {
            tlsCert != null && tlsKey != null -> CloudTlsConfig(requireNotNull(tlsCert), requireNotNull(tlsKey), tlsKeyPassword)
            tlsCert != null || tlsKey != null -> throw IllegalArgumentException("Both --tls-cert and --tls-key must be supplied together.")
            else -> null
        }
        val config = AdminBackendConfig(
            host = host,
            port = port,
            tls = tls,
            trustedProxies = trustedProxies.filter { it.isNotBlank() },
            insecureHttp = insecureHttp,
            publicBaseUrl = publicBaseUrl,
            staticDir = staticDir?.trim()?.takeIf(String::isNotEmpty),
            sessionTtlSeconds = sessionTtlSeconds,
            commandAdmissionNamespace = commandAdmissionNamespace,
            turnKeyPrefix = turnKeyPrefix,
            adminToken = adminToken,
            // Pass raw values without coercing explicit blank strings to null (fail-fast P1-1).
            presealFilePath = presealFile,
            presealStateFilePath = presealStateFile,
            presealStatusFilePath = presealStatusFile,
            presealImageDigest = presealImageDigest,
            presealBootstrapFilePath = presealBootstrapFile,
        )
        val proxies = validateAdminTransport(config)
        val sslMode = when (pgSslMode.trim().lowercase()) {
            "disable" -> PostgresSslMode.Disable
            "require" -> PostgresSslMode.Require
            "verify-ca" -> PostgresSslMode.VerifyCa
            "verify-full" -> PostgresSslMode.VerifyFull
            else -> throw IllegalArgumentException("Invalid PostgreSQL sslmode: '$pgSslMode'")
        }
        val pgConfig = PostgresConfig(
            host = pgHost,
            port = pgPort,
            database = pgDatabase,
            schema = pgSchema,
            appVersion = AdminBackendBuildInfo.version,
            sslMode = sslMode,
            sslRootCert = pgSslRootCert,
        ).withPoolSizes(appMaxPoolSize = pgPoolMaxSize.coerceIn(1, PostgresPoolConfig.DefaultAppPoolMaxSize), readOnlyMaxPoolSize = 0)
        val redisConfig = RedisConnectionConfig(
            uri = redisUri,
            password = redisPassword,
            tls = RedisTlsConfig(caCertificatePath = redisTlsCaCert, verifyPeer = !redisTlsInsecure),
        )

        System.setProperty("io.ktor.server.engine.ShutdownHook", "false")
        val shutdownSignal = CompletableDeferred<Unit>()
        val shutdownComplete = CountDownLatch(1)
        val hook = Thread({
            shutdownSignal.complete(Unit)
            shutdownComplete.await()
        }, "kodex-admin-shutdown")
        Runtime.getRuntime().addShutdownHook(hook)
        try {
            PostgresDatabase.open(
                config = pgConfig,
                appCredentials = PostgresCredentials(pgUser, pgPassword),
                readOnlyCredentials = null,
            ).use { database ->
                requireKodexPostgresSchema(database)
                SharedRedisClient.open(redisConfig).use { redis ->
                    val wakeupStreamKey = "${config.turnKeyPrefix.trimEnd(':')}:wakeups"
                    RedisTurnStore(
                        client = redis,
                        keyPrefix = config.turnKeyPrefix,
                        wakeupStreamKey = wakeupStreamKey,
                        leaseTtlMs = config.turnLeaseTtlMs,
                        claimTtlMs = config.turnClaimTtlMs,
                    ).use { turnStore ->
                        runBlocking {
                            val namespace = config.commandAdmissionNamespace
                            withAdminCommitHints(database, redis, namespace) {
                                val adminDraining = AtomicBoolean(false)
                                val preseal = AdmissionPresealController(
                                    role = "admin",
                                    appVersion = AdminBackendBuildInfo.version,
                                    markerFilePath = config.presealFilePath,
                                    stateFilePath = config.presealStateFilePath,
                                    statusFilePath = config.presealStatusFilePath,
                                    expectedImageDigest = config.presealImageDigest,
                                    bootstrapAnchorFilePath = config.presealBootstrapFilePath,
                                )
                                // Synchronously evaluate persistent H3 pre-seal marker before binding
                                // so admin restarts while sealed never re-admit requests.
                                preseal.evaluateInitialMarker()
                                val deps = AdminBackendDependencies(
                                    config = config,
                                    trustedProxies = proxies,
                                    database = database,
                                    redis = redis,
                                    turnStore = turnStore,
                                    adminStore = PostgresAdminStore(database),
                                    sessionStore = RedisAdminSessionStore(redis, namespace, config.sessionTtlSeconds),
                                    loginLimiter = RedisIpAttemptLimiter(redis, namespace, "admin-login", 10, 5.minutes),
                                    owners = RedisEnvironmentOwnerDirectory(redis.bus, redis, namespace, 60_000L),
                                    revokeUser = authRevocationPublisher(redis, namespace),
                                    revokeAll = authRevocationAllPublisher(redis, namespace),
                                    revokeRemoval = authRemovalPublisher(redis, namespace),
                                    checkPostgresReady = database::isReady,
                                    checkRedisReady = { redis.connectStrings().async().ping().awaitRedisCancellable() == "PONG" },
                                    preseal = preseal,
                                    isDraining = adminDraining::get,
                                )
                                val engine = createAdminEngine(config, deps)
                                preseal.startWatcher(this@runBlocking)
                                try {
                                    engine.startSuspend(wait = false)
                                    val boundPort = engine.engine.resolvedConnectors().single().port
                                    val scheme = if (config.tls != null) "https" else "http"
                                    logger.info {
                                        "kodex-admin-backend listening on $scheme://${config.host}:$boundPort " +
                                            "presealConfigured=${config.presealFilePath != null}"
                                    }
                                    shutdownSignal.await()
                                    adminDraining.set(true)
                                    if (preseal.isSealed) {
                                        val drained = preseal.awaitInFlightZero(10.seconds)
                                        if (!drained) {
                                            preseal.recordJoinTimeout()
                                            logger.error {
                                                "Admin pre-seal in-flight join timed out after 10s; " +
                                                    "businessAdmissionDrained=false snapshot=${preseal.snapshot()}"
                                            }
                                        }
                                    }
                                } finally {
                                    adminDraining.set(true)
                                    preseal.close()
                                    engine.stopSuspend(gracePeriodMillis = 200, timeoutMillis = 2_000)
                                }
                            }
                        }
                    }
                }
            }
        } finally {
            shutdownComplete.countDown()
            runCatching { Runtime.getRuntime().removeShutdownHook(hook) }
        }
    }
}
