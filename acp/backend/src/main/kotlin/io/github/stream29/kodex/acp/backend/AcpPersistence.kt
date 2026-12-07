@file:OptIn(kotlin.time.ExperimentalTime::class)

package io.github.stream29.kodex.acp.backend

import io.github.stream29.kodex.acp.contract.AcpAskUserEntry
import io.github.stream29.kodex.acp.contract.AcpCommitDirection
import io.github.stream29.kodex.acp.contract.AcpCommitPage
import io.github.stream29.kodex.acp.contract.AcpCommitRecord
import io.github.stream29.kodex.acp.contract.AcpCommitType
import io.github.stream29.kodex.acp.contract.AcpConfigOption
import io.github.stream29.kodex.acp.contract.AcpConfigStore
import io.github.stream29.kodex.acp.contract.AcpClientConfig
import io.github.stream29.kodex.acp.contract.AcpContextUsage
import io.github.stream29.kodex.acp.contract.AcpContractJson
import io.github.stream29.kodex.acp.contract.AcpEventPage
import io.github.stream29.kodex.acp.contract.AcpEventType
import io.github.stream29.kodex.acp.contract.AcpProvider
import io.github.stream29.kodex.acp.contract.AcpReadView
import io.github.stream29.kodex.acp.contract.AcpRecord
import io.github.stream29.kodex.acp.contract.AcpSessionId
import io.github.stream29.kodex.acp.contract.AcpSourceConfig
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
import java.security.MessageDigest
import java.util.UUID
import javax.sql.DataSource
import kotlin.time.Clock
import kotlin.time.Instant

/** Internal persisted row for `acp_sessions`. */
public data class StoredAcpSession(
    public val sessionId: AcpSessionId,
    public val environmentId: String,
    public val externalSessionId: String,
    public val provider: AcpProvider,
    public val cwd: String,
    public val title: String,
    public val archived: Boolean,
    public val lastConfig: List<AcpConfigOption>,
    public val lastUsage: AcpContextUsage?,
    public val createdAt: Instant,
    public val updatedAt: Instant,
    public val clientConfigId: String? = null,
    public val clientCommand: String? = null,
    public val clientArgs: List<String> = emptyList(),
)

public data class AcpCatalogRow(public val session: StoredAcpSession, public val latestSeq: Int)

/** Layer 1 persistent store for ACP profiles, defaults, sessions, and commits. */
public interface AcpStore : AcpConfigStore {
    public val submitLedger: AcpSubmitLedger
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

    /** Reserves an ID from the identity sequence without publishing a partially created session. */
    public suspend fun allocateSessionId(): AcpSessionId

    public suspend fun createSession(
        environmentId: String,
        externalSessionId: String,
        provider: AcpProvider,
        cwd: String,
        title: String,
        initialConfig: List<AcpConfigOption> = emptyList(),
        initialUsage: AcpContextUsage? = null,
        clientConfig: AcpClientConfig? = null,
        sessionId: AcpSessionId? = null,
    ): StoredAcpSession

    public suspend fun getSession(sessionId: AcpSessionId): StoredAcpSession?

    public suspend fun listSessions(
        environmentId: String? = null,
        includeArchived: Boolean = false,
    ): List<StoredAcpSession>

    /** Reads directory rows and durable tail sequences (or -1) in one snapshot. */
    public suspend fun listSessionsWithLatestSeq(environmentId: String?, includeArchived: Boolean): List<AcpCatalogRow>

    /** Reads the oldest unanswered ask per session in one bounded batch, as of the directory sequences. */
    public suspend fun deriveTailAwaitingAnswerBatch(
        latestSeqBySession: Map<AcpSessionId, Int>,
    ): Map<AcpSessionId, AcpAskUserEntry>

