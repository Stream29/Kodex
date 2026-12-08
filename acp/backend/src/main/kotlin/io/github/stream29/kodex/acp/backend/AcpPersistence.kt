@file:OptIn(kotlin.time.ExperimentalTime::class)

package io.github.stream29.kodex.acp.backend

import io.github.stream29.kodex.acp.contract.AcpAskUserEntry
import io.github.stream29.kodex.acp.contract.AcpCommitDirection
import io.github.stream29.kodex.acp.contract.AcpCommitPage
import io.github.stream29.kodex.acp.contract.AcpCommitRecord
import io.github.stream29.kodex.acp.contract.AcpCommitType
import io.github.stream29.kodex.acp.contract.AcpConfigOption
import io.github.stream29.kodex.acp.contract.AcpClientConfig
import io.github.stream29.kodex.acp.contract.AcpContextUsage
import io.github.stream29.kodex.acp.contract.AcpContractJson
import io.github.stream29.kodex.acp.contract.AcpReadPage
import io.github.stream29.kodex.acp.contract.AcpReadView
import io.github.stream29.kodex.acp.contract.AcpSessionId
import io.github.stream29.kodex.agentstorage.postgres.PostgresSchemaCatalog
import io.github.stream29.kodex.agentstorage.postgres.ensureKodexPostgresSchema
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.builtins.MapSerializer
import kotlinx.serialization.builtins.serializer
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import java.sql.Connection
import java.sql.Timestamp
import java.sql.ResultSet
import java.sql.SQLException
import java.util.UUID
import javax.sql.DataSource
import kotlin.time.Clock
import kotlin.time.Instant

/** Session joined with its registered client's launch identity and display name. */
public data class StoredAcpSession(
    public val sessionId: AcpSessionId,
    public val environmentId: String,
    public val externalSessionId: String,
    public val cwd: String,
    public val title: String,
    public val manuallyRenamed: Boolean = false,
    public val archived: Boolean,
    public val lastConfig: List<AcpConfigOption>,
    public val lastUsage: AcpContextUsage?,
    public val createdAt: Instant,
    public val updatedAt: Instant,
    public val clientConfigId: String,
    public val clientName: String,
    public val clientCommand: String,
    public val clientArgs: List<String>,
)

public data class AcpCatalogRow(public val session: StoredAcpSession, public val latestSeq: Int)

public data class AcpTailState(
    public val pendingAsk: AcpAskUserEntry? = null,
    public val stopped: Boolean = false,
    public val interrupted: Boolean = false,
    public val hasQueuedContinuation: Boolean = false,
)

public class AcpClientConfigConflict(message: String, cause: Throwable? = null) : IllegalStateException(message, cause)

/** Layer 1 persistent store for ACP profiles, defaults, sessions, and commits. */
public interface AcpStore {
    public suspend fun listClientConfigs(): List<AcpClientConfig>
    public suspend fun getClientConfig(id: String): AcpClientConfig?
    public suspend fun upsertClientConfig(
        id: String?,
        name: String,
        environmentId: String,
        command: String,
        args: List<String>,
        defaults: Map<String, String>,
    ): AcpClientConfig
    public suspend fun deleteClientConfig(id: String): Boolean

    /** Updates only the cache, and only if the observed launch settings are still current. */
    public suspend fun cacheClientConfigOptions(
        observed: AcpClientConfig,
        options: List<AcpConfigOption>,
    ): AcpClientConfig?

    /** Reserves an ID for bridge launch without publishing a partially created session. */
    public suspend fun allocateSessionId(): AcpSessionId

    public suspend fun createSession(
        clientConfig: AcpClientConfig,
        externalSessionId: String,
        cwd: String,
        title: String,
        initialConfig: List<AcpConfigOption> = emptyList(),
        initialUsage: AcpContextUsage? = null,
        sessionId: AcpSessionId? = null,
    ): StoredAcpSession

    public suspend fun getSession(sessionId: AcpSessionId): StoredAcpSession?

    public suspend fun listSessions(
        environmentId: String? = null,
        includeArchived: Boolean = false,
    ): List<StoredAcpSession>

    /** Reads directory rows and durable tail sequences (or -1) in one snapshot. */
    public suspend fun listSessionsWithLatestSeq(environmentId: String?, includeArchived: Boolean): List<AcpCatalogRow>

    /** Reads each session's durable boundary and ask facts as of the requested sequences. */
    public suspend fun deriveTailStatesBatch(
        latestSeqBySession: Map<AcpSessionId, Int>,
    ): Map<AcpSessionId, AcpTailState>

    public suspend fun deriveTailState(sessionId: AcpSessionId): AcpTailState {
        val seq = latestSeq(sessionId)
        return if (seq < 0) AcpTailState() else deriveTailStatesBatch(mapOf(sessionId to seq)).getValue(sessionId)
    }

    public suspend fun updateSessionSnapshots(
        sessionId: AcpSessionId,
        lastConfig: List<AcpConfigOption>? = null,
        lastUsage: AcpContextUsage? = null,
    ): StoredAcpSession?

    /** Updates the session title from an external/automatic source unless the user manually renamed it. */
    public suspend fun updateAutoTitle(sessionId: AcpSessionId, title: String): StoredAcpSession?

    public suspend fun renameSession(sessionId: AcpSessionId, title: String): StoredAcpSession?

    public suspend fun setArchived(sessionId: AcpSessionId, archived: Boolean): StoredAcpSession?

    public suspend fun deleteSession(sessionId: AcpSessionId): Boolean

    /** Appends an immutable commit with a monotonically increasing index (PG-first truth). */
    public suspend fun appendCommit(
        sessionId: AcpSessionId,
        type: AcpCommitType,
        payloadJson: String,
        createdAt: Instant = Clock.System.now(),
    ): AcpCommitRecord
    public suspend fun hasScheduleFailure(sessionId: AcpSessionId, receipt: String): Boolean
    public suspend fun appendScheduleFailure(sessionId: AcpSessionId, receipt: String, payloadJson: String): AcpCommitRecord?

    public suspend fun latestSeq(sessionId: AcpSessionId): Int
    public suspend fun countCommitsIn(
        sessionId: AcpSessionId, fromInclusive: Int, toInclusive: Int, types: Set<AcpCommitType>,
    ): Int
    public suspend fun queryCommits(
        sessionId: AcpSessionId, fromInclusive: Int, toInclusive: Int, types: Set<AcpCommitType>,
        direction: AcpCommitDirection, limit: Int,
    ): AcpCommitPage

    public suspend fun readEvents(
        sessionId: AcpSessionId,
        afterSeq: Int? = null,
        beforeSeq: Int? = null,
        limit: Int = 100,
        view: AcpReadView = AcpReadView.Full,
    ): AcpReadPage = readLinearEvents(sessionId, afterSeq, beforeSeq, limit, view)

