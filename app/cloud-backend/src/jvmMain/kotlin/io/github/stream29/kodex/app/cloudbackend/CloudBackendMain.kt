@file:OptIn(kotlin.time.ExperimentalTime::class)

package io.github.stream29.kodex.app.cloudbackend

import com.github.ajalt.clikt.core.CoreCliktCommand
import com.github.ajalt.clikt.core.Context
import com.github.ajalt.clikt.core.PrintMessage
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
import io.github.stream29.kodex.agentstorage.postgres.DefaultSessionEnvironmentId
import io.github.stream29.kodex.agentstorage.postgres.PostgresConfig
import io.github.stream29.kodex.agentstorage.postgres.PostgresCredentials
import io.github.stream29.kodex.agentstorage.postgres.PostgresDatabase
import io.github.stream29.kodex.agentstorage.postgres.PostgresSslMode
import io.github.stream29.kodex.agentstorage.postgres.grantReadOnlySqlRole
import io.github.stream29.kodex.agentturn.redis.RedisTurnStore
import io.github.stream29.kodex.env.protocol.EnvironmentId
import io.github.stream29.kodex.env.protocol.TokenRole
import io.github.stream29.kodex.rpc.server.withBackendServicesWithPersistence
import io.github.stream29.kodex.utils.mq.rabbitmq.RabbitMqBroker
import io.github.stream29.kodex.utils.mq.rabbitmq.RabbitMqConfig
import io.github.stream29.kodex.utils.stream.redis.RedisConnectionConfig
import io.github.stream29.kodex.utils.stream.redis.RedisStreamService
import io.github.stream29.kodex.utils.stream.redis.RedisTlsConfig
import io.github.stream29.kodex.utils.stream.redis.SharedRedisClient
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
import kotlin.time.Clock
import kotlin.time.Duration.Companion.days

private val cliLogger by lazy { KotlinLogging.logger {} }

@OptIn(ExperimentalSerializationApi::class)
private val CliJson: Json = Json {
    prettyPrint = true
    encodeDefaults = true
    explicitNulls = false
}

@OptIn(ExperimentalSerializationApi::class)
private val ImportReportJson: Json = Json {
    prettyPrint = true
    encodeDefaults = true
    explicitNulls = true
}

public actual fun main(args: Array<String>) {
    buildCloudBackendCli().cliktMain(args)
}

