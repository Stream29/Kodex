package io.github.stream29.kodex.provider.llm

import io.github.stream29.kodex.agentstorage.cleanmodels.stable.CommitType
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.CompactionPrivateBinding
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.HistoryPosition
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.KodexAgentSettings
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.ResumeReason
import io.github.stream29.kodex.agentstorage.contract.CommitGroupPageDirection
import io.github.stream29.kodex.agentstorage.contract.DispatchFact
import io.github.stream29.kodex.agentstorage.contract.DispatchFactKind
import io.github.stream29.kodex.agentstorage.contract.DispatchFactRow
import io.github.stream29.kodex.agentstorage.contract.DispatchReadFence
import io.github.stream29.kodex.agentstorage.contract.DispatchReadPaging
import io.github.stream29.kodex.agentstorage.contract.DispatchRequestDiagnostics
import io.github.stream29.kodex.agentstorage.contract.KodexAgentStorage
import io.github.stream29.kodex.agentstorage.contract.MainTrackFrontier
import io.github.stream29.kodex.agentstorage.contract.TimelineHead
import io.github.stream29.kodex.agentstorage.contract.captureDispatchReadFence
import io.github.stream29.kodex.agentstorage.contract.forEachDispatchFactPageBackward
import io.github.stream29.kodex.agentstorage.contract.forEachDispatchFactPageForward
import io.github.stream29.kodex.agentstorage.contract.isExplicitResumeSourceEventId
import io.github.stream29.kodex.agentstorage.contract.previousPositionOrNull
import io.github.stream29.kodex.agentstorage.contract.readBaselineSettingsFactAt
import io.github.stream29.kodex.agentstorage.contract.verifyDispatchReadFence

/** Narrow fact categories queried during multi-page backward boundary location. */
private val SamplingRecoveryBoundaryLocateKinds: Set<DispatchFactKind> = setOf(
    DispatchFactKind.BusinessBoundary,
    DispatchFactKind.Resume,
    DispatchFactKind.RequestOutcome,
)

/** Narrow fact categories streamed forward after the located segment boundary. */
private val SamplingRecoveryForwardKinds: Set<DispatchFactKind> = setOf(
    DispatchFactKind.Settings,
    DispatchFactKind.RequestOutcome,
)

/**
 * Located segment boundary for built-in sampling recovery, preserving the original narrow row
 * (`position` + `groupParts`), exact standalone `Resume` source ID, and model-success provenance.
 */
internal data class SamplingRecoveryBoundary(
    val row: DispatchFactRow,
    val reason: SamplingSegmentBoundaryReason,
    val resumeSourceEventId: String? = null,
    val modelSuccessPrivateBinding: CompactionPrivateBinding? = null,
    val modelSuccessDiagnostics: DispatchRequestDiagnostics? = null,
) {
    val position: HistoryPosition
        get() = row.position
}

/**
 * Narrow settings snapshot (`DispatchFact.Settings` + derived [SamplingTargetIdentity]) retained
 * as the baseline at or before a segment boundary or as the latest active config through `h`.
 */
internal data class SamplingRecoveryBaselineSettings(
    val row: DispatchFactRow,
    val settings: DispatchFact.Settings,
    val target: SamplingTargetIdentity,
) {
    val position: HistoryPosition
        get() = row.position
}

/**
 * Result of streaming the narrow post-boundary dispatch tail at one frozen `(F, h, revertClock)`
 * directly into [SamplingRecoveryFolder] without duplicating reduction logic.
 */
internal data class SamplingRecoveryStreamResult(
    val fence: DispatchReadFence,
    val target: SamplingTargetIdentity,
    val boundary: SamplingRecoveryBoundary?,
    val baselineSettings: SamplingRecoveryBaselineSettings?,
    val activeSettings: SamplingRecoveryBaselineSettings?,
    val latestPrivateBinding: CompactionPrivateBinding?,
    val evidence: SamplingEvidence,
) {
    fun decide(
        mutability: RemoteEffectMutability,
        maxRetries: Int = SAMPLING_MAX_RECOVERY_RETRIES,
    ): SamplingRecoveryDecision = evidence.decide(mutability, maxRetries)
}