    /** The oldest unanswered entry in the latest durable ask snapshot. */
    public suspend fun deriveTailAwaitingAnswer(sessionId: AcpSessionId): AcpAskUserEntry? =
        readAskLedger(sessionId).pending
    public suspend fun deriveTailInterrupted(sessionId: AcpSessionId): Boolean = deriveTailState(sessionId).interrupted
}

private fun clientConfigIdOrNew(id: String?): String =
    id?.takeIf { it.isNotBlank() } ?: UUID.randomUUID().toString()

internal const val AcpCatalogTailBatchSize = 128

private fun AcpClientConfig.matchesLaunch(environmentId: String, command: String, args: List<String>): Boolean =
    this.environmentId == environmentId && this.command == command && this.args == args

internal fun AcpCommitRecord.parsePayload(): JsonObject? =
    runCatching { AcpContractJson.parseToJsonElement(payloadJson) as? JsonObject }.getOrNull()

internal fun JsonObject.stringField(name: String): String? =
    (get(name) as? JsonPrimitive)?.takeIf { it.isString }?.content

private val UnconditionalTailBoundaryTypes = setOf(AcpCommitType.UserMessage, AcpCommitType.TurnFinished, AcpCommitType.Stopped)
private val TailBoundaryTypes = UnconditionalTailBoundaryTypes + AcpCommitType.Error

private fun AcpCommitRecord.isTerminalBoundary(): Boolean = when (type) {
    AcpCommitType.UserMessage, AcpCommitType.TurnFinished, AcpCommitType.Stopped -> true
    // Transport and schedule failures are diagnostics, not proof the turn completed.
    AcpCommitType.Error -> parsePayload().let { payload ->
        payload?.containsKey("schedule_id") != true &&
            (payload?.get("interrupted") as? JsonPrimitive)?.booleanOrNull != true
    }
    else -> false
}

private fun readViewTypes(view: AcpReadView): Set<AcpCommitType> = when (view) {
    AcpReadView.Full -> AcpCommitType.entries.toSet()
    AcpReadView.Messages -> setOf(
        AcpCommitType.UserMessage, AcpCommitType.AssistantMessage, AcpCommitType.ToolCall,
        AcpCommitType.Error, AcpCommitType.AskUserSnapshot, AcpCommitType.Stopped,
    )
    AcpReadView.Summary -> setOf(
        AcpCommitType.UserMessage, AcpCommitType.AssistantMessage, AcpCommitType.TurnFinished,
        AcpCommitType.Error, AcpCommitType.AskUserSnapshot, AcpCommitType.Stopped,
    )
}

private fun Set<AcpCommitType>.sqlTypeList(): String = joinToString(", ") { "'${it.wireName}'" }

private suspend fun AcpStore.readLinearEvents(
    sessionId: AcpSessionId, afterSeq: Int?, beforeSeq: Int?, limit: Int, view: AcpReadView,
): AcpReadPage {
    val latest = latestSeq(sessionId)
    if (afterSeq == Int.MAX_VALUE || (beforeSeq != null && beforeSeq <= 0)) {
        return AcpReadPage(sessionId, emptyList(), latest, false)
    }
    val bounded = limit.coerceIn(1, 500)
    val direction = if (beforeSeq != null && afterSeq == null) AcpCommitDirection.Desc else AcpCommitDirection.Asc
    val fetched = queryCommits(
        sessionId, (afterSeq ?: -1) + 1, minOf(latest, beforeSeq?.minus(1) ?: latest),
        readViewTypes(view), direction, bounded + 1,
    ).records
    val hasMore = fetched.size > bounded
    val selected = if (hasMore && direction == AcpCommitDirection.Desc) fetched.drop(1) else fetched.take(bounded)
    return AcpReadPage(sessionId, selected, latest, hasMore)
}

private fun tailState(snapshot: String?, boundary: AcpCommitRecord?, hasQueuedContinuation: Boolean): AcpTailState {
    val pending = snapshot?.let { decodeAcpAskLedger(it).pending }
    return AcpTailState(pending, pending == null && boundary?.type == AcpCommitType.Stopped,
        pending == null && boundary?.type == AcpCommitType.UserMessage, hasQueuedContinuation)
}

/** DDL for the current PostgreSQL ACP model, not an upgrade path. */
public object PostgresAcpSchema {
    private val CommitTypeCheckValues = AcpCommitType.entries.toSet().sqlTypeList()

    public val Statements: List<String> = listOf(
        """
        CREATE TABLE acp_session_runtime (
            acp_session_id INTEGER PRIMARY KEY,
            client_config_id TEXT NOT NULL,
            external_session_id TEXT NOT NULL CHECK (external_session_id !~ '^[[:space:]]*$'),
            last_config_json TEXT NOT NULL DEFAULT '[]',
            last_usage_json TEXT,
            CONSTRAINT acp_session_runtime_session_fk
                FOREIGN KEY (acp_session_id, client_config_id)
                REFERENCES sessions(acp_session_id, client_config_id) ON DELETE CASCADE,
            UNIQUE (client_config_id, external_session_id)
        )
        """.trimIndent(),
        """
        CREATE TABLE acp_session_commits (
            acp_session_id INTEGER NOT NULL REFERENCES sessions(acp_session_id) ON DELETE CASCADE,
            commit_index INTEGER NOT NULL CHECK (commit_index >= 0),
            type TEXT NOT NULL CHECK (type IN ($CommitTypeCheckValues)),
            created_at TIMESTAMPTZ NOT NULL,
            payload_json TEXT NOT NULL,
            schedule_receipt TEXT,
            PRIMARY KEY (acp_session_id, commit_index)
        )
        """.trimIndent(),
        "CREATE UNIQUE INDEX idx_acp_commits_schedule_receipt ON acp_session_commits(acp_session_id, schedule_receipt) WHERE schedule_receipt IS NOT NULL",
        "CREATE INDEX idx_acp_session_commits_session_type_index ON acp_session_commits(acp_session_id, type, commit_index DESC)",
        """
        CREATE VIEW acp_sessions AS
        SELECT s.acp_session_id, s.client_config_id, r.external_session_id, s.cwd, COALESCE(s.name, '') AS title,
               s.archived, r.last_config_json, r.last_usage_json, s.created_at, s.updated_at
        FROM sessions s JOIN acp_session_runtime r ON r.acp_session_id = s.acp_session_id
        WHERE s.kind = 'acp'
        """.trimIndent(),
        "REVOKE ALL PRIVILEGES ON TABLE acp_session_runtime FROM PUBLIC",
    )

