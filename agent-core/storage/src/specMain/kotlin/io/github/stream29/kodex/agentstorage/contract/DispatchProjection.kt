package io.github.stream29.kodex.agentstorage.contract

import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCommit
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCwd
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentRunnerSettings
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.ArchivedLog
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AssistantMessage
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.CommitType
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.CompactionPoint
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.CompactionPrivateBinding
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.Completed
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.Continuation
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.HistoryPosition
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.IndexEvent
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.KodexAgentSettings
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.LlmConfig
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.LlmRequestMeta
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.Recorded
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.RecordedLlmConfig
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.ResponsesRequestDiagnostics
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.Resume
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.ResumeReason
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.Snapshot
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableGeminiModelSteps
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableReasoning
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableResponsesObservation
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableRetry
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableScriptRunExitedEvent
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.TurnAbortReason
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.UnknownWork
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.Work

/** Bounded paging defaults for narrow dispatch-recovery and ACP continuation reads. */
public object DispatchReadPaging {
    public const val DefaultPageSize: Int = 64
    public const val MaxPageSize: Int = 256
}

/** Exact part coordinate and coarse [CommitType] inside one atomic commit group. */
public data class CommitGroupPart(
    public val partIndex: Int,
    public val commitType: CommitType,
) {
    init {
        require(partIndex >= 0) { "CommitGroupPart.partIndex must be non-negative: $partIndex." }
    }
}

private val BusinessBoundaryCommitTypes: Set<CommitType> = setOf(
    CommitType.IndexEventSteer,
    CommitType.WorkEvent,
)

private val ResumeCommitTypes: Set<CommitType> = setOf(
    CommitType.Resume,
)

private val SettingsCommitTypes: Set<CommitType> = setOf(
    CommitType.SnapshotLlmSettings,
)

private val RequestOutcomeCommitTypes: Set<CommitType> = setOf(
    CommitType.LogProviderRequest,
    CommitType.LogOther,
    CommitType.AssistantMessageFinal,
    CommitType.CompletedSuccess,
    CommitType.CompletedFailure,
)

private val ContinuationCommitTypes: Set<CommitType> = setOf(
    CommitType.Continuation,
)

/**
 * Coarse narrow-fact categories for [KodexAgentStorage.readDispatchFactPage].
 *
 * Each category maps directly to indexed [CommitType] values so backends can apply bounds,
 * commit types, and leaf payload discriminators before projecting narrow fields—never fetching
 * or decoding checkpoints, completed tools, message contents, Gemini wire steps, or settings
 * instructions/option catalogs.
 */
public enum class DispatchFactKind {
    /**
     * Real inbound business events (`IndexEvent.Steer` excluding `TurnAborted`, plus `Work.Event`)
     * and `IndexEvent.Steer.TurnAborted` (distinguished by [DispatchFact.BusinessBoundary.Kind]).
     */
    BusinessBoundary,

    /** `Resume` parts with their [ResumeReason] and exact part-level `source_event_id`. */
    Resume,

    /** `Snapshot.LlmSettings` minimal execution identity (`cwd`, `providerConfig`, ACP frozen default). */
    Settings,

    /**
     * Provider requests, observations, retries, and terminal turn outcomes:
     * `Log.ProviderRequest.Response` (excluding `Usage`), `Log.Other.ResponsesObservation`,
     * `Log.Other.Retry` (excluding `GeminiModelSteps` and `ArchivedLog`),
     * `AssistantMessage.Final` (`alert_kind` only), `Completed.Success`, and
     * `Completed.Failure` (`abort_reason` only).
     */
    RequestOutcome,

    /** `Continuation` parts (ACP `C`/`H`, `Invalid`, or non-ACP `Other`) with same-group structure. */
    Continuation;

    public val coarseCommitTypes: Set<CommitType>
        get() = when (this) {
            BusinessBoundary -> BusinessBoundaryCommitTypes
            Resume -> ResumeCommitTypes
            Settings -> SettingsCommitTypes
            RequestOutcome -> RequestOutcomeCommitTypes
            Continuation -> ContinuationCommitTypes
        }

    public companion object {
        /** Narrow fact categories needed by built-in sampling tail recovery (`D3.1 §2`). */
        public val SamplingTail: Set<DispatchFactKind> = setOf(
            BusinessBoundary,
            Resume,
            Settings,
            RequestOutcome,
        )

        /** Narrow fact category for ACP continuation `C` projection using the `Continuation` type index. */
        public val AcpContinuationOnly: Set<DispatchFactKind> = setOf(
            Continuation,
        )

        /** All narrow dispatch-fact categories. */
        public val All: Set<DispatchFactKind> = entries.toSet()
    }
}

