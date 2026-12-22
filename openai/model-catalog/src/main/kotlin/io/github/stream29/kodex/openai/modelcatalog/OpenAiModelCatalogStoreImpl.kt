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
import io.github.stream29.kodex.openai.ProviderTarget
import io.github.stream29.kodex.openai.enrichModelCatalog
import io.github.stream29.kodex.openai.resolveModelInfo
import io.github.stream29.kodex.openai.client.contract.OpenAiClient
import io.github.stream29.kodex.openai.client.contract.OpenAiModelCatalogFetchResult
import io.github.stream29.kodex.openai.client.contract.OpenAiRetryAfter
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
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

/**
 * In-memory single-account model metadata catalog backed by Codex `/models`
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
        val models: List<ModelInfo> = BuiltInModelCatalog,
        val source: ModelCatalogSource = ModelCatalogSource.BuiltIn,
        val rawRemoteModels: List<ModelInfo>? = null,
        val lastSucceededAt: Instant? = null,
        val refreshing: Boolean = false,
        val lastAttempt: ModelCatalogAttemptDiagnostic? = null,
        val nextAutoRefreshAt: Instant? = null,
    ) {
        fun toStatus(modelCount: Int = models.size): ModelCatalogStatus = ModelCatalogStatus(
            source = source,
            modelCount = modelCount,
            lastSucceededAt = lastSucceededAt,
            refreshing = refreshing,
            lastAttempt = lastAttempt,
            nextAutoRefreshAt = nextAutoRefreshAt,
        )
    }

    private class ActiveFetch(
        val generation: Long,
        val target: ProviderTarget,
        val completion: CompletableDeferred<ModelCatalogRefreshResult> = CompletableDeferred(),
        var job: Job? = null,
    )

    private data class RejectionStreak(
        val statusCode: Int,
        val intervalMultiplier: Int,
        val suppressedWarnings: Long,
    )

    private val mutex = Mutex()
    private var currentProviderConfig = providerConfigFlow.value
    @Volatile
    private var state = CatalogState(
        models = projectProviderModels(ModelCatalogSource.BuiltIn, null, currentProviderConfig),
    )
    private val modelsFlow = MutableStateFlow(state.models)
    private val statusFlow = MutableStateFlow(state.toStatus())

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
        scope.launch {
            providerConfigFlow.collect {
                mutex.withLock { applyProviderConfigLocked(providerConfigFlow.value) }
            }
        }
    }

    override suspend fun refresh(): ModelCatalogRefreshResult {
        val waitable = mutex.withLock {
            if (closed) {
                return ModelCatalogRefreshResult(
                    outcome = ModelCatalogRefreshOutcome.Unavailable,
                    status = state.toStatus(),
                )
            }
            applyProviderConfigLocked(providerConfigFlow.value)
            val existing = activeFetch
            if (existing != null && existing.generation == generation) {
                existing.completion
            } else {
                val nowMark = timeSource.markNow()
                val nowWall = wallClock()
                val retryBlock = activeRetryAfterAtLocked(nowMark, nowWall)
                val cooldownBlock = activeManualCooldownAtLocked(nowMark, nowWall)
                val blockedUntil = maxInstant(retryBlock, cooldownBlock)
                if (blockedUntil != null) {
                    return ModelCatalogRefreshResult(
                        outcome = ModelCatalogRefreshOutcome.Cooldown,
                        status = state.toStatus(),
                        retryAfterAt = blockedUntil,
                    )
                }
                startFetchLocked(generation).completion
            }
        }
        return waitable.await()
    }

    override fun close() {
        val pending = if (mutex.tryLock()) {
            try {
                closeLocked()
            } finally {
                mutex.unlock()
            }
        } else {
            closed = true
            null
        }
        pending?.let { fetch ->
            fetch.job?.cancel()
            fetch.completion.complete(
                ModelCatalogRefreshResult(
                    outcome = ModelCatalogRefreshOutcome.Unavailable,
                    status = statusFlow.value.copy(refreshing = false, nextAutoRefreshAt = null),
                ),
            )
        }
        scope.cancel()
    }

    private fun closeLocked(): ActiveFetch? {
        if (closed) return null
        closed = true
        scheduledTimer?.cancel()
        scheduledTimer = null
        val fetch = activeFetch
        activeFetch = null
        updateStateLocked(state.copy(refreshing = false, nextAutoRefreshAt = null))
        return fetch
    }

    override fun resolve(model: OpenAiModelId): ModelInfo =
        resolveModelInfo(modelsFlow.value, model)

    internal fun snapshotFor(config: ProviderCatalogConfig): ProviderCatalogSnapshot {
        val current = state
        val projected = projectProviderModels(current.source, current.rawRemoteModels, config)
        return ProviderCatalogSnapshot(
            providerId = config.providerId,
            models = projected,
            status = current.toStatus(modelCount = projected.size),
        )
    }

    private fun applyProviderConfigLocked(nextConfig: ProviderCatalogConfig) {
        if (closed) return
        if (generation != 0L && nextConfig == currentProviderConfig) return
        val previousConfig = currentProviderConfig
        val nextTarget = nextConfig.target
        val accountChanged = generation == 0L || !previousConfig.sameConnection(nextConfig)
        val tokenChanged = !accountChanged && nextTarget != previousConfig.target
        val projectionChanged = nextConfig.extraModelIds != previousConfig.extraModelIds ||
            nextConfig.enrichWithBuiltIn != previousConfig.enrichWithBuiltIn ||
            nextConfig.fallbackModels != previousConfig.fallbackModels

        currentProviderConfig = nextConfig

        if (accountChanged) {
            generation++
            cancelInFlightAndTimerLocked()
            consecutiveTransientFailures = 0
            rejectionStreak = null
            lastRequestStartedMark = null
            retryAfterDeadline = null
            retryAfterWall = null
            updateStateLocked(
                CatalogState(
                    models = projectProviderModels(
                        source = ModelCatalogSource.BuiltIn,
                        rawRemote = null,
                        config = nextConfig,
                    ),
                    source = ModelCatalogSource.BuiltIn,
                    rawRemoteModels = null,
                    lastSucceededAt = null,
                    refreshing = false,
                    lastAttempt = null,
                    nextAutoRefreshAt = null,
                ),
            )
            startFetchLocked(generation)
            return
        }

        if (projectionChanged) {
            updateStateLocked(
                state.copy(
                    models = projectProviderModels(
                        source = state.source,
                        rawRemote = state.rawRemoteModels,
                        config = nextConfig,
                    ),
                ),
            )
        }

        if (tokenChanged) {
            generation++
            cancelInFlightAndTimerLocked()
            rejectionStreak = null
            val nowMark = timeSource.markNow()
            val nowWall = wallClock()
            val retryUntil = activeRetryAfterAtLocked(nowMark, nowWall)
            if (retryUntil != null) {
                val remaining = (retryAfterDeadline!! - nowMark).coerceAtLeast(Duration.ZERO)
                scheduleAutoRefreshLocked(generation, remaining, retryUntil)
            } else {
                startFetchLocked(generation)
            }
        }
    }

    private fun cancelInFlightAndTimerLocked() {
        scheduledTimer?.cancel()
        scheduledTimer = null
        val previous = activeFetch
        activeFetch = null
        if (previous != null) {
            previous.job?.cancel()
            previous.completion.complete(
                ModelCatalogRefreshResult(
                    outcome = ModelCatalogRefreshOutcome.Superseded,
                    status = state.copy(refreshing = false, nextAutoRefreshAt = null).toStatus(),
                ),
            )
        }
    }

    private fun startFetchLocked(targetGeneration: Long): ActiveFetch {
        scheduledTimer?.cancel()
        scheduledTimer = null
        val fetch = ActiveFetch(
            generation = targetGeneration,
            target = currentProviderConfig.target,
        )
        activeFetch = fetch
        val startedMark = timeSource.markNow()
        lastRequestStartedMark = startedMark
        updateStateLocked(state.copy(refreshing = true, nextAutoRefreshAt = null))
        fetch.job = scope.launch {
            runFetch(fetch, startedMark)
        }
        return fetch
    }

    private suspend fun runFetch(fetch: ActiveFetch, startedMark: ComparableTimeMark) {
        val result: OpenAiModelCatalogFetchResult = try {
            withTimeoutOrNull(refreshBudget) {
                client.fetchModelCatalog(target = fetch.target)
            } ?: OpenAiModelCatalogFetchResult.TransportFailure(timedOut = true)
        } catch (cancelled: CancellationException) {
            withContext(NonCancellable) {
                mutex.withLock {
                    if (activeFetch === fetch) {
                        activeFetch = null
                        updateStateLocked(state.copy(refreshing = false))
                    }
                    if (!fetch.completion.isCompleted) {
                        val outcome = if (closed) {
                            ModelCatalogRefreshOutcome.Unavailable
                        } else {
                            ModelCatalogRefreshOutcome.Superseded
                        }
                        fetch.completion.complete(ModelCatalogRefreshResult(outcome, state.toStatus()))
                    }
                }
            }
            throw cancelled
        }

        val elapsedMs = startedMark.elapsedNow().inWholeMilliseconds
        mutex.withLock {
            if (closed || fetch.generation != generation || activeFetch !== fetch) {
                if (activeFetch === fetch) {
                    activeFetch = null
                    updateStateLocked(state.copy(refreshing = false))
                }
                if (!fetch.completion.isCompleted) {
                    val outcome = if (closed) {
                        ModelCatalogRefreshOutcome.Unavailable
                    } else {
                        ModelCatalogRefreshOutcome.Superseded
                    }
                    fetch.completion.complete(ModelCatalogRefreshResult(outcome, state.toStatus()))
                }
                return
            }

            activeFetch = null
            val latestConfig = providerConfigFlow.value
            val baseState = if (
                latestConfig != currentProviderConfig &&
                latestConfig.sameConnection(currentProviderConfig) &&
                latestConfig.target == currentProviderConfig.target
            ) {
                currentProviderConfig = latestConfig
                state.copy(
                    models = projectProviderModels(
                        source = state.source,
                        rawRemote = state.rawRemoteModels,
                        config = latestConfig,
                    ),
                )
            } else {
                state
            }
            val providerId = currentProviderConfig.providerId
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
                    val normalized = result.response.models.normalizeReasoningPresets()
                    val published = projectProviderModels(ModelCatalogSource.Remote, normalized, currentProviderConfig)
                    consecutiveTransientFailures = 0
                    retryAfterDeadline = null
                    retryAfterWall = null
                    val nextDelay = autoRefreshInterval
                    val nextWall = finishedWall + nextDelay
                    updateStateLocked(
                        CatalogState(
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
                    scheduleAutoRefreshLocked(fetch.generation, nextDelay, nextWall)
                    logger.info {
                        "OpenAI model catalog refreshed: source=remote modelCount=${published.size} elapsedMs=$elapsedMs$suppressionSummary providerId=$providerId"
                    }
                    fetch.completion.complete(
                        ModelCatalogRefreshResult(
                            outcome = ModelCatalogRefreshOutcome.Succeeded,
                            status = state.toStatus(),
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
                    scheduleAutoRefreshLocked(fetch.generation, nextDelay, nextWall)
                    if (!repeatingRejection) {
                        logger.warn {
                            "OpenAI model catalog refresh failed: reason=http_status status=$statusCode elapsedMs=$elapsedMs modelCount=${state.models.size}$suppressionSummary providerId=$providerId"
                        }
                    }
                    fetch.completion.complete(
                        ModelCatalogRefreshResult(
                            outcome = ModelCatalogRefreshOutcome.Failed,
                            status = state.toStatus(),
                            retryAfterAt = activeRetryAfterAtLocked(finishedMark, finishedWall),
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
                    scheduleAutoRefreshLocked(fetch.generation, nextDelay, nextWall)
                    logger.warn {
                        "OpenAI model catalog refresh failed: reason=${if (result.timedOut) "timeout" else "connection_failed"} elapsedMs=$elapsedMs modelCount=${state.models.size}$suppressionSummary providerId=$providerId"
                    }
                    fetch.completion.complete(
                        ModelCatalogRefreshResult(
                            outcome = ModelCatalogRefreshOutcome.Failed,
                            status = state.toStatus(),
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
                    scheduleAutoRefreshLocked(fetch.generation, nextDelay, nextWall)
                    logger.warn {
                        "OpenAI model catalog refresh failed: reason=decode_failed elapsedMs=$elapsedMs modelCount=${state.models.size}$suppressionSummary providerId=$providerId"
                    }
                    fetch.completion.complete(
                        ModelCatalogRefreshResult(
                            outcome = ModelCatalogRefreshOutcome.Failed,
                            status = state.toStatus(),
                        ),
                    )
                }
            }
        }
    }

    private fun scheduleAutoRefreshLocked(targetGeneration: Long, delayDuration: Duration, scheduledWall: Instant) {
        scheduledTimer?.cancel()
        if (closed) {
            scheduledTimer = null
            updateStateLocked(state.copy(nextAutoRefreshAt = null))
            return
        }
        if (state.nextAutoRefreshAt != scheduledWall) {
            updateStateLocked(state.copy(nextAutoRefreshAt = scheduledWall))
        }
        scheduledTimer = scope.launch {
            delay(delayDuration)
            mutex.withLock {
                if (closed || targetGeneration != generation || activeFetch != null) {
                    return@withLock
                }
                startFetchLocked(targetGeneration)
            }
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
        state = next
        modelsFlow.value = next.models
        statusFlow.value = next.toStatus()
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
): List<ModelInfo> = when {
    source == ModelCatalogSource.Remote && rawRemote != null -> {
        if (config.enrichWithBuiltIn || config.extraModelIds.isNotEmpty()) {
            enrichModelCatalog(
                models = rawRemote,
                extraModelIds = config.extraModelIds,
                enrichWithBuiltIn = config.enrichWithBuiltIn,
            )
        } else {
            rawRemote
        }
    }

    else -> {
        if (config.extraModelIds.isNotEmpty()) {
            enrichModelCatalog(
                models = config.fallbackModels,
                extraModelIds = config.extraModelIds,
                enrichWithBuiltIn = config.enrichWithBuiltIn,
            )
        } else {
            config.fallbackModels
        }
    }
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
