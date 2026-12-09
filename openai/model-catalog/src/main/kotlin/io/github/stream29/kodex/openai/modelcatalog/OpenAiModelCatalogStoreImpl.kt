package io.github.stream29.kodex.openai.modelcatalog

import io.github.oshai.kotlinlogging.KotlinLogging
import io.github.stream29.kodex.openai.CustomModelSpec
import io.github.stream29.kodex.openai.DefaultEffectiveContextWindowPercent
import io.github.stream29.kodex.openai.ModelCatalogAttemptDiagnostic
import io.github.stream29.kodex.openai.ModelCatalogFailureReason
import io.github.stream29.kodex.openai.ModelCatalogRefreshOutcome
import io.github.stream29.kodex.openai.ModelCatalogRefreshResult
import io.github.stream29.kodex.openai.ModelCatalogSource
import io.github.stream29.kodex.openai.ModelCatalogStatus
import io.github.stream29.kodex.openai.ModelInfo
import io.github.stream29.kodex.openai.OpenAiAuthState
import io.github.stream29.kodex.openai.OpenAiModelId
import io.github.stream29.kodex.openai.ProviderTarget
import io.github.stream29.kodex.openai.client.contract.OpenAiAuthStore
import io.github.stream29.kodex.openai.client.contract.OpenAiClient
import io.github.stream29.kodex.openai.client.contract.OpenAiModelCatalogFetchResult
import io.github.stream29.kodex.openai.client.contract.OpenAiRetryAfter
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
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
    private val authStore: OpenAiAuthStore? = null,
    private val providerConfigFlow: StateFlow<ProviderCatalogConfig>? = null,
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
        val lastSucceededAt: Instant? = null,
        val refreshing: Boolean = false,
        val lastAttempt: ModelCatalogAttemptDiagnostic? = null,
        val nextAutoRefreshAt: Instant? = null,
    ) {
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
        val target: ProviderTarget?,
        val completion: CompletableDeferred<ModelCatalogRefreshResult> = CompletableDeferred(),
        var job: Job? = null,
    )

    private val mutex = Mutex()
    private var currentProviderConfig: ProviderCatalogConfig? = providerConfigFlow?.value
    private var rawRemoteModels: List<ModelInfo>? = null
    private var state = CatalogState(
        models = providerConfigFlow?.value?.let { config ->
            projectProviderModels(
                source = ModelCatalogSource.BuiltIn,
                rawRemote = null,
                config = config,
            )
        } ?: BuiltInModelCatalog,
    )
    private val modelsFlow = MutableStateFlow(state.models)
    private val statusFlow = MutableStateFlow(state.toStatus())

    override val models: StateFlow<List<ModelInfo>> = modelsFlow.asStateFlow()
    override val status: StateFlow<ModelCatalogStatus> = statusFlow.asStateFlow()

    private var closed = false
    private var authInitialized = false
    private var currentAuth: OpenAiAuthState? = null
    private var currentAccountKey: String? = null
    private var generation: Long = 0L
    private var activeFetch: ActiveFetch? = null
    private var scheduledTimer: Job? = null
    private var consecutiveTransientFailures: Int = 0
    private var lastRequestStartedMark: ComparableTimeMark? = null
    private var retryAfterDeadline: ComparableTimeMark? = null
    private var retryAfterWall: Instant? = null

    init {
        when {
            providerConfigFlow != null -> {
                scope.launch {
                    providerConfigFlow.collect { nextConfig ->
                        mutex.withLock {
                            applyProviderConfigLocked(nextConfig)
                        }
                    }
                }
            }

            authStore == null -> {
                scope.launch {
                    mutex.withLock {
                        if (!closed) {
                            authInitialized = true
                            generation = 1L
                            startFetchLocked(generation)
                        }
                    }
                }
            }

            else -> {
                scope.launch {
                    authStore.state.collect { nextAuth ->
                        mutex.withLock {
                            applyAuthStateLocked(nextAuth)
                        }
                    }
                }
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
            when {
                providerConfigFlow != null -> applyProviderConfigLocked(providerConfigFlow.value)
                authStore != null -> applyAuthStateLocked(authStore.state.value)
                !authInitialized -> {
                    authInitialized = true
                    generation = 1L
                }
            }
            if (!isAuthenticatedLocked()) {
                return ModelCatalogRefreshResult(
                    outcome = ModelCatalogRefreshOutcome.Unavailable,
                    status = state.toStatus(),
                )
            }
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

    private fun isAuthenticatedLocked(): Boolean = when {
        providerConfigFlow != null -> currentProviderConfig?.target != null
        else -> authStore == null || currentAuth is OpenAiAuthState.Authenticated
    }

    private fun applyProviderConfigLocked(nextConfig: ProviderCatalogConfig) {
        if (closed) return
        if (authInitialized && nextConfig == currentProviderConfig) return
        val previousConfig = currentProviderConfig
        val nextTarget = nextConfig.target
        val nextKey = nextTarget.providerTargetAccountKey()
        val accountChanged = !authInitialized || nextKey != currentAccountKey
        val tokenChanged = !accountChanged && nextTarget != previousConfig?.target
        val projectionChanged = previousConfig == null ||
            nextConfig.customModels != previousConfig.customModels ||
            nextConfig.enrichWithBuiltIn != previousConfig.enrichWithBuiltIn ||
            nextConfig.fallbackModels != previousConfig.fallbackModels

        authInitialized = true
        currentProviderConfig = nextConfig

        if (accountChanged) {
            currentAccountKey = nextKey
            rawRemoteModels = null
            generation++
            cancelInFlightAndTimerLocked(ModelCatalogRefreshOutcome.Superseded)
            consecutiveTransientFailures = 0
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
                    lastSucceededAt = null,
                    refreshing = false,
                    lastAttempt = null,
                    nextAutoRefreshAt = null,
                ),
            )
            if (nextTarget != null) {
                startFetchLocked(generation)
            }
            return
        }

        if (projectionChanged) {
            updateStateLocked(
                state.copy(
                    models = projectProviderModels(
                        source = state.source,
                        rawRemote = rawRemoteModels,
                        config = nextConfig,
                    ),
                ),
            )
        }

        if (tokenChanged && nextTarget != null) {
            generation++
            cancelInFlightAndTimerLocked(ModelCatalogRefreshOutcome.Superseded)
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

    private fun applyAuthStateLocked(nextAuth: OpenAiAuthState) {
        if (closed) return
        if (authInitialized && nextAuth == currentAuth) return
        val nextKey = nextAuth.accountKey()
        val accountChanged = !authInitialized || nextKey != currentAccountKey
        authInitialized = true
        currentAuth = nextAuth

        if (accountChanged) {
            currentAccountKey = nextKey
            generation++
            cancelInFlightAndTimerLocked(ModelCatalogRefreshOutcome.Superseded)
            consecutiveTransientFailures = 0
            lastRequestStartedMark = null
            retryAfterDeadline = null
            retryAfterWall = null
            updateStateLocked(
                CatalogState(
                    models = BuiltInModelCatalog,
                    source = ModelCatalogSource.BuiltIn,
                    lastSucceededAt = null,
                    refreshing = false,
                    lastAttempt = null,
                    nextAutoRefreshAt = null,
                ),
            )
            if (nextAuth is OpenAiAuthState.Authenticated) {
                startFetchLocked(generation)
            }
            return
        }

        // Same account, updated credentials (e.g., token renewal): retain snapshot and Retry-After.
        if (nextAuth is OpenAiAuthState.Authenticated) {
            generation++
            cancelInFlightAndTimerLocked(ModelCatalogRefreshOutcome.Superseded)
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

    private fun cancelInFlightAndTimerLocked(outcome: ModelCatalogRefreshOutcome) {
        scheduledTimer?.cancel()
        scheduledTimer = null
        val previous = activeFetch
        activeFetch = null
        if (previous != null) {
            previous.job?.cancel()
            previous.completion.complete(
                ModelCatalogRefreshResult(
                    outcome = outcome,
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
            target = currentProviderConfig?.target,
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
            val finishedMark = timeSource.markNow()
            val finishedWall = wallClock()

            when (result) {
                is OpenAiModelCatalogFetchResult.Success -> {
                    val normalized = result.response.models.normalizeReasoningPresets()
                    rawRemoteModels = normalized
                    val published = currentProviderConfig?.let { config ->
                        projectProviderModels(
                            source = ModelCatalogSource.Remote,
                            rawRemote = normalized,
                            config = config,
                        )
                    } ?: normalized
                    consecutiveTransientFailures = 0
                    retryAfterDeadline = null
                    retryAfterWall = null
                    val nextDelay = autoRefreshInterval
                    val nextWall = finishedWall + nextDelay
                    updateStateLocked(
                        CatalogState(
                            models = published,
                            source = ModelCatalogSource.Remote,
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
                        "OpenAI model catalog refreshed: source=remote modelCount=${published.size} elapsedMs=$elapsedMs"
                    }
                    fetch.completion.complete(
                        ModelCatalogRefreshResult(
                            outcome = ModelCatalogRefreshOutcome.Succeeded,
                            status = state.toStatus(),
                        ),
                    )
                }

                OpenAiModelCatalogFetchResult.AuthUnavailable -> {
                    val nextDelay = if (isAuthenticatedLocked()) autoRefreshInterval else null
                    val nextWall = nextDelay?.let { finishedWall + it }
                    updateStateLocked(
                        state.copy(
                            refreshing = false,
                            lastAttempt = ModelCatalogAttemptDiagnostic(
                                attemptedAt = finishedWall,
                                succeeded = false,
                                failureReason = ModelCatalogFailureReason.AuthUnavailable,
                            ),
                            nextAutoRefreshAt = nextWall,
                        ),
                    )
                    if (nextDelay != null && nextWall != null) {
                        scheduleAutoRefreshLocked(fetch.generation, nextDelay, nextWall)
                    }
                    logger.warn {
                        "OpenAI model catalog refresh unavailable: reason=auth_unavailable elapsedMs=$elapsedMs modelCount=${state.models.size}"
                    }
                    fetch.completion.complete(
                        ModelCatalogRefreshResult(
                            outcome = ModelCatalogRefreshOutcome.Unavailable,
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
                        autoRefreshInterval
                    }
                    val nextWall = finishedWall + nextDelay
                    updateStateLocked(
                        state.copy(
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
                    logger.warn {
                        "OpenAI model catalog refresh failed: reason=http_status status=$statusCode elapsedMs=$elapsedMs modelCount=${state.models.size}"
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
                        state.copy(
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
                        "OpenAI model catalog refresh failed: reason=${if (result.timedOut) "timeout" else "connection_failed"} elapsedMs=$elapsedMs modelCount=${state.models.size}"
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
                        state.copy(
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
                        "OpenAI model catalog refresh failed: reason=decode_failed elapsedMs=$elapsedMs modelCount=${state.models.size}"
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
        if (closed || !isAuthenticatedLocked()) {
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
                if (closed || targetGeneration != generation || activeFetch != null || !isAuthenticatedLocked()) {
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

/**
 * Creates a live catalog whose background refresh work is owned by this scope.
 *
 * Supply the client's [authStore] to refresh on authentication changes and
 * discard remote metadata belonging to a previous account. Omitting it retains
 * the fixed-client, startup-and-periodic refresh behavior.
 *
 * @param authStore Nullable for a fixed client; `null` disables authentication
 * observation, not authentication within the client itself.
 */
public fun CoroutineScope.ownedOpenAiModelCatalog(
    client: OpenAiClient,
    authStore: OpenAiAuthStore? = null,
): OpenAiModelCatalogStore =
    OpenAiModelCatalogStoreImpl(
        client = client,
        authStore = authStore,
        scope = CoroutineScope(coroutineContext + SupervisorJob(coroutineContext[Job])),
    )

internal fun CoroutineScope.ownedOpenAiModelCatalogForTest(
    client: OpenAiClient,
    authStore: OpenAiAuthStore? = null,
    wallClock: () -> Instant = { Clock.System.now() },
    timeSource: TimeSource.WithComparableMarks = TimeSource.Monotonic,
    jitterFraction: () -> Double = { 0.0 },
    refreshBudget: Duration = DefaultRefreshBudget,
    autoRefreshInterval: Duration = DefaultAutoRefreshInterval,
    manualRefreshCooldown: Duration = DefaultManualRefreshCooldown,
): OpenAiModelCatalogStore =
    OpenAiModelCatalogStoreImpl(
        client = client,
        authStore = authStore,
        scope = CoroutineScope(coroutineContext + SupervisorJob(coroutineContext[Job])),
        wallClock = wallClock,
        timeSource = timeSource,
        jitterFraction = jitterFraction,
        refreshBudget = refreshBudget,
        autoRefreshInterval = autoRefreshInterval,
        manualRefreshCooldown = manualRefreshCooldown,
    )

/**
 * Resolves [model] against [models] using the longest matching slug prefix.
 * If no direct match exists, a single provider namespace segment may be
 * stripped before matching. The result retains the requested slug, even when
 * a more general entry supplied its metadata. An unknown slug receives
 * conservative 272k fallback metadata.
 */
public fun resolveModelInfo(
    models: List<ModelInfo>,
    model: OpenAiModelId,
): ModelInfo {
    val requestedSlug = model.value
    val matchingModel = models.longestPrefixMatch(requestedSlug)
        ?: requestedSlug.singleNamespaceSuffix()?.let(models::longestPrefixMatch)
    return matchingModel?.copy(slug = model) ?: fallbackModelInfo(model)
}

/**
 * Enriches [models] with built-in reference metadata and user-configured [customModels].
 *
 * For any model in [models] missing `contextWindow`, `supportedReasoningLevels`,
 * or `defaultReasoningLevel`, overlays those missing fields from [BuiltInModelCatalog]
 * (matching by exact slug, longest prefix, or single-namespace suffix) without
 * injecting account-specific `serviceTiers`. Then merges [customModels], adding
 * custom entries not already present and overriding `contextWindow` or
 * `effectiveContextWindowPercent` whenever explicitly specified.
 */
public fun enrichModelCatalogWithBuiltInAndCustom(
    models: List<ModelInfo>,
    customModels: List<CustomModelSpec> = emptyList(),
): List<ModelInfo> {
    val merged = linkedMapOf<OpenAiModelId, ModelInfo>()
    for (model in models) {
        if (model.slug !in merged) {
            merged[model.slug] = model.overlayBuiltInMetadata()
        }
    }
    for (spec in customModels) {
        val slug = OpenAiModelId(spec.id)
        val existing = merged[slug]
        if (existing != null) {
            merged[slug] = existing.copy(
                contextWindow = spec.contextWindowTokens ?: existing.contextWindow,
                effectiveContextWindowPercent = spec.effectiveContextWindowPercent
                    ?: existing.effectiveContextWindowPercent,
            )
        } else {
            val base = ModelInfo(
                slug = slug,
                displayName = spec.id,
            ).overlayBuiltInMetadata()
            merged[slug] = base.copy(
                contextWindow = spec.contextWindowTokens ?: base.contextWindow,
                effectiveContextWindowPercent = spec.effectiveContextWindowPercent
                    ?: base.effectiveContextWindowPercent,
            )
        }
    }
    return merged.values.toList()
}

private fun projectProviderModels(
    source: ModelCatalogSource,
    rawRemote: List<ModelInfo>?,
    config: ProviderCatalogConfig,
): List<ModelInfo> = when {
    source == ModelCatalogSource.Remote && rawRemote != null -> {
        if (config.enrichWithBuiltIn || config.customModels.isNotEmpty()) {
            enrichModelCatalogWithBuiltInAndCustom(rawRemote, config.customModels)
        } else {
            rawRemote
        }
    }

    else -> {
        if (config.customModels.isNotEmpty()) {
            enrichModelCatalogWithBuiltInAndCustom(config.fallbackModels, config.customModels)
        } else {
            config.fallbackModels
        }
    }
}

private fun ModelInfo.overlayBuiltInMetadata(): ModelInfo {
    val builtIn = BuiltInModelCatalog.longestPrefixMatch(slug.value)
        ?: slug.value.singleNamespaceSuffix()?.let(BuiltInModelCatalog::longestPrefixMatch)
        ?: return this
    val resolvedContextWindow = contextWindow ?: builtIn.contextWindow
    val resolvedMaxContextWindow = maxContextWindow ?: if (contextWindow == null) builtIn.maxContextWindow else null
    val resolvedDefaultReasoning = defaultReasoningLevel ?: builtIn.defaultReasoningLevel
    val resolvedSupportedReasoning = supportedReasoningLevels.ifEmpty { builtIn.supportedReasoningLevels }
    if (
        resolvedContextWindow == contextWindow &&
        resolvedMaxContextWindow == maxContextWindow &&
        resolvedDefaultReasoning == defaultReasoningLevel &&
        resolvedSupportedReasoning == supportedReasoningLevels
    ) {
        return this
    }
    return copy(
        contextWindow = resolvedContextWindow,
        maxContextWindow = resolvedMaxContextWindow,
        defaultReasoningLevel = resolvedDefaultReasoning,
        supportedReasoningLevels = resolvedSupportedReasoning,
    )
}

private fun ProviderTarget?.providerTargetAccountKey(): String? =
    this?.let { "${it.baseUrl.trimEnd('/')}|${it.chatGptAccountId?.takeIf(String::isNotBlank).orEmpty()}" }

private fun OpenAiAuthState?.accountKey(): String? =
    (this as? OpenAiAuthState.Authenticated)?.credentials?.let {
        it.accountId?.takeIf(String::isNotBlank)
            ?: it.email?.takeIf(String::isNotBlank)
            ?: it.accessToken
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

private fun List<ModelInfo>.longestPrefixMatch(requestedSlug: String): ModelInfo? =
    asSequence()
        .filter { candidate -> requestedSlug.startsWith(candidate.slug.value) }
        .maxByOrNull { candidate -> candidate.slug.value.length }

private fun String.singleNamespaceSuffix(): String? {
    val slashIndex = indexOf('/')
    if (slashIndex <= 0 || slashIndex == lastIndex || indexOf('/', slashIndex + 1) >= 0) {
        return null
    }
    val namespace = substring(0, slashIndex)
    if (namespace.any { character -> !character.isAsciiProviderNamespaceCharacter() }) {
        return null
    }
    return substring(slashIndex + 1)
}

private fun Char.isAsciiProviderNamespaceCharacter(): Boolean =
    isAsciiLetterOrDigit() || this == '_' || this == '-'

private fun Char.isAsciiLetterOrDigit(): Boolean =
    this in 'a'..'z' || this in 'A'..'Z' || this in '0'..'9'

private fun fallbackModelInfo(model: OpenAiModelId): ModelInfo =
    ModelInfo(
        slug = model,
        displayName = model.value,
        contextWindow = FallbackContextWindow,
        maxContextWindow = FallbackContextWindow,
        effectiveContextWindowPercent = DefaultEffectiveContextWindowPercent,
    )

private const val FallbackContextWindow: Long = 272_000L
