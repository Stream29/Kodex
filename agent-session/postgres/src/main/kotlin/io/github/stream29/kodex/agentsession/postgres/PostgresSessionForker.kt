package io.github.stream29.kodex.agentsession.postgres

import io.github.stream29.kodex.agentsession.contract.AgentForkRejected
import io.github.stream29.kodex.agentsession.postgres.PostgresAgentRecords.createRoot
import io.github.stream29.kodex.agentsession.postgres.PostgresAgentRecords.readAgentName
import io.github.stream29.kodex.agentsession.postgres.PostgresAgentRecords.readRootName
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.toFailedCommitOrNull
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCommit
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.CommitType
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.CompactionPoint
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.Continuation
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.HistoryPosition
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.KodexAgentSettings
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.Snapshot
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StablePatch
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StablePatchToolExecutionResult
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.decodePayloadJson
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.encodePayloadJson
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.PendingPatch
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.PendingRecord
import io.github.stream29.kodex.agentstorage.contract.RevertClock
import io.github.stream29.kodex.agentstorage.contract.RevertClockMismatchException
import io.github.stream29.kodex.agentstorage.contract.TimelineHead
import io.github.stream29.kodex.agentstorage.contract.ext.withFreshHistoryIdentity
import io.github.stream29.kodex.agentstorage.contract.revertExecutionDecision
import io.github.stream29.kodex.agentstorage.contract.validateCommitBatch
import io.github.stream29.kodex.agentstorage.postgres.AgentCommitsTable
import io.github.stream29.kodex.agentstorage.postgres.acquireSessionTreeSharedLock
import io.github.stream29.kodex.agentstorage.postgres.lockAgentAccess
import io.github.stream29.kodex.identity.AgentAction
import io.github.stream29.kodex.identity.originalAgentCaller
import io.github.stream29.kodex.agentstorage.postgres.lockAgentsAscending
import io.github.stream29.kodex.agentstorage.postgres.lookupRootAgentId
import io.github.stream29.kodex.agentstorage.postgres.readAgentHistoryBoundary
import io.github.stream29.kodex.agentstorage.postgres.recomputeAgentExecution
import io.github.stream29.kodex.agentturn.contract.TurnState
import io.github.stream29.kodex.agentturn.contract.TurnStoreException
import io.github.stream29.kodex.eventbus.postgres.LockOrderDriftException
import io.github.stream29.kodex.eventbus.postgres.RowLockMode
import io.github.stream29.kodex.eventbus.postgres.normalizeToPostgresMicros
import io.github.stream29.kodex.openai.jsoncodec.OpenAiJsonCodec
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import org.jetbrains.exposed.v1.core.SortOrder
import org.jetbrains.exposed.v1.core.and
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.core.inList
import org.jetbrains.exposed.v1.core.intLiteral
import org.jetbrains.exposed.v1.core.lessEq
import org.jetbrains.exposed.v1.core.max
import org.jetbrains.exposed.v1.jdbc.JdbcTransaction
import org.jetbrains.exposed.v1.jdbc.batchInsert
import org.jetbrains.exposed.v1.jdbc.select
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant

private val forkTurnStateCheckTimeout = 2.seconds

private const val ForkInterruptedMessage =
    "Interrupted by history fork; the forked session does not continue this call, and any external side effects were not undone and may have unknown outcome."

private const val ForkPatchUnknownOutcomeMessage =
    "UNKNOWN_OUTCOME: Patch may have been dispatched before history fork and will not be re-dispatched in the forked session. Inspect the files before proceeding."

internal data class AgentForkTxOutcome(
    val targetAgent: AgentId,
    val boundarySettings: KodexAgentSettings,
    val finalHead: TimelineHead,
)

