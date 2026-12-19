package io.github.stream29.kodex.acp.backend

import io.github.oshai.kotlinlogging.KotlinLogging
import io.github.stream29.kodex.acp.contract.AcpClientConfig
import io.github.stream29.kodex.acp.contract.AcpContextUsage
import io.github.stream29.kodex.agentruntime.contract.AcpBridgeKey
import io.github.stream29.kodex.agentruntime.contract.RecoverableTurnInterruptionException
import io.github.stream29.kodex.agentstate.contract.AgentContextPrefixSource
import io.github.stream29.kodex.agentstate.contract.AgentLlmProvider
import io.github.stream29.kodex.agentstate.contract.AgentStreamEvent
import io.github.stream29.kodex.agentstate.contract.ContinuationObligation
import io.github.stream29.kodex.agentstate.contract.hasPendingAcpNativeAsk
import io.github.stream29.kodex.agentstate.contract.ProviderHost
import io.github.stream29.kodex.agentstate.contract.ProviderStreamSink
import io.github.stream29.kodex.agentstate.contract.ProviderTurn
import io.github.stream29.kodex.agentstate.contract.RequestFinish
import io.github.stream29.kodex.agentstate.contract.SwitchCodec
import io.github.stream29.kodex.agentstate.contract.AskUserWaiterCleanup
import io.github.stream29.kodex.agentstate.contract.isProviderWriteOwnershipLost
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.toFailedToolEvent
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCommit
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCommitType
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentRunnerSettings
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AskUserCancellationReason
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AskUserDeliveryMode
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AskUserSource
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.ContinuationCursor
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.KodexAgentSettings
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.LlmRequestMeta
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableAgentMessage
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableAskUserEvent
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableAssistantMessage
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableContinuation
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableContinuationInvalid
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableDeveloperMessage
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableMessageCommit
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableReasoning
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableRetry
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableScheduleEvent
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableSubagentAskEvent
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableSubagentCompletedEvent
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableResume
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableTerminalExitedEvent
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableUserMessage
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.UnstableSnapshot
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.PendingAwaitRecord
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.PendingRecord
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.PendingServerToolSearch
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.PendingToolCall
import io.github.stream29.kodex.agentstorage.contract.KodexAgentStorage
import io.github.stream29.kodex.agentstorage.contract.MainTrackFrontier
import io.github.stream29.kodex.agentstorage.contract.MainTrackFrontierMismatchException
import io.github.stream29.kodex.agentstorage.contract.RevertClock
import io.github.stream29.kodex.agentstorage.contract.RevertClockMismatchException
import io.github.stream29.kodex.agentstorage.contract.ext.IndexedContinuation
import io.github.stream29.kodex.agentstorage.contract.ext.activeAcpContinuationWithIndex
import io.github.stream29.kodex.agentstorage.contract.ext.activeMessageWindowAt
import io.github.stream29.kodex.agentstorage.contract.ext.buildCompactionRetainedItems
import io.github.stream29.kodex.agentstorage.contract.ext.commitRetainedView
import io.github.stream29.kodex.agentstorage.contract.ext.computeAcpColdStartPlan
import io.github.stream29.kodex.agentstorage.contract.getAskUsersAt
import io.github.stream29.kodex.agentstorage.contract.getCommitsIn
import io.github.stream29.kodex.agentstorage.contract.getEffectivePendingCommitAt
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.ResumeReason
import io.github.stream29.kodex.agentturn.contract.TurnCancellingException
import io.github.stream29.kodex.mcp.contract.formatMcpDiagnostic
import io.github.stream29.kodex.openai.AgentMessageInputContent
import io.github.stream29.kodex.openai.CompactionPhase
import io.github.stream29.kodex.openai.CompactionReason
import io.github.stream29.kodex.openai.CompactionTrigger
import io.github.stream29.kodex.openai.ContentItem
import io.github.stream29.kodex.openai.MessagePhase
import io.github.stream29.kodex.openai.ReasoningItemReasoningSummary
import io.github.stream29.kodex.openai.ResponseItem
import io.github.stream29.kodex.tool.requestuserinput.RequestUserInputArgs
import io.github.stream29.kodex.tool.requestuserinput.RequestUserInputQuestion
import io.github.stream29.kodex.tool.requestuserinput.RequestUserInputQuestionOption
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.longOrNull
import java.util.WeakHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import kotlin.time.ComparableTimeMark
import kotlin.time.Duration
import kotlin.time.TimeSource
import kotlin.uuid.ExperimentalUuidApi
import kotlin.uuid.Uuid

private val AcpProviderLogger = KotlinLogging.logger {}
private val ActiveToolStatuses = setOf("pending", "in_progress", "running")
private val NativeAskStatuses = setOf("pending", "in_progress")
private const val ExternalMissing = "external_session_missing"

private val AgyAlertRetryDelaysMs = longArrayOf(1_000L, 2_000L)

// Runtime creates a new host for each turn and may resolve a fresh provider between requests.
// Do not occupy the transport-session slot, which Responses may need after a runner switch.
private val agyAlertRetriesByTurn = WeakHashMap<ProviderHost, Int>()

private typealias SettingsPatch = (KodexAgentSettings) -> KodexAgentSettings?

public const val AcpRecoveryContinuationPrompt: String =
    "Connection was briefly interrupted; continue your previous task in the conversation's language."

public const val AcpSettledWorkContinuationPrompt: String =
    "The pending wait or tool operation has settled; continue the task in the conversation's language."

public const val AcpInterruptedWorkContinuationPrompt: String =
    "The previous work was interrupted before completion. Before retrying any operation whose outcome is unclear, " +
        "check its actual result. Do not repeat completed work. Continue in the conversation's language."

private val AgyWireAlertFrame = Regex("""^\r?\n⚠\uFE0F?[ \t]+\S[^\r\n]*\r?\n$""")
private val AgyKnownAlertText = Regex(
    """^\s*⚠\uFE0F?\s*(?:individual quota (?:reached|exceeded)\b|failed to construct executor:|[^\r\n]*?\b(?:usage|quota|rate)[ -]limit\b|[^\r\n]*?\b(?:ai\s+)?credits?\s+balance\b|there was a network issue connecting to the server\b|[A-Z][A-Z0-9_]+\s*\(code\s+\d{3}\):)[^\r\n]*\s*$""",
    RegexOption.IGNORE_CASE,
)

private fun isAgyWireAlertFrame(s: CharSequence): Boolean = AgyWireAlertFrame.matches(s)
private fun isAgyAlertSegment(s: CharSequence): Boolean = isAgyWireAlertFrame(s) || AgyKnownAlertText.matches(s)

private fun isTransientAgyAlert(segmentAlert: String): Boolean =
    when (segmentAlert.removePrefix("⚠").removePrefix("\uFE0F").trimStart()) {
        "NOT_FOUND (code 404): Requested entity was not found.",
        "There was a network issue connecting to the server, please try again." -> true
        else -> false
    }

private class AgyAlertResumeUnavailable(alert: String, cause: Throwable? = null) : IllegalStateException(alert, cause)

/** Resolves the durable ACP cursor for this binding at the supplied main-track frontier. */
public suspend fun KodexAgentStorage.activeAcpContinuation(
    settings: KodexAgentSettings,
    frontier: MainTrackFrontier,
): ContinuationCursor.Acp? = activeAcpContinuationWithIndex(settings, frontier)?.cursor

