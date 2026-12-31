package io.github.stream29.kodex.provider.llm.acp

import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.AskId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCommit
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCwd
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AssistantMessage
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.CommitType
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.CompactionDelivery
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.CompactionGroup
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.CompactionPoint
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.CompactionRole
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.Completed
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.Continuation
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.HistoryPosition
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.IndexEvent
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.IndexedAgentCommit
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.KodexAgentSettings
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.LlmRequestMeta
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.Resume
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.ResumeReason
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.Snapshot
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableGeminiModelSteps
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableReasoning
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableResponsesObservation
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableRetry
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableScriptRunExitedEvent
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.Work
import io.github.stream29.kodex.agentstorage.contract.CommitGroupPart
import io.github.stream29.kodex.agentstorage.contract.DispatchFact
import io.github.stream29.kodex.agentstorage.contract.DispatchFactKind
import io.github.stream29.kodex.agentstorage.contract.DispatchFactRow
import io.github.stream29.kodex.agentstorage.contract.KodexAgentStorage
import io.github.stream29.kodex.agentstorage.contract.RevertClock
import io.github.stream29.kodex.agentstorage.contract.TimelineHead
import io.github.stream29.kodex.agentstorage.contract.ext.ModelWindow
import io.github.stream29.kodex.agentstorage.contract.getEffectivePendingCommitAt
import io.github.stream29.kodex.agentstorage.contract.isExplicitResumeSourceEventId

internal const val AcpInboundOriginBusinessIdPrefix: String = "origin:v1:"

/** Branch identity `(agentId, revertClock)` fencing ACP original-position and cursor facts. */
internal data class AcpBranchIdentity(
    val agentId: AgentId,
    val revertClock: RevertClock,
)

/** Original commit position of an active inbound `Steer` / `Work.Event` on a specific branch. */
internal data class AcpInboundOrigin(
    val agentId: AgentId,
    val revertClock: RevertClock,
    val position: HistoryPosition,
) {
    fun matchesBranch(branch: AcpBranchIdentity): Boolean =
        agentId == branch.agentId && revertClock == branch.revertClock

    fun offsetBy(slotOffset: Int): AcpInboundOrigin? {
        if (slotOffset < 0) return null
        val shiftedPart = position.partIndex.toLong() + slotOffset.toLong()
        if (shiftedPart > Int.MAX_VALUE.toLong()) return null
        return copy(position = HistoryPosition(position.commitIndex, shiftedPart.toInt()))
    }
}

/**
 * Encodes the start original position `(agentId, revertClock, commitIndex, partIndex)` into the
 * existing [CompactionGroup.businessId] field. Contiguous same-group inbound slots use
 * start + offset (`slotIndex - group.first`).
 */
internal fun encodeAcpInboundOrigin(origin: AcpInboundOrigin): String =
    "$AcpInboundOriginBusinessIdPrefix${origin.agentId.value}:${origin.revertClock.value}:" +
        "${origin.position.commitIndex}:${origin.position.partIndex}"

internal fun encodeAcpInboundOrigin(
    branch: AcpBranchIdentity,
    position: HistoryPosition,
): String = encodeAcpInboundOrigin(AcpInboundOrigin(branch.agentId, branch.revertClock, position))

/**
 * Strictly decodes an original-position [CompactionGroup.businessId]. Returns `null` for `null`,
 * legacy, non-canonical, or malformed values.
 */
internal fun decodeAcpInboundOrigin(businessId: String?): AcpInboundOrigin? {
    if (businessId == null || !businessId.startsWith(AcpInboundOriginBusinessIdPrefix)) return null
    val body = businessId.substring(AcpInboundOriginBusinessIdPrefix.length)
    val parts = body.split(':')
    if (parts.size != 4) return null
    val agentValue = parseCanonicalNonNegativeInt(parts[0]) ?: return null
    val revertValue = parseCanonicalNonNegativeLong(parts[1]) ?: return null
    val commitIndex = parseCanonicalPositiveLong(parts[2]) ?: return null
    val partIndex = parseCanonicalNonNegativeInt(parts[3]) ?: return null
    return AcpInboundOrigin(
        agentId = AgentId(agentValue),
        revertClock = RevertClock(revertValue),
        position = HistoryPosition(commitIndex, partIndex),
    )
}

private fun isCanonicalUnsignedDigits(text: String, allowZero: Boolean): Boolean {
    if (text.isEmpty()) return false
    if (text.length > 1 && text[0] == '0') return false
    if (!allowZero && text == "0") return false
    for (ch in text) {
        if (ch !in '0'..'9') return false
    }
    return true
}

private fun parseCanonicalNonNegativeInt(text: String): Int? =
    if (isCanonicalUnsignedDigits(text, allowZero = true)) text.toIntOrNull()?.takeIf { it >= 0 } else null

private fun parseCanonicalNonNegativeLong(text: String): Long? =
    if (isCanonicalUnsignedDigits(text, allowZero = true)) text.toLongOrNull()?.takeIf { it >= 0L } else null

private fun parseCanonicalPositiveLong(text: String): Long? =
    if (isCanonicalUnsignedDigits(text, allowZero = false)) text.toLongOrNull()?.takeIf { it > 0L } else null

/**
 * Resolves the original position of [slotIndex] inside [group] using contiguous start + offset.
 * Rejects non-Inbound groups, `CompactionDelivery.Unknown`, out-of-range slots, malformed IDs,
 * and branch mismatches (fork/revert invalidation).
 */
internal fun resolveCompactionGroupOrigin(
    group: CompactionGroup,
    slotIndex: Int,
    expectedBranch: AcpBranchIdentity? = null,
): AcpInboundOrigin? {
    if (group.role != CompactionRole.Inbound) return null
    if (group.status == CompactionDelivery.Unknown) return null
    if (slotIndex !in group.first until group.end) return null
    val start = decodeAcpInboundOrigin(group.businessId) ?: return null
    val resolved = start.offsetBy(slotIndex - group.first) ?: return null
    if (expectedBranch != null && !resolved.matchesBranch(expectedBranch)) return null
    return resolved
}

internal sealed interface AcpCheckpointInboundOriginStatus {
    data object CoveredByClosure : AcpCheckpointInboundOriginStatus
    data class ProvenOrigin(val origin: AcpInboundOrigin) : AcpCheckpointInboundOriginStatus
    data class ForeignBranchOrigin(val origin: AcpInboundOrigin) : AcpCheckpointInboundOriginStatus
    data object UnknownDelivery : AcpCheckpointInboundOriginStatus
    data object UnprovenLegacyOrMalformed : AcpCheckpointInboundOriginStatus
}