internal fun JdbcTransaction.executeAgentForkInTransaction(
    sourceAgentId: AgentId,
    readSourceTurnState: suspend () -> TurnState,
    untilExclusive: Long?,
    expectedRevertClock: RevertClock?,
    timestamp: Instant,
): AgentForkTxOutcome? {
    exec("SET TRANSACTION ISOLATION LEVEL READ COMMITTED")
    val caller = originalAgentCaller()
    lockAgentAccess(sourceAgentId, AgentAction.Derive) ?: return null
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
    val turnState = runBlocking {
        withTimeoutOrNull(forkTurnStateCheckTimeout) { readSourceTurnState() }
    } ?: throw TurnStoreException("Timed out checking active turn state for Agent $sourceAgentId.")
    if (turnState is TurnState.Active) throw AgentForkRejected.Running()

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
    val sourceTitle = if (lockedSource.isRoot) {
        readRootName(sourceAgentId)?.trim() ?: "Session $sourceAgentId"
    } else {
        readAgentName(sourceAgentId)?.trim() ?: "Agent #$sourceAgentId"
    }
    val targetAgent = createRoot(settings.cwd, settings.runner.providerConfig, sessionName = "[fork] $sourceTitle", owner = caller)
    val target = targetAgent.value
    val jdbc = connection.connection as java.sql.Connection
    val boundary = checkNotNull(jdbc.readAgentHistoryBoundary(sourceAgentId, last)) {
        "Fork source $sourceAgentId disappeared while locked."
    }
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
                    SELECT jsonb_agg(entry #- '{answer,resolved_revert_clock}' #- '{source}' ORDER BY pos)
                    FROM jsonb_array_elements(payload->'entries') WITH ORDINALITY AS e(entry,pos)
                    WHERE jsonb_typeof(entry->'answer') = 'object'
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
    // The copied prefix has new physical row IDs. Keep each outcome with its own snapshot.
    jdbc.prepareStatement(
        """
        INSERT INTO agent_frozen_outcomes(commit_id, item_index, outcome, terminal_environments)
        SELECT dst.id, f.item_index, f.outcome, f.terminal_environments
        FROM agent_commits src
        JOIN agent_frozen_outcomes f ON f.commit_id = src.id
        JOIN agent_commits dst ON dst.agent_id = ?
            AND (dst.commit_index, dst.part_index) = (src.commit_index, src.part_index)
        WHERE src.agent_id = ? AND src.commit_index BETWEEN 1 AND ?
            AND src.commit_type = 'Snapshot.PendingTools' AND dst.commit_type = src.commit_type
        """.trimIndent(),
    ).use {
        it.setInt(1, target)
        it.setInt(2, source)
        it.setLong(3, last)
        it.executeUpdate()
    }
    val copiedTail = checkNotNull(
        AgentCommitsTable
            .select(maxIdxExpr)
            .where { AgentCommitsTable.agentId eq target }
            .singleOrNull()
            ?.get(maxIdxExpr),
    ) { "Fork target $targetAgent has no copied commits." }
    val finalCommitIndex = Math.incrementExact(copiedTail)
    val trailingCursor = AgentCommitsTable
        .select(AgentCommitsTable.commitType, AgentCommitsTable.payload)
        .where {
            (AgentCommitsTable.agentId eq target) and
                (AgentCommitsTable.commitIndex lessEq copiedTail) and
                (AgentCommitsTable.commitType inList listOf(CommitType.Continuation.wireName, CommitType.CompactionPoint.wireName))
        }
        .orderBy(AgentCommitsTable.commitIndex to SortOrder.DESC, AgentCommitsTable.partIndex to SortOrder.DESC)
        .limit(1)
        .singleOrNull()
    val needsAcpInvalidation = trailingCursor != null &&
        trailingCursor[AgentCommitsTable.commitType] == CommitType.CompactionPoint.wireName &&
        (CommitType.CompactionPoint.decodePayloadJson(trailingCursor[AgentCommitsTable.payload], OpenAiJsonCodec) as? CompactionPoint)
            ?.windowState?.acp != null
    val decision = revertExecutionDecision(
        resume = false,
        retainedState = boundary.stateType,
        retainedSettings = true,
        hasReplayableHistory = false,
        hasPending = boundary.pending.isNotEmpty(),
    )
    val prefixCommits = buildList<AgentCommit> {
        if (needsAcpInvalidation) {
            add(Continuation.Invalid("fork"))
        }
        if (boundary.pending.isNotEmpty()) {
            add(Snapshot.PendingTools(emptyList()))
            boundary.pending.mapNotNullTo(this) { record ->
                if (record is PendingPatch) {
                    StablePatch(
                        record.callId,
                        record.itemId,
                        record.diff,
                        StablePatchToolExecutionResult.Failure(ForkPatchUnknownOutcomeMessage),
                    )
                } else {
                    record.toFailedCommitOrNull(ForkInterruptedMessage)
                }
            }
        }
        decision?.let(::add)
    }
    appendForkFinalCommitGroup(
        targetAgent = targetAgent,
        commitIndex = finalCommitIndex,
        prefixCommits = prefixCommits,
        // Fork starts a new authorization domain: copied history must not authorize private replay.
        freshSettings = settings.copy(name = "").withFreshHistoryIdentity().copy(
            privateInvalidThrough = HistoryPosition(copiedTail, Int.MAX_VALUE),
        ),
        timestamp = timestamp,
        currentPending = { boundary.pending },
    )
    recomputeAgentExecution(targetAgent, isRoot = true)
    return AgentForkTxOutcome(
        targetAgent = targetAgent,
        boundarySettings = settings,
        finalHead = TimelineHead(RevertClock(0L), finalCommitIndex),
    )
}

internal fun JdbcTransaction.appendForkFinalCommitGroup(
    targetAgent: AgentId,
    commitIndex: Long,
    prefixCommits: List<AgentCommit>,
    freshSettings: KodexAgentSettings,
    timestamp: Instant,
    currentPending: () -> List<PendingRecord> = { latestTargetPending(targetAgent.value) },
) {
    require(prefixCommits.none { it is KodexAgentSettings }) {
        "Fork final commit prefix must not contain Snapshot.LlmSettings."
    }
    val batch = validateCommitBatch(prefixCommits + freshSettings, currentPending)
    require(batch.filterIsInstance<Snapshot.PendingTools>().all { it.items.isEmpty() }) {
        "A fork must interrupt all pending tools."
    }
    check(batch.last() === freshSettings) {
        "Fork final commit group must end with fresh Snapshot.LlmSettings."
    }
    val normalizedTimestamp = timestamp.normalizeToPostgresMicros()
    val encoded = batch.map { it.commitType.wireName to it.encodePayloadJson(OpenAiJsonCodec) }
    AgentCommitsTable.batchInsert(encoded.withIndex().asIterable(), shouldReturnGeneratedValues = false) { row ->
        this[AgentCommitsTable.agentId] = targetAgent.value
        this[AgentCommitsTable.commitIndex] = commitIndex
        this[AgentCommitsTable.partIndex] = row.index
        this[AgentCommitsTable.commitType] = row.value.first
        this[AgentCommitsTable.createdAt] = normalizedTimestamp
        this[AgentCommitsTable.payload] = row.value.second
        this[AgentCommitsTable.sourceEventId] = null
    }
}

private fun JdbcTransaction.latestTargetPending(targetAgentId: Int): List<PendingRecord> =
    AgentCommitsTable
        .select(AgentCommitsTable.payload)
        .where {
            (AgentCommitsTable.agentId eq targetAgentId) and
                (AgentCommitsTable.commitType eq CommitType.SnapshotPendingTools.wireName)
        }
        .orderBy(AgentCommitsTable.commitIndex to SortOrder.DESC, AgentCommitsTable.partIndex to SortOrder.DESC)
        .limit(1)
        .singleOrNull()
        ?.let {
            (CommitType.SnapshotPendingTools.decodePayloadJson(it[AgentCommitsTable.payload]) as Snapshot.PendingTools).items
        }
        .orEmpty()
