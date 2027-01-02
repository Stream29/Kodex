package io.github.stream29.kodex.agentruntime.impl

import io.github.oshai.kotlinlogging.KotlinLogging
import io.github.stream29.kodex.agentstate.contract.*
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.*
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.*
import io.github.stream29.kodex.agentstorage.contract.*
import io.github.stream29.kodex.agentstorage.contract.ext.modelWindowAt
import io.github.stream29.kodex.agentturn.contract.*
import io.github.stream29.kodex.openai.*
import io.github.stream29.kodex.provider.llm.*
import io.github.stream29.kodex.tool.awaitevent.AwaitEventTools
import kotlinx.coroutines.*

private val samplingLogger = KotlinLogging.logger {}

/** Unified suffix commit types covering Responses, Gemini, and ACP window projections. */
internal val SamplingModelWindowTypes: Set<CommitType> = CommitType.entries.toSet() - CommitType.CompactionPoint

/** Raised when a driver returns a malformed, unadvertised, forced-success, or semantically empty [SampleGroup]. */
internal class InvalidSampleGroupException(message: String, cause: Throwable? = null) : IllegalStateException(message, cause)

/** Narrow per-Agent state, ownership, binding, prefix, and protected-write port for [LlmSamplingLayer]. */
internal interface SamplingStateAccess {
    val storage: MutableKodexAgentStorage
    val prefix: AgentContextPrefixSource
    fun createWorkspacePrefix(): AgentContextPrefixSource = prefix
    suspend fun readPosition(): DurablePosition = storage.readDurablePosition()
    suspend fun verifyOwnership(): TurnLeaseId
    suspend fun verifyBinding(position: DurablePosition, settings: KodexAgentSettings): Boolean
    suspend fun isPreempted(): Boolean
    suspend fun <T> withProtectedWrite(block: suspend () -> T): T = block()
    suspend fun onCommitted(write: ExecutionWrite, commitIndex: Long) {}
}

/** Single-attempt preview stream handle; sealed strictly after durable commit confirmation. */
internal interface SamplingPreviewSession {
    val sink: ProviderStreamSink
    suspend fun sealCommitted(commitIndex: Long, sealedThrough: Long, shouldSeal: Boolean)
    suspend fun close(primaryFailure: Throwable?)
}
internal fun interface SamplingPreviewScope {
    suspend fun open(boundary: ExecutionBoundary, leaseId: TurnLeaseId): SamplingPreviewSession
}
internal object NoopSamplingPreviewScope : SamplingPreviewScope, SamplingPreviewSession {
    override val sink: ProviderStreamSink = ProviderStreamSink {}
    override suspend fun open(boundary: ExecutionBoundary, leaseId: TurnLeaseId): SamplingPreviewSession = this
    override suspend fun sealCommitted(commitIndex: Long, sealedThrough: Long, shouldSeal: Boolean) = Unit
    override suspend fun close(primaryFailure: Throwable?) = Unit
}

/** Extracts callable plain local tool names from the visible tool specs advertised to [LlmTurn]. */
internal fun advertisedLocalToolNames(specs: List<ToolSpec>): Set<String> = specs.mapNotNullTo(LinkedHashSet()) {
    when (it) { is ResponsesApiTool -> it.name; is FreeformTool -> it.name; is ResponsesApiNamespace -> null }
}