/** Projects a narrow [DispatchFact.Settings] into [SamplingTargetIdentity] via the single target-identity constructor. */
internal fun DispatchFact.Settings.toSamplingTargetIdentity(): SamplingTargetIdentity =
    SamplingTargetIdentity.fromRecordedConfig(
        cwd = cwd,
        providerConfig = providerConfig,
        acpFrozenDefaultModel = acpFrozenDefaultModel,
    )

private fun DispatchFactRow.isStandaloneExplicitUserResumeRow(entry: DispatchFact.Resume): Boolean =
    entry.reason != ResumeReason.Recovery &&
        isExplicitResumeSourceEventId(entry.sourceEventId) &&
        groupParts.all { it.commitType == CommitType.Resume || it.commitType == CommitType.SnapshotLlmSettings }

/**
 * Classifies whether this narrow [DispatchFactRow] is a real segment boundary for built-in
 * sampling recovery (`D3.1 L20`): real inbound business event (`SteerInput`/`WorkEvent`),
 * standalone explicit user `Resume` (`reason != Recovery`, unified `#11591` `resume:`/`resume-command:`
 * `source_event_id`, and group layout limited to `[Resume]` or pause-clearing `[Snapshot.LlmSettings, Resume]`),
 * or committed model success (`ProviderResponse` with null or trusted success diagnostics, or
 * `ResponsesObservation` with trusted success outcome). Excludes `Work.CompletedTool`, `TurnAborted`,
 * attached/recovery/legacy resumes, `AssistantFinal`, `Completed.Success/Failure`, `Settings`, `Retry`,
 * and `Continuation`.
 */
internal fun DispatchFactRow.toSamplingRecoveryBoundaryOrNull(): SamplingRecoveryBoundary? =
    when (val entry = fact) {
        is DispatchFact.BusinessBoundary -> when (entry.boundaryKind) {
            DispatchFact.BusinessBoundary.Kind.TurnAborted -> null
            DispatchFact.BusinessBoundary.Kind.SteerInput,
            DispatchFact.BusinessBoundary.Kind.WorkEvent,
            -> SamplingRecoveryBoundary(
                row = this,
                reason = SamplingSegmentBoundaryReason.BusinessInput,
            )
        }
        is DispatchFact.Resume ->
            if (isStandaloneExplicitUserResumeRow(entry)) {
                SamplingRecoveryBoundary(
                    row = this,
                    reason = SamplingSegmentBoundaryReason.IndependentResume,
                    resumeSourceEventId = entry.sourceEventId,
                )
            } else {
                null
            }
        is DispatchFact.ProviderResponse -> {
            val responses = entry.diagnostics
            if (responses == null || isTrustedSuccessOutcome(responses.outcome)) {
                SamplingRecoveryBoundary(
                    row = this,
                    reason = SamplingSegmentBoundaryReason.ModelSuccess,
                    modelSuccessPrivateBinding = entry.privateBinding,
                    modelSuccessDiagnostics = responses,
                )
            } else {
                null
            }
        }
        is DispatchFact.ResponsesObservation -> {
            val responses = entry.diagnostics
            if (responses != null && isTrustedSuccessOutcome(responses.outcome)) {
                SamplingRecoveryBoundary(
                    row = this,
                    reason = SamplingSegmentBoundaryReason.ModelSuccess,
                    modelSuccessDiagnostics = responses,
                )
            } else {
                null
            }
        }
        is DispatchFact.Settings,
        is DispatchFact.Retry,
        is DispatchFact.AssistantFinal,
        is DispatchFact.CompletedSuccess,
        is DispatchFact.CompletedFailure,
        is DispatchFact.ContinuationFact,
        -> null
    }

/**
 * Adapts one narrow [DispatchFactRow] into the pure [SamplingRecoveryFact] consumed by
 * [SamplingRecoveryFolder], delegating all boundary detection to [toSamplingRecoveryBoundaryOrNull]
 * without duplicating classification or reduction logic.
 */
