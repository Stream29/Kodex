package io.github.stream29.kodex.agentstorage.postgres

/** PostgreSQL TLS mode passed to pgjdbc (`sslmode`). */
public enum class PostgresSslMode(public val wireValue: String) {
    Disable("disable"),
    Require("require"),
    VerifyCa("verify-ca"),
    VerifyFull("verify-full"),
}

/** PostgreSQL SCRAM channel binding mode passed to pgjdbc (`channelBinding`). */
public enum class PostgresChannelBinding(public val wireValue: String) {
    Disable("disable"),
    Prefer("prefer"),
    Require("require"),
}

/**
 * PostgreSQL role credentials separated from [PostgresConfig].
 *
 * [toString] always redacts [password] so credentials never leak into logs or diagnostics.
 */
public class PostgresCredentials(
    public val username: String,
    public val password: String,
) {
    init {
        require(username.isNotBlank()) { "PostgreSQL username must not be blank." }
    }

    override fun equals(other: Any?): Boolean =
        this === other || (other is PostgresCredentials && username == other.username && password == other.password)

    override fun hashCode(): Int = 31 * username.hashCode() + password.hashCode()

    override fun toString(): String = "PostgresCredentials(username=$username, password=<redacted>)"
}

/** HikariCP sizing and timeout settings for one PostgreSQL connection pool. */
public data class PostgresPoolConfig(
    public val poolName: String = DefaultAppPoolName,
    public val maximumPoolSize: Int = DefaultAppPoolMaxSize,
    public val minimumIdle: Int = maximumPoolSize,
    public val connectionTimeoutMillis: Long = 10_000L,
    public val idleTimeoutMillis: Long = 600_000L,
    public val maxLifetimeMillis: Long = 1_800_000L,
    public val keepaliveTimeMillis: Long = 120_000L,
    public val leakDetectionThresholdMillis: Long = 0L,
) {
    init {
        require(poolName.isNotBlank()) { "Pool name must not be blank." }
        require(maximumPoolSize >= 1) { "maximumPoolSize must be >= 1: $maximumPoolSize" }
        require(minimumIdle in 0..maximumPoolSize) { "minimumIdle must be in 0..$maximumPoolSize: $minimumIdle" }
        require(connectionTimeoutMillis >= 250L) { "connectionTimeoutMillis must be >= 250: $connectionTimeoutMillis" }
        require(idleTimeoutMillis >= 0L) { "idleTimeoutMillis must be >= 0: $idleTimeoutMillis" }
        require(maxLifetimeMillis >= 0L) { "maxLifetimeMillis must be >= 0: $maxLifetimeMillis" }
        require(keepaliveTimeMillis >= 0L) { "keepaliveTimeMillis must be >= 0: $keepaliveTimeMillis" }
        require(leakDetectionThresholdMillis >= 0L) { "leakDetectionThresholdMillis must be >= 0: $leakDetectionThresholdMillis" }
    }

    public companion object {
        public const val DefaultAppPoolName: String = "kodex-pg-app"
        public const val DefaultReadOnlyPoolName: String = "kodex-pg-ro"
        public const val DefaultAppPoolMaxSize: Int = 10
        public const val DefaultReadOnlyPoolMaxSize: Int = PostgresAgentSqlMaxConcurrentQueries
        public const val DefaultReadOnlyPoolMinIdle: Int = 2

        /** Creates an app-role Hikari pool configuration with the given [maximumPoolSize]. */
        public fun app(
            maximumPoolSize: Int = DefaultAppPoolMaxSize,
            minimumIdle: Int = maximumPoolSize,
        ): PostgresPoolConfig = PostgresPoolConfig(
            poolName = DefaultAppPoolName,
            maximumPoolSize = maximumPoolSize,
            minimumIdle = minimumIdle,
        )

        /** Creates a read-only Hikari pool configuration with [minimumIdle] clamped to [maximumPoolSize]. */
        public fun readOnly(
            maximumPoolSize: Int = DefaultReadOnlyPoolMaxSize,
            minimumIdle: Int = minOf(DefaultReadOnlyPoolMinIdle, maximumPoolSize),
        ): PostgresPoolConfig = PostgresPoolConfig(
            poolName = DefaultReadOnlyPoolName,
            maximumPoolSize = maximumPoolSize,
            minimumIdle = minimumIdle,
        )
    }
}

private val CanonicalPostgresAppVersionRegex: Regex =
    Regex("""^(?:0|[1-9][0-9]*)\.(?:0|[1-9][0-9]*)\.(?:0|[1-9][0-9]*)$""")

/** Validates that [raw] is a strict canonical `X.Y.Z` compiled application version with no fallback or parameters. */
public fun requireCanonicalPostgresAppVersion(raw: String, source: String = "appVersion"): String {
    require(CanonicalPostgresAppVersionRegex.matches(raw)) {
        "PostgreSQL $source must be a canonical X.Y.Z version, got '$raw'."
    }
    return raw
}

private fun requireSafeJdbcUrlComponent(name: String, value: String) {
    require(value.isNotBlank()) { "PostgreSQL $name must not be blank." }
    require(value.none { ch -> ch <= ' ' || ch == '\u007F' || ch in "?&=/#%" }) {
        "PostgreSQL $name must not contain URL parameter delimiters or control characters."
    }
}