/** RL33 §2/§6 single-attempt sampling, validation, commit, and lost-response reconciliation layer inside [RetryLayer]. */
internal class LlmSamplingLayer(
    private val state: SamplingStateAccess,
    private val turn: LlmTurn,
    private val advertisedToolNames: Set<String>,
    private val previewScope: SamplingPreviewScope = NoopSamplingPreviewScope,
    private val windowTypes: Set<CommitType> = SamplingModelWindowTypes,
) : RuntimeLayer {
    override suspend fun resume() {
        currentCoroutineContext().ensureActive()
        val leaseId = state.verifyOwnership()
        val position = state.readPosition()
        if (!position.isSamplingEligible()) return
        val settings = position.settings ?: return
        val head = position.boundary.head ?: return
        if (!state.verifyBinding(position, settings) || state.isPreempted()) return

        val window = state.storage.modelWindowAt(position.boundary.through, windowTypes, throughPartIndex = head.partIndex)
        val inputCursor = (settings.runner as? AgentRunnerSettings.Acp)?.let { acp ->
            state.storage.readAcpCursor(position.boundary)?.takeIf {
                it.cwd == settings.cwd && it.clientConfigId == acp.providerConfig.value.clientConfigId && it.through <= head
            }
        }
        currentCoroutineContext().ensureActive()
        if (state.verifyOwnership() != leaseId) throw TurnInvalidException("Turn lease changed during sampling attempt.")
        if (state.storage.executionBoundary() != position.boundary) throw PositionChanged()
        if (state.isPreempted()) return

        val input = ModelInput(position.boundary, settings, window, state.prefix, state.createWorkspacePrefix(), inputCursor)
        val previewSession = previewScope.open(position.boundary, leaseId)
        var primaryFailure: Throwable? = null
        try {
            var previewExposed = false
            val sink = ProviderStreamSink { event -> if (event.exposesVisiblePreview()) previewExposed = true; previewSession.sink.emit(event) }
            val group = sampleOnceChecked(input, sink) { previewExposed }
            currentCoroutineContext().ensureActive()
            verifyOwnershipOrInterrupt(leaseId, primary = null)
            val (commitBoundary, commitAsks) = resolveCommitBoundaryAndAsks(position, settings)
            val write = try { validateAndBuildWrite(position, settings, commitBoundary, commitAsks, leaseId, group) } catch (invalid: InvalidSampleGroupException) {
                throw SamplingFailure(SamplingFailure.Kind.Rejected, exposed = previewExposed, retryAfterMs = null, cause = invalid)
            }
            state.withProtectedWrite { finalizeCommitted(write, commitAttempt(write, leaseId, allowLocalRetry = true), previewSession) }
        } catch (failure: Throwable) {
            primaryFailure = failure; throw failure
        } finally {
            withContext(NonCancellable) { closePreviewSession(previewSession, primaryFailure) }
        }
    }

    private suspend fun sampleOnceChecked(input: ModelInput, sink: ProviderStreamSink, isExposed: () -> Boolean): SampleGroup = try {
        turn.sampleOnce(input, sink)
    } catch (failure: SamplingFailure) {
        currentCoroutineContext().ensureActive()
        failure.cause?.takeIf(Throwable::isSamplingNonTerminalEscape)?.let { throw it }
        if (isExposed() && !failure.exposed) throw SamplingFailure(failure.kind, true, failure.retryAfterMs, failure)
        throw failure
    }

    private suspend fun resolveCommitBoundaryAndAsks(position: DurablePosition, settings: KodexAgentSettings): Pair<ExecutionBoundary, List<AskUserEntry>> {
        if (settings.runner !is AgentRunnerSettings.Acp) return position.boundary to position.asks
        val current = try { state.storage.executionBoundary() } catch (t: Throwable) {
            if (t is CancellationException || t !is Exception || t.isSamplingNonTerminalEscape()) throw t
            throw RecoverableTurnInterruptionException("Failed to verify post-sample boundary for ACP commit.", t)
        }
        if (current == position.boundary) return position.boundary to position.asks
        val expected = position.boundary
        if (current.frontier.revertClock != expected.frontier.revertClock) throw RevertClockMismatchException(expected.frontier.revertClock, current.frontier.revertClock)
        if (current.status != TurnStatus.Open || current.frontier.turnClock != expected.frontier.turnClock) {
            val stopped = current.status != TurnStatus.Open && current.frontier.turnClock == expected.frontier.turnClock
            throw MainTrackFrontierMismatchException(expected.frontier.turnClock, expected.frontier.mainTrackIndex, current.frontier, stopped = stopped)
        }
        val prevHead = expected.head ?: throw PositionChanged()
        val curHead = current.head ?: throw PositionChanged()
        if (current.frontier != expected.frontier || current.pending != expected.pending || curHead <= prevHead) throw PositionChanged()
        val nonAskTypes = CommitType.entries.toSet() - CommitType.SnapshotAskUser
        return try {
            if (state.storage.readCommitParts(current.through, nonAskTypes, prevHead, curHead.partIndex, limit = 1).isNotEmpty()) throw PositionChanged()
            val asks = (state.storage.getLastCommitsIn(1L..current.through.headIndex, setOf(CommitType.SnapshotAskUser), 1, current.frontier.revertClock)
                .lastOrNull()?.commit as? Snapshot.AskUser)?.entries.orEmpty()
            current to asks
        } catch (t: Throwable) {
            if (t is CancellationException || t !is Exception || t.isSamplingNonTerminalEscape()) throw t
            throw RecoverableTurnInterruptionException("Failed to verify post-sample ACP ask state.", t)
        }
    }

    private fun validateAndBuildWrite(
        position: DurablePosition, settings: KodexAgentSettings, commitBoundary: ExecutionBoundary,
        commitAsks: List<AskUserEntry>, leaseId: TurnLeaseId, group: SampleGroup,
    ): ExecutionWrite {
        validateToolDrafts(settings.runner, group.tools, advertisedToolNames)
        val plannedIndex = (commitBoundary.head?.commitIndex ?: 0L) + 1L
        var hasSemantic = false; var hasSuccess = false; var hasFinal = false; var settingsPatch: KodexAgentSettings? = null
        for (commit in group.parts) when (commit) {
            is AssistantMessage.Final -> {
                if (group.tools.isNotEmpty() || hasFinal || commit.alertKind != null || !commit.content.hasReadableContent()) {
                    reject("Invalid AssistantMessage.Final in SampleGroup.")
                }
                hasFinal = true; hasSemantic = true
            }
            is AssistantMessage.Commentary -> if (commit.alertKind == null && commit.content.hasReadableContent()) hasSemantic = true
            is Completed.Success -> { if (group.tools.isNotEmpty()) reject("Completed.Success cannot accompany tool drafts."); hasSuccess = true }
            is StableReasoning -> if (commit.item.hasReasoningContent()) hasSemantic = true
            is StableWebSearchCall, is StableImageGenerationCall, is StableServerToolSearch -> {
                if (settings.runner !is AgentRunnerSettings.Responses) reject("Hosted tool emitted by non-Responses runner."); hasSemantic = true
            }
            is StableAcpToolCall -> { if (settings.runner !is AgentRunnerSettings.Acp) reject("ACP tool emitted by non-ACP runner."); hasSemantic = true }
            is StableGeminiModelSteps -> {
                if (settings.runner !is AgentRunnerSettings.Gemini || commit.scope.isBlank() || commit.steps.isEmpty()) reject("Invalid Gemini steps.")
                hasSemantic = true
            }
            is LlmRequestMeta.Response, is LlmRequestMeta.Usage -> Unit
            is StableResponsesObservation -> if (settings.runner is AgentRunnerSettings.Acp) reject("Responses observation emitted by ACP runner.")
            is Continuation.Gemini, is Continuation.Invalid -> if (settings.runner !is AgentRunnerSettings.Gemini) reject("Continuation emitted by non-Gemini runner.")
            is KodexAgentSettings -> { validateAcpSettingsPatch(settings, commit); settingsPatch = commit }
            else -> reject("Disallowed commit type in SampleGroup: ${commit.commitType.wireName}.")
        }
        if (hasFinal && !hasSuccess && group.parts.executionPositionInGroup { it.commitType } !is AssistantMessage.Final) {
            reject("AssistantMessage.Final must close the sample group when Completed.Success is absent.")
        }
        val acpHandover = validateAcpHandoverPause(position, settings, settingsPatch, group, commitAsks, plannedIndex, hasSuccess, hasFinal)
        if (!hasSemantic && !acpHandover && group.tools.isEmpty()) reject("SampleGroup produced no semantic output.")
        if (group.tools.isEmpty() && !acpHandover && group.parts.none { it.commitType in CommitType.StateHistoryCommitTypes }) {
            reject("SampleGroup does not advance durable execution state.")
        }
        val (finalCommits, pendingDrafts) = if (group.parts.isNotEmpty()) {
            group.parts to group.tools.takeIf { it.isNotEmpty() }
        } else {
            if (group.tools.any { it !is PendingToolDraft.Ready }) reject("Unanchored await drafts require a companion commit in SampleGroup.parts.")
            listOf(Snapshot.PendingTools(group.tools.map { (it as PendingToolDraft.Ready).record })) to null
        }
        try { validateCommitBatch(finalCommits) { commitBoundary.pending.items } } catch (invalid: IllegalArgumentException) {
            throw InvalidSampleGroupException("SampleGroup failed batch validation: ${invalid.message}", invalid)
        }
        return ExecutionWrite(
            commitBoundary, leaseId.value, finalCommits, emptyMap(), pendingDrafts,
            buildAcpCursorChange(settings, commitBoundary, group.installCursor, acpHandover),
        )
    }

    private suspend fun commitAttempt(write: ExecutionWrite, leaseId: TurnLeaseId, allowLocalRetry: Boolean): Long {
        currentCoroutineContext().ensureActive()
        verifyOwnershipOrInterrupt(leaseId, primary = null)
        var unknownFailure: Exception? = null
        val committedIndex = try { state.storage.commitExecutionIfAt(write) } catch (t: Throwable) {
            if (t is CancellationException || t !is Exception || t.isDefiniteCommitRejection()) throw t
            unknownFailure = t; null
        }
        if (committedIndex != null) {
            check(committedIndex > 0L) { "Storage returned non-positive commitIndex: $committedIndex." }
            return committedIndex
        }
        val failure = checkNotNull(unknownFailure)
        val turnClock = write.expected.frontier.turnClock.value
        val checked = try { state.storage.reconcileExecution(write) } catch (reconcileFailure: Throwable) {
            if (reconcileFailure is CancellationException || reconcileFailure !is Exception || reconcileFailure.isSamplingNonTerminalEscape()) throw reconcileFailure
            failure.addSuppressed(reconcileFailure); verifyOwnershipOrInterrupt(leaseId, failure)
            throw RecoverableTurnInterruptionException("Failed to reconcile unknown sampling commit for turn $turnClock.", failure)
        }
        verifyOwnershipOrInterrupt(leaseId, failure)
        return when (checked) {
            is ExecutionWriteResult.Written -> checked.commitIndex
            ExecutionWriteResult.NotWritten -> if (allowLocalRetry) commitAttempt(write, leaseId, allowLocalRetry = false)
                else throw RecoverableTurnInterruptionException("Local sampling commit retry unconfirmed for turn $turnClock.", failure)
            ExecutionWriteResult.Unknown -> throw RecoverableTurnInterruptionException("Sampling commit outcome remained unknown for turn $turnClock.", failure)
        }
    }

    private suspend fun finalizeCommitted(write: ExecutionWrite, commitIndex: Long, previewSession: SamplingPreviewSession) {
        val sealable = !write.pendingDrafts.isNullOrEmpty() || write.commits.any { it.commitType !in CommitType.NonMainTrackCommitTypes }
        val shouldSeal = sealable && commitIndex > write.expected.frontier.mainTrackIndex
        withContext(NonCancellable) {
            runPostCommit("seal preview stream", commitIndex) { previewSession.sealCommitted(commitIndex, commitIndex, shouldSeal) }
            runPostCommit("notify post-commit", commitIndex) { state.onCommitted(write, commitIndex) }
        }
    }
    private suspend fun runPostCommit(action: String, commitIndex: Long, block: suspend () -> Unit) {
        try { block() } catch (t: Throwable) {
            if (t is CancellationException || t !is Exception || t.isSamplingNonTerminalEscape()) throw t
            samplingLogger.warn(t) { "Failed to $action after confirmed commit $commitIndex." }
        }
    }
    private suspend fun closePreviewSession(session: SamplingPreviewSession, primary: Throwable?) {
        try { session.close(primary) } catch (cleanup: Throwable) {
            if (primary != null) { if (primary !== cleanup) primary.addSuppressed(cleanup) }
            else if (cleanup is CancellationException || cleanup !is Exception || cleanup.isSamplingNonTerminalEscape()) throw cleanup
            else samplingLogger.warn(cleanup) { "Failed to close sampling preview session after commit." }
        }
    }
    private suspend fun verifyOwnershipOrInterrupt(expected: TurnLeaseId, primary: Exception?) {
        try { if (state.verifyOwnership() != expected) throw TurnInvalidException("Turn lease changed during sampling attempt.") } catch (t: Throwable) {
            if (t is CancellationException || t !is Exception || t.isSamplingNonTerminalEscape()) throw t
            if (primary != null) primary.addSuppressed(t)
            throw RecoverableTurnInterruptionException("Failed to verify turn ownership during sampling commit.", primary ?: t)
        }
    }
}