internal data class AcpResolvedCheckpointInboundSlot(
    val slotIndex: Int,
    val commit: AgentCommit,
    val status: AcpCheckpointInboundOriginStatus,
)

/**
 * Projects active `Steer` / `Work.Event` items stored inside a checkpoint into typed original
 * position statuses for send-time classification and codec re-cut checks.
 */
internal fun extractCheckpointInboundOrigins(
    activeItems: List<AgentCommit>,
    groups: List<CompactionGroup>,
    expectedBranch: AcpBranchIdentity,
    checkpointPosition: HistoryPosition? = null,
): List<AcpResolvedCheckpointInboundSlot> {
    if (activeItems.isEmpty()) return emptyList()
    val groupAt = arrayOfNulls<CompactionGroup>(activeItems.size)
    for (group in groups) {
        val end = minOf(group.end, activeItems.size)
        for (i in maxOf(0, group.first) until end) {
            groupAt[i] = group
        }
    }
    return buildList {
        for ((slotIndex, commit) in activeItems.withIndex()) {
            if (!commit.isAcpInboundType()) continue
            val group = groupAt[slotIndex]
            val status = when {
                group == null -> AcpCheckpointInboundOriginStatus.UnprovenLegacyOrMalformed
                group.status == CompactionDelivery.Covered -> AcpCheckpointInboundOriginStatus.CoveredByClosure
                group.status == CompactionDelivery.Unknown -> AcpCheckpointInboundOriginStatus.UnknownDelivery
                group.role != CompactionRole.Inbound -> AcpCheckpointInboundOriginStatus.UnprovenLegacyOrMalformed
                else -> {
                    val decoded = decodeAcpInboundOrigin(group.businessId)?.offsetBy(slotIndex - group.first)
                    when {
                        decoded == null -> AcpCheckpointInboundOriginStatus.UnprovenLegacyOrMalformed
                        !decoded.matchesBranch(expectedBranch) ->
                            AcpCheckpointInboundOriginStatus.ForeignBranchOrigin(decoded)
                        checkpointPosition != null && decoded.position >= checkpointPosition ->
                            AcpCheckpointInboundOriginStatus.UnprovenLegacyOrMalformed
                        else -> AcpCheckpointInboundOriginStatus.ProvenOrigin(decoded)
                    }
                }
            }
            add(AcpResolvedCheckpointInboundSlot(slotIndex, commit, status))
        }
    }
}

/** Input slot descriptor for encoding active inbound `Steer` / `Work.Event` original-position groups. */
internal data class AcpInboundOriginSlotSpec(
    val slotIndex: Int,
    val commit: AgentCommit,
    val origin: HistoryPosition?,
    val delivered: Boolean,
    val generatedGroup: Boolean,
)

/**
 * Builds disjoint [CompactionGroup] entries for active (unclosed) suffix inbound `Steer` /
 * `Work.Event` slots, encoding start `(agentId, revertClock, commitIndex, partIndex)` into
 * [CompactionGroup.businessId] and coalescing only contiguous same-group consecutive `partIndex`
 * runs so re-cuts preserve exact `start + offset` coordinates.
 */
internal fun buildInboundOriginCompactionGroups(
    slots: List<AcpInboundOriginSlotSpec>,
    branch: AcpBranchIdentity,
): List<CompactionGroup> {
    if (slots.isEmpty()) return emptyList()
    val eligible = slots.filter { slot ->
        slot.origin != null &&
            !slot.delivered &&
            !slot.generatedGroup &&
            slot.commit.isAcpInboundType()
    }
    if (eligible.isEmpty()) return emptyList()
    val result = mutableListOf<CompactionGroup>()
    var runFirstSlot = eligible[0].slotIndex
    var runLastSlot = eligible[0].slotIndex
    var runStartOrigin = checkNotNull(eligible[0].origin)
    var runLastOrigin = runStartOrigin

    fun flush() {
        result += CompactionGroup(
            first = runFirstSlot,
            end = runLastSlot + 1,
            role = CompactionRole.Inbound,
            status = CompactionDelivery.Pending,
            businessId = encodeAcpInboundOrigin(branch, runStartOrigin),
        )
    }

    for (i in 1 until eligible.size) {
        val next = eligible[i]
        val nextOrigin = checkNotNull(next.origin)
        val contiguousSlot = next.slotIndex == runLastSlot + 1
        val contiguousPart = nextOrigin.commitIndex == runLastOrigin.commitIndex &&
            nextOrigin.partIndex.toLong() == runLastOrigin.partIndex.toLong() + 1L
        if (contiguousSlot && contiguousPart) {
            runLastSlot = next.slotIndex
            runLastOrigin = nextOrigin
        } else {
            flush()
            runFirstSlot = next.slotIndex
            runLastSlot = next.slotIndex
            runStartOrigin = nextOrigin
            runLastOrigin = nextOrigin
        }
    }
    flush()
    return result
}

/**
 * Updates an existing checkpoint [CompactionGroup] for re-cut while preserving `businessId` on
 * active `Pending` inbound groups and never promoting `CompactionDelivery.Unknown`.
 */
internal fun preserveCheckpointGroupForRecut(
    group: CompactionGroup,
    allSlotsDelivered: Boolean,
): CompactionGroup = when (group.status) {
    CompactionDelivery.Unknown -> group
    CompactionDelivery.Covered -> group
    CompactionDelivery.Pending -> if (allSlotsDelivered) {
        group.copy(status = CompactionDelivery.Covered, businessId = null)
    } else {
        group
    }
}

/**
 * Disjoint classification of every `CommitType.Continuation` row, separating pre-wire `C`,
 * handover `H`, legacy `null`-wait cursor, compaction copies, `Invalid`, and foreign cursors.
 */
internal enum class AcpContinuationKind {
    /** Real pre-wire ACP dispatch cursor `C` (`waitingForAskIds == emptySet()`, outside compaction group). */
    DispatchCursor,

    /** Real ACP native-ask handover `H` (`waitingForAskIds.isNotEmpty()`, outside compaction group). */
    HandoverCursor,

    /** Legacy non-compaction ACP cursor (`waitingForAskIds == null`, dispatch vs handover unknown). */
    LegacyCursor,

    /** Copied `C` inside a compaction commit group; never starts a dispatch or proves delivery. */
    CompactionCopyDispatch,

    /** Copied `H` inside a compaction commit group; preserves wait set without issuing a new receipt. */
    CompactionCopyHandover,

