@file:OptIn(kotlin.time.ExperimentalTime::class)

package io.github.stream29.kodex.acp.backend

import io.github.stream29.kodex.acp.contract.AcpConfigOption
import io.github.stream29.kodex.acp.contract.AcpConfigStore
import io.github.stream29.kodex.acp.contract.AcpClientConfig
import io.github.stream29.kodex.acp.contract.AcpContextUsage
import io.github.stream29.kodex.acp.contract.AcpContractJson
import io.github.stream29.kodex.acp.contract.AcpEventPage
import io.github.stream29.kodex.acp.contract.AcpEventType
import io.github.stream29.kodex.acp.contract.AcpProvider
import io.github.stream29.kodex.acp.contract.AcpQuestion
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
import kotlinx.serialization.json.JsonArray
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

/** Layer 1 persistent store for ACP profiles, legacy defaults, sessions, and events. */
public interface AcpStore : AcpConfigStore {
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
    public suspend fun listSessionCatalog(environmentId: String?, includeArchived: Boolean): List<AcpCatalogRow>

    /** Derives outstanding questions from one batch of tails, bounded by the inclusive directory sequences. */
    public suspend fun deriveCatalogAwaitingAnswers(
        latestSeqBySession: Map<AcpSessionId, Int>,
    ): Map<AcpSessionId, List<AcpQuestion>>

    public suspend fun updateSessionSnapshots(
        sessionId: AcpSessionId,
        title: String? = null,
        lastConfig: List<AcpConfigOption>? = null,
        lastUsage: AcpContextUsage? = null,
    ): StoredAcpSession?

    public suspend fun renameSession(sessionId: AcpSessionId, title: String): StoredAcpSession?

    public suspend fun setArchived(sessionId: AcpSessionId, archived: Boolean): StoredAcpSession?

    public suspend fun deleteSession(sessionId: AcpSessionId): Boolean

    /** Appends an immutable observed event with monotonically increasing `seq` (PG-first truth). */
    public suspend fun appendEvent(
        sessionId: AcpSessionId,
        type: AcpEventType,
        payloadJson: String,
        createdAt: Instant = Clock.System.now(),
    ): AcpRecord
    public suspend fun hasScheduleFailure(sessionId: AcpSessionId, receipt: String): Boolean
    public suspend fun appendScheduleFailure(sessionId: AcpSessionId, receipt: String, payloadJson: String): AcpRecord?

    public suspend fun latestSeq(sessionId: AcpSessionId): Int

    public suspend fun readEvents(
        sessionId: AcpSessionId,
        afterSeq: Int? = null,
        beforeSeq: Int? = null,
        limit: Int = 100,
        view: AcpReadView = AcpReadView.Full,
    ): AcpEventPage

    /**
     * Derives whether the session's durable tail ends in an unanswered `ask_question` tool call.
     *
     * Restores `AwaitingAnswer(questions)` accurately across detach / Redis TTL expiry / restart.
     */
    public suspend fun deriveTailAwaitingAnswer(sessionId: AcpSessionId): List<AcpQuestion>?
    public suspend fun deriveTailInterrupted(sessionId: AcpSessionId): Boolean
}

private fun clientConfigIdOrNew(id: String?): String =
    id?.takeIf { it.isNotBlank() } ?: UUID.randomUUID().toString()

internal const val AcpCatalogTailBatchSize = 128
private const val AcpTailEventLimit = 32

private fun AcpClientConfig.matchesLaunch(environmentId: String, command: String, args: List<String>): Boolean =
    this.environmentId == environmentId && this.command == command && this.args == args

private fun AcpRecord.parsePayload(): JsonObject? =
    runCatching { AcpContractJson.parseToJsonElement(payloadJson) as? JsonObject }.getOrNull()

internal fun JsonObject.stringField(name: String): String? =
    (get(name) as? JsonPrimitive)?.takeIf { it.isString }?.content

internal fun JsonObject.askQuestions(): List<AcpQuestion>? {
    val args = (get("args") as? JsonObject) ?: (get("rawInput") as? JsonObject)
    val questions = args?.get("questions") as? JsonArray ?: return null
    return runCatching { AcpContractJson.decodeFromJsonElement(ListSerializer(AcpQuestion.serializer()), questions) }
        .getOrNull()?.takeIf { it.isNotEmpty() }
}