    public suspend fun updateSessionSnapshots(
        sessionId: AcpSessionId,
        title: String? = null,
        lastConfig: List<AcpConfigOption>? = null,
        lastUsage: AcpContextUsage? = null,
    ): StoredAcpSession?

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
    ): AcpEventPage = readLinearEvents(sessionId, afterSeq, beforeSeq, limit, view)

    /** The oldest unanswered entry in the latest durable ask snapshot. */
    public suspend fun deriveTailAwaitingAnswer(sessionId: AcpSessionId): AcpAskUserEntry? =
        readAskLedger(sessionId).pending
    public suspend fun deriveTailInterrupted(sessionId: AcpSessionId): Boolean = deriveInterruptedFromCommits(sessionId)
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

internal fun AcpCommitRecord.toEventRecord(): AcpRecord = AcpRecord(
    commitIndex, when (type) {
        AcpCommitType.UserMessage -> AcpEventType.UserMessage
        AcpCommitType.AssistantMessage -> AcpEventType.AgentMessage
        AcpCommitType.Plan -> AcpEventType.Plan
        AcpCommitType.AskUserSnapshot -> AcpEventType.AskUserSnapshot
        AcpCommitType.Error -> AcpEventType.Error
        AcpCommitType.TurnFinished -> AcpEventType.TurnFinished
        AcpCommitType.Reasoning -> AcpEventType.AgentThought
        AcpCommitType.ToolCall -> AcpEventType.ToolCall
    }, createdAt, payloadJson,
)

private val TailBoundaryTypes = setOf(AcpCommitType.UserMessage, AcpCommitType.TurnFinished, AcpCommitType.Error)

private fun AcpCommitRecord.isTerminalBoundary(): Boolean = when (type) {
    AcpCommitType.UserMessage, AcpCommitType.TurnFinished -> true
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
        AcpCommitType.Error, AcpCommitType.AskUserSnapshot,
    )
    AcpReadView.Summary -> setOf(
        AcpCommitType.UserMessage, AcpCommitType.AssistantMessage, AcpCommitType.TurnFinished,
        AcpCommitType.Error, AcpCommitType.AskUserSnapshot,
    )
}

private fun Set<AcpCommitType>.sqlTypeList(): String = joinToString(", ") { "'${it.wireName}'" }

private suspend fun AcpStore.readLinearEvents(
    sessionId: AcpSessionId, afterSeq: Int?, beforeSeq: Int?, limit: Int, view: AcpReadView,
): AcpEventPage {
    val latest = latestSeq(sessionId)
    if (afterSeq == Int.MAX_VALUE || (beforeSeq != null && beforeSeq <= 0)) {
        return AcpEventPage(sessionId, emptyList(), latest, false)
    }
    val bounded = limit.coerceIn(1, 500)
    val direction = if (beforeSeq != null && afterSeq == null) AcpCommitDirection.Desc else AcpCommitDirection.Asc
    val fetched = queryCommits(
        sessionId, (afterSeq ?: -1) + 1, minOf(latest, beforeSeq?.minus(1) ?: latest),
        readViewTypes(view), direction, bounded + 1,
    ).records
    val hasMore = fetched.size > bounded
    val selected = if (hasMore && direction == AcpCommitDirection.Desc) fetched.drop(1) else fetched.take(bounded)
    return AcpEventPage(sessionId, selected.map { it.toEventRecord() }, latest, hasMore)
}

private suspend fun AcpStore.deriveInterruptedFromCommits(sessionId: AcpSessionId): Boolean {
    if (deriveTailAwaitingAnswer(sessionId) != null) return false
    var until = Int.MAX_VALUE
    while (until >= 0) {
        val page = queryCommits(sessionId, 0, until, TailBoundaryTypes, AcpCommitDirection.Desc, 32).records
        if (page.isEmpty()) return false
        val boundary = page.lastOrNull { it.isTerminalBoundary() }
        // A command-owned prompt has its own settlement. Do not issue a continuation for it on a new bridge.
        if (boundary != null) return boundary.type == AcpCommitType.UserMessage &&
            boundary.parsePayload()?.containsKey(SubmitCommandField) != true
        until = page.first().commitIndex - 1
    }
    return false
}