internal fun DispatchFactRow.toSamplingRecoveryFactOrNull(): SamplingRecoveryFact? {
    toSamplingRecoveryBoundaryOrNull()?.let { boundary ->
        return SamplingRecoveryFact.SegmentReset(position, boundary.reason)
    }
    return when (val entry = fact) {
        is DispatchFact.Settings ->
            SamplingRecoveryFact.TargetChanged(position, entry.toSamplingTargetIdentity())
        is DispatchFact.ProviderResponse -> {
            val responses = entry.diagnostics ?: return null
            SamplingRecoveryFact.Observation(
                position = position,
                logicalRequestId = responses.logicalRequestId,
                outcome = responses.outcome,
                reason = responses.reason,
                providerId = responses.providerId,
                requestedModel = entry.requestedModel,
                hasAttempts = responses.attemptCount > 0,
            )
        }
        is DispatchFact.ResponsesObservation -> {
            val responses = entry.diagnostics ?: return null
            SamplingRecoveryFact.Observation(
                position = position,
                logicalRequestId = responses.logicalRequestId,
                outcome = responses.outcome,
                reason = responses.reason,
                providerId = responses.providerId,
                requestedModel = entry.requestedModel,
                hasAttempts = responses.attemptCount > 0,
            )
        }
        is DispatchFact.Retry ->
            SamplingRecoveryFact.Retry(
                position = position,
                attempt = entry.attempt,
                recoveryScope = entry.recoveryScope,
            )
        is DispatchFact.BusinessBoundary,
        is DispatchFact.Resume,
        is DispatchFact.AssistantFinal,
        is DispatchFact.CompletedSuccess,
        is DispatchFact.CompletedFailure,
        is DispatchFact.ContinuationFact,
        -> null
    }
}

/**
 * Captures the current `(F, h, revertClock)` fence at [frontier] and streams the active
 * post-boundary narrow dispatch tail directly into [SamplingRecoveryFolder].
 */
internal suspend fun KodexAgentStorage.streamSamplingRecoveryAt(
    frontier: MainTrackFrontier,
    target: SamplingTargetIdentity,
    maxRetries: Int = SAMPLING_MAX_RECOVERY_RETRIES,
    pageSize: Int = DispatchReadPaging.DefaultPageSize,
    requireExactHead: Boolean = true,
): SamplingRecoveryStreamResult {
    val fence = captureDispatchReadFence(frontier)
    return streamSamplingRecoveryAt(
        fence = fence,
        target = target,
        maxRetries = maxRetries,
        pageSize = pageSize,
        requireExactHead = requireExactHead,
    )
}

/** Convenience overload deriving [SamplingTargetIdentity] from [settings]. */
internal suspend fun KodexAgentStorage.streamSamplingRecoveryAt(
    frontier: MainTrackFrontier,
    settings: KodexAgentSettings,
    maxRetries: Int = SAMPLING_MAX_RECOVERY_RETRIES,
    pageSize: Int = DispatchReadPaging.DefaultPageSize,
    requireExactHead: Boolean = true,
): SamplingRecoveryStreamResult = streamSamplingRecoveryAt(
    frontier = frontier,
    target = SamplingTargetIdentity.fromSettings(settings),
    maxRetries = maxRetries,
    pageSize = pageSize,
    requireExactHead = requireExactHead,
)

/** Convenience overload for callers that already froze [headIndex] at [frontier]. */
internal suspend fun KodexAgentStorage.streamSamplingRecoveryAt(
    frontier: MainTrackFrontier,
    headIndex: Long,
    target: SamplingTargetIdentity,
    maxRetries: Int = SAMPLING_MAX_RECOVERY_RETRIES,
    pageSize: Int = DispatchReadPaging.DefaultPageSize,
    requireExactHead: Boolean = true,
): SamplingRecoveryStreamResult = streamSamplingRecoveryAt(
    fence = DispatchReadFence(frontier, TimelineHead(frontier.revertClock, headIndex)),
    target = target,
    maxRetries = maxRetries,
    pageSize = pageSize,
    requireExactHead = requireExactHead,
)

