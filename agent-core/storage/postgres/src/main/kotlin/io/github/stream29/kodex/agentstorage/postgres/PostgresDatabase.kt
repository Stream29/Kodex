package io.github.stream29.kodex.agentstorage.postgres

import io.github.stream29.kodex.scheduler.postgres.CommitHints
import io.github.stream29.kodex.eventbus.postgres.EventDatabase
import io.github.stream29.kodex.eventbus.postgres.AgentTxLockPort
import io.github.stream29.kodex.utils.coroutines.StorageHandoff
import io.github.stream29.kodex.utils.coroutines.StorageHandoffObserver
import com.zaxxer.hikari.HikariConfig
import com.zaxxer.hikari.HikariDataSource
import com.zaxxer.hikari.SQLExceptionOverride
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.ExecutorCoroutineDispatcher
import kotlinx.coroutines.Job
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import org.jetbrains.exposed.v1.core.DatabaseConfig
import org.jetbrains.exposed.v1.core.Key
import org.jetbrains.exposed.v1.core.vendors.PostgreSQLDialect
import org.jetbrains.exposed.v1.jdbc.Database
import org.jetbrains.exposed.v1.jdbc.JdbcTransaction
import org.jetbrains.exposed.v1.jdbc.transactions.TransactionManager
import org.jetbrains.exposed.v1.jdbc.transactions.inTopLevelTransaction
import org.postgresql.util.PSQLException
import java.sql.Connection
import java.sql.SQLException
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicReference
import javax.sql.DataSource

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

    private val virtualThreadDispatcher: ExecutorCoroutineDispatcher =
        Executors.newThreadPerTaskExecutor(
            Thread.ofVirtual().name("kodex-pg-vt-", 0).factory(),
        ).asCoroutineDispatcher()

    /** Managed Java 25 Virtual Thread dispatcher for blocking JDBC operations on this database. */
    override val ioDispatcher: CoroutineDispatcher
        get() = virtualThreadDispatcher

    private class Binding(val offer: (CommitHints) -> Unit)
    private val receiver = AtomicReference<Binding?>()
    private val storageHandoffListeners = CopyOnWriteArrayList<() -> Unit>()
    private val pinnedExpectedSchemaVersion = AtomicReference<Triple<Int, Int, Int>?>(null)

    /**
     * Pins the artifact's expected final three-part schema version `D` (e.g. `0.24.0`) for
     * per-transaction R8 `L`/`F` verification after startup schema validation succeeds.
     */
    public fun pinExpectedSchemaVersion(major: Int, minor: Int, patch: Int) {
        require(major >= 0 && minor >= 0 && patch >= 0) {
            "Expected schema version must be non-negative: $major.$minor.$patch"
        }
        pinnedExpectedSchemaVersion.set(Triple(major, minor, patch))
    }

    /** Registers a non-blocking, idempotent listener invoked when the primary pool observes `KD426`. */
    public fun registerStorageHandoffListener(listener: () -> Unit): AutoCloseable {
        storageHandoffListeners.add(listener)
        return AutoCloseable { storageHandoffListeners.remove(listener) }
    }

    internal fun notifyStorageHandoff() {
        for (listener in storageHandoffListeners) {
            runCatching { listener() }
        }
    }

    /** Exactly one owner. Its callback must only enqueue, never perform IO. */
    public fun bindCommitHints(offer: (CommitHints) -> Unit): AutoCloseable {
        val binding = Binding(offer)
        check(receiver.compareAndSet(null, binding)) { "Database already has a commit hint receiver." }
        return AutoCloseable { receiver.compareAndSet(binding, null) }
    }

    private class Attempt<T>(val result: T, val binding: Binding?, val hints: CommitHints?)

    private fun <T> JdbcTransaction.attempt(block: JdbcTransaction.() -> T): Attempt<T> {
        val binding = receiver.get() ?: return Attempt(block(), null, null)
        val hints = CommitHints()
        return Attempt(hints.collect(this, block), binding, hints)
    }

    private fun <T> Attempt<T>.committed(): T {
        val bound = binding
        val batch = hints
        if (bound != null && bound === receiver.get() && batch != null) {
            runCatching { bound.offer(batch) }
        }
        return result
    }

    /**
     * For raw-JDBC commit paths (such as interactive control admission) strictly after `jdbc.commit()`.
     * Populates a fresh [CommitHints] batch and enqueues it non-blockingly to the bound receiver;
     * never performs I/O or alters the committed business result on hint failure.
     */
    public fun offerCommitHintsAfterCommit(populate: CommitHints.() -> Unit) {
        val bound = receiver.get() ?: return
        runCatching {
            val batch = CommitHints().apply(populate)
            bound.offer(batch)
        }
    }

    /** For raw-JDBC commit paths (such as interactive control admission) strictly after `jdbc.commit()`. */
    public fun offerCatalogHintAfterCommit(key: String?) {
        offerCommitHintsAfterCommit { addCatalogKey(key) }
    }

    /** Maps a PostgreSQL/JDBC failure using this database's configured secret redaction list. */
    public fun mapJdbcFailure(error: Throwable): PostgresFailure = mapPostgresException(error, secrets)

    public val hasReadOnlyPool: Boolean
        get() = readOnlyDataSource != null

    private val txCancelKey: Key<JdbcCancelLease> = Key()
    private val txTagHandleKey: Key<LogicalStatementTagHandle> = Key()
    private val txLogicalPhaseKey: Key<PostgresLogicalPhase> = Key()

    private val exposedDataSource: DataSource = object : DataSource by appDataSource {
        override fun getConnection(): Connection = borrowForExposed()
    }

    public val exposedDatabase: Database = Database.connect(
        datasource = exposedDataSource,
        databaseConfig = DatabaseConfig {
            defaultMaxAttempts = 1
            explicitDialect = PostgreSQLDialect()
        },
    )

    private fun borrowForExposed(): Connection {
        val tx = TransactionManager.currentOrNull()
        val ownTx = tx != null && tx.db === exposedDatabase
        val lease = if (ownTx) tx.getUserData(txCancelKey) else null
        if (lease != null) {
            return lease.acquireConnection()
        }
        val raw = appDataSource.connection
        val tagHandle = if (ownTx) tx.getUserData(txTagHandleKey) else null
        return if (tagHandle != null) LogicalTaggedConnection(raw, tagHandle) else raw
    }

    private fun JdbcTransaction.prepareTransactionSurface(
        isolation: PostgresTransactionIsolation,
        logicalHistorySurface: Boolean,
    ) {
        if (!logicalHistorySurface) {
            if (isolation.sqlClause != null) {
                val jdbc = connection.connection as Connection
                jdbc.createStatement().use { it.execute(isolation.sqlClause) }
            }
            return
        }
        if (getUserData(txLogicalPhaseKey) != null) return
        val jdbc = connection.connection as Connection
        val phase = jdbc.enterPrimaryLogicalTransactionSurface(
            physicalSchema = schema,
            isolation = isolation,
            expectedFinalVersion = pinnedExpectedSchemaVersion.get(),
        )
        putUserData(txLogicalPhaseKey, phase)
    }

    public suspend fun isReady(): Boolean = physicalSuspendTransaction { exec("SELECT 1") { it.next() } == true }

    /**
     * Runs [block] inside a top-level ACID PostgreSQL [JdbcTransaction] bound to [exposedDatabase].
     *
     * When [logicalHistorySurface] is `true` (default), sets [isolation], locks
     * `<physical>.schema_version` in `ACCESS SHARE MODE` before the first snapshot, resolves signed
     * `L`/`F`, applies `SET LOCAL search_path`, and separates `L`/`F` prepared-statement cache keys.
     */
    public fun <T> transaction(
        isolation: PostgresTransactionIsolation = PostgresTransactionIsolation.Default,
        logicalHistorySurface: Boolean = true,
        block: JdbcTransaction.() -> T,
    ): T {
        val attempt = try {
            inTopLevelTransaction(db = exposedDatabase) {
                val tx = this
                val tagHandle = LogicalStatementTagHandle(physicalSchema = schema)
                tx.putUserData(txTagHandleKey, tagHandle)
                try {
                    tx.prepareTransactionSurface(isolation, logicalHistorySurface)
                    attempt(block)
                } finally {
                    tagHandle.phase = PostgresLogicalPhase.PurePhysical
                    tx.removeUserData(txLogicalPhaseKey)
                    tx.removeUserData(txTagHandleKey)
                }
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (handoff: StorageHandoff) {
            notifyStorageHandoff()
            throw handoff
        } catch (error: PostgresFailure) {
            throw error
        } catch (error: Throwable) {
            if (isPrimaryStorageHandoff(error)) {
                notifyStorageHandoff()
                throw StorageHandoff()
            }
            if (error is SQLException || findSqlException(error) != null || hasConnectionCause(error)) {
                throw mapPostgresException(error, secrets)
            }
            throw error
        }
        return attempt.committed()
    }

    /**
     * Runs [block] in a pure-physical top-level transaction without switching `search_path` or
     * acquiring the R8 logical surface lock (for startup, migrate, capacity, and shared-settings paths).
     */
    public fun <T> physicalTransaction(
        isolation: PostgresTransactionIsolation = PostgresTransactionIsolation.Default,
        block: JdbcTransaction.() -> T,
    ): T = transaction(isolation = isolation, logicalHistorySurface = false, block = block)

    /**
     * Suspends onto [ioDispatcher] (Java 25 Virtual Threads) and runs [block] inside a top-level
     * ACID PostgreSQL [JdbcTransaction].
     */
    override suspend fun <T> suspendTransaction(block: JdbcTransaction.() -> T): T =
        suspendTransaction(ioDispatcher, block)

    /**
     * Suspends onto [dispatcher] and runs [block] inside a top-level ACID PostgreSQL [JdbcTransaction].
     */
    override suspend fun <T> suspendTransaction(
        dispatcher: CoroutineDispatcher,
        block: JdbcTransaction.() -> T,
    ): T = suspendTransactionWithAfterCommit(
        dispatcher = dispatcher,
        isolation = PostgresTransactionIsolation.Default,
        logicalHistorySurface = true,
        block = block,
        afterCommit = {},
    )

    override suspend fun <T> suspendTransactionWithIsolation(
        dispatcher: CoroutineDispatcher,
        isolationSql: String?,
        block: JdbcTransaction.() -> T,
    ): T = suspendTransactionWithAfterCommit(
        dispatcher = dispatcher,
        isolation = PostgresTransactionIsolation.fromSqlClause(isolationSql),
        logicalHistorySurface = true,
        block = block,
        afterCommit = {},
    )

    /**
     * Suspends onto [dispatcher] and runs [block] with an explicit pre-lock [isolation] preamble.
     */
    public suspend fun <T> suspendTransaction(
        isolation: PostgresTransactionIsolation,
        dispatcher: CoroutineDispatcher = ioDispatcher,
        logicalHistorySurface: Boolean = true,
        block: JdbcTransaction.() -> T,
    ): T = suspendTransactionWithAfterCommit(
        dispatcher = dispatcher,
        isolation = isolation,
        logicalHistorySurface = logicalHistorySurface,
        block = block,
        afterCommit = {},
    )

    /**
     * Suspends onto [dispatcher] and runs [block] in a pure-physical transaction without switching
     * `search_path` (startup, health, capacity, shared-settings, or pure-physical admin paths).
     */
    public suspend fun <T> physicalSuspendTransaction(
        dispatcher: CoroutineDispatcher = ioDispatcher,
        isolation: PostgresTransactionIsolation = PostgresTransactionIsolation.Default,
        block: JdbcTransaction.() -> T,
    ): T = suspendTransactionWithAfterCommit(
        dispatcher = dispatcher,
        isolation = isolation,
        logicalHistorySurface = false,
        block = block,
        afterCommit = {},
    )

    /**
     * Runs [block] in a top-level transaction, then calls [afterCommit] on [dispatcher] before
     * returning to the caller.
     */
    public suspend fun <T> suspendTransactionWithAfterCommit(
        dispatcher: CoroutineDispatcher,
        block: JdbcTransaction.() -> T,
        afterCommit: suspend (T) -> Unit,
    ): T = suspendTransactionWithAfterCommit(
        dispatcher = dispatcher,
        isolation = PostgresTransactionIsolation.Default,
        logicalHistorySurface = true,
        block = block,
        afterCommit = afterCommit,
    )

    /**
     * Runs [block] in a top-level transaction with explicit pre-lock [isolation] and R8
     * [logicalHistorySurface] control, then calls [afterCommit] on [dispatcher].
     */
    public suspend fun <T> suspendTransactionWithAfterCommit(
        dispatcher: CoroutineDispatcher,
        isolation: PostgresTransactionIsolation,
        logicalHistorySurface: Boolean = true,
        block: JdbcTransaction.() -> T,
        afterCommit: suspend (T) -> Unit,
    ): T {
        currentCoroutineContext().ensureActive()
        val requestToken = currentCoroutineContext()[PostgresDiagnosticContext]?.requestToken ?: "none"
        val handoffObserver = currentCoroutineContext()[StorageHandoffObserver]
        val onHandoff: () -> Unit = {
            handoffObserver?.markObserved()
            notifyStorageHandoff()
        }
        return withContext(dispatcher) {
            val tagHandle = LogicalStatementTagHandle(physicalSchema = schema)
            val lease = JdbcCancelLease(
                dataSource = appDataSource,
                job = currentCoroutineContext()[Job],
                requestToken = requestToken,
                txKind = "tx",
                onStorageHandoff = onHandoff,
                tagHandle = tagHandle,
            )
            val attempt = try {
                inTopLevelTransaction(db = exposedDatabase) {
                    val tx = this
                    tx.putUserData(txCancelKey, lease)
                    tx.putUserData(txTagHandleKey, tagHandle)
                    val value = try {
                        tx.prepareTransactionSurface(isolation, logicalHistorySurface)
                        attempt(block)
                    } catch (error: Throwable) {
                        throw lease.finishWithFailure(error)
                    } finally {
                        tagHandle.phase = PostgresLogicalPhase.PurePhysical
                        tx.removeUserData(txLogicalPhaseKey)
                        tx.removeUserData(txTagHandleKey)
                        tx.removeUserData(txCancelKey)
                    }
                    lease.sealForCommit()
                    value
                }
            } catch (error: Throwable) {
                try {
                    rethrowMappedJdbcFailure(error, secrets, onHandoff)
                } catch (mapped: Throwable) {
                    lease.emitSummaryIfNeeded(stage = "tx_failed", rawError = error, mappedError = mapped)
                    throw mapped
                }
            }
            val result = attempt.committed()
            lease.emitSummaryIfNeeded(stage = "tx_ok", rawError = null, mappedError = null)
            afterCommit(result)
            result
        }
    }

    /**
     * Borrows a connection from the primary pool under this coroutine's cancellation scope for the
     * non-suspending [prepare] segment, seals the JDBC cancellation window before yielding, and runs
     * [afterPrepare] while holding the same connection only when unclaimed and still active.
     */
    public suspend fun <P, R> withCancelableConnection(
        dispatcher: CoroutineDispatcher = ioDispatcher,
        prepare: (Connection) -> P,
        afterPrepare: suspend (Connection, P) -> R,
    ): R = withCancelableConnectionInternal(
        dispatcher = dispatcher,
        isolation = null,
        logicalHistorySurface = false,
        prepare = prepare,
        afterPrepare = afterPrepare,
    )

    /**
     * Runs a short explicit logical-surface transaction on a cancelable primary-pool connection
     * (`autoCommit = false`, pre-lock [isolation], `LOCK TABLE <physical>.schema_version IN ACCESS
     * SHARE MODE`, signed `L`/`F` `SET LOCAL search_path`, L/F statement cache tag, and explicit
     * `commit()` on normal completion of [afterPrepare] when not already committed/rolled back).
     */
    public suspend fun <P, R> withCancelableLogicalTransaction(
        dispatcher: CoroutineDispatcher = ioDispatcher,
        isolation: PostgresTransactionIsolation = PostgresTransactionIsolation.ReadCommitted,
        autoCommitAfterPrepare: Boolean = true,
        prepare: (Connection) -> P,
        afterPrepare: suspend (Connection, P) -> R,
    ): R = withCancelableConnectionInternal(
        dispatcher = dispatcher,
        isolation = isolation,
        logicalHistorySurface = true,
        autoCommitAfterPrepare = autoCommitAfterPrepare,
        prepare = prepare,
        afterPrepare = afterPrepare,
    )

    private suspend fun <P, R> withCancelableConnectionInternal(
        dispatcher: CoroutineDispatcher,
        isolation: PostgresTransactionIsolation?,
        logicalHistorySurface: Boolean,
        autoCommitAfterPrepare: Boolean = false,
        prepare: (Connection) -> P,
        afterPrepare: suspend (Connection, P) -> R,
    ): R {
        currentCoroutineContext().ensureActive()
        val requestToken = currentCoroutineContext()[PostgresDiagnosticContext]?.requestToken ?: "none"
        val handoffObserver = currentCoroutineContext()[StorageHandoffObserver]
        val onHandoff: () -> Unit = {
            handoffObserver?.markObserved()
            notifyStorageHandoff()
        }
        return withContext(dispatcher) {
            val tagHandle = LogicalStatementTagHandle(physicalSchema = schema)
            val lease = JdbcCancelLease(
                dataSource = appDataSource,
                job = currentCoroutineContext()[Job],
                requestToken = requestToken,
                txKind = if (logicalHistorySurface) "direct_tx" else "direct",
                onStorageHandoff = onHandoff,
                tagHandle = tagHandle,
            )
            var conn: Connection? = null
            var primaryError: Throwable? = null
            try {
                val result = try {
                    val prepared: P
                    try {
                        val acquired = lease.acquireConnection()
                        conn = acquired
                        if (logicalHistorySurface) {
                            acquired.autoCommit = false
                            acquired.enterPrimaryLogicalTransactionSurface(
                                physicalSchema = schema,
                                isolation = isolation ?: PostgresTransactionIsolation.ReadCommitted,
                                expectedFinalVersion = pinnedExpectedSchemaVersion.get(),
                            )
                        }
                        prepared = prepare(acquired)
                    } catch (error: Throwable) {
                        throw lease.finishWithFailure(error)
                    }
                    lease.sealForCommit()
                    val activeConn = checkNotNull(conn)
                    val value = afterPrepare(activeConn, prepared)
                    if (logicalHistorySurface && autoCommitAfterPrepare && !activeConn.isClosed && !activeConn.autoCommit) {
                        activeConn.commit()
                    }
                    value
                } catch (error: Throwable) {
                    primaryError = error
                    throw error
                } finally {
                    tagHandle.phase = PostgresLogicalPhase.PurePhysical
                    val held = conn
                    if (held != null) {
                        val cleanupError = releaseDirectConnection(held, lease, primaryError)
                        if (primaryError == null && cleanupError != null) {
                            throw cleanupError
                        }
                    }
                }
                lease.emitSummaryIfNeeded(stage = "direct_ok", rawError = null, mappedError = null)
                result
            } catch (error: Throwable) {
                try {
                    rethrowMappedJdbcFailure(error, secrets, onHandoff)
                } catch (mapped: Throwable) {
                    lease.emitSummaryIfNeeded(stage = "direct_failed", rawError = error, mappedError = mapped)
                    throw mapped
                }
            }
        }
    }

    private fun releaseDirectConnection(
        conn: Connection,
        lease: JdbcCancelLease,
        primaryError: Throwable?,
    ): Throwable? {
        var firstCleanupError: Throwable? = null
        fun record(stage: String, error: Throwable) {
            if (primaryError != null) {
                attachOrLogCleanupFailure(primaryError, stage, error)
            } else {
                val first = firstCleanupError
                if (first == null) {
                    firstCleanupError = error
                } else if (error !== first) {
                    first.addSuppressed(error)
                }
            }
        }
        if (primaryError != null && !lease.isRetired) {
            try {
                if (!conn.isClosed && !conn.autoCommit) {
                    conn.rollback()
                }
            } catch (rollbackError: Throwable) {
                record("rollback", rollbackError)
            }
        }
        try {
            conn.close()
        } catch (closeError: Throwable) {
            record("close", closeError)
        }
        return firstCleanupError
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
        val appVersionOption = "-c kodex.app_version=${config.appVersion}"
        if (readOnly) {
            addDataSourceProperty("preferQueryMode", "extended")
            addDataSourceProperty("options", "-c default_transaction_read_only=on $appVersionOption")
            exceptionOverride = ReadOnlyExceptionOverride
        } else {
            addDataSourceProperty("options", appVersionOption)
            addDataSourceProperty("cancelSignalTimeout", "1")
        }
    }
    return try {
        HikariDataSource(hikari)
    } catch (error: Throwable) {
        throw mapPostgresException(error, secrets)
    }
}
