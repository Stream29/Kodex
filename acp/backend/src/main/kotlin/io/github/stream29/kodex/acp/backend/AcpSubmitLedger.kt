package io.github.stream29.kodex.acp.backend

import io.github.stream29.kodex.acp.contract.AcpContractJson
import io.github.stream29.kodex.acp.contract.AcpPromptPart
import io.github.stream29.kodex.acp.contract.AcpSessionId
import io.github.stream29.kodex.acp.contract.AcpSubmitDisposition
import io.github.stream29.kodex.acp.contract.AcpSubmitReceipt
import io.github.stream29.kodex.acp.contract.AcpSubmitStatus
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import javax.sql.DataSource

internal const val SubmitRetentionMs = 24 * 60 * 60 * 1_000L
internal const val SubmitCommandField = "submit_command_id"

@Serializable
public data class AcpSubmitFence(
    public val turnId: String,
    public val bridgeId: String,
    public val generation: Long,
)

/** The durable admission and dispatch fence, separate from the public receipt and ACP turn log. */
@Serializable
public data class AcpSubmitCommand(
    public val receipt: AcpSubmitReceipt,
    public val fingerprint: String,
    public val owner: String,
    public val operationId: String,
    public val deadlineMs: Long,
    public val parts: List<AcpPromptPart> = emptyList(),
    public val oldFence: AcpSubmitFence? = null,
    public val fence: AcpSubmitFence? = null,
    public val dispatchGranted: Boolean = false,
    public val revision: Int = 0,
    public val expiresAtMs: Long? = null,
)

internal val AcpSubmitCommand.pending: Boolean
    get() = receipt.status == AcpSubmitStatus.WaitingOld || receipt.status == AcpSubmitStatus.Starting

internal val AcpSubmitCommand.handoff: Boolean
    get() = pending && receipt.disposition == AcpSubmitDisposition.StopAndSubmit

public interface AcpSubmitLedger {
    public suspend fun get(sessionId: AcpSessionId, commandId: String): AcpSubmitCommand?
    public suspend fun latestHandoff(sessionId: AcpSessionId): AcpSubmitCommand?
    public suspend fun pending(sessionId: AcpSessionId): List<AcpSubmitCommand>
    public suspend fun pendingSessions(): List<AcpSessionId>
    public suspend fun insert(command: AcpSubmitCommand): Boolean
    public suspend fun advance(expected: AcpSubmitCommand, next: AcpSubmitCommand): Boolean
    public suspend fun purgeExpired(nowMs: Long)
}

internal val AcpSubmitSchema = listOf(
    """
    CREATE TABLE IF NOT EXISTS acp_submit_commands (
        acp_session_id INTEGER NOT NULL REFERENCES acp_sessions(acp_session_id) ON DELETE CASCADE,
        command_id TEXT NOT NULL,
        operation_id TEXT NOT NULL,
        admission_order BIGINT GENERATED ALWAYS AS IDENTITY,
        stop_and_submit BOOLEAN NOT NULL,
        revision INTEGER NOT NULL,
        pending BOOLEAN NOT NULL,
        handoff BOOLEAN NOT NULL,
        expires_at_ms BIGINT,
        command_json TEXT NOT NULL,
        PRIMARY KEY (acp_session_id, command_id)
    )
    """.trimIndent(),
    "CREATE UNIQUE INDEX IF NOT EXISTS idx_acp_submit_handoff ON acp_submit_commands(acp_session_id) WHERE handoff",
    "CREATE INDEX IF NOT EXISTS idx_acp_submit_latest_handoff ON acp_submit_commands(acp_session_id, admission_order DESC) WHERE stop_and_submit",
    "CREATE INDEX IF NOT EXISTS idx_acp_submit_pending ON acp_submit_commands(acp_session_id) WHERE pending",
    "CREATE INDEX IF NOT EXISTS idx_acp_submit_expiry ON acp_submit_commands(expires_at_ms) WHERE expires_at_ms IS NOT NULL",
)

internal class PostgresAcpSubmitLedger(private val dataSource: DataSource) : AcpSubmitLedger {
    override suspend fun get(sessionId: AcpSessionId, commandId: String): AcpSubmitCommand? =
        query("SELECT command_json FROM acp_submit_commands WHERE acp_session_id = ? AND command_id = ?", sessionId.value, commandId)
            .singleOrNull()

    override suspend fun latestHandoff(sessionId: AcpSessionId): AcpSubmitCommand? = query(
        """
        SELECT command_json FROM acp_submit_commands WHERE acp_session_id = ? AND stop_and_submit
        ORDER BY admission_order DESC LIMIT 1
        """.trimIndent(),
        sessionId.value,
    ).singleOrNull()

    override suspend fun pending(sessionId: AcpSessionId): List<AcpSubmitCommand> =
        query("SELECT command_json FROM acp_submit_commands WHERE acp_session_id = ? AND pending", sessionId.value)

