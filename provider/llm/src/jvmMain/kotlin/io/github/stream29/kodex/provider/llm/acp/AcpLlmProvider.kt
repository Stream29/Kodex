package io.github.stream29.kodex.provider.llm.acp

import io.github.stream29.kodex.acp.backend.AcpEnvironmentOfflineException
import io.github.stream29.kodex.acp.backend.launchKey
import io.github.stream29.kodex.acp.contract.isAgyCommand
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.*

import io.github.oshai.kotlinlogging.KotlinLogging
import io.github.stream29.kodex.acp.contract.AcpClientConfig
import io.github.stream29.kodex.acp.contract.AcpContextUsage
import io.github.stream29.kodex.agentcontext.prefix.render.renderAcp
import io.github.stream29.kodex.agentruntime.contract.AcpBridgeKey
import io.github.stream29.kodex.agentruntime.contract.RecoverableTurnInterruptionException
import io.github.stream29.kodex.agentstate.contract.AgentContextPrefixSource
import io.github.stream29.kodex.provider.llm.AcpOutputSealMode
import io.github.stream29.kodex.provider.llm.LlmProtocol
import io.github.stream29.kodex.agentstate.contract.AgentStreamEvent
import io.github.stream29.kodex.provider.llm.ContinuationObligation
import io.github.stream29.kodex.agentstate.contract.getStateAndPendingAt
import io.github.stream29.kodex.provider.llm.ModelRequest
import io.github.stream29.kodex.provider.llm.ProviderStreamSink
import io.github.stream29.kodex.provider.llm.ProviderTurn
import io.github.stream29.kodex.agentstate.contract.ProviderUnavailableException
import io.github.stream29.kodex.agentstate.contract.RequestFinish
import io.github.stream29.kodex.provider.llm.SteerPreflightResult
import io.github.stream29.kodex.provider.llm.SwitchCodec
import io.github.stream29.kodex.agentstate.contract.isProviderWriteOwnershipLost
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.AskId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCommit
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.CommitType
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentRunnerSettings
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AskUserDeliveryMode
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AskUserSource
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.Continuation
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.KodexAgentSettings
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.LlmRequestMeta
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableAgentMessage
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableAskUserEvent
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AssistantMessage
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.IndexEvent
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableReasoning
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableRetry
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableScheduleEvent
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableSubagentAskEvent
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableSubagentCompletedEvent
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.Resume
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableTerminalExitedEvent
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableUserMessage
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.PendingAcpToolCall
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.PendingRecord
import io.github.stream29.kodex.agentstorage.contract.AcpNativeAskFenceMismatchException
import io.github.stream29.kodex.agentstorage.contract.KodexAgentStorage
import io.github.stream29.kodex.agentstorage.contract.MainTrackFrontier
import io.github.stream29.kodex.agentstorage.contract.MainTrackFrontierMismatchException
import io.github.stream29.kodex.agentstorage.contract.PendingRecordMismatchException
import io.github.stream29.kodex.agentstorage.contract.RevertClock
import io.github.stream29.kodex.agentstorage.contract.RevertClockMismatchException
import io.github.stream29.kodex.agentstorage.contract.TimelineHead
import io.github.stream29.kodex.agentstorage.contract.filterPendingAcpNativeAsks
import io.github.stream29.kodex.agentstorage.contract.getAskUsersAt
import io.github.stream29.kodex.agentstorage.contract.getCommitsIn
import io.github.stream29.kodex.agentstorage.contract.getSettingsAtOrNull
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.ResumeReason
import io.github.stream29.kodex.agentturn.contract.TurnCancellingException
import io.github.stream29.kodex.agentturn.contract.TurnInvalidException
import io.github.stream29.kodex.mcp.contract.formatMcpDiagnostic
import io.github.stream29.kodex.openai.AgentMessageInputContent
import io.github.stream29.kodex.openai.CompactionPhase
import io.github.stream29.kodex.openai.CompactionReason
import io.github.stream29.kodex.openai.CompactionTrigger
import io.github.stream29.kodex.openai.ContentItem
import io.github.stream29.kodex.openai.MessagePhase
import io.github.stream29.kodex.openai.ReasoningItemReasoningSummary
import io.github.stream29.kodex.openai.ResponseItem
import io.github.stream29.kodex.tool.requestuserinput.InvalidAskUserException
import io.github.stream29.kodex.tool.requestuserinput.RequestUserInputArgs
import io.github.stream29.kodex.tool.requestuserinput.RequestUserInputQuestion
import io.github.stream29.kodex.tool.requestuserinput.RequestUserInputQuestionOption
import io.github.stream29.kodex.tool.requestuserinput.requireValidRequestUserInputArgs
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
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.longOrNull
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import kotlin.time.ComparableTimeMark
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeSource
import kotlin.uuid.ExperimentalUuidApi
import kotlin.uuid.Uuid

private val AcpProviderLogger = KotlinLogging.logger {}
private val ActiveToolStatuses = setOf("pending", "in_progress", "running")
private val NativeAskStatuses = setOf("pending", "in_progress")
private const val ExternalMissing = ExternalSessionMissingInvalidationReason
private val AgyColdAttachTotalBudget: Duration = 45.seconds
private val AgyColdAttachAttemptTimeout: Duration = 20.seconds
private val AgyColdAttachRetryBackoff: Duration = 100.milliseconds

private val AgyAlertRetryDelaysMs = longArrayOf(1_000L, 2_000L)

private typealias SettingsPatch = (KodexAgentSettings) -> KodexAgentSettings?

internal const val AcpInterruptedWorkContinuationPrompt: String =
    "The previous execution was interrupted before a confirmed completion. " +
        "First inspect the actual outcome, already committed tool results, and external side effects; " +
        "if you were waiting on an event, resume awaiting the original event IDs; " +
        "consume any result that already exists instead of repeating completed work; " +
        "do not automatically redo non-idempotent actions whose outcome cannot be verified. " +
        "Continue in the conversation's language."

internal const val AcpRecoveryContinuationPrompt: String = AcpInterruptedWorkContinuationPrompt

internal const val AcpSettledWorkContinuationPrompt: String =
    "The pending wait or tool operation has settled; continue the task in the conversation's language."

internal const val AcpMaxBoundedRecoveryAttempts: Int = 3
internal const val AcpRecoveryRealProgressMessage: String = "ACP recovery observed real progress."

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