public fun Set<DispatchFactKind>.toCoarseCommitTypes(): Set<CommitType> =
    if (isEmpty()) emptySet() else flatMapTo(LinkedHashSet()) { it.coarseCommitTypes }

/** Minimal scalar diagnostic identity of a provider request without loading transport attempt details. */
public data class DispatchRequestDiagnostics(
    public val logicalRequestId: String,
    public val providerId: String,
    public val startedAt: String,
    public val outcome: String,
    public val reason: String? = null,
    public val attemptCount: Int = 0,
) {
    init {
        require(attemptCount >= 0) { "DispatchRequestDiagnostics.attemptCount must be non-negative: $attemptCount." }
    }
}

/**
 * Typed narrow fact projected from a single real commit part without decoding full historical
 * bodies, checkpoints, or completed tools. Carries factual storage data only; provider recovery
 * and eligibility rules belong exclusively in provider consumers.
 */
public sealed interface DispatchFact {
    public val commitType: CommitType
    public val kind: DispatchFactKind

    /** Inbound business event or turn-abort marker without message or event payload bodies. */
    public data class BusinessBoundary(
        public val boundaryKind: Kind,
    ) : DispatchFact {
        override val commitType: CommitType
            get() = when (boundaryKind) {
                Kind.SteerInput, Kind.TurnAborted -> CommitType.IndexEventSteer
                Kind.WorkEvent -> CommitType.WorkEvent
            }

        override val kind: DispatchFactKind get() = DispatchFactKind.BusinessBoundary

        public enum class Kind {
            /** Real inbound `IndexEvent.Steer` excluding `IndexEvent.Steer.TurnAborted`. */
            SteerInput,

            /** `IndexEvent.Steer.TurnAborted` — abort marker, not a refreshing business input. */
            TurnAborted,

            /** `Work.Event` (`DynamicEventObserved`, `AwaitTimedOut`, `TerminalExited`). */
            WorkEvent,
        }
    }

    /** `Resume` part carrying its [reason] and exact part-level `source_event_id` column value. */
    public data class Resume(
        public val reason: ResumeReason?,
        public val sourceEventId: String?,
    ) : DispatchFact {
        override val commitType: CommitType get() = CommitType.Resume
        override val kind: DispatchFactKind get() = DispatchFactKind.Resume
    }

    /**
     * Minimal execution-target identity extracted from `Snapshot.LlmSettings`, omitting
     * `instructions`, `goal`, `lastKnownConfigOptions`, and non-identity presentation fields.
     */
    public data class Settings(
        public val cwd: AgentCwd,
        public val providerConfig: RecordedLlmConfig,
        public val acpFrozenDefaultModel: String? = null,
    ) : DispatchFact {
        override val commitType: CommitType get() = CommitType.SnapshotLlmSettings
        override val kind: DispatchFactKind get() = DispatchFactKind.Settings

        init {
            require(acpFrozenDefaultModel == null || (providerConfig as? Recorded.Current)?.value is LlmConfig.Acp) {
                "acpFrozenDefaultModel is only valid for ACP settings."
            }
        }
    }

    /** `Log.ProviderRequest.Response` narrow facts (excludes `Log.ProviderRequest.Usage`). */
    public data class ProviderResponse(
        public val timingScope: LlmRequestMeta.ResponseTimingScope,
        public val requestedModel: String? = null,
        public val diagnostics: DispatchRequestDiagnostics? = null,
        public val privateBinding: CompactionPrivateBinding? = null,
    ) : DispatchFact {
        override val commitType: CommitType get() = CommitType.LogProviderRequest
        override val kind: DispatchFactKind get() = DispatchFactKind.RequestOutcome
    }

    /** `Log.Other.ResponsesObservation` narrow diagnostics without full attempt records. */
    public data class ResponsesObservation(
        public val requestedModel: String? = null,
        public val diagnostics: DispatchRequestDiagnostics? = null,
    ) : DispatchFact {
        override val commitType: CommitType get() = CommitType.LogOther
        override val kind: DispatchFactKind get() = DispatchFactKind.RequestOutcome
    }