private fun pendingAskCalls(recordsNewestFirst: List<AcpRecord>): Sequence<JsonObject> = sequence {
    val seen = mutableSetOf<String>()
    for (record in recordsNewestFirst) {
        if (record.type == AcpEventType.UserMessage) break
        if (record.type == AcpEventType.TurnFinished && record.parsePayload()?.stringField("stopReason") == "cancelled") break
        if (record.type != AcpEventType.ToolCall) continue
        val obj = record.parsePayload() ?: continue
        val callId = obj.stringField("toolCallId")
        if (callId != null && !seen.add(callId)) continue
        if (obj.stringField("name") == "ask_question" && obj.stringField("status") == "pending") yield(obj)
    }
}

internal fun extractPendingAskQuestions(recordsNewestFirst: List<AcpRecord>): List<AcpQuestion>? =
    pendingAskCalls(recordsNewestFirst).toList().asReversed()
        .flatMap { it.askQuestions().orEmpty() }.takeIf { it.isNotEmpty() }

internal fun isInterruptedTail(recordsNewestFirst: List<AcpRecord>): Boolean {
    val openTurn = recordsNewestFirst.takeWhile { it.type != AcpEventType.TurnFinished }
    val newestActivity = openTurn.firstOrNull { record ->
        when (record.type) {
            AcpEventType.UsageUpdate, AcpEventType.SessionInfoUpdate, AcpEventType.ConfigOptionUpdate,
            AcpEventType.AvailableCommandsUpdate -> false
            // A transport loss is a diagnostic, not proof the remote turn completed.
            AcpEventType.Error -> record.parsePayload().let { payload ->
                payload?.containsKey("schedule_id") != true &&
                    (payload?.get("interrupted") as? JsonPrimitive)?.booleanOrNull != true
            }
            else -> true
        }
    } ?: return false
    return newestActivity.type in setOf(
        AcpEventType.UserMessage, AcpEventType.ToolCall, AcpEventType.AgentThought,
        AcpEventType.AgentMessage, AcpEventType.Plan,
    ) && openTurn.any { it.type == AcpEventType.UserMessage } && pendingAskCalls(openTurn).none()
}

internal fun matchesReadView(type: AcpEventType, view: AcpReadView): Boolean = when (view) {
    AcpReadView.Full -> true
    AcpReadView.Messages -> type in setOf(
        AcpEventType.UserMessage,
        AcpEventType.AgentMessage,
        AcpEventType.ToolCall,
        AcpEventType.Error,
    )
    AcpReadView.Summary -> type in setOf(
        AcpEventType.UserMessage,
        AcpEventType.AgentMessage,
        AcpEventType.TurnFinished,
        AcpEventType.Error,
    )
}

