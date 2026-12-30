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
import io.github.stream29.kodex.agentstorage.contract.ext.IndexedContinuation
import io.github.stream29.kodex.agentstorage.contract.ext.ModelWindow
import io.github.stream29.kodex.agentstorage.contract.ext.matchesSwitchGroup
import io.github.stream29.kodex.agentstorage.contract.ext.modelWindowAt
import io.github.stream29.kodex.provider.llm.acp.AcpConfigCommit
import io.github.stream29.kodex.provider.llm.acp.AcpLlmProvider
import io.github.stream29.kodex.provider.llm.acp.hasOpenAcpDispatch
import io.github.stream29.kodex.provider.llm.responses.ResponsesWindowTypes
import io.github.stream29.kodex.provider.llm.responses.SwitchTargetUnsupportedException
import io.github.stream29.kodex.provider.llm.responses.maxHistoryPosition
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext

internal class SwitchContextUnavailable(message: String) : IllegalStateException(message)

private val SwitchWindowTypes: Set<CommitType> =
    ResponsesWindowTypes + samplingEvidenceTypes + CommitType.SnapshotAskUser

private val ActiveWindowViewTypes: Set<CommitType> =
    CommitType.IndexCommitTypes + CommitType.WorkCommitTypes

private fun ModelWindow.activeRows(): List<IndexedAgentCommit> {
    val head = checkpoint
    val body = suffix.filter { it.commit.commitType in ActiveWindowViewTypes }
    return if (head == null) body else listOf(head) + body
}

