package io.github.stream29.kodex.frontend.rpc.projection

import io.github.oshai.kotlinlogging.KotlinLogging
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.app.sessioncatalog.contract.AgentRead
import io.github.stream29.kodex.app.sessioncatalog.contract.AgentWatermark
import io.github.stream29.kodex.app.sessioncatalog.contract.ProjectionCoverageBudgets
import io.github.stream29.kodex.app.sessioncatalog.contract.TabLookup
import io.github.stream29.kodex.app.sessioncatalog.contract.TabsSnapshot
import io.github.stream29.kodex.backend.http.BusinessCallException
import io.github.stream29.kodex.backend.http.BusinessCallFailure
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.merge
import kotlinx.coroutines.supervisorScope
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlin.time.Duration

private val tabBatchLogger = KotlinLogging.logger {}

internal const val DefaultTabBatchMaxAttempts: Int = 5

/**
 * Validated reply of one G121 (`readTabs`) personal tab lookup batch (§5.3, §5.6, §6.3).
 *
 * Strictly separates [found] targets from [missingAgentIds] for this batch; optional [cut] carries
 * the primary-RR personal 8-lane [AgentWatermark] (`H_agent`) when returned by the upgraded G121
 * route. [missingAgentIds] marks only the targets absent from this batch and never authorizes a
 * global deletion barrier.
 */
internal data class TabBatchReply<T>(
    val found: Map<AgentId, T>,
    val missingAgentIds: Set<AgentId>,
    val cut: AgentWatermark? = null,
) {
    init {
        for (missingId in missingAgentIds) {
            require(missingId !in found) {
                "TabBatchReply cannot report $missingId as both found and missing."
            }
        }
    }
}

/**
 * Per-batch outcome produced independently by [WorkspaceTabBatchLoader].
 *
 * Single-batch failure or missing targets never cancel sibling batches, never block G168, and
 * never emit or trigger a global deletion barrier (§6.3).
 */
internal sealed interface TabBatchOutcome<out T> {
    val batchIndex: Int
    val requestedIds: List<AgentId>
    val attempts: Int

    /** Batch succeeded: [missingAgentIds] applies strictly to this batch's targets, never globally. */
    data class Succeeded<T>(
        override val batchIndex: Int,
        override val requestedIds: List<AgentId>,
        val found: Map<AgentId, T>,
        val missingAgentIds: Set<AgentId>,
        val cut: AgentWatermark?,
        override val attempts: Int,
    ) : TabBatchOutcome<T> {
        /** Statically fixed to `false`: G121 `Missing` must never trigger a global deletion barrier (§6.3). */
        val triggersGlobalDeletionBarrier: Boolean
            get() = false
    }

    /** Batch failed after exhausting retries or hitting a non-retryable rejection. */
    data class Failed(
        override val batchIndex: Int,
        override val requestedIds: List<AgentId>,
        val failure: Throwable,
        val terminalReason: WorkspaceTerminalStopReason?,
        override val attempts: Int,
    ) : TabBatchOutcome<Nothing>
}

/** Aggregate report across all independently executed G121 tab batches for one load call. */
internal data class WorkspaceTabBatchLoadReport<T>(
    val batchOutcomes: List<TabBatchOutcome<T>>,
    val terminalStop: WorkspaceTerminalStop? = null,
) {
    val found: Map<AgentId, T>
        get() = buildMap {
            for (outcome in batchOutcomes) {
                if (outcome is TabBatchOutcome.Succeeded) {
                    putAll(outcome.found)
                }
            }
        }

    /**
     * Union of batch-local missing IDs across succeeded batches. Callers must mark only these tab
     * targets missing and never install global deletion barriers from G121 results (§6.3).
     */
    val missingAgentIds: Set<AgentId>
        get() = buildSet {
            for (outcome in batchOutcomes) {
                if (outcome is TabBatchOutcome.Succeeded) {
                    addAll(outcome.missingAgentIds)
                }
            }
        }

    val failedBatches: List<TabBatchOutcome.Failed>
        get() = batchOutcomes.filterIsInstance<TabBatchOutcome.Failed>()

    val allSucceeded: Boolean
        get() = failedBatches.isEmpty() && terminalStop == null
}

