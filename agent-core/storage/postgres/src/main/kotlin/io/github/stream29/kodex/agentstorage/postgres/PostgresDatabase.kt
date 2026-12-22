package io.github.stream29.kodex.agentstorage.postgres

import io.github.stream29.kodex.eventbus.postgres.EventDatabase
import io.github.stream29.kodex.eventbus.postgres.AgentTxLockPort
import com.zaxxer.hikari.HikariConfig
import com.zaxxer.hikari.HikariDataSource
import com.zaxxer.hikari.SQLExceptionOverride
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.ExecutorCoroutineDispatcher
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import org.jetbrains.exposed.v1.core.DatabaseConfig
import org.jetbrains.exposed.v1.core.vendors.PostgreSQLDialect
import org.jetbrains.exposed.v1.jdbc.Database
import org.jetbrains.exposed.v1.jdbc.JdbcTransaction
import org.jetbrains.exposed.v1.jdbc.transactions.TransactionManager
import org.jetbrains.exposed.v1.jdbc.transactions.inTopLevelTransaction
import org.postgresql.util.PSQLException
import java.sql.SQLException
import java.util.concurrent.Executors

/**
 * Dual-pool PostgreSQL database handle backed by HikariCP (`kodex_app` primary pool + optional
 * dedicated read-only `kodex_sql_ro` pool for `kodex agent sql`), JetBrains Exposed [Database],
 * and a managed Java 25 Virtual Thread [ioDispatcher].
 */