    override suspend fun pendingSessions(): List<AcpSessionId> = withContext(Dispatchers.IO) {
        dataSource.connection.use { conn ->
            conn.prepareStatement("SELECT DISTINCT acp_session_id FROM acp_submit_commands WHERE pending").use { stmt ->
                stmt.executeQuery().use { rs -> buildList { while (rs.next()) add(AcpSessionId(rs.getInt(1))) } }
            }
        }
    }

    override suspend fun insert(command: AcpSubmitCommand): Boolean = execute(
        """
        INSERT INTO acp_submit_commands
            (revision, pending, handoff, expires_at_ms, command_json, acp_session_id, command_id, operation_id, stop_and_submit)
        VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?) ON CONFLICT DO NOTHING
        """.trimIndent(),
        *values(command), command.operationId, command.receipt.disposition == AcpSubmitDisposition.StopAndSubmit,
    )

    override suspend fun advance(expected: AcpSubmitCommand, next: AcpSubmitCommand): Boolean = execute(
        """
        UPDATE acp_submit_commands SET revision = ?, pending = ?, handoff = ?, expires_at_ms = ?, command_json = ?
        WHERE acp_session_id = ? AND command_id = ? AND operation_id = ? AND revision = ?
        """.trimIndent(),
        *values(next), expected.operationId, expected.revision,
    )

    override suspend fun purgeExpired(nowMs: Long) {
        execute("DELETE FROM acp_submit_commands WHERE expires_at_ms <= ?", nowMs)
    }

    private fun values(command: AcpSubmitCommand): Array<Any?> = arrayOf(
        command.revision, command.pending, command.handoff, command.expiresAtMs,
        AcpContractJson.encodeToString(AcpSubmitCommand.serializer(), command),
        command.receipt.sessionId.value, command.receipt.commandId,
    )

    private suspend fun query(sql: String, vararg args: Any): List<AcpSubmitCommand> = withContext(Dispatchers.IO) {
        dataSource.connection.use { conn ->
            conn.prepareStatement(sql).use { stmt ->
                args.forEachIndexed { i, arg -> stmt.setObject(i + 1, arg) }
                stmt.executeQuery().use { rs ->
                    buildList {
                        while (rs.next()) add(AcpContractJson.decodeFromString(AcpSubmitCommand.serializer(), rs.getString(1)))
                    }
                }
            }
        }
    }

    private suspend fun execute(sql: String, vararg args: Any?): Boolean = withContext(Dispatchers.IO) {
        dataSource.connection.use { conn ->
            conn.prepareStatement(sql).use { stmt ->
                args.forEachIndexed { i, arg -> stmt.setObject(i + 1, arg) }
                stmt.executeUpdate() > 0
            }
        }
    }
}

// Shares InMemoryAcpStore's lock so session deletion also removes its command history.
internal class InMemoryAcpSubmitLedger(
    private val mutex: kotlinx.coroutines.sync.Mutex,
) : AcpSubmitLedger {
    private val commands = mutableMapOf<Pair<AcpSessionId, String>, AcpSubmitCommand>()

    override suspend fun get(sessionId: AcpSessionId, commandId: String): AcpSubmitCommand? =
        mutex.withLock { commands[sessionId to commandId] }

    override suspend fun latestHandoff(sessionId: AcpSessionId): AcpSubmitCommand? = mutex.withLock {
        commands.values.lastOrNull { it.receipt.sessionId == sessionId && it.receipt.disposition == AcpSubmitDisposition.StopAndSubmit }
    }

    override suspend fun pending(sessionId: AcpSessionId): List<AcpSubmitCommand> =
        mutex.withLock { commands.values.filter { it.receipt.sessionId == sessionId && it.pending } }

    override suspend fun pendingSessions(): List<AcpSessionId> =
        mutex.withLock { commands.values.filter { it.pending }.map { it.receipt.sessionId }.distinct() }

    override suspend fun insert(command: AcpSubmitCommand): Boolean = mutex.withLock {
        val key = command.receipt.sessionId to command.receipt.commandId
        if (key in commands || (command.handoff && commands.values.any { it.receipt.sessionId == key.first && it.handoff })) {
            false
        } else {
            commands[key] = command
            true
        }
    }

    override suspend fun advance(expected: AcpSubmitCommand, next: AcpSubmitCommand): Boolean = mutex.withLock {
        val key = expected.receipt.sessionId to expected.receipt.commandId
        val current = commands[key]
        if (current == null || current.revision != expected.revision || current.operationId != expected.operationId) false else {
            commands[key] = next
            true
        }
    }

    override suspend fun purgeExpired(nowMs: Long) {
        mutex.withLock { commands.values.removeAll { (it.expiresAtMs ?: Long.MAX_VALUE) <= nowMs } }
    }

    fun deleteLocked(sessionId: AcpSessionId) {
        commands.keys.removeAll { it.first == sessionId }
    }
}
