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
    public val poolName: String = "kodex-pg-app",
    public val maximumPoolSize: Int = 10,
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
}

/**
 * Credential-free PostgreSQL connection and pool configuration.
 *
 * When [sslMode] is [PostgresSslMode.VerifyCa] or [PostgresSslMode.VerifyFull] and [sslRootCert] is `null`,
 * pgjdbc is configured to trust the JVM/system default truststore (`sslrootcert=system`).
 */
public data class PostgresConfig(
    public val host: String,
    public val port: Int = 5432,
    public val database: String,
    public val schema: String = "public",
    public val sslMode: PostgresSslMode = PostgresSslMode.VerifyFull,
    public val sslRootCert: String? = null,
    public val channelBinding: PostgresChannelBinding = PostgresChannelBinding.Prefer,
    public val applicationName: String = "kodex-backend",
    public val connectTimeoutSeconds: Int = 10,
    public val socketTimeoutSeconds: Int = 30,
    public val appPool: PostgresPoolConfig = PostgresPoolConfig(poolName = "kodex-pg-app"),
    public val readOnlyPool: PostgresPoolConfig = PostgresPoolConfig(
        poolName = "kodex-pg-ro",
        maximumPoolSize = PostgresAgentSqlMaxConcurrentQueries,
        minimumIdle = 2,
    ),
) {
    init {
        require(host.isNotBlank()) { "PostgreSQL host must not be blank." }
        require(port in 1..65535) { "PostgreSQL port must be in 1..65535: $port" }
        require(database.isNotBlank()) { "PostgreSQL database name must not be blank." }
        require(schema.isNotBlank()) { "PostgreSQL schema name must not be blank." }
        require(connectTimeoutSeconds >= 1) { "connectTimeoutSeconds must be >= 1: $connectTimeoutSeconds" }
        require(socketTimeoutSeconds >= 0) { "socketTimeoutSeconds must be >= 0: $socketTimeoutSeconds" }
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
