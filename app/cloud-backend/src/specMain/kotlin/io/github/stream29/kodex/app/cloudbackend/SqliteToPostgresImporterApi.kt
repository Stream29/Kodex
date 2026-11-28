package io.github.stream29.kodex.app.cloudbackend

import io.github.stream29.kodex.agentstorage.postgres.DefaultSessionEnvironmentId
import io.github.stream29.kodex.agentstorage.postgres.PostgresDatabase
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

/** Configuration for a one-shot read-only SQLite v5 (`v0.9.x`) to PostgreSQL import. */
public data class SqliteImportConfig(
    public val sqliteDbPath: String,
    public val environmentId: String = DefaultSessionEnvironmentId,
) {
    init {
        require(sqliteDbPath.isNotBlank() && '\u0000' !in sqliteDbPath) {
            "SQLite database path must be non-blank and free of NUL characters."
        }
        require(environmentId.isNotBlank() && '\u0000' !in environmentId) {
            "Environment ID must be non-blank and free of NUL characters."
        }
    }
}

/** Machine-readable summary returned by [importSqliteV5ToPostgres]. */
@Serializable
public data class SqliteImportReport(
    @SerialName("agents_imported") public val agentsImported: Int,
    @SerialName("root_sessions_imported") public val rootSessionsImported: Int,
    @SerialName("commits_imported") public val commitsImported: Int,
    @SerialName("catalog_entries_imported") public val catalogEntriesImported: Int,
    @SerialName("session_groups_imported") public val sessionGroupsImported: Int,
    @SerialName("schedules_imported") public val schedulesImported: Int,
    @SerialName("assistant_messages_merged") public val assistantMessagesMerged: Int,
    @SerialName("skipped_steer_rows") public val skippedSteerRows: Int = 0,
    @SerialName("agent_id_sequence_watermark") public val agentIdSequenceWatermark: Long?,
    @SerialName("schedule_id_sequence_watermark") public val scheduleIdSequenceWatermark: Long?,
    @SerialName("environment_id") public val environmentId: String,
)

/** Structured failure reason codes raised by [SqliteImportException]. */
@Serializable
public enum class SqliteImportErrorCode {
    INVALID_SOURCE,
    UNSUPPORTED_SOURCE_VERSION,
    CORRUPT_SOURCE_GRAPH,
    UNKNOWN_COMMIT_TYPE,
    COMMIT_TYPE_COLLISION,
    TARGET_NOT_EMPTY,
    INCOMPATIBLE_TARGET,
    VERIFICATION_FAILED,
    IMPORT_FAILED,
}

/** Fail-closed exception thrown when SQLite v5 to PostgreSQL import cannot safely proceed. */
public class SqliteImportException(
    public val code: SqliteImportErrorCode,
    message: String,
    cause: Throwable? = null,
) : IllegalStateException(message, cause)

/**
 * Performs a one-shot, fail-closed import from a read-only `v0.9.x` SQLite v5 database into an
 * empty PostgreSQL target database within a single atomic PostgreSQL transaction.
 */
public expect suspend fun importSqliteV5ToPostgres(
    config: SqliteImportConfig,
    database: PostgresDatabase,
): SqliteImportReport
