package io.github.stream29.kodex.provider.llm

import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCwd
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentRunnerSettings
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.HistoryPosition
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.KodexAgentSettings
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.LlmConfig
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.Recorded
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.RecordedLlmConfig
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.ResponsesRequestDiagnostics
import io.github.stream29.kodex.provider.llm.gemini.GEMINI_PURE_DISPATCH
import io.github.stream29.kodex.provider.llm.gemini.GEMINI_STORED_DISPATCH

internal const val SAMPLING_MAX_RECOVERY_RETRIES: Int = 6

/** D2-C foreground immutable branch proof recorded in [ResponsesRequestDiagnostics.reason]. */
internal const val RESPONSES_BRANCH_PROVEN_REASON: String = "D2:branch:v1"

/** D2-C explicit unproven/stateful marker recorded in [ResponsesRequestDiagnostics.reason]. */
internal const val RESPONSES_BRANCH_UNPROVEN_REASON: String = "D2:unproven:v1"

/** Prefix of `StableRetry.recoveryScope` pairing a planned Responses retry to the latest dispatch. */
internal const val RESPONSES_RETRY_SCOPE_PREFIX: String = "responses-retry:"

internal enum class RemoteEffectMutability { Pure, Stateful }

internal sealed interface SamplingRecoveryDecision {
    data class Proceed(val initialRetries: Int) : SamplingRecoveryDecision
    data class FenceRemoteUnconfirmed(val requestIds: List<String>) : SamplingRecoveryDecision
    data class FenceBudgetExhausted(val attempts: Int, val maxRetries: Int) : SamplingRecoveryDecision
}

internal fun SamplingRecoveryDecision.requireRetries(provider: String): Int = when (this) {
    is SamplingRecoveryDecision.Proceed -> initialRetries
    is SamplingRecoveryDecision.FenceRemoteUnconfirmed -> error(
        "$provider request history contains unconfirmed dispatches (${requestIds.joinToString()}); " +
            "the remote outcome is unknown. The request was not resent. Verify before explicitly resuming.",
    )
    is SamplingRecoveryDecision.FenceBudgetExhausted -> error(
        "$provider recovery budget exhausted after $attempts attempts (maximum $maxRetries retries). " +
            "Send new input or explicitly resume to continue.",
    )
}

internal fun responsesRetryScope(logicalRequestId: String): String {
    require(logicalRequestId.isNotBlank()) { "Responses logical request ID must not be blank." }
    return "$RESPONSES_RETRY_SCOPE_PREFIX$logicalRequestId"
}

internal fun responsesRetryLogicalIdOrNull(recoveryScope: String?): String? =
    recoveryScope?.takeIf { it.startsWith(RESPONSES_RETRY_SCOPE_PREFIX) }
        ?.removePrefix(RESPONSES_RETRY_SCOPE_PREFIX)
        ?.takeIf(String::isNotBlank)

internal fun isTrustedSuccessOutcome(outcome: String?): Boolean =
    outcome == "Success" || outcome == "Gemini:Success"

internal fun isGeminiForegroundDispatchMarker(reason: String?): Boolean =
    reason == GEMINI_PURE_DISPATCH || reason == GEMINI_STORED_DISPATCH

internal fun isLegacyResponsesExitDispatchPending(
    outcome: String,
    reason: String?,
    hasAttempts: Boolean,
): Boolean = outcome == "DispatchPending" && (hasAttempts || reason == "Preempted")

internal fun isLegacyResponsesExitDispatchPending(diagnostics: ResponsesRequestDiagnostics): Boolean =
    isLegacyResponsesExitDispatchPending(
        outcome = diagnostics.outcome,
        reason = diagnostics.reason,
        hasAttempts = diagnostics.attempts.isNotEmpty(),
    )

internal enum class SamplingProtocolFamily {
    Codex,
    DeepSeek,
    LegacyResponses,
    Gemini,
    Acp;

    val isResponses: Boolean
        get() = this == Codex || this == DeepSeek || this == LegacyResponses

    val isBuiltIn: Boolean
        get() = isResponses || this == Gemini
}