/** ACP Turn execution; bridge residency belongs to the registry. */
internal class AcpLlmProvider(
    private val agentId: AgentId,
    private val registry: DefaultAcpBridgeRegistry,
    private val readHistoryBound: (suspend (AgentId, MainTrackFrontier) -> Long)? = null,
    private val timeSource: TimeSource.WithComparableMarks = registry.timeSource,
) : LlmProtocol {
    private var agyAlertRetries = 0

    override val replay: SwitchCodec get() = AcpSwitchCodec

    internal suspend fun <T> withReconfiguredOptions(
        previous: KodexAgentSettings,
        target: KodexAgentSettings,
        continuation: Continuation?,
        continuationReused: Boolean,
        beforeWrite: suspend () -> Unit,
        commit: suspend (report: (AcpConfigCommit) -> Unit) -> T,
    ): T {
        if (!continuationReused || continuation !is Continuation.Acp ||
            !AcpSwitchCodec.canReuseContinuation(previous, continuation, target)
        ) return commit {}
        val old = previous.acpRunner
        val next = target.acpRunner
        if (old.providerConfig.configOverrides == next.providerConfig.configOverrides) return commit {}
        return registry.withLiveConfigOptions(
            target.bridgeKey(), continuation.externalSessionId, old, next, beforeWrite, commit,
        )
    }

    override suspend fun beforeConsumeSteer(
        host: ModelRequest,
        settings: KodexAgentSettings,
        controlsVersion: Long?,
    ): SteerPreflightResult {
        host.requireActiveTurn()
        val key = settings.bridgeKey()
        val waitResult = try {
            registry.awaitEnvironmentAvailable(
                key = key,
                requireActiveTurn = host::requireActiveTurn,
                currentControlsVersion = host::currentControlsVersion,
                observeControlsVersion = host::observeControlsVersion,
                baselineControlsVersion = controlsVersion,
            )
        } catch (unavailable: AcpClientUnavailableException) {
            throw ProviderUnavailableException(
                unavailable.clientConfigId,
                unavailable.message ?: "ACP client profile '${unavailable.clientConfigId}' is unavailable.",
            )
        }
        return when (waitResult) {
            AcpEnvironmentWaitResult.AlreadyOnline -> SteerPreflightResult.Ready
            AcpEnvironmentWaitResult.EnvironmentOnline,
            AcpEnvironmentWaitResult.ControlsChanged,
            -> SteerPreflightResult.YieldToSafepoint
        }
    }

    private data class ColdStartInputs(
        val directParts: List<AcpPromptPart>,
        val historyInstruction: String?,
        val directRangeLeftExclusive: Long,
    )

    private class AttachRecoveryActivity(
        private val client: AcpClientConfig,
        timeSource: TimeSource.WithComparableMarks,
        isAgy: Boolean,
    ) {
        private val startedAt: ComparableTimeMark = timeSource.markNow()
        val deadline: ComparableTimeMark? = if (isAgy) startedAt + AgyColdAttachTotalBudget else null
        private var retriesRemaining: Int = if (isAgy) 1 else 0
        private var attempts: Int = 0
        private var firstRetryableFailure: AcpAttachFailure? = null

        fun nextAttemptTimeout(): Duration? {
            val limit = deadline ?: return null
            val remaining = (-limit.elapsedNow()).coerceAtLeast(Duration.ZERO)
            return minOf(remaining, AgyColdAttachAttemptTimeout)
        }

        fun recordAttempt() {
            attempts++
        }

        fun tryConsumeRetry(failure: AcpAttachFailure): Boolean {
            if (!failure.retryable || retriesRemaining <= 0) return false
            val remaining = deadline?.let { (-it.elapsedNow()).coerceAtLeast(Duration.ZERO) }
            if (remaining != null && remaining <= AgyColdAttachRetryBackoff) return false
            if (firstRetryableFailure == null) firstRetryableFailure = failure
            retriesRemaining--
            return true
        }

        fun terminate(failure: AcpAttachFailure): AcpAttachFailure = buildActivityAttachFailure(
            client = client,
            attempts = attempts,
            elapsedMs = startedAt.elapsedNow().inWholeMilliseconds.coerceAtLeast(0L),
            budgetMs = if (deadline != null) AgyColdAttachTotalBudget.inWholeMilliseconds else null,
            finalFailure = failure,
            firstFailure = firstRetryableFailure,
        )
    }

    private sealed interface PreemptibleOutcome<out T> {
        data class Completed<T>(val value: T) : PreemptibleOutcome<T>
        data object Preempted : PreemptibleOutcome<Nothing>
    }

    private suspend fun <T> runPreemptible(
        host: ModelRequest,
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
        host: ModelRequest,
        handle: AcpBridgeHandle,
        client: AcpClientConfig,
        settings: KodexAgentSettings,
        expectedExternalSessionId: String?,
        historyPrompt: String?,
        systemPromptAppend: String,
        checkPreemption: Boolean,
        requireCurrent: () -> Unit,
        activity: AttachRecoveryActivity,
    ): AcpAttachResult? {
        while (true) {
            currentCoroutineContext().ensureActive()
            host.requireActiveTurn()
            requireCurrent()
            handle.requireExpectedGeneration(client)
            if (checkPreemption && host.hasValidPreemptingControl()) return null

            val attemptTimeout = activity.nextAttemptTimeout()
            activity.recordAttempt()

            val createdResult = AtomicReference<AcpAttachResult.Created?>(null)
            var handedOff = false
            val retryFailure: AcpAttachFailure = try {
                val attachOutcome = runPreemptible(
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
                        frozenDefaultModel = settings.acpRunner.frozenDefaultModel,
                        newSessionHistoryPrompt = historyPrompt,
                        systemPromptAppend = systemPromptAppend,
                        coldAttachTimeout = attemptTimeout,
                        activityDeadline = activity.deadline,
                    ).also { attachedResult ->
                        if (attachedResult is AcpAttachResult.Created) {
                            createdResult.set(attachedResult)
                        }
                    }
                }
                when (attachOutcome) {
                    PreemptibleOutcome.Preempted -> return null
                    is PreemptibleOutcome.Completed -> {
                        val result = attachOutcome.value
                        currentCoroutineContext().ensureActive()
                        host.requireActiveTurn()
                        requireCurrent()
                        if (result !is AcpAttachResult.ExternalMissing) {
                            handle.requireExpectedGeneration(client)
                            handle.requireAttachmentReady(client, settings.cwd, result.externalSessionId)
                        }
                        if (checkPreemption && host.hasValidPreemptingControl()) {
                            return null
                        }
                        handedOff = true
                        return result
                    }
                }
            } catch (failure: AcpAttachFailure) {
                failure
            } finally {
                if (!handedOff) {
                    createdResult.get()?.let { created ->
                        val id = handle.currentAttachmentIdentity(created.externalSessionId)
                        handle.closeAttachmentIfMatches(id, planned = true)
                    }
                }
            }

            currentCoroutineContext().ensureActive()
            host.requireActiveTurn()
            requireCurrent()
            handle.requireExpectedGeneration(client)
            if (!activity.tryConsumeRetry(retryFailure)) {
                throw activity.terminate(retryFailure)
            }
            if (checkPreemption && host.hasValidPreemptingControl()) {
                return null
            }
            val backoffOutcome = runPreemptible(
                host = host,
                handle = handle,
                client = client,
                requireCurrent = requireCurrent,
                checkPreemption = checkPreemption,
            ) {
                delay(AgyColdAttachRetryBackoff)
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
        }
    }

    override suspend fun requestLlm(
        host: ModelRequest,
        turn: ProviderTurn,
        prefix: AgentContextPrefixSource,
    ): RequestFinish {
        if (host.hasValidPreemptingControl()) return RequestFinish.Deferred

        try {
            val initialFrontier = host.currentFrontier()
            if (initialFrontier.mainTrackIndex == 0L) return RequestFinish.Skipped
            val h = initialFrontier.mainTrackIndex
            val b = turn.beforeInputsIndex
            require(b == null || b in 0L..h) {
                "Invalid ProviderTurn.beforeInputsIndex=$b for frontier mainTrackIndex=$h."
            }
            val settings = host.storage.acpSettingsAt(initialFrontier)
            val initialActive = host.storage.activeAcpContinuationWithIndex(settings, initialFrontier)
            val hotActive = initialActive?.takeIf { it.cursor.lastDispatchedCommitIndex != null }
            if (hotActive != null) {
                val w = checkNotNull(hotActive.cursor.lastDispatchedCommitIndex)
                if (w !in 0L..h) {
                    throw IllegalStateException(
                        "Corrupt ACP continuation watermark $w exceeds frontier mainTrackIndex=$h for session '${hotActive.cursor.externalSessionId}'.",
                    )
                }
            }

            suspend fun readInboundRange(
                leftExclusive: Long,
                rightInclusive: Long,
                revertClock: RevertClock,
            ): List<AgentCommit.Steerable> {
                require(leftExclusive in 0L..rightInclusive) {
                    "Invalid inbound lower bound $leftExclusive for upper bound $rightInclusive."
                }
                if (leftExclusive == rightInclusive) return emptyList()
                return host.storage.getCommitsIn(
                    (leftExclusive + 1)..rightInclusive,
                    setOf(CommitType.IndexEventSteer, CommitType.WorkEvent),
                    revertClock,
                ).mapNotNull { it.commit as? AgentCommit.Steerable }
            }

            suspend fun planColdStart(frozenFrontier: MainTrackFrontier): ColdStartInputs {
                val upper = readHistoryBound?.invoke(agentId, frozenFrontier)
                    ?: host.storage.acpHistoryUpperBound(frozenFrontier)
                return ColdStartInputs(
                    directParts = formatSteerAsPromptParts(readInboundRange(upper, frozenFrontier.mainTrackIndex, frozenFrontier.revertClock)),
                    historyInstruction = if (upper > 0L) renderAcpHistoryReadInstruction(agentId, upper, frozenFrontier.revertClock) else null,
                    directRangeLeftExclusive = upper,
                )
            }

            var frozenFrontier = initialFrontier
            var coldPlan: ColdStartInputs? = if (hotActive == null) planColdStart(frozenFrontier) else null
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
            val promptBoundaryIndex = host.storage.resolveAcpPromptRecoveryBoundaryIndex(frozenFrontier)
            val promptScope = acpPromptRecoveryScope(promptBoundaryIndex)
            var currentRecoveryState = host.storage.readAcpScopedRecoveryState(
                frontier = frozenFrontier,
                scope = promptScope,
                fromCommitIndex = promptBoundaryIndex,
            )
            if (currentRecoveryState.isExhausted) {
                throw IllegalStateException(
                    currentRecoveryState.lastReason
                        ?: "ACP recovery attempts exhausted for scope '$promptScope'.",
                )
            }

            val key = settings.bridgeKey()
            when (
                registry.awaitEnvironmentAvailable(
                    key = key,
                    requireActiveTurn = host::requireActiveTurn,
                    currentControlsVersion = host::currentControlsVersion,
                    observeControlsVersion = host::observeControlsVersion,
                    baselineControlsVersion = turn.controlsVersion,
                )
            ) {
                AcpEnvironmentWaitResult.AlreadyOnline -> Unit
                AcpEnvironmentWaitResult.EnvironmentOnline,
                AcpEnvironmentWaitResult.ControlsChanged,
                -> return RequestFinish.YieldedAfterWait
            }
            return registry.withBridgeChecked(key) { handle, client, requireCurrent ->
                currentCoroutineContext().ensureActive()
                host.requireActiveTurn()
                requireCurrent()
                handle.requireExpectedGeneration(client)
                if (host.hasValidPreemptingControl()) return@withBridgeChecked RequestFinish.Deferred

                val systemPromptAppend = prefix.resolve(settings, includeWorkspaceDocs = false).renderAcp()

                val isAgy = isAgyCommand(client.command)
                val activity = AttachRecoveryActivity(client = client, timeSource = timeSource, isAgy = isAgy)

                val restored = if (hotActive != null) {
                    val resumeResult = attachWithRecovery(
                        host = host,
                        handle = handle,
                        client = client,
                        settings = settings,
                        expectedExternalSessionId = hotActive.cursor.externalSessionId,
                        historyPrompt = null,
                        systemPromptAppend = systemPromptAppend,
                        checkPreemption = true,
                        requireCurrent = requireCurrent,
                        activity = activity,
                    ) ?: return@withBridgeChecked RequestFinish.Deferred
                    if (resumeResult is AcpAttachResult.ExternalMissing) {
                        resumeResult.logMissing()
                        resumeResult.keepCause {
                            currentCoroutineContext().ensureActive()
                            host.requireActiveTurn()
                            requireCurrent()
                            handle.requireExpectedGeneration(client)
                            val latestFrontier = host.currentFrontier()
                            val latestSettings = host.storage.acpSettingsAt(latestFrontier)
                            val latestActive = host.storage.activeAcpContinuationWithIndex(latestSettings, latestFrontier)
                            if (latestActive == null ||
                                latestActive.commitIndex != hotActive.commitIndex ||
                                latestActive.partIndex != hotActive.partIndex ||
                                latestActive.cursor != hotActive.cursor
                            ) {
                                return@withBridgeChecked RequestFinish.Deferred
                            }
                            try {
                                host.commit(
                                    latestFrontier,
                                    listOf(Continuation.Invalid(ExternalMissing, hotActive.cursor.lastDispatchedCommitIndex)),
                                )
                            } catch (mismatch: MainTrackFrontierMismatchException) {
                                if (mismatch.isProviderWriteOwnershipLost()) throw mismatch
                                return@withBridgeChecked RequestFinish.Deferred
                            }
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
                            systemPromptAppend = systemPromptAppend,
                            checkPreemption = true,
                            requireCurrent = requireCurrent,
                            activity = activity,
                        ) ?: return@withBridgeChecked RequestFinish.Deferred
                    }
                    is AcpAttachResult.ExternalMissing -> restored.keepCause {
                        currentCoroutineContext().ensureActive()
                        host.requireActiveTurn()
                        requireCurrent()
                        handle.requireExpectedGeneration(client)
                        if (host.hasValidPreemptingControl()) return@withBridgeChecked RequestFinish.Deferred
                        val refreshedCold = planColdStart(frozenFrontier)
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
                            systemPromptAppend = systemPromptAppend,
                            checkPreemption = true,
                            requireCurrent = requireCurrent,
                            activity = activity,
                        ) ?: return@withBridgeChecked RequestFinish.Deferred
                    }
                    else -> restored
                }
                val created = attached is AcpAttachResult.Created
                val attachedIdentity = handle.currentAttachmentIdentity(attached.externalSessionId)
                var anyPromptSendEntered = false
                try {
                    val (expectedModelTarget, expectedModelSource) = resolveExpectedAcpModel(
                        configOverrides = settings.acpRunner.providerConfig.configOverrides,
                        frozenDefaultModel = settings.acpRunner.frozenDefaultModel,
                        clientDefaults = client.defaults,
                        allowRuntimeDefault = created,
                    )
                    val previousWatermark = hotActive?.cursor?.lastDispatchedCommitIndex
                    val hasNewInboundForWatermark = if (created) {
                        true
                    } else {
                        val prevW = checkNotNull(previousWatermark)
                        prevW < frozenFrontier.mainTrackIndex &&
                            host.storage.countCommitsIn(
                                (prevW + 1)..frozenFrontier.mainTrackIndex,
                                setOf(CommitType.IndexEventSteer, CommitType.WorkEvent),
                                frozenFrontier.revertClock,
                            ) > 0
                    }
                    val nextWatermark = if (created || hasNewInboundForWatermark) {
                        frozenFrontier.mainTrackIndex
                    } else {
                        checkNotNull(previousWatermark)
                    }
                    val rollbackTargetWatermark = if (created) {
                        checkNotNull(coldPlan).directRangeLeftExclusive
                    } else {
                        checkNotNull(previousWatermark)
                    }
                    val cursor = Continuation.Acp(
                        clientConfigId = client.id,
                        cwd = settings.cwd,
                        externalSessionId = attached.externalSessionId,
                        lastDispatchedCommitIndex = nextWatermark,
                        waitingForAskIds = emptySet(),
                    )
                    val continuation = cursor
                    val fallbackParts = handle.pendingPromptPrefix(attachedIdentity)
                    val parts = buildList<AcpPromptPart> {
                        addAll(fallbackParts)
                        addAll(businessParts)
                        // ACP has no zero-input continuation API. A cold history handoff already
                        // tells the model to continue; a hot cursor without business input does not.
                        if (businessParts.isEmpty() && turn.resumeRequested &&
                            !(created && coldPlan?.historyInstruction != null && isNotEmpty())
                        ) add(AcpPromptPart.Text("Continue."))
                    }
                    // Never publish a stream or send a prompt for a turn that lost ownership on attach.
                    currentCoroutineContext().ensureActive()
                    host.requireActiveTurn()
                    requireCurrent()
                    handle.requireExpectedGeneration(client)
                    handle.requireAttachmentReady(client, settings.cwd, attached.externalSessionId)
                    if (host.hasValidPreemptingControl()) {
                        return@withBridgeChecked RequestFinish.Deferred
                    }
                    var resumeAfterAlert: String? = null
                    var executionResult: PromptExecutionOutcome
                    while (true) {
                        val priorAlert = resumeAfterAlert
                        executionResult = host.withStreamingOutput(openOnEntry = false) {
                            PromptOutput(
                                agentId = agentId,
                                host = host,
                                handle = handle,
                                client = client,
                                registry = registry,
                                requireCurrent = requireCurrent,
                                sink = this,
                                continuation = continuation,
                                isAgy = isAgy,
                                created = priorAlert == null && created,
                                onWireSendEntered = {
                                    anyPromptSendEntered = true
                                    if (priorAlert == null) handle.markPromptPrefixSent(attachedIdentity, fallbackParts)
                                },
                                attachedIdentity = attachedIdentity,
                                expectedModelTarget = expectedModelTarget,
                                expectedModelSource = expectedModelSource,
                                frozenFrontier = frozenFrontier,
                                previousWatermark = if (priorAlert == null) previousWatermark else nextWatermark,
                                rollbackTargetWatermark = if (priorAlert == null) rollbackTargetWatermark else nextWatermark,
                                recoveryScope = promptScope,
                                initialRecoveryState = currentRecoveryState,
                                resumeAfterAlert = priorAlert,
                            ).execute(
                                if (priorAlert == null) parts
                                else listOf(AcpPromptPart.Text(AcpInterruptedWorkContinuationPrompt)),
                            )
                        }
                        // Pre-send retirement preserves handed-over asks; dirty quarantine withdraws E's unanswered native asks.
                        val alert = executionResult.transientAlert ?: break

                        host.requireActiveTurn()
                        if (host.hasValidPreemptingControl()) return@withBridgeChecked RequestFinish.Continue
                        if (executionResult.disconnectedUnexpectedly) throw AgyAlertResumeUnavailable(alert)
                        if (agyAlertRetries >= AgyAlertRetryDelaysMs.size) throw IllegalStateException(alert)
                        val retry = ++agyAlertRetries
                        host.append(listOf(StableRetry(retry, alert)))
                        val wait = try {
                            runPreemptible(host, handle, client, requireCurrent, checkPreemption = true) {
                                delay(AgyAlertRetryDelaysMs[retry - 1])
                            }
                        } catch (unavailable: RecoverableTurnInterruptionException) {
                            host.requireActiveTurn()
                            if (host.hasValidPreemptingControl()) return@withBridgeChecked RequestFinish.Continue
                            throw AgyAlertResumeUnavailable(alert, unavailable)
                        }
                        if (wait is PreemptibleOutcome.Preempted) return@withBridgeChecked RequestFinish.Continue
                        currentRecoveryState = host.storage.readAcpScopedRecoveryState(
                            frontier = host.currentFrontier(),
                            scope = promptScope,
                            fromCommitIndex = promptBoundaryIndex,
                        )
                        resumeAfterAlert = alert
                    }
                    if (resumeAfterAlert != null && executionResult.finish == RequestFinish.Deferred) {
                        RequestFinish.Continue // The initial prompt already ran.
                    } else executionResult.finish
                } finally {
                    if (created && !anyPromptSendEntered) {
                        withContext(NonCancellable) {
                            handle.closeAttachmentIfMatches(attachedIdentity, planned = true)
                        }
                    }
                }
            }
        } catch (failure: Exception) {
            throw failure
        }
    }

    private data class PromptExecutionOutcome(
        val finish: RequestFinish,
        val disconnectedUnexpectedly: Boolean,
        val transientAlert: String? = null,
    )

    private class PromptOutput(
        private val agentId: AgentId,
        private val host: ModelRequest,
        private val handle: AcpBridgeHandle,
        private val client: AcpClientConfig,
        private val registry: DefaultAcpBridgeRegistry,
        private val requireCurrent: () -> Unit,
        private val sink: ProviderStreamSink,
        private val continuation: Continuation.Acp,
        private val isAgy: Boolean,
        private val created: Boolean,
        private val onWireSendEntered: () -> Unit,
        private val attachedIdentity: Any?,
        private val expectedModelTarget: String?,
        private val expectedModelSource: AcpConfigOptionSource?,
        private val frozenFrontier: MainTrackFrontier,
        private val previousWatermark: Long?,
        private val rollbackTargetWatermark: Long,
        private val recoveryScope: String,
        private val initialRecoveryState: AcpScopedRecoveryState,
        private val resumeAfterAlert: String?,
    ) {
        private sealed interface PendingAlert {
            // Can still be ordinary text if this message continues.
            data class InCurrentMessage(val raw: String) : PendingAlert
            // Retain the diagnostic across an output boundary, but never replay it into text.
            data class BeforeBoundary(val message: String) : PendingAlert
        }

        private sealed interface FinishPromptOutcome {
            data object Completed : FinishPromptOutcome
            data object Preempted : FinishPromptOutcome
            data object AwaitingNativeAsk : FinishPromptOutcome
            data class TransientAlertResume(val alert: String) : FinishPromptOutcome
            data class TerminalFailure(val message: String) : FinishPromptOutcome
            data class BoundedRecovery(val decision: AcpBoundedRecoveryDecision) : FinishPromptOutcome
        }

        private val cursor = continuation
        private val outputWriteMutex = Mutex()
        @Volatile private var quarantineStarted = false
        @Volatile private var cursorQuarantined = false
        private val toolCalls = linkedMapOf<String, ToolCall>()
        private val settledToolCalls = mutableSetOf<String>()
        private var persistedAskIdsByCallId: Map<String, AskId>? = null
        private val observedNativeAskIds = mutableSetOf<AskId>()
        private var attemptedNativeAsk = false
        private var handoverConfirmed = false
        private val text = StringBuilder()
        private var part: Part? = null
        private var partEmittedToSink = false
        private var hasDeferredReasoningSeal = false
        private var pendingAlert: PendingAlert? = null
        private var latestUsage: AcpContextUsage? = null
        private var lastInvalidNativeAskReason: String? = null
        private var hasExecutionUpdate = false
        private var realProgressObservedInNormalPhase = false
        private var progressResetPersisted = false
        @Volatile private var committedCursor: AcpCommittedCursorCoordinate? = null
        private var cursorCommitBeforeFrontier: MainTrackFrontier? = null

        private fun requireResumeAttachment() {
            if (resumeAfterAlert != null &&
                (attachedIdentity == null || handle.currentAttachmentIdentity(cursor.externalSessionId) !== attachedIdentity)
            ) {
                throw AgyAlertResumeUnavailable(resumeAfterAlert)
            }
        }

        private suspend fun durablyQuarantine() {
            quarantineStarted = true
            outputWriteMutex.withLock {
                if (cursorQuarantined) return
                val invalidated = host.invalidateAcpContinuationIfCurrent(
                    cursor.externalSessionId,
                    CancelUnfencedInvalidationReason,
                    previousWatermark,
                )
                if (!invalidated) {
                    val frontier = host.currentFrontier()
                    val settings = host.storage.acpSettingsAt(frontier)
                    val stillActive = host.storage.activeAcpContinuationWithIndex(settings, frontier)
                        ?.cursor?.externalSessionId == cursor.externalSessionId
                    check(!stillActive) {
                        "ACP continuation '${cursor.externalSessionId}' remained active after invalidation returned false."
                    }
                }
                cursorQuarantined = true
            }
        }

        suspend fun execute(parts: List<AcpPromptPart>): PromptExecutionOutcome {
            // Settle the request before returning control to either retry loop. Cancellation and
            // lost ownership leave the same diff to the durable turn seal, never a new lease.
            var primary: Exception? = null
            try {
                return executePrompt(parts)
            } catch (failure: Exception) {
                primary = failure
                throw failure
            } finally {
                if (attemptedNativeAsk && !handoverConfirmed && primary?.lostTurnOwnership() != true) {
                    reconcileNonHandoverNativeAskCleanup(checkNotNull(committedCursor), primary)
                }
            }
        }

        private suspend fun executePrompt(parts: List<AcpPromptPart>): PromptExecutionOutcome {
            var sendEntered = false

            // Phase 1: run the prompt RPC and drain every pre-cutoff update in wire order.
            val rpcResult: Result<AcpPromptOutcome> = try {
                val outcome = coroutineScope {
                    // The resident RPC reader must not perform host writes or inherit their
                    // cancellation. Only the structured consumer can mutate prompt state.
                    val updates = Channel<AcpV1SessionUpdate>(Channel.UNLIMITED)
                    val prompt = async {
                        try {
                            val outcome = handle.prompt(
                                externalSessionId = cursor.externalSessionId,
                                parts = parts,
                                preemptingControlChanges = host.observePreemptingControl(),
                                beforeSendFinalCheck = {
                                    currentCoroutineContext().ensureActive()
                                    host.requireActiveTurn()
                                    requireCurrent()
                                    handle.requireExpectedGeneration(client)
                                    if (host.hasValidPreemptingControl()) return@prompt false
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
                                    requireCurrent()
                                    handle.requireExpectedGeneration(client)
                                    requireResumeAttachment()
                                    handle.requireTransportReady(cursor.externalSessionId)
                                    handle.requireAgyReadyBeforeSend(client, cursor.externalSessionId,
                                        expectedModelTarget, expectedModelSource, operation = "prompt")
                                    host.requireActiveTurn()
                                    if (host.hasValidPreemptingControl()) throw PromptPreempted()
                                    val frontier = if (resumeAfterAlert == null) frozenFrontier else host.currentFrontier()
                                    cursorCommitBeforeFrontier = frontier
                                    try {
                                        val committedIndex = host.commit(frontier, listOf(cursor))
                                        committedCursor = AcpCommittedCursorCoordinate(
                                            commitIndex = committedIndex,
                                            partIndex = 0,
                                            cursor = cursor,
                                        )
                                    } catch (mismatch: MainTrackFrontierMismatchException) {
                                        if (mismatch.isProviderWriteOwnershipLost()) {
                                            AcpProviderLogger.warn(mismatch) {
                                                "ACP prompt cursor commit lost write ownership before wire send: " +
                                                    "agentId=${agentId.value}, externalSessionId=${cursor.externalSessionId}, " +
                                                    "expectedTurnClock=${mismatch.expectedTurnClock.value}, " +
                                                    "expectedMainTrackIndex=${mismatch.expectedMainTrackIndex}, " +
                                                    "actual=${mismatch.actual}, stopped=${mismatch.stopped}, " +
                                                    "resumeAfterAlert=${resumeAfterAlert != null}"
                                            }
                                            throw mismatch
                                        }
                                        host.requireActiveTurn()
                                        AcpProviderLogger.warn(mismatch) {
                                            "ACP prompt cursor commit observed same-clock main-track frontier drift before wire send; deferring to safepoint: " +
                                                "agentId=${agentId.value}, externalSessionId=${cursor.externalSessionId}, " +
                                                "expectedTurnClock=${mismatch.expectedTurnClock.value}, " +
                                                "expectedMainTrackIndex=${mismatch.expectedMainTrackIndex}, " +
                                                "actual=${mismatch.actual}, stopped=${mismatch.stopped}, " +
                                                "resumeAfterAlert=${resumeAfterAlert != null}"
                                        }
                                        throw PromptFrontierDrifted()
                                    }
                                },
                                onSendEntered = {
                                    sendEntered = true
                                    onWireSendEntered()
                                },
                                onUpdate = { updates.trySend(it) },
                                onQuarantineRequired = { durablyQuarantine() },
                                canPreempt = { host.hasValidPreemptingControl() },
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
                Result.success(outcome)
            } catch (cancelled: CancellationException) {
                withContext(NonCancellable) {
                    if (sendEntered) {
                        cancelled.suppressCleanup {
                            flush(finalMessage = false, publishEnd = false, duringNormalPhase = false)
                        }
                        retirePendingTools(
                            "ACP prompt interrupted: ${cancelled.acpDiagnostic()}",
                            interruptedBy = cancelled,
                        )
                    }
                }
                throw cancelled
            } catch (failure: Exception) {
                Result.failure(failure)
            }

            // Freeze normal-phase progress facts before any termination classification or cleanup.
            val observedRealProgressInAttempt = realProgressObservedInNormalPhase

            // Phase 2: single-exit settlement, bridge retirement, and exception translation.
            if (rpcResult.isSuccess) {
                return when (val promptOutcome = rpcResult.getOrThrow()) {
                    AcpPromptOutcome.NotSent -> {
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
                        var urgentPlannedClose = false
                        var finishFailure: Exception? = null
                        val finishOutcome = try {
                            finishPrompt(
                                result = promptOutcome.result,
                                cooperativeCancelled = cooperativeCancelled,
                                allowAlertResume = n == 0 && !needsDirtyQuarantine,
                                observedRealProgressInAttempt = observedRealProgressInAttempt,
                                onBoundedRecovery = { urgentPlannedClose = true },
                            ).also {
                                currentCoroutineContext().ensureActive()
                                if (cooperativeCancelled) host.requireActiveTurn()
                            }
                        } catch (failure: Exception) {
                            finishFailure = failure
                            throw failure
                        } finally {
                            if (needsDirtyQuarantine || urgentPlannedClose) {
                                withContext(NonCancellable) {
                                    try {
                                        handle.closeAttachmentIfMatches(
                                            expectedIdentity = attachedIdentity,
                                            planned = true,
                                            urgent = urgentPlannedClose,
                                        )
                                    } catch (closeFailure: Exception) {
                                        if (finishFailure != null) {
                                            finishFailure.addSuppressedIfSafe(closeFailure)
                                        } else if (handoverConfirmed && !closeFailure.lostTurnOwnership()) {
                                            AcpProviderLogger.warn(closeFailure) {
                                                "ACP bridge close failed after confirmed native ask handover for agent=${agentId.value}."
                                            }
                                        } else {
                                            throw closeFailure
                                        }
                                    }
                                }
                            }
                        }
                        when (finishOutcome) {
                            FinishPromptOutcome.Completed,
                            FinishPromptOutcome.AwaitingNativeAsk,
                            -> PromptExecutionOutcome(
                                finish = RequestFinish.Finish,
                                disconnectedUnexpectedly = promptOutcome.disconnectedUnexpectedly,
                            )

                            FinishPromptOutcome.Preempted -> PromptExecutionOutcome(
                                finish = RequestFinish.Continue,
                                disconnectedUnexpectedly = promptOutcome.disconnectedUnexpectedly,
                            )

                            is FinishPromptOutcome.TransientAlertResume -> PromptExecutionOutcome(
                                finish = RequestFinish.Continue,
                                disconnectedUnexpectedly = promptOutcome.disconnectedUnexpectedly,
                                transientAlert = finishOutcome.alert,
                            )

                            is FinishPromptOutcome.TerminalFailure -> throw IllegalStateException(finishOutcome.message)

                            is FinishPromptOutcome.BoundedRecovery -> when (val decision = finishOutcome.decision) {
                                is AcpBoundedRecoveryDecision.Recover ->
                                    throw RecoverableTurnInterruptionException(decision.reason)
                                is AcpBoundedRecoveryDecision.Exhausted ->
                                    throw IllegalStateException(decision.reason)
                            }
                        }
                    }

                    is AcpPromptOutcome.TimedOut -> {
                        handleTimedOutOrCancelWriteFailure(
                            disconnectedUnexpectedly = promptOutcome.disconnectedUnexpectedly,
                            cause = null,
                        )
                    }
                }
            }

            val failure = rpcResult.exceptionOrNull() as Exception
            if (failure is AcpCancelWriteFailedException) {
                val envOnline = registry.isEnvironmentOnline(client)
                val underlyingDisconnect = !envOnline ||
                    failure.cause?.let { it is AcpTransportClosedException || AcpBridgeHandle.isDisconnectError(it) } == true
                return handleTimedOutOrCancelWriteFailure(
                    disconnectedUnexpectedly = underlyingDisconnect,
                    cause = failure,
                )
            }

            if (failure.isExternalSessionMissing()) {
                val reason = failure.acpDiagnostic()
                val decision = decideAcpBoundedRecovery(
                    previousState = initialRecoveryState,
                    observedRealProgressInAttempt = observedRealProgressInAttempt,
                    reason = reason,
                )
                val retryCommit = decision.toRetryCommit(recoveryScope)
                var ownershipLoss: Exception? = null
                withContext(NonCancellable) {
                    try {
                        if (hasExecutionUpdate) {
                            failure.suppressCleanup {
                                flush(finalMessage = false, publishEnd = false, duringNormalPhase = false)
                            }
                            retirePendingTools(
                                "ACP prompt interrupted: $reason",
                                interruptedBy = failure,
                            )
                            if (retryCommit != null) {
                                try {
                                    commitOutputReconciled(listOf(retryCommit))
                                } catch (persistError: Exception) {
                                    if (persistError.isWriteFenceLoss()) {
                                        ownershipLoss = persistError
                                    } else {
                                        failure.addSuppressedIfSafe(persistError)
                                    }
                                }
                            }
                        } else {
                            try {
                                persistRollbackAndOptionalRetry(
                                    disposition = AcpPromptDispatchDisposition.ExternalSessionMissing,
                                    retryCommit = retryCommit,
                                )
                            } catch (persistError: Exception) {
                                if (persistError.isWriteFenceLoss()) {
                                    ownershipLoss = persistError
                                } else {
                                    failure.addSuppressedIfSafe(persistError)
                                }
                            }
                        }
                    } finally {
                        failure.suppressCleanup {
                            handle.closeAttachmentIfMatches(
                                expectedIdentity = attachedIdentity,
                                planned = true,
                                urgent = true,
                            )
                        }
                    }
                }
                ownershipLoss?.let { throw it }
                val primaryMissing = when (decision) {
                    is AcpBoundedRecoveryDecision.Recover ->
                        RecoverableTurnInterruptionException(decision.reason, failure)
                    is AcpBoundedRecoveryDecision.Exhausted ->
                        IllegalStateException(decision.reason, failure)
                }
                throw primaryMissing
            }

            val notAttempted = !sendEntered || failure is AcpPromptNotAttemptedException
            val disconnected = failure !is AcpCancelTimeoutException &&
                failure !is AcpAttachFailure && (
                    failure is RecoverableTurnInterruptionException ||
                        (!failure.isProviderWriteOwnershipLost() && AcpBridgeHandle.isDisconnectError(failure))
                    )
            val shouldCloseBridge = if (sendEntered) {
                disconnected
            } else {
                !created && disconnected && (
                    failure is AcpEnvironmentOfflineException ||
                        AcpBridgeHandle.isDisconnectError(failure)
                    )
            }
            withContext(NonCancellable) {
                try {
                    if (notAttempted && !hasExecutionUpdate) {
                        failure.suppressCleanup {
                            persistRollbackAndOptionalRetry(
                                disposition = AcpPromptDispatchDisposition.NotAttempted,
                                retryCommit = null,
                            )
                        }
                    } else if (sendEntered) {
                        failure.suppressCleanup {
                            flush(finalMessage = false, publishEnd = false, duringNormalPhase = false)
                        }
                        retirePendingTools(
                            "ACP prompt interrupted: ${failure.acpDiagnostic()}",
                            interruptedBy = failure,
                        )
                    }
                } finally {
                    if (shouldCloseBridge) {
                        failure.suppressCleanup { handle.closeAttachmentIfMatches(attachedIdentity, planned = false) }
                    }
                }
            }
            if (!sendEntered && resumeAfterAlert != null && (disconnected || failure is AgyAlertResumeUnavailable)) {
                host.requireActiveTurn()
                if (host.hasValidPreemptingControl()) {
                    return PromptExecutionOutcome(RequestFinish.Continue, disconnectedUnexpectedly = disconnected)
                }
                throw if (failure is AgyAlertResumeUnavailable) failure
                else AgyAlertResumeUnavailable(resumeAfterAlert, failure)
            }
            if (disconnected && failure !is RecoverableTurnInterruptionException) {
                throw RecoverableTurnInterruptionException(failure.acpDiagnostic(), failure)
            }
            throw failure
        }

        private suspend fun reconcileNonHandoverNativeAskCleanup(
            cursorCoord: AcpCommittedCursorCoordinate,
            primaryError: Exception?,
        ) {
            val cursorPos = HistoryPosition(cursorCoord.commitIndex, cursorCoord.partIndex)
            try {
                host.withdrawPendingAcpNativeAsksSinceCursor(cursorPos, cursor.externalSessionId)
            } catch (writeError: Exception) {
                if (writeError.lostTurnOwnership()) {
                    if (primaryError != null) writeError.addSuppressedIfSafe(primaryError)
                    throw writeError
                }
                try {
                    // Never replay a write on an unreadable frontier. Only a positive observation
                    // of the original dispatch and an outstanding diff permits one fenced retry.
                    if (hasUnwithdrawnNativeAsks(cursorCoord)) {
                        host.withdrawPendingAcpNativeAsksSinceCursor(cursorPos, cursor.externalSessionId)
                    }
                } catch (confirmationError: Exception) {
                    if (confirmationError.lostTurnOwnership()) {
                        if (primaryError != null) confirmationError.addSuppressedIfSafe(primaryError)
                        confirmationError.addSuppressedIfSafe(writeError)
                        throw confirmationError
                    }
                    throw RecoverableTurnInterruptionException(
                        "Could not confirm ACP native ask withdrawal at $cursorPos.",
                        primaryError ?: writeError,
                    ).apply {
                        if (primaryError != null) addSuppressedIfSafe(writeError)
                        addSuppressedIfSafe(confirmationError)
                    }
                }
            }
        }

        private suspend fun hasUnwithdrawnNativeAsks(cursorCoord: AcpCommittedCursorCoordinate): Boolean {
            val frontier = host.currentFrontier()
            val settings = host.storage.acpSettingsAt(frontier)
            val active = host.storage.latestNonCompactionAcpContinuationWithIndex(settings, frontier) ?: return false
            if (active.commitIndex != cursorCoord.commitIndex ||
                active.partIndex != cursorCoord.partIndex ||
                active.cursor != cursor
            ) return false
            val baseline = host.storage.getLastCommitsIn(
                1L..cursorCoord.commitIndex,
                setOf(CommitType.SnapshotAskUser),
                1,
                frontier.revertClock,
            ).lastOrNull()?.commit as? AskUserSnapshot
            val latest = host.storage.getLastCommitsIn(
                1L..Long.MAX_VALUE,
                setOf(CommitType.SnapshotAskUser),
                1,
                frontier.revertClock,
            ).lastOrNull()?.commit as? AskUserSnapshot
            val baselineIds = baseline?.entries.orEmpty().mapTo(HashSet()) { it.askId }
            val diff = filterPendingAcpNativeAsks(
                latest?.entries.orEmpty(),
                cursor.externalSessionId,
                baselineIds,
            )
            return diff != null
        }

        private suspend fun resolveCommittedCursorForRollback(): AcpCommittedCursorCoordinate? {
            committedCursor?.let { return it }
            val before = cursorCommitBeforeFrontier ?: return null
            val currentFrontier = host.currentFrontier()
            if (currentFrontier.revertClock != before.revertClock ||
                currentFrontier.turnClock != before.turnClock ||
                currentFrontier.mainTrackIndex <= before.mainTrackIndex
            ) {
                return null
            }
            // Allow intervening snapshots/notes, but never infer dispatch from a partial view
            // of the main track (e.g. a matching cursor adjacent to a Resume or a Steer).
            val only = host.storage.getLastCommitsIn(
                (before.mainTrackIndex + 1)..currentFrontier.mainTrackIndex,
                CommitType.DisplayStreamInvalidatingTypes,
                limit = 2,
                expectedRevertClock = currentFrontier.revertClock,
            ).singleOrNull() ?: return null
            return if (only.partIndex == 0 && only.commit == cursor) {
                AcpCommittedCursorCoordinate(only.commitIndex, only.partIndex, cursor).also {
                    committedCursor = it
                }
            } else {
                null
            }
        }

        private suspend fun persistRollbackAndOptionalRetry(
            disposition: AcpPromptDispatchDisposition,
            retryCommit: StableRetry?,
        ) {
            outputWriteMutex.withLock {
                val expectedCommitted = resolveCommittedCursorForRollback()
                repeat(2) { attemptIdx ->
                    val expected = host.currentFrontier()
                    val beforeHead = host.storage.currentHead()
                    val settings = host.storage.acpSettingsAt(expected)
                    val currentActive = host.storage.activeAcpContinuationWithIndex(settings, expected)
                        ?.let { AcpCommittedCursorCoordinate(it.commitIndex, it.partIndex, it.cursor) }
                    val rollbackDecision = decideAcpWatermarkRollback(
                        AcpWatermarkRollbackInput(
                            disposition = disposition,
                            hasExecutionUpdate = hasExecutionUpdate,
                            cursorQuarantined = quarantineStarted,
                            committedCursor = expectedCommitted,
                            currentActiveCursor = currentActive,
                            rollbackTargetWatermark = rollbackTargetWatermark,
                            writeOwnershipLost = false,
                            frontierDriftedSameClock = false,
                        ),
                    )
                    val batch = when (rollbackDecision) {
                        AcpWatermarkRollbackDecision.AbortOwnershipLost -> return
                        AcpWatermarkRollbackDecision.ReReadSameClockDrift -> return@repeat
                        is AcpWatermarkRollbackDecision.Rollback ->
                            listOfNotNull(
                                cursor.copy(lastDispatchedCommitIndex = rollbackDecision.targetWatermark),
                                retryCommit,
                            )
                        AcpWatermarkRollbackDecision.AlreadyAtTarget,
                        AcpWatermarkRollbackDecision.Retain,
                        -> listOfNotNull(retryCommit)
                    }
                    if (batch.isEmpty()) return
                    try {
                        host.commit(expected, batch)
                        return
                    } catch (mismatch: MainTrackFrontierMismatchException) {
                        if (mismatch.isProviderWriteOwnershipLost()) throw mismatch
                        if (attemptIdx == 1) throw mismatch
                        // Same-clock drift: re-read frontier & active continuation before deciding.
                    } catch (writeFailure: Exception) {
                        if (writeFailure is CancellationException || writeFailure.isWriteFenceLoss()) {
                            throw writeFailure
                        }
                        if (isCommittedBatchAlreadyDurable(expected, beforeHead, batch)) {
                            AcpProviderLogger.warn(writeFailure) {
                                "ACP rollback/retry batch already durable for agent=${agentId.value} despite write error."
                            }
                            return
                        }
                        throw writeFailure
                    }
                }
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
                        flush(finalMessage = false, publishEnd = false, duringNormalPhase = false)
                    }
                    retirePendingTools(
                        "ACP prompt interrupted: ${disconnectError.acpDiagnostic()}",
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
            )
            // Only buffered reasoning precedes the timeout drain; flush clears part.
            val flushReasoningFirst = part == Part.Reasoning
            if (!flushReasoningFirst) drainNotes()
            flush(
                finalMessage = false,
                discardBlankMessage = part == Part.Message && text.isBlank(),
                patchSettings = observedConfigPatch(),
                duringNormalPhase = false,
            )
            if (flushReasoningFirst) drainNotes()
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

        /** Classifies and settles this prompt in one place; caller performs retirement and exception translation. */
        private suspend fun finishPrompt(
            result: AcpV1PromptResult,
            cooperativeCancelled: Boolean,
            allowAlertResume: Boolean,
            observedRealProgressInAttempt: Boolean,
            onBoundedRecovery: () -> Unit,
        ): FinishPromptOutcome {
            val stopReason = result.stopReason.withoutNul()
            // Keep the buffered answer intact: orphan settlements precede any assistant message.
            val retiredPendingToolCount = retirePendingTools(
                "Tool call did not complete before ACP turn ended (stopReason=$stopReason).",
            )
            if (part == Part.Reasoning) {
                flush(finalMessage = false, duringNormalPhase = false, deferReasoningSeal = true)
            }
            // Observe notes after tool retirement and any buffered reasoning.
            drainNotes()
            var hasFinalText = part == Part.Message && text.isNotBlank()
            val pending = pendingAlert
            val segmentAlert = when {
                !isAgy -> null
                hasFinalText && isAgyAlertSegment(text) -> text.toString().trim().also {
                    val wasEmitted = partEmittedToSink
                    part = null
                    text.clear()
                    partEmittedToSink = false
                    hasFinalText = false
                    if (wasEmitted) host.discardStreamingOutput()
                }
                pending is PendingAlert.InCurrentMessage -> pending.raw.trim()
                !hasFinalText && pending is PendingAlert.BeforeBoundary -> pending.message
                else -> null
            }
            pendingAlert = null
            val pendingObservedAskIds = if (!quarantineStarted && !cursorQuarantined && observedNativeAskIds.isNotEmpty()) {
                val frontier = host.currentFrontier()
                val wait = host.storage.acpAskWaitAt(
                    frontier, host.storage.headIndexAt(frontier), cursor.externalSessionId,
                    unansweredAskIds = observedNativeAskIds, answeredAskIds = observedNativeAskIds,
                )
                wait.unanswered + wait.undelivered
            } else {
                emptySet()
            }
            val awaitingNativeAsk = pendingObservedAskIds.isNotEmpty()
            val decision = classifyAcpPromptTermination(
                AcpPromptTerminationInput(
                    stopReason = stopReason,
                    cooperativeCancelled = cooperativeCancelled,
                    allowAlertResume = allowAlertResume,
                    retiredPendingToolCount = retiredPendingToolCount,
                    hasFinalText = hasFinalText,
                    awaitingNativeAsk = awaitingNativeAsk,
                    invalidNativeAskReason = lastInvalidNativeAskReason,
                    segmentAlert = segmentAlert,
                    isTransientSegmentAlert = segmentAlert != null && isTransientAgyAlert(segmentAlert),
                ),
            )
            val usage = latestUsage ?: result.usage
            val isCompleteFinal = decision is AcpPromptTerminationDecision.CompleteFinal
            val isHandover = decision is AcpPromptTerminationDecision.AwaitingNativeAsk
            val handoverCursor = if (isHandover) cursor.copy(waitingForAskIds = pendingObservedAskIds) else null
            val recoveryDecision = if (decision is AcpPromptTerminationDecision.RecoverableInterruption) {
                onBoundedRecovery()
                decideAcpBoundedRecovery(
                    previousState = initialRecoveryState,
                    observedRealProgressInAttempt = observedRealProgressInAttempt,
                    reason = decision.reason,
                )
            } else null
            val retryCommit = recoveryDecision?.toRetryCommit(recoveryScope)
            val meta = promptMetadata(result, usage, measureAgyResponse = isAgy && isCompleteFinal)
            // Reacquire the lock to collect new notes before the final answer batch.
            drainNotes()
            flush(
                finalMessage = isCompleteFinal,
                discardBlankMessage = !isCompleteFinal && part == Part.Message && !hasFinalText,
                trailing = listOfNotNull(handoverCursor, meta, retryCommit),
                patchSettings = observedConfigPatch(),
                duringNormalPhase = false,
                isHandover = isHandover,
                sealDeferredHandover = isHandover && hasDeferredReasoningSeal && part == null,
            )
            return when (decision) {
                AcpPromptTerminationDecision.CompleteFinal -> FinishPromptOutcome.Completed
                AcpPromptTerminationDecision.Preempted -> FinishPromptOutcome.Preempted
                AcpPromptTerminationDecision.AwaitingNativeAsk -> FinishPromptOutcome.AwaitingNativeAsk
                is AcpPromptTerminationDecision.TransientAlertResume -> FinishPromptOutcome.TransientAlertResume(decision.alert)
                is AcpPromptTerminationDecision.TerminalFailure -> FinishPromptOutcome.TerminalFailure(decision.message)
                is AcpPromptTerminationDecision.RecoverableInterruption ->
                    FinishPromptOutcome.BoundedRecovery(checkNotNull(recoveryDecision))
            }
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

        private fun Part.startedEvent(): AgentStreamEvent = when (this) {
            Part.Message -> AgentStreamEvent.MessageStarted()
            Part.Reasoning -> AgentStreamEvent.ReasoningStarted()
        }

        private fun Part.deltaEvent(delta: String): AgentStreamEvent = when (this) {
            Part.Message -> AgentStreamEvent.TextDelta(delta = delta)
            Part.Reasoning -> AgentStreamEvent.ReasoningDelta(delta = delta)
        }

        private suspend fun appendText(next: Part, delta: String) {
            if (part != next) {
                flush(finalMessage = false, duringNormalPhase = true)
                part = next
                text.append(delta)
                partEmittedToSink = true
                sink.emit(next.startedEvent())
            } else {
                text.append(delta)
                partEmittedToSink = true
            }
            sink.emit(next.deltaEvent(delta)) {
                val current = part ?: return@emit emptyList()
                val full = text.toString()
                if (full.isEmpty()) emptyList()
                else listOf(current.startedEvent(), current.deltaEvent(full))
            }
        }

        private suspend fun flush(
            finalMessage: Boolean,
            discardBlankMessage: Boolean = false,
            trailing: List<AgentCommit> = emptyList(),
            publishEnd: Boolean = true,
            patchSettings: SettingsPatch? = null,
            duringNormalPhase: Boolean = true,
            isHandover: Boolean = false,
            deferReasoningSeal: Boolean = false,
            sealDeferredHandover: Boolean = false,
        ) {
            val endingPart = part
            var discardedEmittedAlert = false
            if (isAgy && !finalMessage) {
                val pending = pendingAlert
                if (part == Part.Message && isAgyAlertSegment(text)) {
                    pendingAlert = PendingAlert.BeforeBoundary(text.toString().trim())
                    discardedEmittedAlert = partEmittedToSink
                    part = null
                    text.clear()
                    partEmittedToSink = false
                } else if (pending is PendingAlert.InCurrentMessage) {
                    pendingAlert = PendingAlert.BeforeBoundary(pending.raw.trim())
                }
            }
            if (discardedEmittedAlert) {
                host.discardStreamingOutput()
            }
            if (discardBlankMessage && part == Part.Message && text.isBlank()) {
                part = null
                text.clear()
                partEmittedToSink = false
            }
            val output = when (part) {
                Part.Reasoning -> StableReasoning(ResponseItem.Reasoning(
                    summary = listOf(ReasoningItemReasoningSummary.SummaryText(text = text.toString())),
                ))
                Part.Message -> {
                    val body = text.toString()
                    val content = listOf(ContentItem.OutputText(text = body))
                    if (finalMessage) AssistantMessage.Final(content, phase = MessagePhase.FinalAnswer)
                    else AssistantMessage.Commentary(content)
                }
                null -> null
            }
            val isNormalTextProgress = duringNormalPhase &&
                !finalMessage &&
                output is AssistantMessage &&
                output.text.isNotBlank()
            val progressReset = if (isNormalTextProgress &&
                shouldEmitAcpProgressReset(initialRecoveryState.attempt, progressResetPersisted)
            ) {
                StableRetry(0, AcpRecoveryRealProgressMessage, recoveryScope)
            } else null
            val batch = listOfNotNull(output) + trailing + listOfNotNull(progressReset)
            val sealMode = when {
                sealDeferredHandover && hasDeferredReasoningSeal && output == null -> AcpOutputSealMode.SealDeferredHandover
                deferReasoningSeal && output is StableReasoning -> AcpOutputSealMode.DeferReasoning
                (duringNormalPhase || finalMessage || isHandover) && output != null -> AcpOutputSealMode.SealCommitted
                else -> AcpOutputSealMode.None
            }
            if (sealMode != AcpOutputSealMode.SealDeferredHandover &&
                sealMode != AcpOutputSealMode.DeferReasoning &&
                hasDeferredReasoningSeal
            ) {
                host.abortAcpOutputSeal()
                hasDeferredReasoningSeal = false
            }
            if (batch.isNotEmpty() || patchSettings != null) {
                commitOutputReconciled(batch, patchSettings, isHandover = isHandover, sealMode = sealMode)
            } else if (sealMode == AcpOutputSealMode.SealDeferredHandover) {
                host.completeAcpOutputSeal(AcpOutputSealMode.SealDeferredHandover)
                hasDeferredReasoningSeal = false
            }
            if (sealMode == AcpOutputSealMode.DeferReasoning && output is StableReasoning) {
                hasDeferredReasoningSeal = true
            } else if (sealMode == AcpOutputSealMode.SealDeferredHandover) {
                hasDeferredReasoningSeal = false
            }
            if (isHandover) handoverConfirmed = true
            if (isNormalTextProgress) {
                realProgressObservedInNormalPhase = true
                if (progressReset != null) progressResetPersisted = true
            }
            part = null
            text.clear()
            partEmittedToSink = false
            if (endingPart != null && publishEnd && !discardedEmittedAlert) {
                try {
                    sink.emit(AgentStreamEvent.PartEnded)
                } catch (emitFailure: Exception) {
                    if ((isHandover || sealMode != AcpOutputSealMode.None) && !emitFailure.lostTurnOwnership()) {
                        AcpProviderLogger.warn(emitFailure) {
                            "Failed to emit PartEnded after confirmed ACP output commit for agent=${agentId.value}."
                        }
                    } else {
                        throw emitFailure
                    }
                }
            }
            if (sealMode == AcpOutputSealMode.SealCommitted) {
                withContext(NonCancellable) {
                    host.completeAcpOutputSeal(AcpOutputSealMode.SealCommitted)
                }
            }
        }

        private suspend fun findUniqueCommittedBatchIndex(
            beforeFrontier: MainTrackFrontier,
            beforeHead: TimelineHead,
            batch: List<AgentCommit>,
            patchSettings: SettingsPatch?,
        ): Long? {
            if (batch.isEmpty()) return null
            val afterFrontier = host.currentFrontier()
            val afterHead = host.storage.currentHead()
            if (afterFrontier.revertClock != beforeFrontier.revertClock ||
                afterFrontier.turnClock != beforeFrontier.turnClock ||
                afterHead.revertClock != beforeHead.revertClock ||
                afterHead.headIndex <= beforeHead.headIndex
            ) {
                return null
            }
            val types = batch.mapTo(mutableSetOf()) { it.commitType }.apply {
                if (patchSettings != null) add(CommitType.SnapshotLlmSettings)
            }
            val rows = host.storage.getCommitsIn(
                (beforeHead.headIndex + 1)..afterHead.headIndex,
                types,
                afterFrontier.revertClock,
            )
            if (rows.isEmpty()) return null
            val groups = LinkedHashMap<Long, MutableList<AgentCommit>>()
            for (row in rows) {
                groups.getOrPut(row.commitIndex) { mutableListOf() }.add(row.commit)
            }
            val matches = mutableListOf<Long>()
            for ((commitIndex, committed) in groups) {
                if (!containsCommitsInOrder(committed, batch)) continue
                if (patchSettings != null) {
                    val previous = if (commitIndex > 1L) {
                        host.storage.getSettingsAtOrNull(commitIndex - 1L)
                    } else null
                    val expectedPatch = previous?.let(patchSettings)?.takeUnless { it == previous }
                    val actualPatch = committed.filterIsInstance<KodexAgentSettings>().singleOrNull()
                    if (expectedPatch != null) {
                        if (actualPatch != expectedPatch) continue
                    } else if (actualPatch != null) {
                        continue
                    }
                }
                matches += commitIndex
            }
            return matches.singleOrNull()
        }

        private suspend fun isCommittedBatchAlreadyDurable(
            beforeFrontier: MainTrackFrontier,
            beforeHead: TimelineHead,
            batch: List<AgentCommit>,
        ): Boolean = findUniqueCommittedBatchIndex(beforeFrontier, beforeHead, batch, patchSettings = null) != null

        private suspend fun commitOutputReconciled(
            batch: List<AgentCommit>,
            patchSettings: SettingsPatch? = null,
            isHandover: Boolean = false,
            sealMode: AcpOutputSealMode = AcpOutputSealMode.None,
        ) {
            outputWriteMutex.withLock {
                if (isHandover && (quarantineStarted || cursorQuarantined)) {
                    throw RecoverableTurnInterruptionException(
                        "ACP dispatch was quarantined before the native ask handover.",
                    )
                }
                if (batch.isEmpty() && patchSettings == null) return
                val beforeFrontier = host.currentFrontier()
                val beforeHead = host.storage.currentHead()
                try {
                    host.withAcpCommitSeal(sealMode) {
                        host.append(batch, patchSettings)
                    }
                } catch (writeFailure: Exception) {
                    if (writeFailure.lostTurnOwnership() || (!isHandover && writeFailure.isWriteFenceLoss())) {
                        throw writeFailure
                    }
                    val recoveredCommitIndex = try {
                        findUniqueCommittedBatchIndex(beforeFrontier, beforeHead, batch, patchSettings)
                    } catch (reReadFailure: Exception) {
                        if (reReadFailure.lostTurnOwnership()) {
                            reReadFailure.addSuppressedIfSafe(writeFailure)
                            throw reReadFailure
                        }
                        if (sealMode != AcpOutputSealMode.None) {
                            host.abortAcpOutputSeal()
                        }
                        if (isHandover) {
                            throw RecoverableTurnInterruptionException(
                                "Could not confirm ACP native ask handover after a write error.",
                                writeFailure,
                            ).apply { addSuppressedIfSafe(reReadFailure) }
                        }
                        writeFailure.addSuppressedIfSafe(reReadFailure)
                        null
                    }
                    if (recoveredCommitIndex != null) {
                        if (sealMode != AcpOutputSealMode.None) {
                            host.confirmAcpRecoveredSeal(beforeFrontier, recoveredCommitIndex, sealMode)
                        }
                        AcpProviderLogger.warn(writeFailure) {
                            "ACP output batch already durable at $recoveredCommitIndex for agent=${agentId.value} despite write error; skipping duplicate write."
                        }
                        return
                    }
                    if (sealMode != AcpOutputSealMode.None) {
                        host.abortAcpOutputSeal()
                    }
                    throw writeFailure
                }
            }
        }

        private suspend fun settleAcpToolReconciled(
            pending: PendingRecord,
            completed: AgentCommit?,
            trailingCommits: List<AgentCommit>,
            nativeAskCallId: String? = null,
        ): Boolean = outputWriteMutex.withLock {
            val beforeFrontier = host.currentFrontier()
            val beforeHead = host.storage.currentHead()
            try {
                host.settleAcpTool(pending, completed, trailingCommits)
                true
            } catch (writeFailure: Exception) {
                if (writeFailure is CancellationException || writeFailure.isWriteFenceLoss()) {
                    throw writeFailure
                }
                try {
                    host.requireActiveTurn()
                    val afterFrontier = host.currentFrontier()
                    if (afterFrontier.revertClock != beforeFrontier.revertClock ||
                        afterFrontier.turnClock != beforeFrontier.turnClock
                    ) {
                        throw writeFailure
                    }
                    val currentPending = host.storage
                        .getStateAndPendingAt(afterFrontier.revertClock, afterFrontier.mainTrackIndex)
                        .pending
                    if (pending in currentPending) {
                        if (writeFailure !is PendingRecordMismatchException) {
                            host.settleAcpTool(pending, completed, trailingCommits)
                            true
                        } else {
                            throw writeFailure
                        }
                    } else {
                        val confirmed = if (completed != null) {
                            isCommittedBatchAlreadyDurable(
                                beforeFrontier = beforeFrontier,
                                beforeHead = beforeHead,
                                batch = listOf(completed) + trailingCommits,
                            )
                        } else if (nativeAskCallId != null) {
                            host.storage.getAskUsersAt(Long.MAX_VALUE).any { entry ->
                                val source = entry.source as? AskUserSource.AcpNative
                                source != null &&
                                    source.externalSessionId == cursor.externalSessionId &&
                                    source.toolCallId == nativeAskCallId
                            }
                        } else {
                            false
                        }
                        if (confirmed) {
                            AcpProviderLogger.warn(writeFailure) {
                                "ACP pending tool settlement already durable for agent=${agentId.value}; skipping duplicate settlement."
                            }
                            true
                        } else {
                            throw writeFailure
                        }
                    }
                } catch (reconcileFailure: Exception) {
                    if (reconcileFailure === writeFailure) throw writeFailure
                    if (reconcileFailure is CancellationException || reconcileFailure.isWriteFenceLoss()) {
                        throw reconcileFailure
                    }
                    writeFailure.addSuppressedIfSafe(reconcileFailure)
                    throw writeFailure
                }
            }
        }

        private suspend fun applyUpdate(update: AcpV1SessionUpdate) {
            // Retain wire IDs and form text until admission, even if the tool name arrives later.
            if (update.updateType == "tool_call" || update.updateType == "tool_call_update") {
                if (quarantineStarted || cursorQuarantined) return
                val callId = update.updateObject.stringField("toolCallId") ?: return
                hasExecutionUpdate = true
                applyToolUpdate(update.updateType, callId, update.updateObject)
                return
            }
            val obj = update.updateObject.withoutNul()
            when (update.updateType) {
                "agent_thought_chunk" -> {
                    val delta = (obj["content"] as? JsonObject)?.stringField("text").orEmpty()
                    if (delta.isNotEmpty()) hasExecutionUpdate = true
                    addText(Part.Reasoning, delta)
                }
                "agent_message_chunk", "assistant_message" -> {
                    val delta = ((obj["content"] as? JsonObject)?.stringField("text") ?: obj.stringField("text")).orEmpty()
                    if (delta.isNotEmpty()) hasExecutionUpdate = true
                    addText(Part.Message, delta)
                }
                "plan" -> Unit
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

        private suspend fun applyToolUpdate(updateType: String, callId: String, deltaObj: JsonObject) {
            if (quarantineStarted || cursorQuarantined) return
            if (callId in settledToolCalls) return
            // Late tool_call_update frames may carry only the ID, even after reconnecting.
            val persistedAsks = persistedAskIdsByCallId ?: buildMap<String, AskId> {
                for (entry in host.storage.getAskUsersAt(Long.MAX_VALUE)) {
                    val source = entry.source as? AskUserSource.AcpNative ?: continue
                    if (source.externalSessionId == cursor.externalSessionId) {
                        getOrPut(source.toolCallId) { entry.askId }
                    }
                }
            }.also { persistedAskIdsByCallId = it }
            val persistedAskId = persistedAsks[callId]
            val call = toolCalls[callId]
            val merged = JsonObject(call?.payload.orEmpty() + deltaObj)
            val explicitStatus = merged.stringField("status")?.withoutNul()
            val startedAsRequest = (call?.startedAsRequest == true) ||
                (updateType == "tool_call" && (explicitStatus == null || explicitStatus in NativeAskStatuses))
            val effectiveAskStatus = when {
                explicitStatus != null -> explicitStatus
                startedAsRequest -> call?.effectiveStatus ?: "pending"
                else -> null
            }
            val isNativeAsk = merged.stringField("name")?.withoutNul() == "ask_question"
            // A corrected rawInput beats stale args; a status-only delta preserves a rejection.
            val parsed = if (isNativeAsk) {
                when (val delta = deltaObj.parseNativeAsk()) {
                    NativeAskParseResult.Incomplete -> when {
                        call == null -> delta
                        call.invalidAskReason != null -> NativeAskParseResult.Invalid(call.invalidAskReason)
                        else -> merged.parseNativeAsk()
                    }
                    else -> delta
                }
            } else null
            if (persistedAskId != null) {
                if (effectiveAskStatus == "completed" || effectiveAskStatus == "failed") {
                    toolCalls.remove(callId)
                    return
                }
                if (deltaObj.keys.all { it == "toolCallId" }) return
                if (parsed is NativeAskParseResult.Valid && effectiveAskStatus in NativeAskStatuses) {
                    if (quarantineStarted) return
                    observedNativeAskIds.add(persistedAskId)
                    toolCalls.remove(callId)
                    settledToolCalls.add(callId)
                } else {
                    toolCalls[callId] = ToolCall(
                        payload = merged,
                        pending = null,
                        invalidAskReason = (parsed as? NativeAskParseResult.Invalid)?.reason,
                        startedAsRequest = startedAsRequest,
                        effectiveStatus = effectiveAskStatus,
                        isPersistedAsk = true,
                    )
                }
                return
            }
            val status = explicitStatus ?: "pending"
            val previous = call?.pending
            flush(finalMessage = false, duringNormalPhase = true)
            if (quarantineStarted) return
            if (parsed != null) {
                if (parsed is NativeAskParseResult.Invalid) {
                    if (status == "completed" || status == "failed") {
                        val failed = failedNativeAsk(callId, previous, parsed.reason)
                        finishToolCall(callId, previous, failed, countsAsRealProgress = false)
                        lastInvalidNativeAskReason = parsed.reason
                    } else {
                        toolCalls[callId] = ToolCall(
                            merged,
                            previous,
                            invalidAskReason = parsed.reason,
                            startedAsRequest = startedAsRequest,
                            effectiveStatus = effectiveAskStatus,
                        )
                    }
                    return
                }
                if (status in NativeAskStatuses) {
                    if (parsed is NativeAskParseResult.Incomplete) {
                        toolCalls[callId] = ToolCall(
                            merged,
                            previous,
                            startedAsRequest = startedAsRequest,
                            effectiveStatus = effectiveAskStatus,
                        )
                    } else if (parsed is NativeAskParseResult.Valid) {
                        val dispatch = committedCursor ?: return
                        val created = try {
                            outputWriteMutex.withLock {
                                if (quarantineStarted) return
                                host.requireActiveTurn()
                                if (quarantineStarted) return
                                attemptedNativeAsk = true
                                host.createAskUser(
                                    parsed.args,
                                    AskUserDeliveryMode.SteerTurn,
                                    AskUserSource.AcpNative(cursor.externalSessionId, callId),
                                    expectedAcpCursor = HistoryPosition(dispatch.commitIndex, dispatch.partIndex),
                                )
                            }
                        } catch (mismatch: AcpNativeAskFenceMismatchException) {
                            AcpProviderLogger.warn(mismatch) {
                                "Dropping late ACP native ask_question frame after dispatch cursor invalidation/quarantine: " +
                                    "agentId=${agentId.value}, externalSessionId=${cursor.externalSessionId}, callId=$callId"
                            }
                            // A prior frame may already own a durable pending tool. Keep its
                            // cleanup handle, not the late frame's arguments or error.
                            if (previous == null) toolCalls.remove(callId)
                            else toolCalls[callId] = call.copy(invalidAskReason = null)
                            return
                        }
                        if (quarantineStarted) return
                        observedNativeAskIds.add(created.askId)
                        lastInvalidNativeAskReason = null
                        finishToolCall(callId, previous, null, countsAsRealProgress = false)
                    }
                    return
                }
                if (status == "completed" && parsed is NativeAskParseResult.Valid) {
                    finishToolCall(callId, previous, null, countsAsRealProgress = false)
                    return
                }
            }

            val tool = AcpToolProjection(callId.withoutNul(), merged.withoutNul())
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
            countsAsRealProgress: Boolean = completed != null,
        ) {
            val progressReset = if (countsAsRealProgress &&
                shouldEmitAcpProgressReset(initialRecoveryState.attempt, progressResetPersisted)
            ) {
                StableRetry(0, AcpRecoveryRealProgressMessage, recoveryScope)
            } else null
            val trailing = listOfNotNull(progressReset)
            if (pending != null) {
                settleAcpToolReconciled(
                    pending = pending,
                    completed = completed,
                    trailingCommits = trailing,
                    nativeAskCallId = callId.takeIf { completed == null },
                )
            } else if (completed != null) {
                commitOutputReconciled(listOf(completed) + trailing)
            }
            if (countsAsRealProgress) {
                realProgressObservedInNormalPhase = true
                if (progressReset != null) progressResetPersisted = true
            }
            toolCalls.remove(callId)
            settledToolCalls.add(callId)
            if (toolCalls.isEmpty()) {
                outputWriteMutex.withLock {
                    host.drainDeferredProgressNotes()
                }
            }
        }

        private suspend fun retirePendingTools(
            message: String,
            interruptedBy: Exception? = null,
        ): Int {
            var retiredCount = 0
            val calls = toolCalls.entries.iterator()
            while (calls.hasNext()) {
                val (callId, call) = calls.next()
                if (call.isPersistedAsk) {
                    calls.remove()
                    continue
                }
                val pending = call.pending
                val reason = call.invalidAskReason
                if (pending == null && reason == null) continue
                suspend fun settle() {
                    if (reason != null) {
                        val failed = failedNativeAsk(callId, pending, reason)
                        if (pending != null) settleAcpToolReconciled(pending, failed, emptyList())
                        else commitOutputReconciled(listOf(failed))
                        calls.remove()
                        settledToolCalls.add(callId)
                        lastInvalidNativeAskReason = reason
                    } else if (pending != null) {
                        val failed = pending.failAcpTool(message)
                        val settled = settleAcpToolReconciled(pending, failed, emptyList())
                        if (settled && failed != null && call.payload.stringField("name")?.withoutNul() != "ask_question") {
                            retiredCount++
                        }
                        calls.remove()
                    }
                }
                if (interruptedBy == null) settle() else interruptedBy.suppressCleanup { settle() }
            }
            if (interruptedBy != null) interruptedBy.suppressCleanup { drainNotes() }
            return retiredCount
        }

        private suspend fun drainNotes() {
            outputWriteMutex.withLock {
                host.drainDeferredProgressNotes()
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
                    host.storage.latestAcpCommit(host.currentFrontier(), setOf(CommitType.LogProviderRequest, CommitType.CompactionPoint)) as? LlmRequestMeta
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

    private data class ToolCall(
        val payload: JsonObject,
        val pending: PendingRecord?,
        val invalidAskReason: String? = null,
        val startedAsRequest: Boolean = false,
        val effectiveStatus: String? = null,
        val isPersistedAsk: Boolean = false,
    )

    private enum class Part { Message, Reasoning }

    private sealed interface NativeCompactOutcome {
        data class Completed(val result: AcpV1PromptResult) : NativeCompactOutcome
        data class HotExternalMissing(
            val attachedIdentity: Any?,
            val failure: AcpRpcException,
        ) : NativeCompactOutcome
    }

    @OptIn(ExperimentalUuidApi::class)
    override suspend fun compact(
        host: ModelRequest,
        prefix: AgentContextPrefixSource,
        trigger: CompactionTrigger,
        reason: CompactionReason,
        phase: CompactionPhase,
    ): Long {
        try {
            val frontier = host.currentFrontier()
            val compactScope = acpCompactRecoveryScope(host.compactionCommandId, frontier)
            val initialRecoveryState = host.storage.readAcpScopedRecoveryState(frontier, compactScope)
            if (initialRecoveryState.isExhausted) {
                throw IllegalStateException(
                    initialRecoveryState.lastReason
                        ?: "ACP compaction recovery attempts exhausted for scope '$compactScope'.",
                )
            }
            val settings = host.storage.acpSettingsAt(frontier)
            val active = host.storage.activeAcpContinuationWithIndex(settings, frontier)?.cursor
                ?.takeIf { it.lastDispatchedCommitIndex != null }
            val headIndex = host.storage.headIndexAt(frontier)
            val checkpoint = host.storage.acpSummaryAt(headIndex, frontier.revertClock)
            val nextSettings = settings.copy(
                windowNumber = settings.windowNumber + 1,
                previousWindowId = settings.windowId,
                windowId = Uuid.generateV7().toString(),
            )
            suspend fun commitCheckpoint(
                cursor: Continuation.Acp?,
                usage: AcpContextUsage? = null,
                invalidationReason: String = CompactionSummaryInvalidationReason,
            ): Long =
                host.storage.commitAcpSummary(checkpoint, listOfNotNull(
                    nextSettings, usage?.let { LlmRequestMeta.Usage(it.used, it.normalizedContextWindowTokens()) },
                    cursor
                        ?: Continuation.Invalid(invalidationReason, active?.lastDispatchedCommitIndex),
                    Resume().takeIf { trigger == CompactionTrigger.Auto },
                ), headIndex, frontier.revertClock) { batch, through -> host.commit(frontier, batch, replayThrough = through) }

            if (active == null) return commitCheckpoint(null)
            val systemPromptAppend = prefix.resolve(settings, includeWorkspaceDocs = false).renderAcp()
            val key = settings.bridgeKey()
            return registry.withBridgeChecked(key) { handle, client, requireCurrent ->
                var hotMissingOutcome: NativeCompactOutcome.HotExternalMissing? = null
                val committed = try {
                    host.requireActiveTurn()
                    requireCurrent()
                    val activity = AttachRecoveryActivity(
                        client = client,
                        timeSource = timeSource,
                        isAgy = isAgyCommand(client.command),
                    )
                    val attached = attachWithRecovery(
                        host = host,
                        handle = handle,
                        client = client,
                        settings = settings,
                        expectedExternalSessionId = active.externalSessionId,
                        historyPrompt = null,
                        systemPromptAppend = systemPromptAppend,
                        checkPreemption = false,
                        requireCurrent = requireCurrent,
                        activity = activity,
                    ) ?: error("Compaction attach unexpectedly deferred.")
                    if (attached is AcpAttachResult.ExternalMissing) {
                        attached.logMissing()
                        attached.keepCause {
                            commitCheckpoint(null, invalidationReason = ExternalMissing)
                        }
                    } else if (handle.supportsNativeCompact) {
                        currentCoroutineContext().ensureActive()
                        host.requireActiveTurn()
                        requireCurrent()
                        handle.requireExpectedGeneration(client)
                        val attachedIdentity = handle.currentAttachmentIdentity(attached.externalSessionId)
                        val (expectedModelTarget, expectedModelSource) = resolveExpectedAcpModel(
                            configOverrides = settings.acpRunner.providerConfig.configOverrides,
                            frozenDefaultModel = settings.acpRunner.frozenDefaultModel,
                            clientDefaults = client.defaults,
                            allowRuntimeDefault = false,
                        )
                        val compactOutcome = try {
                            NativeCompactOutcome.Completed(
                                handle.compactNative(
                                    externalSessionId = attached.externalSessionId,
                                    expectedModelTarget = expectedModelTarget,
                                    expectedModelSource = expectedModelSource,
                                ),
                            )
                        } catch (rpcFailure: AcpRpcException) {
                            if (rpcFailure.isExternalSessionMissing()) {
                                NativeCompactOutcome.HotExternalMissing(attachedIdentity, rpcFailure)
                            } else {
                                throw rpcFailure
                            }
                        }
                        when (compactOutcome) {
                            is NativeCompactOutcome.Completed -> {
                                check(compactOutcome.result.stopReason == "end_turn") {
                                    "ACP /compact stopped with reason: ${compactOutcome.result.stopReason.withoutNul()}"
                                }
                                commitCheckpoint(active, compactOutcome.result.usage)
                            }
                            is NativeCompactOutcome.HotExternalMissing -> {
                                hotMissingOutcome = compactOutcome
                                null
                            }
                        }
                    } else {
                        commitCheckpoint(null).also { withContext(NonCancellable) { handle.closeBridge() } }
                    }
                } catch (failure: Exception) {
                    withContext(NonCancellable) { failure.suppressCleanup { handle.closeBridge() } }
                    if (failure !is AcpAttachFailure &&
                        !failure.isProviderWriteOwnershipLost() &&
                        AcpBridgeHandle.isDisconnectError(failure)
                    ) throw RecoverableTurnInterruptionException(
                        "ACP disconnected during compaction: ${failure.acpDiagnostic()}", failure,
                    )
                    throw failure
                }
                if (committed != null) return@withBridgeChecked committed

                val missing = checkNotNull(hotMissingOutcome)
                val failureReason = missing.failure.acpDiagnostic()
                val decision = decideAcpBoundedRecovery(
                    previousState = initialRecoveryState,
                    observedRealProgressInAttempt = false,
                    reason = failureReason,
                )
                val retryCommit = decision.toRetryCommit(compactScope)
                var ownershipLoss: Exception? = null
                withContext(NonCancellable) {
                    try {
                        if (retryCommit != null) {
                            try {
                                host.append(listOf(retryCommit))
                            } catch (persistError: Exception) {
                                if (persistError.isWriteFenceLoss()) {
                                    ownershipLoss = persistError
                                } else {
                                    val reconciled = try {
                                        val latest = host.storage.readAcpScopedRecoveryState(
                                            host.currentFrontier(),
                                            compactScope,
                                        )
                                        latest.attempt == retryCommit.attempt && latest.lastReason == retryCommit.message
                                    } catch (_: Exception) {
                                        false
                                    }
                                    if (!reconciled) {
                                        missing.failure.addSuppressedIfSafe(persistError)
                                    }
                                }
                            }
                        }
                    } finally {
                        missing.failure.suppressCleanup {
                            handle.closeAttachmentIfMatches(
                                expectedIdentity = missing.attachedIdentity,
                                planned = true,
                                urgent = true,
                            )
                        }
                    }
                }
                ownershipLoss?.let { throw it }
                when (decision) {
                    is AcpBoundedRecoveryDecision.Recover ->
                        throw RecoverableTurnInterruptionException(decision.reason, missing.failure)
                    is AcpBoundedRecoveryDecision.Exhausted ->
                        throw IllegalStateException(decision.reason, missing.failure)
                }
            }
        } catch (failure: Exception) {
            throw failure
        }
    }

    private fun KodexAgentSettings.bridgeKey() = AcpBridgeKey(agentId, cwd, acpRunner.providerConfig.clientConfigId)

    public companion object {
        public fun continuationPrompt(
            reason: ResumeReason = ResumeReason.Recovery,
        ): String = when (reason) {
            ResumeReason.UserRequest,
            -> "Continue where you left off in the conversation's language and review the latest session state."
            ResumeReason.Recovery -> AcpRecoveryContinuationPrompt
            ResumeReason.Handoff ->
                "The execution configuration was updated mid-turn (for example, the working directory, runner, " +
                    "or ACP options). Continue the task under the new configuration in the conversation's language."
        }
    }
}

internal sealed class PromptPreSendYield : IllegalStateException()

internal class PromptPreempted : PromptPreSendYield()

internal class PromptFrontierDrifted : PromptPreSendYield()

internal data class AcpPromptTerminationInput(
    val stopReason: String,
    val cooperativeCancelled: Boolean,
    val allowAlertResume: Boolean,
    val retiredPendingToolCount: Int,
    val hasFinalText: Boolean,
    val awaitingNativeAsk: Boolean,
    val segmentAlert: String?,
    val isTransientSegmentAlert: Boolean,
    val invalidNativeAskReason: String? = null,
) {
    init {
        require(retiredPendingToolCount >= 0) { "retiredPendingToolCount must be >= 0" }
    }
}

internal sealed interface AcpPromptTerminationDecision {
    data object CompleteFinal : AcpPromptTerminationDecision
    data object Preempted : AcpPromptTerminationDecision
    data object AwaitingNativeAsk : AcpPromptTerminationDecision
    data class TransientAlertResume(val alert: String) : AcpPromptTerminationDecision
    data class TerminalFailure(val message: String) : AcpPromptTerminationDecision
    data class RecoverableInterruption(val reason: String) : AcpPromptTerminationDecision
}

internal fun classifyAcpPromptTermination(
    input: AcpPromptTerminationInput,
): AcpPromptTerminationDecision {
    val preempted = input.cooperativeCancelled && input.stopReason == "cancelled"
    if (preempted) return AcpPromptTerminationDecision.Preempted
    if (input.segmentAlert != null) {
        return if (input.allowAlertResume && input.stopReason == "end_turn" && input.isTransientSegmentAlert) {
            AcpPromptTerminationDecision.TransientAlertResume(input.segmentAlert)
        } else {
            AcpPromptTerminationDecision.TerminalFailure(input.segmentAlert)
        }
    }
    if (input.stopReason == "cancelled") {
        return AcpPromptTerminationDecision.TerminalFailure("ACP turn cancelled by the remote client.")
    }
    if (input.stopReason != "end_turn") {
        return AcpPromptTerminationDecision.TerminalFailure("ACP turn stopped with reason: ${input.stopReason}")
    }
    if (input.awaitingNativeAsk) {
        return AcpPromptTerminationDecision.AwaitingNativeAsk
    }
    if (input.invalidNativeAskReason != null) {
        return AcpPromptTerminationDecision.TerminalFailure("ACP native ask_question rejected: ${input.invalidNativeAskReason}")
    }
    if (input.retiredPendingToolCount > 0) {
        return AcpPromptTerminationDecision.RecoverableInterruption(
            "ACP turn ended with ${input.retiredPendingToolCount} unfinished tool call(s) retired.",
        )
    }
    if (!input.hasFinalText) {
        return AcpPromptTerminationDecision.RecoverableInterruption(
            "ACP turn stopped with reason: end_turn (no final message).",
        )
    }
    return AcpPromptTerminationDecision.CompleteFinal
}

internal data class AcpScopedRecoveryState(
    val attempt: Int = 0,
    val lastReason: String? = null,
) {
    init {
        require(attempt >= 0) { "attempt must be >= 0" }
    }

    val isExhausted: Boolean get() = attempt >= AcpMaxBoundedRecoveryAttempts
}

internal sealed interface AcpBoundedRecoveryDecision {
    data class Recover(val nextAttempt: Int, val reason: String) : AcpBoundedRecoveryDecision
    data class Exhausted(
        val finalAttempt: Int,
        val reason: String,
        val alreadyPersisted: Boolean,
    ) : AcpBoundedRecoveryDecision
}

internal fun acpPromptRecoveryScope(boundaryCommitIndex: Long): String = "acp-prompt:$boundaryCommitIndex"

internal fun acpCompactRecoveryScope(commandId: String?, frontier: MainTrackFrontier): String =
    commandId?.takeIf(String::isNotBlank)?.let { "acp-compact:$it" }
        ?: "acp-compact:${frontier.revertClock.value}:${frontier.mainTrackIndex}"

internal fun isAcpPromptRecoveryBoundaryCommit(commit: AgentCommit): Boolean = when (commit) {
    is IndexEvent.Steer,
    is StableTerminalExitedEvent,
    is Work.Event,
    is CompactionPoint,
    -> true
    is Resume -> commit.reason != ResumeReason.Recovery
    else -> false
}

internal fun reduceAcpScopedRecoveryState(
    scope: String,
    retries: Iterable<StableRetry>,
): AcpScopedRecoveryState {
    var state = AcpScopedRecoveryState()
    for (retry in retries) {
        if (retry.recoveryScope != scope) continue
        state = if (retry.attempt <= 0) {
            AcpScopedRecoveryState(attempt = 0, lastReason = null)
        } else {
            AcpScopedRecoveryState(attempt = retry.attempt, lastReason = retry.message)
        }
    }
    return state
}

internal fun shouldEmitAcpProgressReset(
    previousAttempt: Int,
    progressResetPersisted: Boolean,
): Boolean = previousAttempt > 0 && !progressResetPersisted

internal fun decideAcpBoundedRecovery(
    previousState: AcpScopedRecoveryState,
    observedRealProgressInAttempt: Boolean,
    reason: String,
    maxAttempts: Int = AcpMaxBoundedRecoveryAttempts,
): AcpBoundedRecoveryDecision {
    require(maxAttempts >= 1) { "maxAttempts must be >= 1" }
    if (!observedRealProgressInAttempt && previousState.attempt >= maxAttempts) {
        return AcpBoundedRecoveryDecision.Exhausted(
            finalAttempt = previousState.attempt,
            reason = previousState.lastReason ?: reason,
            alreadyPersisted = true,
        )
    }
    val base = if (observedRealProgressInAttempt) 0 else previousState.attempt
    val nextAttempt = base + 1
    return if (nextAttempt < maxAttempts) {
        AcpBoundedRecoveryDecision.Recover(nextAttempt = nextAttempt, reason = reason)
    } else {
        AcpBoundedRecoveryDecision.Exhausted(
            finalAttempt = maxAttempts,
            reason = reason,
            alreadyPersisted = false,
        )
    }
}

internal enum class AcpPromptDispatchDisposition {
    NotAttempted,
    ExternalSessionMissing,
    UnknownOrAccepted,
}

internal data class AcpCommittedCursorCoordinate(
    val commitIndex: Long,
    val partIndex: Int,
    val cursor: Continuation.Acp,
)

internal data class AcpWatermarkRollbackInput(
    val disposition: AcpPromptDispatchDisposition,
    val hasExecutionUpdate: Boolean,
    val cursorQuarantined: Boolean,
    val committedCursor: AcpCommittedCursorCoordinate?,
    val currentActiveCursor: AcpCommittedCursorCoordinate?,
    val rollbackTargetWatermark: Long,
    val writeOwnershipLost: Boolean,
    val frontierDriftedSameClock: Boolean,
)

internal sealed interface AcpWatermarkRollbackDecision {
    data class Rollback(val targetWatermark: Long) : AcpWatermarkRollbackDecision
    data object AlreadyAtTarget : AcpWatermarkRollbackDecision
    data object Retain : AcpWatermarkRollbackDecision
    data object ReReadSameClockDrift : AcpWatermarkRollbackDecision
    data object AbortOwnershipLost : AcpWatermarkRollbackDecision
}

internal fun decideAcpWatermarkRollback(
    input: AcpWatermarkRollbackInput,
): AcpWatermarkRollbackDecision {
    if (input.writeOwnershipLost) return AcpWatermarkRollbackDecision.AbortOwnershipLost
    if (input.cursorQuarantined) return AcpWatermarkRollbackDecision.Retain
    val eligibleDisposition = input.disposition == AcpPromptDispatchDisposition.NotAttempted ||
        input.disposition == AcpPromptDispatchDisposition.ExternalSessionMissing
    if (!eligibleDisposition || input.hasExecutionUpdate) {
        return AcpWatermarkRollbackDecision.Retain
    }
    if (input.frontierDriftedSameClock) {
        return AcpWatermarkRollbackDecision.ReReadSameClockDrift
    }
    val committed = input.committedCursor ?: return AcpWatermarkRollbackDecision.Retain
    val current = input.currentActiveCursor ?: return AcpWatermarkRollbackDecision.Retain
    if (current != committed) return AcpWatermarkRollbackDecision.Retain
    val currentWatermark = committed.cursor.lastDispatchedCommitIndex ?: return AcpWatermarkRollbackDecision.Retain
    if (input.rollbackTargetWatermark < 0L || input.rollbackTargetWatermark > currentWatermark) {
        return AcpWatermarkRollbackDecision.Retain
    }
    return if (input.rollbackTargetWatermark == currentWatermark) {
        AcpWatermarkRollbackDecision.AlreadyAtTarget
    } else {
        AcpWatermarkRollbackDecision.Rollback(input.rollbackTargetWatermark)
    }
}

private val AcpRecoveryBoundaryCommitTypes: Set<CommitType> = setOf(
    CommitType.IndexEventSteer,
    CommitType.WorkEvent,
    CommitType.CompactionPoint,
    CommitType.Resume,
)

internal suspend fun KodexAgentStorage.resolveAcpPromptRecoveryBoundaryIndex(
    frontier: MainTrackFrontier,
): Long {
    var through = frontier.mainTrackIndex
    while (through > 0L) {
        val page = getLastCommitsIn(
            1L..through,
            AcpRecoveryBoundaryCommitTypes,
            limit = 8,
            expectedRevertClock = frontier.revertClock,
        )
        if (page.isEmpty()) break
        val boundary = page.lastOrNull { isAcpPromptRecoveryBoundaryCommit(it.commit) }
        if (boundary != null) return boundary.commitIndex
        through = page.first().commitIndex - 1L
    }
    return 0L
}

internal suspend fun KodexAgentStorage.readAcpScopedRecoveryState(
    frontier: MainTrackFrontier,
    scope: String,
    fromCommitIndex: Long = 1L,
): AcpScopedRecoveryState {
    val head = currentHead()
    if (head.revertClock != frontier.revertClock) {
        throw RevertClockMismatchException(frontier.revertClock, head.revertClock)
    }
    val start = fromCommitIndex.coerceAtLeast(1L)
    if (head.headIndex < start) return AcpScopedRecoveryState()
    var through = head.headIndex
    while (through >= start) {
        val page = getLastCommitsIn(
            start..through,
            setOf(CommitType.LogOther),
            limit = 16,
            expectedRevertClock = head.revertClock,
        )
        if (page.isEmpty()) break
        val latest = page.lastOrNull { (it.commit as? StableRetry)?.recoveryScope == scope }
            ?.commit as? StableRetry
        if (latest != null) {
            return reduceAcpScopedRecoveryState(scope, listOf(latest))
        }
        val oldestIndex = page.first().commitIndex
        if (oldestIndex <= start) break
        through = oldestIndex - 1L
    }
    return AcpScopedRecoveryState()
}

private fun containsCommitsInOrder(committed: List<AgentCommit>, expected: List<AgentCommit>): Boolean {
    if (expected.isEmpty()) return true
    var matched = 0
    for (item in committed) {
        if (item == expected[matched]) {
            matched++
            if (matched == expected.size) return true
        }
    }
    return false
}

private fun AcpBoundedRecoveryDecision.toRetryCommit(scope: String): StableRetry? = when (this) {
    is AcpBoundedRecoveryDecision.Recover -> StableRetry(nextAttempt, reason, scope)
    is AcpBoundedRecoveryDecision.Exhausted ->
        if (alreadyPersisted) null else StableRetry(finalAttempt, reason, scope)
}

private fun Throwable.isWriteFenceLoss(): Boolean =
    this is TurnInvalidException ||
        this is TurnCancellingException ||
        isProviderWriteOwnershipLost()

// A transport interruption prevents terminal settlement but does not itself revoke the lease.
private fun Throwable.lostTurnOwnership(): Boolean =
    this is TurnInvalidException || this is TurnCancellingException ||
        (this !is RecoverableTurnInterruptionException && isProviderWriteOwnershipLost())

internal fun buildBusinessParts(
    inboundParts: List<AcpPromptPart>,
    turn: ProviderTurn,
): List<AcpPromptPart>? {
    val reason = turn.resumeReason
    val needsRecoveryVerification =
        reason == ResumeReason.Recovery ||
            turn.continuationObligation == ContinuationObligation.InterruptedWork
    if (inboundParts.isNotEmpty()) {
        return buildList {
            if (reason == ResumeReason.Handoff) {
                add(AcpPromptPart.Text(AcpLlmProvider.continuationPrompt(reason)))
            }
            if (needsRecoveryVerification) {
                add(AcpPromptPart.Text(AcpInterruptedWorkContinuationPrompt))
            }
            addAll(inboundParts)
        }
    }
    if (reason != null) {
        return buildList {
            add(AcpPromptPart.Text(AcpLlmProvider.continuationPrompt(reason)))
            if (reason != ResumeReason.Recovery &&
                turn.continuationObligation == ContinuationObligation.InterruptedWork
            ) {
                add(AcpPromptPart.Text(AcpInterruptedWorkContinuationPrompt))
            }
        }
    }
    return when (turn.continuationObligation) {
        ContinuationObligation.SettledWork -> listOf(AcpPromptPart.Text(AcpSettledWorkContinuationPrompt))
        ContinuationObligation.InterruptedWork -> listOf(AcpPromptPart.Text(AcpInterruptedWorkContinuationPrompt))
        ContinuationObligation.None -> inboundParts.takeIf { turn.resumeRequested }
    }
}

private val KodexAgentSettings.acpRunner: AgentRunnerSettings.Acp
    get() = runner as? AgentRunnerSettings.Acp ?: error("ACP provider requires an ACP runner.")

private suspend fun KodexAgentStorage.latestAcpCommit(frontier: MainTrackFrontier, types: Set<CommitType>): AgentCommit? =
    getLastCommitsIn(1L..frontier.mainTrackIndex, types, limit = 1, expectedRevertClock = frontier.revertClock)
        .lastOrNull()?.commit

private suspend fun KodexAgentStorage.acpSettingsAt(frontier: MainTrackFrontier): KodexAgentSettings =
    checkNotNull(latestAcpCommit(frontier, setOf(CommitType.SnapshotLlmSettings)) as? KodexAgentSettings) {
        "No settings at ACP frontier $frontier."
    }

private suspend fun KodexAgentStorage.headIndexAt(frontier: MainTrackFrontier): Long {
    val head = currentHead()
    if (head.revertClock != frontier.revertClock) throw RevertClockMismatchException(frontier.revertClock, head.revertClock)
    return head.headIndex
}

private suspend fun ModelRequest.settleAcpTool(
    pending: PendingRecord,
    completed: AgentCommit?,
    trailingCommits: List<AgentCommit> = emptyList(),
): Long = settlePending(pending, completed as? AgentCommit.CompletedTool,
    trailingCommits = listOfNotNull(completed?.takeUnless { it is AgentCommit.CompletedTool }) + trailingCommits)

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
                val message = event.toResponseHistoryItems().single() as ResponseItem.Message
                val text = message.content.single() as ContentItem.InputText
                add(AcpPromptPart.Text(text.text))
            }
            is StableScheduleEvent -> add(AcpPromptPart.Text(event.promptText))
            is StableSubagentCompletedEvent -> add(AcpPromptPart.Text("[${event.notice}]"))
            is StableSubagentAskEvent -> add(AcpPromptPart.Text("[${event.notice}]"))
            is StableTerminalExitedEvent -> add(AcpPromptPart.Text("[${event.notice}]"))
            is StableAgentMessage -> {
                val text = event.content.filterIsInstance<AgentMessageInputContent.InputText>().joinToString("\n") { it.text }
                if (text.isNotEmpty()) add(AcpPromptPart.Text(text))
            }
            is Work.Event -> add(AcpPromptPart.Text("[${event.notice}]"))
            is IndexEvent.Steer.TurnAborted -> add(AcpPromptPart.Text("[Turn aborted: ${event.message ?: event.abortReason}]"))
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

private fun failedNativeAsk(callId: String, pending: PendingRecord?, reason: String): StableAcpToolCall =
    (pending as? PendingAcpToolCall ?: PendingAcpToolCall(callId.withoutNul(), "ask_question"))
        .toFailedStableToolCall(reason)

private sealed interface NativeAskParseResult {
    data object Incomplete : NativeAskParseResult
    data class Valid(val args: RequestUserInputArgs) : NativeAskParseResult
    data class Invalid(val reason: String) : NativeAskParseResult
}

private fun JsonObject.parseNativeAsk(): NativeAskParseResult {
    var firstInvalid: NativeAskParseResult.Invalid? = null
    for (key in listOf("args", "rawInput")) {
        val questions = (get(key) as? JsonObject)?.get("questions") ?: continue
        if (questions == JsonNull) continue
        when (val result = parseNativeQuestions(questions)) {
            is NativeAskParseResult.Valid -> return result
            is NativeAskParseResult.Invalid -> if (firstInvalid == null) firstInvalid = result
            NativeAskParseResult.Incomplete -> continue
        }
    }
    return firstInvalid ?: NativeAskParseResult.Incomplete
}

private fun parseNativeQuestions(questions: JsonElement): NativeAskParseResult {
    if (questions !is JsonArray) return NativeAskParseResult.Invalid("questions must be an array.")
    val normalized = questions.mapIndexed { index, item ->
        val path = "questions[$index]"
        val obj = item as? JsonObject ?: return NativeAskParseResult.Invalid("$path must be an object.")
        val question = obj.stringField("question")
            ?: return NativeAskParseResult.Invalid("$path.question must be a string.")
        val options = when (val choices = obj["options"]) {
            null, JsonNull -> null
            is JsonArray -> choices.mapIndexed { optionIndex, choice ->
                val optionPath = "$path.options[$optionIndex]"
                when {
                    choice is JsonPrimitive && choice.isString -> RequestUserInputQuestionOption(choice.content, "")
                    choice is JsonObject -> {
                        val label = choice.stringField("label")
                            ?: return NativeAskParseResult.Invalid("$optionPath.label must be a string.")
                        val description = when (choice["description"]) {
                            null, JsonNull -> ""
                            else -> choice.stringField("description")
                                ?: return NativeAskParseResult.Invalid("$optionPath.description must be a string.")
                        }
                        RequestUserInputQuestionOption(label, description)
                    }
                    else -> return NativeAskParseResult.Invalid("$optionPath must be a string or an option object.")
                }
            }.takeIf { it.isNotEmpty() }
            else -> return NativeAskParseResult.Invalid("$path.options must be an array or null.")
        }
        RequestUserInputQuestion(
            id = obj.stringField("id")?.takeIf { it.isNotBlank() } ?: "question-${index + 1}",
            header = obj.stringField("header").orEmpty(),
            question = question,
            isSecret = obj.booleanField("isSecret") || obj.booleanField("is_secret"),
            options = options,
            isMultiSelect = obj.booleanField("isMultiSelect") || obj.booleanField("is_multi_select"),
        )
    }
    val args = RequestUserInputArgs(normalized)
    return try {
        requireValidRequestUserInputArgs(args)
        NativeAskParseResult.Valid(args)
    } catch (failure: InvalidAskUserException) {
        NativeAskParseResult.Invalid(failure.message ?: "Invalid AskUser payload.")
    }
}