    /** Copied legacy cursor inside a compaction commit group; never starts a dispatch or proves delivery. */
    CompactionCopyLegacy,

    /** Explicit `Continuation.Invalid`. */
    Invalidated,

    /** Non-ACP continuation (`Continuation.Responses` / `Continuation.Gemini`). */
    ForeignContinuation;

    val isCompactionCopy: Boolean
        get() = this == CompactionCopyDispatch || this == CompactionCopyHandover || this == CompactionCopyLegacy
}

internal fun classifyAcpContinuation(
    continuation: Continuation,
    isCompactionGroup: Boolean,
): AcpContinuationKind = when (continuation) {
    is Continuation.Invalid -> AcpContinuationKind.Invalidated
    is Continuation.Responses, is Continuation.Gemini -> AcpContinuationKind.ForeignContinuation
    is Continuation.Acp -> classifyAcpCursor(continuation, isCompactionGroup)
}

internal fun classifyAcpContinuationFact(
    fact: DispatchFact.ContinuationFact,
    isCompactionGroup: Boolean,
): AcpContinuationKind = when (fact) {
    is DispatchFact.ContinuationFact.Invalid -> AcpContinuationKind.Invalidated
    is DispatchFact.ContinuationFact.Other -> AcpContinuationKind.ForeignContinuation
    is DispatchFact.ContinuationFact.Acp -> classifyAcpCursor(fact.cursor, isCompactionGroup)
}

private fun classifyAcpCursor(
    cursor: Continuation.Acp,
    isCompactionGroup: Boolean,
): AcpContinuationKind {
    val waiting = cursor.waitingForAskIds
    return when {
        waiting == null ->
            if (isCompactionGroup) AcpContinuationKind.CompactionCopyLegacy else AcpContinuationKind.LegacyCursor
        waiting.isEmpty() ->
            if (isCompactionGroup) AcpContinuationKind.CompactionCopyDispatch else AcpContinuationKind.DispatchCursor
        else ->
            if (isCompactionGroup) AcpContinuationKind.CompactionCopyHandover else AcpContinuationKind.HandoverCursor
    }
}

internal fun Continuation.toContinuationFact(): DispatchFact.ContinuationFact = when (this) {
    is Continuation.Acp -> DispatchFact.ContinuationFact.Acp(this)
    is Continuation.Invalid -> DispatchFact.ContinuationFact.Invalid(this)
    is Continuation.Responses ->
        DispatchFact.ContinuationFact.Other(DispatchFact.ContinuationFact.OtherProtocol.Responses)
    is Continuation.Gemini ->
        DispatchFact.ContinuationFact.Other(DispatchFact.ContinuationFact.OtherProtocol.Gemini)
}

internal fun AgentCommit.isGenuineAssistantFinal(): Boolean =
    this is AssistantMessage.Final && alertKind == null

internal fun AgentCommit.isAlertAssistantMessage(): Boolean =
    this is AssistantMessage && alertKind != null

internal fun AgentCommit.isGenuineAcpOutputCommit(): Boolean = when (this) {
    is AssistantMessage.Commentary -> alertKind == null
    is AssistantMessage.Final -> alertKind == null
    is AgentCommit.CompletedTool -> true
    is StableReasoning -> true
    else -> false
}

internal fun strictPositionBefore(position: HistoryPosition): HistoryPosition? = when {
    position.partIndex > 0 -> HistoryPosition(position.commitIndex, position.partIndex - 1)
    position.commitIndex > 1L -> HistoryPosition(position.commitIndex - 1L, Int.MAX_VALUE)
    else -> null
}

/**
 * Resolves `pendingEmpty` per commit group for genuine non-alert `AssistantMessage.Final` rows in
 * [window], reusing in-window `Snapshot.PendingTools` before falling back to one bounded
 * `getEffectivePendingCommitAt` lookup per group.
 */
internal suspend fun KodexAgentStorage.resolvePendingEmptyByGroup(
    window: ModelWindow,
    revertClock: RevertClock,
): Map<Long, Boolean> {
    val pendingByFinalGroup = mutableMapOf<Long, Boolean>()
    for (row in window.suffix) {
        if (!row.commit.isGenuineAssistantFinal()) continue
        val groupIndex = row.commitIndex
        if (groupIndex in pendingByFinalGroup) continue
        val inSuffix = window.suffix.lastOrNull {
            it.commitIndex <= groupIndex && it.commit is Snapshot.PendingTools
        }?.commit as? Snapshot.PendingTools
        pendingByFinalGroup[groupIndex] = if (inSuffix != null) {
            inSuffix.items.isEmpty()
        } else {
            val effective = getEffectivePendingCommitAt(groupIndex, revertClock)
                ?.commit as? Snapshot.PendingTools
            effective?.items.isNullOrEmpty()
        }
    }
    return pendingByFinalGroup
}

/**
 * Returns whether [groupRows] contains a failure, turn-abort, or alert assistant message that
 * disqualifies the group from proving original delivery closure.
 */
internal fun groupHasFailureAbortOrAlert(groupRows: List<IndexedAgentCommit>): Boolean =
    groupRows.any {
        it.commit is Completed.Failure ||
            it.commit is IndexEvent.Steer.TurnAborted ||
            it.commit.isAlertAssistantMessage()
    }

/**
 * Strict allowlist for commits trailing a genuine non-alert `AssistantMessage.Final` in the same
 * group. Excludes same-group new inbound items (`Steer` / `Work.Event`), alert messages,
 * `Completed.Failure`, `Continuation.Invalid`, foreign continuations, `Resume`, and non-empty
 * `PendingTools`.
 */
internal fun isSafeGenuineFinalTrailer(
    commit: AgentCommit,
    expectedAcpCursor: Continuation.Acp? = null,
    expectedAcpSettingsMatches: ((KodexAgentSettings) -> Boolean)? = null,
    expectedProgressResetScope: String? = null,
): Boolean = when (commit) {
    is Snapshot.PendingTools -> commit.items.isEmpty()
    is KodexAgentSettings -> expectedAcpSettingsMatches?.invoke(commit) ?: true
    is Continuation.Acp -> expectedAcpCursor == null || (
        commit.clientConfigId == expectedAcpCursor.clientConfigId &&
            commit.cwd == expectedAcpCursor.cwd &&
            commit.externalSessionId == expectedAcpCursor.externalSessionId &&
            commit.waitingForAskIds?.isEmpty() == true
        )
    is LlmRequestMeta.Usage -> true
    is LlmRequestMeta.Response -> commit.timingScope == LlmRequestMeta.ResponseTimingScope.PromptTurn
    is Completed.Success -> true
    is IndexEvent.NoSteer.ProgressNote -> true
    is Snapshot.AskUser -> true
    is StableRetry ->
        commit.attempt <= 0 && (expectedProgressResetScope == null || commit.recoveryScope == expectedProgressResetScope)
    else -> false
}