internal fun buildCloudBackendCli(): CoreCliktCommand =
    KodexCloudBackendCommand().subcommands(
        ServeCommand(),
        ImportSqliteCommand(),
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
        "Kodex Cloud JVM Backend (Ktor Netty + Pre-compressed Wasm + PostgreSQL + Redis + RabbitMQ)."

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

internal class ServeCommand : PostgresCliCommand(name = "serve") {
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
    private val workingDirectory: String by option(
        "--working-directory",
        envvar = "KODEX_WORKING_DIRECTORY",
        help = "Default working directory exposed to browser sessions",
    ).default(File(System.getProperty("user.dir") ?: ".").absolutePath)
    private val homeDir: String by option(
        "--home",
        envvar = "KODEX_HOME",
        help = "Kodex backend state/config directory",
    ).default(File(System.getProperty("user.home") ?: ".", ".kodex").absolutePath)
    private val codexHomeDir: String by option(
        "--codex-home",
        envvar = "KODEX_CODEX_HOME",
        help = "Codex auth directory",
    ).default(File(System.getProperty("user.home") ?: ".", ".codex").absolutePath)
    private val agentsHomeDir: String by option(
        "--agents-home",
        envvar = "KODEX_AGENTS_HOME",
        help = "Agents instructions/skills directory",
    ).default(File(System.getProperty("user.home") ?: ".", ".agents").absolutePath)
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
    private val rabbitMqUri: String by option("--rabbitmq-uri", envvar = "KODEX_RABBITMQ_URI", help = "RabbitMQ connection URI")
        .default("amqp://guest:guest@127.0.0.1:5672/")
    private val sessionTtlSeconds: Long by option(
        "--session-ttl-seconds",
        envvar = "KODEX_SESSION_TTL_SECONDS",
        help = "Browser cookie session TTL in seconds",
    ).long().default(CloudBackendServerConfig.DefaultBrowserSessionTtlSeconds)
    private val environmentId: String by option(
        "--environment-id",
        envvar = "KODEX_ENVIRONMENT_ID",
        help = "Session environment identifier",
    ).default(DefaultSessionEnvironmentId)
    private val turnKeyPrefix: String by option(
        "--turn-key-prefix",
        envvar = "KODEX_TURN_KEY_PREFIX",
        help = "Redis key prefix for distributed TurnStore state and control queues",
    ).default(CloudBackendServerConfig.DefaultTurnKeyPrefix)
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
        help = "RabbitMQ TurnWakeupWorker prefetch concurrency",
    ).int().default(CloudBackendServerConfig.DefaultTurnWakeupPrefetch)

    override fun run() {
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
            workingDirectory = workingDirectory,
            sessionTtlSeconds = sessionTtlSeconds,
            turnKeyPrefix = turnKeyPrefix,
            turnLeaseTtlMs = turnLeaseTtlMs,
            turnClaimTtlMs = turnClaimTtlMs,
            turnWatchdogIntervalMs = turnWatchdogIntervalMs,
            turnWakeupPrefetch = turnWakeupPrefetch,
        )
        validateTransportConfig(serverConfig)

        val redisConnectionConfig = RedisConnectionConfig(
            uri = redisUri,
            password = redisPassword,
            tls = RedisTlsConfig(
                caCertificatePath = redisTlsCaCert,
                verifyPeer = !redisTlsInsecure,
            ),
        )
        val rabbitConfig = RabbitMqConfig(uri = rabbitMqUri)

        cliLogger.info {
            "Starting kodex-cloud-backend host=$host port=$port tls=${tls != null} " +
                "trustedProxies=${serverConfig.trustedProxies.size} insecureHttp=$insecureHttp " +
                "pg=$pgHost:$pgPort/$pgDatabase redis=$redisConnectionConfig " +
                "turnKeyPrefix=${serverConfig.turnKeyPrefix} rabbitmq=$rabbitConfig"
        }

        val shutdownSignal = CompletableDeferred<Unit>()
        val hook = Thread { shutdownSignal.complete(Unit) }
        Runtime.getRuntime().addShutdownHook(hook)

        try {
            openPostgresDatabase().use { database ->
                ensureKodexCloudPostgresSchema(database)
                pgRoUser?.takeIf { it.isNotBlank() }?.let { roUser ->
                    grantReadOnlySqlRole(database, roUser, enforceReadOnlyRole = false)
                }
                val tokenStore = PostgresDeviceTokenStore(database)
                val oauthHub = CloudOAuthCallbackHub()
                SharedRedisClient.open(redisConnectionConfig).use { sharedRedis ->
                    RedisStreamService(sharedRedis).use { streamService ->
                        RedisTurnStore(
                            client = sharedRedis,
                            keyPrefix = serverConfig.turnKeyPrefix,
                            leaseTtlMs = serverConfig.turnLeaseTtlMs,
                            claimTtlMs = serverConfig.turnClaimTtlMs,
                        ).use { turnStore ->
                            RabbitMqBroker(rabbitConfig).use { broker ->
                                runBlocking {
                                    val effectiveBase = publicBaseUrl?.trimEnd('/') ?: run {
                                        val scheme = if (tls != null) "https" else "http"
                                        "$scheme://$host:$port"
                                    }
                                    withBackendServicesWithPersistence(
                                        home = Path(homeDir),
                                        codexHome = Path(codexHomeDir),
                                        agentsHome = Path(agentsHomeDir),
                                        broker = broker,
                                        streamService = streamService,
                                        turnStore = turnStore,
                                        oauthCandidates = { target -> oauthHub.candidateRedirectUris(effectiveBase, target) },
                                        openOAuthListener = { scope, target, candidates ->
                                            oauthHub.openListener(scope, target, candidates)
                                        },
                                        createPersistence = { owner, dependencies, activeBroker, checkAdmission ->
                                            createPostgresBackendPersistence(
                                                owner = owner,
                                                database = database,
                                                dependencies = dependencies,
                                                broker = activeBroker,
                                                checkAdmission = checkAdmission,
                                                environmentId = environmentId,
                                            )
                                        },
                                    ) { services ->
                                        withCloudBackendServer(
                                            config = serverConfig,
                                            database = database,
                                            tokenStore = tokenStore,
                                            services = services,
                                            oauthCallbackHub = oauthHub,
                                            checkRedisReady = {
                                                streamService.exists("__kodex_readyz__")
                                                true
                                            },
                                            checkRabbitMqReady = {
                                                broker.publish("kodex.readyz", "readyz.ping", ByteArray(0))
                                                true
                                            },
                                            turnStore = turnStore,
                                            mqBroker = broker,
                                        ) { handle ->
                                            cliLogger.info {
                                                "kodex-cloud-backend listening on ${if (handle.isTls) "https" else "http"}://$host:${handle.boundPort}"
                                            }
                                            shutdownSignal.await()
                                            services.shutdownSessions()
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
            }
        } finally {
            runCatching { Runtime.getRuntime().removeShutdownHook(hook) }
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
            TokenRole.FrontendClient -> {
                require(boundEnvironmentIdOption.isNullOrBlank()) {
                    "--environment-id is only valid when --role agent is specified."
                }
                null
            }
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

internal class ImportSqliteCommand : PostgresCliCommand(name = "import-sqlite") {
    override fun help(context: Context): String =
        "Perform a one-shot read-only import from a v0.9.x SQLite v5 database into an empty PostgreSQL target."

    private val sqliteDbPath: String by option(
        "--sqlite-db",
        envvar = "KODEX_SQLITE_DB",
        help = "Path to the read-only v0.9.x SQLite v5 database file",
    ).required()

    private val environmentId: String by option(
        "--environment-id",
        envvar = "KODEX_ENVIRONMENT_ID",
        help = "Target session environment identifier",
    ).default(DefaultSessionEnvironmentId)

    override fun run() {
        try {
            val importConfig = SqliteImportConfig(
                sqliteDbPath = sqliteDbPath,
                environmentId = environmentId,
            )
            openPostgresDatabase(includeReadOnly = false).use { database ->
                val report = runBlocking {
                    importSqliteV5ToPostgres(importConfig, database)
                }
                pgRoUser?.takeIf { it.isNotBlank() }?.let { roUser ->
                    grantReadOnlySqlRole(database, roUser, enforceReadOnlyRole = false)
                }
                echo(ImportReportJson.encodeToString(SqliteImportReport.serializer(), report))
            }
        } catch (error: SqliteImportException) {
            val safeMessage = redactCliSecrets(error.message ?: error.code.name)
            throw PrintMessage(
                message = "Import failed [${error.code}]: $safeMessage",
                statusCode = 1,
                printError = true,
            )
        } catch (error: PrintMessage) {
            throw error
        } catch (error: Throwable) {
            val safeMessage = redactCliSecrets(error.message ?: error::class.simpleName.orEmpty())
            throw PrintMessage(
                message = "Import failed [${SqliteImportErrorCode.IMPORT_FAILED}]: $safeMessage",
                statusCode = 1,
                printError = true,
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
