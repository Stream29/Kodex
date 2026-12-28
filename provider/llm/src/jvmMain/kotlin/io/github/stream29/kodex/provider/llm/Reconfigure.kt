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
import io.github.stream29.kodex.agentstorage.contract.ext.latestActiveContinuationWithIndex
import io.github.stream29.kodex.agentstorage.contract.ext.matchesSwitchGroup
import io.github.stream29.kodex.agentstorage.contract.ext.modelWindowAt
import io.github.stream29.kodex.agentturn.contract.SwitchDecision
import io.github.stream29.kodex.agentturn.contract.SwitchDecisionStatus
import io.github.stream29.kodex.agentturn.contract.asEvidence
import io.github.stream29.kodex.provider.llm.acp.AcpConfigCommit
import io.github.stream29.kodex.provider.llm.acp.AcpLlmProvider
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

private fun privateBindingCompatible(
    source: KodexAgentSettings,
    target: KodexAgentSettings,
): Boolean {
    val sourceConfig = ((source.runner as? AgentRunnerSettings.Responses)?.providerConfig as? Recorded.Current)?.value
    val targetConfig = ((target.runner as? AgentRunnerSettings.Responses)?.providerConfig as? Recorded.Current)?.value
    return sourceConfig is LlmConfig.Codex &&
        targetConfig is LlmConfig.Codex &&
        sourceConfig.providerId == targetConfig.providerId &&
        sourceConfig.model == targetConfig.model &&
        source.cwd == target.cwd
}