/**
 * Single shared original-closure calculator over a window's strict suffix.
 *
 * Computes the highest commit group index durably closed by:
 * - ordinary Responses `Success` receipts (`responsesSuccessCommitIndices`, covering `commitIndex - 1`),
 * - real non-compaction ACP handover `H` (`waitingForAskIds.isNotEmpty()`, `lastDispatchedCommitIndex in 1..(groupIndex - 1)`),
 * - genuine `LlmRequestMeta.Response(PromptTurn)`,
 * - genuine non-alert `AssistantMessage.Final` with empty `PendingTools` and safe group tail,
 * - `Completed.Success` in a clean group.
 *
 * Excludes: pre-wire `C` (`waitingForAskIds == emptySet()`), legacy `null`-wait cursors,
 * compaction copies, `Continuation.Invalid`, `LlmRequestMeta.Usage`, alert `AssistantMessage.Final`,
 * failed/aborted groups, same-group items (`prior = groupIndex - 1`), and fake watermarks.
 */
internal fun computeSuffixOriginalClosureThrough(
    checkpointRow: IndexedAgentCommit?,
    suffix: List<IndexedAgentCommit>,
    responsesSuccessCommitIndices: Set<Long> = emptySet(),
    geminiGroups: Set<Long> = emptySet(),
    pendingEmptyAtGroup: (Long) -> Boolean = { true },
): Long {
    var coveredThrough = (responsesSuccessCommitIndices.maxOrNull() ?: 0L) - 1L
    val groups = LinkedHashMap<Long, MutableList<IndexedAgentCommit>>()
    for (row in suffix) groups.getOrPut(row.commitIndex) { mutableListOf() }.add(row)

    for ((groupIndex, groupRows) in groups) {
        val isCompactionGroup = checkpointRow != null && checkpointRow.commitIndex == groupIndex
        if (isCompactionGroup) continue
        if (groupHasFailureAbortOrAlert(groupRows)) continue
        val inlinePending = groupRows.lastOrNull { it.commit is Snapshot.PendingTools }?.commit as? Snapshot.PendingTools
        val groupPendingEmpty = if (inlinePending != null) inlinePending.items.isEmpty() else pendingEmptyAtGroup(groupIndex)
        val prior = groupIndex - 1L
        if (prior <= 0L) continue
        for (row in groupRows) {
            val through = when (val commit = row.commit) {
                is Continuation.Acp -> {
                    if (classifyAcpContinuation(commit, isCompactionGroup = false) != AcpContinuationKind.HandoverCursor) {
                        continue
                    }
                    val dispatched = commit.lastDispatchedCommitIndex ?: continue
                    if (dispatched in 1L..prior) dispatched else continue
                }
                is LlmRequestMeta.Response -> {
                    if (groupIndex !in geminiGroups && commit.timingScope == LlmRequestMeta.ResponseTimingScope.PromptTurn) {
                        prior
                    } else continue
                }
                is AssistantMessage.Final -> {
                    if (groupIndex in geminiGroups || commit.alertKind != null || !groupPendingEmpty) continue
                    val tailSafe = groupRows.all { part ->
                        part.position <= row.position || isSafeGenuineFinalTrailer(part.commit)
                    }
                    if (tailSafe) prior else continue
                }
                is Completed.Success -> {
                    if (groupIndex !in geminiGroups) prior else continue
                }
                else -> continue
            }
            coveredThrough = maxOf(coveredThrough, through)
        }
    }
    return coveredThrough
}

private val AttachedResumeDisallowedGroupTypes: Set<CommitType> = setOf(
    CommitType.CompactionPoint,
    CommitType.SnapshotLlmSettings,
    CommitType.Continuation,
    CommitType.CompletedFailure,
    CommitType.CompletedSuccess,
    CommitType.IndexEventSteer,
)

/**
 * Determines whether a [Resume] commit represents an independent explicit user resume rather than
 * `ResumeReason.Recovery`, `ResumeReason.Handoff`, or a compaction/switch/control-attached resume.
 *
 * Delegates role-tagged `source_event_id` checks to [isExplicitResumeSourceEventId] (`resume:` /
 * `resume-command:`). When [sourceEventId] is absent on a legacy row, ambiguous or attached shapes
 * never refresh; set [requireRoleSourceEventId] to `true` to enforce strict WD34 role-source proof.
 */
internal fun isIndependentExplicitResumeByGroupTypes(
    reason: ResumeReason?,
    sameGroupCommitTypes: Set<CommitType>,
    sourceEventId: String? = null,
    requireRoleSourceEventId: Boolean = false,
): Boolean {
    if (reason == ResumeReason.Recovery) return false
    if (sourceEventId != null) return isExplicitResumeSourceEventId(sourceEventId)
    if (requireRoleSourceEventId) return false
    if (reason != ResumeReason.UserRequest) return false
    return sameGroupCommitTypes.none { it in AttachedResumeDisallowedGroupTypes }
}

internal fun isIndependentExplicitResume(
    group: List<IndexedAgentCommit>,
    resumeRow: IndexedAgentCommit,
    sourceEventId: String? = null,
    requireRoleSourceEventId: Boolean = false,
): Boolean {
    val resume = resumeRow.commit as? Resume ?: return false
    val types = group.mapTo(mutableSetOf()) { it.commit.commitType }
    return isIndependentExplicitResumeByGroupTypes(resume.reason, types, sourceEventId, requireRoleSourceEventId)
}

/** Narrow storage fact categories scanned backward to locate the ACP three-tier recovery boundary. */
internal val AcpRecoveryBoundaryFactKinds: Set<DispatchFactKind> = setOf(
    DispatchFactKind.BusinessBoundary,
    DispatchFactKind.Resume,
)

/**
 * Narrow indexed projection of one candidate boundary row scanned backward from `h` to find the
 * active ACP three-tier recovery scope without resetting on `CompactionPoint` or attached `Resume`.
 */
internal data class AcpRecoveryBoundaryEntry(
    val position: HistoryPosition,
    val commit: AgentCommit,
    val sameGroupCommitTypes: Set<CommitType>,
    val sourceEventId: String? = null,
)