    /** `Log.Other.Retry` narrow attempt counter and scope without diagnostic prose. */
    public data class Retry(
        public val attempt: Int,
        public val recoveryScope: String? = null,
    ) : DispatchFact {
        override val commitType: CommitType get() = CommitType.LogOther
        override val kind: DispatchFactKind get() = DispatchFactKind.RequestOutcome
    }

    /** `AssistantMessage.Final` alert discriminator only, without message content. */
    public data class AssistantFinal(
        public val alertKind: String? = null,
    ) : DispatchFact {
        override val commitType: CommitType get() = CommitType.AssistantMessageFinal
        override val kind: DispatchFactKind get() = DispatchFactKind.RequestOutcome
    }

    /** `Completed.Success` marker. */
    public data object CompletedSuccess : DispatchFact {
        override val commitType: CommitType get() = CommitType.CompletedSuccess
        override val kind: DispatchFactKind get() = DispatchFactKind.RequestOutcome
    }

    /** `Completed.Failure` abort classification only, without failure message text. */
    public data class CompletedFailure(
        public val abortReason: TurnAbortReason? = null,
    ) : DispatchFact {
        override val commitType: CommitType get() = CommitType.CompletedFailure
        override val kind: DispatchFactKind get() = DispatchFactKind.RequestOutcome
    }

    /** Narrow `Continuation` facts distinguishing ACP `C`/`H`, `Invalid`, and non-ACP cursors. */
    public sealed interface ContinuationFact : DispatchFact {
        override val commitType: CommitType get() = CommitType.Continuation
        override val kind: DispatchFactKind get() = DispatchFactKind.Continuation

        /**
         * Preserves exact `Continuation.Acp` binding, watermark, and `waitingForAskIds` tri-state
         * (`null` legacy, empty dispatch `C`, non-empty handover `H`).
         */
        public data class Acp(
            public val cursor: Continuation.Acp,
        ) : ContinuationFact

        /** Explicit invalidation cursor with its original `reason` and `historyUpperBound`. */
        public data class Invalid(
            public val cursor: Continuation.Invalid,
        ) : ContinuationFact

        /** Non-ACP continuation transition without loading provider tokens or digests. */
        public data class Other(
            public val protocol: OtherProtocol,
        ) : ContinuationFact

        public enum class OtherProtocol {
            Responses,
            Gemini,
        }
    }
}

/**
 * One projected narrow fact tied to its exact real part [position] and the complete intra-group
 * part layout [groupParts] of `position.commitIndex`.
 *
 * [groupParts] always reflects the full atomic commit group at `position.commitIndex` in strictly
 * ascending `partIndex` order—independent of pagination bounds or selected [DispatchFactKind]s—so
 * consumers can distinguish standalone parts from compaction copies or switch/settlement groups
 * without conflating parts with whole groups or decoding sibling payloads.
 */
public data class DispatchFactRow(
    public val position: HistoryPosition,
    public val fact: DispatchFact,
    public val groupParts: List<CommitGroupPart>,
) {
    public val commitIndex: Long get() = position.commitIndex
    public val partIndex: Int get() = position.partIndex
    public val commitType: CommitType get() = fact.commitType

    init {
        require(groupParts.isNotEmpty()) {
            "DispatchFactRow at $position must include its commit group's part layout."
        }
        var previousPartIndex = -1
        var containsSelf = false
        for (part in groupParts) {
            require(part.partIndex > previousPartIndex) {
                "DispatchFactRow.groupParts at $position must be strictly ascending by partIndex."
            }
            previousPartIndex = part.partIndex
            if (part.partIndex == position.partIndex) {
                require(part.commitType == fact.commitType) {
                    "DispatchFactRow at $position has groupPart commitType ${part.commitType}, expected ${fact.commitType}."
                }
                containsSelf = true
            }
        }
        require(containsSelf) {
            "DispatchFactRow.groupParts at $position must contain (${position.partIndex}, ${fact.commitType})."
        }
    }
}

/**
 * One bounded page of narrow [DispatchFactRow] values in strictly ascending `(commitIndex, partIndex)`
 * order. [hasMore] reports whether another matching part exists in the requested interval beyond the
 * selected limit (`CommitGroupPageDirection.First` probes the newer side; `Last` probes the older side).
 */
public data class DispatchFactPage(
    public val items: List<DispatchFactRow>,
    public val hasMore: Boolean,
) {
    init {
        for (i in 1 until items.size) {
            require(items[i - 1].position < items[i].position) {
                "DispatchFactPage.items must be strictly ascending by position: " +
                    "${items[i - 1].position} then ${items[i].position}."
            }
        }
    }
}

