package io.github.stream29.kodex.provider.llm

import io.github.stream29.kodex.agentstate.contract.AgentContextPrefixSource
import io.github.stream29.kodex.agentstate.contract.ProviderUnavailableException
import io.github.stream29.kodex.agentstate.contract.RecoverableTurnInterruptionException
import io.github.stream29.kodex.agentstate.contract.SwitchLlmRejection
import io.github.stream29.kodex.agentstate.contract.SwitchLlmResult
import io.github.stream29.kodex.agentstate.contract.getStateAndPendingAt
import io.github.stream29.kodex.agentstate.contract.isProviderWriteOwnershipLost
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.*
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.PendingAwaitRecord
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.PendingRecord
import io.github.stream29.kodex.agentstorage.contract.*
import io.github.stream29.kodex.agentstorage.contract.ext.latestActiveContinuationWithIndex
import io.github.stream29.kodex.agentstorage.contract.ext.modelWindowAt
import io.github.stream29.kodex.provider.llm.acp.AcpConfigCommit
import io.github.stream29.kodex.provider.llm.acp.AcpLlmProvider
import io.github.stream29.kodex.provider.llm.responses.SwitchTargetUnsupportedException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext

internal class SwitchContextUnavailable(message: String) : IllegalStateException(message)

internal suspend fun LlmProtocol.reconfigure(
    host: ModelRequest,
    frontier: MainTrackFrontier,
    source: KodexAgentSettings,
    target: KodexAgentSettings,
    prefixSource: AgentContextPrefixSource,
    frozenPending: List<PendingRecord>,
    settled: List<AgentCommit.CompletedTool>,
    resume: Boolean,
    commandId: String,
    revalidateTarget: (suspend () -> Unit)? = null,
): SwitchLlmResult {
    val storage = host.storage
    val epoch = frontier.revertClock
    val index = frontier.mainTrackIndex
    if (frozenPending.any { it !is PendingAwaitRecord }) {
        return SwitchLlmResult.Rejected(
            SwitchLlmRejection.InvalidState, "Cannot change execution configuration while ordinary tools are pending.",
        )
    }
    require(settled.size == frozenPending.size)
    return try {
        host.requireActiveTurn()
        val head = storage.currentHead()
        if (head.revertClock != epoch) throw RevertClockMismatchException(epoch, head.revertClock)
        val upper = head.headIndex
        if (upper < index || storage.getStateAndPendingAt(epoch, index).pending != frozenPending) {
            return SwitchLlmResult.Rejected(SwitchLlmRejection.FrontierChanged, "Execution position changed before switch.")
        }
        val cursor = storage.latestActiveContinuationWithIndex(epoch.value, upper)
        val active = cursor?.cursor
        val through = storage.getLastCommitsIn(upper..upper, limit = 1, expectedRevertClock = epoch).last().position
        val acp = target.runner is AgentRunnerSettings.Acp
        val rows = if (acp) emptyList() else storage.modelWindowAt(upper, epoch)
        val frozen = FrozenSwitchWindow(storage, frontier, upper, through, rows, cursor, settled, prefixSource)
        revalidateTarget?.invoke()
        val codec = replay.prepare(source, target, frozen)
        val plan = codec.switchCommits(
            source, target, if (acp) emptyList() else rows.map { it.commit } + settled, through, active, resume,
            continuationValidAfterSettlement = !(active is Continuation.Acp && settled.isNotEmpty()),
        )
        val compacted = plan.commits.any { it is CompactionPoint }
        val next = if (compacted) target.nextContextWindow() else target
        val commits = buildList<AgentCommit> {
            if (frozenPending.isNotEmpty()) {
                add(Snapshot.PendingTools(emptyList()))
                addAll(settled)
            }
            add(next)
            addAll(plan.commits.drop(1))
        }

        suspend fun beforeWrite() {
            revalidateTarget?.invoke()
            codec.revalidate()
            host.requireActiveTurn()
            val actual = host.currentFrontier()
            if (actual.revertClock != epoch) throw RevertClockMismatchException(epoch, actual.revertClock)
            if (actual != frontier) throw MainTrackFrontierMismatchException(frontier.turnClock, index, actual)
            currentCoroutineContext().ensureActive()
        }

        suspend fun commit(report: (AcpConfigCommit) -> Unit): SwitchLlmResult.Applied {
            report(AcpConfigCommit.NotCommitted)
            beforeWrite()
            return withContext(NonCancellable) {
                report(AcpConfigCommit.Unknown)
                val written = try {
                    host.commit(frontier, commits, replayThrough = upper, expectedPending = frozenPending.takeIf { it.isNotEmpty() })
                } catch (failure: Throwable) {
                    if (failure is MainTrackFrontierMismatchException || failure is RevertClockMismatchException ||
                        failure is PendingRecordMismatchException
                    ) {
                        if (!failure.isProviderWriteOwnershipLost()) report(AcpConfigCommit.NotCommitted)
                        throw failure
                    }
                    val receipt = try {
                        storage.switchReceipt(commandId, frontier, upper, commits)
                    } catch (readFailure: Throwable) {
                        if (readFailure !is Exception || readFailure.isProviderWriteOwnershipLost()) throw readFailure
                        if (readFailure !== failure) failure.addSuppressed(readFailure)
                        null
                    }
                    if (receipt != null) report(AcpConfigCommit.Committed)
                    if (failure.isProviderWriteOwnershipLost() || failure !is Exception) throw failure
                    if (receipt == null) throw RecoverableTurnInterruptionException(
                        "Execution switch $commandId has no confirmed receipt; retaining the command.", failure,
                    )
                    host.requireActiveTurn()
                    receipt
                }
                report(AcpConfigCommit.Committed)
                SwitchLlmResult.Applied(written, compacted, plan.continuationReused)
            }
        }

        if (this !is AcpLlmProvider) return commit {}
        var enteredCommit = false
        try {
            withReconfiguredOptions(source, next, active, plan.continuationReused, ::beforeWrite) { report ->
                enteredCommit = true
                commit(report)
            }
        } catch (failure: Exception) {
            if (enteredCommit || failure.isProviderWriteOwnershipLost() ||
                failure is MainTrackFrontierMismatchException || failure is ProviderUnavailableException
            ) throw failure
            SwitchLlmResult.Rejected(SwitchLlmRejection.TargetUnavailable, "Could not reconcile live ACP options: ${failure.message}")
        }
    } catch (failure: MainTrackFrontierMismatchException) {
        if (failure.isProviderWriteOwnershipLost()) throw failure
        SwitchLlmResult.Rejected(SwitchLlmRejection.FrontierChanged, failure.message)
    } catch (failure: PendingRecordMismatchException) {
        SwitchLlmResult.Rejected(SwitchLlmRejection.FrontierChanged, failure.message)
    } catch (failure: ProviderUnavailableException) {
        SwitchLlmResult.Rejected(SwitchLlmRejection.TargetUnavailable, failure.message, failure)
    } catch (failure: SwitchContextUnavailable) {
        SwitchLlmResult.Rejected(SwitchLlmRejection.TargetUnavailable, failure.message)
    } catch (failure: SwitchTargetUnsupportedException) {
        SwitchLlmResult.Rejected(SwitchLlmRejection.Unsupported, failure.message)
    }
}

/** Only the settings part carries the command source. A matching payload elsewhere is not a receipt. */
private suspend fun KodexAgentStorage.switchReceipt(
    commandId: String,
    frontier: MainTrackFrontier,
    replayThrough: Long,
    commits: List<AgentCommit>,
): Long? {
    val head = currentHead()
    if (head.revertClock != frontier.revertClock) throw RevertClockMismatchException(frontier.revertClock, head.revertClock)
    val source = findSourceRow("control:$commandId", head) ?: return null
    val index = source.commitIndex
    val settings = commits.indexOfFirst { it is KodexAgentSettings }
    if (index <= replayThrough || source.partIndex != settings || source.commit != commits[settings]) return null
    val group = getCommitsIn(index..index, expectedRevertClock = frontier.revertClock)
    if (group.size != commits.size || group.indices.any { part ->
            val row = group[part]
            row.commitIndex != index || row.partIndex != part || row.commit != commits[part]
        }
    ) return null
    val actual = currentMainTrackFrontier()
    return index.takeIf { actual == frontier.copy(mainTrackIndex = index) }
}
