package io.github.stream29.kodex.openai.modelcatalog

import io.github.oshai.kotlinlogging.KotlinLogging
import io.github.stream29.kodex.openai.ExtraModelMetadata
import io.github.stream29.kodex.openai.ModelCatalogAttemptDiagnostic
import io.github.stream29.kodex.openai.ModelCatalogFailureReason
import io.github.stream29.kodex.openai.ModelCatalogRefreshOutcome
import io.github.stream29.kodex.openai.ModelCatalogRefreshResult
import io.github.stream29.kodex.openai.ModelCatalogSource
import io.github.stream29.kodex.openai.ModelCatalogStatus
import io.github.stream29.kodex.openai.ModelInfo
import io.github.stream29.kodex.openai.OpenAiModelId
import io.github.stream29.kodex.openai.OpenAiResponsesProtocol
import io.github.stream29.kodex.openai.canEnrichReasoningEfforts
import io.github.stream29.kodex.openai.client.GoogleModelCatalogClient
import io.github.stream29.kodex.openai.client.GoogleModelCatalogFetchResult
import io.github.stream29.kodex.openai.client.ModelsDevCatalogClient
import io.github.stream29.kodex.openai.client.ModelsDevReadSnapshot
import io.github.stream29.kodex.openai.client.ModelsDevReadTrace
import io.github.stream29.kodex.openai.client.classifyModelsDevException
import io.github.stream29.kodex.openai.client.contract.OpenAiClient
import io.github.stream29.kodex.openai.client.contract.OpenAiModelCatalogFetchResult
import io.github.stream29.kodex.openai.client.contract.OpenAiRetryAfter
import io.github.stream29.kodex.openai.exactCatalogModelOrNull
import io.github.stream29.kodex.openai.projectCatalogModel
import io.github.stream29.kodex.openai.resolvedContextWindow
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import java.util.concurrent.atomic.AtomicLong
import kotlin.random.Random
import kotlin.time.Clock
import kotlin.time.ComparableTimeMark
import kotlin.time.Duration
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant
import kotlin.time.TimeSource

private val logger = KotlinLogging.logger {}
private val storeSequence = AtomicLong()
private enum class FetchTrigger { Search, Manual, Initial, Reschedule, Timer }
private enum class FirstWaitEntry(val wireValue: String) {
    AwaitInitial("awaitInitial"),
    Search("search"),
    Manual("manual"),
}
private enum class ReferenceFetchResult(val wireValue: String) {
    Skip("skip"),
    NoBudget("noBudget"),
    LateSkip("lateSkip"),
    Exception("exception"),
    Timeout("timeout"),
}