/** Additive DDL for the isolated PostgreSQL ACP tables (`:acp-backend`). */
public object PostgresAcpSchema {
    private val CommitTypeCheckValues = AcpCommitType.entries.toSet().sqlTypeList()

    public val Statements: List<String> = listOf(
        """
        CREATE TABLE IF NOT EXISTS acp_configs (
            provider TEXT PRIMARY KEY CHECK (provider IN ('agy')),
            default_config_json TEXT NOT NULL,
            updated_at TIMESTAMPTZ NOT NULL
        )
        """.trimIndent(),
        """
        CREATE TABLE IF NOT EXISTS acp_client_configs (
            config_id TEXT PRIMARY KEY,
            name TEXT NOT NULL,
            environment_id TEXT NOT NULL,
            command TEXT NOT NULL,
            args_json TEXT NOT NULL DEFAULT '[]',
            defaults_json TEXT NOT NULL DEFAULT '{}',
            cached_config_options_json TEXT NOT NULL DEFAULT '[]',
            updated_at TIMESTAMPTZ NOT NULL
        )
        """.trimIndent(),
        """
        CREATE TABLE IF NOT EXISTS acp_sessions (
            acp_session_id INTEGER GENERATED BY DEFAULT AS IDENTITY (START WITH 1 MINVALUE 1) PRIMARY KEY CHECK (acp_session_id >= 1),
            environment_id TEXT NOT NULL,
            external_session_id TEXT NOT NULL,
            provider TEXT NOT NULL DEFAULT 'agy' CHECK (provider IN ('agy')),
            cwd TEXT NOT NULL,
            title TEXT NOT NULL DEFAULT '',
            archived BOOLEAN NOT NULL DEFAULT FALSE,
            last_config_json TEXT NOT NULL DEFAULT '[]',
            last_usage_json TEXT,
            created_at TIMESTAMPTZ NOT NULL,
            updated_at TIMESTAMPTZ NOT NULL,
            UNIQUE (environment_id, provider, external_session_id)
        )
        """.trimIndent(),
        "ALTER TABLE acp_sessions ADD COLUMN IF NOT EXISTS client_config_id TEXT",
        "ALTER TABLE acp_sessions ADD COLUMN IF NOT EXISTS client_launch_json TEXT",
        "ALTER TABLE acp_sessions ADD COLUMN IF NOT EXISTS client_external_session_id TEXT",
        "CREATE INDEX IF NOT EXISTS idx_acp_sessions_env_updated ON acp_sessions(environment_id, updated_at DESC, acp_session_id DESC)",
        "CREATE INDEX IF NOT EXISTS idx_acp_sessions_updated ON acp_sessions(updated_at DESC, acp_session_id DESC)",
        """
        CREATE TABLE IF NOT EXISTS acp_session_commits (
            acp_session_id INTEGER NOT NULL REFERENCES acp_sessions(acp_session_id) ON DELETE CASCADE,
            commit_index INTEGER NOT NULL CHECK (commit_index >= 0),
            type TEXT NOT NULL CHECK (type IN ($CommitTypeCheckValues)),
            created_at TIMESTAMPTZ NOT NULL,
            payload_json TEXT NOT NULL,
            PRIMARY KEY (acp_session_id, commit_index)
        )
        """.trimIndent(),
        "ALTER TABLE acp_session_commits ADD COLUMN IF NOT EXISTS schedule_receipt TEXT",
        "CREATE UNIQUE INDEX IF NOT EXISTS idx_acp_commits_schedule_receipt ON acp_session_commits(acp_session_id, schedule_receipt) WHERE schedule_receipt IS NOT NULL",
        "CREATE INDEX IF NOT EXISTS idx_acp_session_commits_session_type_index ON acp_session_commits(acp_session_id, type, commit_index DESC)",
    ) + AcpSubmitSchema

