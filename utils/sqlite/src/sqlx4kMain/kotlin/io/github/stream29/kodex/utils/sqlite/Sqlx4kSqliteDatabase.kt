package io.github.stream29.kodex.utils.sqlite

import io.github.smyrgeorge.sqlx4k.Connection
import io.github.smyrgeorge.sqlx4k.ConnectionPool
import io.github.smyrgeorge.sqlx4k.ResultSet
import io.github.smyrgeorge.sqlx4k.SQLError
import io.github.smyrgeorge.sqlx4k.Statement
import io.github.smyrgeorge.sqlx4k.impl.extensions.asByteArray
import io.github.smyrgeorge.sqlx4k.sqlite.ISQLite
import io.github.smyrgeorge.sqlx4k.sqlite.sqlite
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.IO
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.io.files.Path
import kotlinx.io.files.SystemFileSystem

private const val SqliteErrorCode = 1
private const val SqliteCorruptCode = 11
private const val SqliteFullCode = 13
private const val SqliteConstraintCode = 19
private const val SqliteNotADbCode = 26

private val SqliteBlockingIo = Dispatchers.IO.limitedParallelism(Int.MAX_VALUE, "Kodex.SqliteIO")

public actual fun openSqliteDatabase(config: SqliteOpenConfig): SqliteDatabase =
    Sqlx4kSqliteDatabase(config)

internal expect fun normalizeSqlx4kPath(nativeFilePath: String): String

internal expect fun formatSqlx4kFileUrl(normalizedFilePath: String): String

internal class SchemaVersionMismatchException(
    currentVersion: Int,
    expectedVersion: Int,
) : RuntimeException("Unsupported SQLite schema version $currentVersion; expected $expectedVersion.")