private fun AgentCommit.containsPrivateContent(): Boolean = when (this) {
    is CompactionPoint.Native -> true
    is CompactionPoint.Pruned -> items.any { it.containsPrivateContent() }
    is CompactionPoint.Repaired -> items.any { it.containsPrivateContent() }
    is StableReasoning -> !item.encryptedContent.isNullOrEmpty()
    else -> false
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
    writeNewFormat: Boolean = false,
    decision: SwitchDecision? = null,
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
    if (decision != null) {
        require(storage.agentId == decision.agentId) {
            "SwitchDecision.agentId (${decision.agentId.value}) does not match storage agentId (${storage.agentId?.value})."
        }
        require(decision.revertClock == revertClock) {
            "SwitchDecision.revertClock (${decision.revertClock.value}) does not match frontier (${revertClock.value})."
        }
        require(decision.commandId == commandId) {
            "SwitchDecision.commandId (${decision.commandId}) does not match commandId ($commandId)."
        }
        require(decision.status == SwitchDecisionStatus.Applied) {
            "SwitchDecision.status must be Applied when changing settings, got ${decision.status}."
        }
    }
    return try {
        host.requireActiveTurn()
        val head = storage.currentHead()
        if (head.revertClock != revertClock) throw RevertClockMismatchException(revertClock, head.revertClock)
        val upper = head.headIndex
        if (upper < index || storage.getStateAndPendingAt(revertClock, index).pending != frozenPending) {
            return SwitchLlmResult.Rejected(SwitchLlmRejection.FrontierChanged, "Execution position changed before switch.")
        }
        if (decision != null) {
            val effectiveSettingsIndex = if (index > 0L) {
                storage.getLastCommitsIn(1L..index, setOf(CommitType.SnapshotLlmSettings), 1, revertClock)
                    .lastOrNull()?.commitIndex
            } else {
                null
            }
            require(effectiveSettingsIndex == decision.settingsIndex) {
                "SwitchDecision.settingsIndex (${decision.settingsIndex}) does not match effective settings index ($effectiveSettingsIndex)."
            }
        }
        val modelWindow = storage.modelWindowAt(TimelineHead(revertClock, upper), SwitchWindowTypes)
        val sampling = modelWindow.samplingEvidence()
        val through = modelWindow.suffix.lastOrNull()?.position
            ?: checkNotNull(modelWindow.checkpoint) { "Missing commits at upper bound $upper." }.position
        val cursor = modelWindow.suffix.lastOrNull { it.commit is Continuation }?.let { row ->
            row.activeContinuationAfter(modelWindow.checkpoint?.position)?.let { activeCursor ->
                IndexedContinuation(row.commitIndex, row.partIndex, activeCursor)
            }
        }
        val active = cursor?.cursor
        val rows = modelWindow.activeRows()
        val frozen = FrozenSwitchWindow(
            storage = storage,
            frontier = frontier,
            replayThrough = upper,
            through = through,
            rows = rows,
            continuation = cursor,
            settled = settled,
            prefixSource = prefixSource,
            resume = resume,
            window = modelWindow,
        )
        revalidateTarget?.invoke()
        val codec = replay.prepare(source, target, frozen)
        val rawWindowPlan = codec.switchPlan(
            source = source,
            target = target,
            window = rows.map { it.commit } + settled,
            through = frozen.handoffThrough,
            continuation = active,
            continuationValidAfterSettlement = !(active is Continuation.Acp && settled.isNotEmpty()),
        )
        val windowPlan = if (rawWindowPlan.checkpoint != null && sampling.blocksCompaction) {
            rawWindowPlan.copy(
                checkpoint = null,
                progressEvidence = SwitchProgressEvidence.Blocked(
                    "Unconfirmed dispatch or active retry budget blocks checkpoint replacement.",
                ),
            )
        } else {
            rawWindowPlan
        }
        val baseInvalidThrough = maxHistoryPosition(source.privateInvalidThrough, target.privateInvalidThrough)
        val bindingCompatible = privateBindingCompatible(source, target)
        val windowHasUnmaskedPrivate = modelWindow.hasUnmaskedPrivateContent(baseInvalidThrough)

        fun buildBatch(selected: SwitchWindowPlan): Pair<KodexAgentSettings, List<AgentCommit>> {
            val planCommits = selected.buildCommits(target, active, resume)
            val compacted = planCommits.any { it is CompactionPoint }
            val writtenCheckpoint = selected.checkpoint.takeIf { selected.mode == SwitchWindowMode.ReplaceWindow }
            val effectiveInvalidThrough = when {
                bindingCompatible -> baseInvalidThrough
                writtenCheckpoint != null && writtenCheckpoint.containsPrivateContent() ->
                    throw SwitchTargetUnsupportedException(
                        "Cross-binding switch checkpoint cannot carry private content.",
                    )
                writtenCheckpoint != null ->
                    if (writeNewFormat && windowHasUnmaskedPrivate) {
                        maxHistoryPosition(
                            baseInvalidThrough,
                            maxHistoryPosition(frozen.handoffThrough, selected.boundary),
                        )
                    } else {
                        baseInvalidThrough
                    }
                !windowHasUnmaskedPrivate -> baseInvalidThrough
                writeNewFormat ->
                    maxHistoryPosition(
                        baseInvalidThrough,
                        maxHistoryPosition(frozen.handoffThrough, selected.boundary),
                    )
                else -> throw SwitchTargetUnsupportedException(
                    "Cross-binding switch has unmasked private content while new-format privateInvalidThrough writes are disabled.",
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
                if (decision != null) {
                    add(decision.copy(blocked = selected.progressEvidence is SwitchProgressEvidence.Blocked).asEvidence())
                }
                addAll(planCommits.drop(1))
            }
            return next to batch
        }

        val (next, commits) = buildBatch(windowPlan)

        suspend fun beforeWrite() {
            revalidateTarget?.invoke()
            codec.revalidate()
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
            val continuationReused = selected.mode == SwitchWindowMode.ReuseContinuation
            report(AcpConfigCommit.NotCommitted)
            beforeWrite()
            return withContext(NonCancellable) {
                report(AcpConfigCommit.Unknown)
                val written = try {
                    host.commit(frontier, batch, replayThrough = upper, expectedPending = frozenPending.takeIf { it.isNotEmpty() })
                } catch (failure: Throwable) {
                    if (failure is MainTrackFrontierMismatchException || failure is RevertClockMismatchException ||
                        failure is PendingRecordMismatchException
                    ) {
                        if (!failure.isProviderWriteOwnershipLost()) report(AcpConfigCommit.NotCommitted)
                        throw failure
                    }
                    val receipt = try {
                        storage.switchReceipt(commandId, frontier, upper, batch)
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
            withReconfiguredOptions(source, next, active, windowPlan.mode == SwitchWindowMode.ReuseContinuation, ::checkedBeforeWrite) { report ->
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
            // Live bridge reconciliation failed before writing: retire reuse and commit cold-start invalidation.
            val fallbackPlan = windowPlan.withInvalidatedContinuation(frozen.handoffThrough)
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
    if (group.indices.any { group[it].commitIndex != index || group[it].partIndex != it }) return null
    val before = index - 1
    val cursor = latestActiveContinuationWithIndex(frontier.revertClock.value, before)?.cursor
    if (!matchesSwitchGroup(before, frontier.revertClock, cursor, commits, group.map { it.commit })) return null
    val actual = currentMainTrackFrontier()
    return index.takeIf { actual == frontier.copy(mainTrackIndex = index) }
}
