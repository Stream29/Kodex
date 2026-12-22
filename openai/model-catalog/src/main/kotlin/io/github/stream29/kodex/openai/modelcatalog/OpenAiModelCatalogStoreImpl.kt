package io.github.stream29.kodex.openai.modelcatalog

import io.github.oshai.kotlinlogging.KotlinLogging
import io.github.stream29.kodex.openai.BuiltInModelCatalog
import io.github.stream29.kodex.openai.ModelCatalogAttemptDiagnostic
import io.github.stream29.kodex.openai.ModelCatalogFailureReason
import io.github.stream29.kodex.openai.ModelCatalogRefreshOutcome
import io.github.stream29.kodex.openai.ModelCatalogRefreshResult
import io.github.stream29.kodex.openai.ModelCatalogSource
import io.github.stream29.kodex.openai.ModelCatalogStatus
import io.github.stream29.kodex.openai.ModelInfo
import io.github.stream29.kodex.openai.OpenAiModelId
import io.github.stream29.kodex.openai.OpenAiResponsesProtocol
import io.github.stream29.kodex.openai.builtInCatalog
import io.github.stream29.kodex.openai.client.GoogleModelCatalogClient
import io.github.stream29.kodex.openai.client.contract.OpenAiClient
import io.github.stream29.kodex.openai.client.contract.OpenAiModelCatalogFetchResult
import io.github.stream29.kodex.openai.client.contract.OpenAiRetryAfter
import io.github.stream29.kodex.openai.enrichModelCatalog
import io.github.stream29.kodex.openai.enrichesCatalogWithBuiltIn
import io.github.stream29.kodex.openai.resolveModelInfo
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.random.Random
import kotlin.time.Clock
import kotlin.time.ComparableTimeMark
import kotlin.time.Duration
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant
import kotlin.time.TimeSource

private val logger = KotlinLogging.logger {}

private data class CatalogProjectionKey(
    val protocol: OpenAiResponsesProtocol?,
    val fallback: List<ModelInfo>?,
    val extraModelIds: List<OpenAiModelId>,
)

private fun ProviderCatalogConfig.projectionKey() = CatalogProjectionKey(target?.protocol, google?.fallback, extraModelIds)

/**
 * In-memory single-account model metadata catalog backed by provider `/models`
 * responses, with unified diagnostic status, request coalescing, periodic
 * refresh, failure backoff, and manual refresh support.
 */