/**
 * Target identity used to isolate built-in sampling attempts across switches (`A -> B -> A`).
 *
 * Non-target snapshot fields such as `windowNumber`, `windowId`, `turnId`, `pausedThrough`,
 * `privateInvalidThrough`, reasoning effort, and service tier do not create a new target.
 * Pre-family [SamplingProtocolFamily.LegacyResponses] conservatively matches both Codex and
 * DeepSeek when `(providerId, model, cwd)` match (never treated as a different target), while
 * failing closed on unconfirmed dispatches due to missing protocol-family proof.
 */
internal data class SamplingTargetIdentity(
    val protocol: SamplingProtocolFamily,
    val providerId: String,
    val model: String?,
    val cwd: AgentCwd,
) {
    init {
        require(providerId.isNotBlank()) { "Sampling target providerId must not be blank." }
        require(model == null || model.isNotBlank()) { "Sampling target model must not be blank when present." }
    }

    fun matches(other: SamplingTargetIdentity): Boolean {
        if (providerId != other.providerId || model != other.model || cwd != other.cwd) return false
        return protocol == other.protocol ||
            (protocol.isResponses && other.protocol.isResponses &&
                (protocol == SamplingProtocolFamily.LegacyResponses ||
                    other.protocol == SamplingProtocolFamily.LegacyResponses))
    }

    companion object {
        fun fromRecordedConfig(
            cwd: AgentCwd,
            providerConfig: RecordedLlmConfig,
            acpFrozenDefaultModel: String? = null,
        ): SamplingTargetIdentity = when (providerConfig) {
            is Recorded.Current -> when (val config = providerConfig.value) {
                is LlmConfig.Codex -> SamplingTargetIdentity(
                    protocol = SamplingProtocolFamily.Codex,
                    providerId = config.providerId,
                    model = config.model.value,
                    cwd = cwd,
                )
                is LlmConfig.DeepSeek -> SamplingTargetIdentity(
                    protocol = SamplingProtocolFamily.DeepSeek,
                    providerId = config.providerId,
                    model = config.model.value,
                    cwd = cwd,
                )
                is LlmConfig.Gemini -> SamplingTargetIdentity(
                    protocol = SamplingProtocolFamily.Gemini,
                    providerId = config.providerId,
                    model = config.model.value,
                    cwd = cwd,
                )
                is LlmConfig.Acp -> SamplingTargetIdentity(
                    protocol = SamplingProtocolFamily.Acp,
                    providerId = config.clientConfigId,
                    model = config.overrides["model"]?.takeIf(String::isNotBlank)
                        ?: acpFrozenDefaultModel?.takeIf(String::isNotBlank),
                    cwd = cwd,
                )
            }
            is Recorded.Legacy -> SamplingTargetIdentity(
                protocol = SamplingProtocolFamily.LegacyResponses,
                providerId = providerConfig.value.providerId,
                model = providerConfig.value.model.value,
                cwd = cwd,
            )
        }

        fun fromSettings(settings: KodexAgentSettings): SamplingTargetIdentity = fromRecordedConfig(
            cwd = settings.cwd,
            providerConfig = settings.runner.providerConfig,
            acpFrozenDefaultModel = (settings.runner as? AgentRunnerSettings.Acp)?.frozenDefaultModel,
        )
    }
}

internal enum class SamplingSegmentBoundaryReason {
    BusinessInput,
    IndependentResume,
    ModelSuccess,
}

/** Narrow facts fed in ascending [HistoryPosition] order into [SamplingRecoveryFolder]. */
internal sealed interface SamplingRecoveryFact {
    val position: HistoryPosition

    data class TargetChanged(
        override val position: HistoryPosition,
        val target: SamplingTargetIdentity,
    ) : SamplingRecoveryFact

    data class SegmentReset(
        override val position: HistoryPosition,
        val reason: SamplingSegmentBoundaryReason,
    ) : SamplingRecoveryFact

    data class Observation(
        override val position: HistoryPosition,
        val logicalRequestId: String,
        val outcome: String,
        val reason: String? = null,
        val providerId: String? = null,
        val requestedModel: String? = null,
        val hasAttempts: Boolean = false,
    ) : SamplingRecoveryFact {
        init {
            require(outcome.isNotBlank()) { "Observation outcome must not be blank." }
        }
    }

    data class Retry(
        override val position: HistoryPosition,
        val attempt: Int,
        val recoveryScope: String? = null,
    ) : SamplingRecoveryFact
}