    public fun ensureSchema(connection: Connection) {
        val ownsTransaction = connection.autoCommit
        if (ownsTransaction) connection.autoCommit = false
        try {
            ensureKodexPostgresSchema(connection)
            var catalog = PostgresSchemaCatalog(connection)
            if (listOf("acp_session_runtime", "acp_session_commits", "acp_submit_commands", "acp_sessions").none(catalog::hasRelation)) {
                connection.createStatement().use { stmt -> Statements.forEach { stmt.execute(it) } }
                catalog = PostgresSchemaCatalog(connection)
            }
            requireSchema(catalog)
            if (ownsTransaction) connection.commit()
        } catch (failure: Throwable) {
            if (ownsTransaction) runCatching { connection.rollback() }.onFailure(failure::addSuppressed)
            throw failure
        } finally {
            if (ownsTransaction) connection.autoCommit = true
        }
    }

    private fun requireSchema(catalog: PostgresSchemaCatalog) = with(catalog) {
        requireTable("acp_session_runtime", "acp_session_id:int4!", "client_config_id:text!", "external_session_id:text!", "last_config_json:text!", "last_usage_json:text")
        requireTable(
            "acp_session_commits", "acp_session_id:int4!", "commit_index:int4!", "type:text!",
            "created_at:timestamptz!", "payload_json:text!", "schedule_receipt:text",
        )
        check(!hasRelation("acp_submit_commands")) { "Legacy acp_submit_commands exists; run the ACP control queue migration." }
        requireReadOnlyView(
            "acp_sessions", "acp_session_id:int4", "client_config_id:text", "external_session_id:text", "cwd:text",
            "title:text", "archived:bool", "last_config_json:text", "last_usage_json:text", "created_at:timestamptz", "updated_at:timestamptz",
        )
        requireConstraint("acp_session_runtime", "PRIMARY KEY (acp_session_id)")
        requireConstraint("acp_session_runtime", "UNIQUE (client_config_id, external_session_id)")
        requireConstraint(
            "acp_session_runtime",
            "FOREIGN KEY (acp_session_id, client_config_id) REFERENCES sessions(acp_session_id, client_config_id) ON DELETE CASCADE",
            "acp_session_runtime_session_fk",
        )
        requireCheck("acp_session_runtime", "acp_session_runtime_external_session_id_check")
        requireConstraint("acp_session_commits", "FOREIGN KEY (acp_session_id) REFERENCES sessions(acp_session_id) ON DELETE CASCADE")
        requireConstraint("acp_session_commits", "PRIMARY KEY (acp_session_id, commit_index)")
        requireCheck("acp_session_commits", "acp_session_commits_commit_index_check")
        requireCheck("acp_session_commits", "acp_session_commits_type_check", AcpCommitType.entries.map { "'${it.wireName}'" })
        requireIndexes("acp_session_commits", "idx_acp_commits_schedule_receipt", "idx_acp_session_commits_session_type_index")
    }
}