/**
 * Splits [agentIds] into deduplicated, order-preserving G121 batches of at most [maxBatchSize]
 * distinct personal IDs (`1..ProjectionCoverageBudgets.MAX_TABS_BATCH_SIZE`, §5.6).
 */
internal fun partitionPersonalTabBatchIds(
    agentIds: Collection<AgentId>,
    maxBatchSize: Int = ProjectionCoverageBudgets.MAX_TABS_BATCH_SIZE,
): List<List<AgentId>> {
    require(maxBatchSize in ProjectionCoverageBudgets.MIN_TABS_BATCH_SIZE..ProjectionCoverageBudgets.MAX_TABS_BATCH_SIZE) {
        "maxBatchSize must be in ${ProjectionCoverageBudgets.MIN_TABS_BATCH_SIZE}.." +
            "${ProjectionCoverageBudgets.MAX_TABS_BATCH_SIZE}, got $maxBatchSize."
    }
    if (agentIds.isEmpty()) return emptyList()
    val deduplicated = ArrayList<AgentId>(agentIds.size)
    val seen = HashSet<AgentId>(agentIds.size)
    for (agentId in agentIds) {
        if (seen.add(agentId)) {
            deduplicated.add(agentId)
        }
    }
    return deduplicated.chunked(maxBatchSize)
}

/**
 * Adapts a legacy [TabsSnapshot] returned by `GlobalBusiness.readTabs` into a validated
 * [TabBatchReply], separating [TabLookup.Found] from batch-local [TabLookup.NotFound].
 */
internal fun TabsSnapshot.toTabBatchReply(
    requestedIds: List<AgentId>,
): TabBatchReply<TabLookup.Found> {
    val expected = requestedIds.toSet()
    val found = LinkedHashMap<AgentId, TabLookup.Found>(entries.size)
    val missing = LinkedHashSet<AgentId>()
    for (entry in entries) {
        val id = entry.agentId
        if (id !in expected) {
            throw BusinessCallException(
                failure = BusinessCallFailure.Unconfirmed,
                routeId = "G121",
                detail = "G121 TabsSnapshot returned unexpected agentId $id.",
            )
        }
        if (id in found || id in missing) {
            throw BusinessCallException(
                failure = BusinessCallFailure.Unconfirmed,
                routeId = "G121",
                detail = "G121 TabsSnapshot returned duplicate entry for agentId $id.",
            )
        }
        when (entry) {
            is TabLookup.Found -> found[id] = entry
            is TabLookup.NotFound -> missing.add(id)
        }
    }
    if (found.size + missing.size != expected.size) {
        throw BusinessCallException(
            failure = BusinessCallFailure.Unconfirmed,
            routeId = "G121",
            detail = "G121 TabsSnapshot omitted ${expected.size - (found.size + missing.size)} requested tab(s).",
        )
    }
    return TabBatchReply(
        found = found,
        missingAgentIds = missing,
        cut = null,
    )
}

/**
 * Adapts an R5 primary-RR G121 reply carrying [AgentRead] (`D + committedTurnClock`), batch-local
 * [missingAgentIds], and personal [cut] (`H_agent`) into a validated [TabBatchReply].
 */
internal fun tabBatchReplyFromAgentReads(
    requestedIds: List<AgentId>,
    reads: Collection<AgentRead>,
    missingAgentIds: Set<AgentId>,
    cut: AgentWatermark,
): TabBatchReply<AgentRead> {
    val expected = requestedIds.toSet()
    val found = LinkedHashMap<AgentId, AgentRead>(reads.size)
    for (read in reads) {
        val id = read.identity.agentId
        if (id !in expected) {
            throw BusinessCallException(
                failure = BusinessCallFailure.Unconfirmed,
                routeId = "G121",
                detail = "G121 reply returned unexpected AgentRead for $id.",
            )
        }
        if (found.put(id, read) != null) {
            throw BusinessCallException(
                failure = BusinessCallFailure.Unconfirmed,
                routeId = "G121",
                detail = "G121 reply returned duplicate AgentRead for $id.",
            )
        }
    }
    for (missingId in missingAgentIds) {
        if (missingId !in expected) {
            throw BusinessCallException(
                failure = BusinessCallFailure.Unconfirmed,
                routeId = "G121",
                detail = "G121 reply reported unexpected missing agentId $missingId.",
            )
        }
        if (missingId in found) {
            throw BusinessCallException(
                failure = BusinessCallFailure.Unconfirmed,
                routeId = "G121",
                detail = "G121 reply reported $missingId as both found and missing.",
            )
        }
    }
    if (found.size + missingAgentIds.size != expected.size) {
        throw BusinessCallException(
            failure = BusinessCallFailure.Unconfirmed,
            routeId = "G121",
            detail = "G121 reply omitted ${expected.size - (found.size + missingAgentIds.size)} requested tab(s).",
        )
    }
    return TabBatchReply(
        found = found,
        missingAgentIds = LinkedHashSet(missingAgentIds),
        cut = cut,
    )
}