/**
 * Pure consumer contract for locating the latest qualifying ACP three-tier recovery boundary on
 * `(1..through.headIndex)` fenced to `through.revertClock` without reloading old compaction windows.
 */
internal fun interface AcpRecoveryBoundaryIndexReader {
    suspend fun readLatestRecoveryBoundary(through: TimelineHead): AcpRecoveryBoundaryEntry?
}

internal fun isAcpPromptRecoveryBoundaryRow(
    group: List<IndexedAgentCommit>,
    row: IndexedAgentCommit,
    sourceEventId: String? = null,
    requireRoleSourceEventId: Boolean = false,
): Boolean = when (row.commit) {
    is IndexEvent.Steer.TurnAborted -> false
    is IndexEvent.Steer,
    is StableScriptRunExitedEvent,
    is Work.Event,
    -> true
    is Resume -> isIndependentExplicitResume(group, row, sourceEventId, requireRoleSourceEventId)
    else -> false
}

internal fun isAcpPromptRecoveryBoundaryEntry(
    entry: AcpRecoveryBoundaryEntry,
    requireRoleSourceEventId: Boolean = false,
): Boolean = when (val commit = entry.commit) {
    is IndexEvent.Steer.TurnAborted -> false
    is IndexEvent.Steer,
    is StableScriptRunExitedEvent,
    is Work.Event,
    -> true
    is Resume -> isIndependentExplicitResumeByGroupTypes(
        reason = commit.reason,
        sameGroupCommitTypes = entry.sameGroupCommitTypes,
        sourceEventId = entry.sourceEventId,
        requireRoleSourceEventId = requireRoleSourceEventId,
    )
    else -> false
}

/**
 * Evaluates a narrow storage [DispatchFactRow] (`BusinessBoundary` or `Resume`) as an ACP
 * three-tier prompt recovery boundary, excluding `TurnAborted`, `CompactionPoint`, `Recovery`,
 * `Handoff`, and control/compaction-attached resumes.
 */
internal fun DispatchFactRow.isAcpPromptRecoveryBoundaryFact(
    requireRoleSourceEventId: Boolean = false,
): Boolean = when (val projected = fact) {
    is DispatchFact.BusinessBoundary ->
        projected.boundaryKind != DispatchFact.BusinessBoundary.Kind.TurnAborted
    is DispatchFact.Resume -> isIndependentExplicitResumeByGroupTypes(
        reason = projected.reason,
        sameGroupCommitTypes = groupParts.mapTo(mutableSetOf()) { it.commitType },
        sourceEventId = projected.sourceEventId,
        requireRoleSourceEventId = requireRoleSourceEventId,
    )
    else -> false
}

/**
 * Returns the latest qualifying ACP three-tier recovery boundary strictly inside `window.suffix`,
 * or `null` if none exists in the current window (never falls back to `window.checkpoint.commitIndex`).
 */
internal fun resolveAcpPromptRecoveryBoundaryInWindow(
    window: ModelWindow,
    resumeSourceEventIds: Map<HistoryPosition, String> = emptyMap(),
    requireRoleSourceEventId: Boolean = false,
): Long? {
    val checkpoint = window.checkpoint
    val groups = LinkedHashMap<Long, MutableList<IndexedAgentCommit>>()
    for (row in window.suffix) groups.getOrPut(row.commitIndex) { mutableListOf() }.add(row)
    val ordered = groups.entries.toList()
    for (i in ordered.lastIndex downTo 0) {
        val (groupIndex, rows) = ordered[i]
        val fullGroup = if (checkpoint != null && checkpoint.commitIndex == groupIndex) {
            (listOf(checkpoint) + rows).sortedBy { it.partIndex }
        } else {
            rows
        }
        for (j in rows.lastIndex downTo 0) {
            val row = rows[j]
            if (isAcpPromptRecoveryBoundaryRow(
                    fullGroup,
                    row,
                    resumeSourceEventIds[row.position],
                    requireRoleSourceEventId,
                )
            ) {
                return row.commitIndex
            }
        }
    }
    return null
}

/**
 * Narrow indexed projection of one `CommitType.Continuation` row in `[fromCommitIndex .. h]`
 * on the frozen `(agentId, revertClock)` branch.
 *
 * Directly aligns with `DispatchFact.ContinuationFact` + `CommitGroupPart` from storage narrow
 * reads without reloading old compaction windows or unrelated commit payloads.
 */
internal data class AcpContinuationIndexEntry(
    val position: HistoryPosition,
    val fact: DispatchFact.ContinuationFact,
    val sameGroupCommitTypes: Set<CommitType>,
    val sameGroupInboundPartIndices: Set<Int>? = null,
) {
    val isCompactionGroup: Boolean
        get() = CommitType.CompactionPoint in sameGroupCommitTypes

    val kind: AcpContinuationKind
        get() = classifyAcpContinuationFact(fact, isCompactionGroup)

    val acpCursorOrNull: Continuation.Acp?
        get() = (fact as? DispatchFact.ContinuationFact.Acp)?.cursor

    companion object {
        fun fromContinuation(
            position: HistoryPosition,
            continuation: Continuation,
            sameGroupCommitTypes: Set<CommitType>,
            sameGroupInboundPartIndices: Set<Int>? = null,
        ): AcpContinuationIndexEntry = AcpContinuationIndexEntry(
            position = position,
            fact = continuation.toContinuationFact(),
            sameGroupCommitTypes = sameGroupCommitTypes,
            sameGroupInboundPartIndices = sameGroupInboundPartIndices,
        )

        fun fromDispatchFactRowOrNull(row: DispatchFactRow): AcpContinuationIndexEntry? {
            val contFact = row.fact as? DispatchFact.ContinuationFact ?: return null
            val types = LinkedHashSet<CommitType>(row.groupParts.size)
            val inboundParts = LinkedHashSet<Int>()
            for (part: CommitGroupPart in row.groupParts) {
                types += part.commitType
                if (part.commitType == CommitType.IndexEventSteer || part.commitType == CommitType.WorkEvent) {
                    inboundParts += part.partIndex
                }
            }
            return AcpContinuationIndexEntry(
                position = row.position,
                fact = contFact,
                sameGroupCommitTypes = types,
                sameGroupInboundPartIndices = inboundParts,
            )
        }
    }
}

/**
 * Pure narrow-read consumer contract for ACP send-time `Continuation` index projections.
 * Storage callers can either stream directly via `KodexAgentStorage.forEachDispatchFactPageForward`
 * (`DispatchFactKind.AcpContinuationOnly`) or pass an explicit [AcpContinuationIndexReader].
 */