/**
 * Credential-free PostgreSQL connection and pool configuration.
 *
 * When [sslMode] is [PostgresSslMode.VerifyCa] or [PostgresSslMode.VerifyFull] and [sslRootCert] is `null`,
 * pgjdbc is configured to trust the JVM/system default truststore (`sslrootcert=system`).
 *
 * [appVersion] is mandatory and sent on every physical connection via pgjdbc startup `options`
 * (`-c kodex.app_version=<V>`). Fallbacks and JDBC URL parameter overrides are rejected.
 *
 * Set [readOnlyPoolEnabled] to `false` (or call [withPoolSizes] with `readOnlyMaxPoolSize = 0`) for
 * worker-only roles that do not open the dedicated read-only SQL pool; callers opening
 * [PostgresDatabase] omit `readOnlyCredentials` when [readOnlyPoolEnabled] is `false`.
 */
public data class PostgresConfig(
    public val host: String,
    public val port: Int = 5432,
    public val database: String,
    public val schema: String = "public",
    public val appVersion: String,
    public val sslMode: PostgresSslMode = PostgresSslMode.VerifyFull,
    public val sslRootCert: String? = null,
    public val channelBinding: PostgresChannelBinding = PostgresChannelBinding.Prefer,
    public val applicationName: String = "kodex-backend",
    public val connectTimeoutSeconds: Int = 10,
    public val socketTimeoutSeconds: Int = 30,
    public val appPool: PostgresPoolConfig = PostgresPoolConfig.app(),
    public val readOnlyPool: PostgresPoolConfig = PostgresPoolConfig.readOnly(),
    public val readOnlyPoolEnabled: Boolean = true,
) {
    /** Effective HikariCP maximum pool size for the primary app pool. */
    public val appMaxPoolSize: Int
        get() = appPool.maximumPoolSize

    /** Effective HikariCP maximum pool size for the read-only pool, or `0` when disabled. */
    public val readOnlyMaxPoolSize: Int
        get() = if (readOnlyPoolEnabled) readOnlyPool.maximumPoolSize else 0

    init {
        requireSafeJdbcUrlComponent("host", host)
        require(port in 1..65535) { "PostgreSQL port must be in 1..65535: $port" }
        requireSafeJdbcUrlComponent("database", database)
        requireSafeJdbcUrlComponent("schema", schema)
        requireCanonicalPostgresAppVersion(appVersion)
        require(connectTimeoutSeconds >= 1) { "connectTimeoutSeconds must be >= 1: $connectTimeoutSeconds" }
        require(socketTimeoutSeconds >= 0) { "socketTimeoutSeconds must be >= 0: $socketTimeoutSeconds" }
    }

    /**
     * Returns a copy sized to [appMaxPoolSize] and [readOnlyMaxPoolSize].
     * Passing `readOnlyMaxPoolSize = 0` disables the read-only pool ([readOnlyPoolEnabled] = `false`).
     */
    public fun withPoolSizes(
        appMaxPoolSize: Int = this.appMaxPoolSize,
        readOnlyMaxPoolSize: Int = this.readOnlyMaxPoolSize,
    ): PostgresConfig {
        require(appMaxPoolSize >= 1) { "appMaxPoolSize must be >= 1: $appMaxPoolSize" }
        require(readOnlyMaxPoolSize >= 0) { "readOnlyMaxPoolSize must be >= 0: $readOnlyMaxPoolSize" }
        val nextAppMinIdle = if (appPool.minimumIdle == appPool.maximumPoolSize) {
            appMaxPoolSize
        } else {
            minOf(appPool.minimumIdle, appMaxPoolSize)
        }
        val nextAppPool = appPool.copy(
            maximumPoolSize = appMaxPoolSize,
            minimumIdle = nextAppMinIdle,
        )
        val nextReadOnlyPool = if (readOnlyMaxPoolSize > 0) {
            readOnlyPool.copy(
                maximumPoolSize = readOnlyMaxPoolSize,
                minimumIdle = minOf(readOnlyPool.minimumIdle, readOnlyMaxPoolSize),
            )
        } else {
            readOnlyPool
        }
        return copy(
            appPool = nextAppPool,
            readOnlyPool = nextReadOnlyPool,
            readOnlyPoolEnabled = readOnlyMaxPoolSize > 0,
        )
    }
}

/** Structured classification of PostgreSQL `SQLSTATE` error codes. */
public enum class PostgresErrorKind {
    UniqueViolation,
    ForeignKeyViolation,
    CheckViolation,
    NotNullViolation,
    QueryCanceled,
    LockNotAvailable,
    SerializationFailure,
    DeadlockDetected,
    ConnectionException,
    InsufficientPrivilege,
    ReadOnlySqlTransaction,
    SyntaxOrAccessError,
    DataException,
    Other,
}

/** Structured PostgreSQL exception carrying the classified [kind] and raw [sqlState] without leaking credentials. */
public class PostgresFailure(
    public val kind: PostgresErrorKind,
    public val sqlState: String?,
    message: String,
    cause: Throwable? = null,
) : RuntimeException(message, cause)
