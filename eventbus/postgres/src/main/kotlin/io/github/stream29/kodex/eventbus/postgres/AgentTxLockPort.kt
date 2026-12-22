package io.github.stream29.kodex.eventbus.postgres

import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AskUserEntry
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableSubagentAskEvent
import io.github.stream29.kodex.agentstorage.contract.RevertClock
import io.github.stream29.kodex.agentstorage.contract.TurnClock
import org.jetbrains.exposed.v1.jdbc.JdbcTransaction
import kotlinx.coroutines.CoroutineDispatcher
import javax.sql.DataSource

/** All locks and projections use the caller's transaction, including outbox delivery. */
public interface AgentTxLockPort {
    public fun lockSingleAgentInTree(tx: JdbcTransaction, agent: AgentId): LockedAgentMetadata?
    public fun latestAsks(tx: JdbcTransaction, agent: AgentId): List<AskUserEntry>
    public fun isPendingSubagentAsk(tx: JdbcTransaction, parent: AgentId, event: StableSubagentAskEvent): Boolean

    public fun allocateTerminalSequence(tx: JdbcTransaction, creator: AgentId): Long
    public fun currentEpoch(tx: JdbcTransaction, agent: AgentId): RevertClock?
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
    public val turnOpen: Boolean,
) {
    public val isRoot: Boolean get() = parentAgentId == null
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