internal class Sqlx4kSqliteDatabase(
    private val config: SqliteOpenConfig,
) : SqliteDatabase {
    private val mutex = Mutex()
    private val durability: SqliteDurability = when (config.location) {
        SqliteLocation.Memory -> SqliteDurability.InMemory
        is SqliteLocation.Persistent -> SqliteDurability.Persistent
    }
    private var closed: Boolean = false
    private var initialized: Boolean = false
    private var normalizedFilePath: String? = null
    private var pool: ISQLite? = null
    private var connection: Connection? = null

    override suspend fun exec(
        statements: List<SqlStatement>,
        transactional: Boolean,
    ): SqlBatchResult = mutex.withLock {
        check(!closed) { "SQLite database is closed." }
        ensureOpenLocked()
        val activeConnection = checkNotNull(connection) { "SQLite connection is unavailable." }
        if (statements.isEmpty()) {
            return@withLock SqlBatchResult(emptyList(), durability)
        }
        if (!transactional) {
            val results = try {
                statements.map { executeStatement(activeConnection, it) }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Throwable) {
                throw classifySqlx4kFailure(failure)
            }
            return@withLock SqlBatchResult(results, durability)
        }

        try {
            activeConnection.executeWithResult("BEGIN IMMEDIATE").getOrThrow()
        } catch (cancelled: CancellationException) {
            val rollbackFailure = rollbackOrCloseLocked(activeConnection)
            if (rollbackFailure != null && rollbackFailure !== cancelled) {
                cancelled.addSuppressed(rollbackFailure)
            }
            throw cancelled
        } catch (failure: Throwable) {
            // BEGIN IMMEDIATE itself failed: do not blindly issue ROLLBACK.
            throw classifySqlx4kFailure(failure)
        }

        try {
            val results = statements.map { executeStatement(activeConnection, it) }
            activeConnection.executeWithResult("COMMIT").getOrThrow()
            return@withLock SqlBatchResult(results, durability)
        } catch (failure: Throwable) {
            val rollbackFailure = rollbackOrCloseLocked(activeConnection)
            val thrown = if (failure is CancellationException) failure else classifySqlx4kFailure(failure)
            if (rollbackFailure != null && rollbackFailure !== thrown) {
                thrown.addSuppressed(rollbackFailure)
            }
            throw thrown
        }
    }

    private suspend fun rollbackOrCloseLocked(activeConnection: Connection): Throwable? =
        withContext(NonCancellable) {
            val rollbackFailure = runCatching {
                activeConnection.executeWithResult("ROLLBACK").getOrThrow()
            }.exceptionOrNull() ?: return@withContext null
            if (isNoActiveTransactionError(rollbackFailure)) {
                return@withContext null
            }
            runCatching { closeResourcesLocked() }
                .exceptionOrNull()
                ?.let { closeFailure ->
                    if (closeFailure !== rollbackFailure) {
                        rollbackFailure.addSuppressed(closeFailure)
                    }
                }
            rollbackFailure
        }

    override suspend fun closeAsync() {
        withContext(NonCancellable) {
            mutex.withLock {
                if (closed) return@withLock
                closed = true
                closeResourcesLocked()
            }
        }
    }

    private suspend fun ensureOpenLocked() {
        if (initialized && connection != null) return
        var rebuilt = false
        while (true) {
            try {
                openAndInitializeOnceLocked()
                return
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Throwable) {
                val targetPath = normalizedFilePath
                val canRebuild = !rebuilt &&
                    config.recovery == SqliteRecoveryPolicy.Rebuild &&
                    config.location is SqliteLocation.Persistent &&
                    targetPath != null &&
                    isRebuildableFailure(failure)
                if (!canRebuild) {
                    throw classifySqlx4kFailure(failure)
                }
                rebuilt = true
                withContext(SqliteBlockingIo) {
                    deleteDatabaseFiles(targetPath)
                }
            }
        }
    }

    private suspend fun openAndInitializeOnceLocked() {
        val url = when (val location = config.location) {
            SqliteLocation.Memory -> "sqlite::memory:"
            is SqliteLocation.Persistent -> {
                val normalized = normalizedFilePath ?: normalizeSqlx4kPath(location.nativeFilePath).also {
                    normalizedFilePath = it
                }
                withContext(SqliteBlockingIo) {
                    ensureParentDirectoryExists(normalized)
                }
                formatSqlx4kFileUrl(normalized)
            }
        }

        val options = ConnectionPool.Options(
            minConnections = 1,
            maxConnections = 1,
            idleTimeout = null,
            maxLifetime = null,
        )

        var openedPool: ISQLite? = null
        var openedConnection: Connection? = null
        try {
            withContext(SqliteBlockingIo) {
                openedPool = sqlite(url = url, options = options)
            }
            val currentPool = checkNotNull(openedPool) { "SQLite pool creation returned null." }
            openedConnection = currentPool.acquire().getOrThrow()
            configureAndMigrate(openedConnection)
            pool = currentPool
            connection = openedConnection
            initialized = true
        } catch (failure: Throwable) {
            withContext(NonCancellable) {
                if (openedConnection != null) {
                    runCatching { openedConnection.close().getOrThrow() }
                }
                if (openedPool != null) {
                    runCatching {
                        withContext(SqliteBlockingIo) {
                            openedPool.close().getOrThrow()
                        }
                    }
                }
            }
            throw failure
        }
    }

    private suspend fun configureAndMigrate(conn: Connection) {
        // Set busy_timeout first so concurrent openers wait instead of failing with SQLITE_BUSY.
        conn.executeWithResult("PRAGMA busy_timeout = 5000").getOrThrow()

        val preTxVersion = readSingleLong(conn, "PRAGMA user_version").toInt()
        if (preTxVersion == 0 && config.incrementalVacuum) {
            // sqlx4k-sqlite initializes WAL and writes page 1 on connect; an empty-DB VACUUM
            // before table creation is required for auto_vacuum = INCREMENTAL to take effect.
            conn.executeWithResult("PRAGMA auto_vacuum = INCREMENTAL").getOrThrow()
            conn.executeWithResult("VACUUM").getOrThrow()
            val autoVacuumMode = readSingleLong(conn, "PRAGMA auto_vacuum").toInt()
            if (autoVacuumMode != 2) {
                throw SqliteIOException(
                    "Failed to enable SQLite PRAGMA auto_vacuum = INCREMENTAL (got $autoVacuumMode).",
                )
            }
        }

        conn.executeWithResult("PRAGMA foreign_keys = ON").getOrThrow()
        when (config.durability) {
            SqliteDurabilityPolicy.Full -> {
                conn.executeWithResult("PRAGMA synchronous = FULL").getOrThrow()
            }
            SqliteDurabilityPolicy.Normal -> {
                conn.executeWithResult("PRAGMA synchronous = NORMAL").getOrThrow()
                conn.executeWithResult("PRAGMA temp_store = MEMORY").getOrThrow()
            }
        }

        // Touch sqlite_master so header/root-page corruption surfaces during open before returning.
        if (preTxVersion != 0) {
            readSingleLong(conn, "SELECT count(*) FROM sqlite_master")
        }

        conn.executeWithResult("BEGIN IMMEDIATE").getOrThrow()
        try {
            val currentVersion = readSingleLong(conn, "PRAGMA user_version").toInt()
            when {
                currentVersion == config.schema.version -> Unit
                currentVersion == 0 -> {
                    for (sql in config.schema.createStatements) {
                        conn.executeWithResult(sql).getOrThrow()
                    }
                    conn.executeWithResult("PRAGMA user_version = ${config.schema.version}").getOrThrow()
                }
                else -> {
                    val plan = resolveMigrationPlan(currentVersion, config.schema)
                        ?: throw SchemaVersionMismatchException(currentVersion, config.schema.version)
                    for (migration in plan) {
                        for (sql in migration.statements) {
                            conn.executeWithResult(sql).getOrThrow()
                        }
                    }
                    conn.executeWithResult("PRAGMA user_version = ${config.schema.version}").getOrThrow()
                }
            }
            conn.executeWithResult("COMMIT").getOrThrow()
        } catch (failure: Throwable) {
            withContext(NonCancellable) {
                runCatching { conn.executeWithResult("ROLLBACK").getOrThrow() }
            }
            throw failure
        }
    }

    private suspend fun closeResourcesLocked() {
        val activeConnection = connection
        val activePool = pool
        connection = null
        pool = null
        initialized = false

        var firstFailure: Throwable? = null
        if (activeConnection != null) {
            runCatching { activeConnection.close().getOrThrow() }
                .exceptionOrNull()
                ?.let { firstFailure = it }
        }
        if (activePool != null) {
            runCatching {
                withContext(SqliteBlockingIo) {
                    activePool.close().getOrThrow()
                }
            }.exceptionOrNull()?.let { failure ->
                val existing = firstFailure
                if (existing != null) existing.addSuppressed(failure)
                else firstFailure = failure
            }
        }
        firstFailure?.let { throw classifySqlx4kFailure(it) }
    }

    private suspend fun executeStatement(
        conn: Connection,
        statement: SqlStatement,
    ): List<SqlRow> = when (statement) {
        is SqlStatement.Execute -> {
            if (statement.params.isEmpty()) {
                conn.executeWithResult(statement.sql).getOrThrow()
            } else {
                conn.executeWithResult(buildStatement(statement.sql, statement.params)).getOrThrow()
            }
            emptyList()
        }
        is SqlStatement.Query -> {
            val resultSet = if (statement.params.isEmpty()) {
                conn.fetchAll(statement.sql).getOrThrow()
            } else {
                conn.fetchAll(buildStatement(statement.sql, statement.params)).getOrThrow()
            }
            resultSet.rows.map(::Sqlx4kSqlRow)
        }
    }

    private suspend fun readSingleLong(conn: Connection, sql: String): Long {
        val resultSet = conn.fetchAll(sql).getOrThrow()
        val row = resultSet.rows.singleOrNull()
            ?: throw SqliteIOException("Expected single row from '$sql', got ${resultSet.rows.size}.")
        return row.get(0).asString().toLong()
    }
}