/** Process-local diagnostic identity, not a provider ID or a request counter. */
public val OpenAiModelCatalogStore.storeSeq: Long?
    get() = (this as? OpenAiModelCatalogStoreImpl)?.storeSeq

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
    sharedReference: Lazy<ModelsDevCatalogClient>? = null,
) : OpenAiModelCatalogStore {
    internal val storeSeq: Long = storeSequence.incrementAndGet()

    private data class CatalogState(
        val autoRefresh: Boolean,
        val refreshing: Boolean = false,
        val source: ModelCatalogSource = ModelCatalogSource.BuiltIn,
        val lastSucceededAt: Instant? = null,
        val lastAttempt: ModelCatalogAttemptDiagnostic? = null,
        val nextAutoRefreshAt: Instant? = null,
        val protocol: OpenAiResponsesProtocol?,
        val models: List<ModelInfo> = emptyList(),
        val raw: OpenAiModelCatalogFetchResult.Success? = null,
        val thinkingDisabledIds: Set<OpenAiModelId> = emptySet(),
        val remoteMetadata: Map<OpenAiModelId, ExtraModelMetadata> = emptyMap(),
        val effectiveExtras: List<OpenAiModelId>? = null,
        val extraOnlineMetadata: Map<OpenAiModelId, ExtraModelMetadata> = emptyMap(),
        val extraMetadata: Map<OpenAiModelId, ExtraModelMetadata> = emptyMap(),
    ) {
        fun toStatus(): ModelCatalogStatus = ModelCatalogStatus(
            source = source,
            modelCount = raw?.response?.models.orEmpty().size,
            lastSucceededAt = lastSucceededAt,
            refreshing = refreshing,
            lastAttempt = lastAttempt,
            nextAutoRefreshAt = nextAutoRefreshAt,
        )

        fun failureCacheFields(closed: Boolean): String =
            if (closed) "cacheSource=closed effectiveExtraCount=na"
            else "cacheSource=${source.name} effectiveExtraCount=${effectiveExtras?.size ?: "na"}"
    }

    private class ActiveFetch(
        val generation: Long,
        val config: ProviderCatalogConfig,
        val startedMark: ComparableTimeMark,
        val first: Boolean,
        val completion: CompletableDeferred<ModelCatalogRefreshResult> = CompletableDeferred(),
        var job: Job? = null,
        var retiredResult: ModelCatalogRefreshResult? = null,
        var incoming: OpenAiModelCatalogFetchResult.Success? = null,
        var incomingThinkingDisabled: Set<OpenAiModelId> = emptySet(),
        var referenceIds: Set<OpenAiModelId>? = null,
        var refAtMs: Long? = null,
        var refResult: ReferenceFetchResult? = null,
        var refException: String? = null,
        var referenceTrace: ModelsDevReadTrace? = null,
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

    private fun emptyInitialState(config: ProviderCatalogConfig) = CatalogState(
        autoRefresh = config.autoRefresh,
        protocol = config.target?.protocol,
        effectiveExtras = config.extraModelIds.takeIf { config.autoRefresh },
    )

    private val googleClient = lazy { GoogleModelCatalogClient() }
    private val referenceClient = sharedReference ?: lazy { ModelsDevCatalogClient() }
    private val stateLock = Any()
    private var currentProviderConfig = providerConfigFlow.value
    private val stateFlow = MutableStateFlow(emptyInitialState(currentProviderConfig))
    private val state: CatalogState get() = stateFlow.value
    private val modelsFlow = MutableStateFlow(state.models)
    private val statusFlow = MutableStateFlow(state.toStatus())
    @Volatile
    private var firstRemoteCatalogSnapshot: List<ModelInfo>? = null

    internal val updates: StateFlow<Any> = stateFlow.asStateFlow()
    override val models: StateFlow<List<ModelInfo>> = modelsFlow.asStateFlow()
    override val status: StateFlow<ModelCatalogStatus> = statusFlow.asStateFlow()

    internal fun firstRemoteCatalogIfCompleted(): List<ModelInfo>? = firstRemoteCatalogSnapshot

    private var closed = false
    private var generation: Long = 0L
    private var activeFetch: ActiveFetch? = null
    private var scheduledTimer: Job? = null
    // The deadline survives switching off polling. Only automatic catalogs own a timer.
    private var nextRefreshMark: ComparableTimeMark? = null
    private var protectedBackoff = false
    private val pendingExtras = mutableSetOf<OpenAiModelId>()
    private var pendingRemote = false
    private var consecutiveTransientFailures: Int = 0
    private var rejectionStreak: RejectionStreak? = null
    private var lastRequestStartedMark: ComparableTimeMark? = null
    private var retryAfterDeadline: ComparableTimeMark? = null
    private var retryAfterWall: Instant? = null

    init {
        scope.coroutineContext[Job]?.invokeOnCompletion {
            withStateLock { closeLocked(it, cancelScope = false) }
            if (googleClient.isInitialized()) googleClient.value.close()
            if (sharedReference == null && referenceClient.isInitialized()) referenceClient.value.close()
        }
        if (sharedReference == null) scope.launch {
            providerConfigFlow.collect {
                withStateLock { applyProviderConfigLocked(providerConfigFlow.value, it) }
            }
        }
    }

    /** Called under entriesLock. Only the owner runs the returned effects, after publication and unlocking. */
    internal fun syncManagedConfig(update: () -> Unit): () -> Unit {
        val effects = PendingEffects()
        synchronized(stateLock) {
            update()
            applyProviderConfigLocked(providerConfigFlow.value, effects)
        }
        return { effects.execute(scope, ::onFetchJobCompleted) }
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
            if (state.lastAttempt == null) activeFetch else null
        } ?: return
        awaitFetch(initial, FirstWaitEntry.AwaitInitial)
    }

    internal suspend fun awaitForSearch(): Boolean {
        val pending = withStateLock { effects ->
            applyProviderConfigLocked(providerConfigFlow.value, effects)
            if (closed) return@withStateLock null
            if (state.autoRefresh && state.raw != null) return@withStateLock null
            activeFetch?.let { return@withStateLock it }
            if (state.autoRefresh) return@withStateLock null
            val now = timeSource.markNow()
            if (nextRefreshMark?.let { now < it } == true ||
                retryAfterDeadline?.let { now < it } == true ||
                lastRequestStartedMark?.let { now - it < manualRefreshCooldown } == true
            ) return@withStateLock null
            startFetchLocked(generation, effects, FetchTrigger.Search)
        } ?: return scope.isActive
        // This deferred is owned by the store. Cancelling a search only stops its own wait.
        val fromMs = if (pending.first) pending.startedMark.elapsedNow().inWholeMilliseconds else null
        val outcome = pending.completion.await().outcome
        val toMs = if (fromMs != null) pending.startedMark.elapsedNow().inWholeMilliseconds else null
        val result = when (outcome) {
            ModelCatalogRefreshOutcome.Superseded, ModelCatalogRefreshOutcome.Unavailable -> false
            else -> scope.isActive
        }
        if (fromMs != null && toMs != null && outcome == ModelCatalogRefreshOutcome.Succeeded) {
            logFirstWait(pending, FirstWaitEntry.Search, fromMs, toMs)
        }
        return result
    }

    override suspend fun refresh(): ModelCatalogRefreshResult {
        var immediateResult: ModelCatalogRefreshResult? = null
        var waitable: ActiveFetch? = null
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
                waitable = existing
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
            val started = startFetchLocked(generation, effects, FetchTrigger.Manual)
            if (started == null) {
                immediateResult = ModelCatalogRefreshResult(
                    outcome = ModelCatalogRefreshOutcome.Unavailable,
                    status = state.toStatus(),
                )
            } else {
                waitable = started
            }
        }
        return immediateResult ?: awaitFetch(checkNotNull(waitable), FirstWaitEntry.Manual)
    }

    private suspend fun awaitFetch(
        fetch: ActiveFetch,
        entry: FirstWaitEntry,
    ): ModelCatalogRefreshResult {
        if (!fetch.first) return fetch.completion.await()
        val fromMs = fetch.startedMark.elapsedNow().inWholeMilliseconds
        val result = fetch.completion.await()
        val toMs = fetch.startedMark.elapsedNow().inWholeMilliseconds
        if (result.outcome == ModelCatalogRefreshOutcome.Succeeded) {
            logFirstWait(fetch, entry, fromMs, toMs)
        }
        return result
    }

    private fun logFirstWait(fetch: ActiveFetch, entry: FirstWaitEntry, fromMs: Long, toMs: Long) {
        logger.info {
            "catalogFirstWait storeSeq=$storeSeq generation=${fetch.generation} entry=${entry.wireValue} fromMs=$fromMs toMs=$toMs"
        }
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
        firstRemoteCatalogSnapshot = null
        effects.cancelJob(scheduledTimer)
        scheduledTimer = null
        val fetch = activeFetch
        activeFetch = null
        updateStateLocked(
            emptyInitialState(currentProviderConfig).copy(
                effectiveExtras = null,
                lastSucceededAt = null,
                lastAttempt = state.lastAttempt,
                refreshing = false,
                nextAutoRefreshAt = null,
            ),
        )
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
            exactCatalogModelOrNull(
                snapshot.models, snapshot.effectiveExtras, model, snapshot.protocol, snapshot.extraMetadata,
            )?.model ?: throw NoSuchElementException("Model is not in this catalog")
        }

    internal fun snapshotFor(config: ProviderCatalogConfig): ProviderCatalogSnapshot {
        val current = stateFlow.value
        return ProviderCatalogSnapshot(
            providerId = config.providerId,
            models = current.models,
            status = current.toStatus(),
            filteredOutModelIds = current.raw?.filteredOutIds.orEmpty(),
            rawRemoteModels = current.raw?.response?.models,
            effectiveExtraModelIds = current.effectiveExtras,
            extraModelMetadata = current.extraMetadata,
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
            protectedBackoff = false
            pendingExtras.clear()
            pendingRemote = false
            rejectionStreak = null
            lastRequestStartedMark = null
            retryAfterDeadline = null
            retryAfterWall = null
            firstRemoteCatalogSnapshot = null
            updateStateLocked(emptyInitialState(nextConfig))
            if (nextConfig.autoRefresh) startFetchLocked(generation, effects, FetchTrigger.Initial)
            return
        }

        val modeChanged = previousConfig.autoRefresh != nextConfig.autoRefresh
        val extras = nextConfig.effectiveExtras(state.raw)
        val enabled = nextConfig.autoRefresh
        val inFlight = activeFetch
        val wasExpedited = pendingRemote || pendingExtras.isNotEmpty()
        // Compare against incoming membership too: a retiring remote name may already be a new extra.
        val basis = inFlight?.incoming ?: state.raw
        val wanted = nextConfig.effectiveExtras(basis).orEmpty().toSet()
        pendingExtras.retainAll(wanted)
        pendingExtras += wanted - previousConfig.effectiveExtras(basis).orEmpty().toSet()
        if (!tokenChanged) pendingExtras.removeAll(inFlight?.referenceIds.orEmpty())
        if (modeChanged) {
            pendingRemote = enabled && state.protocol != OpenAiResponsesProtocol.Unknown &&
                basis?.needsRemoteReference() == true &&
                (inFlight?.incoming == null || inFlight.referenceIds.isNullOrEmpty())
        }
        val effective = extras.orEmpty().toSet()
        val retainedOnline = if (enabled) {
            state.extraOnlineMetadata.filterKeys { it in effective }
        } else {
            emptyMap()
        }
        val publishedExtras = if (enabled) {
            buildPublishedExtraMetadata(extras, retainedOnline, state.thinkingDisabledIds)
        } else {
            emptyMap()
        }
        val updated = state.copy(
            autoRefresh = enabled,
            effectiveExtras = extras,
            extraOnlineMetadata = retainedOnline,
            extraMetadata = publishedExtras,
            remoteMetadata = if (enabled) state.remoteMetadata else emptyMap(),
            models = when {
                !enabled -> emptyList()
                modeChanged -> state.raw?.projectRemote(state.protocol, emptyMap()).orEmpty()
                else -> state.models
            },
        )
        if (modeChanged) firstRemoteCatalogSnapshot = updated.models.takeIf { enabled && state.raw != null }
        if (!modeChanged && !tokenChanged && wasExpedited == (pendingRemote || pendingExtras.isNotEmpty())) {
            // Reordering, changing occupied IDs or trimming a still-pending batch doesn't move the timer.
            updateStateLocked(updated)
            return
        }
        if (tokenChanged) {
            generation++
            cancelInFlightAndTimerLocked(effects)
            rejectionStreak = null
            protectedBackoff = false
        }
        val switched = updated.copy(refreshing = activeFetch != null, nextAutoRefreshAt = null)
        if (activeFetch != null) {
            updateStateLocked(switched)
        } else {
            rescheduleLocked(switched, effects)
        }
    }

    private fun cancelInFlightAndTimerLocked(effects: PendingEffects) {
        effects.cancelJob(scheduledTimer)
        scheduledTimer = null
        nextRefreshMark = null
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

    private fun startFetchLocked(targetGeneration: Long, effects: PendingEffects, trigger: FetchTrigger): ActiveFetch? {
        if (closed || !scope.isActive) {
            closeLocked(effects, cancelScope = false)
            return null
        }
        val startedMark = timeSource.markNow()
        val fetch = ActiveFetch(
            generation = targetGeneration,
            config = currentProviderConfig,
            startedMark = startedMark,
            first = state.lastAttempt == null,
        )
        val job = scope.launch(start = CoroutineStart.LAZY) {
            runFetch(fetch, trigger)
        }
        if (job.isCancelled) {
            closeLocked(effects, cancelScope = false)
            return null
        }
        effects.cancelJob(scheduledTimer)
        scheduledTimer = null
        nextRefreshMark = null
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

    private suspend fun runFetch(fetch: ActiveFetch, trigger: FetchTrigger) {
        val startedMark = fetch.startedMark
        val google = fetch.config.google
        val runElapsed = startedMark.elapsedNow()
        val runAtMs = runElapsed.inWholeMilliseconds
        val budget = refreshBudget - runElapsed
        val googleResult: GoogleModelCatalogFetchResult? = if (google != null) {
            withTimeoutOrNull(budget) { googleClient.value.fetch(google.apiKey) }
        } else {
            null
        }
        val result: OpenAiModelCatalogFetchResult = if (google == null) {
            withTimeoutOrNull(budget) { client.fetchModelCatalog(target = checkNotNull(fetch.config.target)) }
        } else {
            googleResult?.fetchResult
        } ?: OpenAiModelCatalogFetchResult.TransportFailure(timedOut = true)

        val finishedMark = timeSource.markNow()
        val finishedWall = wallClock()
        val primaryAtMs = (finishedMark - startedMark).inWholeMilliseconds
        val primary = result as? OpenAiModelCatalogFetchResult.Success
        val primaryThinkingDisabled = if (primary != null) {
            googleResult?.thinkingDisabledIds.orEmpty()
        } else {
            emptySet()
        }
        val protocol = fetch.config.target?.protocol
        val wanted = withStateLock { effects ->
            if (closed || !scope.isActive || fetch.generation != generation || activeFetch !== fetch) return@withStateLock null
            applyProviderConfigLocked(providerConfigFlow.value, effects)
            if (activeFetch !== fetch) return@withStateLock null
            if (result is OpenAiModelCatalogFetchResult.HttpFailure && result.statusCode == 429) {
                val duration = resolveRetryAfterDuration(result.retryAfter, finishedWall)
                if (duration != null && duration > Duration.ZERO) {
                    retryAfterDeadline = finishedMark + duration
                    retryAfterWall = finishedWall + duration
                }
            }
            val basisRaw = primary ?: state.raw
            fetch.incoming = primary
            fetch.incomingThinkingDisabled = if (primary != null) {
                primaryThinkingDisabled
            } else {
                state.thinkingDisabledIds
            }
            val extras = currentProviderConfig.effectiveExtras(basisRaw)
            val ids = when {
                extras == null || protocol == OpenAiResponsesProtocol.Unknown -> emptySet()
                primary != null -> primary.referenceWantedIds(extras)
                else -> extras.toSet()
            }
            pendingExtras.clear()
            pendingRemote = false
            fetch.referenceIds = ids
            ids
        } ?: return
        val reference = fetchReference(wanted, fetch, captureDiag = primary != null)
        currentCoroutineContext().ensureActive()
        val referenceSnapshot = fetch.referenceTrace?.snapshot()
        val elapsedMs = referenceSnapshot?.elapsedMs ?: startedMark.elapsedNow().inWholeMilliseconds
        withStateLock { effects ->
            if (closed || !scope.isActive || fetch.generation != generation || activeFetch !== fetch) {
                settleUnfinishedFetchLocked(fetch, cause = null, effects = effects)
                return@withStateLock
            }

            applyProviderConfigLocked(providerConfigFlow.value, effects)
            if (activeFetch !== fetch) return@withStateLock
            val previousRemoteMetadata = state.remoteMetadata
            val previousExtraOnlineMetadata = state.extraOnlineMetadata
            activeFetch = null
            if (reference == null || reference.values.any { it == null }) {
                effects.log { logger.warn { "Model reference unavailable for some or all requested rows" } }
            }
            val basisRaw = primary ?: state.raw
            val basisThinkingDisabled = if (primary != null) {
                primaryThinkingDisabled
            } else {
                state.thinkingDisabledIds
            }
            val effective = currentProviderConfig.effectiveExtras(basisRaw)
            pendingExtras.retainAll(effective.orEmpty().toSet())
            val extraOnline = adoptExtraOnlineMetadata(
                effective = effective,
                protocol = protocol,
                wanted = wanted,
                reference = reference,
                previous = state.extraOnlineMetadata,
                thinkingDisabledIds = basisThinkingDisabled,
            )
            val extraMetadata = buildPublishedExtraMetadata(effective, extraOnline, basisThinkingDisabled)
            val baseState = state.copy(
                effectiveExtras = effective,
                extraOnlineMetadata = extraOnline,
                extraMetadata = extraMetadata,
            )
            val providerId = currentProviderConfig.providerId
            val service = if (google == null) "OpenAI" else "Google"
            val origin = "storeSeq=$storeSeq generation=${fetch.generation} trigger=${trigger.name.lowercase()}"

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
            protectedBackoff = rejection != null || result is OpenAiModelCatalogFetchResult.TransportFailure ||
                (result is OpenAiModelCatalogFetchResult.HttpFailure && result.statusCode.isTransient())
            val suppressionSummary = if (!repeatingRejection && previouslySuppressed > 0) {
                " previousRejectedStatus=${previousRejection?.statusCode} suppressedWarnings=$previouslySuppressed"
            } else {
                ""
            }

            when (result) {
                is OpenAiModelCatalogFetchResult.Success -> {
                    val contributions = mutableMapOf<OpenAiModelId, ExtraModelMetadata>()
                    val published = if (effective == null) emptyList() else result.projectRemote(
                        protocol, baseState.remoteMetadata, wanted, reference, contributions,
                    )
                    if (baseState.autoRefresh && firstRemoteCatalogSnapshot == null) {
                        firstRemoteCatalogSnapshot = published
                    }
                    consecutiveTransientFailures = 0
                    retryAfterDeadline = null
                    retryAfterWall = null
                    val nextDelay = autoRefreshInterval
                    val nextWall = finishedWall + nextDelay
                    scheduleNextRefreshLocked(
                        baseState.copy(
                            models = published,
                            source = ModelCatalogSource.Remote,
                            raw = result,
                            thinkingDisabledIds = primaryThinkingDisabled,
                            remoteMetadata = contributions,
                            lastSucceededAt = finishedWall,
                            refreshing = false,
                            lastAttempt = ModelCatalogAttemptDiagnostic(
                                attemptedAt = finishedWall,
                                succeeded = true,
                            ),
                        ),
                        finishedMark, nextDelay, nextWall, effects,
                    )
                    val settledAtMs = startedMark.elapsedNow().inWholeMilliseconds
                    val settled = state
                    val statusSnapshot = settled.toStatus()
                    val modelCount = statusSnapshot.modelCount
                    val closedAtSettle = closed
                    val closedField = if (closedAtSettle) " cacheSource=closed" else ""
                    val refAtMs = fetch.refAtMs
                    val refFailureResult = fetch.refResult
                    val refException = fetch.refException
                    effects.log {
                        logger.info {
                            val diag = formatReferenceRefreshDiagnostics(
                                first = fetch.first,
                                runAtMs = runAtMs,
                                primaryAtMs = primaryAtMs,
                                refAtMs = refAtMs,
                                settledAtMs = settledAtMs,
                                wanted = wanted,
                                reference = reference,
                                refFailureResult = refFailureResult,
                                refException = refException,
                                traceSnapshot = referenceSnapshot,
                                closedAtSettle = closedAtSettle,
                                published = published,
                                effective = effective,
                                previousRemote = previousRemoteMetadata,
                                contributions = contributions,
                                previousExtraOnline = previousExtraOnlineMetadata,
                                extraOnline = extraOnline,
                            )
                            "$service model catalog refreshed: source=remote modelCount=$modelCount elapsedMs=$elapsedMs$suppressionSummary $origin$closedField $diag providerId=$providerId"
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
                    val nextDelay = if (statusCode.isTransient()) {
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
                    scheduleNextRefreshLocked(
                        baseState.copy(
                            refreshing = false,
                            lastAttempt = ModelCatalogAttemptDiagnostic(
                                attemptedAt = finishedWall,
                                succeeded = false,
                                failureReason = ModelCatalogFailureReason.HttpStatus,
                                httpStatus = statusCode,
                            ),
                        ),
                        finishedMark, nextDelay, nextWall, effects,
                    )
                    val settled = state
                    val statusSnapshot = settled.toStatus()
                    val retryAfterAt = activeRetryAfterAtLocked(timeSource.markNow(), wallClock())
                    if (!repeatingRejection) {
                        val cache = settled.failureCacheFields(closed)
                        val page = googleResult?.http400Page?.let { " page=$it" }.orEmpty()
                        effects.log {
                            logger.warn {
                                "$service model catalog refresh failed: reason=http_status status=$statusCode elapsedMs=$elapsedMs modelCount=${statusSnapshot.modelCount}$suppressionSummary $origin $cache$page providerId=$providerId"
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
                    scheduleNextRefreshLocked(
                        baseState.copy(
                            refreshing = false,
                            lastAttempt = ModelCatalogAttemptDiagnostic(
                                attemptedAt = finishedWall,
                                succeeded = false,
                                failureReason = reason,
                            ),
                        ),
                        finishedMark, nextDelay, nextWall, effects,
                    )
                    val settled = state
                    val statusSnapshot = settled.toStatus()
                    val cache = settled.failureCacheFields(closed)
                    val transport = result.diagnostic?.let {
                        " stage=${it.stage.name.lowercase()} exceptionGroup=${it.exceptionGroup.name.lowercase()}"
                    }.orEmpty()
                    val reasonName = if (result.timedOut) "timeout" else "connection_failed"
                    effects.log {
                        logger.warn {
                            "$service model catalog refresh failed: reason=$reasonName elapsedMs=$elapsedMs modelCount=${statusSnapshot.modelCount}$suppressionSummary $origin $cache$transport providerId=$providerId"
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
                    scheduleNextRefreshLocked(
                        baseState.copy(
                            refreshing = false,
                            lastAttempt = ModelCatalogAttemptDiagnostic(
                                attemptedAt = finishedWall,
                                succeeded = false,
                                failureReason = ModelCatalogFailureReason.DecodeFailed,
                            ),
                        ),
                        finishedMark, nextDelay, nextWall, effects,
                    )
                    val settled = state
                    val statusSnapshot = settled.toStatus()
                    val cache = settled.failureCacheFields(closed)
                    effects.log {
                        logger.warn {
                            "$service model catalog refresh failed: reason=decode_failed elapsedMs=$elapsedMs modelCount=${statusSnapshot.modelCount}$suppressionSummary $origin $cache providerId=$providerId"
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

    private suspend fun fetchReference(
        wanted: Set<OpenAiModelId>,
        fetch: ActiveFetch,
        captureDiag: Boolean,
    ): Map<OpenAiModelId, ExtraModelMetadata?>? {
        if (wanted.isEmpty()) {
            if (captureDiag) fetch.refResult = ReferenceFetchResult.Skip
            return emptyMap()
        }
        val startedMark = fetch.startedMark
        val refElapsed = startedMark.elapsedNow()
        if (captureDiag) fetch.refAtMs = refElapsed.inWholeMilliseconds
        val remaining = refreshBudget - refElapsed
        if (remaining <= Duration.ZERO) {
            if (captureDiag) fetch.refResult = ReferenceFetchResult.NoBudget
            return null
        }
        return try {
            val result = withTimeoutOrNull(remaining) {
                val client = referenceClient.value
                currentCoroutineContext().ensureActive()
                if (startedMark.elapsedNow() >= refreshBudget) {
                    if (captureDiag) fetch.refResult = ReferenceFetchResult.LateSkip
                    null
                } else {
                    val trace = if (captureDiag) {
                        ModelsDevReadTrace(startedMark).also { fetch.referenceTrace = it }
                    } else {
                        null
                    }
                    client.fetch(wanted, trace)
                }
            }
            if (captureDiag && result == null && fetch.refResult == null) {
                fetch.refResult = ReferenceFetchResult.Timeout
            }
            result
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            currentCoroutineContext().ensureActive()
            if (captureDiag) {
                fetch.refResult = ReferenceFetchResult.Exception
                fetch.refException = classifyModelsDevException(e, fetch.referenceTrace)
            }
            null
        }
    }

    private fun scheduleNextRefreshLocked(
        next: CatalogState,
        now: ComparableTimeMark,
        delayDuration: Duration,
        scheduledWall: Instant,
        effects: PendingEffects,
    ) {
        nextRefreshMark = now + delayDuration
        rescheduleLocked(next, effects, scheduledWall)
    }

    /** Keep the original deadline so withdrawing an unconsumed nudge restores the normal cycle. */
    private fun rescheduleLocked(next: CatalogState, effects: PendingEffects, scheduledWall: Instant? = null) {
        effects.cancelJob(scheduledTimer)
        scheduledTimer = null
        if (closed || !scope.isActive) {
            closeLocked(effects, cancelScope = false)
            return
        }
        if (!next.autoRefresh) {
            updateStateLocked(next.copy(nextAutoRefreshAt = null))
            return
        }
        val now = timeSource.markNow()
        val expedite = (pendingRemote || pendingExtras.isNotEmpty()) && !protectedBackoff
        var deadline = if (expedite) now else nextRefreshMark ?: now
        retryAfterDeadline?.let { deadline = maxOf(deadline, it) }
        lastRequestStartedMark?.let { deadline = maxOf(deadline, it + manualRefreshCooldown) }
        val delayDuration = (deadline - now).coerceAtLeast(Duration.ZERO)
        if (scheduledWall == null && delayDuration == Duration.ZERO) {
            // A newly enabled catalog with no previous list must already be joinable when sync returns.
            updateStateLocked(next)
            startFetchLocked(generation, effects, FetchTrigger.Reschedule)
            return
        }
        val wall = scheduledWall?.takeIf { deadline == nextRefreshMark } ?: (wallClock() + delayDuration)
        updateStateLocked(next.copy(nextAutoRefreshAt = wall))
        val targetGeneration = generation
        val timer = scope.launch(start = CoroutineStart.LAZY) {
            delay((deadline - timeSource.markNow()).coerceAtLeast(Duration.ZERO))
            val selfJob = coroutineContext[Job]
            withStateLock { timerEffects ->
                applyProviderConfigLocked(providerConfigFlow.value, timerEffects)
                if (scheduledTimer !== selfJob) return@withStateLock
                scheduledTimer = null
                if (closed || !scope.isActive) {
                    closeLocked(timerEffects, cancelScope = false)
                    return@withStateLock
                }
                if (!state.autoRefresh || targetGeneration != generation || activeFetch != null) {
                    return@withStateLock
                }
                startFetchLocked(targetGeneration, timerEffects, FetchTrigger.Timer)
            }
        }
        if (timer.isCancelled) {
            closeLocked(effects, cancelScope = false)
            return
        }
        scheduledTimer = timer
        effects.timerToStart = timer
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

private class ContributionDeltaCounts {
    private var freshWindow = 0
    private var freshOutput = 0
    private var freshEfforts = 0
    private var keptWindow = 0
    private var keptOutput = 0
    private var keptEfforts = 0
    private var removedWindow = 0
    private var removedOutput = 0
    private var removedEfforts = 0

    fun record(
        oldMeta: ExtraModelMetadata?,
        newMeta: ExtraModelMetadata?,
        freshSource: Boolean,
    ) {
        val oldWindow = oldMeta?.contextWindow != null
        val newWindow = newMeta?.contextWindow != null
        if (newWindow) {
            if (freshSource) freshWindow++ else keptWindow++
        } else if (oldWindow) {
            removedWindow++
        }

        val oldOutput = oldMeta?.maxOutputTokens != null
        val newOutput = newMeta?.maxOutputTokens != null
        if (newOutput) {
            if (freshSource) freshOutput++ else keptOutput++
        } else if (oldOutput) {
            removedOutput++
        }

        val oldEfforts = oldMeta?.supportedReasoningLevels?.isNotEmpty() == true
        val newEfforts = newMeta?.supportedReasoningLevels?.isNotEmpty() == true
        if (newEfforts) {
            if (freshSource) freshEfforts++ else keptEfforts++
        } else if (oldEfforts) {
            removedEfforts++
        }
    }

    fun appendTo(out: StringBuilder, prefix: String) {
        if (freshWindow != 0 || freshOutput != 0 || freshEfforts != 0) {
            out.append(' ').append(prefix).append("Fresh=")
                .append(freshWindow).append('/').append(freshOutput).append('/').append(freshEfforts)
        }
        if (keptWindow != 0 || keptOutput != 0 || keptEfforts != 0) {
            out.append(' ').append(prefix).append("Kept=")
                .append(keptWindow).append('/').append(keptOutput).append('/').append(keptEfforts)
        }
        if (removedWindow != 0 || removedOutput != 0 || removedEfforts != 0) {
            out.append(' ').append(prefix).append("Removed=")
                .append(removedWindow).append('/').append(removedOutput).append('/').append(removedEfforts)
        }
    }
}

private fun formatReferenceRefreshDiagnostics(
    first: Boolean,
    runAtMs: Long,
    primaryAtMs: Long,
    refAtMs: Long?,
    settledAtMs: Long,
    wanted: Set<OpenAiModelId>,
    reference: Map<OpenAiModelId, ExtraModelMetadata?>?,
    refFailureResult: ReferenceFetchResult?,
    refException: String?,
    traceSnapshot: ModelsDevReadSnapshot?,
    closedAtSettle: Boolean,
    published: List<ModelInfo>,
    effective: List<OpenAiModelId>?,
    previousRemote: Map<OpenAiModelId, ExtraModelMetadata>,
    contributions: Map<OpenAiModelId, ExtraModelMetadata>,
    previousExtraOnline: Map<OpenAiModelId, ExtraModelMetadata>,
    extraOnline: Map<OpenAiModelId, ExtraModelMetadata>,
): String = buildString {
    append("first=").append(first)
    append(" runAtMs=").append(runAtMs)
    append(" primaryAtMs=").append(primaryAtMs)
    append(" refAtMs=").append(refAtMs?.toString() ?: "na")
    append(" settledAtMs=").append(settledAtMs)
    append(" wantedCount=").append(wanted.size)

    if (wanted.isNotEmpty() && reference != null) {
        var failedKeys = 0
        var emptyHits = 0
        for (value in reference.values) {
            if (value == null) {
                failedKeys++
            } else if (!value.hasOnlineFields) {
                emptyHits++
            }
        }
        val missingKeys = wanted.size - reference.size
        val refResult = if (failedKeys > 0) "rows" else "ok"
        append(" refResult=").append(refResult)
        append(" failedKeys=").append(failedKeys)
        append(" missingKeys=").append(missingKeys)
        append(" emptyHits=").append(emptyHits)
        if (failedKeys > 0) {
            traceSnapshot?.rowFailureCounts?.let { append(" refRowFailures=").append(it) }
        }
    } else {
        val result = refFailureResult ?: if (wanted.isEmpty()) ReferenceFetchResult.Skip else ReferenceFetchResult.Timeout
        append(" refResult=").append(result.wireValue)
        if (result == ReferenceFetchResult.Exception) {
            append(" refException=").append(refException ?: "other")
        }
    }

    if (traceSnapshot != null) {
        append(" enqueueAtMs=").append(traceSnapshot.enqueueAtMs?.toString() ?: "na")
        append(" dispatchAtMs=").append(traceSnapshot.dispatchAtMs?.toString() ?: "na")
        append(" callbackAtMs=").append(traceSnapshot.callbackAtMs?.toString() ?: "na")
        append(" callback=").append(traceSnapshot.callback?.wireValue ?: "na")
        append(" parseStartMs=").append(traceSnapshot.parseStartMs?.toString() ?: "na")
        append(" parseEndMs=").append(traceSnapshot.parseEndMs?.toString() ?: "na")
        append(" readMs=").append(traceSnapshot.readMs)
        append(" reading=").append(traceSnapshot.reading)
        append(" resumeAtMs=").append(traceSnapshot.resumeAtMs?.toString() ?: "na")
    }

    if (!closedAtSettle) {
        var remoteScope = 0
        val remoteCounts = ContributionDeltaCounts()
        for (row in published) {
            val id = row.slug
            if (id !in wanted) continue
            remoteScope++
            remoteCounts.record(
                oldMeta = previousRemote[id],
                newMeta = contributions[id],
                freshSource = reference?.get(id) != null,
            )
        }
        var extraScope = 0
        val extraCounts = ContributionDeltaCounts()
        if (effective != null) {
            for (id in effective) {
                if (id !in wanted) continue
                extraScope++
                extraCounts.record(
                    oldMeta = previousExtraOnline[id],
                    newMeta = extraOnline[id],
                    freshSource = reference?.get(id) != null,
                )
            }
        }
        append(" refScope=").append(remoteScope).append('/').append(extraScope)
        remoteCounts.appendTo(this, prefix = "remote")
        extraCounts.appendTo(this, prefix = "extra")
    }
}

internal val DefaultRefreshBudget: Duration = 20.seconds
internal val DefaultAutoRefreshInterval: Duration = 15.minutes
internal val DefaultManualRefreshCooldown: Duration = 10.seconds

private fun Int.isTransient(): Boolean = this == 408 || this == 429 || this in 500..599

private fun ProviderCatalogConfig.effectiveExtras(raw: OpenAiModelCatalogFetchResult.Success?): List<OpenAiModelId>? {
    if (!autoRefresh) return null
    if (raw == null) return extraModelIds
    if (extraModelIds.isEmpty() && allowedFilteredModelIds.isEmpty()) return emptyList()
    val occupied = raw.response.models.mapTo(hashSetOf()) { it.slug }
    val result = linkedSetOf<OpenAiModelId>()
    for (id in extraModelIds) {
        if (id !in occupied && id !in raw.filteredOutIds) result.add(id)
    }
    for (id in allowedFilteredModelIds) {
        if (id !in occupied && id in raw.filteredOutIds) result.add(id)
    }
    return result.toList()
}

private fun ModelInfo.needsReference(enrichableEffort: Boolean): Boolean =
    resolvedContextWindow() == null ||
        maxOutputTokens == null ||
        canEnrichReasoningEfforts(enrichableEffort = enrichableEffort)

private fun OpenAiModelCatalogFetchResult.Success.needsRemoteReference(): Boolean =
    response.models.any { row -> row.needsReference(enrichableEffort = row.slug in enrichableEffortModelIds) }

private fun OpenAiModelCatalogFetchResult.Success.referenceWantedIds(
    effectiveExtras: List<OpenAiModelId>,
): Set<OpenAiModelId> = buildSet {
    addAll(effectiveExtras)
    for (row in response.models) {
        if (row.needsReference(enrichableEffort = row.slug in enrichableEffortModelIds)) {
            add(row.slug)
        }
    }
}

private fun adoptedReference(
    id: OpenAiModelId,
    wanted: Set<OpenAiModelId>,
    reference: Map<OpenAiModelId, ExtraModelMetadata?>?,
    previous: Map<OpenAiModelId, ExtraModelMetadata>,
): ExtraModelMetadata? = when {
    id !in wanted -> null
    reference == null || (id in reference && reference[id] == null) -> previous[id]
    else -> reference[id]?.takeIf { it.hasOnlineFields }
}

private fun adoptExtraOnlineMetadata(
    effective: List<OpenAiModelId>?,
    protocol: OpenAiResponsesProtocol?,
    wanted: Set<OpenAiModelId>,
    reference: Map<OpenAiModelId, ExtraModelMetadata?>?,
    previous: Map<OpenAiModelId, ExtraModelMetadata>,
    thinkingDisabledIds: Set<OpenAiModelId>,
): Map<OpenAiModelId, ExtraModelMetadata> {
    if (effective.isNullOrEmpty()) return emptyMap()
    return buildMap {
        for (id in effective) {
            val candidate = adoptedReference(id, wanted, reference, previous) ?: continue
            val model = ModelInfo(id, id.value)
            val enrichable = model.canEnrichReasoningEfforts(
                enrichableEffort = id !in thinkingDisabledIds,
                reference = candidate,
            )
            projectCatalogModel(
                model = model,
                protocol = protocol,
                enrichableEffort = enrichable,
                reference = candidate,
            ).contribution?.takeIf { it.hasOnlineFields }?.let { put(id, it) }
        }
    }
}

private fun buildPublishedExtraMetadata(
    effective: List<OpenAiModelId>?,
    onlineMetadata: Map<OpenAiModelId, ExtraModelMetadata>,
    thinkingDisabledIds: Set<OpenAiModelId>,
): Map<OpenAiModelId, ExtraModelMetadata> {
    if (effective.isNullOrEmpty()) return emptyMap()
    return buildMap {
        for (id in effective) {
            val online = onlineMetadata[id]?.takeIf { it.hasOnlineFields }
            if (id in thinkingDisabledIds) {
                put(
                    id,
                    online?.copy(
                        supportedReasoningLevels = emptyList(),
                        effortBlocked = true,
                    ) ?: ExtraModelMetadata(effortBlocked = true),
                )
            } else if (online != null) {
                put(id, online)
            }
        }
    }
}

private fun OpenAiModelCatalogFetchResult.Success.projectRemote(
    protocol: OpenAiResponsesProtocol?,
    previous: Map<OpenAiModelId, ExtraModelMetadata>,
    wanted: Set<OpenAiModelId> = emptySet(),
    reference: Map<OpenAiModelId, ExtraModelMetadata?>? = null,
    contributions: MutableMap<OpenAiModelId, ExtraModelMetadata> = mutableMapOf(),
): List<ModelInfo> = response.models.map { row ->
    val projected = projectCatalogModel(
        row, protocol, row.slug in enrichableEffortModelIds, adoptedReference(row.slug, wanted, reference, previous),
    )
    projected.contribution?.takeIf { it.hasOnlineFields }?.let { contributions[row.slug] = it }
    projected.model
}
