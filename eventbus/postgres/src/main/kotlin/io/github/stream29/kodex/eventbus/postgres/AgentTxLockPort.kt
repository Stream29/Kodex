package io.github.stream29.kodex.eventbus.postgres

import io.github.stream29.kodex.agentstorage.cleanmodels.*
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AskUserEntry
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableSubagentAskEvent
import io.github.stream29.kodex.agentstorage.contract.*
import io.github.stream29.kodex.eventbus.contract.*
import io.github.stream29.kodex.tool.requestuserinput.RequestUserInputArgs
import org.jetbrains.exposed.v1.jdbc.JdbcTransaction
import kotlinx.coroutines.CoroutineDispatcher
import javax.sql.DataSource
import kotlin.time.Instant

/** All locks and projections use the caller's transaction, including outbox and wait recovery. */
public interface AgentTxLockPort {
    public fun lookupRootAgentId(tx: JdbcTransaction, agent: AgentId): AgentId?
    public fun lookupRootAgentIds(tx: JdbcTransaction, agents: Collection<AgentId>): Map<AgentId, AgentId>
    public fun acquireSessionTreeLocks(tx: JdbcTransaction, locks: Map<AgentId, TreeLockMode>)
    public fun lockAgentsAscending(tx: JdbcTransaction, locks: Map<AgentId, RowLockMode>): Map<AgentId, LockedAgentMetadata>
    public fun lockSingleAgentInTree(tx: JdbcTransaction, agent: AgentId): LockedAgentMetadata?
    public fun latestAsks(tx: JdbcTransaction, agent: AgentId): List<AskUserEntry>
    public fun completion(tx: JdbcTransaction, agent: LockedAgentMetadata): Pair<Instant, DynamicEventRecordPayload>?
    public fun isPendingSubagentAsk(tx: JdbcTransaction, parent: AgentId, event: StableSubagentAskEvent): Boolean
    public fun cancelDisconnectedAsk(tx: JdbcTransaction, schema: String, agent: LockedAgentMetadata, ask: AskId): TimelineHead?
    public fun allocateTerminalSequence(tx: JdbcTransaction, creator: AgentId): Long
    public fun currentEpoch(tx: JdbcTransaction, agent: AgentId): RevertClock?
    public fun requireHostTurn(tx: JdbcTransaction, agentId: AgentId, epoch: RevertClock, turnClock: TurnClock)
    /** Correlated subquery over d.event_id; checking inside DELETE preserves the GC snapshot. */
    public val currentStopQuery: String
}

public interface EventDatabase {
    public val agentLocks: AgentTxLockPort
    public val schema: String
    public val poolSize: Int
    public val ioDispatcher: CoroutineDispatcher
    public val jdbcDataSource: DataSource
    public suspend fun <T> suspendTransaction(block: JdbcTransaction.() -> T): T
    public suspend fun <T> suspendTransaction(dispatcher: CoroutineDispatcher, block: JdbcTransaction.() -> T): T
}

/** The ask and the creator's wait must be committed by the same write. */
public interface AskAttachmentWriter {
    public val agentId: AgentId
    public suspend fun createAskWithAttachment(
        source: EventDatabase, questions: RequestUserInputArgs, expectedRevertClock: RevertClock?,
        attach: JdbcTransaction.(AskUserEntry, RevertClock, String) -> CreatedAskWithCreatorWait,
    ): CreatedAskWithCreatorWait
}

public enum class TreeLockMode {
    Shared,
    Exclusive,
}

public enum class RowLockMode(public val sqlClause: String) {
    KeyShare("FOR KEY SHARE"),
    NoKeyUpdate("FOR NO KEY UPDATE"),
    Update("FOR UPDATE"),
}

/**
 * Thrown inside a transaction when lock-order pre-read participants drifted concurrently.
 * Roll back the entire transaction and retry from the unlocked pre-read phase.
 */
public class LockOrderDriftException(message: String) : IllegalStateException(message)

/** Locked metadata projection for an `agents` row (Level 2). */
public data class LockedAgentMetadata(
    public val agentId: AgentId,
    public val rootAgentId: AgentId,
    public val parentAgentId: AgentId?,
    public val revertClock: RevertClock,
    public val turnClock: TurnClock,
) {
    public val isRoot: Boolean get() = parentAgentId == null
}

internal fun mergeTreeLock(target: MutableMap<AgentId, TreeLockMode>, rootId: AgentId, mode: TreeLockMode) {
    val existing = target[rootId]
    if (existing == null || mode == TreeLockMode.Exclusive) {
        target[rootId] = mode
    }
}

public fun mergeRowLock(target: MutableMap<AgentId, RowLockMode>, agentId: AgentId, mode: RowLockMode) {
    val existing = target[agentId]
    if (existing == null || mode.ordinal > existing.ordinal) {
        target[agentId] = mode
    }
}

public suspend fun <T> EventDatabase.suspendTransactionRetryingDrift(
    dispatcher: CoroutineDispatcher? = null,
    maxAttempts: Int = 16,
    block: JdbcTransaction.() -> T,
): T {
    require(maxAttempts >= 1) { "maxAttempts must be positive: $maxAttempts" }
    var lastDrift: LockOrderDriftException? = null
    repeat(maxAttempts) {
        try {
            return if (dispatcher != null) suspendTransaction(dispatcher, block) else suspendTransaction(block)
        } catch (drift: LockOrderDriftException) {
            lastDrift = drift
        }
    }
    throw checkNotNull(lastDrift)
}