/**
 * Bounded paged stream (`O(log N + L)`) over [KodexAgentStorage.readDispatchFactPage] at frozen [fence]:
 * 1. Reads the newest page (`Last`) of [DispatchFactKind.SamplingTail] to locate the latest real
 *    segment boundary. If found on page 1 (or history fits in page 1), feeds the already-loaded
 *    post-boundary slice without a second pass and resolves the baseline settings snapshot at or
 *    before the boundary (reusing page 1 if present, else a single `O(log N)` seek).
 * 2. If the boundary lies deeper than page 1, continues bounded backward pages over
 *    [SamplingRecoveryBoundaryLocateKinds] without retaining prior pages, resolves the single
 *    baseline settings snapshot at or before the boundary, then streams forward pages over
 *    [SamplingRecoveryForwardKinds] from `afterExclusive = boundary?.position` to `fence.head`,
 *    feeding each projected fact straight into [SamplingRecoveryFolder].
 * 3. Re-verifies [fence] (`F`, `h`, and `revertClock`) before returning.
 */
internal suspend fun KodexAgentStorage.streamSamplingRecoveryAt(
    fence: DispatchReadFence,
    target: SamplingTargetIdentity,
    maxRetries: Int = SAMPLING_MAX_RECOVERY_RETRIES,
    pageSize: Int = DispatchReadPaging.DefaultPageSize,
    requireExactHead: Boolean = true,
): SamplingRecoveryStreamResult {
    require(target.protocol.isBuiltIn) {
        "Sampling recovery stream applies only to built-in protocols, not ${target.protocol}."
    }
    require(maxRetries >= 0) { "maxRetries must be non-negative: $maxRetries." }
    require(pageSize in 1..DispatchReadPaging.MaxPageSize) {
        "pageSize $pageSize must be in 1..${DispatchReadPaging.MaxPageSize}."
    }

    val firstPage = readDispatchFactPage(
        through = fence.head,
        kinds = DispatchFactKind.SamplingTail,
        afterExclusive = null,
        throughPartIndex = Int.MAX_VALUE,
        limit = pageSize,
        direction = CommitGroupPageDirection.Last,
    )

    var firstPageBoundaryIdx = -1
    var boundary: SamplingRecoveryBoundary? = null
    for (i in firstPage.items.indices.reversed()) {
        val candidate = firstPage.items[i].toSamplingRecoveryBoundaryOrNull()
        if (candidate != null) {
            firstPageBoundaryIdx = i
            boundary = candidate
            break
        }
    }

    if (boundary != null || !firstPage.hasMore) {
        val baselineSettings = resolveBaselineSettingsFromFirstPageOrStorage(
            head = fence.head,
            firstPageItems = firstPage.items,
            firstPageHasMore = firstPage.hasMore,
            boundary = boundary,
            boundaryIndex = firstPageBoundaryIdx,
        )
        val folder = SamplingRecoveryFolder(
            target = target,
            baselineTarget = baselineSettings?.target,
            maxRetries = maxRetries,
        )
        var activeSettings: SamplingRecoveryBaselineSettings? = baselineSettings
        var latestPrivateBinding: CompactionPrivateBinding? = boundary?.modelSuccessPrivateBinding
        val startIdx = if (boundary != null) firstPageBoundaryIdx + 1 else 0
        for (i in startIdx until firstPage.items.size) {
            val row = firstPage.items[i]
            when (val entry = row.fact) {
                is DispatchFact.Settings -> activeSettings = row.toBaselineSettings(entry)
                is DispatchFact.ProviderResponse -> entry.privateBinding?.let { latestPrivateBinding = it }
                else -> Unit
            }
            row.toSamplingRecoveryFactOrNull()?.let(folder::feed)
        }
        verifyDispatchReadFence(fence, requireExactHead = requireExactHead)
        return SamplingRecoveryStreamResult(
            fence = fence,
            target = target,
            boundary = boundary,
            baselineSettings = baselineSettings,
            activeSettings = activeSettings,
            latestPrivateBinding = latestPrivateBinding,
            evidence = folder.build(),
        )
    }

    check(firstPage.items.isNotEmpty()) {
        "DispatchFactPage reported hasMore=true with an empty item list for limit=$pageSize."
    }
    val oldestFirstPage = firstPage.items.first().position
    val nextBackward = oldestFirstPage.previousPositionOrNull()
    if (nextBackward != null) {
        forEachDispatchFactPageBackward(
            through = TimelineHead(fence.head.revertClock, nextBackward.commitIndex),
            kinds = SamplingRecoveryBoundaryLocateKinds,
            afterExclusive = null,
            throughPartIndex = nextBackward.partIndex,
            pageSize = pageSize,
            fence = null,
        ) { backPage ->
            for (i in backPage.items.indices.reversed()) {
                val candidate = backPage.items[i].toSamplingRecoveryBoundaryOrNull()
                if (candidate != null) {
                    boundary = candidate
                    return@forEachDispatchFactPageBackward false
                }
            }
            true
        }
    }

    val locatedBoundary = boundary
    val baselineSettings = locatedBoundary?.let { b ->
        readBaselineSettingsFactAt(
            through = TimelineHead(fence.head.revertClock, b.position.commitIndex),
            throughPartIndex = b.position.partIndex,
        )?.toBaselineSettingsOrNull()
    }

    val folder = SamplingRecoveryFolder(
        target = target,
        baselineTarget = baselineSettings?.target,
        maxRetries = maxRetries,
    )
    var activeSettings: SamplingRecoveryBaselineSettings? = baselineSettings
    var latestPrivateBinding: CompactionPrivateBinding? = locatedBoundary?.modelSuccessPrivateBinding

    forEachDispatchFactPageForward(
        through = fence.head,
        kinds = SamplingRecoveryForwardKinds,
        afterExclusive = locatedBoundary?.position,
        throughPartIndex = Int.MAX_VALUE,
        pageSize = pageSize,
        fence = fence,
        requireExactHead = requireExactHead,
    ) { forwardPage ->
        for (row in forwardPage.items) {
            when (val entry = row.fact) {
                is DispatchFact.Settings -> activeSettings = row.toBaselineSettings(entry)
                is DispatchFact.ProviderResponse -> entry.privateBinding?.let { latestPrivateBinding = it }
                else -> Unit
            }
            row.toSamplingRecoveryFactOrNull()?.let(folder::feed)
        }
        true
    }

    return SamplingRecoveryStreamResult(
        fence = fence,
        target = target,
        boundary = locatedBoundary,
        baselineSettings = baselineSettings,
        activeSettings = activeSettings,
        latestPrivateBinding = latestPrivateBinding,
        evidence = folder.build(),
    )
}