/** PostgreSQL implementation of [AcpStore] backed by [DataSource]. */
public class PostgresAcpStore(
    private val dataSource: DataSource,
) : AcpStore {
    private val configListSerializer = ListSerializer(AcpConfigOption.serializer())
    private val stringListSerializer = ListSerializer(String.serializer())
    private val stringMapSerializer = MapSerializer(String.serializer(), String.serializer())

    public fun ensureSchema() {
        dataSource.connection.use { conn ->
            PostgresAcpSchema.ensureSchema(conn)
        }
    }

    override suspend fun listClientConfigs(): List<AcpClientConfig> = withContext(Dispatchers.IO) {
        dataSource.connection.use { conn ->
            conn.prepareStatement("SELECT * FROM acp_client_configs ORDER BY name, config_id").use { ps ->
                ps.executeQuery().use { rs ->
                    buildList { while (rs.next()) add(readClientConfig(rs)) }
                }
            }
        }
    }

    override suspend fun getClientConfig(id: String): AcpClientConfig? = withContext(Dispatchers.IO) {
        dataSource.connection.use { conn ->
            conn.prepareStatement("SELECT * FROM acp_client_configs WHERE config_id = ?").use { ps ->
                ps.setString(1, id)
                ps.executeQuery().use { rs -> if (rs.next()) readClientConfig(rs) else null }
            }
        }
    }

    override suspend fun upsertClientConfig(
        id: String?,
        name: String,
        environmentId: String,
        command: String,
        args: List<String>,
        defaults: Map<String, String>,
    ): AcpClientConfig = withContext(Dispatchers.IO) {
        dataSource.connection.use { conn ->
            conn.prepareStatement(
                """
                INSERT INTO acp_client_configs(config_id, name, environment_id, command, args_json, defaults_json, updated_at)
                VALUES (?, ?, ?, ?, ?, ?, ?)
                ON CONFLICT (config_id) DO UPDATE
                SET name = EXCLUDED.name, defaults_json = EXCLUDED.defaults_json, updated_at = EXCLUDED.updated_at
                WHERE (acp_client_configs.environment_id, acp_client_configs.command, acp_client_configs.args_json::jsonb)
                    = (EXCLUDED.environment_id, EXCLUDED.command, EXCLUDED.args_json::jsonb)
                RETURNING *
                """.trimIndent(),
            ).use { ps ->
                ps.setString(1, clientConfigIdOrNew(id))
                ps.setString(2, name)
                ps.setString(3, environmentId)
                ps.setString(4, command)
                ps.setString(5, AcpContractJson.encodeToString(stringListSerializer, args))
                ps.setString(6, AcpContractJson.encodeToString(stringMapSerializer, defaults))
                ps.setTimestamp(7, Timestamp(Clock.System.now().toEpochMilliseconds()))
                ps.executeQuery().use { rs ->
                    if (!rs.next()) throw AcpClientConfigConflict("Changing the launch identity requires a new ACP client configuration.")
                    readClientConfig(rs)
                }
            }
        }
    }

    override suspend fun deleteClientConfig(id: String): Boolean = withContext(Dispatchers.IO) {
        dataSource.connection.use { conn ->
            conn.prepareStatement("DELETE FROM acp_client_configs WHERE config_id = ?").use { ps ->
                ps.setString(1, id)
                try {
                    ps.executeUpdate() > 0
                } catch (failure: SQLException) {
                    if (failure.sqlState != "23503") throw failure
                    throw AcpClientConfigConflict("The ACP client configuration is still referenced by sessions.", failure)
                }
            }
        }
    }

    override suspend fun cacheClientConfigOptions(
        observed: AcpClientConfig,
        options: List<AcpConfigOption>,
    ): AcpClientConfig? = withContext(Dispatchers.IO) {
        dataSource.connection.use { conn ->
            conn.prepareStatement(
                """
                UPDATE acp_client_configs SET cached_config_options_json = ?, updated_at = ?
                WHERE config_id = ? AND environment_id = ? AND command = ? AND args_json::jsonb = ?::jsonb
                RETURNING *
                """.trimIndent(),
            ).use { ps ->
                ps.setString(1, AcpContractJson.encodeToString(configListSerializer, options))
                ps.setTimestamp(2, Timestamp(Clock.System.now().toEpochMilliseconds()))
                ps.setString(3, observed.id)
                ps.setString(4, observed.environmentId)
                ps.setString(5, observed.command)
                ps.setString(6, AcpContractJson.encodeToString(stringListSerializer, observed.args))
                ps.executeQuery().use { rs -> if (rs.next()) readClientConfig(rs) else null }
            }
        }
    }

    private fun readClientConfig(rs: ResultSet): AcpClientConfig = AcpClientConfig(
        id = rs.getString("config_id"),
        name = rs.getString("name"),
        environmentId = rs.getString("environment_id"),
        command = rs.getString("command"),
        args = AcpContractJson.decodeFromString(stringListSerializer, rs.getString("args_json")),
        defaults = AcpContractJson.decodeFromString(stringMapSerializer, rs.getString("defaults_json")),
        cachedConfigOptions = AcpContractJson.decodeFromString(configListSerializer, rs.getString("cached_config_options_json")),
        updatedAt = Instant.fromEpochMilliseconds(rs.getTimestamp("updated_at").time),
    )

    override suspend fun allocateSessionId(): AcpSessionId = withContext(Dispatchers.IO) {
        dataSource.connection.use { conn ->
            conn.createStatement().use { stmt ->
                stmt.executeQuery("SELECT nextval('acp_session_id_seq')").use { rs ->
                    check(rs.next())
                    AcpSessionId(rs.getInt(1))
                }
            }
        }
    }

    override suspend fun createSession(
        clientConfig: AcpClientConfig,
        externalSessionId: String,
        cwd: String,
        title: String,
        initialConfig: List<AcpConfigOption>,
        initialUsage: AcpContextUsage?,
        sessionId: AcpSessionId?,
    ): StoredAcpSession = withContext(Dispatchers.IO) {
        require(externalSessionId.isNotBlank()) { "ACP external session ID must not be blank." }
        val now = Clock.System.now()
        val configJson = AcpContractJson.encodeToString(configListSerializer, initialConfig)
        val usageJson = initialUsage?.let { AcpContractJson.encodeToString(AcpContextUsage.serializer(), it) }
        dataSource.connection.use { conn ->
            conn.prepareStatement(
                """
                WITH client AS (
                    SELECT config_id, name, environment_id, command, args_json
                    FROM acp_client_configs
                    WHERE config_id = ? AND environment_id = ? AND command = ? AND args_json::jsonb = ?::jsonb
                    FOR KEY SHARE
                ), inserted_session AS (
                    INSERT INTO sessions(kind, client_config_id, cwd, name, created_at, updated_at, acp_session_id)
                    SELECT 'acp', config_id, ?, ?, ?, ?, COALESCE(?::integer, nextval('acp_session_id_seq')::integer)
                    FROM client
                    RETURNING *
                ), inserted_runtime AS (
                    INSERT INTO acp_session_runtime(acp_session_id, client_config_id, external_session_id, last_config_json, last_usage_json)
                    SELECT acp_session_id, client_config_id, ?, ?, ? FROM inserted_session
                    RETURNING *
                )
                SELECT $AcpSessionColumns FROM inserted_session s
                JOIN inserted_runtime r ON r.acp_session_id = s.acp_session_id
                JOIN client cfg ON cfg.config_id = s.client_config_id
                """.trimIndent(),
            ).use { ps ->
                ps.setString(1, clientConfig.id)
                ps.setString(2, clientConfig.environmentId)
                ps.setString(3, clientConfig.command)
                ps.setString(4, AcpContractJson.encodeToString(stringListSerializer, clientConfig.args))
                ps.setString(5, cwd)
                ps.setString(6, title)
                ps.setTimestamp(7, Timestamp(now.toEpochMilliseconds()))
                ps.setTimestamp(8, Timestamp(now.toEpochMilliseconds()))
                ps.setObject(9, sessionId?.value)
                ps.setString(10, externalSessionId)
                ps.setString(11, configJson)
                ps.setString(12, usageJson)
                ps.executeQuery().use { rs ->
                    if (!rs.next()) throw AcpClientConfigConflict("The ACP client configuration changed during launch.")
                    readStoredSession(rs)
                }
            }
        }
    }

    override suspend fun getSession(sessionId: AcpSessionId): StoredAcpSession? = withContext(Dispatchers.IO) {
        dataSource.connection.use { conn ->
            conn.prepareStatement(
                """
                SELECT $AcpSessionColumns FROM $AcpSessionJoin WHERE s.acp_session_id = ?
                """.trimIndent(),
            ).use { ps ->
                ps.setInt(1, sessionId.value)
                ps.executeQuery().use { rs ->
                    if (!rs.next()) null else readStoredSession(rs)
                }
            }
        }
    }

    override suspend fun listSessions(
        environmentId: String?,
        includeArchived: Boolean,
    ): List<StoredAcpSession> = readSessionRows(environmentId, includeArchived, withLatestSeq = false, ::readStoredSession)

    override suspend fun listSessionsWithLatestSeq(environmentId: String?, includeArchived: Boolean): List<AcpCatalogRow> =
        readSessionRows(environmentId, includeArchived, withLatestSeq = true) { rs ->
            AcpCatalogRow(readStoredSession(rs), rs.getInt("latest_seq"))
        }

    private suspend fun <T> readSessionRows(
        environmentId: String?,
        includeArchived: Boolean,
        withLatestSeq: Boolean,
        readRow: (ResultSet) -> T,
    ): List<T> = withContext(Dispatchers.IO) {
        val where = buildList {
            add("s.kind = 'acp'")
            if (environmentId != null) add("cfg.environment_id = ?")
            if (!includeArchived) add("s.archived = FALSE")
        }
        val sql = buildString {
            append("SELECT $AcpSessionColumns")
            if (withLatestSeq) append(", COALESCE(tail.commit_index, -1) AS latest_seq")
            append(" FROM $AcpSessionJoin")
            if (withLatestSeq) {
                append(
                    """
                     LEFT JOIN LATERAL (
                        SELECT c.commit_index FROM acp_session_commits c
                        WHERE c.acp_session_id = s.acp_session_id
                        ORDER BY c.commit_index DESC
                        LIMIT 1
                    ) tail ON TRUE
                    """.trimIndent().prependIndent(" "),
                )
            }
            if (where.isNotEmpty()) {
                append(" WHERE ")
                append(where.joinToString(" AND "))
            }
            append(" ORDER BY s.updated_at DESC NULLS LAST, s.session_id DESC")
        }
        dataSource.connection.use { conn ->
            conn.prepareStatement(sql).use { ps ->
                if (environmentId != null) ps.setString(1, environmentId)
                ps.executeQuery().use { rs ->
                    buildList {
                        while (rs.next()) add(readRow(rs))
                    }
                }
            }
        }
    }

    override suspend fun deriveTailStatesBatch(
        latestSeqBySession: Map<AcpSessionId, Int>,
    ): Map<AcpSessionId, AcpTailState> {
        if (latestSeqBySession.isEmpty()) return emptyMap()
        require(latestSeqBySession.size <= AcpCatalogTailBatchSize)
        val requested = latestSeqBySession.entries.toList()
        return withContext(Dispatchers.IO) {
            dataSource.connection.use { conn ->
                conn.prepareStatement(
                    """
                    SELECT requested.session_id, snapshot.payload_json,
                           boundary.commit_index, boundary.type, boundary.created_at, boundary.payload_json,
                           EXISTS (
                               SELECT 1 FROM jsonb_array_elements_text(snapshot.payload_json::jsonb -> 'continuation_ask_ids') ask(id)
                               WHERE NOT EXISTS (
                                   SELECT 1 FROM acp_session_commits
                                   WHERE acp_session_id = requested.session_id
                                     AND commit_index > snapshot.commit_index AND commit_index <= requested.latest_seq
                                     AND (type = '${AcpCommitType.Stopped.wireName}'
                                         OR (type IN ('${AcpCommitType.UserMessage.wireName}', '${AcpCommitType.Error.wireName}')
                                             AND payload_json::jsonb ->> '$AnswerAskIdField' = ask.id))
                               )
                           ) AS has_queued_continuation
                    FROM (VALUES ${requested.joinToString(", ") { "(?::integer, ?::integer)" }})
                         AS requested(session_id, latest_seq)
                    LEFT JOIN LATERAL (
                        SELECT commit_index, payload_json FROM acp_session_commits
                        WHERE acp_session_id = requested.session_id AND commit_index <= requested.latest_seq
                          AND type = '${AcpCommitType.AskUserSnapshot.wireName}'
                        ORDER BY commit_index DESC LIMIT 1
                    ) snapshot ON TRUE
                    LEFT JOIN LATERAL (
                        SELECT candidate.* FROM (VALUES ${UnconditionalTailBoundaryTypes.joinToString { "('${it.wireName}')" }}) kinds(type)
                        CROSS JOIN LATERAL (
                            SELECT commit_index, type, created_at, payload_json FROM acp_session_commits
                            WHERE acp_session_id = requested.session_id AND commit_index <= requested.latest_seq AND type = kinds.type
                            ORDER BY commit_index DESC LIMIT 1
                        ) candidate
                        ORDER BY candidate.commit_index DESC LIMIT 1
                    ) base ON TRUE
                    LEFT JOIN LATERAL (
                        SELECT commit_index, type, created_at, payload_json FROM acp_session_commits
                        WHERE acp_session_id = requested.session_id AND commit_index <= requested.latest_seq
                          AND commit_index > COALESCE(base.commit_index, -1) AND type = '${AcpCommitType.Error.wireName}'
                        UNION ALL
                        SELECT base.commit_index, base.type, base.created_at, base.payload_json WHERE base.commit_index IS NOT NULL
                    ) boundary ON TRUE
                    ORDER BY requested.session_id, boundary.commit_index DESC
                    """.trimIndent(),
                ).use { ps ->
                    requested.forEachIndexed { index, (sessionId, latestSeq) ->
                        ps.setInt(index * 2 + 1, sessionId.value)
                        ps.setInt(index * 2 + 2, latestSeq)
                    }
                    ps.executeQuery().use { rs ->
                        val snapshots = mutableMapOf<AcpSessionId, String?>()
                        val boundaries = mutableMapOf<AcpSessionId, AcpCommitRecord>()
                        val queuedContinuations = mutableSetOf<AcpSessionId>()
                        while (rs.next()) {
                            val id = AcpSessionId(rs.getInt(1))
                            snapshots[id] = rs.getString(2)
                            if (rs.getBoolean(7)) queuedContinuations += id
                            val type = rs.getString(4)
                            if (id !in boundaries && type != null) {
                                val record = AcpCommitRecord(rs.getInt(3), checkNotNull(AcpCommitType.fromWireNameOrNull(type)),
                                    Instant.fromEpochMilliseconds(rs.getTimestamp(5).time), rs.getString(6))
                                if (record.isTerminalBoundary()) boundaries[id] = record
                            }
                        }
                        requested.associate { (id, _) -> id to tailState(snapshots[id], boundaries[id], id in queuedContinuations) }
                    }
                }
            }
        }
    }

    override suspend fun updateSessionSnapshots(
        sessionId: AcpSessionId,
        lastConfig: List<AcpConfigOption>?,
        lastUsage: AcpContextUsage?,
    ): StoredAcpSession? = withContext(Dispatchers.IO) {
        val now = Clock.System.now()
        val configJson = lastConfig?.let { AcpContractJson.encodeToString(configListSerializer, it) }
        val usageJson = lastUsage?.let { AcpContractJson.encodeToString(AcpContextUsage.serializer(), it) }
        dataSource.connection.use { conn ->
            conn.prepareStatement(
                """
                WITH updated AS (
                    UPDATE sessions SET updated_at = ?
                    WHERE acp_session_id = ? RETURNING acp_session_id
                ), snapshots(config_json, usage_json) AS (VALUES (?::text, ?::text))
                UPDATE acp_session_runtime r
                SET last_config_json = COALESCE(snapshots.config_json, r.last_config_json),
                    last_usage_json = COALESCE(snapshots.usage_json, r.last_usage_json)
                FROM updated, snapshots
                WHERE r.acp_session_id = updated.acp_session_id
                  AND (snapshots.config_json IS NOT NULL OR snapshots.usage_json IS NOT NULL)
                """.trimIndent(),
            ).use { ps ->
                ps.setTimestamp(1, Timestamp(now.toEpochMilliseconds()))
                ps.setInt(2, sessionId.value)
                ps.setString(3, configJson)
                ps.setString(4, usageJson)
                ps.executeUpdate()
            }
        }
        getSession(sessionId)
    }

    override suspend fun updateAutoTitle(sessionId: AcpSessionId, title: String): StoredAcpSession? =
        withContext(Dispatchers.IO) {
            val now = Clock.System.now()
            val updated = dataSource.connection.use { conn ->
                conn.prepareStatement(
                    """
                    UPDATE sessions
                    SET name = ?, updated_at = ?
                    WHERE acp_session_id = ? AND NOT manually_renamed AND name IS DISTINCT FROM ?
                    """.trimIndent(),
                ).use { ps ->
                    ps.setString(1, title)
                    ps.setTimestamp(2, Timestamp(now.toEpochMilliseconds()))
                    ps.setInt(3, sessionId.value)
                    ps.setString(4, title)
                    ps.executeUpdate()
                }
            }
            if (updated == 0) null else getSession(sessionId)
        }

    override suspend fun renameSession(sessionId: AcpSessionId, title: String): StoredAcpSession? =
        withContext(Dispatchers.IO) {
            val now = Clock.System.now()
            val updated = dataSource.connection.use { conn ->
                conn.prepareStatement(
                    "UPDATE sessions SET name = ?, manually_renamed = TRUE, updated_at = ? WHERE acp_session_id = ?",
                ).use { ps ->
                    ps.setString(1, title)
                    ps.setTimestamp(2, Timestamp(now.toEpochMilliseconds()))
                    ps.setInt(3, sessionId.value)
                    ps.executeUpdate()
                }
            }
            if (updated == 0) null else getSession(sessionId)
        }

    override suspend fun setArchived(sessionId: AcpSessionId, archived: Boolean): StoredAcpSession? =
        withContext(Dispatchers.IO) {
            val now = Clock.System.now()
            dataSource.connection.use { conn ->
                conn.prepareStatement(
                    "UPDATE sessions SET archived = ?, updated_at = ? WHERE acp_session_id = ?",
                ).use { ps ->
                    ps.setBoolean(1, archived)
                    ps.setTimestamp(2, Timestamp(now.toEpochMilliseconds()))
                    ps.setInt(3, sessionId.value)
                    ps.executeUpdate()
                }
            }
            getSession(sessionId)
        }

    override suspend fun deleteSession(sessionId: AcpSessionId): Boolean = withContext(Dispatchers.IO) {
        dataSource.connection.use { conn ->
            conn.prepareStatement("DELETE FROM sessions WHERE acp_session_id = ?").use { ps ->
                ps.setInt(1, sessionId.value)
                ps.executeUpdate() > 0
            }
        }
    }

    override suspend fun appendCommit(
        sessionId: AcpSessionId,
        type: AcpCommitType,
        payloadJson: String,
        createdAt: Instant,
    ): AcpCommitRecord = checkNotNull(appendCommit(sessionId, type, payloadJson, createdAt, receipt = null))

    override suspend fun hasScheduleFailure(sessionId: AcpSessionId, receipt: String): Boolean =
        withContext(Dispatchers.IO) {
            dataSource.connection.use { conn ->
                conn.prepareStatement("SELECT 1 FROM acp_session_commits WHERE acp_session_id = ? AND schedule_receipt = ?").use { ps ->
                    ps.setInt(1, sessionId.value)
                    ps.setString(2, receipt)
                    ps.executeQuery().use { it.next() }
                }
            }
        }

    override suspend fun appendScheduleFailure(sessionId: AcpSessionId, receipt: String, payloadJson: String): AcpCommitRecord? =
        appendCommit(sessionId, AcpCommitType.Error, payloadJson, Clock.System.now(), receipt)

    private suspend fun appendCommit(
        sessionId: AcpSessionId,
        type: AcpCommitType,
        payloadJson: String,
        createdAt: Instant,
        receipt: String?,
    ): AcpCommitRecord? = withContext(Dispatchers.IO) {
        dataSource.connection.use { conn ->
            val prevAutoCommit = conn.autoCommit
            conn.autoCommit = false
            try {
                // Row lock on the parent serializes index allocation and insertion.
                conn.prepareStatement("SELECT 1 FROM sessions WHERE acp_session_id = ? FOR UPDATE").use { ps ->
                    ps.setInt(1, sessionId.value)
                    ps.executeQuery().use { check(it.next()) { "ACP session ${sessionId.value} does not exist." } }
                }
                val nextIndex = conn.prepareStatement(
                    "SELECT COALESCE(MAX(commit_index), -1) + 1 FROM acp_session_commits WHERE acp_session_id = ?",
                ).use { ps ->
                    ps.setInt(1, sessionId.value)
                    ps.executeQuery().use { rs -> rs.next(); rs.getInt(1) }
                }
                val inserted = conn.prepareStatement(
                    """INSERT INTO acp_session_commits(acp_session_id, commit_index, type, created_at, payload_json, schedule_receipt)
                        VALUES (?, ?, ?, ?, ?, ?)
                        ON CONFLICT (acp_session_id, schedule_receipt) WHERE schedule_receipt IS NOT NULL DO NOTHING""",
                ).use { ps ->
                    ps.setInt(1, sessionId.value)
                    ps.setInt(2, nextIndex)
                    ps.setString(3, type.wireName)
                    ps.setTimestamp(4, Timestamp(createdAt.toEpochMilliseconds()))
                    ps.setString(5, payloadJson)
                    ps.setString(6, receipt)
                    ps.executeUpdate()
                }
                if (inserted == 0) {
                    conn.rollback()
                    return@withContext null
                }
                conn.prepareStatement("UPDATE sessions SET updated_at = ? WHERE acp_session_id = ?").use { ps ->
                    ps.setTimestamp(1, Timestamp(createdAt.toEpochMilliseconds()))
                    ps.setInt(2, sessionId.value)
                    ps.executeUpdate()
                }
                conn.commit()
                AcpCommitRecord(nextIndex, type, createdAt, payloadJson)
            } catch (ex: Exception) {
                runCatching { conn.rollback() }
                throw ex
            } finally {
                runCatching { conn.autoCommit = prevAutoCommit }
            }
        }
    }

    override suspend fun latestSeq(sessionId: AcpSessionId): Int = withContext(Dispatchers.IO) {
        dataSource.connection.use { conn ->
            conn.prepareStatement("SELECT COALESCE(MAX(commit_index), -1) FROM acp_session_commits WHERE acp_session_id = ?").use { ps ->
                ps.setInt(1, sessionId.value)
                ps.executeQuery().use { rs ->
                    if (rs.next()) rs.getInt(1) else -1
                }
            }
        }
    }

    override suspend fun countCommitsIn(
        sessionId: AcpSessionId, fromInclusive: Int, toInclusive: Int, types: Set<AcpCommitType>,
    ): Int = withContext(Dispatchers.IO) {
        if (types.isEmpty() || fromInclusive > toInclusive) return@withContext 0
        dataSource.connection.use { conn ->
            conn.prepareStatement(
                """SELECT COUNT(*) FROM acp_session_commits
                    WHERE acp_session_id = ? AND commit_index BETWEEN ? AND ? AND type IN (${types.sqlTypeList()})""",
            ).use { ps ->
                ps.setInt(1, sessionId.value)
                ps.setInt(2, fromInclusive)
                ps.setInt(3, toInclusive)
                ps.executeQuery().use { rs -> check(rs.next()); rs.getInt(1) }
            }
        }
    }

    override suspend fun queryCommits(
        sessionId: AcpSessionId, fromInclusive: Int, toInclusive: Int, types: Set<AcpCommitType>,
        direction: AcpCommitDirection, limit: Int,
    ): AcpCommitPage = withContext(Dispatchers.IO) {
        require(limit > 0) { "Commit page limit must be positive." }
        if (types.isEmpty() || fromInclusive > toInclusive) return@withContext AcpCommitPage(emptyList())
        val order = if (direction == AcpCommitDirection.Desc) "DESC" else "ASC"
        val fetched = dataSource.connection.use { conn ->
            conn.prepareStatement(
                """SELECT commit_index, type, created_at, payload_json FROM acp_session_commits
                    WHERE acp_session_id = ? AND commit_index BETWEEN ? AND ? AND type IN (${types.sqlTypeList()})
                    ORDER BY commit_index $order LIMIT ?""",
            ).use { ps ->
                ps.setInt(1, sessionId.value)
                ps.setInt(2, fromInclusive)
                ps.setInt(3, toInclusive)
                ps.setInt(4, limit)
                ps.executeQuery().use { rs -> buildList { while (rs.next()) add(readCommit(rs)) } }
            }
        }
        AcpCommitPage(if (direction == AcpCommitDirection.Desc) fetched.asReversed() else fetched)
    }

    private fun readCommit(rs: ResultSet): AcpCommitRecord = AcpCommitRecord(
        rs.getInt(1),
        checkNotNull(AcpCommitType.fromWireNameOrNull(rs.getString(2))) { "Unknown ACP commit type." },
        Instant.fromEpochMilliseconds(rs.getTimestamp(3).time),
        rs.getString(4),
    )

    private fun readStoredSession(rs: ResultSet): StoredAcpSession =
        StoredAcpSession(
            sessionId = AcpSessionId(rs.getInt("acp_session_id")),
            environmentId = rs.getString("environment_id"),
            externalSessionId = rs.getString("external_session_id"),
            cwd = rs.getString("cwd"),
            title = rs.getString("title"),
            manuallyRenamed = rs.getBoolean("manually_renamed"),
            archived = rs.getBoolean("archived"),
            lastConfig = AcpContractJson.decodeFromString(configListSerializer, rs.getString("last_config_json")),
            lastUsage = rs.getString("last_usage_json")?.let { AcpContractJson.decodeFromString(AcpContextUsage.serializer(), it) },
            createdAt = Instant.fromEpochMilliseconds(rs.getTimestamp("created_at").time),
            updatedAt = Instant.fromEpochMilliseconds(rs.getTimestamp("updated_at").time),
            clientConfigId = rs.getString("client_config_id"),
            clientName = rs.getString("client_name"),
            clientCommand = rs.getString("command"),
            clientArgs = AcpContractJson.decodeFromString(stringListSerializer, rs.getString("args_json")),
        )
}