private fun buildStatement(sql: String, params: List<SqlValue>): Statement {
    val stmt = Statement.create(sql)
    require(stmt.extractedPositionalParameters == params.size) {
        "SQL positional parameter count mismatch: statement expects ${stmt.extractedPositionalParameters}, got ${params.size}."
    }
    params.forEachIndexed { index, value ->
        when (value) {
            SqlValue.Null -> stmt.bind(index, null)
            is SqlValue.Int64 -> stmt.bind(index, value.value)
            is SqlValue.Float64 -> stmt.bind(index, normalizeSqliteZero(value.value))
            is SqlValue.Text -> stmt.bind(index, value.value)
            is SqlValue.Blob -> stmt.bind(index, value.value)
        }
    }
    return stmt
}

internal class Sqlx4kSqlRow(
    private val row: ResultSet.Row,
) : SqlRow {
    override val columnCount: Int
        get() = row.size

    private fun column(columnIndex: Int): ResultSet.Row.Column {
        if (columnIndex !in 0 until row.size) {
            throw IndexOutOfBoundsException("Column index $columnIndex out of bounds for columnCount=${row.size}.")
        }
        return row.get(columnIndex)
    }

    override fun isNull(columnIndex: Int): Boolean = column(columnIndex).isNull()

    override fun getLong(columnIndex: Int): Long =
        getLongOrNull(columnIndex) ?: throw IllegalStateException("Column $columnIndex is NULL.")

    override fun getLongOrNull(columnIndex: Int): Long? {
        val col = column(columnIndex)
        return if (col.isNull()) null else col.asString().toLong()
    }

    override fun getDouble(columnIndex: Int): Double =
        getDoubleOrNull(columnIndex) ?: throw IllegalStateException("Column $columnIndex is NULL.")

    override fun getDoubleOrNull(columnIndex: Int): Double? {
        val col = column(columnIndex)
        return if (col.isNull()) null else parseSqliteDoubleString(col.asString())
    }

    override fun getString(columnIndex: Int): String =
        getStringOrNull(columnIndex) ?: throw IllegalStateException("Column $columnIndex is NULL.")

    override fun getStringOrNull(columnIndex: Int): String? {
        val col = column(columnIndex)
        return if (col.isNull()) null else col.asString()
    }

    override fun getBlob(columnIndex: Int): ByteArray =
        getBlobOrNull(columnIndex) ?: throw IllegalStateException("Column $columnIndex is NULL.")

    override fun getBlobOrNull(columnIndex: Int): ByteArray? {
        val col = column(columnIndex)
        return if (col.isNull()) null else col.asByteArray().copyOf()
    }
}

