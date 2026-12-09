package io.github.stream29.kodex.agentruntime.impl

import io.github.oshai.kotlinlogging.KLogger
import io.github.stream29.kodex.agentruntime.contract.AgentResponseRetryLimitExceededException
import io.github.stream29.kodex.agentstate.contextwindow.tokensUntilCompaction
import io.github.stream29.kodex.agentstate.contract.KodexAgentState
import io.github.stream29.kodex.agentstate.contract.KodexAgentStateValue
import io.github.stream29.kodex.agentstate.contract.RequestFinish
import io.github.stream29.kodex.agentstate.contract.canAppendUserMessage
import io.github.stream29.kodex.agentstate.contract.clearPending
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCommitType
import io.github.stream29.kodex.openai.CompactionPhase
import io.github.stream29.kodex.openai.CompactionReason
import io.github.stream29.kodex.openai.CompactionTrigger
import io.github.stream29.kodex.openai.OpenAiFailureDiagnosticCarrier
import io.github.stream29.kodex.openai.ModelInfo
import io.github.stream29.kodex.openai.OpenAiModelId
import io.github.stream29.kodex.openai.modelcatalog.OpenAiModelCatalogStore
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.withContext

/**
 * Inner runtime layer for Responses sampling, steer preemption, and context compaction.
 */