private const val AcpSessionColumns =
    "s.acp_session_id, s.client_config_id, s.cwd, COALESCE(s.name, '') AS title, s.manually_renamed, s.archived, s.created_at, s.updated_at, " +
        "r.external_session_id, r.last_config_json, r.last_usage_json, cfg.name AS client_name, cfg.environment_id, cfg.command, cfg.args_json"
private const val AcpSessionJoin =
    "sessions s JOIN acp_session_runtime r ON r.acp_session_id = s.acp_session_id " +
        "JOIN acp_client_configs cfg ON cfg.config_id = s.client_config_id"

/** In-memory test double for [AcpStore] preserving identical PG-first and tail-derivation semantics. */
public class InMemoryAcpStore : AcpStore {
    private val mutex = Mutex()
    private var nextId = 1
    private val clientConfigs = linkedMapOf<String, AcpClientConfig>()
    private val sessions = linkedMapOf<AcpSessionId, StoredAcpSession>()
    private val commits = linkedMapOf<AcpSessionId, MutableList<AcpCommitRecord>>()
    private val scheduleFailures = mutableMapOf<AcpSessionId, MutableSet<String>>()

    override suspend fun listClientConfigs(): List<AcpClientConfig> = mutex.withLock {
        clientConfigs.values.sortedWith(compareBy({ it.name }, { it.id }))
    }