/**
 * Reduced sampling evidence for one built-in [target] within the active post-boundary segment.
 *
 * Orthogonal to context compaction and target switching; carries no compaction-blocking predicate.
 */
internal data class SamplingEvidence(
    val target: SamplingTargetIdentity,
    val attempts: Int,
    val unconfirmed: Set<String>,
    val hasUnprovenDispatch: Boolean,
    val hasPairedRetryForLatestDispatch: Boolean,
    val hasUnpairedRetry: Boolean = false,
    private val fallbackFenceId: String? = null,
) {
    init {
        require(target.protocol.isBuiltIn) {
            "SamplingEvidence applies only to built-in protocols, not ${target.protocol}."
        }
        require(attempts >= 0) { "Sampling attempts must be non-negative: $attempts." }
    }

    fun decide(
        mutability: RemoteEffectMutability,
        maxRetries: Int = SAMPLING_MAX_RECOVERY_RETRIES,
    ): SamplingRecoveryDecision {
        require(maxRetries >= 0) { "maxRetries must be non-negative: $maxRetries." }
        if (attempts == 0 && !hasUnprovenDispatch && unconfirmed.isEmpty() && !hasUnpairedRetry) {
            return SamplingRecoveryDecision.Proceed(0)
        }
        val fenceIds = if (unconfirmed.isNotEmpty()) {
            unconfirmed.toList()
        } else {
            listOfNotNull(fallbackFenceId)
        }
        if (hasUnprovenDispatch || hasUnpairedRetry) {
            return SamplingRecoveryDecision.FenceRemoteUnconfirmed(fenceIds)
        }
        if (mutability == RemoteEffectMutability.Stateful && unconfirmed.isNotEmpty()) {
            return SamplingRecoveryDecision.FenceRemoteUnconfirmed(fenceIds)
        }
        if (attempts > maxRetries) {
            return SamplingRecoveryDecision.FenceBudgetExhausted(attempts, maxRetries)
        }
        return when {
            target.protocol.isResponses ->
                if (hasPairedRetryForLatestDispatch) {
                    SamplingRecoveryDecision.Proceed(attempts)
                } else {
                    SamplingRecoveryDecision.FenceRemoteUnconfirmed(fenceIds)
                }
            target.protocol == SamplingProtocolFamily.Gemini ->
                if (unconfirmed.isEmpty()) {
                    SamplingRecoveryDecision.Proceed(attempts)
                } else {
                    SamplingRecoveryDecision.FenceRemoteUnconfirmed(fenceIds)
                }
            else -> error("Unsupported built-in protocol: ${target.protocol}.")
        }
    }
}

/**
 * Single bounded streaming reducer for built-in (`Responses` / `Gemini`) sampling recovery.
 *
 * Retains only the current [activeTarget] and at most `maxRetries + 1` tracked request IDs
 * (7 for [SAMPLING_MAX_RECOVERY_RETRIES]) for [target]. Passing `baselineTarget = null` represents
 * missing baseline settings: compatible observations are still attributed to [target] (never
 * assumed to belong to a different generation) and fail closed as unproven.
 */
