package io.github.stream29.kodex.agentstorage.postgres

import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement

/** Byte budget applies to this JSON encoding of a result body, excluding its final stdout newline. */
@OptIn(ExperimentalSerializationApi::class)
public val PostgresAgentSqlResultJson: Json = Json { encodeDefaults = true; explicitNulls = false }

/** Result encoding version, independent of the database schema version. */
public const val PostgresAgentSqlQueryModelVersion: Int = 3
public const val PostgresAgentSqlInputBytes: Int = 64 * 1024
public const val PostgresAgentSqlResultBytes: Int = 1024 * 1024
public const val PostgresAgentSqlCellBytes: Int = PostgresAgentSqlResultBytes
public const val PostgresAgentSqlResultRows: Int = 1000
public const val PostgresAgentSqlDeadlineMillis: Long = 1000L
public const val PostgresAgentSqlLockTimeoutMillis: Long = 250L
public const val PostgresAgentSqlIdleInTransactionTimeoutMillis: Long = 2000L
public const val PostgresAgentSqlFetchSize: Int = 100
public const val PostgresAgentSqlMaxConcurrentQueries: Int = 8

@Serializable
public enum class PostgresAgentSqlError {
    INVALID_INPUT,
    DENIED,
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

/**
 * Discoverable relations and examples for the dedicated read-only role, not the full storage schema.
 * In v18, use `(commit_index, part_index)` as the per-Agent cursor in `agent_commits`.
 * `agents.turn_clock` counts turns; `agents.revert_clock` identifies the current history revision.
 */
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