/** ACP Turn execution; bridge residency belongs to the registry. */
public class AcpLlmProvider internal constructor(
    private val agentId: AgentId,
    private val registry: DefaultAcpBridgeRegistry,
    private val timeSource: TimeSource.WithComparableMarks,
) : AgentLlmProvider {
    public constructor(
        agentId: AgentId,
        registry: DefaultAcpBridgeRegistry,
    ) : this(agentId, registry, registry.timeSource)

    override val switchCodec: SwitchCodec get() = AcpSwitchCodec

    override suspend fun beforeConsumeSteer(host: ProviderHost, settings: KodexAgentSettings) {
        host.requireActiveTurn()
        registry.ensureEnvironmentOnline(registry.resolveClient(settings.bridgeKey()))
    }

    private data class ColdStartInputs(
        val directParts: List<AcpPromptPart>,
        val historyInstruction: String?,
    )

    private class AttachRecoveryBudget(
        private val isAgy: Boolean,
        private val client: AcpClientConfig,
        private val timeSource: TimeSource.WithComparableMarks,
        private val budget: Duration = AgyColdAttachBudget,
        private var extraOpensRemaining: Int = 1,
    ) {
        private var startedAt: ComparableTimeMark? = null
        private var attempts: Int = 0
        private var firstRetryableFailure: AcpNonRecoverableAttachException? = null

        fun nextAttemptNumber(): Int = ++attempts

        fun elapsed(): Duration = startedAt?.elapsedNow()?.coerceAtLeast(Duration.ZERO) ?: Duration.ZERO

        fun remainingColdAttachBudget(): Duration? {
            if (!isAgy) return null
            val mark = startedAt ?: timeSource.markNow().also { startedAt = it }
            return (budget - mark.elapsedNow()).coerceAtLeast(Duration.ZERO)
        }

        fun canRetry(): Boolean = isAgy && extraOpensRemaining > 0

        fun recordRetry(failure: AcpNonRecoverableAttachException) {
            if (firstRetryableFailure == null) firstRetryableFailure = failure
            extraOpensRemaining--
        }

        fun exhaustedEmptyCatalog(last: AcpEmptyModelCatalogException): AcpEmptyModelCatalogException {
            val first = firstRetryableFailure
            return if (first == null) {
                last
            } else {
                buildExhaustedEmptyModelCatalogException(
                    first = first,
                    last = last,
                    attempts = attempts,
                    elapsedMs = maxOf(last.elapsedMs, elapsed().inWholeMilliseconds),
                )
            }
        }

        fun exhaustedSessionNew(last: AcpSessionNewRejectedException): AcpSessionNewRejectedException {
            val first = firstRetryableFailure
            return if (first == null) {
                last
            } else {
                buildExhaustedSessionNewRejectedException(
                    first = first,
                    last = last,
                    attempts = attempts,
                    elapsedMs = maxOf(last.elapsedMs, elapsed().inWholeMilliseconds),
                )
            }
        }

        fun exhaustedBudgetBeforeBackoff(last: AcpSessionNewRejectedException): AcpColdAttachTimeoutException {
            val totalElapsedMs = maxOf(last.elapsedMs, elapsed().inWholeMilliseconds)
            return buildColdAttachTimeoutException(
                operation = "newSession",
                stage = "session_new_retry_backoff",
                client = client,
                attempts = attempts,
                elapsedMs = totalElapsedMs,
                budgetMs = budget.inWholeMilliseconds,
                cause = last,
                priorFailure = firstRetryableFailure,
            )
        }

        fun enrichTimeout(timeout: AcpColdAttachTimeoutException): AcpColdAttachTimeoutException {
            val first = firstRetryableFailure
            val totalElapsedMs = maxOf(timeout.elapsedMs, elapsed().inWholeMilliseconds)
            if (first == null && totalElapsedMs == timeout.elapsedMs && attempts == timeout.attempts) {
                return timeout
            }
            return buildColdAttachTimeoutException(
                operation = timeout.operation,
                stage = timeout.stage,
                client = client,
                attempts = attempts,
                elapsedMs = totalElapsedMs,
                budgetMs = timeout.budgetMs,
                cause = timeout.cause,
                priorFailure = first,
            )
        }

        fun attachPriorFailure(failure: AcpNonRecoverableAttachException): AcpNonRecoverableAttachException {
            firstRetryableFailure?.let { failure.addSuppressedIfSafe(it) }
            return failure
        }
    }

    private sealed interface PreemptibleOutcome<out T> {
        data class Completed<T>(val value: T) : PreemptibleOutcome<T>
        data object Preempted : PreemptibleOutcome<Nothing>
    }

    private suspend fun <T> runPreemptible(
        host: ProviderHost,
        handle: AcpBridgeHandle,
        client: AcpClientConfig,
        requireCurrent: () -> Unit,
        checkPreemption: Boolean,
        block: suspend () -> T,
    ): PreemptibleOutcome<T> {
        if (!checkPreemption) {
            return PreemptibleOutcome.Completed(block())
        }
        currentCoroutineContext().ensureActive()
        host.requireActiveTurn()
        requireCurrent()
        handle.requireExpectedGeneration(client)
        if (host.hasValidPreemptingControl()) return PreemptibleOutcome.Preempted

        return coroutineScope {
            val preempted = AtomicBoolean(false)
            val workJob = AtomicReference<Deferred<Result<T>>?>(null)
            val observerJob = launch(start = CoroutineStart.UNDISPATCHED) {
                host.observePreemptingControl().collect {
                    val running = workJob.get()
                    if (running != null && running.isCompleted) return@collect
                    val stillValid = try {
                        currentCoroutineContext().ensureActive()
                        host.requireActiveTurn()
                        requireCurrent()
                        handle.requireExpectedGeneration(client)
                        host.hasValidPreemptingControl()
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (_: Exception) {
                        // Lease loss, registry retirement, disconnect, or generation change must NOT
                        // be converted into preemption deferral.
                        return@collect
                    }
                    if (stillValid && preempted.compareAndSet(false, true)) {
                        workJob.get()?.cancel(AcpAttachPreemptedCancellation())
                        throw AcpAttachPreemptedCancellation()
                    }
                }
            }
            if (preempted.get()) {
                withContext(NonCancellable) { observerJob.cancelAndJoin() }
                return@coroutineScope PreemptibleOutcome.Preempted
            }
            val started = async {
                try {
                    Result.success(block())
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (failure: Exception) {
                    Result.failure(failure)
                }
            }
            workJob.set(started)
            if (preempted.get()) {
                started.cancel(AcpAttachPreemptedCancellation())
            }
            try {
                PreemptibleOutcome.Completed(started.await().getOrThrow())
            } catch (cancelled: CancellationException) {
                // Parent cancel, Stop, lease loss, registry retirement, and offline/generation change
                // always take precedence over preemption deferral.
                currentCoroutineContext().ensureActive()
                host.requireActiveTurn()
                requireCurrent()
                handle.requireExpectedGeneration(client)
                if (preempted.get() && cancelled.isAcpAttachPreemptedCancellation()) {
                    PreemptibleOutcome.Preempted
                } else {
                    throw cancelled
                }
            } finally {
                withContext(NonCancellable) {
                    observerJob.cancelAndJoin()
                    if (!started.isCompleted) started.cancelAndJoin()
                }
            }
        }
    }

    private suspend fun attachWithRecovery(
        host: ProviderHost,
        handle: AcpBridgeHandle,
        client: AcpClientConfig,
        settings: KodexAgentSettings,
        expectedExternalSessionId: String?,
        historyPrompt: String?,
        staticSystemPrompt: String?,
        checkPreemption: Boolean,
        requireCurrent: () -> Unit,
        recovery: AttachRecoveryBudget,
    ): AcpAttachResult? {
        while (true) {
            currentCoroutineContext().ensureActive()
            host.requireActiveTurn()
            requireCurrent()
            handle.requireExpectedGeneration(client)
            if (checkPreemption && host.hasValidPreemptingControl()) return null
            val remaining = recovery.remainingColdAttachBudget()
            val attemptNumber = recovery.nextAttemptNumber()
            val elapsedBefore = recovery.elapsed()
            val createdResult = AtomicReference<AcpAttachResult.Created?>(null)
            val attachOutcome = try {
                runPreemptible(
                    host = host,
                    handle = handle,
                    client = client,
                    requireCurrent = requireCurrent,
                    checkPreemption = checkPreemption,
                ) {
                    handle.ensureAttached(
                        clientConfig = client,
                        cwd = settings.cwd.path,
                        expectedExternalSessionId = expectedExternalSessionId,
                        configOverrides = settings.acpRunner.providerConfig.configOverrides,
                        newSessionHistoryPrompt = historyPrompt,
                        staticSystemPrompt = staticSystemPrompt,
                        coldAttachRemaining = remaining,
                        attemptNumber = attemptNumber,
                        totalElapsed = elapsedBefore,
                    ).also { attachedResult ->
                        if (attachedResult is AcpAttachResult.Created) {
                            createdResult.set(attachedResult)
                        }
                    }
                }
            } catch (empty: AcpEmptyModelCatalogException) {
                currentCoroutineContext().ensureActive()
                host.requireActiveTurn()
                requireCurrent()
                handle.requireExpectedGeneration(client)
                if (!recovery.canRetry()) {
                    throw recovery.exhaustedEmptyCatalog(empty)
                }
                if (checkPreemption && host.hasValidPreemptingControl()) {
                    return null
                }
                recovery.recordRetry(empty)
                continue
            } catch (rejected: AcpSessionNewRejectedException) {
                currentCoroutineContext().ensureActive()
                host.requireActiveTurn()
                requireCurrent()
                handle.requireExpectedGeneration(client)
                if (!rejected.retryableAgyInternalError || !recovery.canRetry()) {
                    throw recovery.exhaustedSessionNew(rejected)
                }
                if (checkPreemption && host.hasValidPreemptingControl()) {
                    return null
                }
                val remainingBeforeBackoff = recovery.remainingColdAttachBudget()
                if (remainingBeforeBackoff != null && remainingBeforeBackoff <= AgySessionNewRetryBackoff) {
                    throw recovery.exhaustedBudgetBeforeBackoff(rejected)
                }
                recovery.recordRetry(rejected)
                val backoffOutcome = runPreemptible(
                    host = host,
                    handle = handle,
                    client = client,
                    requireCurrent = requireCurrent,
                    checkPreemption = checkPreemption,
                ) {
                    delay(AgySessionNewRetryBackoff)
                }
                if (backoffOutcome is PreemptibleOutcome.Preempted) {
                    return null
                }
                currentCoroutineContext().ensureActive()
                host.requireActiveTurn()
                requireCurrent()
                handle.requireExpectedGeneration(client)
                if (checkPreemption && host.hasValidPreemptingControl()) {
                    return null
                }
                continue
            } catch (timeout: AcpColdAttachTimeoutException) {
                throw recovery.enrichTimeout(timeout)
            } catch (nonRecoverable: AcpNonRecoverableAttachException) {
                throw recovery.attachPriorFailure(nonRecoverable)
            } catch (failure: Throwable) {
                createdResult.get()?.let { created ->
                    val id = handle.currentAttachmentIdentity(created.externalSessionId)
                    handle.closeAttachmentIfMatches(id, planned = failure.isAcpAttachPreemptedCancellation())
                }
                throw failure
            }

            val result = when (attachOutcome) {
                PreemptibleOutcome.Preempted -> {
                    createdResult.get()?.let { created ->
                        val id = handle.currentAttachmentIdentity(created.externalSessionId)
                        handle.closeAttachmentIfMatches(id, planned = true)
                    }
                    return null
                }
                is PreemptibleOutcome.Completed -> attachOutcome.value
            }

            val createdNow = result is AcpAttachResult.Created
            val createdIdentity = if (createdNow) handle.currentAttachmentIdentity(result.externalSessionId) else null
            try {
                currentCoroutineContext().ensureActive()
                host.requireActiveTurn()
                requireCurrent()
                if (result !is AcpAttachResult.ExternalMissing) {
                    handle.requireExpectedGeneration(client)
                    handle.requireAttachmentReady(client, settings.cwd, result.externalSessionId)
                }
                if (checkPreemption && host.hasValidPreemptingControl()) {
                    if (createdNow) {
                        handle.closeAttachmentIfMatches(createdIdentity, planned = true)
                    }
                    return null
                }
            } catch (failure: Throwable) {
                if (createdNow) {
                    handle.closeAttachmentIfMatches(createdIdentity, planned = true)
                }
                throw failure
            }
            return result
        }
    }

    override suspend fun requestLlm(
        host: ProviderHost,
        turn: ProviderTurn,
        prefix: AgentContextPrefixSource,
    ): RequestFinish {
        if (host.hasValidPreemptingControl()) return RequestFinish.Deferred

        try {
            val initialFrontier = host.currentFrontier()
            if (initialFrontier.mainTrackIndex < 0) return RequestFinish.Skipped
            val h = initialFrontier.mainTrackIndex
            val b = turn.beforeInputsIndex
            require(b == null || b in -1..h) {
                "Invalid ProviderTurn.beforeInputsIndex=$b for frontier mainTrackIndex=$h."
            }
            val settings = host.storage.acpSettingsAt(initialFrontier)
            val initialActive = host.storage.activeAcpContinuationWithIndex(settings, initialFrontier)
            val legacyNullWatermarkActive = initialActive != null && initialActive.cursor.lastDispatchedCommitIndex == null
            val hotActive: IndexedContinuation<ContinuationCursor.Acp>? =
                initialActive?.takeUnless { legacyNullWatermarkActive }
            if (hotActive != null) {
                val w = checkNotNull(hotActive.cursor.lastDispatchedCommitIndex)
                if (w !in -1..h) {
                    throw IllegalStateException(
                        "Corrupt ACP continuation watermark $w exceeds frontier mainTrackIndex=$h for session '${hotActive.cursor.externalSessionId}'.",
                    )
                }
            }

            suspend fun readInboundRange(
                leftExclusive: Int,
                rightInclusive: Int,
                revertClock: RevertClock,
            ): List<AgentCommit.Steerable> {
                require(leftExclusive in -1..rightInclusive) {
                    "Invalid inbound lower bound $leftExclusive for upper bound $rightInclusive."
                }
                if (leftExclusive == rightInclusive) return emptyList()
                return host.storage.getCommitsIn(
                    (leftExclusive + 1)..rightInclusive,
                    AgentCommitType.InboundSteerTypes,
                    revertClock,
                ).mapNotNull { it.commit as? AgentCommit.Steerable }
            }

            suspend fun planColdStart(frozenFrontier: MainTrackFrontier, beforeInputs: Int?): ColdStartInputs {
                val plan = host.storage.computeAcpColdStartPlan(frozenFrontier, beforeInputs)
                for (warning in plan.warnings) {
                    AcpProviderLogger.warn { "ACP cold-start projection anomaly for agent $agentId: $warning" }
                }
                val directCommits = if (plan.directRange.isEmpty()) {
                    emptyList()
                } else {
                    host.storage.getCommitsIn(
                        plan.directRange,
                        AgentCommitType.InboundSteerTypes,
                        frozenFrontier.revertClock,
                    ).mapNotNull { it.commit as? AgentCommit.Steerable }
                }
                val hasHistory = plan.historyUpperBound >= 0 && host.storage.getLastCommitsIn(
                    0..plan.historyUpperBound,
                    AgentCommitType.CleanEventTypes - AgentCommitType.Error,
                    limit = 1,
                    expectedRevertClock = frozenFrontier.revertClock,
                ).isNotEmpty()
                val historyInstruction = if (hasHistory) {
                    renderAcpHistoryReadInstruction(agentId, plan.historyUpperBound, frozenFrontier.revertClock)
                } else null
                return ColdStartInputs(
                    directParts = formatSteerAsPromptParts(directCommits),
                    historyInstruction = historyInstruction,
                )
            }

            // Pre-compute initial delivery parts before acquiring a bridge so Skipped never opens
            // a bridge or writes a legacy invalidation sentinel.
            var frozenFrontier = initialFrontier
            var coldPlan: ColdStartInputs? = if (hotActive == null) planColdStart(frozenFrontier, b) else null
            var businessParts: List<AcpPromptPart> = if (hotActive != null) {
                val w = checkNotNull(hotActive.cursor.lastDispatchedCommitIndex)
                val inboundParts = formatSteerAsPromptParts(
                    readInboundRange(w, frozenFrontier.mainTrackIndex, frozenFrontier.revertClock),
                )
                buildBusinessParts(inboundParts, turn) ?: return RequestFinish.Skipped
            } else {
                buildBusinessParts(checkNotNull(coldPlan).directParts, turn)
                    ?: return RequestFinish.Skipped
            }

            val key = settings.bridgeKey()
            return registry.withBridgeChecked(key) { handle, client, requireCurrent ->
                currentCoroutineContext().ensureActive()
                host.requireActiveTurn()
                requireCurrent()
                handle.requireExpectedGeneration(client)
                if (host.hasValidPreemptingControl()) return@withBridgeChecked RequestFinish.Deferred

                val resolvedPrefix = prefix.resolve(settings, includeWorkspaceDocs = false)
                val staticSystemPrompt = renderAcpSystemPromptAppend(resolvedPrefix)
                val runtimeStateDelta = renderAcpRuntimeStateDelta(resolvedPrefix)

                val isAgy = isAgyCommand(client.command)
                val recovery = AttachRecoveryBudget(isAgy = isAgy, client = client, timeSource = timeSource)

                val restored = if (hotActive != null) {
                    val resumeResult = attachWithRecovery(
                        host = host,
                        handle = handle,
                        client = client,
                        settings = settings,
                        expectedExternalSessionId = hotActive.cursor.externalSessionId,
                        historyPrompt = null,
                        staticSystemPrompt = staticSystemPrompt,
                        checkPreemption = true,
                        requireCurrent = requireCurrent,
                        recovery = recovery,
                    ) ?: return@withBridgeChecked RequestFinish.Deferred
                    if (resumeResult is AcpAttachResult.ExternalMissing) {
                        resumeResult.logMissing()
                        resumeResult.keepCause {
                            host.append(listOf(StableContinuationInvalid(ExternalMissing)))
                            frozenFrontier = host.currentFrontier()
                        }
                    }
                    resumeResult
                } else {
                    null
                }
                val attached = when (restored) {
                    null -> {
                        attachWithRecovery(
                            host = host,
                            handle = handle,
                            client = client,
                            settings = settings,
                            expectedExternalSessionId = null,
                            historyPrompt = checkNotNull(coldPlan).historyInstruction,
                            staticSystemPrompt = staticSystemPrompt,
                            checkPreemption = true,
                            requireCurrent = requireCurrent,
                            recovery = recovery,
                        ) ?: return@withBridgeChecked RequestFinish.Deferred
                    }
                    is AcpAttachResult.ExternalMissing -> restored.keepCause {
                        currentCoroutineContext().ensureActive()
                        host.requireActiveTurn()
                        requireCurrent()
                        handle.requireExpectedGeneration(client)
                        if (host.hasValidPreemptingControl()) return@withBridgeChecked RequestFinish.Deferred
                        val refreshedCold = planColdStart(frozenFrontier, b)
                        coldPlan = refreshedCold
                        businessParts = buildBusinessParts(refreshedCold.directParts, turn)
                            ?: return@withBridgeChecked RequestFinish.Skipped
                        attachWithRecovery(
                            host = host,
                            handle = handle,
                            client = client,
                            settings = settings,
                            expectedExternalSessionId = null,
                            historyPrompt = refreshedCold.historyInstruction,
                            staticSystemPrompt = staticSystemPrompt,
                            checkPreemption = true,
                            requireCurrent = requireCurrent,
                            recovery = recovery,
                        ) ?: return@withBridgeChecked RequestFinish.Deferred
                    }
                    else -> restored
                }
                val created = attached is AcpAttachResult.Created
                val attachedIdentity = handle.currentAttachmentIdentity(attached.externalSessionId)
                val overrides = settings.acpRunner.providerConfig.configOverrides
                val (expectedModelTarget, expectedModelSource) = when {
                    "model" in overrides -> overrides["model"] to AcpConfigOptionSource.PersistedOverride
                    created && "model" in client.defaults -> client.defaults["model"] to AcpConfigOptionSource.RuntimeDefault
                    else -> null to null
                }
                val previousWatermark: Int? = if (created) null else hotActive?.cursor?.lastDispatchedCommitIndex
                val hasNewInboundForWatermark = if (created) {
                    true
                } else {
                    val prevW = checkNotNull(previousWatermark)
                    prevW < frozenFrontier.mainTrackIndex &&
                        host.storage.countCommitsIn(
                            (prevW + 1)..frozenFrontier.mainTrackIndex,
                            AgentCommitType.InboundSteerTypes,
                            frozenFrontier.revertClock,
                        ) > 0
                }
                val nextWatermark = if (created || hasNewInboundForWatermark) {
                    frozenFrontier.mainTrackIndex
                } else {
                    checkNotNull(previousWatermark)
                }
                val cursor = ContinuationCursor.Acp(
                    clientConfigId = client.id,
                    cwd = settings.cwd,
                    externalSessionId = attached.externalSessionId,
                    lastDispatchedCommitIndex = nextWatermark,
                )
                val continuation = StableContinuation(cursor, frozenFrontier.revertClock.value)
                val prefixPlan = handle.planPromptPrefix(attachedIdentity, runtimeStateDelta)
                val parts = buildList {
                    addAll(prefixPlan.allTextParts)
                    addAll(businessParts)
                    // ACP has no zero-input continuation API. A cold history handoff already
                    // tells the model to continue; a hot cursor without business input does not.
                    if (businessParts.isEmpty() && turn.resumeRequested &&
                        !(created && coldPlan?.historyInstruction != null && isNotEmpty())
                    ) add(AcpPromptPart.Text("Continue."))
                }
                // Never publish a stream or send a prompt for a turn that lost ownership on attach.
                var enteredPrompt = false
                try {
                    currentCoroutineContext().ensureActive()
                    host.requireActiveTurn()
                    requireCurrent()
                    handle.requireExpectedGeneration(client)
                    handle.requireAttachmentReady(client, settings.cwd, attached.externalSessionId)
                    if (host.hasValidPreemptingControl()) {
                        if (created) handle.closeAttachmentIfMatches(attachedIdentity, planned = true)
                        return@withBridgeChecked RequestFinish.Deferred
                    }
                    var resumeAfterAlert: String? = null
                    var executionResult: PromptExecutionOutcome
                    while (true) {
                        val priorAlert = resumeAfterAlert
                        executionResult = host.withStreamingOutput {
                            enteredPrompt = true
                            PromptOutput(
                                host = host,
                                handle = handle,
                                client = client,
                                registry = registry,
                                requireCurrent = requireCurrent,
                                sink = this,
                                continuation = continuation,
                                isAgy = isAgy,
                                created = priorAlert == null && created,
                                attachedIdentity = attachedIdentity,
                                prefixPlan = prefixPlan.takeIf { priorAlert == null },
                                expectedModelTarget = expectedModelTarget,
                                expectedModelSource = expectedModelSource,
                                legacyNullWatermarkPendingInvalidation = priorAlert == null && legacyNullWatermarkActive && created,
                                frozenFrontier = frozenFrontier,
                                previousWatermark = if (priorAlert == null) previousWatermark else nextWatermark,
                                nextWatermark = nextWatermark,
                                resumeAfterAlert = priorAlert,
                            ).execute(
                                if (priorAlert == null) parts
                                else listOf(AcpPromptPart.Text(AcpInterruptedWorkContinuationPrompt)),
                            )
                        }
                        // Planned quarantine/pre-send retirement preserves SteerTurn asks.
                        if (executionResult.disconnectedUnexpectedly) cancelDisconnectedAsks(host)
                        val alert = executionResult.transientAlert ?: break

                        host.requireActiveTurn()
                        if (host.hasValidPreemptingControl()) return@withBridgeChecked RequestFinish.Continue
                        if (executionResult.disconnectedUnexpectedly) throw AgyAlertResumeUnavailable(alert)
                        val retry = synchronized(agyAlertRetriesByTurn) {
                            val used = agyAlertRetriesByTurn[host] ?: 0
                            if (used >= AgyAlertRetryDelaysMs.size) null
                            else (used + 1).also { agyAlertRetriesByTurn[host] = it }
                        } ?: throw IllegalStateException(alert)
                        host.append(listOf(StableRetry(retry, alert)))
                        val wait = try {
                            runPreemptible(host, handle, client, requireCurrent, checkPreemption = true) {
                                delay(AgyAlertRetryDelaysMs[retry - 1])
                            }
                        } catch (unavailable: RecoverableTurnInterruptionException) {
                            host.requireActiveTurn()
                            if (unavailable is AcpEnvironmentOfflineException) {
                                unavailable.suppressCleanup { cancelDisconnectedAsks(host) }
                            }
                            if (host.hasValidPreemptingControl()) return@withBridgeChecked RequestFinish.Continue
                            throw AgyAlertResumeUnavailable(alert, unavailable)
                        }
                        if (wait is PreemptibleOutcome.Preempted) return@withBridgeChecked RequestFinish.Continue
                        resumeAfterAlert = alert
                    }
                    if (resumeAfterAlert != null && executionResult.finish == RequestFinish.Deferred) {
                        RequestFinish.Continue // The initial prompt already ran.
                    } else executionResult.finish
                } catch (failure: Throwable) {
                    if (created && !enteredPrompt) {
                        handle.closeAttachmentIfMatches(attachedIdentity, planned = true)
                    }
                    throw failure
                }
            }
        } catch (failure: Exception) {
            if (failure !is AcpCancelTimeoutException &&
                failure !is AcpNonRecoverableAttachException && (
                    failure is CancellationException || failure is TurnCancellingException ||
                        failure is RecoverableTurnInterruptionException || failure.isExternalSessionMissing() ||
                        (!failure.isProviderWriteOwnershipLost() && AcpBridgeHandle.isDisconnectError(failure))
                    )
            ) {
                // Stop cancels the worker. Unexpected disconnect fails its active RPC; neither may
                // leave a synchronous waiter open. The host checks the original lease and durable clocks.
                failure.suppressCleanup { cancelDisconnectedAsks(host) }
            }
            throw failure
        }
    }

    private data class PromptExecutionOutcome(
        val finish: RequestFinish,
        val disconnectedUnexpectedly: Boolean,
        val transientAlert: String? = null,
    )

    private class PromptOutput(
        private val host: ProviderHost,
        private val handle: AcpBridgeHandle,
        private val client: AcpClientConfig,
        private val registry: DefaultAcpBridgeRegistry,
        private val requireCurrent: () -> Unit,
        private val sink: ProviderStreamSink,
        private val continuation: StableContinuation,
        private val isAgy: Boolean,
        private val created: Boolean,
        private val attachedIdentity: Any?,
        private val prefixPlan: AcpPromptPrefixPlan?,
        private val expectedModelTarget: String?,
        private val expectedModelSource: AcpConfigOptionSource?,
        private val legacyNullWatermarkPendingInvalidation: Boolean,
        private val frozenFrontier: MainTrackFrontier,
        private val previousWatermark: Int?,
        private val nextWatermark: Int,
        private val resumeAfterAlert: String?,
    ) {
        private sealed interface PendingAlert {
            // Can still be ordinary text if this message continues.
            data class InCurrentMessage(val raw: String) : PendingAlert
            // Retain the diagnostic across an output boundary, but never replay it into text.
            data class BeforeBoundary(val message: String) : PendingAlert
        }

        private val cursor = continuation.cursor as ContinuationCursor.Acp
        private val outputWriteMutex = Mutex()
        @Volatile private var cursorQuarantined = false
        private val mirrors = NativeTodoMirrors()
        private val toolCalls = linkedMapOf<String, ToolCall>()
        private val settledToolCalls = mutableSetOf<String>()
        private var persistedAskCallIds: Set<String>? = null
        private val text = StringBuilder()
        private var part: Part? = null
        private var pendingAlert: PendingAlert? = null
        private var latestUsage: AcpContextUsage? = null
        private var hasNativeAsk = false
        private var hasPromptProgress = false

        private fun requireResumeAttachment() {
            if (resumeAfterAlert != null &&
                (attachedIdentity == null || handle.currentAttachmentIdentity(cursor.externalSessionId) !== attachedIdentity)
            ) {
                throw AgyAlertResumeUnavailable(resumeAfterAlert)
            }
        }

        private suspend fun durablyQuarantine() {
            outputWriteMutex.withLock {
                if (cursorQuarantined) return
                cursorQuarantined = true
                val invalidated = host.invalidateAcpContinuationIfCurrent(cursor.externalSessionId, "cancel_unfenced")
                if (!invalidated) {
                    val frontier = host.currentFrontier()
                    val settings = host.storage.acpSettingsAt(frontier)
                    val stillActive = host.storage.activeAcpContinuationWithIndex(settings, frontier)
                        ?.cursor?.externalSessionId == cursor.externalSessionId
                    check(!stillActive) {
                        "ACP continuation '${cursor.externalSessionId}' remained active after invalidation returned false."
                    }
                }
            }
        }

        suspend fun execute(parts: List<AcpPromptPart>): PromptExecutionOutcome {
            var bound = !created
            var attemptedWatermarkWrite = false
            var sendEntered = false
            val shouldWriteContinuation = created || (previousWatermark != null && nextWatermark > previousWatermark)
            var cleanedUp = false

            suspend fun rollbackIfUnattempted(): Boolean {
                if (cleanedUp) return false
                cleanedUp = true
                if (!sendEntered && attemptedWatermarkWrite) {
                    return host.rollbackAcpContinuationIfPresent(
                        externalSessionId = cursor.externalSessionId,
                        created = created,
                        expectedNextWatermark = nextWatermark,
                        previousWatermark = previousWatermark,
                    )
                }
                return false
            }

            fun closeUnattemptedCreated() {
                if (!sendEntered && created) {
                    handle.closeAttachmentIfMatches(attachedIdentity, planned = true)
                }
            }

            val attempt = AcpPromptAttempt(host, frozenFrontier.revertClock)
            suspend fun seal(cooperative: Boolean = false) {
                val opened = attempt.opened ?: return
                attempt.opened = null
                val winner = attempt.winner.takeIf {
                    cooperative && attempt.cancelWriteAttempted && !attempt.cancelFailed && !hasNativeAsk
                }
                withContext(NonCancellable) { host.sealAcpPromptScope(opened, winner) }
            }
            return try {
                val promptOutcome = coroutineScope {
                    // The resident RPC reader must not perform host writes or inherit their
                    // cancellation. Only the structured consumer can mutate prompt state.
                    val updates = Channel<AcpV1SessionUpdate>(Channel.UNLIMITED)
                    val prompt = async {
                        try {
                            val outcome = handle.prompt(
                                externalSessionId = cursor.externalSessionId,
                                parts = parts,
                                preemptingControlChanges = host.observePreemptingControl(),
                                beforePrompt = {
                                    currentCoroutineContext().ensureActive()
                                    host.requireActiveTurn()
                                    if (host.hasValidPreemptingControl()) return@prompt false
                                    requireCurrent()
                                    requireResumeAttachment()
                                    handle.requireTransportReady(cursor.externalSessionId)
                                    handle.requireAgyReadyBeforeSend(
                                        client = client,
                                        externalSessionId = cursor.externalSessionId,
                                        expectedModelTarget = expectedModelTarget,
                                        expectedModelSource = expectedModelSource,
                                        operation = "prompt",
                                    )
                                    val patchSettings = observedConfigPatch()
                                    if (legacyNullWatermarkPendingInvalidation) {
                                        // Two-step strict-CAS upgrade: first record legacy_watermark_unknown
                                        // (not a watermark pre-commit), then pre-commit the Created cursor
                                        // covering the frozen h.
                                        val invIndex = host.commit(
                                            frozenFrontier,
                                            listOf(StableContinuationInvalid("legacy_watermark_unknown")),
                                        )
                                        val afterInvalidation = frozenFrontier.copy(mainTrackIndex = invIndex)
                                        currentCoroutineContext().ensureActive()
                                        host.requireActiveTurn()
                                        requireCurrent()
                                        handle.requireTransportReady(cursor.externalSessionId)
                                        if (host.hasValidPreemptingControl()) return@prompt false
                                        handle.requireAgyReadyBeforeSend(
                                            client = client,
                                            externalSessionId = cursor.externalSessionId,
                                            expectedModelTarget = expectedModelTarget,
                                            expectedModelSource = expectedModelSource,
                                            operation = "prompt",
                                        )
                                        attemptedWatermarkWrite = true
                                        if (patchSettings == null) {
                                            host.commit(afterInvalidation, listOf(continuation))
                                        } else {
                                            val actual = host.currentFrontier()
                                            if (actual != afterInvalidation) {
                                                if (actual.revertClock != afterInvalidation.revertClock) {
                                                    throw RevertClockMismatchException(afterInvalidation.revertClock, actual.revertClock)
                                                }
                                                throw MainTrackFrontierMismatchException(
                                                    afterInvalidation.turnClock,
                                                    afterInvalidation.mainTrackIndex,
                                                    actual,
                                                )
                                            }
                                            host.append(listOf(continuation), patchSettings)
                                        }
                                    } else {
                                        if (shouldWriteContinuation) {
                                            attemptedWatermarkWrite = true
                                        }
                                        if (shouldWriteContinuation || patchSettings != null) {
                                            host.append(listOfNotNull(continuation.takeIf { shouldWriteContinuation }), patchSettings)
                                        }
                                    }
                                    bound = true
                                    true
                                },
                                beforeSendFinalCheck = {
                                    currentCoroutineContext().ensureActive()
                                    host.requireActiveTurn()
                                    if (host.hasValidPreemptingControl()) return@prompt false
                                    requireCurrent()
                                    requireResumeAttachment()
                                    handle.requireTransportReady(cursor.externalSessionId)
                                    handle.requireAgyReadyBeforeSend(
                                        client = client,
                                        externalSessionId = cursor.externalSessionId,
                                        expectedModelTarget = expectedModelTarget,
                                        expectedModelSource = expectedModelSource,
                                        operation = "prompt",
                                    )
                                    true
                                },
                                beforeWireSend = {
                                    if (resumeAfterAlert != null) {
                                        requireCurrent()
                                        requireResumeAttachment()
                                    }
                                    handle.requireAgyReadyBeforeSend(
                                        client = client,
                                        externalSessionId = cursor.externalSessionId,
                                        expectedModelTarget = expectedModelTarget,
                                        expectedModelSource = expectedModelSource,
                                        operation = "prompt",
                                    )
                                },
                                onSendEntered = {
                                    sendEntered = true
                                    prefixPlan?.let { handle.markPromptPrefixSent(attachedIdentity, it) }
                                },
                                onUpdate = { updates.trySend(it) },
                                onQuarantineRequired = { durablyQuarantine() },
                                canSendStopCancel = {
                                    (host as? AskUserWaiterCleanup)?.stillOwnsLease() ?: true
                                },
                                attempt = attempt,
                            )
                            Result.success(outcome)
                        } catch (cancelled: CancellationException) {
                            throw cancelled
                        } catch (failure: Exception) {
                            Result.failure(failure)
                        } finally {
                            updates.close()
                        }
                    }
                    try {
                        // The reader dispatches notifications in wire order before sealing the gate.
                        // Process all pre-cutoff updates before interpreting the outcome.
                        for (update in updates) applyUpdate(update)
                        prompt.await().getOrThrow()
                    } finally {
                        updates.cancel()
                    }
                }
                when (promptOutcome) {
                    AcpPromptOutcome.NotSent -> {
                        seal()
                        withContext(NonCancellable) {
                            try {
                                rollbackIfUnattempted()
                            } finally {
                                closeUnattemptedCreated()
                            }
                        }
                        PromptExecutionOutcome(RequestFinish.Deferred, disconnectedUnexpectedly = false)
                    }

                    is AcpPromptOutcome.Completed -> {
                        val stopReason = promptOutcome.result.stopReason.withoutNul()
                        val n = promptOutcome.cancelWritesEntered
                        val cooperativeCancelled = promptOutcome.preemptionWon && n >= 1 && stopReason == "cancelled"
                        val cleanHotReuse = (n == 0 && stopReason != "cancelled") || (
                            n == 1 &&
                                cooperativeCancelled &&
                                !promptOutcome.dirtyCancelExit &&
                                !promptOutcome.quarantinedBeforeResend &&
                                !promptOutcome.disconnectedUnexpectedly
                            )
                        val needsDirtyQuarantine = (n >= 1 && !cleanHotReuse) || promptOutcome.quarantinedBeforeResend
                        if (needsDirtyQuarantine) {
                            try {
                                durablyQuarantine()
                            } catch (quarantineFailure: Exception) {
                                withContext(NonCancellable) {
                                    quarantineFailure.suppressCleanup {
                                        handle.closeAttachmentIfMatches(attachedIdentity, planned = true)
                                    }
                                }
                                throw quarantineFailure
                            }
                        }
                        val transientAlert = try {
                            finishPrompt(promptOutcome.result, cooperativeCancelled, n == 0 && !needsDirtyQuarantine).also {
                                currentCoroutineContext().ensureActive()
                                if (cooperativeCancelled) host.requireActiveTurn()
                                seal(cooperativeCancelled && !promptOutcome.disconnectedUnexpectedly)
                            }
                        } finally {
                            if (needsDirtyQuarantine) {
                                withContext(NonCancellable) {
                                    handle.closeAttachmentIfMatches(attachedIdentity, planned = true)
                                }
                            }
                        }
                        PromptExecutionOutcome(
                            finish = if (cooperativeCancelled || transientAlert != null) {
                                RequestFinish.Continue
                            } else RequestFinish.Finish,
                            disconnectedUnexpectedly = promptOutcome.disconnectedUnexpectedly,
                            transientAlert = transientAlert,
                        )
                    }

                    is AcpPromptOutcome.TimedOut -> {
                        seal()
                        handleTimedOutOrCancelWriteFailure(
                            disconnectedUnexpectedly = promptOutcome.disconnectedUnexpectedly,
                            cause = null,
                        )
                    }
                }
            } catch (writeFailure: AcpCancelWriteFailedException) {
                seal()
                val envOnline = registry.isEnvironmentOnline(client)
                val underlyingDisconnect = !envOnline ||
                    writeFailure.cause?.let { it is AcpTransportClosedException || AcpBridgeHandle.isDisconnectError(it) } == true
                handleTimedOutOrCancelWriteFailure(
                    disconnectedUnexpectedly = underlyingDisconnect,
                    cause = writeFailure,
                )
            } catch (failure: Exception) {
                failure.suppressCleanup { seal() }
                val missing = failure.isExternalSessionMissing()
                val disconnected = !missing &&
                    failure !is AcpCancelTimeoutException &&
                    failure !is AcpNonRecoverableAttachException && (
                        failure is RecoverableTurnInterruptionException ||
                            (!failure.isProviderWriteOwnershipLost() && AcpBridgeHandle.isDisconnectError(failure))
                        )
                withContext(NonCancellable) {
                    try {
                        if (!sendEntered && attemptedWatermarkWrite) {
                            // Zero bytes touched the wire: roll back against PG's durable frontier.
                            // Mutually exclusive with flush/retirePendingTools so continuation cannot overwrite rollback.
                            failure.suppressCleanup { rollbackIfUnattempted() }
                        } else if (sendEntered && bound) {
                            // sendLine was entered (PossiblySent): retain nextWatermark conservatively unless missing/quarantined.
                            if (missing) {
                                failure.suppressCleanup {
                                    outputWriteMutex.withLock {
                                        cursorQuarantined = true
                                        host.append(listOf(StableContinuationInvalid(ExternalMissing)))
                                    }
                                }
                            }
                            val allowCursor = !missing && !cursorQuarantined
                            failure.suppressCleanup {
                                flush(finalMessage = false, retainCursor = allowCursor, publishEnd = false)
                            }
                            retirePendingTools(
                                "ACP prompt interrupted: ${failure.acpDiagnostic()}",
                                retainCursor = allowCursor,
                                interruptedBy = failure,
                            )
                        }
                    } finally {
                        closeUnattemptedCreated()
                        if (missing || disconnected) {
                            failure.suppressCleanup { handle.closeAttachmentIfMatches(attachedIdentity, planned = false) }
                        }
                    }
                }
                if (!sendEntered && resumeAfterAlert != null && (disconnected || failure is AgyAlertResumeUnavailable)) {
                    host.requireActiveTurn()
                    if (host.hasValidPreemptingControl()) {
                        return PromptExecutionOutcome(RequestFinish.Continue, disconnectedUnexpectedly = disconnected)
                    }
                    if (disconnected) {
                        failure.suppressCleanup { cancelDisconnectedAsks(host) }
                    }
                    throw if (failure is AgyAlertResumeUnavailable) failure
                    else AgyAlertResumeUnavailable(resumeAfterAlert, failure)
                }
                if (disconnected && failure !is RecoverableTurnInterruptionException) {
                    throw RecoverableTurnInterruptionException(failure.acpDiagnostic(), failure)
                }
                throw failure
            } finally {
                seal()
            }
        }

        private suspend fun handleTimedOutOrCancelWriteFailure(
            disconnectedUnexpectedly: Boolean,
            cause: Throwable?,
        ): PromptExecutionOutcome {
            val offline = disconnectedUnexpectedly || !registry.isEnvironmentOnline(client)
            if (offline) {
                val disconnectError = RecoverableTurnInterruptionException(
                    "ACP environment disconnected during cancellation of session '${cursor.externalSessionId}'.",
                    cause,
                )
                withContext(NonCancellable) {
                    disconnectError.suppressCleanup { durablyQuarantine() }
                    disconnectError.suppressCleanup {
                        flush(finalMessage = false, retainCursor = false, publishEnd = false)
                    }
                    retirePendingTools(
                        "ACP prompt interrupted: ${disconnectError.acpDiagnostic()}",
                        retainCursor = false,
                        interruptedBy = disconnectError,
                    )
                    disconnectError.suppressCleanup {
                        handle.closeAttachmentIfMatches(attachedIdentity, planned = false)
                    }
                }
                throw disconnectError
            }
            // Online 8 s budget exhaustion (or online cancel write failure):
            // 1) Ensure attachment retired (planned), 2) hold L, 3) durably quarantine, 4) settle output/tools.
            withContext(NonCancellable) {
                handle.closeAttachmentIfMatches(attachedIdentity, planned = true)
            }
            host.requireActiveTurn()
            durablyQuarantine()
            retirePendingTools(
                "Tool call did not complete before ACP cancellation timed out.",
                retainCursor = false,
            )
            flush(
                finalMessage = false,
                discardBlankMessage = part == Part.Message && text.isBlank(),
                retainCursor = false,
                patchSettings = observedConfigPatch(),
            )
            // Authoritatively check whether an ordinary preempting control remains to drain under L.
            return if (host.hasValidPreemptingControl()) {
                PromptExecutionOutcome(RequestFinish.Continue, disconnectedUnexpectedly = false)
            } else {
                throw AcpCancelTimeoutException(
                    externalSessionId = cursor.externalSessionId,
                    message = cause?.message
                        ?: "ACP cancellation for session '${cursor.externalSessionId}' timed out after 8000 ms.",
                    cause = cause,
                )
            }
        }

        /** Returns a retryable wire alert only after settling this prompt; other errors still throw. */
        private suspend fun finishPrompt(
            result: AcpV1PromptResult,
            cooperativeCancelled: Boolean,
            allowAlertResume: Boolean,
        ): String? {
            val stopReason = result.stopReason.withoutNul()
            val preempted = cooperativeCancelled && stopReason == "cancelled"
            val allowCursor = !cursorQuarantined
            // Keep the buffered answer intact: orphan settlements precede the final answer,
            // which must remain the terminal history event for a successful prompt.
            retirePendingTools(
                "Tool call did not complete before ACP turn ended (stopReason=$stopReason).",
                retainCursor = allowCursor,
            )
            var hasFinalText = part == Part.Message && text.isNotBlank()
            val pending = pendingAlert
            val segmentAlert = when {
                !isAgy -> null
                hasFinalText && isAgyAlertSegment(text) -> text.toString().trim().also {
                    part = null
                    text.clear()
                    hasFinalText = false
                }
                pending is PendingAlert.InCurrentMessage -> pending.raw.trim()
                !hasFinalText && pending is PendingAlert.BeforeBoundary -> pending.message
                else -> null
            }
            pendingAlert = null
            val awaitingNativeAsk = hasNativeAsk && (
                host.storage.hasPendingAcpNativeAsk(host.currentFrontier().revertClock, cursor.externalSessionId) ||
                    host.hasValidPreemptingControl()
                )
            val silentProgressEnd = !preempted && segmentAlert == null && stopReason == "end_turn" &&
                !hasFinalText && !awaitingNativeAsk && (hasPromptProgress || hasNativeAsk)
            val error = when {
                preempted -> null
                segmentAlert != null -> segmentAlert
                stopReason == "cancelled" -> "ACP turn cancelled by the remote client."
                stopReason != "end_turn" -> "ACP turn stopped with reason: $stopReason"
                !hasFinalText && !awaitingNativeAsk && !silentProgressEnd ->
                    "ACP turn stopped with reason: end_turn (no final message)."
                else -> null
            }
            val silentFinal = if (silentProgressEnd) {
                StableAssistantMessage(content = emptyList(), phase = MessagePhase.FinalAnswer)
            } else null
            val usage = latestUsage ?: result.usage
            val meta = promptMetadata(result, usage, measureAgyResponse = isAgy && error == null && hasFinalText)
            flush(
                finalMessage = stopReason == "end_turn" && error == null && hasFinalText && !awaitingNativeAsk,
                discardBlankMessage = part == Part.Message && !hasFinalText,
                trailing = listOfNotNull(silentFinal, meta, continuation.takeIf { allowCursor }),
                retainCursor = allowCursor,
                patchSettings = observedConfigPatch(),
            )
            if (error == null) return null
            if (allowAlertResume && stopReason == "end_turn" && segmentAlert != null && isTransientAgyAlert(segmentAlert)) {
                return segmentAlert
            }
            throw IllegalStateException(error)
        }

        private suspend fun addText(next: Part, delta: String) {
            if (delta.isEmpty()) return
            if (isAgy) {
                val pending = pendingAlert as? PendingAlert.InCurrentMessage
                when (next) {
                    Part.Message -> {
                        if (pending != null) {
                            pendingAlert = null
                            appendText(Part.Message, pending.raw)
                        }
                        if (isAgyWireAlertFrame(delta)) {
                            pendingAlert = PendingAlert.InCurrentMessage(delta)
                            return
                        }
                    }
                    Part.Reasoning -> if (pending != null) {
                        if (part == Part.Message && text.isNotEmpty()) {
                            pendingAlert = null
                            appendText(Part.Message, pending.raw)
                        } else if (part == null) {
                            pendingAlert = PendingAlert.BeforeBoundary(pending.raw.trim())
                        }
                    }
                }
            }
            appendText(next, delta)
        }

        private suspend fun appendText(next: Part, delta: String) {
            if (part != next) {
                flush(finalMessage = false)
                part = next
                text.append(delta)
                sink.emit(when (next) {
                    Part.Message -> AgentStreamEvent.MessageStarted()
                    Part.Reasoning -> AgentStreamEvent.ReasoningStarted()
                })
            } else {
                text.append(delta)
            }
            sink.emit(when (next) {
                Part.Message -> AgentStreamEvent.TextDelta(delta = delta)
                Part.Reasoning -> AgentStreamEvent.ReasoningDelta(delta = delta)
            })
        }

        private suspend fun flush(
            finalMessage: Boolean,
            discardBlankMessage: Boolean = false,
            trailing: List<AgentCommit> = emptyList(),
            retainCursor: Boolean = true,
            publishEnd: Boolean = true,
            patchSettings: SettingsPatch? = null,
        ) {
            val endingPart = part
            if (isAgy && !finalMessage) {
                val pending = pendingAlert
                if (part == Part.Message && isAgyAlertSegment(text)) {
                    pendingAlert = PendingAlert.BeforeBoundary(text.toString().trim())
                    part = null
                    text.clear()
                } else if (pending is PendingAlert.InCurrentMessage) {
                    pendingAlert = PendingAlert.BeforeBoundary(pending.raw.trim())
                }
            }
            if (discardBlankMessage && part == Part.Message && text.isBlank()) {
                part = null
                text.clear()
            }
            val output = when (part) {
                Part.Reasoning -> StableReasoning(ResponseItem.Reasoning(
                    summary = listOf(ReasoningItemReasoningSummary.SummaryText(text = text.toString())),
                ))
                Part.Message -> {
                    val body = text.toString()
                    StableAssistantMessage(
                        phase = if (finalMessage) MessagePhase.FinalAnswer else MessagePhase.Commentary,
                        content = listOf(ContentItem.OutputText(text = body)),
                    )
                }
                null -> null
            }
            val batch = listOfNotNull(output) + trailing
            if (batch.isNotEmpty() || patchSettings != null) commitOutput(batch, retainCursor, patchSettings)
            if (!finalMessage && output is StableAssistantMessage && output.text.isNotBlank()) hasPromptProgress = true
            part = null
            text.clear()
            if (endingPart != null && publishEnd) sink.emit(AgentStreamEvent.PartEnded)
        }

        private suspend fun commitOutput(
            batch: List<AgentCommit>,
            retainCursor: Boolean = true,
            patchSettings: SettingsPatch? = null,
        ) {
            outputWriteMutex.withLock {
                val allowCursor = retainCursor && !cursorQuarantined
                val filteredBatch = if (allowCursor) batch else batch.filterNot { it === continuation }
                val refresh = allowCursor && continuation !in filteredBatch &&
                    filteredBatch.any { it.commitType in AgentCommitType.ContinuationInvalidatingTypes }
                val finalBatch = if (refresh) filteredBatch + continuation else filteredBatch
                if (finalBatch.isNotEmpty() || patchSettings != null) {
                    host.append(finalBatch, patchSettings)
                }
            }
        }

        private suspend fun applyUpdate(update: AcpV1SessionUpdate) {
            // Keep wire identities intact for correlation; sanitize only persisted payloads.
            val obj = update.updateObject.withoutNul()
            when (update.updateType) {
                "plan", "tool_call", "tool_call_update" -> Unit
                else -> mirrors.reset()
            }
            when (update.updateType) {
                "agent_thought_chunk" ->
                    addText(Part.Reasoning, (obj["content"] as? JsonObject)?.stringField("text").orEmpty())
                "agent_message_chunk", "assistant_message" ->
                    addText(Part.Message, ((obj["content"] as? JsonObject)?.stringField("text") ?: obj.stringField("text")).orEmpty())
                "tool_call", "tool_call_update" -> {
                    val callId = update.updateObject.stringField("toolCallId") ?: return
                    applyToolUpdate(callId, obj)
                }
                "plan" -> {
                    val note = obj.toNativeTodoCommitOrNull() ?: return mirrors.reset()
                    persistTodo(note, update.updateObject.stringField("toolCallId"), tool = false, pending = null)
                }
                "usage_update" -> {
                    val used = (obj["used"] as? JsonPrimitive)?.longOrNull ?: return
                    val size = (obj["size"] as? JsonPrimitive)?.longOrNull ?: 0L
                    latestUsage = AcpContextUsage(used = used, size = size)
                }
                "config_option_update" -> observedConfigPatch()?.let { patch ->
                    outputWriteMutex.withLock { host.append(emptyList(), patchSettings = patch) }
                }
            }
        }

        private suspend fun persistTodo(note: StableMessageCommit, id: String?, tool: Boolean, pending: PendingRecord?) {
            val output = if (mirrors.accept(note, tool, id)) listOf(note) else emptyList()
            if (pending != null) {
                outputWriteMutex.withLock { host.settlePending(pending, completed = null, trailingCommits = output) }
            } else if (output.isNotEmpty()) commitOutput(output)
            hasPromptProgress = true
        }

        private suspend fun applyToolUpdate(callId: String, obj: JsonObject) {
            if (callId in settledToolCalls) return
            // Late tool_call_update frames may carry only the ID, even after reconnecting.
            val persistedAsks = persistedAskCallIds ?: host.storage.getAskUsersAt(Int.MAX_VALUE)
                .mapNotNullTo(HashSet()) { entry ->
                    (entry.source as? AskUserSource.AcpNative)
                        ?.takeIf { it.externalSessionId == cursor.externalSessionId }
                        ?.toolCallId
                }.also { persistedAskCallIds = it }
            if (callId in persistedAsks) {
                hasNativeAsk = true
                settledToolCalls.add(callId)
                return
            }
            val call = toolCalls[callId]
            val merged = JsonObject(call?.payload.orEmpty() + obj)
            val status = merged.stringField("status") ?: "pending"
            val previous = call?.pending
            val handled = merged.handleNativePlanTool(status,
                cache = { toolCalls[callId] = ToolCall(merged, previous) },
                complete = { note ->
                    persistTodo(note, callId, tool = true, pending = previous)
                    toolCalls.remove(callId)
                    settledToolCalls.add(callId)
                },
            )
            if (handled) return
            mirrors.reset()
            flush(finalMessage = false)
            if (merged.stringField("name") == "ask_question") {
                val args = merged.toNativeAskArgs()
                if (status in NativeAskStatuses) {
                    // Some peers announce the tool before supplying the questions.
                    if (args == null) {
                        toolCalls[callId] = ToolCall(merged, previous)
                    } else {
                        host.requireActiveTurn()
                        host.createAskUser(
                            args, AskUserDeliveryMode.SteerTurn, AskUserSource.AcpNative(cursor.externalSessionId, callId),
                        )
                        hasNativeAsk = true
                        finishToolCall(callId, previous, null)
                    }
                    return
                }
                if (status == "completed" && args != null) {
                    finishToolCall(callId, previous, null)
                    return
                }
            }

            val tool = AcpToolProjection(callId.withoutNul(), merged)
            if (status in ActiveToolStatuses) {
                val next = tool.pending(status)
                outputWriteMutex.withLock {
                    if (previous == null) host.addPending(next)
                    else if (next != previous) host.replacePending(previous, next)
                }
                toolCalls[callId] = ToolCall(merged, next)
            } else if (status == "completed" || status == "failed") {
                finishToolCall(callId, previous, tool.completed(status))
            } else {
                toolCalls[callId] = ToolCall(merged, previous)
            }
        }

        private suspend fun finishToolCall(
            callId: String,
            pending: PendingRecord?,
            completed: AgentCommit?,
        ) {
            if (pending != null) {
                outputWriteMutex.withLock {
                    host.settleAcpTool(pending, completed, continuation.takeIf { !cursorQuarantined })
                }
            } else if (completed != null) {
                commitOutput(listOf(completed))
            }
            if (completed != null) hasPromptProgress = true
            toolCalls.remove(callId)
            settledToolCalls.add(callId)
        }

        private suspend fun retirePendingTools(
            message: String,
            retainCursor: Boolean = true,
            interruptedBy: Exception? = null,
        ) {
            val calls = toolCalls.values.iterator()
            while (calls.hasNext()) {
                val pending = calls.next().pending ?: continue
                suspend fun settle() {
                    outputWriteMutex.withLock {
                        val retainedCursor = continuation.takeIf { retainCursor && !cursorQuarantined }
                        host.settleAcpTool(pending, pending.failAcpTool(message), retainedCursor)
                    }
                    calls.remove()
                }
                if (interruptedBy == null) settle() else interruptedBy.suppressCleanup { settle() }
            }
        }

        private fun observedConfigPatch(): SettingsPatch? {
            val options = handle.currentSessionConfig(cursor.clientConfigId, cursor.cwd, client.launchKey())
                ?.takeIf { it.matchesContinuation(cursor) }?.options ?: return null
            return { current -> current.copy(runner = current.acpRunner.copy(lastKnownConfigOptions = options)) }
        }

        private suspend fun promptMetadata(
            result: AcpV1PromptResult,
            usage: AcpContextUsage?,
            measureAgyResponse: Boolean,
        ): LlmRequestMeta? {
            // agy reports per-prompt outputTokens including thoughtTokens, not context usage.
            val output = result.outputTokens
            val elapsed = result.elapsedNanoseconds
            if (measureAgyResponse && result.stopReason == "end_turn" && output != null && elapsed != null) {
                val previous = if (usage == null) {
                    host.storage.latestAcpCommit(host.currentFrontier(), AgentCommitType.LlmRequestMetaTypes) as? LlmRequestMeta
                } else null
                val context = usage?.used ?: previous?.totalTokens
                if (context != null) return LlmRequestMeta.Response(
                    totalTokens = context,
                    elapsedNanoseconds = elapsed,
                    outputTokens = output,
                    contextWindowTokens = usage?.normalizedContextWindowTokens() ?: previous?.contextWindowTokens,
                    timingScope = LlmRequestMeta.ResponseTimingScope.PromptTurn,
                )
            }
            return usage?.let { LlmRequestMeta.Usage(it.used, it.normalizedContextWindowTokens()) }
        }
    }

    private data class ToolCall(val payload: JsonObject, val pending: PendingRecord?)

    private enum class Part { Message, Reasoning }

    @OptIn(ExperimentalUuidApi::class)
    override suspend fun compact(
        host: ProviderHost,
        prefix: AgentContextPrefixSource,
        trigger: CompactionTrigger,
        reason: CompactionReason,
        phase: CompactionPhase,
    ): Int {
        try {
            val frontier = host.currentFrontier()
            val settings = host.storage.acpSettingsAt(frontier)
            val resolvedPrefix = prefix.resolve(settings, includeWorkspaceDocs = false)
            val staticSystemPrompt = renderAcpSystemPromptAppend(resolvedPrefix)
            val active = host.storage.activeAcpContinuation(settings, frontier)
                ?.takeIf { it.lastDispatchedCommitIndex != null }
            val headIndex = host.storage.headIndexAt(frontier)
            val checkpoint = AcpSwitchCodec.summaryCheckpoint(
                host.storage.activeMessageWindowAt(headIndex, frontier.revertClock),
                host.storage.buildCompactionRetainedItems(headIndex, frontier.revertClock),
            )
            val nextSettings = settings.copy(
                windowNumber = settings.windowNumber + 1,
                previousWindowId = settings.windowId,
                windowId = Uuid.generateV7().toString(),
            )
            suspend fun commitCheckpoint(
                cursor: ContinuationCursor.Acp?,
                usage: AcpContextUsage? = null,
                invalidationReason: String = "compaction_summary",
            ): Int =
                host.storage.commitRetainedView(listOfNotNull(
                    checkpoint, nextSettings, LlmRequestMeta.Compaction(usage?.used ?: 0L),
                    cursor?.let { StableContinuation(it, frontier.revertClock.value) }
                        ?: StableContinuationInvalid(invalidationReason),
                    StableResume(reason = null, commandId = null).takeIf { trigger == CompactionTrigger.Auto },
                ), headIndex, frontier.revertClock) { batch, through -> host.commit(frontier, batch, replayThrough = through) }

            if (active == null) return commitCheckpoint(null)
            val key = settings.bridgeKey()
            return registry.withBridgeChecked(key) { handle, client, requireCurrent ->
                try {
                    host.requireActiveTurn()
                    requireCurrent()
                    val recovery = AttachRecoveryBudget(
                        isAgy = isAgyCommand(client.command),
                        client = client,
                        timeSource = timeSource,
                    )
                    val attached = attachWithRecovery(
                        host = host,
                        handle = handle,
                        client = client,
                        settings = settings,
                        expectedExternalSessionId = active.externalSessionId,
                        historyPrompt = null,
                        staticSystemPrompt = staticSystemPrompt,
                        checkPreemption = false,
                        requireCurrent = requireCurrent,
                        recovery = recovery,
                    ) ?: error("Compaction attach unexpectedly deferred.")
                    if (attached is AcpAttachResult.ExternalMissing) {
                        attached.logMissing()
                        return@withBridgeChecked attached.keepCause {
                            commitCheckpoint(null, invalidationReason = ExternalMissing)
                        }
                    } else if (handle.supportsNativeCompact) {
                        host.requireActiveTurn()
                        requireCurrent()
                        val result = handle.compactNative(
                            externalSessionId = attached.externalSessionId,
                            expectedModelTarget = settings.acpRunner.providerConfig.configOverrides["model"],
                            rearmStaticSystemPrompt = staticSystemPrompt,
                        )
                        check(result.stopReason == "end_turn") {
                            "ACP /compact stopped with reason: ${result.stopReason.withoutNul()}"
                        }
                        return@withBridgeChecked commitCheckpoint(active, result.usage)
                    }
                    commitCheckpoint(null).also { withContext(NonCancellable) { handle.closeBridge() } }
                } catch (failure: Exception) {
                    withContext(NonCancellable) { failure.suppressCleanup { handle.closeBridge() } }
                    if (failure.isExternalSessionMissing()) {
                        failure.suppressCleanup { host.append(listOf(StableContinuationInvalid(ExternalMissing))) }
                    }
                    if (failure !is AcpNonRecoverableAttachException &&
                        !failure.isProviderWriteOwnershipLost() &&
                        AcpBridgeHandle.isDisconnectError(failure)
                    ) throw RecoverableTurnInterruptionException(
                        "ACP disconnected during compaction: ${failure.acpDiagnostic()}", failure,
                    )
                    throw failure
                }
            }
        } catch (failure: Exception) {
            throw failure
        }
    }

    override suspend fun completeToolCall(host: ProviderHost, completed: AgentCommit.CompletedTool): Int =
        error("ACP tools run on the remote client and cannot be completed by the host.")

    override suspend fun clearPending(
        host: ProviderHost,
        message: String,
        includeAwaits: Boolean,
        onCommitted: (Int) -> Unit,
    ): Int {
        val frontier = host.currentFrontier()
        var index = frontier.mainTrackIndex
        if (index < 0) return index
        val active = host.storage.activeAcpContinuation(host.storage.acpSettingsAt(frontier), frontier)
        val continuation = active?.let { StableContinuation(it, frontier.revertClock.value) }
        val detail = message.withoutNul()
        val pendingSnapshot = host.storage.getEffectivePendingCommitAt(frontier.mainTrackIndex, frontier.revertClock)
            ?.commit as? UnstableSnapshot
        for (pending in pendingSnapshot?.events.orEmpty()) {
            if (pending is PendingAwaitRecord && !includeAwaits) continue
            val completed = when (pending) {
                is PendingToolCall -> pending.toFailedToolEvent(detail)
                is PendingServerToolSearch -> null
                else -> pending.failAcpTool(detail)
            }
            index = host.settleAcpTool(pending, completed, continuation)
            onCommitted(index)
        }
        return index
    }

    private fun KodexAgentSettings.bridgeKey() = AcpBridgeKey(agentId, cwd, acpRunner.providerConfig.clientConfigId)

    public companion object {
        public fun continuationPrompt(
            reason: ResumeReason = ResumeReason.RecoveryAfterDisconnect,
        ): String = when (reason) {
            ResumeReason.UserRequested,
            ResumeReason.SubagentCompletionRequired,
            -> "Continue where you left off in the conversation's language and review the latest session state."
            ResumeReason.RecoveryAfterDisconnect -> AcpRecoveryContinuationPrompt
            ResumeReason.ExecutionReconfigured ->
                "The execution configuration was updated mid-turn (for example, the working directory, runner, " +
                    "or ACP options). Continue the task under the new configuration in the conversation's language."
        }
    }
}

private suspend fun cancelDisconnectedAsks(host: ProviderHost) = withContext(NonCancellable) {
    (host as? AskUserWaiterCleanup)?.cancelPendingAskUsers(AskUserCancellationReason.WaiterDisconnected)
}

private fun buildBusinessParts(
    inboundParts: List<AcpPromptPart>,
    turn: ProviderTurn,
): List<AcpPromptPart>? {
    val reason = turn.resumeReason
    if (inboundParts.isNotEmpty()) {
        return buildList {
            if (reason == ResumeReason.ExecutionReconfigured) {
                add(AcpPromptPart.Text(AcpLlmProvider.continuationPrompt(reason)))
            }
            addAll(inboundParts)
        }
    }
    if (reason != null) {
        return listOf(AcpPromptPart.Text(AcpLlmProvider.continuationPrompt(reason)))
    }
    return when (turn.continuationObligation) {
        ContinuationObligation.SettledWork -> listOf(AcpPromptPart.Text(AcpSettledWorkContinuationPrompt))
        ContinuationObligation.InterruptedWork -> listOf(AcpPromptPart.Text(AcpInterruptedWorkContinuationPrompt))
        ContinuationObligation.None -> inboundParts.takeIf { turn.resumeRequested }
    }
}

private val KodexAgentSettings.acpRunner: AgentRunnerSettings.Acp
    get() = runner as? AgentRunnerSettings.Acp ?: error("ACP provider requires an ACP runner.")

private suspend fun KodexAgentStorage.latestAcpCommit(frontier: MainTrackFrontier, types: Set<AgentCommitType>): AgentCommit? =
    getLastCommitsIn(0..frontier.mainTrackIndex, types, limit = 1, expectedRevertClock = frontier.revertClock)
        .lastOrNull()?.commit

private suspend fun KodexAgentStorage.acpSettingsAt(frontier: MainTrackFrontier): KodexAgentSettings =
    checkNotNull(latestAcpCommit(frontier, AgentCommitType.SettingsTypes) as? KodexAgentSettings) {
        "No settings at ACP frontier $frontier."
    }

private suspend fun KodexAgentStorage.headIndexAt(frontier: MainTrackFrontier): Int {
    val head = currentHead()
    if (head.revertClock != frontier.revertClock) throw RevertClockMismatchException(frontier.revertClock, head.revertClock)
    return head.headIndex
}

private suspend fun ProviderHost.settleAcpTool(
    pending: PendingRecord,
    completed: AgentCommit?,
    continuation: StableContinuation?,
): Int = settlePending(
    pending,
    completed as? AgentCommit.CompletedTool,
    trailingCommits = listOfNotNull(
        completed?.takeUnless { it is AgentCommit.CompletedTool },
        continuation?.takeIf { completed != null && completed.commitType in AgentCommitType.ContinuationInvalidatingTypes },
    ),
)

private fun AcpAttachResult.ExternalMissing.logMissing() {
    AcpProviderLogger.info(cause) { "ACP session '$externalSessionId' no longer exists." }
}

private fun Exception.isExternalSessionMissing(): Boolean =
    this is AcpRpcException && AcpBridgeHandle.isExternalMissingError(this)

private fun Throwable.acpDiagnostic(): String = formatMcpDiagnostic(this).withoutNul()

private inline fun <T> AcpAttachResult.ExternalMissing.keepCause(action: () -> T): T = try {
    action()
} catch (failure: Exception) {
    failure.addSuppressedIfSafe(cause)
    throw failure
}

private suspend fun Exception.suppressCleanup(action: suspend () -> Unit) {
    try {
        action()
    } catch (cleanup: Exception) {
        addSuppressedIfSafe(cleanup)
    }
}

internal fun formatSteerAsPromptParts(events: List<AgentCommit.Steerable>): List<AcpPromptPart> = buildList {
    for (event in events) {
        when (event) {
            is StableUserMessage -> for (item in event.content) {
                when (item) {
                    is ContentItem.InputText -> if (item.text.isNotEmpty()) add(AcpPromptPart.Text(item.text))
                    is ContentItem.OutputText -> if (item.text.isNotEmpty()) add(AcpPromptPart.Text(item.text))
                    is ContentItem.InputImage -> parseDataUrl(item.imageUrl)?.let { (mime, b64) ->
                        add(AcpPromptPart.Image(mime, b64))
                    }
                }
            }
            is StableAskUserEvent -> {
                val answersText = event.response.answers.entries.joinToString("\n") { (qid, ans) ->
                    "- $qid: ${ans.answers.joinToString(", ")}"
                }
                add(AcpPromptPart.Text("[User answered ask #${event.askId.value}]\n$answersText"))
            }
            is StableScheduleEvent -> add(AcpPromptPart.Text(event.promptText))
            is StableSubagentCompletedEvent -> add(AcpPromptPart.Text("[${event.notice}]"))
            is StableSubagentAskEvent -> add(AcpPromptPart.Text("[${event.notice}]"))
            is StableTerminalExitedEvent -> add(AcpPromptPart.Text("[${event.notice}]"))
            is StableAgentMessage -> {
                val text = event.content.filterIsInstance<AgentMessageInputContent.InputText>().joinToString("\n") { it.text }
                if (text.isNotEmpty()) add(AcpPromptPart.Text(text))
            }
            is StableAssistantMessage -> {
                val text = event.content.filterIsInstance<ContentItem.OutputText>().joinToString("\n") { it.text }
                if (text.isNotEmpty()) add(AcpPromptPart.Text(text))
            }
            is StableDeveloperMessage -> {
                val text = event.content.filterIsInstance<ContentItem.InputText>().joinToString("\n") { it.text }
                if (text.isNotEmpty()) add(AcpPromptPart.Text(text))
            }
        }
    }
}

private fun parseDataUrl(url: String): Pair<String, String>? {
    if (!url.startsWith("data:")) return null
    val comma = url.indexOf(',')
    if (comma <= 5) return null
    val header = url.substring(5, comma)
    if (!header.endsWith(";base64")) return null
    val mime = header.removeSuffix(";base64").ifBlank { "image/png" }
    return mime to url.substring(comma + 1)
}

private fun JsonObject.booleanField(name: String): Boolean =
    (get(name) as? JsonPrimitive)?.booleanOrNull == true

internal fun JsonObject.toNativeAskArgs(): RequestUserInputArgs? {
    val questions = sequenceOf(get("args"), get("rawInput"))
        .mapNotNull { (it as? JsonObject)?.get("questions") as? JsonArray }
        .firstOrNull { it.isNotEmpty() } ?: return null
    val normalized = questions.mapIndexed { index, item ->
        val obj = item as? JsonObject ?: return null
        val question = obj.stringField("question")?.takeIf { it.isNotBlank() } ?: return null
        val options = (obj["options"] as? JsonArray)?.mapNotNull {
            when (it) {
                is JsonPrimitive -> it.takeIf { it.isString }?.content?.let { label ->
                    RequestUserInputQuestionOption(label, "")
                }
                is JsonObject -> it.stringField("label")?.let { label ->
                    RequestUserInputQuestionOption(label, it.stringField("description").orEmpty())
                }
                else -> null
            }
        }?.takeIf { it.isNotEmpty() }
        RequestUserInputQuestion(
            id = obj.stringField("id")?.takeIf { it.isNotBlank() } ?: "question-${index + 1}",
            header = obj.stringField("header").orEmpty(),
            question = question,
            isOther = true,
            isSecret = obj.booleanField("isSecret") || obj.booleanField("is_secret"),
            options = options,
            isMultiSelect = obj.booleanField("isMultiSelect") || obj.booleanField("is_multi_select"),
        )
    }
    return RequestUserInputArgs(normalized)
        .takeIf { it.questions.map { q -> q.id }.distinct().size == normalized.size }
}