private fun validateToolDrafts(runner: AgentRunnerSettings, tools: List<PendingToolDraft>, advertised: Set<String>) {
    if (tools.isEmpty()) return
    if (runner is AgentRunnerSettings.Acp) reject("ACP sampling cannot emit local pending tool drafts.")
    val seen = HashSet<String>(tools.size)
    for (draft in tools) {
        if (draft.callId.isBlank() || !seen.add(draft.callId)) reject("Invalid or duplicate tool draft callId '${draft.callId}'.")
        when (draft) {
            is PendingToolDraft.Await -> if (AwaitEventTools.Name !in advertised) reject("Unadvertised await_event tool draft.")
            is PendingToolDraft.Ready -> {
                val r = draft.record
                if (r is PendingAwaitRecord) reject("Pre-anchored or runtime await record is forbidden in SampleGroup.tools.")
                if (r is PendingInvalidToolCall) continue
                if (r is PendingSpawnTerminal && (r.terminalId != null || r.dispatchTicket != null || r.startedAt != null)) reject("Pre-bound spawn_script draft is forbidden.")
                if (r is PendingPatch && r.dispatchState != PatchDispatchState.NotDispatched) reject("PendingPatch draft must start in NotDispatched state.")
                if (r.toolNamespace != null || r.toolName == null || r.toolName !in advertised) reject("Unadvertised local tool draft: ${r.toolName}.")
            }
        }
    }
}
private fun validateAcpSettingsPatch(baseline: KodexAgentSettings, candidate: KodexAgentSettings) {
    val base = baseline.runner as? AgentRunnerSettings.Acp ?: reject("Non-ACP sampling cannot emit Snapshot.LlmSettings.")
    val next = candidate.runner as? AgentRunnerSettings.Acp ?: reject("ACP sampling cannot change runner kind.")
    val normalized = candidate.copy(runner = next.copy(lastKnownConfigOptions = base.lastKnownConfigOptions, frozenDefaultModel = base.frozenDefaultModel), pausedThrough = baseline.pausedThrough)
    if (normalized != baseline) reject("ACP sampling settings commit altered immutable execution binding.")
}
private fun validateAcpHandoverPause(
    position: DurablePosition, settings: KodexAgentSettings, patch: KodexAgentSettings?,
    group: SampleGroup, commitAsks: List<AskUserEntry>, plannedIndex: Long, hasSuccess: Boolean, hasFinal: Boolean,
): Boolean {
    if (patch == null || patch.pausedThrough == settings.pausedThrough) return false
    val pausedThrough = patch.pausedThrough ?: reject("Sampling cannot clear pausedThrough.")
    val cursor = group.installCursor ?: reject("ACP handover pause requires installCursor.")
    if (hasSuccess || hasFinal || group.tools.isNotEmpty()) reject("ACP handover pause cannot combine with completion or tool drafts.")
    val minIndex = if (group.parts.any { it.commitType in CommitType.StateHistoryCommitTypes }) plannedIndex else (position.execution.stateCommit?.commitIndex ?: plannedIndex)
    if (pausedThrough !in minIndex..plannedIndex) reject("ACP handover pausedThrough=$pausedThrough outside $minIndex..$plannedIndex.")
    if (commitAsks.none { it.isPendingAcpNativeFor(cursor.externalSessionId) }) reject("ACP handover pause requires a pending native ask.")
    return true
}
private fun buildAcpCursorChange(settings: KodexAgentSettings, boundary: ExecutionBoundary, cursor: AcpSessionCursor?, acpHandover: Boolean): AcpCursorChange? =
    when (val runner = settings.runner) {
        is AgentRunnerSettings.Acp -> {
            if (cursor != null) {
                val maxThrough = boundary.head ?: reject("Cannot install ACP cursor on empty history.")
                if (cursor.cwd != settings.cwd || cursor.clientConfigId != runner.providerConfig.value.clientConfigId || cursor.through > maxThrough) {
                    reject("ACP installCursor does not match current settings binding or head.")
                }
            }
            val effect = if (cursor == null || acpHandover) AcpNativeAskBatchEffect.None else AcpNativeAskBatchEffect.Withdraw(cursor.externalSessionId)
            AcpCursorChange(expected = null, replacement = cursor, questions = effect)
        }
        else -> if (cursor != null) reject("Non-ACP runner cannot install an ACP session cursor.") else null
    }