/**
 * Snapshot consistency fence `(F, h, revertClock)` verified across multi-page narrow dispatch reads.
 */
public data class DispatchReadFence(
    public val frontier: MainTrackFrontier,
    public val head: TimelineHead,
) {
    init {
        require(head.revertClock == frontier.revertClock) {
            "DispatchReadFence revertClock mismatch: frontier=${frontier.revertClock.value}, head=${head.revertClock.value}."
        }
        require(head.headIndex >= frontier.mainTrackIndex) {
            "DispatchReadFence headIndex ${head.headIndex} precedes frontier mainTrackIndex ${frontier.mainTrackIndex}."
        }
    }
}

public fun ResponsesRequestDiagnostics.toDispatchRequestDiagnostics(): DispatchRequestDiagnostics =
    DispatchRequestDiagnostics(
        logicalRequestId = logicalRequestId,
        providerId = providerId,
        startedAt = startedAt,
        outcome = outcome,
        reason = reason,
        attemptCount = attempts.size,
    )

/**
 * Canonical pure projection of a single [AgentCommit] into its minimal [DispatchFact], or `null`
 * for commit types/subtypes excluded from narrow dispatch recovery (`Usage`, `GeminiModelSteps`,
 * `ArchivedLog`, `CompactionPoint`, `Work.CompletedTool`, `IndexEvent.NoSteer`, etc.).
 */
public fun AgentCommit.toDispatchFactOrNull(sourceEventId: String? = null): DispatchFact? = when (this) {
    is IndexEvent.Steer.TurnAborted ->
        DispatchFact.BusinessBoundary(DispatchFact.BusinessBoundary.Kind.TurnAborted)
    is IndexEvent.Steer ->
        DispatchFact.BusinessBoundary(DispatchFact.BusinessBoundary.Kind.SteerInput)
    is StableScriptRunExitedEvent, is Work.Event ->
        DispatchFact.BusinessBoundary(DispatchFact.BusinessBoundary.Kind.WorkEvent)
    is Resume ->
        DispatchFact.Resume(reason = reason, sourceEventId = sourceEventId)
    is KodexAgentSettings ->
        DispatchFact.Settings(
            cwd = cwd,
            providerConfig = runner.providerConfig,
            acpFrozenDefaultModel = (runner as? AgentRunnerSettings.Acp)?.frozenDefaultModel,
        )
    is LlmRequestMeta.Response ->
        DispatchFact.ProviderResponse(
            timingScope = timingScope,
            requestedModel = diagnostics?.requestedModel,
            diagnostics = diagnostics?.responses?.toDispatchRequestDiagnostics(),
            privateBinding = privateBinding,
        )
    is LlmRequestMeta.Usage -> null
    is StableResponsesObservation ->
        DispatchFact.ResponsesObservation(
            requestedModel = diagnostics.requestedModel,
            diagnostics = diagnostics.responses?.toDispatchRequestDiagnostics(),
        )
    is StableRetry ->
        DispatchFact.Retry(attempt = attempt, recoveryScope = recoveryScope)
    is AssistantMessage.Final ->
        DispatchFact.AssistantFinal(alertKind = alertKind)
    is Completed.Success ->
        DispatchFact.CompletedSuccess
    is Completed.Failure ->
        DispatchFact.CompletedFailure(abortReason = abortReason)
    is Continuation.Acp ->
        DispatchFact.ContinuationFact.Acp(this)
    is Continuation.Invalid ->
        DispatchFact.ContinuationFact.Invalid(this)
    is Continuation.Responses ->
        DispatchFact.ContinuationFact.Other(DispatchFact.ContinuationFact.OtherProtocol.Responses)
    is Continuation.Gemini ->
        DispatchFact.ContinuationFact.Other(DispatchFact.ContinuationFact.OtherProtocol.Gemini)
    is IndexEvent.NoSteer,
    is AssistantMessage.Commentary,
    is CompactionPoint,
    is AgentCommit.CompletedTool,
    is StableReasoning,
    is UnknownWork,
    is Snapshot.PendingTools,
    is Snapshot.AskUser,
    is StableGeminiModelSteps,
    is ArchivedLog,
    -> null
}

/**
 * Computes the effective inclusive upper [HistoryPosition] after clamping [through] to
 * [actualHeadIndex], returning `null` when the requested half-open interval is empty.
 */
