package io.github.stream29.kodex.utils.sqlite

import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext

/**
 * Typed SQLite bind parameter value.
 *
 * [Float64] rejects [Double.NaN] eagerly because SQLite silently converts `NaN` to `NULL`,
 * and normalizes `-0.0` to `0.0` across all platforms.
 */
public sealed interface SqlValue {
    public data object Null : SqlValue

    public data class Int64(public val value: Long) : SqlValue

    public data class Float64(public val value: Double) : SqlValue {
        init {
            require(!value.isNaN()) { "SQLite Float64 binding does not accept Double.NaN." }
        }
    }

    public data class Text(public val value: String) : SqlValue

    public data class Blob(public val value: ByteArray) : SqlValue {
        override fun equals(other: Any?): Boolean =
            this === other || (other is Blob && value.contentEquals(other.value))

        override fun hashCode(): Int = value.contentHashCode()

        override fun toString(): String = "Blob(size=${value.size})"
    }
}

/**
 * Explicitly typed query result row.
 *
 * Callers read columns by explicit target type rather than relying on driver-reported column types.
 */
public interface SqlRow {
    public val columnCount: Int

    public fun isNull(columnIndex: Int): Boolean
    public fun getLong(columnIndex: Int): Long
    public fun getLongOrNull(columnIndex: Int): Long?
    public fun getDouble(columnIndex: Int): Double
    public fun getDoubleOrNull(columnIndex: Int): Double?
    public fun getString(columnIndex: Int): String
    public fun getStringOrNull(columnIndex: Int): String?
    /** Reject non-text wire values before conversion on transports with dynamically typed cells. */
    public fun getTextOrNull(columnIndex: Int): String? = getStringOrNull(columnIndex)
    public fun getBlob(columnIndex: Int): ByteArray
    public fun getBlobOrNull(columnIndex: Int): ByteArray?
}

/**
 * Explicit SQL statement shape using anonymous positional `?` placeholders.
 */
public sealed interface SqlStatement {
    public val sql: String
    public val params: List<SqlValue>

    /** Statement that returns result rows (`SELECT`, `... RETURNING`, read-only `PRAGMA`). */
    public data class Query(
        override val sql: String,
        override val params: List<SqlValue> = emptyList(),
    ) : SqlStatement

    /** Statement that does not return result rows (`INSERT`/`UPDATE`/`DELETE`, DDL, write `PRAGMA`). */
    public data class Execute(
        override val sql: String,
        override val params: List<SqlValue> = emptyList(),
    ) : SqlStatement
}

public enum class SqliteDurability {
    Persistent,
    InMemory,
}

public data class SqlBatchResult(
    public val results: List<List<SqlRow>>,
    public val durability: SqliteDurability,
)

public enum class SqliteDurabilityPolicy {
    Full,
    Normal,
}

public enum class SqliteRecoveryPolicy {
    Strict,
    Rebuild,
}

public data class SqliteMigration(
    public val fromVersion: Int,
    public val toVersion: Int,
    public val statements: List<String>,
) {
    init {
        require(fromVersion >= 1) { "SqliteMigration.fromVersion must be >= 1, got $fromVersion." }
        require(toVersion > fromVersion) {
            "SqliteMigration.toVersion ($toVersion) must be > fromVersion ($fromVersion)."
        }
    }
}

public data class SqliteSchema(
    public val version: Int,
    public val createStatements: List<String>,
    public val migrations: List<SqliteMigration> = emptyList(),
) {
    init {
        require(version >= 1) { "SqliteSchema.version must be >= 1, got $version." }
        val seenFrom = mutableSetOf<Int>()
        for (migration in migrations) {
            require(migration.toVersion <= version) {
                "SqliteMigration.toVersion (${migration.toVersion}) exceeds schema version ($version)."
            }
            require(seenFrom.add(migration.fromVersion)) {
                "Duplicate SqliteMigration for fromVersion=${migration.fromVersion}."
            }
        }
    }
}

public sealed interface SqliteLocation {
    public data object Memory : SqliteLocation

    public data class Persistent(
        public val name: String,
        public val nativeFilePath: String,
        public val browserPoolDirectory: String = ".kodex-sqlite-$name-v1",
    ) : SqliteLocation {
        init {
            require(name.isNotBlank() && '/' !in name && '\\' !in name && ".." !in name) {
                "Invalid SQLite database name: '$name'."
            }
            require(nativeFilePath.isNotBlank()) {
                "SqliteLocation.Persistent.nativeFilePath must not be blank."
            }
            require(
                browserPoolDirectory.isNotBlank() &&
                    '/' !in browserPoolDirectory &&
                    '\\' !in browserPoolDirectory &&
                    browserPoolDirectory != "." &&
                    browserPoolDirectory != "..",
            ) {
                "Invalid SqliteLocation.Persistent.browserPoolDirectory: '$browserPoolDirectory'."
            }
        }
    }
}

public data class SqliteOpenConfig(
    public val location: SqliteLocation,
    public val schema: SqliteSchema,
    public val durability: SqliteDurabilityPolicy,
    public val recovery: SqliteRecoveryPolicy,
    public val incrementalVacuum: Boolean = false,
    public val flushOnPageHide: Boolean = false,
)

public class SqliteConstraintException(
    message: String,
    cause: Throwable? = null,
) : RuntimeException(message, cause)

public class SqliteStorageFullException(
    message: String,
    cause: Throwable? = null,
) : RuntimeException(message, cause)

/** [definitelyNotDispatched] is local evidence for this batch only, never inferred from a lost reply. */
public open class SqliteIOException(
    message: String,
    cause: Throwable?,
    public val definitelyNotDispatched: Boolean,
) : RuntimeException(message, cause) {
    public constructor(message: String, cause: Throwable? = null) : this(message, cause, false)

    /** The transport rejected an invalid result rather than failing to obtain one. */
    public class InvalidResult(message: String, definitelyNotDispatched: Boolean = false) :
        SqliteIOException(message, null, definitelyNotDispatched)
}

/**
 * Unified client SQLite handle. Opens lazily on first [exec] call.
 *
 * Intentionally does not implement synchronous [AutoCloseable]; callers must close via [closeAsync]
 * or [useAsync].
 */
public interface SqliteDatabase {
    public suspend fun exec(
        statements: List<SqlStatement>,
        transactional: Boolean = false,
    ): SqlBatchResult

    public suspend fun closeAsync()
}

public suspend fun SqliteDatabase.query(
    sql: String,
    params: List<SqlValue> = emptyList(),
): List<SqlRow> = exec(listOf(SqlStatement.Query(sql, params)), transactional = false).results.single()

public suspend fun SqliteDatabase.execute(
    sql: String,
    params: List<SqlValue> = emptyList(),
) {
    exec(listOf(SqlStatement.Execute(sql, params)), transactional = false)
}

public suspend inline fun <T> SqliteDatabase.useAsync(
    block: (SqliteDatabase) -> T,
): T {
    var primaryFailure: Throwable? = null
    return try {
        block(this)
    } catch (failure: Throwable) {
        primaryFailure = failure
        throw failure
    } finally {
        withContext(NonCancellable) {
            try {
                closeAsync()
            } catch (closeFailure: Throwable) {
                if (primaryFailure != null) {
                    primaryFailure.addSuppressed(closeFailure)
                } else {
                    throw closeFailure
                }
            }
        }
    }
}

public expect fun openSqliteDatabase(config: SqliteOpenConfig): SqliteDatabase