private fun reject(message: String): Nothing = throw InvalidSampleGroupException(message)
private fun DurablePosition.isSamplingEligible(): Boolean =
    boundary.status == TurnStatus.Open && boundary.head != null && settings != null && !paused &&
        execution.state.canRequestLlm && execution.pending.isEmpty() && boundary.pending.items.isEmpty()
private fun List<ContentItem>.hasReadableContent(): Boolean = any {
    when (it) { is ContentItem.InputText -> it.text.isNotBlank(); is ContentItem.OutputText -> it.text.isNotBlank(); is ContentItem.InputImage -> it.imageUrl.isNotBlank() }
}
private fun ResponseItem.Reasoning.hasReasoningContent(): Boolean = !encryptedContent.isNullOrBlank() ||
    summary.any { (it as? ReasoningItemReasoningSummary.SummaryText)?.text?.isNotBlank() == true } ||
    content.orEmpty().any { when (it) { is ReasoningItemContent.ReasoningText -> it.text.isNotBlank(); is ReasoningItemContent.Text -> it.text.isNotBlank() } }
private fun AgentStreamEvent.exposesVisiblePreview(): Boolean = when (this) {
    is AgentStreamEvent.MessageStarted, is AgentStreamEvent.AgentMessageStarted, is AgentStreamEvent.ReasoningStarted, is AgentStreamEvent.ToolCallStarted -> true
    is AgentStreamEvent.TextDelta -> delta.isNotEmpty(); is AgentStreamEvent.TextReplace -> text.isNotEmpty()
    is AgentStreamEvent.ReasoningDelta -> delta.isNotEmpty(); is AgentStreamEvent.ReasoningReplace -> text.isNotEmpty()
    is AgentStreamEvent.ToolInputDelta -> delta.isNotEmpty()
    is AgentStreamEvent.ToolStatusChanged, is AgentStreamEvent.UnknownItem, is AgentStreamEvent.ItemEnded, AgentStreamEvent.PartEnded -> false
}
private fun Throwable.isSamplingNonTerminalEscape(): Boolean = this is CancellationException || containsStorageHandoff() || this is RecoverableTurnInterruptionException ||
    this is TurnInvalidException || this is TurnCancellingException || this is TurnAgentDeletedException ||
    this is RevertClockMismatchException || this is MainTrackFrontierMismatchException || this is PositionChanged ||
    this is TurnErrorAlreadyCommittedException || this is AgentWriteDenied || this is RejectedControl ||
    this is RetryTerminalFailureException || isProviderWriteOwnershipLost()
private fun Throwable.isDefiniteCommitRejection(): Boolean =
    isSamplingNonTerminalEscape() || this is DuplicateSourceEventException || this is AcpNativeAskFenceMismatchException || this is IllegalArgumentException
