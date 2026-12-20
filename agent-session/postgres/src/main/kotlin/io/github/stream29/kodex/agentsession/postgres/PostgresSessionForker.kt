package io.github.stream29.kodex.agentsession.postgres

import io.github.stream29.kodex.agentsession.contract.AgentForkRejected
import io.github.stream29.kodex.agentsession.postgres.PostgresAgentRecords.createRoot
import io.github.stream29.kodex.agentsession.postgres.PostgresAgentRecords.get
import io.github.stream29.kodex.agentsession.postgres.PostgresAgentRecords.readRootName
import io.github.stream29.kodex.agentsession.postgres.PostgresAgentRecords.readAgentName
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.CommitType
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCwd
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.KodexAgentSettings
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.Continuation
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.decodePayloadJson
import io.github.stream29.kodex.agentstorage.contract.RevertClock
import io.github.stream29.kodex.agentstorage.contract.RevertClockMismatchException
import io.github.stream29.kodex.agentstorage.postgres.AgentCommitsTable
import io.github.stream29.kodex.eventbus.postgres.LockOrderDriftException
import io.github.stream29.kodex.eventbus.postgres.RowLockMode
import io.github.stream29.kodex.agentstorage.postgres.acquireSessionTreeSharedLock
import io.github.stream29.kodex.agentstorage.postgres.lockAgentsAscending
import io.github.stream29.kodex.agentstorage.postgres.lookupRootAgentId
import io.github.stream29.kodex.agentstorage.postgres.recomputeAgentExecution
import org.jetbrains.exposed.v1.core.SortOrder
import org.jetbrains.exposed.v1.core.and
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.core.greater
import org.jetbrains.exposed.v1.core.inList
import org.jetbrains.exposed.v1.core.intLiteral
import org.jetbrains.exposed.v1.core.less
import org.jetbrains.exposed.v1.core.lessEq
import org.jetbrains.exposed.v1.core.max
import org.jetbrains.exposed.v1.core.not
import org.jetbrains.exposed.v1.core.or
import org.jetbrains.exposed.v1.jdbc.JdbcTransaction
import org.jetbrains.exposed.v1.jdbc.select

internal data class AgentForkTxOutcome(
    val targetAgent: AgentId,
    val settings: KodexAgentSettings,
    val groupChanges: Set<AgentCwd>,
)