internal fun interface AcpContinuationIndexReader {
    suspend fun readContinuationIndex(
        through: TimelineHead,
        fromCommitIndex: Long,
    ): List<AcpContinuationIndexEntry>
}

/**
 * Caller-supplied in-call proof that one exact pre-wire dispatch cursor `C` never entered the wire
 * (or was authoritatively rejected before any execution update) and was durably closed/fenced.
 *
 * History alone never fabricates this proof; a lower `lastDispatchedCommitIndex` on a later cursor
 * never releases an earlier real `C`.
 */
internal data class AcpProvenUnwrittenRollback(
    val branch: AcpBranchIdentity,
    val cursorPosition: HistoryPosition,
    val clientConfigId: String,
    val cwd: AgentCwd,
    val externalSessionId: String,
    val dispatchedCommitIndex: Long,
) {
    init {
        require(clientConfigId.isNotBlank() && externalSessionId.isNotBlank())
        require(dispatchedCommitIndex >= 0L)
    }

    fun matches(
        branch: AcpBranchIdentity,
        entryPosition: HistoryPosition,
        cursor: Continuation.Acp,
    ): Boolean =
        this.branch == branch &&
            cursorPosition == entryPosition &&
            cursor.waitingForAskIds == emptySet<AskId>() &&
            cursor.clientConfigId == clientConfigId &&
            cursor.cwd == cwd &&
            cursor.externalSessionId == externalSessionId &&
            cursor.lastDispatchedCommitIndex == dispatchedCommitIndex
}

/**
 * Computes the inclusive position bound covered by one `Continuation` index entry as a possible
 * pre-wire ACP dispatch on [branch], or `null` if the entry is not a dispatch (`H`, compaction
 * copy, `Invalid`, foreign continuation, zero/null legacy sentinel, or proven unwritten rollback).
 */
internal fun AcpContinuationIndexEntry.dispatchCoverageBoundOrNull(
    branch: AcpBranchIdentity,
    throughCommitIndex: Long,
    provenUnwrittenRollbacks: List<AcpProvenUnwrittenRollback> = emptyList(),
): HistoryPosition? {
    require(position.commitIndex <= throughCommitIndex) {
        "Continuation index entry $position exceeds frozen head $throughCommitIndex."
    }
    val cursor = acpCursorOrNull ?: return null
    val kind = this.kind
    if (kind != AcpContinuationKind.DispatchCursor && kind != AcpContinuationKind.LegacyCursor) {
        return null
    }
    if (kind == AcpContinuationKind.DispatchCursor &&
        provenUnwrittenRollbacks.any { it.matches(branch, position, cursor) }
    ) {
        return null
    }
    val watermark = cursor.lastDispatchedCommitIndex
    return when {
        watermark == null ->
            if (kind == AcpContinuationKind.DispatchCursor) strictPositionBefore(position) else null
        watermark == 0L -> null
        watermark < position.commitIndex -> HistoryPosition(watermark, Int.MAX_VALUE)
        else -> strictPositionBefore(position)
    }
}

internal sealed interface AcpInboundSource {
    data class CheckpointActive(val slotIndex: Int) : AcpInboundSource
    data class SuffixRow(val position: HistoryPosition) : AcpInboundSource
}

internal enum class AcpPendingVerificationReason {
    /** Covered by a same-branch real pre-wire `C` without subsequent original closure. */
    DispatchedUnconfirmed,

    /** Covered by a non-compaction legacy `null`-wait ACP cursor (`有歧义按可能已发`). */
    AmbiguousLegacyCursor,

    /** Checkpoint group had `CompactionDelivery.Unknown` (never treated as sent or fresh). */
    UnknownDeliveryStatus,

    /** Legacy checkpoint item lacked a valid `CompactionGroup.businessId` original position. */
    MissingOrUnprovenOrigin,

    /** Checkpoint `businessId` belonged to another `(agentId, revertClock)` branch (fork/revert). */
    ForeignBranchOrigin,

    /** Checkpoint itself was ambiguous (`expanded.ambiguous == true`) or had non-monotonic origins. */
    AmbiguousCheckpoint,
}

internal sealed interface AcpClassifiedInbound {
    val commit: AgentCommit
    val source: AcpInboundSource
    val originalPosition: HistoryPosition?

    data class DirectSend(
        override val commit: AgentCommit,
        override val source: AcpInboundSource,
        override val originalPosition: HistoryPosition,
    ) : AcpClassifiedInbound

    data class PendingVerification(
        override val commit: AgentCommit,
        override val source: AcpInboundSource,
        override val originalPosition: HistoryPosition?,
        val reason: AcpPendingVerificationReason,
        val coveringCursorPosition: HistoryPosition? = null,
    ) : AcpClassifiedInbound
}

/**
 * Pure send-time ACP inbound plan shared by both cold and hot sends.
 *
 * - [directSend] contains ONLY unclosed inbound `Steer` / `Work.Event` items (`v`) proven on
 *   [branch] to be strictly uncovered by any same-branch real `C` (or ambiguous legacy cursor).
 * - [pendingVerification] contains unclosed inbound items (`u`) that may already have been
 *   dispatched or lack valid current-branch provenance; they stay as pending-verification history
 *   and require `ContinuationObligation.InterruptedWork` without re-execution.
 * - [isBareHandoffPointer] indicates a bare `CompactionPoint.Handoff` with empty inline active
 *   suffix that continues to rely on U9 on-demand history lookup.
 */
internal data class AcpSendInboundPlan(
    val branch: AcpBranchIdentity,
    val throughCommitIndex: Long,
    val minOriginCommitIndex: Long?,
    val directSend: List<AcpClassifiedInbound.DirectSend>,
    val pendingVerification: List<AcpClassifiedInbound.PendingVerification>,
    val nonInboundActiveWork: List<AgentCommit>,
    val isBareHandoffPointer: Boolean,
    val ambiguousCheckpoint: Boolean,
) {
    val interruptedWorkRequired: Boolean
        get() = ambiguousCheckpoint || pendingVerification.isNotEmpty()
}

internal data class AcpInboundCandidateWindow(
    val branch: AcpBranchIdentity,
    val throughCommitIndex: Long,
    val tracked: List<TrackedCandidate>,
    val unproven: List<UnprovenCandidate>,
    val nonInboundActiveWork: List<AgentCommit>,
    val isBareHandoffPointer: Boolean,
    val ambiguousCheckpoint: Boolean,
) {
    internal data class TrackedCandidate(
        val windowOrder: Int,
        val commit: AgentCommit,
        val source: AcpInboundSource,
        val originalPosition: HistoryPosition,
    )

    internal data class UnprovenCandidate(
        val windowOrder: Int,
        val commit: AgentCommit,
        val source: AcpInboundSource,
        val originalPosition: HistoryPosition?,
        val reason: AcpPendingVerificationReason,
    )

    val minOriginCommitIndex: Long?
        get() = tracked.firstOrNull()?.originalPosition?.commitIndex
}