    override suspend fun getClientConfig(id: String): AcpClientConfig? = mutex.withLock { clientConfigs[id] }

    override suspend fun upsertClientConfig(
        id: String?,
        name: String,
        environmentId: String,
        command: String,
        args: List<String>,
        defaults: Map<String, String>,
    ): AcpClientConfig = mutex.withLock {
        val key = clientConfigIdOrNew(id)
        val current = clientConfigs[key]
        if (current != null && !current.matchesLaunch(environmentId, command, args)) {
            throw AcpClientConfigConflict("Changing the launch identity requires a new ACP client configuration.")
        }
        AcpClientConfig(
            id = key, name = name, environmentId = environmentId, command = command, args = args.toList(),
            defaults = defaults.toMap(), cachedConfigOptions = current?.cachedConfigOptions.orEmpty(), updatedAt = Clock.System.now(),
        ).also { clientConfigs[key] = it }
    }

    override suspend fun deleteClientConfig(id: String): Boolean = mutex.withLock {
        if (sessions.values.any { it.clientConfigId == id }) {
            throw AcpClientConfigConflict("The ACP client configuration is still referenced by sessions.")
        }
        clientConfigs.remove(id) != null
    }

    override suspend fun cacheClientConfigOptions(
        observed: AcpClientConfig,
        options: List<AcpConfigOption>,
    ): AcpClientConfig? = mutex.withLock {
        clientConfigs[observed.id]?.takeIf { it.matchesLaunch(observed.environmentId, observed.command, observed.args) }
            ?.copy(cachedConfigOptions = options.toList(), updatedAt = Clock.System.now())
            ?.also { clientConfigs[observed.id] = it }
    }

