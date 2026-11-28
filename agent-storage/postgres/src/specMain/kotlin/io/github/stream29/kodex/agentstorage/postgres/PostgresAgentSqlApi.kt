@file:Suppress("EXPECT_ACTUAL_CLASSIFIERS_ARE_IN_BETA_WARNING")

package io.github.stream29.kodex.agentstorage.postgres

import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.IO
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement

/** Byte budget applies to this JSON encoding of a result body, excluding its final stdout newline. */
@OptIn(ExperimentalSerializationApi::class)
public val PostgresAgentSqlResultJson: Json = Json { encodeDefaults = true; explicitNulls = false }

public const val PostgresAgentSqlQueryModelVersion: Int = 2
public const val PostgresAgentSqlInputBytes: Int = 64 * 1024
public const val PostgresAgentSqlCellBytes: Int = 256 * 1024
public const val PostgresAgentSqlResultBytes: Int = 1024 * 1024
public const val PostgresAgentSqlResultRows: Int = 1000
public const val PostgresAgentSqlDeadlineMillis: Long = 1000L
public const val PostgresAgentSqlLockTimeoutMillis: Long = 250L
public const val PostgresAgentSqlIdleInTransactionTimeoutMillis: Long = 2000L
public const val PostgresAgentSqlFetchSize: Int = 100

@Serializable
public enum class PostgresAgentSqlError {
    INVALID_INPUT,
    DENIED,
    BUSY,
    TIMEOUT,
    VALUE_TOO_LARGE,
    UNAVAILABLE,
    QUERY_FAILED,
}

@Serializable
public data class PostgresAgentSqlDiagnostic(
    public val code: PostgresAgentSqlError,
    public val message: String,
)

/**
 * Positional query result matching the `kodex agent sql` wire contract for PostgreSQL.
 *
 * Integers use decimal strings tagged `{"type":"integer","value":"..."}`, bytea blobs use Base64
 * tagged `{"type":"blob","base64":"..."}`, and nonfinite floats are tagged `{"type":"real","value":"..."}`.
 * Booleans, finite reals, strings, timestamps (ISO-8601 UTC), and nulls are JSON primitives.
 */
@Serializable
public data class PostgresAgentSqlQueryResult(
    @SerialName("elapsed_ms") public val elapsedMillis: Long,
    public val columns: List<String>? = null,
    public val rows: List<List<JsonElement>>? = null,
    public val truncated: Boolean? = null,
    public val error: PostgresAgentSqlDiagnostic? = null,
    public val engine: String = "postgresql",
    public val dialect: String = "postgresql",
    @SerialName("query_model_version") public val queryModelVersion: Int = PostgresAgentSqlQueryModelVersion,
) {
    init {
        require(elapsedMillis >= 0L)
        if (error == null) {
            require(columns != null && rows != null && truncated != null)
            require(rows.size <= PostgresAgentSqlResultRows && rows.all { it.size == columns.size })
        } else {
            require(columns == null && rows == null && truncated == null)
        }
    }
}

@Serializable
public data class PostgresAgentSqlColumn(
    public val name: String,
    @SerialName("postgres_type") public val postgresType: String,
    public val nullable: Boolean,
)

@Serializable
public data class PostgresAgentSqlRelation(
    public val name: String,
    public val derived: Boolean,
    public val columns: List<PostgresAgentSqlColumn>,
    public val primaryKey: List<String>,
    public val indices: List<String>,
)

@Serializable
public data class PostgresAgentSqlExample(
    public val title: String,
    public val sql: String,
)

@Serializable
public data class PostgresAgentSqlSchemaResult(
    public val relations: List<PostgresAgentSqlRelation>,
    public val functions: List<String>,
    @SerialName("payload_paths") public val payloadPaths: Map<String, List<String>>,
    public val examples: List<PostgresAgentSqlExample>,
    public val engine: String = "postgresql",
    public val dialect: String = "postgresql",
    @SerialName("query_model_version") public val queryModelVersion: Int = PostgresAgentSqlQueryModelVersion,
)

/**
 * PostgreSQL `kodex agent sql` read-only query engine executing strictly on [database]'s dedicated
 * read-only HikariCP pool (`kodex_sql_ro`).
 */
public expect class PostgresAgentSql(
    database: PostgresDatabase,
    dispatcher: CoroutineDispatcher = Dispatchers.IO,
    deadlineMillis: Long = PostgresAgentSqlDeadlineMillis,
    maxInputBytes: Int = PostgresAgentSqlInputBytes,
    maxCellBytes: Int = PostgresAgentSqlCellBytes,
    maxResultBytes: Int = PostgresAgentSqlResultBytes,
    maxResultRows: Int = PostgresAgentSqlResultRows,
    fetchSize: Int = PostgresAgentSqlFetchSize,
) {
    /** Returns the machine-readable PostgreSQL `--schema` metadata for the public read-only model. */
    public fun schema(): PostgresAgentSqlSchemaResult

    /**
     * Executes one read-only PostgreSQL query with single-concurrency admission, server-side
     * `statement_timeout`, `setFetchSize` streaming cursor budgets, and `Statement.cancel()` +
     * `HikariDataSource.evictConnection` cleanup on cancellation or timeout.
     */
    public suspend fun query(sql: String): PostgresAgentSqlQueryResult
}