/**
 * Extracts all unclosed active inbound `Steer` / `Work.Event` candidates from one `[c, h]`
 * [AcpWindowReduction] in strictly ascending original-position order, separating proven
 * current-branch candidates from unproven/legacy/foreign-branch items before any index read.
 */
internal fun collectAcpInboundCandidates(
    reduction: AcpWindowReduction,
    branch: AcpBranchIdentity,
): AcpInboundCandidateWindow {
    val throughCommitIndex = reduction.through?.commitIndex ?: 0L
    val checkpoint = reduction.checkpoint
    val expanded = reduction.expanded
    val isBareHandoff = expanded?.artifact is CompactionPoint.Handoff &&
        expanded.active.isEmpty() &&
        !expanded.ambiguous
    val tracked = mutableListOf<AcpInboundCandidateWindow.TrackedCandidate>()
    val unproven = mutableListOf<AcpInboundCandidateWindow.UnprovenCandidate>()
    val nonInboundActive = mutableListOf<AgentCommit>()
    var order = 0

    if (expanded?.ambiguous == true) {
        for (row in reduction.window.suffix) {
            if (!row.commit.isAcpInboundType()) continue
            if (reduction.closureWatermark != null && comparePositions(row.position, reduction.closureWatermark) <= 0) {
                continue
            }
            tracked += AcpInboundCandidateWindow.TrackedCandidate(
                windowOrder = order++,
                commit = row.commit,
                source = AcpInboundSource.SuffixRow(row.position),
                originalPosition = row.position,
            )
        }
        return AcpInboundCandidateWindow(
            branch = branch,
            throughCommitIndex = throughCommitIndex,
            tracked = tracked,
            unproven = unproven,
            nonInboundActiveWork = emptyList(),
            isBareHandoffPointer = false,
            ambiguousCheckpoint = true,
        )
    }

    var checkpointOriginsNonMonotonic = false
    if (checkpoint != null && expanded != null && !reduction.activeWorkClosed && expanded.active.isNotEmpty()) {
        val groups = expanded.windowState?.groups.orEmpty()
        val groupAt = arrayOfNulls<CompactionGroup>(expanded.active.size)
        for (g in groups) {
            val end = minOf(g.end, expanded.active.size)
            for (i in maxOf(0, g.first) until end) groupAt[i] = g
        }
        val inboundSlots = extractCheckpointInboundOrigins(
            activeItems = expanded.active,
            groups = groups,
            expectedBranch = branch,
            checkpointPosition = checkpoint.position,
        ).associateBy { it.slotIndex }

        var lastProvenOrigin: HistoryPosition? = null
        for ((slotIndex, commit) in expanded.active.withIndex()) {
            val group = groupAt[slotIndex]
            if (group?.status == CompactionDelivery.Covered) continue
            val inboundSlot = inboundSlots[slotIndex]
            if (inboundSlot == null) {
                nonInboundActive += commit
                continue
            }
            when (val status = inboundSlot.status) {
                AcpCheckpointInboundOriginStatus.CoveredByClosure -> Unit
                is AcpCheckpointInboundOriginStatus.ProvenOrigin -> {
                    val pos = status.origin.position
                    if (lastProvenOrigin != null && pos <= lastProvenOrigin) {
                        checkpointOriginsNonMonotonic = true
                        unproven += AcpInboundCandidateWindow.UnprovenCandidate(
                            windowOrder = order++,
                            commit = commit,
                            source = AcpInboundSource.CheckpointActive(slotIndex),
                            originalPosition = pos,
                            reason = AcpPendingVerificationReason.AmbiguousCheckpoint,
                        )
                    } else {
                        lastProvenOrigin = pos
                        tracked += AcpInboundCandidateWindow.TrackedCandidate(
                            windowOrder = order++,
                            commit = commit,
                            source = AcpInboundSource.CheckpointActive(slotIndex),
                            originalPosition = pos,
                        )
                    }
                }
                is AcpCheckpointInboundOriginStatus.ForeignBranchOrigin -> {
                    unproven += AcpInboundCandidateWindow.UnprovenCandidate(
                        windowOrder = order++,
                        commit = commit,
                        source = AcpInboundSource.CheckpointActive(slotIndex),
                        originalPosition = status.origin.position,
                        reason = AcpPendingVerificationReason.ForeignBranchOrigin,
                    )
                }
                AcpCheckpointInboundOriginStatus.UnknownDelivery -> {
                    unproven += AcpInboundCandidateWindow.UnprovenCandidate(
                        windowOrder = order++,
                        commit = commit,
                        source = AcpInboundSource.CheckpointActive(slotIndex),
                        originalPosition = null,
                        reason = AcpPendingVerificationReason.UnknownDeliveryStatus,
                    )
                }
                AcpCheckpointInboundOriginStatus.UnprovenLegacyOrMalformed -> {
                    unproven += AcpInboundCandidateWindow.UnprovenCandidate(
                        windowOrder = order++,
                        commit = commit,
                        source = AcpInboundSource.CheckpointActive(slotIndex),
                        originalPosition = null,
                        reason = AcpPendingVerificationReason.MissingOrUnprovenOrigin,
                    )
                }
            }
        }
    }

    for (row in reduction.window.suffix) {
        if (!row.commit.isAcpInboundType()) continue
        if (reduction.closureWatermark != null && comparePositions(row.position, reduction.closureWatermark) <= 0) {
            continue
        }
        tracked += AcpInboundCandidateWindow.TrackedCandidate(
            windowOrder = order++,
            commit = row.commit,
            source = AcpInboundSource.SuffixRow(row.position),
            originalPosition = row.position,
        )
    }

    return AcpInboundCandidateWindow(
        branch = branch,
        throughCommitIndex = throughCommitIndex,
        tracked = tracked,
        unproven = unproven,
        nonInboundActiveWork = nonInboundActive,
        isBareHandoffPointer = isBareHandoff,
        ambiguousCheckpoint = checkpointOriginsNonMonotonic,
    )
}