public fun clampDispatchReadUpperBound(
    through: TimelineHead,
    actualHeadIndex: Long,
    afterExclusive: HistoryPosition? = null,
    throughPartIndex: Int = Int.MAX_VALUE,
): HistoryPosition? {
    require(actualHeadIndex >= 0L) { "actualHeadIndex must be non-negative: $actualHeadIndex." }
    require(throughPartIndex >= 0) { "throughPartIndex must be non-negative: $throughPartIndex." }
    val upper = minOf(through.headIndex, actualHeadIndex)
    if (upper <= 0L) return null
    val lastPart = if (upper == through.headIndex) throughPartIndex else Int.MAX_VALUE
    val last = HistoryPosition(upper, lastPart)
    if (afterExclusive != null && afterExclusive >= last) return null
    return last
}

/**
 * Captures the current head `h` while verifying [expectedFrontier] (`revertClock`, `turnClock`,
 * and `mainTrackIndex`) so subsequent multi-page narrow reads can fence against drift.
 *
 * @throws RevertClockMismatchException if the revert clock differs from [expectedFrontier.revertClock].
 * @throws MainTrackFrontierMismatchException if the frontier differs from [expectedFrontier].
 */
public expect suspend fun KodexAgentStorage.captureDispatchReadFence(
    expectedFrontier: MainTrackFrontier,
): DispatchReadFence

/**
 * Re-reads the storage's current frontier and head and verifies that [fence] (`F`, `h`, and
 * `revertClock`) did not drift across a multi-page narrow read.
 *
 * When [requireExactHead] is `true` (default), any head advance—including non-main-track dispatch
 * logs—throws [MainTrackFrontierMismatchException]. When `false`, only `revertClock`, `turnClock`,
 * and `mainTrackIndex` must match exactly while `actualHead.headIndex >= fence.head.headIndex`.
 *
 * @throws RevertClockMismatchException if the revert clock drifted.
 * @throws MainTrackFrontierMismatchException if the frontier or head drifted.
 */
public expect suspend fun KodexAgentStorage.verifyDispatchReadFence(
    fence: DispatchReadFence,
    requireExactHead: Boolean = true,
)

/**
 * Reads the single latest narrow [DispatchFact.Settings] row at or before `(through.headIndex, throughPartIndex)`,
 * fenced to [through.revertClock] even when the interval is empty.
 */
public expect suspend fun KodexAgentStorage.readBaselineSettingsFactAt(
    through: TimelineHead,
    throughPartIndex: Int = Int.MAX_VALUE,
): DispatchFactRow?

/**
 * Streams bounded forward pages of narrow dispatch facts in `(afterExclusive, (through.headIndex, throughPartIndex)]`
 * using exact part-level cursors (`page.items.last().position`). Stops when exhausted or when [onPage]
 * returns `false`. When [fence] is provided, verifies [verifyDispatchReadFence] before returning.
 */
public expect suspend fun KodexAgentStorage.forEachDispatchFactPageForward(
    through: TimelineHead,
    kinds: Set<DispatchFactKind>,
    afterExclusive: HistoryPosition? = null,
    throughPartIndex: Int = Int.MAX_VALUE,
    pageSize: Int = DispatchReadPaging.DefaultPageSize,
    fence: DispatchReadFence? = null,
    requireExactHead: Boolean = true,
    onPage: suspend (DispatchFactPage) -> Boolean,
)

/**
 * Streams bounded backward pages of narrow dispatch facts in `(afterExclusive, (through.headIndex, throughPartIndex)]`
 * using exact part-level predecessor stepping (`page.items.first().position.previousPositionOrNull()`).
 * Each page's `items` remain in ascending `(commitIndex, partIndex)` order. Stops when exhausted,
 * when reaching [afterExclusive], or when [onPage] returns `false`. When [fence] is provided,
 * verifies [verifyDispatchReadFence] before returning.
 */
public expect suspend fun KodexAgentStorage.forEachDispatchFactPageBackward(
    through: TimelineHead,
    kinds: Set<DispatchFactKind>,
    afterExclusive: HistoryPosition? = null,
    throughPartIndex: Int = Int.MAX_VALUE,
    pageSize: Int = DispatchReadPaging.DefaultPageSize,
    fence: DispatchReadFence? = null,
    requireExactHead: Boolean = true,
    onPage: suspend (DispatchFactPage) -> Boolean,
)