internal class SamplingRecoveryFolder(
    val target: SamplingTargetIdentity,
    baselineTarget: SamplingTargetIdentity? = null,
    val maxRetries: Int = SAMPLING_MAX_RECOVERY_RETRIES,
) {
    init {
        require(target.protocol.isBuiltIn) {
            "SamplingRecoveryFolder applies only to built-in protocols, not ${target.protocol}."
        }
        require(maxRetries >= 0) { "maxRetries must be non-negative: $maxRetries." }
    }

    private val idBound: Int = maxRetries + 1

    private var activeTarget: SamplingTargetIdentity? = baselineTarget
    private var lastPosition: HistoryPosition? = null

    private var attempts: Int = 0
    private var hasUnprovenDispatch: Boolean = false
    private var hasUnpairedRetry: Boolean = false
    private var fallbackFenceId: String? = null

    private var latestDispatchLogicalId: String? = null
    private var pairedRetryForLatestDispatch: Boolean = false

    private val seenDispatchIds = LinkedHashSet<String>()
    private val openPendingIds = LinkedHashSet<String>()
    private val permanentUnconfirmedIds = LinkedHashSet<String>()
    private val ignoredLogicalIds = LinkedHashSet<String>()

    private var pendingGeminiTransientId: String? = null
    private var pendingGeminiRetryPosition: HistoryPosition? = null

    val currentTarget: SamplingTargetIdentity?
        get() = activeTarget

    fun feedAll(facts: Iterable<SamplingRecoveryFact>) {
        for (fact in facts) {
            feed(fact)
        }
    }

    fun feed(fact: SamplingRecoveryFact) {
        val position = fact.position
        val previous = lastPosition
        require(previous == null || position > previous) {
            "Sampling recovery facts must be strictly ordered: $previous then $position."
        }
        lastPosition = position

        if (fact is SamplingRecoveryFact.SegmentReset ||
            (fact is SamplingRecoveryFact.Observation && isTrustedSuccessOutcome(fact.outcome))
        ) {
            resetSegment()
            return
        }

        if (fact is SamplingRecoveryFact.TargetChanged) {
            val pendingRetry = pendingGeminiRetryPosition
            if (pendingRetry != null &&
                (!fact.target.matches(target) || fact.position.commitIndex > pendingRetry.commitIndex)
            ) {
                flushPendingGeminiRetry()
            }
            if (!fact.target.matches(target)) {
                pendingGeminiTransientId = null
            }
            activeTarget = fact.target
            return
        }

        val pendingRetry = pendingGeminiRetryPosition
        if (pendingRetry != null && !pairsWithPendingGeminiRetry(fact)) {
            if (fact.position.commitIndex > pendingRetry.commitIndex || isRelevantToTarget(fact)) {
                flushPendingGeminiRetry()
            }
        }

        when (fact) {
            is SamplingRecoveryFact.Observation -> handleObservation(fact)
            is SamplingRecoveryFact.Retry -> handleRetry(fact)
            is SamplingRecoveryFact.TargetChanged, is SamplingRecoveryFact.SegmentReset -> Unit
        }
    }

    fun build(): SamplingEvidence {
        val trailingGeminiRetry = pendingGeminiRetryPosition
        val effectiveAttempts = if (trailingGeminiRetry != null) saturatingInc(attempts) else attempts
        val effectiveHasUnproven = hasUnprovenDispatch || trailingGeminiRetry != null
        val effectiveHasUnpaired = hasUnpairedRetry || trailingGeminiRetry != null
        val effectiveFallback = fallbackFenceId
            ?: trailingGeminiRetry?.let { "retry@${it.commitIndex}:${it.partIndex}" }
        val unconfirmed = LinkedHashSet<String>(openPendingIds.size + permanentUnconfirmedIds.size).apply {
            addAll(openPendingIds)
            addAll(permanentUnconfirmedIds)
        }
        return SamplingEvidence(
            target = target,
            attempts = effectiveAttempts,
            unconfirmed = unconfirmed,
            hasUnprovenDispatch = effectiveHasUnproven,
            hasPairedRetryForLatestDispatch = pairedRetryForLatestDispatch,
            hasUnpairedRetry = effectiveHasUnpaired,
            fallbackFenceId = effectiveFallback,
        )
    }

    fun decide(mutability: RemoteEffectMutability): SamplingRecoveryDecision =
        build().decide(mutability, maxRetries)

    private fun resetSegment() {
        attempts = 0
        hasUnprovenDispatch = false
        hasUnpairedRetry = false
        fallbackFenceId = null
        latestDispatchLogicalId = null
        pairedRetryForLatestDispatch = false
        seenDispatchIds.clear()
        openPendingIds.clear()
        permanentUnconfirmedIds.clear()
        ignoredLogicalIds.clear()
        pendingGeminiTransientId = null
        pendingGeminiRetryPosition = null
    }

    /**
     * Missing baseline settings (`activeTarget == null`) or pre-family [SamplingProtocolFamily.LegacyResponses]
     * binding against a current Codex/DeepSeek target lacks full binding provenance and fails closed
     * whenever an unclosed observation or retry occurs under it.
     */
    private fun hasUnprovenActiveBinding(): Boolean {
        val active = activeTarget ?: return true
        return active.protocol == SamplingProtocolFamily.LegacyResponses &&
            target.protocol != SamplingProtocolFamily.LegacyResponses
    }

    private fun handleObservation(fact: SamplingRecoveryFact.Observation) {
        if (!observationAppliesToTarget(fact)) {
            if (activeTarget == null && fact.logicalRequestId.isNotBlank()) {
                addBounded(ignoredLogicalIds, fact.logicalRequestId)
            }
            return
        }
        if (target.protocol.isResponses) {
            handleResponsesObservation(fact)
        } else {
            handleGeminiObservation(fact)
        }
    }

    private fun handleResponsesObservation(fact: SamplingRecoveryFact.Observation) {
        val rawId = fact.logicalRequestId
        val logicalId = rawId.ifBlank { "unidentified@${fact.position.commitIndex}:${fact.position.partIndex}" }
        val unprovenBinding = hasUnprovenActiveBinding()
        if (rawId.isBlank()) {
            attempts = saturatingInc(attempts)
            hasUnprovenDispatch = true
            pairedRetryForLatestDispatch = false
            addBounded(openPendingIds, logicalId)
            return
        }

        if (fact.outcome == "DispatchPending" &&
            !isLegacyResponsesExitDispatchPending(fact.outcome, fact.reason, fact.hasAttempts)
        ) {
            attempts = saturatingInc(attempts)
            latestDispatchLogicalId = logicalId
            pairedRetryForLatestDispatch = false
            recordSeenDispatch(logicalId)
            addBounded(openPendingIds, logicalId)
            if (unprovenBinding || fact.reason != RESPONSES_BRANCH_PROVEN_REASON) {
                hasUnprovenDispatch = true
            }
            return
        }

        if (isLegacyResponsesExitDispatchPending(fact.outcome, fact.reason, fact.hasAttempts)) {
            if (!isSeenDispatch(logicalId)) {
                attempts = saturatingInc(attempts)
                recordSeenDispatch(logicalId)
            }
            addBounded(openPendingIds, logicalId)
            hasUnprovenDispatch = true
            pairedRetryForLatestDispatch = false
            return
        }

        if (fact.outcome == "OutcomeUnconfirmed" || fact.outcome == "Rejected") {
            if (!isSeenDispatch(logicalId)) {
                attempts = saturatingInc(attempts)
                recordSeenDispatch(logicalId)
                hasUnprovenDispatch = true
                pairedRetryForLatestDispatch = false
            } else if (unprovenBinding || fact.reason == RESPONSES_BRANCH_UNPROVEN_REASON) {
                hasUnprovenDispatch = true
                pairedRetryForLatestDispatch = false
            }
            addBounded(openPendingIds, logicalId)
            return
        }

        // Unrecognized non-success Responses observation: fail closed.
        if (!isSeenDispatch(logicalId)) {
            attempts = saturatingInc(attempts)
            recordSeenDispatch(logicalId)
        }
        addBounded(openPendingIds, logicalId)
        hasUnprovenDispatch = true
        pairedRetryForLatestDispatch = false
    }

    private fun handleGeminiObservation(fact: SamplingRecoveryFact.Observation) {
        val rawId = fact.logicalRequestId
        val logicalId = rawId.ifBlank { "unidentified@${fact.position.commitIndex}:${fact.position.partIndex}" }
        val unprovenBinding = hasUnprovenActiveBinding()
        if (rawId.isBlank()) {
            pendingGeminiTransientId = null
            attempts = saturatingInc(attempts)
            hasUnprovenDispatch = true
            addBounded(permanentUnconfirmedIds, logicalId)
            addBounded(openPendingIds, logicalId)
            return
        }

        when (fact.outcome) {
            "Gemini:DispatchPending" -> {
                val hadCoCommittedRetry = pendingGeminiRetryPosition?.commitIndex == fact.position.commitIndex
                if (hadCoCommittedRetry) {
                    pendingGeminiRetryPosition = null
                }
                pendingGeminiTransientId = null
                val unproven = unprovenBinding || !isGeminiForegroundDispatchMarker(fact.reason)
                if (unproven) {
                    hasUnprovenDispatch = true
                    addBounded(permanentUnconfirmedIds, logicalId)
                }
                if (isSeenDispatch(logicalId)) {
                    // Gemini writes at most one DispatchPending per logical ID; a duplicate does not
                    // double-count the dispatch itself (unless paired with a co-committed retry)
                    // and permanently marks the prior attempt unconfirmed.
                    if (hadCoCommittedRetry) {
                        attempts = saturatingInc(attempts)
                    }
                    addBounded(permanentUnconfirmedIds, logicalId)
                    addBounded(openPendingIds, logicalId)
                } else {
                    attempts = saturatingInc(attempts)
                    latestDispatchLogicalId = logicalId
                    recordSeenDispatch(logicalId)
                    addBounded(openPendingIds, logicalId)
                }
            }
            "Gemini:TransientFailure" -> {
                if (unprovenBinding || !isGeminiForegroundDispatchMarker(fact.reason)) {
                    hasUnprovenDispatch = true
                }
                if (!isSeenDispatch(logicalId)) {
                    attempts = saturatingInc(attempts)
                    recordSeenDispatch(logicalId)
                    hasUnprovenDispatch = true
                }
                addBounded(permanentUnconfirmedIds, logicalId)
                addBounded(openPendingIds, logicalId)
                pendingGeminiTransientId = logicalId
            }
            "Gemini:OutcomeUnconfirmed" -> {
                pendingGeminiTransientId = null
                if (!isSeenDispatch(logicalId)) {
                    attempts = saturatingInc(attempts)
                    recordSeenDispatch(logicalId)
                }
                hasUnprovenDispatch = true
                addBounded(permanentUnconfirmedIds, logicalId)
                addBounded(openPendingIds, logicalId)
            }
            "Gemini:Rejected" -> {
                pendingGeminiTransientId = null
                if (!isSeenDispatch(logicalId)) {
                    attempts = saturatingInc(attempts)
                    recordSeenDispatch(logicalId)
                    hasUnprovenDispatch = true
                    addBounded(permanentUnconfirmedIds, logicalId)
                    addBounded(openPendingIds, logicalId)
                } else if (unprovenBinding) {
                    hasUnprovenDispatch = true
                    addBounded(permanentUnconfirmedIds, logicalId)
                    addBounded(openPendingIds, logicalId)
                } else if (logicalId !in permanentUnconfirmedIds) {
                    openPendingIds.remove(logicalId)
                }
            }
            else -> {
                pendingGeminiTransientId = null
                if (!isSeenDispatch(logicalId)) {
                    attempts = saturatingInc(attempts)
                    recordSeenDispatch(logicalId)
                }
                hasUnprovenDispatch = true
                addBounded(permanentUnconfirmedIds, logicalId)
                addBounded(openPendingIds, logicalId)
            }
        }
    }

    private fun handleRetry(fact: SamplingRecoveryFact.Retry) {
        val scope = fact.recoveryScope
        val responsesScopedId = responsesRetryLogicalIdOrNull(scope)
        // Foreign scopes (e.g. "acp-prompt:...", "acp-compact:...") never apply to built-in recovery.
        if (scope != null && responsesScopedId == null) return

        val active = activeTarget
        if (active != null && !active.matches(target)) return
        val unprovenBinding = hasUnprovenActiveBinding()

        if (target.protocol.isResponses) {
            if (responsesScopedId != null) {
                if (active == null && responsesScopedId in ignoredLogicalIds) return
                if (!unprovenBinding &&
                    latestDispatchLogicalId != null &&
                    responsesScopedId == latestDispatchLogicalId
                ) {
                    pairedRetryForLatestDispatch = true
                } else {
                    pairedRetryForLatestDispatch = false
                    hasUnprovenDispatch = true
                    addBounded(openPendingIds, responsesScopedId)
                    if (attempts == 0) attempts = 1
                }
            } else {
                // Unscoped retry under a matching (or baseline-missing) Responses target cannot
                // authorize takeover resampling and fails closed.
                pairedRetryForLatestDispatch = false
                hasUnprovenDispatch = true
                hasUnpairedRetry = true
                recordFallbackFence("retry@${fact.position.commitIndex}:${fact.position.partIndex}")
            }
            return
        }

        // Gemini target: "responses-retry:*" belongs to Responses, never Gemini.
        if (responsesScopedId != null) return

        if (unprovenBinding) {
            hasUnprovenDispatch = true
        }
        if (pendingGeminiTransientId != null) {
            // Same-ID TransientFailure + StableRetry plan: conservatively charge +1 attempt
            // (the retry may have already re-sent and exposed text before crash) and keep the ID
            // permanently unconfirmed so takeover never auto-replays it.
            attempts = saturatingInc(attempts)
            pendingGeminiTransientId = null
        } else {
            // Candidate Pattern G-B: StableRetry co-committed right before a new-ID DispatchPending
            // in the same commit group; if no matching DispatchPending follows, it is flushed as unproven.
            pendingGeminiRetryPosition = fact.position
        }
    }

    private fun observationAppliesToTarget(fact: SamplingRecoveryFact.Observation): Boolean {
        val isGeminiOutcome = fact.outcome.startsWith("Gemini:")
        if (target.protocol == SamplingProtocolFamily.Gemini != isGeminiOutcome) return false

        val active = activeTarget
        if (active != null && !active.matches(target)) return false

        val providerId = fact.providerId
        if (providerId != null && providerId.isNotBlank() && providerId != target.providerId) return false

        val requestedModel = fact.requestedModel
        if (requestedModel != null && requestedModel.isNotBlank() &&
            target.model != null && requestedModel != target.model
        ) {
            return false
        }
        return true
    }

    private fun pairsWithPendingGeminiRetry(fact: SamplingRecoveryFact): Boolean {
        val retryPos = pendingGeminiRetryPosition ?: return false
        return target.protocol == SamplingProtocolFamily.Gemini &&
            fact is SamplingRecoveryFact.Observation &&
            fact.position.commitIndex == retryPos.commitIndex &&
            fact.outcome == "Gemini:DispatchPending" &&
            fact.logicalRequestId.isNotBlank() &&
            observationAppliesToTarget(fact)
    }

    private fun isRelevantToTarget(fact: SamplingRecoveryFact): Boolean = when (fact) {
        is SamplingRecoveryFact.Observation -> observationAppliesToTarget(fact)
        is SamplingRecoveryFact.Retry -> {
            val scope = fact.recoveryScope
            val responsesScopedId = responsesRetryLogicalIdOrNull(scope)
            if (scope != null && responsesScopedId == null) {
                false
            } else {
                val active = activeTarget
                val targetMatches = active == null || active.matches(target)
                targetMatches && (target.protocol.isResponses || responsesScopedId == null)
            }
        }
        is SamplingRecoveryFact.TargetChanged, is SamplingRecoveryFact.SegmentReset -> true
    }

    private fun flushPendingGeminiRetry() {
        val retryPos = pendingGeminiRetryPosition ?: return
        pendingGeminiRetryPosition = null
        attempts = saturatingInc(attempts)
        hasUnprovenDispatch = true
        hasUnpairedRetry = true
        recordFallbackFence("retry@${retryPos.commitIndex}:${retryPos.partIndex}")
    }

    private fun isSeenDispatch(logicalId: String): Boolean =
        logicalId == latestDispatchLogicalId || logicalId in seenDispatchIds

    private fun recordSeenDispatch(logicalId: String) {
        if (logicalId in seenDispatchIds) return
        if (seenDispatchIds.size >= idBound) {
            val evictable = seenDispatchIds.firstOrNull {
                it != latestDispatchLogicalId && it !in openPendingIds && it !in permanentUnconfirmedIds
            }
            if (evictable != null) {
                seenDispatchIds.remove(evictable)
            }
        }
        if (seenDispatchIds.size < idBound) {
            seenDispatchIds.add(logicalId)
        }
    }

    private fun addBounded(set: LinkedHashSet<String>, value: String) {
        if (value !in set && set.size < idBound) {
            set.add(value)
        }
    }

    private fun recordFallbackFence(token: String) {
        if (fallbackFenceId == null) {
            fallbackFenceId = token
        }
    }

    private fun saturatingInc(value: Int): Int =
        if (value == Int.MAX_VALUE) Int.MAX_VALUE else value + 1
}

internal fun reduceSamplingRecovery(
    target: SamplingTargetIdentity,
    facts: Iterable<SamplingRecoveryFact>,
    baselineTarget: SamplingTargetIdentity? = null,
    maxRetries: Int = SAMPLING_MAX_RECOVERY_RETRIES,
): SamplingEvidence = SamplingRecoveryFolder(
    target = target,
    baselineTarget = baselineTarget,
    maxRetries = maxRetries,
).apply { feedAll(facts) }.build()