internal fun JdbcTransaction.executeAgentForkInTransaction(
    sourceAgentId: AgentId,
    remoteRunning: Boolean,
    untilExclusive: Long?,
    expectedRevertClock: RevertClock?,
): AgentForkTxOutcome? {
    // Level 1 -> Level 2: shared session-tree lock before locking source agent row.
    val preRoot = lookupRootAgentId(sourceAgentId) ?: return null
    acquireSessionTreeSharedLock(preRoot)
    val lockedSource = lockAgentsAscending(mapOf(sourceAgentId to RowLockMode.Update))[sourceAgentId] ?: return null
    if (lockedSource.rootAgentId != preRoot) {
        throw LockOrderDriftException("Fork source $sourceAgentId root drifted from $preRoot to ${lockedSource.rootAgentId}.")
    }
    val sourceRevertClock = lockedSource.revertClock
    if (expectedRevertClock != null && sourceRevertClock != expectedRevertClock) {
        throw RevertClockMismatchException(expectedRevertClock, sourceRevertClock)
    }
    if (remoteRunning) throw AgentForkRejected.Running()

    val maxIdxExpr = AgentCommitsTable.commitIndex.max()
    val source = sourceAgentId.value
    val latest = AgentCommitsTable
        .select(maxIdxExpr)
        .where { AgentCommitsTable.agentId eq source }
        .singleOrNull()
        ?.get(maxIdxExpr)
    if (latest == null) throw AgentForkRejected.Uninitialized()
    if (untilExclusive != null && (untilExclusive <= 1 || untilExclusive - 1 > latest)) {
        throw AgentForkRejected.Boundary()
    }
    val last = untilExclusive?.minus(1) ?: latest

    val settingsType = CommitType.SnapshotLlmSettings.wireName
    val hasInitSettings = AgentCommitsTable
        .select(intLiteral(1))
        .where {
            (AgentCommitsTable.agentId eq source) and
                (AgentCommitsTable.commitType eq settingsType) and
                (AgentCommitsTable.commitIndex eq 1L)
        }
        .limit(1)
        .firstOrNull() != null
    if (!hasInitSettings) throw AgentForkRejected.Uninitialized()

    val payload = AgentCommitsTable
        .select(AgentCommitsTable.payload)
        .where {
            (AgentCommitsTable.agentId eq source) and
                (AgentCommitsTable.commitType eq settingsType) and
                (AgentCommitsTable.commitIndex lessEq last)
        }
        .orderBy(AgentCommitsTable.commitIndex to SortOrder.DESC, AgentCommitsTable.partIndex to SortOrder.DESC)
        .limit(1)
        .single()[AgentCommitsTable.payload]

    val settings = CommitType.SnapshotLlmSettings.decodePayloadJson(payload) as KodexAgentSettings
    val sourceTitle = if (checkNotNull(get(sourceAgentId)).parentAgentId == null) {
        readRootName(sourceAgentId)?.trim() ?: "Session $sourceAgentId"
    } else {
        readAgentName(sourceAgentId)?.trim() ?: "Agent #$sourceAgentId"
    }
    val targetAgent = createRoot(settings.cwd, settings.runner.providerConfig, sessionName = "[fork] $sourceTitle")
    val target = targetAgent.value
    val jdbc = connection.connection as java.sql.Connection
    jdbc.prepareStatement("UPDATE agents SET ask_clock = (SELECT ask_clock FROM agents WHERE agent_id = ?) WHERE agent_id = ?").use {
        it.setInt(1, source)
        it.setInt(2, target)
        check(it.executeUpdate() == 1)
    }
    // Keep the prefix addressable: a Handoff reads from the fork, never from its source.
    jdbc.prepareStatement(
        """
        INSERT INTO agent_commits(agent_id, commit_index, part_index, commit_type, created_at, payload)
        SELECT ?, commit_index, part_index, commit_type, created_at,
            CASE commit_type
                WHEN 'Snapshot.AskUser' THEN jsonb_set(payload, '{entries}', COALESCE((
                    SELECT jsonb_agg(entry #- '{answer,resolved_epoch}' ORDER BY pos)
                    FROM jsonb_array_elements(payload->'entries') WITH ORDINALITY AS e(entry,pos)
                    WHERE jsonb_typeof(entry->'answer') = 'object'
                ), '[]'::jsonb))
                WHEN 'Snapshot.PendingTools' THEN jsonb_set(payload, '{items}', COALESCE((
                    SELECT jsonb_agg(item ORDER BY pos)
                    FROM jsonb_array_elements(payload->'items') WITH ORDINALITY AS p(item,pos)
                    WHERE item->>'type' NOT IN ('spawn_terminal', 'spawn_terminal_await', 'await_event')
                ), '[]'::jsonb))
                WHEN 'Continuation' THEN CASE WHEN payload->>'type' = 'Continuation.Invalid' THEN payload
                    ELSE jsonb_strip_nulls(jsonb_build_object('type','Continuation.Invalid','reason','fork',
                        'historyUpperBound',payload->'lastDispatchedCommitIndex')) END
                ELSE payload
            END
        FROM agent_commits WHERE agent_id = ? AND commit_index BETWEEN 1 AND ?
            AND payload->>'type' <> 'IndexEvent.NoSteer.SubagentCreated'
        ORDER BY commit_index, part_index
        """.trimIndent(),
    ).use {
        it.setInt(1, target)
        it.setInt(2, source)
        it.setLong(3, last)
        check(it.executeUpdate() > 0)
    }
    recomputeAgentExecution(targetAgent, isRoot = true)
    return AgentForkTxOutcome(
        targetAgent = targetAgent,
        settings = settings,
        groupChanges = setOf(settings.cwd),
    )
}