public class PostgresDatabase internal constructor(
    public val config: PostgresConfig,
    internal val appDataSource: HikariDataSource,
    internal val readOnlyDataSource: HikariDataSource?,
    internal val secrets: List<String>,
) : EventDatabase, AutoCloseable {
    override val agentLocks: AgentTxLockPort get() = PostgresAgentTransactions
    override val schema: String get() = config.schema
    override val poolSize: Int get() = config.appPool.maximumPoolSize

    private val virtualThreadDispatcher: ExecutorCoroutineDispatcher =
        Executors.newThreadPerTaskExecutor(
            Thread.ofVirtual().name("kodex-pg-vt-", 0).factory(),
        ).asCoroutineDispatcher()

    /** Managed Java 25 Virtual Thread dispatcher for blocking JDBC operations on this database. */
    override val ioDispatcher: CoroutineDispatcher
        get() = virtualThreadDispatcher

    /** App-role JDBC DataSource for direct SQL stores sharing this pool. */
    override val jdbcDataSource: javax.sql.DataSource
        get() = appDataSource

    /** Maps a PostgreSQL/JDBC failure using this database's configured secret redaction list. */
    public fun mapJdbcFailure(error: Throwable): PostgresFailure = mapPostgresException(error, secrets)

    public val hasReadOnlyPool: Boolean
        get() = readOnlyDataSource != null

    public val exposedDatabase: Database = Database.connect(
        datasource = appDataSource,
        databaseConfig = DatabaseConfig {
            defaultMaxAttempts = 1
            explicitDialect = PostgreSQLDialect()
        },
    )

    /**
     * Runs [block] inside a top-level ACID PostgreSQL [JdbcTransaction] bound to [exposedDatabase],
     * mapping PostgreSQL/JDBC failures to [PostgresFailure] with secret redaction.
     */
    public fun <T> transaction(block: JdbcTransaction.() -> T): T {
        return try {
            inTopLevelTransaction(db = exposedDatabase) {
                block()
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: PostgresFailure) {
            throw error
        } catch (error: SQLException) {
            throw mapPostgresException(error, secrets)
        } catch (error: Throwable) {
            if (findSqlException(error) != null || hasConnectionCause(error)) {
                throw mapPostgresException(error, secrets)
            }
            throw error
        }
    }

    /**
     * Suspends onto [ioDispatcher] (Java 25 Virtual Threads) and runs [block] inside a top-level
     * ACID PostgreSQL [JdbcTransaction].
     *
     * [block] is non-suspending so a checked-out HikariCP JDBC connection can never be held open
     * across an external coroutine suspension point.
     */
    override suspend fun <T> suspendTransaction(block: JdbcTransaction.() -> T): T =
        suspendTransaction(ioDispatcher, block)

    /**
     * Suspends onto [dispatcher] and runs [block] inside a top-level ACID PostgreSQL [JdbcTransaction].
     */
    override suspend fun <T> suspendTransaction(
        dispatcher: CoroutineDispatcher,
        block: JdbcTransaction.() -> T,
    ): T {
        currentCoroutineContext().ensureActive()
        return withContext(dispatcher) {
            transaction(block)
        }
    }

    public override fun close() {
        var firstFailure: Throwable? = null
        runCatching { TransactionManager.closeAndUnregister(exposedDatabase) }.onFailure {
            firstFailure = it
        }
        readOnlyDataSource?.let { ro ->
            runCatching { ro.close() }.onFailure {
                if (firstFailure == null) firstFailure = it else firstFailure.addSuppressed(it)
            }
        }
        runCatching { appDataSource.close() }.onFailure {
            if (firstFailure == null) firstFailure = it else firstFailure.addSuppressed(it)
        }
        runCatching { virtualThreadDispatcher.close() }.onFailure {
            if (firstFailure == null) firstFailure = it else firstFailure.addSuppressed(it)
        }
        firstFailure?.let { throw it }
    }

    public companion object {
        /**
         * Opens the primary HikariCP pool using [appCredentials] and, when [readOnlyCredentials] is
         * provided, opens a separate read-only HikariCP pool configured with `preferQueryMode=extended`.
         */
        public fun open(
            config: PostgresConfig,
            appCredentials: PostgresCredentials,
            readOnlyCredentials: PostgresCredentials? = null,
        ): PostgresDatabase {
            val secrets = listOfNotNull(
                appCredentials.password.takeIf(String::isNotEmpty),
                readOnlyCredentials?.password?.takeIf(String::isNotEmpty),
            )
            val appDs = createDataSource(
                config = config,
                credentials = appCredentials,
                poolConfig = config.appPool,
                readOnly = false,
                secrets = secrets,
            )
            val roDs = if (readOnlyCredentials != null) {
                try {
                    createDataSource(
                        config = config,
                        credentials = readOnlyCredentials,
                        poolConfig = config.readOnlyPool,
                        readOnly = true,
                        secrets = secrets,
                    )
                } catch (failure: Throwable) {
                    runCatching { appDs.close() }
                    throw failure
                }
            } else {
                null
            }
            return PostgresDatabase(
                config = config,
                appDataSource = appDs,
                readOnlyDataSource = roDs,
                secrets = secrets,
            )
        }
    }
}

private object ReadOnlyExceptionOverride : SQLExceptionOverride {
    override fun adjudicate(sqlException: SQLException): SQLExceptionOverride.Override =
        if (sqlException is PSQLException &&
            sqlException.sqlState == "0A000" &&
            sqlException.serverErrorMessage?.severity == "ERROR" &&
            sqlException.nextException == null &&
            sqlException.cause == null &&
            sqlException.suppressed.isEmpty()
        ) {
            SQLExceptionOverride.Override.DO_NOT_EVICT
        } else {
            SQLExceptionOverride.Override.CONTINUE_EVICT
        }
}

private fun createDataSource(
    config: PostgresConfig,
    credentials: PostgresCredentials,
    poolConfig: PostgresPoolConfig,
    readOnly: Boolean,
    secrets: List<String>,
): HikariDataSource {
    val hikari = HikariConfig().apply {
        jdbcUrl = "jdbc:postgresql://${config.host}:${config.port}/${config.database}"
        username = credentials.username
        password = credentials.password
        poolName = poolConfig.poolName
        maximumPoolSize = poolConfig.maximumPoolSize
        minimumIdle = poolConfig.minimumIdle
        connectionTimeout = poolConfig.connectionTimeoutMillis
        idleTimeout = poolConfig.idleTimeoutMillis
        maxLifetime = poolConfig.maxLifetimeMillis
        if (poolConfig.keepaliveTimeMillis >= 30_000L &&
            (poolConfig.maxLifetimeMillis == 0L || poolConfig.maxLifetimeMillis > poolConfig.keepaliveTimeMillis)
        ) {
            keepaliveTime = poolConfig.keepaliveTimeMillis
        }
        leakDetectionThreshold = poolConfig.leakDetectionThresholdMillis
        isReadOnly = readOnly
        isAutoCommit = !readOnly
        addDataSourceProperty("reWriteBatchedInserts", "true")
        addDataSourceProperty("tcpKeepAlive", "true")
        addDataSourceProperty("sslmode", config.sslMode.wireValue)
        if (config.sslRootCert != null) {
            addDataSourceProperty("sslrootcert", config.sslRootCert)
        } else if (config.sslMode == PostgresSslMode.VerifyCa || config.sslMode == PostgresSslMode.VerifyFull) {
            addDataSourceProperty("sslrootcert", "system")
        }
        addDataSourceProperty("channelBinding", config.channelBinding.wireValue)
        addDataSourceProperty("ApplicationName", config.applicationName)
        addDataSourceProperty("connectTimeout", config.connectTimeoutSeconds.toString())
        addDataSourceProperty("socketTimeout", config.socketTimeoutSeconds.toString())
        addDataSourceProperty("currentSchema", config.schema)
        if (readOnly) {
            addDataSourceProperty("preferQueryMode", "extended")
            addDataSourceProperty("options", "-c default_transaction_read_only=on")
            exceptionOverride = ReadOnlyExceptionOverride
        }
    }
    return try {
        HikariDataSource(hikari)
    } catch (error: Throwable) {
        throw mapPostgresException(error, secrets)
    }
}
