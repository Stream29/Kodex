package io.github.stream29.kodex.agentstorage.contract

import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCommit
import io.github.stream29.kodex.agentturn.contract.ControlAdmission
import io.github.stream29.kodex.agentturn.contract.ControlResult
import io.github.stream29.kodex.agentturn.contract.TurnControl
import io.github.stream29.kodex.agentturn.contract.TurnLeaseId
import kotlinx.coroutines.withContext
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext
import kotlin.coroutines.coroutineContext
import kotlin.time.Clock
import kotlin.time.Instant

/** Revisions prevent an old compare-and-set from succeeding even after a lease has been retired. */
public data class StorageOwnerFence(public val revision: Long, public val leaseId: TurnLeaseId?)

public class StorageOwnerMismatchException(
    public val expected: StorageOwnerFence,
    public val actual: StorageOwnerFence,
) : IllegalStateException("Storage owner changed from $expected to $actual.")

public sealed interface ControlSettlementWrite {
    public data class Recorded(public val result: ControlResult) : ControlSettlementWrite
    public data class Existing(public val result: ControlResult) : ControlSettlementWrite
    public data object PayloadConflict : ControlSettlementWrite
}

/**
 * Atomic command effects and retry receipts on a single Agent's history. Receipts remain available
 * for the lifetime of this Agent, including across history replacement, and are excluded from forks.
 */
public interface ControlCommandStorage : MutableKodexAgentStorage {
    public suspend fun currentOwnerFence(): StorageOwnerFence

    /**
     * Installs or retires a lease on the same row locked by history writes. An acquiring worker
     * snapshots [expected] before checking its live TurnStore lease. A failed CAS requires a fresh
     * proof of ownership before retrying. Retire using the worker's exact installed fence.
     */
    public suspend fun compareAndSetOwnerFence(
        expected: StorageOwnerFence,
        leaseId: TurnLeaseId?,
    ): StorageOwnerFence?

    public suspend fun getControlResult(commandId: String): ControlResult?

    /** Returns null for a new ID. Compares the complete original request, including its expected epoch. */
    public suspend fun getControlAdmission(command: TurnControl): ControlAdmission?

    /**
     * Validates the fence and frontier, appends zero or more batches at successive indices, and stores
     * one Applied receipt atomically. Zero batches settle an effect-free command at the existing frontier.
     */
    public suspend fun commitIfAt(
        expected: StorageFrontier,
        owner: StorageOwnerFence,
        command: TurnControl,
        batches: List<List<AgentCommit>>,
        timestamp: Instant = Clock.System.now(),
    ): ControlSettlementWrite

    /** Replaces history and records the result under the same lock and transaction. */
    public suspend fun revertIfAt(
        expected: StorageFrontier,
        owner: StorageOwnerFence,
        command: TurnControl.Revert,
    ): ControlSettlementWrite

    /** Records an explicit rejection, cancellation, or unknown outcome without mutating history. */
    public suspend fun settleControl(
        expected: StorageFrontier,
        owner: StorageOwnerFence,
        command: TurnControl,
        result: ControlResult,
    ): ControlSettlementWrite
}

private class OwnerScope(
    val agentId: AgentId?,
    val owner: StorageOwnerFence,
    val parent: OwnerScope?,
) : AbstractCoroutineContextElement(Key) {
    companion object Key : CoroutineContext.Key<OwnerScope>
}

/** Binds ordinary history writes performed by the execution worker to its installed fence. */
public suspend fun <T> ControlCommandStorage.withOwnerFence(
    owner: StorageOwnerFence,
    block: suspend () -> T,
): T = withContext(OwnerScope(agentId, owner, coroutineContext[OwnerScope])) { block() }

/** Reads the fence supplied by the caller before switching to a storage transaction. */
public suspend fun ControlCommandStorage.scopedOwnerFence(): StorageOwnerFence? {
    var current = coroutineContext[OwnerScope]
    while (current != null) {
        if (current.agentId == agentId) return current.owner
        current = current.parent
    }
    return null
}

/** Checks both the revision and the identity. Retired fences cannot authorize writes. */
public fun StorageOwnerFence.requireOwner(expected: StorageOwnerFence) {
    if (expected.leaseId == null || this != expected) throw StorageOwnerMismatchException(expected, this)
}

/** Effectful commands may only apply to their original epoch. */
public fun TurnControl.requireExpectedEpoch(frontier: StorageFrontier) {
    val epoch = expectedEpoch
    if (epoch != null && epoch != frontier.epoch) {
        throw StorageFrontierMismatchException(frontier.copy(epoch = epoch), frontier)
    }
}