    public fun ensureSchema(connection: Connection) {
        connection.createStatement().use { stmt ->
            for (sql in Statements) {
                stmt.execute(sql)
            }
        }
    }
}

/** PostgreSQL implementation of [AcpStore] backed by [DataSource]. */
public class PostgresAcpStore(
    private val dataSource: DataSource,
) : AcpStore {
    override val submitLedger: AcpSubmitLedger = PostgresAcpSubmitLedger(dataSource)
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
                SET name = EXCLUDED.name, environment_id = EXCLUDED.environment_id, command = EXCLUDED.command,
                    args_json = EXCLUDED.args_json, defaults_json = EXCLUDED.defaults_json, updated_at = EXCLUDED.updated_at,
                    cached_config_options_json = CASE
                        WHEN (acp_client_configs.environment_id, acp_client_configs.command, acp_client_configs.args_json)
                            = (EXCLUDED.environment_id, EXCLUDED.command, EXCLUDED.args_json)
                        THEN acp_client_configs.cached_config_options_json ELSE '[]' END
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
                ps.executeQuery().use { rs -> check(rs.next()); readClientConfig(rs) }
            }
        }
    }

    override suspend fun deleteClientConfig(id: String): Boolean = withContext(Dispatchers.IO) {
        dataSource.connection.use { conn ->
            conn.prepareStatement("DELETE FROM acp_client_configs WHERE config_id = ?").use { ps ->
                ps.setString(1, id)
                ps.executeUpdate() > 0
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
                WHERE config_id = ? AND environment_id = ? AND command = ? AND args_json = ?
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

    override suspend fun listConfigs(): List<AcpSourceConfig> = withContext(Dispatchers.IO) {
        dataSource.connection.use { conn ->
            conn.prepareStatement("SELECT provider, default_config_json, updated_at FROM acp_configs ORDER BY provider").use { ps ->
                ps.executeQuery().use { rs ->
                    buildList {
                        while (rs.next()) {
                            val provider = AcpProvider.fromWireNameOrNull(rs.getString(1)) ?: continue
                            val defaults = AcpContractJson.decodeFromString(stringMapSerializer, rs.getString(2))
                            val updatedAt = Instant.fromEpochMilliseconds(rs.getTimestamp(3).time)
                            add(AcpSourceConfig(provider, defaults, updatedAt))
                        }
                    }
                }
            }
        }
    }

    override suspend fun getConfig(provider: AcpProvider): AcpSourceConfig? = withContext(Dispatchers.IO) {
        dataSource.connection.use { conn ->
            conn.prepareStatement("SELECT default_config_json, updated_at FROM acp_configs WHERE provider = ?").use { ps ->
                ps.setString(1, provider.wireName)
                ps.executeQuery().use { rs ->
                    if (!rs.next()) return@withContext null
                    val defaults = AcpContractJson.decodeFromString(stringMapSerializer, rs.getString(1))
                    val updatedAt = Instant.fromEpochMilliseconds(rs.getTimestamp(2).time)
                    AcpSourceConfig(provider, defaults, updatedAt)
                }
            }
        }
    }

    override suspend fun upsertConfig(provider: AcpProvider, defaults: Map<String, String>): AcpSourceConfig =
        withContext(Dispatchers.IO) {
            val now = Clock.System.now()
            val encoded = AcpContractJson.encodeToString(stringMapSerializer, defaults)
            dataSource.connection.use { conn ->
                conn.prepareStatement(
                    """
                    INSERT INTO acp_configs(provider, default_config_json, updated_at)
                    VALUES (?, ?, ?)
                    ON CONFLICT (provider) DO UPDATE
                    SET default_config_json = EXCLUDED.default_config_json,
                        updated_at = EXCLUDED.updated_at
                    """.trimIndent(),
                ).use { ps ->
                    ps.setString(1, provider.wireName)
                    ps.setString(2, encoded)
                    ps.setTimestamp(3, Timestamp(now.toEpochMilliseconds()))
                    ps.executeUpdate()
                }
            }
            AcpSourceConfig(provider, defaults, now)
        }

    override suspend fun allocateSessionId(): AcpSessionId = withContext(Dispatchers.IO) {
        dataSource.connection.use { conn ->
            conn.createStatement().use { stmt ->
                stmt.executeQuery("SELECT nextval(pg_get_serial_sequence('acp_sessions', 'acp_session_id'))").use { rs ->
                    check(rs.next())
                    AcpSessionId(rs.getInt(1))
                }
            }
        }
    }

    override suspend fun createSession(
        environmentId: String,
        externalSessionId: String,
        provider: AcpProvider,
        cwd: String,
        title: String,
        initialConfig: List<AcpConfigOption>,
        initialUsage: AcpContextUsage?,
        clientConfig: AcpClientConfig?,
        sessionId: AcpSessionId?,
    ): StoredAcpSession = withContext(Dispatchers.IO) {
        val id = sessionId ?: allocateSessionId()
        val now = Clock.System.now()
        val configJson = AcpContractJson.encodeToString(configListSerializer, initialConfig)
        val usageJson = initialUsage?.let { AcpContractJson.encodeToString(AcpContextUsage.serializer(), it) }
        // Existing databases keep their legacy UNIQUE constraint. Scope profile session IDs
        // without rewriting legacy keys or assuming two ACP executables allocate IDs globally.
        val argv = clientConfig?.let { listOf(it.command) + it.args }
        val externalKey = if (clientConfig != null && argv != null) {
            val identity = AcpContractJson.encodeToString(stringListSerializer, listOf(clientConfig.id) + argv + externalSessionId)
            "acp-client:" + MessageDigest.getInstance("SHA-256").digest(identity.encodeToByteArray()).toHexString()
        } else {
            externalSessionId
        }
        dataSource.connection.use { conn ->
            conn.prepareStatement(
                """
                INSERT INTO acp_sessions(
                    environment_id, external_session_id, provider, cwd, title, archived,
                    last_config_json, last_usage_json, created_at, updated_at,
                    client_config_id, client_launch_json, client_external_session_id, acp_session_id
                )
                VALUES (?, ?, ?, ?, ?, FALSE, ?, ?, ?, ?, ?, ?, ?, ?)
                RETURNING acp_session_id
                """.trimIndent(),
            ).use { ps ->
                ps.setString(1, environmentId)
                ps.setString(2, externalKey)
                ps.setString(3, provider.wireName)
                ps.setString(4, cwd)
                ps.setString(5, title)
                ps.setString(6, configJson)
                if (usageJson != null) ps.setString(7, usageJson) else ps.setNull(7, java.sql.Types.VARCHAR)
                ps.setTimestamp(8, Timestamp(now.toEpochMilliseconds()))
                ps.setTimestamp(9, Timestamp(now.toEpochMilliseconds()))
                ps.setString(10, clientConfig?.id)
                ps.setString(11, argv?.let { AcpContractJson.encodeToString(stringListSerializer, it) })
                ps.setString(12, externalSessionId.takeIf { clientConfig != null })
                ps.setInt(13, id.value)
                ps.executeQuery().use { rs ->
                    rs.next()
                    StoredAcpSession(
                        sessionId = AcpSessionId(rs.getInt(1)),
                        environmentId = environmentId,
                        externalSessionId = externalSessionId,
                        provider = provider,
                        cwd = cwd,
                        title = title,
                        archived = false,
                        lastConfig = initialConfig,
                        lastUsage = initialUsage,
                        createdAt = now,
                        updatedAt = now,
                        clientConfigId = clientConfig?.id,
                        clientCommand = clientConfig?.command,
                        clientArgs = clientConfig?.args.orEmpty(),
                    )
                }
            }
        }
    }

    override suspend fun getSession(sessionId: AcpSessionId): StoredAcpSession? = withContext(Dispatchers.IO) {
        dataSource.connection.use { conn ->
            conn.prepareStatement(
                """
                SELECT acp_session_id, environment_id, external_session_id, provider, cwd, title,
                       archived, last_config_json, last_usage_json, created_at, updated_at,
                       client_config_id, client_launch_json, client_external_session_id
                FROM acp_sessions WHERE acp_session_id = ?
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
            if (environmentId != null) add("s.environment_id = ?")
            if (!includeArchived) add("s.archived = FALSE")
        }
        val sql = buildString {
            append(
                """
                SELECT s.acp_session_id, s.environment_id, s.external_session_id, s.provider, s.cwd, s.title,
                       s.archived, s.last_config_json, s.last_usage_json, s.created_at, s.updated_at,
                       s.client_config_id, s.client_launch_json, s.client_external_session_id
                """.trimIndent(),
            )
            if (withLatestSeq) append(", COALESCE(tail.commit_index, -1) AS latest_seq")
            append(" FROM acp_sessions s")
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
            append(" ORDER BY s.updated_at DESC, s.acp_session_id DESC")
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

    override suspend fun deriveTailAwaitingAnswerBatch(
        latestSeqBySession: Map<AcpSessionId, Int>,
    ): Map<AcpSessionId, AcpAskUserEntry> {
        if (latestSeqBySession.isEmpty()) return emptyMap()
        require(latestSeqBySession.size <= AcpCatalogTailBatchSize)
        val requested = latestSeqBySession.entries.toList()
        return withContext(Dispatchers.IO) {
            val snapshots = dataSource.connection.use { conn ->
                conn.prepareStatement(
                    """
                    SELECT requested.session_id, tail.payload_json
                    FROM (VALUES ${requested.joinToString(", ") { "(?::integer, ?::integer)" }})
                         AS requested(session_id, latest_seq)
                    CROSS JOIN LATERAL (
                        SELECT payload_json
                        FROM acp_session_commits
                        WHERE acp_session_id = requested.session_id AND commit_index <= requested.latest_seq
                          AND type = '${AcpCommitType.AskUserSnapshot.wireName}'
                        ORDER BY commit_index DESC
                        LIMIT 1
                    ) tail
                    """.trimIndent(),
                ).use { ps ->
                    requested.forEachIndexed { index, (sessionId, latestSeq) ->
                        ps.setInt(index * 2 + 1, sessionId.value)
                        ps.setInt(index * 2 + 2, latestSeq)
                    }
                    ps.executeQuery().use { rs ->
                        buildMap {
                            while (rs.next()) put(AcpSessionId(rs.getInt(1)), rs.getString(2))
                        }
                    }
                }
            }
            buildMap {
                for ((id, snapshot) in snapshots) decodeAcpAskLedger(snapshot).pending?.let { put(id, it) }
            }
        }
    }

    override suspend fun updateSessionSnapshots(
        sessionId: AcpSessionId,
        title: String?,
        lastConfig: List<AcpConfigOption>?,
        lastUsage: AcpContextUsage?,
    ): StoredAcpSession? = withContext(Dispatchers.IO) {
        val sets = mutableListOf<String>()
        if (title != null) sets += "title = ?"
        if (lastConfig != null) sets += "last_config_json = ?"
        if (lastUsage != null) sets += "last_usage_json = ?"
        sets += "updated_at = ?"
        val now = Clock.System.now()
        dataSource.connection.use { conn ->
            conn.prepareStatement(
                "UPDATE acp_sessions SET ${sets.joinToString(", ")} WHERE acp_session_id = ?",
            ).use { ps ->
                var idx = 1
                if (title != null) ps.setString(idx++, title)
                if (lastConfig != null) ps.setString(idx++, AcpContractJson.encodeToString(configListSerializer, lastConfig))
                if (lastUsage != null) ps.setString(idx++, AcpContractJson.encodeToString(AcpContextUsage.serializer(), lastUsage))
                ps.setTimestamp(idx++, Timestamp(now.toEpochMilliseconds()))
                ps.setInt(idx, sessionId.value)
                ps.executeUpdate()
            }
        }
        getSession(sessionId)
    }

    override suspend fun renameSession(sessionId: AcpSessionId, title: String): StoredAcpSession? =
        updateSessionSnapshots(sessionId, title = title)

    override suspend fun setArchived(sessionId: AcpSessionId, archived: Boolean): StoredAcpSession? =
        withContext(Dispatchers.IO) {
            val now = Clock.System.now()
            dataSource.connection.use { conn ->
                conn.prepareStatement(
                    "UPDATE acp_sessions SET archived = ?, updated_at = ? WHERE acp_session_id = ?",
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
            conn.prepareStatement("DELETE FROM acp_sessions WHERE acp_session_id = ?").use { ps ->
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
                conn.prepareStatement("SELECT 1 FROM acp_sessions WHERE acp_session_id = ? FOR UPDATE").use { ps ->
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
                conn.prepareStatement("UPDATE acp_sessions SET updated_at = ? WHERE acp_session_id = ?").use { ps ->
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

    private fun readStoredSession(rs: ResultSet): StoredAcpSession {
        val provider = AcpProvider.fromWireNameOrNull(rs.getString(4)) ?: AcpProvider.Agy
        val lastConfig = runCatching {
            AcpContractJson.decodeFromString(configListSerializer, rs.getString(8))
        }.getOrDefault(emptyList())
        val lastUsage = rs.getString(9)?.let { raw ->
            runCatching { AcpContractJson.decodeFromString(AcpContextUsage.serializer(), raw) }.getOrNull()
        }
        val argv = rs.getString("client_launch_json")?.let { AcpContractJson.decodeFromString(stringListSerializer, it) }
        return StoredAcpSession(
            sessionId = AcpSessionId(rs.getInt(1)),
            environmentId = rs.getString(2),
            externalSessionId = rs.getString("client_external_session_id") ?: rs.getString(3),
            provider = provider,
            cwd = rs.getString(5),
            title = rs.getString(6),
            archived = rs.getBoolean(7),
            lastConfig = lastConfig,
            lastUsage = lastUsage,
            createdAt = Instant.fromEpochMilliseconds(rs.getTimestamp(10).time),
            updatedAt = Instant.fromEpochMilliseconds(rs.getTimestamp(11).time),
            clientConfigId = rs.getString("client_config_id"),
            clientCommand = argv?.first(),
            clientArgs = argv?.drop(1).orEmpty(),
        )
    }
}

/** In-memory test double for [AcpStore] preserving identical PG-first and tail-derivation semantics. */
public class InMemoryAcpStore : AcpStore {
    private val mutex = Mutex()
    private val memorySubmitLedger = InMemoryAcpSubmitLedger(mutex)
    override val submitLedger: AcpSubmitLedger get() = memorySubmitLedger
    private var nextId = 1
    private val configs = linkedMapOf<AcpProvider, AcpSourceConfig>()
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
        val cached = clientConfigs[key]?.takeIf { it.matchesLaunch(environmentId, command, args) }?.cachedConfigOptions
        AcpClientConfig(
            id = key, name = name, environmentId = environmentId, command = command, args = args.toList(),
            defaults = defaults.toMap(), cachedConfigOptions = cached.orEmpty(), updatedAt = Clock.System.now(),
        ).also { clientConfigs[key] = it }
    }

    override suspend fun deleteClientConfig(id: String): Boolean = mutex.withLock {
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

    override suspend fun listConfigs(): List<AcpSourceConfig> = mutex.withLock {
        configs.values.sortedBy { it.provider.wireName }
    }

    override suspend fun getConfig(provider: AcpProvider): AcpSourceConfig? = mutex.withLock {
        configs[provider]
    }

    override suspend fun upsertConfig(provider: AcpProvider, defaults: Map<String, String>): AcpSourceConfig =
        mutex.withLock {
            val cfg = AcpSourceConfig(provider, defaults, Clock.System.now())
            configs[provider] = cfg
            cfg
        }

    override suspend fun allocateSessionId(): AcpSessionId = mutex.withLock { AcpSessionId(nextId++) }

    override suspend fun createSession(
        environmentId: String,
        externalSessionId: String,
        provider: AcpProvider,
        cwd: String,
        title: String,
        initialConfig: List<AcpConfigOption>,
        initialUsage: AcpContextUsage?,
        clientConfig: AcpClientConfig?,
        sessionId: AcpSessionId?,
    ): StoredAcpSession = mutex.withLock {
        val now = Clock.System.now()
        val id = sessionId ?: AcpSessionId(nextId++)
        check(id !in sessions) { "ACP session ID is already registered." }
        val stored = StoredAcpSession(
            sessionId = id,
            environmentId = environmentId,
            externalSessionId = externalSessionId,
            provider = provider,
            cwd = cwd,
            title = title,
            archived = false,
            lastConfig = initialConfig,
            lastUsage = initialUsage,
            createdAt = now,
            updatedAt = now,
            clientConfigId = clientConfig?.id,
            clientCommand = clientConfig?.command,
            clientArgs = clientConfig?.args.orEmpty(),
        )
        sessions[id] = stored
        commits[id] = mutableListOf()
        stored
    }

    override suspend fun getSession(sessionId: AcpSessionId): StoredAcpSession? = mutex.withLock {
        sessions[sessionId]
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

    override suspend fun deriveTailAwaitingAnswerBatch(
        latestSeqBySession: Map<AcpSessionId, Int>,
    ): Map<AcpSessionId, AcpAskUserEntry> = mutex.withLock {
        require(latestSeqBySession.size <= AcpCatalogTailBatchSize)
        buildMap {
            for ((id, latestSeq) in latestSeqBySession) {
                val snapshot = commits[id].orEmpty().lastOrNull {
                    it.commitIndex <= latestSeq && it.type == AcpCommitType.AskUserSnapshot
                }
                snapshot?.let { decodeAcpAskLedger(it.payloadJson).pending }?.let { put(id, it) }
            }
        }
    }

    override suspend fun updateSessionSnapshots(
        sessionId: AcpSessionId,
        title: String?,
        lastConfig: List<AcpConfigOption>?,
        lastUsage: AcpContextUsage?,
    ): StoredAcpSession? = mutex.withLock {
        val current = sessions[sessionId] ?: return@withLock null
        val updated = current.copy(
            title = title ?: current.title,
            lastConfig = lastConfig ?: current.lastConfig,
            lastUsage = lastUsage ?: current.lastUsage,
            updatedAt = Clock.System.now(),
        )
        sessions[sessionId] = updated
        updated
    }

    override suspend fun renameSession(sessionId: AcpSessionId, title: String): StoredAcpSession? =
        updateSessionSnapshots(sessionId, title = title)

    override suspend fun setArchived(sessionId: AcpSessionId, archived: Boolean): StoredAcpSession? = mutex.withLock {
        val current = sessions[sessionId] ?: return@withLock null
        val updated = current.copy(archived = archived, updatedAt = Clock.System.now())
        sessions[sessionId] = updated
        updated
    }

    override suspend fun deleteSession(sessionId: AcpSessionId): Boolean = mutex.withLock {
        commits.remove(sessionId)
        scheduleFailures.remove(sessionId)
        memorySubmitLedger.deleteLocked(sessionId)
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