private fun ensureParentDirectoryExists(normalizedFilePath: String) {
    val parent = Path(normalizedFilePath).parent ?: return
    SystemFileSystem.createDirectories(parent, mustCreate = false)
}

private fun deleteDatabaseFiles(normalizedFilePath: String) {
    for (suffix in listOf("", "-wal", "-shm", "-journal")) {
        SystemFileSystem.delete(Path(normalizedFilePath + suffix), mustExist = false)
    }
}

private fun findSqlError(failure: Throwable): SQLError? {
    var current: Throwable? = failure
    while (current != null) {
        if (current is SQLError) return current
        current = current.cause
    }
    return null
}

private fun extractSqlitePrimaryCode(failure: Throwable): Int? {
    val sqlError = findSqlError(failure) ?: return null
    val nativeCode = sqlError.nativeCode
    return if (nativeCode != null && nativeCode > 0) nativeCode and 0xFF else null
}

private fun isRebuildableFailure(failure: Throwable): Boolean {
    if (failure is SchemaVersionMismatchException) return true
    val primary = extractSqlitePrimaryCode(failure)
    return primary == SqliteCorruptCode || primary == SqliteNotADbCode
}

private fun isNoActiveTransactionError(failure: Throwable?): Boolean {
    val sqlError = failure?.let(::findSqlError) ?: return false
    if (sqlError.code != SQLError.Code.Database) return false
    val primaryCode = extractSqlitePrimaryCode(sqlError)
    if (primaryCode != null && primaryCode != SqliteErrorCode) return false
    val message = sqlError.message?.lowercase() ?: return false
    return "no transaction is active" in message
}

private fun classifySqlx4kFailure(failure: Throwable): RuntimeException = when (failure) {
    is SqliteConstraintException -> failure
    is SqliteStorageFullException -> failure
    is SqliteIOException -> failure
    is IllegalArgumentException -> failure
    else -> {
        val primary = extractSqlitePrimaryCode(failure)
        val message = failure.message ?: "SQLite operation failed."
        when (primary) {
            SqliteConstraintCode -> SqliteConstraintException(message, failure)
            SqliteFullCode -> SqliteStorageFullException(message, failure)
            else -> {
                val kind = findSqlError(failure)?.kind
                if (kind == SQLError.Kind.UniqueViolation ||
                    kind == SQLError.Kind.ForeignKeyViolation ||
                    kind == SQLError.Kind.NotNullViolation ||
                    kind == SQLError.Kind.CheckViolation
                ) {
                    SqliteConstraintException(message, failure)
                } else {
                    SqliteIOException(message, failure)
                }
            }
        }
    }
}