internal class OpenAiModelCatalogStoreImpl(
    private val client: OpenAiClient,
    private val providerConfigFlow: StateFlow<ProviderCatalogConfig>,
    private val scope: CoroutineScope,
    private val wallClock: () -> Instant = { Clock.System.now() },
    private val timeSource: TimeSource.WithComparableMarks = TimeSource.Monotonic,
    private val jitterFraction: () -> Double = { Random.nextDouble(0.0, 0.1) },
    private val refreshBudget: Duration = DefaultRefreshBudget,
    private val autoRefreshInterval: Duration = DefaultAutoRefreshInterval,
    private val manualRefreshCooldown: Duration = DefaultManualRefreshCooldown,
) : OpenAiModelCatalogStore {

    private data class CatalogState(
        val refreshing: Boolean = false,
        val source: ModelCatalogSource = ModelCatalogSource.BuiltIn,
        val lastSucceededAt: Instant? = null,
        val lastAttempt: ModelCatalogAttemptDiagnostic? = null,
        val nextAutoRefreshAt: Instant? = null,
        val projection: CatalogProjectionKey,
        val models: List<ModelInfo>,
        val rawRemoteModels: List<ModelInfo>? = null,
    ) {
        fun withProjection(config: ProviderCatalogConfig): CatalogState {
            val key = config.projectionKey()
            if (key == projection) return this
            return copy(projection = key, models = projectProviderModels(source, rawRemoteModels, config))
        }

        fun toStatus(): ModelCatalogStatus = ModelCatalogStatus(
            source = source,
            modelCount = models.size,
            lastSucceededAt = lastSucceededAt,
            refreshing = refreshing,
            lastAttempt = lastAttempt,
            nextAutoRefreshAt = nextAutoRefreshAt,
        )
    }

    private class ActiveFetch(
        val generation: Long,
        val config: ProviderCatalogConfig,
        val completion: CompletableDeferred<ModelCatalogRefreshResult> = CompletableDeferred(),
        var job: Job? = null,
        var retiredResult: ModelCatalogRefreshResult? = null,
    )

    private class PendingEffects {
        private var settledFetches: MutableList<Pair<ActiveFetch, ModelCatalogRefreshResult>>? = null
        private var failedFetch: Pair<ActiveFetch, Throwable>? = null
        private var jobsToCancel: MutableList<Job>? = null
        var startedFetch: ActiveFetch? = null
        var joinExistingFetch: ActiveFetch? = null
        var timerToStart: Job? = null
        var cancelScope: Boolean = false
        private var logActions: MutableList<() -> Unit>? = null

        fun completeFetch(fetch: ActiveFetch, result: ModelCatalogRefreshResult) {
            (settledFetches ?: mutableListOf<Pair<ActiveFetch, ModelCatalogRefreshResult>>().also {
                settledFetches = it
            }).add(fetch to result)
        }

        fun failFetch(fetch: ActiveFetch, cause: Throwable) {
            failedFetch = fetch to cause
        }

        fun cancelJob(job: Job?) {
            if (job == null) return
            if (timerToStart === job) {
                timerToStart = null
            }
            if (startedFetch?.job === job) {
                startedFetch = null
            }
            (jobsToCancel ?: mutableListOf<Job>().also { jobsToCancel = it }).add(job)
        }

        fun log(action: () -> Unit) {
            (logActions ?: mutableListOf<() -> Unit>().also { logActions = it }).add(action)
        }

        fun execute(
            scope: CoroutineScope,
            onFetchCompleted: (ActiveFetch, Throwable?) -> Unit,
        ) {
            settledFetches?.forEach { (fetch, result) ->
                fetch.completion.complete(result)
            }
            failedFetch?.let { (fetch, cause) ->
                fetch.completion.completeExceptionally(cause)
            }
            jobsToCancel?.forEach { it.cancel() }
            startedFetch?.let { fetch ->
                fetch.job?.let { job ->
                    job.invokeOnCompletion { cause -> onFetchCompleted(fetch, cause) }
                    job.start()
                }
            }
            joinExistingFetch?.let { existing ->
                if (existing !== startedFetch) {
                    existing.job?.start()
                }
            }
            timerToStart?.start()
            if (cancelScope) {
                scope.cancel()
            }
            logActions?.forEach { it() }
        }
    }

    private data class RejectionStreak(
        val statusCode: Int,
        val intervalMultiplier: Int,
        val suppressedWarnings: Long,
    )

    private fun builtInState(config: ProviderCatalogConfig) = CatalogState(
        projection = config.projectionKey(),
        models = projectProviderModels(ModelCatalogSource.BuiltIn, null, config),
    )

    private val googleClient = lazy { GoogleModelCatalogClient() }
    private val stateLock = Any()
    private var currentProviderConfig = providerConfigFlow.value
    private val stateFlow = MutableStateFlow(builtInState(currentProviderConfig))
    private val state: CatalogState get() = stateFlow.value
    private val modelsFlow = MutableStateFlow(state.models)
    private val statusFlow = MutableStateFlow(state.toStatus())

    internal val updates: StateFlow<Any> = stateFlow.asStateFlow()
    override val models: StateFlow<List<ModelInfo>> = modelsFlow.asStateFlow()
    override val status: StateFlow<ModelCatalogStatus> = statusFlow.asStateFlow()

    private var closed = false
    private var generation: Long = 0L
    private var activeFetch: ActiveFetch? = null
    private var scheduledTimer: Job? = null
    private var consecutiveTransientFailures: Int = 0
    private var rejectionStreak: RejectionStreak? = null
    private var lastRequestStartedMark: ComparableTimeMark? = null
    private var retryAfterDeadline: ComparableTimeMark? = null
    private var retryAfterWall: Instant? = null

    init {
        scope.coroutineContext[Job]?.invokeOnCompletion {
            withStateLock { closeLocked(it, cancelScope = false) }
            if (googleClient.isInitialized()) googleClient.value.close()
        }
        scope.launch {
            providerConfigFlow.collect {
                withStateLock { applyProviderConfigLocked(providerConfigFlow.value, it) }
            }
        }
    }

    private inline fun <T> withStateLock(crossinline block: (PendingEffects) -> T): T {
        val effects = PendingEffects()
        val result = synchronized(stateLock) { block(effects) }
        effects.execute(scope, ::onFetchJobCompleted)
        return result
    }

    internal suspend fun awaitInitial() {
        val initial = withStateLock { effects ->
            applyProviderConfigLocked(providerConfigFlow.value, effects)
            if (state.lastAttempt == null) activeFetch?.completion else null
        }
        initial?.await()
    }

    override suspend fun refresh(): ModelCatalogRefreshResult {
        var immediateResult: ModelCatalogRefreshResult? = null
        var waitable: CompletableDeferred<ModelCatalogRefreshResult>? = null
        withStateLock { effects ->
            if (closed || !scope.isActive) {
                closeLocked(effects, cancelScope = false)
                immediateResult = ModelCatalogRefreshResult(
                    outcome = ModelCatalogRefreshOutcome.Unavailable,
                    status = state.toStatus(),
                )
                return@withStateLock
            }
            applyProviderConfigLocked(providerConfigFlow.value, effects)
            if (closed || !scope.isActive) {
                closeLocked(effects, cancelScope = false)
                immediateResult = ModelCatalogRefreshResult(
                    outcome = ModelCatalogRefreshOutcome.Unavailable,
                    status = state.toStatus(),
                )
                return@withStateLock
            }
            val existing = activeFetch
            if (existing != null && existing.generation == generation) {
                effects.joinExistingFetch = existing
                waitable = existing.completion
                return@withStateLock
            }
            val nowMark = timeSource.markNow()
            val nowWall = wallClock()
            val retryBlock = activeRetryAfterAtLocked(nowMark, nowWall)
            val cooldownBlock = activeManualCooldownAtLocked(nowMark, nowWall)
            val blockedUntil = maxInstant(retryBlock, cooldownBlock)
            if (blockedUntil != null) {
                immediateResult = ModelCatalogRefreshResult(
                    outcome = ModelCatalogRefreshOutcome.Cooldown,
                    status = state.toStatus(),
                    retryAfterAt = blockedUntil,
                )
                return@withStateLock
            }
            val started = startFetchLocked(generation, effects)
            if (started == null) {
                immediateResult = ModelCatalogRefreshResult(
                    outcome = ModelCatalogRefreshOutcome.Unavailable,
                    status = state.toStatus(),
                )
            } else {
                waitable = started.completion
            }
        }
        return immediateResult ?: checkNotNull(waitable).await()
    }

    override fun close() {
        withStateLock { closeLocked(it, cancelScope = true) }
    }

    private fun closeLocked(effects: PendingEffects, cancelScope: Boolean) {
        if (cancelScope) {
            effects.cancelScope = true
        }
        if (closed) return
        closed = true
        effects.cancelJob(scheduledTimer)
        scheduledTimer = null
        val fetch = activeFetch
        activeFetch = null
        if (currentProviderConfig.google != null) {
            updateStateLocked(builtInState(currentProviderConfig).copy(models = emptyList()))
        } else {
            updateStateLocked(state.copy(refreshing = false, nextAutoRefreshAt = null))
        }
        if (fetch != null) {
            val retired = ModelCatalogRefreshResult(
                outcome = ModelCatalogRefreshOutcome.Unavailable,
                status = state.toStatus(),
            )
            fetch.retiredResult = retired
            effects.completeFetch(fetch, retired)
            effects.cancelJob(fetch.job)
        }
    }

    override fun resolve(model: OpenAiModelId): ModelInfo =
        state.let { snapshot ->
            if (snapshot.projection.protocol == null) snapshot.models.first { it.slug == model }
            else resolveModelInfo(snapshot.models, model)
        }

    internal fun snapshotFor(config: ProviderCatalogConfig): ProviderCatalogSnapshot {
        // A synchronous config write can precede the store's config collector.
        val current = stateFlow.value.withProjection(config)
        return ProviderCatalogSnapshot(
            providerId = config.providerId,
            models = current.models,
            status = current.toStatus(),
        )
    }

    private fun applyProviderConfigLocked(nextConfig: ProviderCatalogConfig, effects: PendingEffects) {
        if (closed || !scope.isActive) {
            closeLocked(effects, cancelScope = false)
            return
        }
        if (generation != 0L && nextConfig == currentProviderConfig) return
        val previousConfig = currentProviderConfig
        val nextTarget = nextConfig.target
        val accountChanged = generation == 0L || !previousConfig.sameConnection(nextConfig)
        val tokenChanged = !accountChanged && nextTarget != previousConfig.target

        currentProviderConfig = nextConfig

        if (accountChanged) {
            generation++
            cancelInFlightAndTimerLocked(effects)
            consecutiveTransientFailures = 0
            rejectionStreak = null
            lastRequestStartedMark = null
            retryAfterDeadline = null
            retryAfterWall = null
            updateStateLocked(builtInState(nextConfig))
            startFetchLocked(generation, effects)
            return
        }

        val projected = state.withProjection(nextConfig)
        if (projected !== state) updateStateLocked(projected)

        if (tokenChanged) {
            generation++
            cancelInFlightAndTimerLocked(effects)
            rejectionStreak = null
            val nowMark = timeSource.markNow()
            val nowWall = wallClock()
            val retryUntil = activeRetryAfterAtLocked(nowMark, nowWall)
            if (retryUntil != null) {
                val remaining = (retryAfterDeadline!! - nowMark).coerceAtLeast(Duration.ZERO)
                scheduleAutoRefreshLocked(generation, remaining, retryUntil, effects)
            } else {
                startFetchLocked(generation, effects)
            }
        }
    }

    private fun cancelInFlightAndTimerLocked(effects: PendingEffects) {
        effects.cancelJob(scheduledTimer)
        scheduledTimer = null
        val previous = activeFetch
        activeFetch = null
        if (previous != null) {
            val retired = ModelCatalogRefreshResult(
                outcome = ModelCatalogRefreshOutcome.Superseded,
                status = state.copy(refreshing = false, nextAutoRefreshAt = null).toStatus(),
            )
            previous.retiredResult = retired
            effects.completeFetch(previous, retired)
            effects.cancelJob(previous.job)
        }
    }

    private fun startFetchLocked(targetGeneration: Long, effects: PendingEffects): ActiveFetch? {
        if (closed || !scope.isActive) {
            closeLocked(effects, cancelScope = false)
            return null
        }
        val fetch = ActiveFetch(
            generation = targetGeneration,
            config = currentProviderConfig,
        )
        val startedMark = timeSource.markNow()
        val job = scope.launch(start = CoroutineStart.LAZY) {
            runFetch(fetch, startedMark)
        }
        if (job.isCancelled) {
            closeLocked(effects, cancelScope = false)
            return null
        }
        effects.cancelJob(scheduledTimer)
        scheduledTimer = null
        fetch.job = job
        activeFetch = fetch
        lastRequestStartedMark = startedMark
        updateStateLocked(state.copy(refreshing = true, nextAutoRefreshAt = null))
        effects.startedFetch = fetch
        return fetch
    }

    private fun onFetchJobCompleted(fetch: ActiveFetch, cause: Throwable?) {
        if (fetch.completion.isCompleted) return
        withStateLock { effects ->
            if (!fetch.completion.isCompleted) {
                settleUnfinishedFetchLocked(fetch, cause, effects)
            }
        }
    }

    private fun settleUnfinishedFetchLocked(
        fetch: ActiveFetch,
        cause: Throwable?,
        effects: PendingEffects,
    ) {
        if (activeFetch === fetch) {
            activeFetch = null
            if (!scope.isActive && !closed) {
                closeLocked(effects, cancelScope = false)
            } else {
                updateStateLocked(state.copy(refreshing = false))
            }
        } else if (!scope.isActive && !closed) {
            closeLocked(effects, cancelScope = false)
        }
        if (fetch.completion.isCompleted) return
        val settled = fetch.retiredResult
        when {
            settled != null -> effects.completeFetch(fetch, settled)
            cause != null && cause !is CancellationException -> effects.failFetch(fetch, cause)
            else -> effects.completeFetch(
                fetch,
                ModelCatalogRefreshResult(
                    outcome = if (closed || !scope.isActive) {
                        ModelCatalogRefreshOutcome.Unavailable
                    } else {
                        ModelCatalogRefreshOutcome.Superseded
                    },
                    status = state.toStatus(),
                ),
            )
        }
    }

    private suspend fun runFetch(fetch: ActiveFetch, startedMark: ComparableTimeMark) {
        val google = fetch.config.google
        val budget = if (google == null) refreshBudget else refreshBudget - startedMark.elapsedNow()
        val result: OpenAiModelCatalogFetchResult = withTimeoutOrNull(budget) {
            if (google == null) client.fetchModelCatalog(target = checkNotNull(fetch.config.target))
            else googleClient.value.fetch(google.apiKey, google.compatible)
        } ?: OpenAiModelCatalogFetchResult.TransportFailure(timedOut = true)

        val elapsedMs = startedMark.elapsedNow().inWholeMilliseconds
        withStateLock { effects ->
            if (closed || !scope.isActive || fetch.generation != generation || activeFetch !== fetch) {
                settleUnfinishedFetchLocked(fetch, cause = null, effects = effects)
                return@withStateLock
            }

            applyProviderConfigLocked(providerConfigFlow.value, effects)
            if (activeFetch !== fetch) return@withStateLock
            activeFetch = null
            // Only failures retain the previous raw models. Project a successful response just once.
            val baseState = if (result is OpenAiModelCatalogFetchResult.Success) state
            else state.withProjection(currentProviderConfig)
            val providerId = currentProviderConfig.providerId
            val service = if (google == null) "OpenAI" else "Google"
            val finishedMark = timeSource.markNow()
            val finishedWall = wallClock()

            val previousRejection = rejectionStreak
            val rejectedStatus = (result as? OpenAiModelCatalogFetchResult.HttpFailure)?.statusCode
                ?.takeIf { it == 401 || it == 403 || it == 404 }
            val repeatingRejection = rejectedStatus != null && rejectedStatus == previousRejection?.statusCode
            val previouslySuppressed = previousRejection?.suppressedWarnings ?: 0L
            val rejection = rejectedStatus?.let {
                RejectionStreak(
                    statusCode = it,
                    intervalMultiplier = previousRejection?.let { previous ->
                        (previous.intervalMultiplier * 2).coerceAtMost(4)
                    } ?: 1,
                    suppressedWarnings = if (repeatingRejection) previouslySuppressed + 1L else 0L,
                )
            }
            rejectionStreak = rejection
            val suppressionSummary = if (!repeatingRejection && previouslySuppressed > 0) {
                " previousRejectedStatus=${previousRejection?.statusCode} suppressedWarnings=$previouslySuppressed"
            } else {
                ""
            }

            when (result) {
                is OpenAiModelCatalogFetchResult.Success -> {
                    val normalized = if (google == null) result.response.models.normalizeReasoningPresets()
                    else result.response.models
                    val published = projectProviderModels(ModelCatalogSource.Remote, normalized, currentProviderConfig)
                    consecutiveTransientFailures = 0
                    retryAfterDeadline = null
                    retryAfterWall = null
                    val nextDelay = autoRefreshInterval
                    val nextWall = finishedWall + nextDelay
                    updateStateLocked(
                        CatalogState(
                            projection = currentProviderConfig.projectionKey(),
                            models = published,
                            source = ModelCatalogSource.Remote,
                            rawRemoteModels = normalized,
                            lastSucceededAt = finishedWall,
                            refreshing = false,
                            lastAttempt = ModelCatalogAttemptDiagnostic(
                                attemptedAt = finishedWall,
                                succeeded = true,
                            ),
                            nextAutoRefreshAt = nextWall,
                        ),
                    )
                    scheduleAutoRefreshLocked(fetch.generation, nextDelay, nextWall, effects)
                    val statusSnapshot = state.toStatus()
                    val modelCount = published.size
                    effects.log {
                        logger.info {
                            "$service model catalog refreshed: source=remote modelCount=$modelCount elapsedMs=$elapsedMs$suppressionSummary providerId=$providerId"
                        }
                    }
                    effects.completeFetch(
                        fetch,
                        ModelCatalogRefreshResult(
                            outcome = ModelCatalogRefreshOutcome.Succeeded,
                            status = statusSnapshot,
                        ),
                    )
                }

                is OpenAiModelCatalogFetchResult.HttpFailure -> {
                    val statusCode = result.statusCode
                    val transient = statusCode == 408 || statusCode == 429 || statusCode in 500..599
                    val retryAfterDuration = if (statusCode == 429) {
                        resolveRetryAfterDuration(result.retryAfter, finishedWall)
                    } else {
                        null
                    }
                    if (retryAfterDuration != null && retryAfterDuration > Duration.ZERO) {
                        val candidateMark = finishedMark + retryAfterDuration
                        val candidateWall = finishedWall + retryAfterDuration
                        if (retryAfterDeadline == null || candidateMark > retryAfterDeadline!!) {
                            retryAfterDeadline = candidateMark
                            retryAfterWall = candidateWall
                        }
                    }
                    val nextDelay = if (transient) {
                        consecutiveTransientFailures++
                        val backoff = computeTransientBackoff(consecutiveTransientFailures)
                        val retryRemaining = retryAfterDeadline
                            ?.let { (it - finishedMark).coerceAtLeast(Duration.ZERO) }
                            ?: Duration.ZERO
                        maxOf(backoff, retryRemaining)
                    } else {
                        consecutiveTransientFailures = 0
                        autoRefreshInterval * (rejection?.intervalMultiplier ?: 1)
                    }
                    val nextWall = finishedWall + nextDelay
                    updateStateLocked(
                        baseState.copy(
                            refreshing = false,
                            lastAttempt = ModelCatalogAttemptDiagnostic(
                                attemptedAt = finishedWall,
                                succeeded = false,
                                failureReason = ModelCatalogFailureReason.HttpStatus,
                                httpStatus = statusCode,
                            ),
                            nextAutoRefreshAt = nextWall,
                        ),
                    )
                    scheduleAutoRefreshLocked(fetch.generation, nextDelay, nextWall, effects)
                    val statusSnapshot = state.toStatus()
                    val retryAfterAt = activeRetryAfterAtLocked(finishedMark, finishedWall)
                    if (!repeatingRejection) {
                        effects.log {
                            logger.warn {
                                "$service model catalog refresh failed: reason=http_status status=$statusCode elapsedMs=$elapsedMs modelCount=${statusSnapshot.modelCount}$suppressionSummary providerId=$providerId"
                            }
                        }
                    }
                    effects.completeFetch(
                        fetch,
                        ModelCatalogRefreshResult(
                            outcome = ModelCatalogRefreshOutcome.Failed,
                            status = statusSnapshot,
                            retryAfterAt = retryAfterAt,
                        ),
                    )
                }

                is OpenAiModelCatalogFetchResult.TransportFailure -> {
                    consecutiveTransientFailures++
                    val nextDelay = computeTransientBackoff(consecutiveTransientFailures)
                    val nextWall = finishedWall + nextDelay
                    val reason = if (result.timedOut) {
                        ModelCatalogFailureReason.Timeout
                    } else {
                        ModelCatalogFailureReason.ConnectionFailed
                    }
                    updateStateLocked(
                        baseState.copy(
                            refreshing = false,
                            lastAttempt = ModelCatalogAttemptDiagnostic(
                                attemptedAt = finishedWall,
                                succeeded = false,
                                failureReason = reason,
                            ),
                            nextAutoRefreshAt = nextWall,
                        ),
                    )
                    scheduleAutoRefreshLocked(fetch.generation, nextDelay, nextWall, effects)
                    val statusSnapshot = state.toStatus()
                    val reasonName = if (result.timedOut) "timeout" else "connection_failed"
                    effects.log {
                        logger.warn {
                            "$service model catalog refresh failed: reason=$reasonName elapsedMs=$elapsedMs modelCount=${statusSnapshot.modelCount}$suppressionSummary providerId=$providerId"
                        }
                    }
                    effects.completeFetch(
                        fetch,
                        ModelCatalogRefreshResult(
                            outcome = ModelCatalogRefreshOutcome.Failed,
                            status = statusSnapshot,
                        ),
                    )
                }

                OpenAiModelCatalogFetchResult.DecodeFailure -> {
                    consecutiveTransientFailures = 0
                    val nextDelay = autoRefreshInterval
                    val nextWall = finishedWall + nextDelay
                    updateStateLocked(
                        baseState.copy(
                            refreshing = false,
                            lastAttempt = ModelCatalogAttemptDiagnostic(
                                attemptedAt = finishedWall,
                                succeeded = false,
                                failureReason = ModelCatalogFailureReason.DecodeFailed,
                            ),
                            nextAutoRefreshAt = nextWall,
                        ),
                    )
                    scheduleAutoRefreshLocked(fetch.generation, nextDelay, nextWall, effects)
                    val statusSnapshot = state.toStatus()
                    effects.log {
                        logger.warn {
                            "$service model catalog refresh failed: reason=decode_failed elapsedMs=$elapsedMs modelCount=${statusSnapshot.modelCount}$suppressionSummary providerId=$providerId"
                        }
                    }
                    effects.completeFetch(
                        fetch,
                        ModelCatalogRefreshResult(
                            outcome = ModelCatalogRefreshOutcome.Failed,
                            status = statusSnapshot,
                        ),
                    )
                }
            }
        }
    }

    private fun scheduleAutoRefreshLocked(
        targetGeneration: Long,
        delayDuration: Duration,
        scheduledWall: Instant,
        effects: PendingEffects,
    ) {
        effects.cancelJob(scheduledTimer)
        scheduledTimer = null
        if (closed || !scope.isActive) {
            closeLocked(effects, cancelScope = false)
            return
        }
        val timer = scope.launch(start = CoroutineStart.LAZY) {
            delay(delayDuration)
            val selfJob = coroutineContext[Job]
            withStateLock { timerEffects ->
                if (scheduledTimer !== selfJob) return@withStateLock
                scheduledTimer = null
                if (closed || !scope.isActive) {
                    closeLocked(timerEffects, cancelScope = false)
                    return@withStateLock
                }
                if (targetGeneration != generation || activeFetch != null) {
                    return@withStateLock
                }
                startFetchLocked(targetGeneration, timerEffects)
            }
        }
        if (timer.isCancelled) {
            closeLocked(effects, cancelScope = false)
            return
        }
        scheduledTimer = timer
        effects.timerToStart = timer
        if (state.refreshing || state.nextAutoRefreshAt != scheduledWall) {
            updateStateLocked(state.copy(refreshing = false, nextAutoRefreshAt = scheduledWall))
        }
    }

    private fun computeTransientBackoff(failureNumber: Int): Duration {
        val base = when (failureNumber) {
            1 -> 30.seconds
            2 -> 1.minutes
            3 -> 2.minutes
            4 -> 4.minutes
            else -> 5.minutes
        }
        val fraction = jitterFraction().coerceIn(0.0, 0.25)
        return base + (base * fraction)
    }

    private fun resolveRetryAfterDuration(retryAfter: OpenAiRetryAfter?, nowWall: Instant): Duration? = when (retryAfter) {
        null -> null
        is OpenAiRetryAfter.Delay -> retryAfter.duration.coerceAtLeast(Duration.ZERO)
        is OpenAiRetryAfter.Until -> (retryAfter.instant - nowWall).coerceAtLeast(Duration.ZERO)
    }

    private fun activeRetryAfterAtLocked(nowMark: ComparableTimeMark, nowWall: Instant): Instant? {
        val deadline = retryAfterDeadline ?: return null
        if (nowMark >= deadline) {
            retryAfterDeadline = null
            retryAfterWall = null
            return null
        }
        val remaining = deadline - nowMark
        return retryAfterWall ?: (nowWall + remaining)
    }

    private fun activeManualCooldownAtLocked(nowMark: ComparableTimeMark, nowWall: Instant): Instant? {
        val lastStarted = lastRequestStartedMark ?: return null
        val elapsed = nowMark - lastStarted
        if (elapsed >= manualRefreshCooldown) return null
        return nowWall + (manualRefreshCooldown - elapsed)
    }

    private fun updateStateLocked(next: CatalogState) {
        modelsFlow.value = next.models
        statusFlow.value = next.toStatus()
        stateFlow.value = next
    }
}

