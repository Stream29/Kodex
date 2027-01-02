@file:OptIn(kotlin.time.ExperimentalTime::class)

package io.github.stream29.kodex.app.cloudbackend

import ch.qos.logback.classic.LoggerContext
import com.github.ajalt.clikt.core.Context
import com.github.ajalt.clikt.core.CoreCliktCommand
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
import io.github.stream29.kodex.agentsession.BackendStopping
import io.github.stream29.kodex.agentsession.StreamingContentReader
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.postgres.PostgresConfig
import io.github.stream29.kodex.agentstorage.postgres.PostgresCredentials
import io.github.stream29.kodex.agentstorage.postgres.PostgresDatabase
import io.github.stream29.kodex.agentstorage.postgres.PostgresPoolConfig
import io.github.stream29.kodex.agentstorage.postgres.PostgresSslMode
import io.github.stream29.kodex.agentstorage.postgres.physicalAgentExists
import io.github.stream29.kodex.app.backend.persistence.schema.MigrateSocketTimeoutSeconds
import io.github.stream29.kodex.app.backend.persistence.schema.migrateKodexPostgresSchema
import io.github.stream29.kodex.app.backend.persistence.schema.requireKodexPostgresSchema
import io.github.stream29.kodex.app.backend.persistence.schema.requireKodexPostgresSchemaPhase
import io.github.stream29.kodex.app.backend.persistence.schema.verifyReadOnlySqlRole
import io.github.stream29.kodex.agentturn.core.asTurnWakeupSource
import io.github.stream29.kodex.agentturn.redis.RedisTurnStore
import io.github.stream29.kodex.app.backend.persistence.CloudTurnStreaming
import io.github.stream29.kodex.app.backend.persistence.ExpectedRedisKeyRoots
import io.github.stream29.kodex.app.backend.persistence.PostgresUserTenantStore
import io.github.stream29.kodex.app.backend.persistence.TargetReleaseDirectiveConfig
import io.github.stream29.kodex.app.backend.persistence.TargetReleaseDirectiveGate
import io.github.stream29.kodex.app.backend.persistence.preflightSharedSettings
import io.github.stream29.kodex.app.backend.persistence.resolveSharedSettingsPreflightMode
import io.github.stream29.kodex.app.backend.persistence.provisionTenantOwner
import io.github.stream29.kodex.app.backend.persistence.PostgresAuthTokenStore
import io.github.stream29.kodex.app.backend.persistence.PostgresEnvironmentStore
import io.github.stream29.kodex.app.backend.persistence.RedisStreamingStore
import io.github.stream29.kodex.app.backend.persistence.turnStreamingKeyPrefix
import io.github.stream29.kodex.auth.AdminPasswordHash
import io.github.stream29.kodex.auth.AuthReason
import io.github.stream29.kodex.auth.AuthRejected
import io.github.stream29.kodex.auth.CloudTlsConfig
import io.github.stream29.kodex.auth.resolveRoleRedisKeyRoots
import io.github.stream29.kodex.auth.UserPasswordRecord
import io.github.stream29.kodex.auth.UserStore
import io.github.stream29.kodex.backend.http.DeviceTokenRecord
import io.github.stream29.kodex.backend.http.DeviceTokenTarget
import io.github.stream29.kodex.backend.http.IssuedDeviceToken
import io.github.stream29.kodex.env.protocol.EnvironmentId
import io.github.stream29.kodex.env.protocol.TokenRole
import io.github.stream29.kodex.environment.host.PersistedEnvironmentRecord
import io.github.stream29.kodex.identity.ResourceOwner
import io.github.stream29.kodex.identity.ResourceScope
import io.github.stream29.kodex.rpc.models.LoginIdentity
import io.github.stream29.kodex.rpc.models.normalizeDisplayName
import io.github.stream29.kodex.rpc.models.parseLoginIdentity
import io.github.stream29.kodex.openai.client.OpenAiClient
import io.github.stream29.kodex.openai.client.OpenAiClientConfig
import io.github.stream29.kodex.openai.client.OpenAiTransportObserver
import io.github.stream29.kodex.openai.client.contract.OpenAiClient as ModelClient
import io.github.stream29.kodex.utils.coroutines.use
import io.github.stream29.kodex.utils.redis.RedisConnectionConfig
import io.github.stream29.kodex.utils.redis.RedisTlsConfig
import io.github.stream29.kodex.utils.redis.RedisTurnWakeups
import io.github.stream29.kodex.utils.redis.SharedRedisClient
import java.util.concurrent.CountDownLatch
import kotlin.time.Clock
import kotlin.time.Duration.Companion.days
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import org.slf4j.LoggerFactory

private val cliLogger by lazy { KotlinLogging.logger {} }

@OptIn(ExperimentalSerializationApi::class)
private val CliJson: Json = Json {
    prettyPrint = true
    encodeDefaults = true
    explicitNulls = false
}

/** CLI entrypoint for `kodex-cloud-backend`. */
public fun main(args: Array<String>) {
    buildCloudBackendCli().cliktMain(args)
}