    override suspend fun allocateSessionId(): AcpSessionId = mutex.withLock { AcpSessionId(nextId++) }

    override suspend fun createSession(
        clientConfig: AcpClientConfig,
        externalSessionId: String,
        cwd: String,
        title: String,
        initialConfig: List<AcpConfigOption>,
        initialUsage: AcpContextUsage?,
        sessionId: AcpSessionId?,
    ): StoredAcpSession = mutex.withLock {
        val now = Clock.System.now()
        val id = sessionId ?: AcpSessionId(nextId++)
        check(id !in sessions) { "ACP session ID is already registered." }
        val client = clientConfigs[clientConfig.id]
        if (client == null || !client.matchesLaunch(clientConfig.environmentId, clientConfig.command, clientConfig.args)) {
            throw AcpClientConfigConflict("The ACP client configuration changed during launch.")
        }
        require(externalSessionId.isNotBlank()) { "ACP external session ID must not be blank." }
        check(sessions.values.none { it.clientConfigId == client.id && it.externalSessionId == externalSessionId }) {
            "ACP external session ID is already registered for this client."
        }
        val stored = StoredAcpSession(
            sessionId = id,
            environmentId = client.environmentId,
            externalSessionId = externalSessionId,
            cwd = cwd,
            title = title,
            archived = false,
            lastConfig = initialConfig,
            lastUsage = initialUsage,
            createdAt = now,
            updatedAt = now,
            clientConfigId = client.id,
            clientName = client.name,
            clientCommand = client.command,
            clientArgs = client.args,
        )
        sessions[id] = stored
        commits[id] = mutableListOf()
        stored
    }

