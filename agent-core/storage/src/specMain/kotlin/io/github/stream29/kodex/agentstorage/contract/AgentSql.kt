package io.github.stream29.kodex.agentstorage.contract

import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement

/** Byte budget applies to this JSON encoding of a result body, excluding its final stdout newline. */
@OptIn(ExperimentalSerializationApi::class)
public val AgentSqlResultJson: Json = Json { encodeDefaults = true; explicitNulls = false }

/** Result encoding version, independent of the database schema version. */
public const val AgentSqlQueryModelVersion: Int = 5
public const val AgentSqlInputBytes: Int = 64 * 1024
public const val AgentSqlResultBytes: Int = 1024 * 1024
public const val AgentSqlResultRows: Int = 1000

@Serializable
public enum class AgentSqlError {
    INVALID_INPUT,
    DENIED,
    TIMEOUT,
    VALUE_TOO_LARGE,
    UNAVAILABLE,
    QUERY_FAILED,
}

@Serializable
public data class AgentSqlDiagnostic(
    public val code: AgentSqlError,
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
public data class AgentSqlQueryResult(
    @SerialName("elapsed_ms") public val elapsedMillis: Long,
    public val columns: List<String>? = null,
    public val rows: List<List<JsonElement>>? = null,
    public val truncated: Boolean? = null,
    public val error: AgentSqlDiagnostic? = null,
    public val engine: String = "postgresql",
    public val dialect: String = "postgresql",
    @SerialName("query_model_version") public val queryModelVersion: Int = AgentSqlQueryModelVersion,
) {
    init {
        require(elapsedMillis >= 0L)
        if (error == null) {
            require(columns != null && rows != null && truncated != null)
            require(rows.size <= AgentSqlResultRows && rows.all { it.size == columns.size })
        } else {
            require(columns == null && rows == null && truncated == null)
        }
    }
}

@Serializable
public data class AgentSqlColumn(
    public val name: String,
    @SerialName("postgres_type") public val postgresType: String,
    public val nullable: Boolean,
)

@Serializable
public data class AgentSqlRelation(
    public val name: String,
    public val derived: Boolean,
    public val columns: List<AgentSqlColumn>,
    public val primaryKey: List<String>,
    public val indices: List<String>,
)

@Serializable
public data class AgentSqlExample(
    public val title: String,
    public val sql: String,
)

/**
 * Discoverable relations and examples for the dedicated read-only role, not the full storage schema.
 * In query model v5 (0.24.0), use `(commit_index, part_index)` as the per-Agent cursor in `agent_commits`,
 * `agents.turn_status` (`'parked'`, `'open'`, `'interrupted'`) with `agents.turn_clock` and `agents.revert_clock`,
 * R5 durable projection columns on `agents` (`durable_phase`, `durable_version`, `has_pending_ask`,
 * `root_agent_id`, `head_commit_index`, `child_count`, `activity_at`, `cancelling_handoff_pending`),
 * and transparent `CompactionPoint.Window` records. Private/internal control tables remain excluded.
 */
@Serializable
public data class AgentSqlSchemaResult(
    public val relations: List<AgentSqlRelation>,
    public val functions: List<String>,
    @SerialName("payload_paths") public val payloadPaths: Map<String, List<String>>,
    public val examples: List<AgentSqlExample>,
    public val engine: String = "postgresql",
    public val dialect: String = "postgresql",
    @SerialName("query_model_version") public val queryModelVersion: Int = AgentSqlQueryModelVersion,
)

public sealed interface AgentSqlSchemaOutcome {
    public data class Success(public val schema: AgentSqlSchemaResult) : AgentSqlSchemaOutcome

    public data class Failure(public val result: AgentSqlQueryResult) : AgentSqlSchemaOutcome {
        init {
            require(result.error != null) { "Schema failure outcome requires a structured error diagnostic." }
        }
    }
}