internal fun buildCloudBackendCli(serve: ServeCommand = ServeCommand()): CoreCliktCommand =
    KodexCloudBackendCommand().subcommands(
        serve,
        MigrateCommand(),
        PreflightSharedSettingsCommand(),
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

    private val pgPoolMaxSize: Int by option(
        "--pg-pool-max-size", envvar = "KODEX_PG_POOL_MAX_SIZE", help = "Maximum PostgreSQL app pool size",
    ).int().default(PostgresPoolConfig.DefaultAppPoolMaxSize)
    private val pgRoPoolMaxSize: Int? by option(
        "--pg-ro-pool-max-size", envvar = "KODEX_PG_RO_POOL_MAX_SIZE", help = "Maximum read-only pool size (0 disables)",
    ).int()

    protected fun openPostgresDatabase(
        includeReadOnly: Boolean = true,
        role: CloudBackendRole = CloudBackendRole.All,
        socketTimeoutSeconds: Int = 30,
    ): PostgresDatabase {
        CloudBackendBuildInfo.verifyPrePoolVersionResources()
        val ssl = parsePostgresSslMode(pgSslMode)
        val config = PostgresConfig(
            host = pgHost,
            port = pgPort,
            database = pgDatabase,
            schema = pgSchema,
            appVersion = CloudBackendBuildInfo.version,
            sslMode = ssl,
            sslRootCert = pgSslRootCert,
            socketTimeoutSeconds = socketTimeoutSeconds,
        ).withPoolSizes(
            appMaxPoolSize = pgPoolMaxSize,
            readOnlyMaxPoolSize = pgRoPoolMaxSize
                ?: if (role == CloudBackendRole.Worker) 0 else PostgresPoolConfig.DefaultReadOnlyPoolMaxSize,
        )
        val appCreds = PostgresCredentials(username = pgUser, password = pgPassword)
        val roCreds = if (includeReadOnly && config.readOnlyPoolEnabled) {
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

private class MigrateCommand : PostgresCliCommand(name = "migrate") {
    private val pgAppRole: String? by option(
        "--pg-app-role",
        envvar = "KODEX_PG_APP_ROLE",
        help = "Application writer role name (defaults to --pg-user when single-role; pass explicitly when split-role)",
    )
    private val verifyOnly: Boolean by option(
        "--verify-only",
        help = "Verify an existing schema against this artifact's required sparse schema version D without writing (never initializes an empty schema)",
    ).flag(default = false)

    override fun help(context: Context): String =
        "Initialize a truly empty PostgreSQL schema directly to this artifact's required sparse schema version D " +
            "(maintenance=false), or verify an existing D schema idempotently without writing (run with all backends stopped). " +
            "Pass --verify-only to strictly forbid fresh initialization even on an empty schema. " +
            "Automatic upgrades of existing schemas (including legacy33 or older/newer/maintenance schemas) are disabled; " +
            "apply the approved offline paired migration under scripts/maintenance/to-<major>-<minor>-<patch>/ " +
            "(or an approved cumulative contract when spanning multiple structural edges) before verifying with --verify-only."

    override fun run() {
        val resolvedAppRole = pgAppRole?.trim()?.takeIf(String::isNotEmpty) ?: pgUser
        val resolvedRoRole = pgRoUser?.trim()?.takeIf(String::isNotEmpty)
        openPostgresDatabase(
            includeReadOnly = false,
            socketTimeoutSeconds = MigrateSocketTimeoutSeconds,
        ).use { database ->
            migrateKodexPostgresSchema(
                database = database,
                appRole = resolvedAppRole,
                readOnlyRole = resolvedRoRole,
                verifyOnly = verifyOnly,
            )
        }
    }
}

private class PreflightSharedSettingsCommand : PostgresCliCommand(name = "preflight-shared-settings") {
    private val pgAppRole: String? by option(
        "--pg-app-role",
        envvar = "KODEX_PG_APP_ROLE",
        help = "Optional application writer role name for read-only schema_version ACL verification when connecting as a split-role owner",
    )
    private val signedExpectedSource: String? by option(
        "--source",
        metavar = "SIGNED_SOURCE",
        help = "Restricted H3-bound signed source schema version (legacy33 or major.minor.patch); " +
            "must strictly equal this artifact's fixed direct structural predecessor (omit for ordinary same-D preflight)",
    )

    override fun help(context: Context): String =
        "Check stored shared settings against this artifact's target wire budget in a single read-only REPEATABLE READ snapshot " +
            "without writing (row_security=off). Ordinary mode enforces exact target schema version D (maintenance=false); " +
            "pass --source <signed-source> only for H3-bound single-edge preflight against this artifact's fixed direct predecessor."

    override fun run() {
        // This standalone command uses only Clikt output; pool/transaction logs can include raw failures.
        (LoggerFactory.getILoggerFactory() as LoggerContext).stop()
        val mode = try {
            // Verify artifact version resources and bind ordinary / --source mode strictly before opening any pool.
            CloudBackendBuildInfo.verifyPrePoolVersionResources()
            resolveSharedSettingsPreflightMode(signedExpectedSource)
        } catch (_: IllegalArgumentException) {
            throw UsageError(
                "Shared settings preflight rejected --source: must strictly match this artifact's fixed direct structural predecessor.",
            )
        } catch (_: Exception) {
            throw UsageError("Shared settings preflight incomplete. Check the database, schema, version and read access.")
        }
        val resolvedAppRole = pgAppRole?.trim()?.takeIf(String::isNotEmpty)
        val resolvedRoRole = pgRoUser?.trim()?.takeIf(String::isNotEmpty)
        val valid = try {
            openPostgresDatabase(includeReadOnly = false).use { database ->
                preflightSharedSettings(
                    database = database,
                    mode = mode,
                    writerRoleName = resolvedAppRole,
                    customReadOnlyRole = resolvedRoRole,
                ) { scope, key, revision, bytes ->
                    echo(buildJsonObject {
                        put("scope", scope.name.lowercase())
                        put("key", key)
                        put("revision", revision)
                        if (bytes != null) put("bytes", bytes)
                    }.toString(), err = true)
                }
            }
        } catch (_: Exception) {
            throw UsageError("Shared settings preflight incomplete. Check the database, schema, version and read access.")
        }
        if (!valid) throw UsageError("Shared settings preflight rejected one or more layers.")
    }
}

internal class UserCommand : CoreCliktCommand(name = "user") {
    override val printHelpOnEmptyArgs: Boolean = true
    override fun help(context: Context): String = "Provision a tenant or recover a user's password."
    override fun run() = Unit
}

private const val PasswordStdinHelp: String =
    "Read one password line from standard input (never pass the password as an argument)."

internal abstract class UserScopedCommand(name: String) : PostgresCliCommand(name) {
    private val login: String by option("--login", metavar = "USERNAME_OR_EMAIL", help = "Username or email for this operation")
        .required()
    protected val loginIdentity: LoginIdentity
        get() = parseLoginIdentity(login) ?: throw UsageError("Invalid --login.")

    protected fun withAccount(action: (PostgresDatabase, UserStore, UserPasswordRecord) -> Unit) {
        val identity = loginIdentity
        openPostgresDatabase(includeReadOnly = false).use { database ->
            requireKodexPostgresSchema(database)
            val users: UserStore = PostgresUserTenantStore(
                database,
                effects = { _, _, _ -> error("Member deletion is not a local account operation.") },
                onRevoked = {},
            )
            action(database, users, users.readByLogin(identity) ?: throw UsageError("No active account for --login."))
        }
    }
}

private fun readNewPasswordHash(passwordStdin: Boolean): String {
    val password = if (passwordStdin) {
        System.`in`.bufferedReader(Charsets.UTF_8).readLine()?.toCharArray()
    } else {
        val console = System.console()
            ?: throw UsageError("No interactive console. Use --password-stdin.")
        val value = console.readPassword("New password: ")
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

internal class UserInitCommand : PostgresCliCommand(name = "init") {
    override fun help(context: Context): String =
        "Create a new tenant and its first owner without an email address (bind and verify email after sign-in)."
    private val tenantName: String by option("--tenant-name", help = "Tenant display name").required()
    private val username: String by option("--username", help = "Owner username").required()
    private val displayName: String by option("--display-name", help = "Owner display name").required()
    private val passwordStdin: Boolean by option("--password-stdin", help = PasswordStdinHelp).flag()

    override fun run() {
        if (tenantName.trim().isEmpty() || '\u0000' in tenantName) {
            throw UsageError("Expected a valid --tenant-name.")
        }
        val parsedUsername = parseLoginIdentity(username) as? LoginIdentity.Username
            ?: throw UsageError("Invalid --username.")
        val parsedDisplayName = normalizeDisplayName(displayName)
            ?: throw UsageError("Invalid --display-name.")
        val hash = readNewPasswordHash(passwordStdin)
        openPostgresDatabase(includeReadOnly = false).use { database ->
            requireKodexPostgresSchema(database)
            try {
                database.provisionTenantOwner(
                    name = tenantName,
                    username = parsedUsername,
                    email = null,
                    displayName = parsedDisplayName,
                    passwordHash = hash,
                )
            } catch (rejected: AuthRejected) {
                val message = when (rejected.reason) {
                    AuthReason.LOGIN_IDENTITY_UNAVAILABLE -> "Username is already in use."
                    AuthReason.INVALID_INPUT -> "Expected a valid --tenant-name, --username, and --display-name."
                    else -> throw rejected
                }
                throw UsageError(message)
            }
        }
        echo("Tenant and owner created.")
    }
}

internal class UserResetPasswordCommand : UserScopedCommand(name = "reset-password") {
    override fun help(context: Context): String = "Reset a user's password and revoke that user's browser sessions."
    private val passwordStdin: Boolean by option("--password-stdin", help = PasswordStdinHelp).flag()

    override fun run() {
        loginIdentity
        val hash = readNewPasswordHash(passwordStdin)
        withAccount { _, users, account ->
            if (!users.resetPassword(account, hash)) throw UsageError("Account changed; retry password reset.")
        }
        echo("Password reset. Browser sessions revoked.")
    }
}

internal open class ServeCommand(
    private val createClient: (() -> ModelClient)? = null,
) : PostgresCliCommand(name = "serve") {
    override fun help(context: Context): String = "Start the Kodex Cloud JVM Backend server."

    private val roleOption: String by option("--role", envvar = "KODEX_ROLE", help = "api, worker or all").default("all")
    private val workerProbeHost: String by option(
        "--worker-probe-host", envvar = "KODEX_WORKER_PROBE_HOST", help = "Worker-only probe bind host",
    ).default(CloudBackendServerConfig.DefaultWorkerProbeHost)
    private val workerProbePort: Int by option(
        "--worker-probe-port", envvar = "KODEX_WORKER_PROBE_PORT", help = "Worker-only probe bind port",
    ).int().default(CloudBackendServerConfig.DefaultWorkerProbePort)
    private val turnDrainTimeoutMs: Long by option(
        "--turn-drain-timeout-ms", envvar = "KODEX_TURN_DRAIN_TIMEOUT_MS", help = "Grace period for running turns in milliseconds",
    ).long().default(CloudBackendServerConfig.DefaultTurnDrainTimeoutMs)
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
        help = "Canonical public URL (HTTPS required for api and worker)",
    )
    private val publicStaticBaseUrl: String? by option(
        "--public-static-base-url",
        envvar = "KODEX_PUBLIC_STATIC_BASE_URL",
        help = "Optional HTTPS origin for immutable Web and CLI assets (empty disables it)",
    )
    private val staticDir: String? by option(
        "--static-dir",
        envvar = "KODEX_STATIC_DIR",
        help = "Optional external directory for Wasm static files (overrides embedded static/web)",
    )
    private val cliAssetsDir: String? by option(
        "--cli-assets-dir",
        envvar = "KODEX_CLI_ASSETS_DIR",
        help = "Optional local directory for Kodex single-binary CLI assets (raw, .gz, or .zst; omit to serve embedded JAR assets only)",
    )
    private val cliReleaseBaseUrl: String? by option(
        "--cli-release-base-url",
        envvar = "KODEX_CLI_RELEASE_BASE_URL",
        help = "Optional upstream release base URL used to fetch and cache same-named CLI executables when --cli-assets-dir is set (omitted or empty disables fallback)",
    )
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
        help = "Fixed v0.24.0 Redis execution key prefix for distributed TurnStore leases, controls, Watchdog, wakeups, streaming, and events",
    ).default(CloudBackendServerConfig.DefaultTurnKeyPrefix)
    private val turnAdmissionKeyPrefix: String? by option(
        "--turn-admission-key-prefix",
        envvar = "KODEX_TURN_ADMISSION_KEY_PREFIX",
        help = "Preserved stable Redis key prefix for TurnControl admission deduplication keys (mandatory in migration mode)",
    )
    private val envTerminalKeyPrefix: String? by option(
        "--env-terminal-key-prefix",
        envvar = "KODEX_ENV_TERMINAL_KEY_PREFIX",
        help = "Preserved stable Redis key prefix for environment terminal metadata, leases, provenance, and frozen tickets (mandatory in migration mode)",
    )
    private val commandAdmissionNamespace: String? by option(
        "--command-admission-namespace",
        envvar = "KODEX_COMMAND_ADMISSION_NAMESPACE",
        help = "Stable deployment namespace for Redis command admission, ACP, and environment directory keys (mandatory in migration mode)",
    )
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
    private val turnManagedRetentionRaw: String? by option(
        "--turn-managed-retention",
        envvar = EnvTurnManagedRetention,
        help = "Enable managed Redis turn retention (true or false; default false; requires physical Agent existence read)",
    )
    private val openAiWsV2Raw: String? by option(
        "--openai-ws-v2",
        envvar = EnvOpenAiWsV2,
        help = "Enable ChatGPT OAuth Responses WebSocket v2 transport (true or false; default true)",
    )
    private val vapidPublicKey: String? by option(
        "--vapid-public-key",
        envvar = "KODEX_VAPID_PUBLIC_KEY",
        help = "Optional unpadded Base64URL 65-byte P-256 VAPID public key for browser Web Push",
    )
    private val vapidPrivateKey: String? by option(
        "--vapid-private-key",
        envvar = "KODEX_VAPID_PRIVATE_KEY",
        help = "Optional unpadded Base64URL 32-byte P-256 VAPID private key for browser Web Push",
    )
    private val vapidSubject: String? by option(
        "--vapid-subject",
        envvar = "KODEX_VAPID_SUBJECT",
        help = "Optional mailto: or https:// VAPID subject for browser Web Push",
    )
    private val smtpConfig: String? by option(
        "--smtp-config",
        envvar = "KODEX_SMTP_CONFIG",
        help = "Optional path to instance-level SMTP and verification MAC key JSON config (API/All only; omit both to disable)",
    )
    private val migrationDirectiveDir: String? by option(
        "--migration-directive-dir",
        envvar = "KODEX_MIGRATION_DIRECTIVE_DIR",
        help = "Optional read-only ConfigMap projection directory carrying HU39 target-release authorization directive",
    )
    private val migrationStateFile: String? by option(
        "--migration-state-file",
        envvar = "KODEX_MIGRATION_STATE_FILE",
        help = "Optional writable emptyDir state file persisting highest HU39 target-release directive generation",
    )
    private val migrationOperationId: String? by option(
        "--migration-operation-id",
        envvar = "KODEX_MIGRATION_OPERATION_ID",
        help = "Independent HU39 migration operation ID bound to this target-release deployment",
    )
    private val migrationPlanSha256: String? by option(
        "--migration-plan-sha256",
        envvar = "KODEX_MIGRATION_PLAN_SHA256",
        help = "Independent HU39 migration plan SHA-256 bound to this target-release deployment",
    )
    private val expectedArtifactDigest: String? by option(
        "--expected-artifact-digest",
        envvar = "KODEX_EXPECTED_ARTIFACT_DIGEST",
        help = "Independent expected artifact/image digest matched against the projected HU39 target-release directive",
    )
    private val migrationMinGeneration: Long? by option(
        "--migration-min-generation",
        envvar = "KODEX_MIGRATION_MIN_GENERATION",
        help = "Independent minimum authorized HU39 directive generation bound to this target-release deployment",
    ).long()
    private val migrationBootstrapFile: String? by option(
        "--migration-bootstrap-file",
        envvar = "KODEX_MIGRATION_BOOTSTRAP_FILE",
        help = "One-time certified first-start bootstrap anchor file in emptyDir distinguishing first boot from state loss",
    )
    private val expectedTurnAdmissionKeyPrefix: String? by option(
        "--expected-turn-admission-key-prefix",
        envvar = "KODEX_EXPECTED_TURN_ADMISSION_KEY_PREFIX",
        help = "Order-verified stable Redis TurnControl admission key prefix (required in migration mode)",
    )
    private val expectedEnvTerminalKeyPrefix: String? by option(
        "--expected-env-terminal-key-prefix",
        envvar = "KODEX_EXPECTED_ENV_TERMINAL_KEY_PREFIX",
        help = "Order-verified stable Redis env-terminal key prefix (required in migration mode)",
    )
    private val expectedCommandAdmissionNamespace: String? by option(
        "--expected-command-admission-namespace",
        envvar = "KODEX_EXPECTED_COMMAND_ADMISSION_NAMESPACE",
        help = "Order-verified stable Redis command/ACP/env admission namespace (required in migration mode)",
    )

    internal var openAiWsV2Enabled: Boolean = true
        private set

    override fun run() {
        openAiWsV2Enabled = parseOpenAiWsV2Enabled(openAiWsV2Raw)
        val turnManagedRetention = parseTurnManagedRetentionEnabled(turnManagedRetentionRaw)
        val role = CloudBackendRole.entries.singleOrNull { it.wireValue == roleOption }
            ?: throw UsageError("--role must be api, worker or all.")
        val tls = when {
            !role.runsApi -> null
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

        val migrationModeConfigured = migrationDirectiveDir != null ||
            migrationStateFile != null ||
            migrationOperationId != null ||
            migrationPlanSha256 != null ||
            expectedArtifactDigest != null ||
            migrationMinGeneration != null ||
            migrationBootstrapFile != null ||
            expectedTurnAdmissionKeyPrefix != null ||
            expectedEnvTerminalKeyPrefix != null ||
            expectedCommandAdmissionNamespace != null
        val (resolvedRedisRoots, expectedOrderRoots) = resolveCloudRedisKeyRoots(
            migrationModeConfigured = migrationModeConfigured,
            turnKeyPrefix = turnKeyPrefix,
            turnAdmissionKeyPrefix = turnAdmissionKeyPrefix,
            envTerminalKeyPrefix = envTerminalKeyPrefix,
            commandAdmissionNamespace = commandAdmissionNamespace,
            expectedTurnAdmissionKeyPrefix = expectedTurnAdmissionKeyPrefix,
            expectedEnvTerminalKeyPrefix = expectedEnvTerminalKeyPrefix,
            expectedCommandAdmissionNamespace = expectedCommandAdmissionNamespace,
        )

        val serverConfig = CloudBackendServerConfig(
            role = role,
            workerProbeHost = workerProbeHost,
            workerProbePort = workerProbePort,
            turnDrainTimeoutMs = turnDrainTimeoutMs,
            host = host,
            port = port,
            tls = tls,
            trustedProxies = trustedProxies.filter { it.isNotBlank() },
            insecureHttp = insecureHttp,
            publicBaseUrl = publicBaseUrl,
            publicStaticBaseUrl = publicStaticBaseUrl?.takeUnless { it.isBlank() },
            staticDir = staticDir,
            cliAssetsDir = cliAssetsDir?.trim()?.takeIf { it.isNotEmpty() },
            cliReleaseBaseUrl = cliReleaseBaseUrl?.trim()?.takeIf { it.isNotEmpty() },
            sessionTtlSeconds = sessionTtlSeconds,
            turnKeyPrefix = resolvedRedisRoots.turnKeyPrefix,
            turnAdmissionKeyPrefix = resolvedRedisRoots.turnAdmissionKeyPrefix,
            envTerminalKeyPrefix = requireNotNull(resolvedRedisRoots.envTerminalKeyPrefix),
            commandAdmissionNamespace = resolvedRedisRoots.commandAdmissionNamespace,
            expectedOrderRedisRoots = expectedOrderRoots,
            turnLeaseTtlMs = turnLeaseTtlMs,
            turnClaimTtlMs = turnClaimTtlMs,
            turnWatchdogIntervalMs = turnWatchdogIntervalMs,
            turnWakeupPrefetch = turnWakeupPrefetch,
            turnManagedRetention = turnManagedRetention,
            injectKodexSystemPrompt = injectKodexSystemPrompt,
            sseMaxPerCredential = sseMaxPerCredential,
            sseMaxPerInstance = sseMaxPerInstance,
            smtpConfigPath = if (role.runsApi) smtpConfig else null,
        )
        if (role.runsApi) validateTransportConfig(serverConfig)
        val logging = CloudBackendLogging.install(env = { name -> currentContext.readEnvvar(name) })
        try {
            serve(serverConfig)
        } finally {
            logging.close()
        }
    }

    protected open fun serve(serverConfig: CloudBackendServerConfig) {
        val role = serverConfig.role
        val bindHost = if (role.runsApi) host else workerProbeHost
        val bindPort = if (role.runsApi) port else workerProbePort
        val redisConnectionConfig = RedisConnectionConfig(
            uri = redisUri,
            password = redisPassword,
            tls = RedisTlsConfig(
                caCertificatePath = redisTlsCaCert,
                verifyPeer = !redisTlsInsecure,
            ),
        )
        val wakeupStreamKey = RedisTurnWakeups.streamKeyFor(serverConfig.turnKeyPrefix)
        val streamingKeyPrefix = turnStreamingKeyPrefix(serverConfig.turnKeyPrefix)

        cliLogger.info {
            "Starting kodex-cloud-backend role=${role.wireValue} host=$bindHost port=$bindPort tls=${serverConfig.tls != null} " +
                "trustedProxies=${serverConfig.trustedProxies.size} insecureHttp=$insecureHttp " +
                "sseMaxPerCredential=${serverConfig.sseMaxPerCredential} sseMaxPerInstance=${serverConfig.sseMaxPerInstance} " +
                "pg=$pgHost:$pgPort/$pgDatabase redis=$redisConnectionConfig " +
                "turnKeyPrefix=${serverConfig.turnKeyPrefix} turnAdmissionKeyPrefix=${serverConfig.turnAdmissionKeyPrefix} " +
                "envTerminalKeyPrefix=${serverConfig.envTerminalKeyPrefix} wakeupStreamKey=$wakeupStreamKey " +
                "streamingKeyPrefix=$streamingKeyPrefix " +
                "turnManagedRetention=${serverConfig.turnManagedRetention} " +
                "openAiWsV2=$openAiWsV2Enabled smtpConfigured=${serverConfig.smtpConfigPath != null}"
        }

        val telemetryEnabled = System.getenv("KODEX_OTEL_ENABLED").equals("true", ignoreCase = true)
        val telemetry = if (telemetryEnabled) CloudTelemetry.create(
            enabled = true,
            serviceRole = role.wireValue,
            pgCapacityEnabled = role == CloudBackendRole.Worker &&
                System.getenv("KODEX_PG_CAPACITY_ENABLED").equals("true", ignoreCase = true),
            profilingEnabled = System.getenv("KODEX_JFR_PROFILING_ENABLED").equals("true", ignoreCase = true),
            endpoint = System.getenv("KODEX_OTEL_EXPORTER_OTLP_ENDPOINT"),
            bearerToken = System.getenv("KODEX_OTEL_EXPORTER_OTLP_BEARER_TOKEN"),
            version = CloudBackendBuildInfo.version,
            environment = System.getenv("KODEX_DEPLOYMENT_ENVIRONMENT")?.takeIf { it.isNotBlank() } ?: "unknown",
            diagnosticDirectory = System.getenv("KODEX_OTEL_DIAGNOSTIC_DIR")
                ?.trim()
                ?.takeIf { it.isNotEmpty() }
                ?.let(java.nio.file.Path::of)
                ?: java.nio.file.Path.of(System.getProperty("user.home"), ".kodex", "otel-diagnostics"),
            rootSampleRatio = System.getenv("KODEX_OTEL_ROOT_SAMPLE_RATIO")
                ?.trim()
                ?.takeIf { it.isNotEmpty() }
                ?.toDouble()
                ?: 1.0,
        ) else null
        val shutdownComplete = CountDownLatch(1)
        var registeredHook: Thread? = null

        try {
            // Serve owns shutdown; Ktor's independent hook can disconnect tools before their turns drain.
            System.setProperty("io.ktor.server.engine.ShutdownHook", "false")
            val shutdownSignal = CompletableDeferred<Unit>()
            val hook = Thread({
                shutdownSignal.complete(Unit)
                // The JVM may halt as soon as its hooks return, even if the server is still draining.
                shutdownComplete.await()
            }, "kodex-cloud-shutdown")
            Runtime.getRuntime().addShutdownHook(hook)
            registeredHook = hook

            val directiveConfig = TargetReleaseDirectiveConfig(
                directiveDir = migrationDirectiveDir,
                stateFile = migrationStateFile,
                expectedOperationId = migrationOperationId,
                expectedPlanSha256 = migrationPlanSha256,
                expectedArtifactDigest = expectedArtifactDigest,
                expectedMinGeneration = migrationMinGeneration,
                bootstrapAnchorFile = migrationBootstrapFile,
                expectedRedisRoots = serverConfig.expectedOrderRedisRoots,
            )
            val prePoolObservation = TargetReleaseDirectiveGate.validatePrePool(
                config = directiveConfig,
                role = role.wireValue,
                compiledVersion = CloudBackendBuildInfo.version,
            )
            openPostgresDatabase(role = role).use { database ->
                val schemaPhase = requireKodexPostgresSchemaPhase(database)
                TargetReleaseDirectiveGate.verifyPostLockAndPersist(
                    config = directiveConfig,
                    role = role.wireValue,
                    compiledVersion = CloudBackendBuildInfo.version,
                    phase = schemaPhase,
                    prePoolObservation = prePoolObservation,
                )
                if (database.hasReadOnlyPool) verifyReadOnlySqlRole(database, checkNotNull(pgRoUser))
                val managedAgentExists: (suspend (AgentId) -> Boolean)? = if (serverConfig.turnManagedRetention) {
                    database::physicalAgentExists
                } else {
                    null
                }
                SharedRedisClient.open(redisConnectionConfig).use { sharedRedis ->
                    RedisTurnStore(
                        client = sharedRedis,
                        keyPrefix = serverConfig.turnKeyPrefix,
                        wakeupStreamKey = wakeupStreamKey,
                        leaseTtlMs = serverConfig.turnLeaseTtlMs,
                        claimTtlMs = serverConfig.turnClaimTtlMs,
                        agentExists = managedAgentExists,
                        admissionKeyPrefix = serverConfig.turnAdmissionKeyPrefix,
                    ).use { turnStore ->
                        val wakeups = if (role.runsWorker) {
                            RedisTurnWakeups(
                                sharedRedis,
                                wakeupStreamKey,
                                managedRetention = serverConfig.turnManagedRetention,
                            )
                        } else {
                            null
                        }
                        wakeups.use { turnWakeups ->
                            runBlocking {
                                val environmentBridge = CloudEnvironmentRuntimeBridge(
                                    dispatcher = database.ioDispatcher,
                                    sharedRedis = sharedRedis,
                                    database = database,
                                )
                                val streamingStore = RedisStreamingStore(
                                    sharedRedis, turnStore, keyPrefix = streamingKeyPrefix,
                                )
                                val streaming = if (role.runsWorker) CloudTurnStreaming(streamingStore) else null
                                val effectiveCreateClient: () -> ModelClient = createClient ?: {
                                    createCloudOpenAiClient(
                                        responsesWebSocketEnabled = openAiWsV2Enabled,
                                        transportObserver = CloudTelemetry.active()?.transportObserver,
                                    )
                                }
                                val webPushConfig = CloudWebPushConfig.load(
                                    publicKey = vapidPublicKey,
                                    privateKey = vapidPrivateKey,
                                    subject = vapidSubject,
                                    proxyUrl = System.getenv("KODEX_WEB_PUSH_PROXY_URL"),
                                )
                                val pushMode = when {
                                    vapidPublicKey == null && vapidPrivateKey == null && vapidSubject == null -> "disabled"
                                    webPushConfig == null -> "invalid"
                                    webPushConfig.proxy == null -> "direct"
                                    else -> "proxy"
                                }
                                cliLogger.info { "Web Push: $pushMode" }
                                try {
                                    val assembly = CloudBackendAssembly(
                                        scope = this,
                                        protocolVersion = CloudBackendBuildInfo.version,
                                        config = serverConfig,
                                        database = database,
                                        createClient = effectiveCreateClient,
                                        checkAdmission = { if (shutdownSignal.isCompleted) throw BackendStopping() },
                                        checkRedisReady = CloudRedisReadiness(sharedRedis)::check,
                                        sharedRedis = sharedRedis,
                                        environmentBridge = environmentBridge,
                                        turnStore = turnStore,
                                        turnWakeupSource = turnWakeups?.asTurnWakeupSource(),
                                        turnStreaming = streaming,
                                        streamingReader = if (role.runsApi) StreamingContentReader(streamingStore::follow) else null,
                                        webPushConfig = webPushConfig,
                                    )
                                    assembly.use { backend ->
                                        shutdownSignal.invokeOnCompletion { backend.beginDrain() }
                                        backend.assemble { handle ->
                                            val scheme = if (handle.isTls) "https" else "http"
                                            cliLogger.info {
                                                "kodex-cloud-backend ${role.wireValue} listening on $scheme://$bindHost:${handle.boundPort}"
                                            }
                                            shutdownSignal.await()
                                        }
                                    }
                                } finally {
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
                registeredHook?.let { hook ->
                    runCatching { Runtime.getRuntime().removeShutdownHook(hook) }
                }
            }
        }
    }
}

internal class TokenCommand : CoreCliktCommand(name = "token") {
    override val printHelpOnEmptyArgs: Boolean = true

    override fun help(context: Context): String = "Manage cloud backend device tokens."

    override fun run() = Unit
}

internal class TokenCreateCommand : UserScopedCommand(name = "create") {
    override fun help(context: Context): String = "Create a new device token and print its plaintext secret once."

    private val label: String by option("--label", help = "Human-readable token label").required()
    private val roleOption: String by option(
        "--role",
        help = "Token role (frontend or agent)",
    ).default("frontend")
    private val boundEnvironmentIdOption: String? by option(
        "--environment-id",
        help = "Existing registered environment ID (required for --role agent)",
    )
    private val scopeOption: String by option("--scope", help = "Environment owner: user or tenant").default("user")
    private val expiresDays: Long? by option("--expires-days", help = "Optional lifetime in days").long()

    override fun run() {
        val role = parseCliTokenRole(roleOption)
        val target = DeviceTokenTarget.parse(
            if (role == TokenRole.EnvironmentAgent) "agent" else "frontend", label, boundEnvironmentIdOption,
        ) ?: throw UsageError("Invalid label or --environment-id for this token role.")
        val scope = when (scopeOption) {
            "user" -> ResourceScope.User
            "tenant" -> ResourceScope.Tenant
            else -> throw UsageError("Expected --scope user|tenant.")
        }
        val expiresAt = expiresDays?.let { days ->
            require(days > 0L) { "--expires-days must be positive." }
            Clock.System.now() + days.days
        }
        withAccount { database, users, account ->
            val store = PostgresAuthTokenStore(database)
            val issued = users.issueIfUnchanged(account) { store.issueToken(this, target, scope, expiresAt) }
                ?: throw UsageError("Account changed or token target is unavailable for this scope.")
            echo(CliJson.encodeToString(IssuedDeviceToken.serializer(), issued))
        }
    }
}

internal class EnvCommand : CoreCliktCommand(name = "env") {
    override val printHelpOnEmptyArgs: Boolean = true

    override fun help(context: Context): String = "Inspect and revoke registered cloud execution environments."

    override fun run() = Unit
}

internal class EnvListCommand : UserScopedCommand(name = "list") {
    override fun help(context: Context): String = "List registered execution environments from PostgreSQL."

    override fun run() {
        withAccount { database, _, account ->
            val environments = PostgresEnvironmentStore(database).listVisibleEnvironments(account.user)
            val payload = JsonArray(environments.map(PersistedEnvironmentRecord::toCliJson))
            echo(CliJson.encodeToString(JsonArray.serializer(), payload))
        }
    }
}

private fun PersistedEnvironmentRecord.toCliJson(): JsonObject {
    val ownerScope = when (owner) {
        is ResourceOwner.User -> "user"
        is ResourceOwner.Tenant -> "tenant"
        ResourceOwner.Platform -> "platform"
    }
    return JsonObject(
        CliJson.encodeToJsonElement(PersistedEnvironmentRecord.serializer(), this).jsonObject +
            ("owner" to JsonPrimitive(ownerScope)),
    )
}

internal class EnvRevokeCommand : UserScopedCommand(name = "revoke") {
    override fun help(context: Context): String =
        "Revoke an execution environment and all EnvironmentAgent tokens bound to it."

    private val environmentId: String by option("--id", help = "Environment ID to revoke").required()

    override fun run() {
        val envId = EnvironmentId(environmentId.trim())
        withAccount { database, _, account ->
            val revoked = PostgresEnvironmentStore(database)
                .revokeEnvironmentAndTokens(account.user, null, envId, PostgresAuthTokenStore(database)).first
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

internal class TokenListCommand : UserScopedCommand(name = "list") {
    override fun help(context: Context): String = "List cloud device token metadata (never displays token secrets or hashes)."

    override fun run() {
        withAccount { database, _, account ->
            val store = PostgresAuthTokenStore(database)
            val tokens = store.listTokens(account.user)
            echo(CliJson.encodeToString(ListSerializer(DeviceTokenRecord.serializer()), tokens))
        }
    }
}

internal class TokenRevokeCommand : UserScopedCommand(name = "revoke") {
    override fun help(context: Context): String = "Revoke a device token by ID and invalidate all derived browser sessions."

    private val tokenId: String by option("--id", help = "Device token ID to revoke").required()

    override fun run() {
        withAccount { database, _, account ->
            val store = PostgresAuthTokenStore(database)
            val revoked = store.revokeToken(account.user, tokenId)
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

internal const val EnvTurnManagedRetention: String = "KODEX_TURN_MANAGED_RETENTION"

internal fun parseTurnManagedRetentionEnabled(raw: String?): Boolean {
    if (raw == null) return false
    return when (raw.trim().lowercase()) {
        "true" -> true
        "false" -> false
        else -> throw IllegalArgumentException(
            "Invalid $EnvTurnManagedRetention value '${raw.take(64)}'; expected 'true' or 'false'.",
        )
    }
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
    responsesWebSocketEnabled: Boolean = true,
    transportObserver: OpenAiTransportObserver? = null,
): OpenAiClient = OpenAiClient(
    config = createCloudOpenAiClientConfig(responsesWebSocketEnabled = responsesWebSocketEnabled),
    transportObserver = transportObserver,
)

/**
 * Resolves and validates Cloud Redis key roots (`P1-09`):
 * - Always enforces fixed v0.24.0 execution root (`v24:kodex:turn`) and derived streams.
 * - When [migrationModeConfigured] is `true`, refuses startup if ANY actual stable root
 *   (`--turn-admission-key-prefix`, `--env-terminal-key-prefix`, `--command-admission-namespace`)
 *   or ANY independent order-verified stable root (`--expected-*`) is omitted, blank, or mismatched
 *   (never silently falls back to defaults).
 */
internal fun resolveCloudRedisKeyRoots(
    migrationModeConfigured: Boolean,
    turnKeyPrefix: String,
    turnAdmissionKeyPrefix: String?,
    envTerminalKeyPrefix: String?,
    commandAdmissionNamespace: String?,
    expectedTurnAdmissionKeyPrefix: String?,
    expectedEnvTerminalKeyPrefix: String?,
    expectedCommandAdmissionNamespace: String?,
): Pair<ExpectedRedisKeyRoots, ExpectedRedisKeyRoots?> = resolveRoleRedisKeyRoots(
    migrationModeConfigured = migrationModeConfigured,
    requireEnvTerminal = true,
    turnKeyPrefix = turnKeyPrefix,
    turnAdmissionKeyPrefix = turnAdmissionKeyPrefix,
    envTerminalKeyPrefix = envTerminalKeyPrefix,
    commandAdmissionNamespace = commandAdmissionNamespace,
    expectedTurnAdmissionKeyPrefix = expectedTurnAdmissionKeyPrefix,
    expectedEnvTerminalKeyPrefix = expectedEnvTerminalKeyPrefix,
    expectedCommandAdmissionNamespace = expectedCommandAdmissionNamespace,
)