    override suspend fun getSession(sessionId: AcpSessionId): StoredAcpSession? = mutex.withLock {
        sessions[sessionId]?.withClientName()
    }

    override suspend fun listSessions(
        environmentId: String?,
        includeArchived: Boolean,
    ): List<StoredAcpSession> = mutex.withLock {
        sessionRows(environmentId, includeArchived)
    }

    override suspend fun listSessionsWithLatestSeq(environmentId: String?, includeArchived: Boolean): List<AcpCatalogRow> =
        mutex.withLock {
            sessionRows(environmentId, includeArchived).map { AcpCatalogRow(it, commits[it.sessionId].orEmpty().size - 1) }
        }

    private fun sessionRows(environmentId: String?, includeArchived: Boolean): List<StoredAcpSession> =
        sessions.values
            .filter { (environmentId == null || it.environmentId == environmentId) && (includeArchived || !it.archived) }
            .sortedWith(compareByDescending<StoredAcpSession> { it.updatedAt }.thenByDescending { it.sessionId.value })
            .map { it.withClientName() }

    private fun StoredAcpSession.withClientName(): StoredAcpSession =
        copy(clientName = clientConfigs.getValue(clientConfigId).name)

    override suspend fun deriveTailStatesBatch(
        latestSeqBySession: Map<AcpSessionId, Int>,
    ): Map<AcpSessionId, AcpTailState> = mutex.withLock {
        require(latestSeqBySession.size <= AcpCatalogTailBatchSize)
        latestSeqBySession.mapValues { (id, latestSeq) ->
            val records = commits[id].orEmpty().asReversed().asSequence().filter { it.commitIndex <= latestSeq }.toList()
            val snapshot = records.firstOrNull { it.type == AcpCommitType.AskUserSnapshot }
            val boundary = records.firstOrNull { it.type in TailBoundaryTypes && it.isTerminalBoundary() }
            val continuations = snapshot?.let { decodeAcpAskLedger(it.payloadJson).continuations }.orEmpty()
            val hasQueuedContinuation = continuations.isNotEmpty() &&
                records.takeWhile { it.commitIndex > checkNotNull(snapshot).commitIndex }
                    .outstandingAskContinuations(continuations).isNotEmpty()
            tailState(snapshot?.payloadJson, boundary, hasQueuedContinuation)
        }
    }

    override suspend fun updateSessionSnapshots(
        sessionId: AcpSessionId,
        lastConfig: List<AcpConfigOption>?,
        lastUsage: AcpContextUsage?,
    ): StoredAcpSession? = mutex.withLock {
        val current = sessions[sessionId] ?: return@withLock null
        val updated = current.copy(
            lastConfig = lastConfig ?: current.lastConfig,
            lastUsage = lastUsage ?: current.lastUsage,
            updatedAt = Clock.System.now(),
        )
        sessions[sessionId] = updated
        updated
    }

    override suspend fun updateAutoTitle(sessionId: AcpSessionId, title: String): StoredAcpSession? = mutex.withLock {
        val current = sessions[sessionId] ?: return@withLock null
        if (current.manuallyRenamed || current.title == title) return@withLock null
        val updated = current.copy(title = title, updatedAt = Clock.System.now())
        sessions[sessionId] = updated
        updated
    }

    override suspend fun renameSession(sessionId: AcpSessionId, title: String): StoredAcpSession? = mutex.withLock {
        val current = sessions[sessionId] ?: return@withLock null
        val updated = current.copy(title = title, manuallyRenamed = true, updatedAt = Clock.System.now())
        sessions[sessionId] = updated
        updated
    }

    override suspend fun setArchived(sessionId: AcpSessionId, archived: Boolean): StoredAcpSession? = mutex.withLock {
        val current = sessions[sessionId] ?: return@withLock null
        val updated = current.copy(archived = archived, updatedAt = Clock.System.now())
        sessions[sessionId] = updated
        updated
    }

    override suspend fun deleteSession(sessionId: AcpSessionId): Boolean = mutex.withLock {
        commits.remove(sessionId)
        scheduleFailures.remove(sessionId)
        sessions.remove(sessionId) != null
    }

    override suspend fun appendCommit(
        sessionId: AcpSessionId,
        type: AcpCommitType,
        payloadJson: String,
        createdAt: Instant,
    ): AcpCommitRecord = mutex.withLock { appendCommitLocked(sessionId, type, payloadJson, createdAt) }

    override suspend fun hasScheduleFailure(sessionId: AcpSessionId, receipt: String): Boolean =
        mutex.withLock { scheduleFailures[sessionId]?.contains(receipt) == true }

    override suspend fun appendScheduleFailure(sessionId: AcpSessionId, receipt: String, payloadJson: String): AcpCommitRecord? =
        mutex.withLock {
            if (!scheduleFailures.getOrPut(sessionId) { mutableSetOf() }.add(receipt)) return@withLock null
            appendCommitLocked(sessionId, AcpCommitType.Error, payloadJson, Clock.System.now())
        }

    private fun appendCommitLocked(
        sessionId: AcpSessionId, type: AcpCommitType, payloadJson: String, createdAt: Instant,
    ): AcpCommitRecord {
        val current = sessions[sessionId] ?: error("ACP session ${sessionId.value} does not exist.")
        val list = commits.getValue(sessionId)
        val record = AcpCommitRecord(commitIndex = list.size, type = type, createdAt = createdAt, payloadJson = payloadJson)
        list += record
        sessions[sessionId] = current.copy(updatedAt = createdAt)
        return record
    }

    override suspend fun latestSeq(sessionId: AcpSessionId): Int = mutex.withLock {
        (commits[sessionId]?.size ?: 0) - 1
    }

    override suspend fun countCommitsIn(
        sessionId: AcpSessionId, fromInclusive: Int, toInclusive: Int, types: Set<AcpCommitType>,
    ): Int = mutex.withLock {
        commits[sessionId].orEmpty().count { it.commitIndex in fromInclusive..toInclusive && it.type in types }
    }

    override suspend fun queryCommits(
        sessionId: AcpSessionId, fromInclusive: Int, toInclusive: Int, types: Set<AcpCommitType>,
        direction: AcpCommitDirection, limit: Int,
    ): AcpCommitPage = mutex.withLock {
        require(limit > 0) { "Commit page limit must be positive." }
        val list = commits[sessionId].orEmpty()
        val descending = direction == AcpCommitDirection.Desc
        val ordered = if (descending) list.asReversed() else list
        val fetched = ordered.asSequence()
            .filter { it.commitIndex in fromInclusive..toInclusive && it.type in types }.take(limit).toList()
        AcpCommitPage(if (descending) fetched.asReversed() else fetched)
    }
}