internal class KodexAgentCompactionRuntime(
    private val delegate: KodexAgentState,
    private val modelCatalog: OpenAiModelCatalogStore,
    private val modelResolver: ((providerId: String?, model: OpenAiModelId) -> ModelInfo)? = null,
    private val logger: KLogger,
) : ResumableAgentLayer, KodexAgentState by delegate {

    override suspend fun resume() {
        if (state.value is KodexAgentStateValue.ToolPending) return
        deliverPendingSteer()

        if (shouldAutoCompact()) {
            compactForContextLimit(CompactionPhase.PreTurn)
        }

        var responseRetryCount = 0
        var consecutiveNoProgressContinuations = 0
        while (true) {
            // Also catches input queued during automatic compaction.
            if (deliverPendingSteer()) {
                consecutiveNoProgressContinuations = 0
            }
            val indexBeforeRequest = latestIndex.value
            logger.info { "Agent response request started." }
            val finishReason = try {
                requestResponseWithSteer().also { reason ->
                    if (reason == null) {
                        logger.info { "Agent response request preempted for steer." }
                    } else {
                        logger.info { "Agent response request finished (reason=$reason)." }
                    }
                }
            } catch (cancellation: CancellationException) {
                logger.info { "Agent response request cancelled." }
                throw cancellation
            } catch (failure: Throwable) {
                // [C3/P1] Never leave unsealed trailing tool calls executable after a failed stream.
                if (state.value is KodexAgentStateValue.ToolPending) {
                    withContext(NonCancellable) {
                        runCatching {
                            delegate.clearPending()
                        }
                    }
                }
                logger.error {
                    "Agent response request failed " +
                        "(type=${failure::class.simpleName}, " +
                        "request=ordinary, retries=$responseRetryCount, " +
                        "diagnostic=${(failure as? OpenAiFailureDiagnosticCarrier)?.failureDiagnostic ?: delegate.lastResponseFailure})."
                }
                throw failure
            }

            // [C3/P1] Unsealed EOF/failure streams must clear trailing tool calls instead of executing them.
            if (finishReason == RequestFinish.Retryable && state.value is KodexAgentStateValue.ToolPending) {
                delegate.clearPending()
            }

            if (state.value is KodexAgentStateValue.ToolPending) return

            when (finishReason) {
                RequestFinish.Continue -> {
                    responseRetryCount = 0
                    val currentLatest = latestIndex.value
                    val hadSemanticProgress = currentLatest > indexBeforeRequest &&
                        storage.getLastCommitsIn(
                            (indexBeforeRequest + 1)..currentLatest,
                            SemanticProgressCommitTypes,
                            limit = 1,
                        ).isNotEmpty()
                    if (hadSemanticProgress) {
                        consecutiveNoProgressContinuations = 0
                    } else {
                        consecutiveNoProgressContinuations += 1
                        if (consecutiveNoProgressContinuations >= MAX_CONSECUTIVE_NO_PROGRESS_CONTINUATIONS) {
                            val failure = IllegalStateException(
                                "Exceeded maximum consecutive no-progress continuations ($MAX_CONSECUTIVE_NO_PROGRESS_CONTINUATIONS).",
                            )
                            logger.error(failure) { "Agent response continuation made no semantic progress." }
                            throw failure
                        }
                    }
                    logger.info { "Agent response continuation requested." }
                }

                RequestFinish.Retryable -> {
                    if (responseRetryCount >= CompactionRetryPolicy.maxRetries) {
                        val failure = AgentResponseRetryLimitExceededException(CompactionRetryPolicy.maxRetries)
                        logger.error(failure) {
                            "Agent response retry limit exceeded (request=ordinary, " +
                                "retries=$responseRetryCount, maxRetries=${CompactionRetryPolicy.maxRetries}, " +
                                "diagnostic=${delegate.lastResponseFailure})."
                        }
                        throw failure
                    }
                    responseRetryCount += 1
                    logger.info {
                        "Agent response retry requested " +
                            "(retry=$responseRetryCount/${CompactionRetryPolicy.maxRetries})."
                    }
                }

                // A finished response followed by new input starts with a fresh retry budget.
                RequestFinish.Finish -> {
                    responseRetryCount = 0
                    consecutiveNoProgressContinuations = 0
                }
                null -> Unit
            }

            val deliveredSteer = deliverPendingSteer()
            if (deliveredSteer) {
                consecutiveNoProgressContinuations = 0
            }
            if (finishReason == RequestFinish.Finish && !deliveredSteer) return

            if (shouldAutoCompact()) {
                compactForContextLimit(CompactionPhase.MidTurn)
            }
        }
    }

    /** Null denotes only our own request preemption, not failure or retry. */
    private suspend fun requestResponseWithSteer(): RequestFinish? = coroutineScope {
        val response = async { requestResponseApi() }
        val waitingSteer = async { waitForSteer() }
        try {
            select {
                response.onAwait { it }
                waitingSteer.onAwait {
                    response.cancel(SteerRequestCancellation())
                    try {
                        // If completion won the race, keep its actual result.
                        response.await()
                    } catch (cancellation: CancellationException) {
                        currentCoroutineContext().ensureActive()
                        if (cancellation !is SteerRequestCancellation) throw cancellation
                        null
                    }
                }
            }
        } finally {
            response.cancel()
            waitingSteer.cancel()
        }
        // coroutineScope joins both children, including AgentState recovery,
        // before the caller can inspect state or claim any input.
    }

    private suspend fun waitForSteer() {
        delegate.subscribePendingSteer().first { it.isNotEmpty() }
    }

    private suspend fun deliverPendingSteer(): Boolean {
        val caller = currentCoroutineContext()
        caller.ensureActive()
        if (!state.value.canAppendUserMessage) return false
        val delivered = withContext(NonCancellable) {
            // Cancellation before claim leaves ownership with the queue.
            caller.ensureActive()
            val inputs = try {
                delegate.consumeSteer()
            } catch (cancellation: CancellationException) {
                logger.info { "Agent steer delivery cancelled." }
                throw cancellation
            } catch (failure: Throwable) {
                logger.error(failure) { "Agent steer delivery failed." }
                throw failure
            }
            if (inputs.isEmpty()) return@withContext false
            logger.info { "Agent steer delivery started (${inputs.size} input(s))." }
            logger.info { "Agent steer delivery completed (${inputs.size} input(s))." }
            true
        }
        caller.ensureActive()
        return delivered
    }

    override suspend fun compact(
        trigger: CompactionTrigger,
        reason: CompactionReason,
        phase: CompactionPhase,
    ): Int {
        logger.info {
            "Agent compaction started (trigger=$trigger, reason=$reason, phase=$phase)."
        }
        return try {
            val index = delegate.compact(trigger, reason, phase)
            index.also {
                logger.info {
                    "Agent compaction completed (trigger=$trigger, reason=$reason, phase=$phase)."
                }
            }
        } catch (cancellation: CancellationException) {
            logger.info {
                "Agent compaction cancelled (trigger=$trigger, reason=$reason, phase=$phase)."
            }
            throw cancellation
        } catch (failure: Throwable) {
            val diagnostic = failure as? OpenAiFailureDiagnosticCarrier
            logger.error {
                "Agent compaction failed (trigger=$trigger, reason=$reason, phase=$phase, " +
                    "request=remote_compaction_v2, retries=${diagnostic?.retries}, " +
                    "operation_id=${diagnostic?.operationId}, diagnostic=${diagnostic?.failureDiagnostic})."
            }
            throw failure
        }
    }

    private suspend fun compactForContextLimit(phase: CompactionPhase) {
        compact(
            trigger = CompactionTrigger.Auto,
            reason = CompactionReason.ContextLimit,
            phase = phase,
        )
    }

    private suspend fun shouldAutoCompact(): Boolean =
        delegate.isAutoCompactionEnabled() && tokensUntilCompaction(modelCatalog, modelResolver) == 0L
}

internal fun KodexAgentState.compactionRuntime(
    modelCatalog: OpenAiModelCatalogStore,
    modelResolver: ((providerId: String?, model: OpenAiModelId) -> ModelInfo)? = null,
    logger: KLogger,
): KodexAgentCompactionRuntime = KodexAgentCompactionRuntime(
    delegate = this,
    modelCatalog = modelCatalog,
    modelResolver = modelResolver,
    logger = logger,
)

private const val MAX_CONSECUTIVE_NO_PROGRESS_CONTINUATIONS: Int = 8

private val SemanticProgressCommitTypes: Set<AgentCommitType> =
    AgentCommitType.All - AgentCommitType.LlmRequestMetaTypes - AgentCommitType.SettingsTypes

private class SteerRequestCancellation : CancellationException("Preempted by pending steer.")