/** Additive DDL for the isolated PostgreSQL ACP tables (`:acp-backend`). */
public object PostgresAcpSchema {
    private val EventTypeCheckValues: String =
        AcpEventType.entries.joinToString(", ") { "'${it.wireName}'" }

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
        CREATE TABLE IF NOT EXISTS acp_session_events (
            acp_session_id INTEGER NOT NULL REFERENCES acp_sessions(acp_session_id) ON DELETE CASCADE,
            seq INTEGER NOT NULL CHECK (seq >= 0),
            type TEXT NOT NULL CHECK (type IN ($EventTypeCheckValues)),
            created_at TIMESTAMPTZ NOT NULL,
            payload_json TEXT COMPRESSION lz4 NOT NULL,
            PRIMARY KEY (acp_session_id, seq)
        )
        """.trimIndent(),
        "ALTER TABLE acp_session_events ADD COLUMN IF NOT EXISTS schedule_receipt TEXT",
        "CREATE UNIQUE INDEX IF NOT EXISTS idx_acp_events_schedule_receipt ON acp_session_events(acp_session_id, schedule_receipt) WHERE schedule_receipt IS NOT NULL",
        "CREATE INDEX IF NOT EXISTS idx_acp_session_events_session_type_seq ON acp_session_events(acp_session_id, type, seq DESC)",
    )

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

    override suspend fun listSessionCatalog(environmentId: String?, includeArchived: Boolean): List<AcpCatalogRow> =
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
            if (withLatestSeq) append(", COALESCE(tail.seq, -1) AS latest_seq")
            append(" FROM acp_sessions s")
            if (withLatestSeq) {
                append(
                    """
                     LEFT JOIN LATERAL (
                        SELECT seq FROM acp_session_events
                        WHERE acp_session_id = s.acp_session_id
                        ORDER BY seq DESC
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

    override suspend fun deriveCatalogAwaitingAnswers(
        latestSeqBySession: Map<AcpSessionId, Int>,
    ): Map<AcpSessionId, List<AcpQuestion>> {
        if (latestSeqBySession.isEmpty()) return emptyMap()
        require(latestSeqBySession.size <= AcpCatalogTailBatchSize)
        val requested = latestSeqBySession.entries.toList()
        return withContext(Dispatchers.IO) {
            val tails = dataSource.connection.use { conn ->
                conn.prepareStatement(
                    """
                    SELECT requested.session_id, tail.seq, tail.type, tail.created_at, tail.payload_json
                    FROM (VALUES ${requested.joinToString(", ") { "(?::integer, ?::integer)" }})
                         AS requested(session_id, latest_seq)
                    CROSS JOIN LATERAL (
                        SELECT seq, type, created_at, payload_json
                        FROM acp_session_events
                        WHERE acp_session_id = requested.session_id AND seq <= requested.latest_seq
                        ORDER BY seq DESC
                        LIMIT $AcpTailEventLimit
                    ) tail
                    ORDER BY requested.session_id, tail.seq DESC
                    """.trimIndent(),
                ).use { ps ->
                    requested.forEachIndexed { index, (sessionId, latestSeq) ->
                        ps.setInt(index * 2 + 1, sessionId.value)
                        ps.setInt(index * 2 + 2, latestSeq)
                    }
                    ps.executeQuery().use { rs ->
                        val records = linkedMapOf<AcpSessionId, MutableList<AcpRecord>>()
                        while (rs.next()) {
                            val type = AcpEventType.fromWireNameOrNull(rs.getString("type")) ?: continue
                            records.getOrPut(AcpSessionId(rs.getInt("session_id"))) { mutableListOf() }.add(
                                AcpRecord(
                                    seq = rs.getInt("seq"),
                                    type = type,
                                    createdAt = Instant.fromEpochMilliseconds(rs.getTimestamp("created_at").time),
                                    payloadJson = rs.getString("payload_json"),
                                ),
                            )
                        }
                        records
                    }
                }
            }
            buildMap {
                for ((id, records) in tails) extractPendingAskQuestions(records)?.let { put(id, it) }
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

    override suspend fun appendEvent(
        sessionId: AcpSessionId,
        type: AcpEventType,
        payloadJson: String,
        createdAt: Instant,
    ): AcpRecord = checkNotNull(appendEvent(sessionId, type, payloadJson, createdAt, receipt = null))

    override suspend fun hasScheduleFailure(sessionId: AcpSessionId, receipt: String): Boolean =
        withContext(Dispatchers.IO) {
            dataSource.connection.use { conn ->
                conn.prepareStatement("SELECT 1 FROM acp_session_events WHERE acp_session_id = ? AND schedule_receipt = ?").use { ps ->
                    ps.setInt(1, sessionId.value)
                    ps.setString(2, receipt)
                    ps.executeQuery().use { it.next() }
                }
            }
        }

    override suspend fun appendScheduleFailure(sessionId: AcpSessionId, receipt: String, payloadJson: String): AcpRecord? =
        appendEvent(sessionId, AcpEventType.Error, payloadJson, Clock.System.now(), receipt)

    private suspend fun appendEvent(
        sessionId: AcpSessionId,
        type: AcpEventType,
        payloadJson: String,
        createdAt: Instant,
        receipt: String?,
    ): AcpRecord? = withContext(Dispatchers.IO) {
        dataSource.connection.use { conn ->
            val prevAutoCommit = conn.autoCommit
            conn.autoCommit = false
            try {
                // Row lock on parent session guarantees strictly monotonic seq without gaps.
                conn.prepareStatement("SELECT 1 FROM acp_sessions WHERE acp_session_id = ? FOR UPDATE").use { ps ->
                    ps.setInt(1, sessionId.value)
                    ps.executeQuery().use { check(it.next()) { "ACP session ${sessionId.value} does not exist." } }
                }
                val nextSeq = conn.prepareStatement(
                    "SELECT COALESCE(MAX(seq), -1) + 1 FROM acp_session_events WHERE acp_session_id = ?",
                ).use { ps ->
                    ps.setInt(1, sessionId.value)
                    ps.executeQuery().use { rs -> rs.next(); rs.getInt(1) }
                }
                val inserted = conn.prepareStatement(
                    """INSERT INTO acp_session_events(acp_session_id, seq, type, created_at, payload_json, schedule_receipt)
                        VALUES (?, ?, ?, ?, ?, ?)
                        ON CONFLICT (acp_session_id, schedule_receipt) WHERE schedule_receipt IS NOT NULL DO NOTHING""",
                ).use { ps ->
                    ps.setInt(1, sessionId.value)
                    ps.setInt(2, nextSeq)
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
                AcpRecord(nextSeq, type, createdAt, payloadJson)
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
            conn.prepareStatement("SELECT COALESCE(MAX(seq), -1) FROM acp_session_events WHERE acp_session_id = ?").use { ps ->
                ps.setInt(1, sessionId.value)
                ps.executeQuery().use { rs ->
                    if (rs.next()) rs.getInt(1) else -1
                }
            }
        }
    }

    override suspend fun readEvents(
        sessionId: AcpSessionId,
        afterSeq: Int?,
        beforeSeq: Int?,
        limit: Int,
        view: AcpReadView,
    ): AcpEventPage = withContext(Dispatchers.IO) {
        val bounded = limit.coerceIn(1, 500)
        val latest = latestSeq(sessionId)
        val allowedTypes = AcpEventType.entries.filter { matchesReadView(it, view) }
        val typePlaceholders = allowedTypes.joinToString(", ") { "'${it.wireName}'" }
        val where = buildList {
            add("acp_session_id = ?")
            add("type IN ($typePlaceholders)")
            if (afterSeq != null) add("seq > ?")
            if (beforeSeq != null) add("seq < ?")
        }
        val order = if (beforeSeq != null && afterSeq == null) "DESC" else "ASC"
        val sql = """
            SELECT seq, type, created_at, payload_json
            FROM acp_session_events
            WHERE ${where.joinToString(" AND ")}
            ORDER BY seq $order
            LIMIT ?
        """.trimIndent()
        val fetched = dataSource.connection.use { conn ->
            conn.prepareStatement(sql).use { ps ->
                var idx = 1
                ps.setInt(idx++, sessionId.value)
                if (afterSeq != null) ps.setInt(idx++, afterSeq)
                if (beforeSeq != null) ps.setInt(idx++, beforeSeq)
                ps.setInt(idx, bounded + 1)
                ps.executeQuery().use { rs ->
                    buildList {
                        while (rs.next()) {
                            val type = AcpEventType.fromWireNameOrNull(rs.getString(2)) ?: continue
                            add(
                                AcpRecord(
                                    seq = rs.getInt(1),
                                    type = type,
                                    createdAt = Instant.fromEpochMilliseconds(rs.getTimestamp(3).time),
                                    payloadJson = rs.getString(4),
                                ),
                            )
                        }
                    }
                }
            }
        }
        val hasMore = fetched.size > bounded
        val page = fetched.take(bounded).let { if (order == "DESC") it.reversed() else it }
        AcpEventPage(sessionId = sessionId, records = page, latestSeq = latest, hasMore = hasMore)
    }

    override suspend fun deriveTailAwaitingAnswer(sessionId: AcpSessionId): List<AcpQuestion>? =
        extractPendingAskQuestions(readTail(sessionId))

    override suspend fun deriveTailInterrupted(sessionId: AcpSessionId): Boolean =
        isInterruptedTail(readTail(sessionId))

    private suspend fun readTail(sessionId: AcpSessionId): List<AcpRecord> =
        withContext(Dispatchers.IO) {
            dataSource.connection.use { conn ->
                conn.prepareStatement(
                    """
                    SELECT seq, type, created_at, payload_json
                    FROM acp_session_events
                    WHERE acp_session_id = ?
                    ORDER BY seq DESC
                    LIMIT $AcpTailEventLimit
                    """.trimIndent(),
                ).use { ps ->
                    ps.setInt(1, sessionId.value)
                    ps.executeQuery().use { rs ->
                        buildList {
                            while (rs.next()) {
                                val type = AcpEventType.fromWireNameOrNull(rs.getString(2)) ?: continue
                                add(
                                    AcpRecord(
                                        seq = rs.getInt(1),
                                        type = type,
                                        createdAt = Instant.fromEpochMilliseconds(rs.getTimestamp(3).time),
                                        payloadJson = rs.getString(4),
                                    ),
                                )
                            }
                        }
                    }
                }
            }
        }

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
    private var nextId = 1
    private val configs = linkedMapOf<AcpProvider, AcpSourceConfig>()
    private val clientConfigs = linkedMapOf<String, AcpClientConfig>()
    private val sessions = linkedMapOf<AcpSessionId, StoredAcpSession>()
    private val events = linkedMapOf<AcpSessionId, MutableList<AcpRecord>>()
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
        events[id] = mutableListOf()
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

    override suspend fun listSessionCatalog(environmentId: String?, includeArchived: Boolean): List<AcpCatalogRow> =
        mutex.withLock {
            sessionRows(environmentId, includeArchived).map { AcpCatalogRow(it, events[it.sessionId].orEmpty().size - 1) }
        }

    private fun sessionRows(environmentId: String?, includeArchived: Boolean): List<StoredAcpSession> =
        sessions.values
            .filter { (environmentId == null || it.environmentId == environmentId) && (includeArchived || !it.archived) }
            .sortedWith(compareByDescending<StoredAcpSession> { it.updatedAt }.thenByDescending { it.sessionId.value })

    override suspend fun deriveCatalogAwaitingAnswers(
        latestSeqBySession: Map<AcpSessionId, Int>,
    ): Map<AcpSessionId, List<AcpQuestion>> = mutex.withLock {
        require(latestSeqBySession.size <= AcpCatalogTailBatchSize)
        buildMap {
            for ((id, latestSeq) in latestSeqBySession) {
                val records = events[id].orEmpty().asReversed().asSequence()
                    .dropWhile { it.seq > latestSeq }.take(AcpTailEventLimit).toList()
                extractPendingAskQuestions(records)?.let { put(id, it) }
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
        events.remove(sessionId)
        scheduleFailures.remove(sessionId)
        sessions.remove(sessionId) != null
    }

    override suspend fun appendEvent(
        sessionId: AcpSessionId,
        type: AcpEventType,
        payloadJson: String,
        createdAt: Instant,
    ): AcpRecord = mutex.withLock { appendEventLocked(sessionId, type, payloadJson, createdAt) }

    override suspend fun hasScheduleFailure(sessionId: AcpSessionId, receipt: String): Boolean =
        mutex.withLock { scheduleFailures[sessionId]?.contains(receipt) == true }

    override suspend fun appendScheduleFailure(sessionId: AcpSessionId, receipt: String, payloadJson: String): AcpRecord? =
        mutex.withLock {
            if (!scheduleFailures.getOrPut(sessionId) { mutableSetOf() }.add(receipt)) return@withLock null
            appendEventLocked(sessionId, AcpEventType.Error, payloadJson, Clock.System.now())
        }

    private fun appendEventLocked(
        sessionId: AcpSessionId, type: AcpEventType, payloadJson: String, createdAt: Instant,
    ): AcpRecord {
        val current = sessions[sessionId] ?: error("ACP session ${sessionId.value} does not exist.")
        val list = events.getOrPut(sessionId) { mutableListOf() }
        val record = AcpRecord(seq = list.size, type = type, createdAt = createdAt, payloadJson = payloadJson)
        list += record
        sessions[sessionId] = current.copy(updatedAt = createdAt)
        return record
    }

    override suspend fun latestSeq(sessionId: AcpSessionId): Int = mutex.withLock {
        (events[sessionId]?.size ?: 0) - 1
    }

    override suspend fun readEvents(
        sessionId: AcpSessionId,
        afterSeq: Int?,
        beforeSeq: Int?,
        limit: Int,
        view: AcpReadView,
    ): AcpEventPage = mutex.withLock {
        val bounded = limit.coerceIn(1, 500)
        val list = events[sessionId].orEmpty()
        val latest = list.size - 1
        val filtered = list.filter { rec ->
            matchesReadView(rec.type, view) &&
                (afterSeq == null || rec.seq > afterSeq) &&
                (beforeSeq == null || rec.seq < beforeSeq)
        }
        val reversePage = beforeSeq != null && afterSeq == null
        val ordered = if (reversePage) filtered.asReversed() else filtered
        val hasMore = ordered.size > bounded
        val page = ordered.take(bounded).let { if (reversePage) it.reversed() else it }
        AcpEventPage(sessionId = sessionId, records = page, latestSeq = latest, hasMore = hasMore)
    }

    override suspend fun deriveTailAwaitingAnswer(sessionId: AcpSessionId): List<AcpQuestion>? = mutex.withLock {
        val list = events[sessionId].orEmpty()
        extractPendingAskQuestions(list.takeLast(AcpTailEventLimit).asReversed())
    }

    override suspend fun deriveTailInterrupted(sessionId: AcpSessionId): Boolean = mutex.withLock {
        isInterruptedTail(events[sessionId].orEmpty().takeLast(AcpTailEventLimit).asReversed())
    }
}