/**
 * Controlled parallel batch loader for personal G121 (`readTabs`) tab hydration and recovery
 * (§5.6, §6.3).
 *
 * Guarantees:
 * - Deduplicates personal target IDs and chunks them into batches of at most
 *   [ProjectionCoverageBudgets.MAX_TABS_BATCH_SIZE] (`100`).
 * - Limits concurrent in-flight batch RPCs to at most [maxConcurrency]
 *   (default [ProjectionCoverageBudgets.DEFAULT_TABS_CONCURRENCY] = `4`) via [Semaphore]; semaphore
 *   permits are held strictly around the RPC call and released before per-batch backoff sleeps.
 * - Executes batches under `supervisorScope` with independent failure tracking and exponential
 *   backoff so one failing or retrying batch never blocks G168 or sibling batches.
 * - Propagates [CancellationException] immediately and stops further retries on global terminal
 *   rejections (HTTP 426 `UPGRADE_REQUIRED` or 401 `UNAUTHENTICATED`).
 * - Marks `Missing` targets strictly per batch without ever triggering a global deletion barrier.
 */
internal class WorkspaceTabBatchLoader<T>(
    private val fetchBatch: suspend (List<AgentId>) -> TabBatchReply<T>,
    val maxBatchSize: Int = ProjectionCoverageBudgets.MAX_TABS_BATCH_SIZE,
    val maxConcurrency: Int = ProjectionCoverageBudgets.DEFAULT_TABS_CONCURRENCY,
    private val maxAttemptsPerBatch: Int? = DefaultTabBatchMaxAttempts,
    private val backoffPolicy: StreamReconnectBackoffPolicy = StreamReconnectBackoffPolicy(),
    private val shouldStop: () -> Boolean = { false },
    private val stopSignals: Flow<Unit> = emptyFlow(),
    private val onlineWakeups: Flow<Unit> = emptyFlow(),
    private val onBatchCompleted: suspend (TabBatchOutcome<T>) -> Unit = {},
    private val onBatchRetryScheduled: suspend (
        batchIndex: Int,
        batchIds: List<AgentId>,
        attempt: Int,
        failure: Throwable,
        retryDelay: Duration,
    ) -> Unit = { _, _, _, _, _ -> },
    private val onTerminalStop: suspend (WorkspaceTerminalStop) -> Unit = {},
) {
    init {
        require(maxBatchSize in ProjectionCoverageBudgets.MIN_TABS_BATCH_SIZE..ProjectionCoverageBudgets.MAX_TABS_BATCH_SIZE) {
            "maxBatchSize must be in ${ProjectionCoverageBudgets.MIN_TABS_BATCH_SIZE}.." +
                "${ProjectionCoverageBudgets.MAX_TABS_BATCH_SIZE}, got $maxBatchSize."
        }
        require(maxConcurrency >= 1) {
            "maxConcurrency must be at least 1, got $maxConcurrency."
        }
        require(maxAttemptsPerBatch == null || maxAttemptsPerBatch >= 1) {
            "maxAttemptsPerBatch must be null or >= 1, got $maxAttemptsPerBatch."
        }
    }

    private val semaphore = Semaphore(permits = maxConcurrency)

    /**
     * Launches [loadBatches] asynchronously on [scope] so tab hydration never blocks G168 or
     * foreground UI progress (§6.3).
     */
    fun launchBatches(
        scope: CoroutineScope,
        agentIds: Collection<AgentId>,
        onBatchCompleted: suspend (TabBatchOutcome<T>) -> Unit = this.onBatchCompleted,
    ): Deferred<WorkspaceTabBatchLoadReport<T>> = scope.async {
        loadBatches(
            agentIds = agentIds,
            onBatchCompleted = onBatchCompleted,
        )
    }

    /**
     * Loads [agentIds] in deduplicated batches of at most [maxBatchSize] with at most
     * [maxConcurrency] concurrent RPCs, delivering each batch outcome to [onBatchCompleted] as
     * soon as that batch finishes independently.
     */
    suspend fun loadBatches(
        agentIds: Collection<AgentId>,
        onBatchCompleted: suspend (TabBatchOutcome<T>) -> Unit = this.onBatchCompleted,
    ): WorkspaceTabBatchLoadReport<T> {
        currentCoroutineContext().ensureActive()
        val batches = partitionPersonalTabBatchIds(agentIds = agentIds, maxBatchSize = maxBatchSize)
        if (batches.isEmpty()) {
            return WorkspaceTabBatchLoadReport(batchOutcomes = emptyList())
        }
        if (shouldStop()) {
            return WorkspaceTabBatchLoadReport(
                batchOutcomes = emptyList(),
                terminalStop = WorkspaceTerminalStop(WorkspaceTerminalStopReason.Closed),
            )
        }

        val globalTerminalStop = MutableStateFlow<WorkspaceTerminalStop?>(null)
        val combinedStops = merge(
            stopSignals,
            globalTerminalStop.filter { it != null }.let { terminalFlow ->
                flow {
                    terminalFlow.first()
                    emit(Unit)
                }
            },
        )

        val outcomes = supervisorScope {
            batches.mapIndexed { batchIndex, batchIds ->
                async {
                    val outcome = executeSingleBatch(
                        batchIndex = batchIndex,
                        batchIds = batchIds,
                        globalTerminalStop = globalTerminalStop,
                        combinedStops = combinedStops,
                    )
                    onBatchCompleted(outcome)
                    outcome
                }
            }.awaitAll()
        }

        val terminal = globalTerminalStop.value
        if (terminal != null) {
            onTerminalStop(terminal)
        }
        return WorkspaceTabBatchLoadReport(
            batchOutcomes = outcomes,
            terminalStop = terminal,
        )
    }

    private suspend fun executeSingleBatch(
        batchIndex: Int,
        batchIds: List<AgentId>,
        globalTerminalStop: MutableStateFlow<WorkspaceTerminalStop?>,
        combinedStops: Flow<Unit>,
    ): TabBatchOutcome<T> {
        val backoff = StreamBackoffTracker(backoffPolicy)
        val expectedSet = batchIds.toSet()
        var attempts = 0

        while (true) {
            currentCoroutineContext().ensureActive()
            val priorTerminal = globalTerminalStop.value
            if (priorTerminal != null) {
                return TabBatchOutcome.Failed(
                    batchIndex = batchIndex,
                    requestedIds = batchIds,
                    failure = priorTerminal.cause ?: IllegalStateException(
                        priorTerminal.detail ?: "G121 batch aborted after terminal stop (${priorTerminal.reason}).",
                    ),
                    terminalReason = priorTerminal.reason,
                    attempts = attempts,
                )
            }
            if (shouldStop()) {
                return TabBatchOutcome.Failed(
                    batchIndex = batchIndex,
                    requestedIds = batchIds,
                    failure = IllegalStateException("G121 batch loader stopped."),
                    terminalReason = WorkspaceTerminalStopReason.Closed,
                    attempts = attempts,
                )
            }

            attempts += 1
            val attemptResult = try {
                // Hold semaphore permit strictly during the network RPC, never across backoff sleep.
                val reply = semaphore.withPermit {
                    currentCoroutineContext().ensureActive()
                    val stopWhileWaiting = globalTerminalStop.value
                    if (stopWhileWaiting != null) {
                        return TabBatchOutcome.Failed(
                            batchIndex = batchIndex,
                            requestedIds = batchIds,
                            failure = stopWhileWaiting.cause ?: IllegalStateException(
                                stopWhileWaiting.detail ?: "G121 batch aborted after terminal stop (${stopWhileWaiting.reason}).",
                            ),
                            terminalReason = stopWhileWaiting.reason,
                            attempts = attempts - 1,
                        )
                    }
                    if (shouldStop()) {
                        return TabBatchOutcome.Failed(
                            batchIndex = batchIndex,
                            requestedIds = batchIds,
                            failure = IllegalStateException("G121 batch loader stopped."),
                            terminalReason = WorkspaceTerminalStopReason.Closed,
                            attempts = attempts - 1,
                        )
                    }
                    fetchBatch(batchIds)
                }
                validateBatchReply(batchIds = batchIds, expectedSet = expectedSet, reply = reply)
                Result.success(reply)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                Result.failure(failure)
            }

            val reply = attemptResult.getOrNull()
            if (reply != null) {
                return TabBatchOutcome.Succeeded(
                    batchIndex = batchIndex,
                    requestedIds = batchIds,
                    found = reply.found,
                    missingAgentIds = reply.missingAgentIds,
                    cut = reply.cut,
                    attempts = attempts,
                )
            }

            val failure = checkNotNull(attemptResult.exceptionOrNull())
            currentCoroutineContext().ensureActive()

            when (val disposition = classifyProjectionFailure(failure, stopOnNotFound = false)) {
                is StreamFailureDisposition.Terminal -> {
                    val terminalReason = disposition.reason
                    if (terminalReason == WorkspaceTerminalStopReason.UpgradeRequired ||
                        terminalReason == WorkspaceTerminalStopReason.Unauthenticated
                    ) {
                        globalTerminalStop.compareAndSet(
                            expect = null,
                            update = WorkspaceTerminalStop(
                                reason = terminalReason,
                                cause = failure,
                                detail = failure.message,
                            ),
                        )
                    }
                    return TabBatchOutcome.Failed(
                        batchIndex = batchIndex,
                        requestedIds = batchIds,
                        failure = failure,
                        terminalReason = terminalReason,
                        attempts = attempts,
                    )
                }
                is StreamFailureDisposition.Retryable -> {
                    val limit = maxAttemptsPerBatch
                    if (limit != null && attempts >= limit) {
                        return TabBatchOutcome.Failed(
                            batchIndex = batchIndex,
                            requestedIds = batchIds,
                            failure = failure,
                            terminalReason = null,
                            attempts = attempts,
                        )
                    }
                    val retryDelay = backoff.nextDelay(busy = disposition.busy)
                    tabBatchLogger.debug(failure) {
                        "G121 tab batch #$batchIndex (${batchIds.size} ids) failed on attempt $attempts; retrying after $retryDelay."
                    }
                    onBatchRetryScheduled(batchIndex, batchIds, attempts, failure, retryDelay)
                    waitBackoffInterruptibly(
                        delayDuration = retryDelay,
                        shouldStop = { shouldStop() || globalTerminalStop.value != null },
                        stopSignals = combinedStops,
                        wakeSignals = onlineWakeups,
                    )
                }
            }
        }
    }

    private fun validateBatchReply(
        batchIds: List<AgentId>,
        expectedSet: Set<AgentId>,
        reply: TabBatchReply<T>,
    ) {
        for (id in reply.found.keys) {
            if (id !in expectedSet) {
                throw BusinessCallException(
                    failure = BusinessCallFailure.Unconfirmed,
                    routeId = "G121",
                    detail = "G121 batch returned unexpected found agentId $id.",
                )
            }
        }
        for (id in reply.missingAgentIds) {
            if (id !in expectedSet) {
                throw BusinessCallException(
                    failure = BusinessCallFailure.Unconfirmed,
                    routeId = "G121",
                    detail = "G121 batch returned unexpected missing agentId $id.",
                )
            }
            if (id in reply.found) {
                throw BusinessCallException(
                    failure = BusinessCallFailure.Unconfirmed,
                    routeId = "G121",
                    detail = "G121 batch reported $id as both found and missing.",
                )
            }
        }
        val coveredCount = reply.found.size + reply.missingAgentIds.size
        if (coveredCount != batchIds.size) {
            throw BusinessCallException(
                failure = BusinessCallFailure.Unconfirmed,
                routeId = "G121",
                detail = "G121 batch response covered $coveredCount of ${batchIds.size} requested tab(s).",
            )
        }
    }
}
