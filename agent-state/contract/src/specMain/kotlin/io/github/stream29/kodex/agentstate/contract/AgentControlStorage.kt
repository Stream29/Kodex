package io.github.stream29.kodex.agentstate.contract

import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.contract.ControlCommandStorage
import io.github.stream29.kodex.agentstorage.contract.KodexAgentStorage
import io.github.stream29.kodex.agentstorage.contract.StorageOwnerFence
import io.github.stream29.kodex.agentstorage.contract.ControlSettlementWrite
import io.github.stream29.kodex.agentstorage.contract.MutableKodexAgentStorage
import io.github.stream29.kodex.agentstorage.contract.StorageFrontier
import io.github.stream29.kodex.agentstorage.contract.StorageFrontierMismatchException
import io.github.stream29.kodex.agentstorage.contract.scopedOwnerFence
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCommit
import io.github.stream29.kodex.agentturn.contract.ControlResult
import io.github.stream29.kodex.agentturn.contract.ControlAdmission
import io.github.stream29.kodex.agentturn.contract.TurnCancellingException
import io.github.stream29.kodex.agentturn.contract.TurnControl
import io.github.stream29.kodex.agentturn.contract.TurnInvalidException
import io.github.stream29.kodex.agentturn.contract.TurnLeaseId
import kotlinx.coroutines.withContext
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext
import kotlin.coroutines.coroutineContext
import kotlin.time.Instant

private class TerminalControl(val command: TurnControl) : AbstractCoroutineContextElement(Key) {
    companion object Key : CoroutineContext.Key<TerminalControl>
}

/** Marks the final effect commit of a control operation as requiring an atomic receipt. */
public suspend fun <T> withTerminalControl(command: TurnControl, block: suspend () -> T): T =
    withContext(TerminalControl(command)) { block() }

/** Used at the actual business effect boundary, after any remote work has completed. */
public suspend fun MutableKodexAgentStorage.commitControlEffect(
    commits: List<AgentCommit>,
    timestamp: Instant,
): Int {
    if (coroutineContext[TerminalControl] == null) {
        return if (commits.isEmpty()) latestIndex() else commit(commits, timestamp)
    }
    return commitControlEffect(commits, timestamp, currentFrontier())
}

/** Uses the frontier captured before preparing a conditional effect, such as a provider switch. */
public suspend fun MutableKodexAgentStorage.commitControlEffect(
    commits: List<AgentCommit>,
    timestamp: Instant,
    expected: StorageFrontier,
): Int {
    val command = coroutineContext[TerminalControl]?.command
    if (command == null) {
        if (commits.isNotEmpty()) return commitIfAt(expected, commits, timestamp)
        val actual = currentFrontier()
        if (actual != expected) throw StorageFrontierMismatchException(expected, actual)
        return actual.latestIndex
    }
    val store = requireControlCommandStorage()
    val owner = checkNotNull(store.scopedOwnerFence())
    val write = store.commitIfAt(expected, owner, command, listOf(commits).filter { it.isNotEmpty() }, timestamp)
    val result = when (write) {
        is ControlSettlementWrite.Recorded -> write.result
        is ControlSettlementWrite.Existing -> write.result
        ControlSettlementWrite.PayloadConflict -> error("Control command identity conflict.")
    }
    return (result as ControlResult.Applied).commitIndex
}

public fun KodexAgentStorage.requireControlCommandStorage(): ControlCommandStorage =
    this as? ControlCommandStorage ?: error("Agent storage does not support control command settlement.")

/** Composes Redis admission with the durable retry receipt, including a concurrent settlement. */
public suspend fun KodexAgentState.submitControl(command: TurnControl): ControlAdmission {
    val commandStorage = storage.requireControlCommandStorage()
    commandStorage.getControlAdmission(command)?.let { return it }
    val admission = turnStore.submitControl(agentId ?: AgentId(0), command)
    return commandStorage.getControlAdmission(command) ?: admission
}

/** Installs a durable fence for an already-acquired TurnStore lease before it can execute. */
public suspend fun KodexAgentState.installControlOwner(leaseId: TurnLeaseId): StorageOwnerFence {
    val commandStorage = storage.requireControlCommandStorage()
    val id = agentId ?: AgentId(0)
    while (true) {
        val previous = commandStorage.currentOwnerFence()
        val active = turnStore.getTurnState(id)
        if (active?.leaseId != leaseId) throw TurnInvalidException()
        if (active.cancelling) throw TurnCancellingException()
        val installed = if (previous.leaseId == leaseId) previous
        else commandStorage.compareAndSetOwnerFence(previous, leaseId) ?: continue

        val current = turnStore.getTurnState(id)
        if (current?.leaseId == leaseId) return installed
        commandStorage.compareAndSetOwnerFence(installed, null)
        throw TurnInvalidException()
    }
}