private fun maxInstant(a: Instant?, b: Instant?): Instant? = when {
    a == null -> b
    b == null -> a
    a >= b -> a
    else -> b
}

internal val DefaultRefreshBudget: Duration = 20.seconds
internal val DefaultAutoRefreshInterval: Duration = 15.minutes
internal val DefaultManualRefreshCooldown: Duration = 10.seconds

private fun projectProviderModels(
    source: ModelCatalogSource,
    rawRemote: List<ModelInfo>?,
    config: ProviderCatalogConfig,
): List<ModelInfo> {
    config.google?.let { return rawRemote ?: it.fallback }
    val protocol = checkNotNull(config.target).protocol
    // Preserve OpenAI fallback and enrichment for legacy ProviderTarget(url, token) callers only.
    val enrichWithBuiltIn = protocol == OpenAiResponsesProtocol.Unknown || protocol.enrichesCatalogWithBuiltIn
    val models = if (source == ModelCatalogSource.Remote && rawRemote != null) {
        if (!enrichWithBuiltIn && config.extraModelIds.isEmpty()) return rawRemote
        rawRemote
    } else {
        val fallbackModels = if (protocol == OpenAiResponsesProtocol.Unknown) BuiltInModelCatalog else protocol.builtInCatalog
        if (config.extraModelIds.isEmpty()) return fallbackModels
        fallbackModels
    }
    return enrichModelCatalog(models, config.extraModelIds, enrichWithBuiltIn)
}

private fun List<ModelInfo>.normalizeReasoningPresets(): List<ModelInfo> =
    map { model ->
        val normalizedPresets = model.supportedReasoningLevels.distinctBy { preset -> preset.effort }
        if (normalizedPresets.size == model.supportedReasoningLevels.size) {
            model
        } else {
            model.copy(supportedReasoningLevels = normalizedPresets)
        }
    }