private suspend fun KodexAgentStorage.resolveBaselineSettingsFromFirstPageOrStorage(
    head: TimelineHead,
    firstPageItems: List<DispatchFactRow>,
    firstPageHasMore: Boolean,
    boundary: SamplingRecoveryBoundary?,
    boundaryIndex: Int,
): SamplingRecoveryBaselineSettings? {
    if (boundary == null) return null
    for (i in boundaryIndex downTo 0) {
        val row = firstPageItems[i]
        val settings = row.fact as? DispatchFact.Settings ?: continue
        return row.toBaselineSettings(settings)
    }
    if (!firstPageHasMore) return null
    return readBaselineSettingsFactAt(
        through = TimelineHead(head.revertClock, boundary.position.commitIndex),
        throughPartIndex = boundary.position.partIndex,
    )?.toBaselineSettingsOrNull()
}

private fun DispatchFactRow.toBaselineSettings(
    settings: DispatchFact.Settings,
): SamplingRecoveryBaselineSettings = SamplingRecoveryBaselineSettings(
    row = this,
    settings = settings,
    target = settings.toSamplingTargetIdentity(),
)

private fun DispatchFactRow.toBaselineSettingsOrNull(): SamplingRecoveryBaselineSettings? {
    val settings = fact as? DispatchFact.Settings ?: return null
    return toBaselineSettings(settings)
}