/**
 * Streaming single linear-scan folder over ascending [AcpContinuationIndexEntry] pages in
 * `[minOriginCommitIndex .. h]` with `O(1)` extra scan state per entry.
 *
 * Call [consume] for each entry (or page of entries) in ascending position order and [finish] once
 * the stream reaches `h` (or once [allTrackedClassified] becomes `true`).
 */
internal class AcpInboundOriginalPositionMerger(
    private val candidates: AcpInboundCandidateWindow,
    private val provenUnwrittenRollbacks: List<AcpProvenUnwrittenRollback> = emptyList(),
) {
    private val tracked = candidates.tracked
    private val pendingByOrder = mutableListOf<Pair<Int, AcpClassifiedInbound.PendingVerification>>()
    private var prevEntryPos: HistoryPosition? = null
    private var candIdx = 0
    private var maxCoveredBound: HistoryPosition? = null
    private var maxCoveringEntry: AcpContinuationIndexEntry? = null

    init {
        for (u in candidates.unproven) {
            pendingByOrder += u.windowOrder to AcpClassifiedInbound.PendingVerification(
                commit = u.commit,
                source = u.source,
                originalPosition = u.originalPosition,
                reason = u.reason,
                coveringCursorPosition = null,
            )
        }
    }

    val allTrackedClassified: Boolean
        get() = candIdx >= tracked.size

    fun consume(entry: AcpContinuationIndexEntry) {
        val previousPos = prevEntryPos
        require(previousPos == null || entry.position > previousPos) {
            "Continuation index entries must be strictly ascending: $previousPos then ${entry.position}."
        }
        prevEntryPos = entry.position
        val bound = entry.dispatchCoverageBoundOrNull(
            branch = candidates.branch,
            throughCommitIndex = candidates.throughCommitIndex,
            provenUnwrittenRollbacks = provenUnwrittenRollbacks,
        ) ?: return
        if (comparePositions(bound, maxCoveredBound) > 0) {
            maxCoveredBound = bound
            maxCoveringEntry = entry
        }
        val covering = maxCoveringEntry ?: return
        val reason = if (covering.kind == AcpContinuationKind.LegacyCursor) {
            AcpPendingVerificationReason.AmbiguousLegacyCursor
        } else {
            AcpPendingVerificationReason.DispatchedUnconfirmed
        }
        while (candIdx < tracked.size &&
            comparePositions(tracked[candIdx].originalPosition, maxCoveredBound) <= 0
        ) {
            val cand = tracked[candIdx++]
            pendingByOrder += cand.windowOrder to AcpClassifiedInbound.PendingVerification(
                commit = cand.commit,
                source = cand.source,
                originalPosition = cand.originalPosition,
                reason = reason,
                coveringCursorPosition = covering.position,
            )
        }
    }

    fun finish(): AcpSendInboundPlan {
        val directSend = mutableListOf<AcpClassifiedInbound.DirectSend>()
        while (candIdx < tracked.size) {
            val cand = tracked[candIdx++]
            directSend += AcpClassifiedInbound.DirectSend(
                commit = cand.commit,
                source = cand.source,
                originalPosition = cand.originalPosition,
            )
        }
        pendingByOrder.sortBy { it.first }
        return AcpSendInboundPlan(
            branch = candidates.branch,
            throughCommitIndex = candidates.throughCommitIndex,
            minOriginCommitIndex = candidates.minOriginCommitIndex,
            directSend = directSend,
            pendingVerification = pendingByOrder.map { it.second },
            nonInboundActiveWork = candidates.nonInboundActiveWork,
            isBareHandoffPointer = candidates.isBareHandoffPointer,
            ambiguousCheckpoint = candidates.ambiguousCheckpoint,
        )
    }
}

/**
 * Single linear-scan original-position merger (`O(|candidates| + |continuations|)`) classifying
 * every unclosed active inbound item into [AcpClassifiedInbound.DirectSend] (`v`) or
 * [AcpClassifiedInbound.PendingVerification] (`u`).
 *
 * - Recognizes only same-branch real `C` (and ambiguous non-compaction legacy cursors), ignoring
 *   `H`, compaction-copied cursors, `Continuation.Invalid`, and foreign continuations.
 * - Never releases an earlier real `C` from a later cursor's lower watermark; only an explicit
 *   matching [AcpProvenUnwrittenRollback] exempts that exact cursor.
 */
internal fun mergeAcpInboundByOriginalPosition(
    candidates: AcpInboundCandidateWindow,
    continuationEntries: List<AcpContinuationIndexEntry>,
    provenUnwrittenRollbacks: List<AcpProvenUnwrittenRollback> = emptyList(),
): AcpSendInboundPlan {
    val merger = AcpInboundOriginalPositionMerger(candidates, provenUnwrittenRollbacks)
    for (entry in continuationEntries) {
        merger.consume(entry)
    }
    return merger.finish()
}

/**
 * Convenience helper for single-window pure checks that already have `continuationEntries`
 * projected over `[minOriginCommitIndex .. h]`.
 */
internal fun planAcpSendByOriginalPosition(
    reduction: AcpWindowReduction,
    branch: AcpBranchIdentity,
    continuationEntries: List<AcpContinuationIndexEntry>,
    provenUnwrittenRollbacks: List<AcpProvenUnwrittenRollback> = emptyList(),
): AcpSendInboundPlan = mergeAcpInboundByOriginalPosition(
    candidates = collectAcpInboundCandidates(reduction, branch),
    continuationEntries = continuationEntries,
    provenUnwrittenRollbacks = provenUnwrittenRollbacks,
)

/**
 * Extracts Responses `Success` commit indices (excluding Gemini groups) from a window suffix so
 * [computeSuffixOriginalClosureThrough] shares one closure definition across ACP and Responses.
 */
internal fun extractResponsesSuccessCommitIndices(suffix: List<IndexedAgentCommit>): Pair<Set<Long>, Set<Long>> {
    val geminiGroups = mutableSetOf<Long>()
    val responsesSuccess = mutableSetOf<Long>()
    for (row in suffix) {
        when (val commit = row.commit) {
            is StableGeminiModelSteps ->
                geminiGroups += row.commitIndex
            is StableResponsesObservation -> when (commit.diagnostics.responses?.outcome) {
                "Gemini:Success" -> geminiGroups += row.commitIndex
                "Success" -> responsesSuccess += row.commitIndex
            }
            is LlmRequestMeta.Response -> when (commit.diagnostics?.responses?.outcome) {
                "Gemini:Success" -> geminiGroups += row.commitIndex
                "Success" -> responsesSuccess += row.commitIndex
            }
            else -> Unit
        }
    }
    return (responsesSuccess - geminiGroups) to geminiGroups
}