private fun ModelWindow.hasUnmaskedPrivateContent(invalidThrough: HistoryPosition?): Boolean {
    val checkpointRow = checkpoint
    if (checkpointRow != null &&
        (invalidThrough == null || checkpointRow.position > invalidThrough) &&
        checkpointRow.commit.containsPrivateContent()
    ) {
        return true
    }
    return suffix.any { row ->
        (invalidThrough == null || row.position > invalidThrough) &&
            row.commit.containsPrivateContent()
    }
}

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
    resolvedPrevious: LlmConfig.Responses? = null,
    replayThrough: Long? = null,
): SwitchLlmResult {
    val storage = host.storage
    val revertClock = frontier.revertClock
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
        if (head.revertClock != revertClock) throw RevertClockMismatchException(revertClock, head.revertClock)
        val upper = replayThrough ?: head.headIndex
        if (head.headIndex != upper || upper < index || storage.getStateAndPendingAt(revertClock, index).pending != frozenPending) {
            return SwitchLlmResult.Rejected(SwitchLlmRejection.FrontierChanged, "Execution position changed before switch.")
        }
        val modelWindow = storage.modelWindowAt(TimelineHead(revertClock, upper), SwitchWindowTypes)
        val blocksReplacement = modelWindow.samplingEvidence().blocksCompaction || modelWindow.hasOpenAcpDispatch(source)
        val through = storage.getCommitsIn(upper..upper, expectedRevertClock = revertClock).last().position
        val cursor = modelWindow.suffix.lastOrNull { it.commit is Continuation }?.let { row ->
            row.activeContinuationAfter(modelWindow.checkpoint?.position)?.let { activeCursor ->
                IndexedContinuation(row.commitIndex, row.partIndex, activeCursor)
            }
        }
        val active = cursor?.cursor
        val rows = modelWindow.activeRows()
        fun freeze(continuation: IndexedContinuation<Continuation>?) = FrozenSwitchWindow(
            storage = storage,
            frontier = frontier,
            replayThrough = upper,
            through = through,
            rows = rows,
            continuation = continuation,
            settled = settled,
            prefixSource = prefixSource,
            resume = resume,
            window = modelWindow,
            resolvedPrevious = resolvedPrevious,
        )
        val frozen = freeze(cursor)
        revalidateTarget?.invoke()
        var codec = replay.prepare(source, target, frozen)
        fun plan(continuation: Continuation?) = codec.switchPlan(
            source = source,
            target = target,
            window = rows.map { it.commit } + settled,
            through = frozen.handoffThrough,
            continuation = continuation,
            continuationValidAfterSettlement = !(active is Continuation.Acp && settled.isNotEmpty()),
        )
        val windowPlan = plan(active)
        if (windowPlan.checkpoint != null && blocksReplacement) {
            return SwitchLlmResult.Rejected(
                SwitchLlmRejection.InvalidState, "An unconfirmed dispatch or active retry prevents replacing the window.",
            )
        }
        val baseInvalidThrough = maxHistoryPosition(source.privateInvalidThrough, target.privateInvalidThrough)
        val bindingCompatible = isPrivateBindingCompatible(source, target, resolvedPrevious)
        val windowHasUnmaskedPrivate = modelWindow.hasUnmaskedPrivateContent(baseInvalidThrough)

        fun buildBatch(selected: SwitchWindowPlan): Pair<KodexAgentSettings, List<AgentCommit>> {
            val planCommits = selected.buildCommits(target, active, resume)
            val compacted = planCommits.any { it is CompactionPoint }
            val writtenCheckpoint = selected.checkpoint
            val effectiveInvalidThrough = when {
                bindingCompatible -> baseInvalidThrough
                writtenCheckpoint != null && writtenCheckpoint.containsPrivateContent() ->
                    throw SwitchTargetUnsupportedException(
                        "Cross-binding switch checkpoint cannot carry private content.",
                    )
                !windowHasUnmaskedPrivate -> baseInvalidThrough
                else ->
                    maxHistoryPosition(
                        baseInvalidThrough,
                        maxHistoryPosition(frozen.handoffThrough, selected.boundary),
                    )
            }
            val nextBase = if (compacted) target.nextContextWindow() else target
            val next = if (nextBase.privateInvalidThrough != effectiveInvalidThrough) {
                nextBase.copy(privateInvalidThrough = effectiveInvalidThrough)
            } else {
                nextBase
            }
            val batch = buildList<AgentCommit> {
                if (frozenPending.isNotEmpty()) {
                    add(Snapshot.PendingTools(emptyList()))
                    addAll(settled)
                }
                add(next)
                addAll(planCommits.drop(1))
            }
            return next to batch
        }

        val (next, commits) = buildBatch(windowPlan)

        suspend fun beforeWrite() {
            codec.revalidate()
            revalidateTarget?.invoke()
            host.requireActiveTurn()
            val actual = host.currentFrontier()
            if (actual.revertClock != revertClock) throw RevertClockMismatchException(revertClock, actual.revertClock)
            if (actual != frontier) throw MainTrackFrontierMismatchException(frontier.turnClock, index, actual)
            currentCoroutineContext().ensureActive()
        }

        suspend fun commit(
            selected: SwitchWindowPlan,
            batch: List<AgentCommit>,
            report: (AcpConfigCommit) -> Unit,
        ): SwitchLlmResult.Applied {
            val compacted = batch.any { it is CompactionPoint }
            val continuationReused = selected.reusesContinuation
            report(AcpConfigCommit.NotCommitted)
            beforeWrite()
            return withContext(NonCancellable) {
                report(AcpConfigCommit.Unknown)
                val written = try {
                    host.commit(frontier, batch, replayThrough = upper, expectedPending = frozenPending)
                } catch (failure: Throwable) {
                    if (failure is MainTrackFrontierMismatchException || failure is RevertClockMismatchException ||
                        failure is PendingRecordMismatchException
                    ) {
                        if (!failure.isProviderWriteOwnershipLost()) report(AcpConfigCommit.NotCommitted)
                        throw failure
                    }
                    // Only reconcile this exact append. Never infer a prior command's
                    // result from current settings or reconstruct it on redelivery.
                    val confirmed = try {
                        val indexAfter = upper + 1L
                        val actual = storage.currentMainTrackFrontier()
                        if (actual == frontier.copy(mainTrackIndex = indexAfter)) {
                            val group = storage.getCommitsIn(indexAfter..indexAfter, expectedRevertClock = revertClock)
                            indexAfter.takeIf {
                                group.indices.all { i -> group[i].partIndex == i } &&
                                    storage.matchesSwitchGroup(upper, revertClock, active, batch, group.map { row -> row.commit })
                            }
                        } else null
                    } catch (readFailure: Throwable) {
                        if (readFailure !is Exception || readFailure.isProviderWriteOwnershipLost()) throw readFailure
                        if (readFailure !== failure) failure.addSuppressed(readFailure)
                        null
                    }
                    if (confirmed != null) report(AcpConfigCommit.Committed)
                    if (failure.isProviderWriteOwnershipLost() || failure !is Exception) throw failure
                    if (confirmed == null) throw RecoverableTurnInterruptionException(
                        "Execution switch $commandId has no confirmed receipt; retaining the command.", failure,
                    )
                    host.requireActiveTurn()
                    confirmed
                }
                report(AcpConfigCommit.Committed)
                SwitchLlmResult.Applied(written, compacted, continuationReused)
            }
        }

        if (this !is AcpLlmProvider) return commit(windowPlan, commits) {}
        var enteredCommit = false
        var beforeWriteFailed = false
        suspend fun checkedBeforeWrite() {
            try {
                beforeWrite()
            } catch (failure: Throwable) {
                beforeWriteFailed = true
                throw failure
            }
        }
        try {
            withReconfiguredOptions(source, next, active, windowPlan.reusesContinuation, ::checkedBeforeWrite) { report ->
                enteredCommit = true
                commit(windowPlan, commits, report)
            }
        } catch (failure: Exception) {
            if (enteredCommit || beforeWriteFailed || failure is CancellationException ||
                failure.isProviderWriteOwnershipLost() ||
                failure is MainTrackFrontierMismatchException ||
                failure is RevertClockMismatchException ||
                failure is PendingRecordMismatchException ||
                failure is ProviderUnavailableException ||
                failure is SwitchTargetUnsupportedException
            ) throw failure
            if (blocksReplacement) {
                return SwitchLlmResult.Rejected(SwitchLlmRejection.InvalidState, "Cannot abandon an unconfirmed ACP dispatch.")
            }
            // Recheck cold-start fit without the failed live cursor. Still invalidate
            // the original cursor in the same group as the verified replacement.
            codec = replay.prepare(source, target, freeze(null))
            val fallbackPlan = plan(null)
            check(!fallbackPlan.reusesContinuation)
            val (_, fallbackCommits) = buildBatch(fallbackPlan)
            commit(fallbackPlan, fallbackCommits) {}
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
