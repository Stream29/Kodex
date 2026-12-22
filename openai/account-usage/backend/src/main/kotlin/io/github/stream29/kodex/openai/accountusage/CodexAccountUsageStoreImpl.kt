package io.github.stream29.kodex.openai.accountusage

import io.github.stream29.kodex.openai.CodexAccountUsageResponse
import io.github.stream29.kodex.openai.CodexRateLimitResetConsumeCode
import io.github.stream29.kodex.openai.CodexRateLimitResetConsumeRequest
import io.github.stream29.kodex.openai.CodexRateLimitResetCreditsResponse
import io.github.stream29.kodex.openai.CodexTokenUsageProfile
import io.github.stream29.kodex.openai.CodexTokenUsageProfileStats
import io.github.stream29.kodex.openai.ProviderTarget
import io.github.stream29.kodex.openai.client.contract.OpenAiClient
import io.github.stream29.kodex.openai.client.contract.openAiFailureSummary
import io.github.stream29.kodex.openai.getOrThrow
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.ExperimentalForInheritanceCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.FlowCollector
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlin.time.Clock
import kotlin.time.Instant
import kotlin.uuid.ExperimentalUuidApi
import kotlin.uuid.Uuid

internal class CodexAccountUsageStoreImpl(
    private val client: OpenAiClient,
    private val targetFlow: StateFlow<ProviderTarget>,
    private val scope: CoroutineScope,
) : CodexAccountUsageStore {
    // Only operations take both locks, always operationMutex -> stateLock.
    private val operationMutex = Mutex()
    private val stateLock = Any()
    private var closed = false
    private var currentTarget = targetFlow.value
    private var currentAccountKey = currentTarget.accountKey()
    private var accountGeneration = 0L
    private var boundState = AccountBoundState(null, CodexAccountUsageState.Loading())
    private var snapshotAccountGeneration = 0L

    /** @property snapshotAccountKey `null` when the published state retains no snapshot. */
    private val snapshotAccountKey: AccountKey?
        get() = boundState.accountKey.takeIf { boundState.state.snapshotOrNull() != null }

    /** @property activeRefresh `null` when no shared load is queued or running. */
    private var activeRefresh: ActiveRefresh? = null

    // Wake collectors outside stateLock: an unconfined observer can call back into this store.
    private val stateChanges = MutableStateFlow(0L)

    @OptIn(ExperimentalForInheritanceCoroutinesApi::class)
    override val state: StateFlow<CodexAccountUsageState> = object : StateFlow<CodexAccountUsageState> {
        override val value: CodexAccountUsageState
            get() = synchronized(stateLock) { boundState.projectFor(targetFlow.value.accountKey()) }

        override val replayCache: List<CodexAccountUsageState>
            get() = listOf(value)

        override suspend fun collect(collector: FlowCollector<CodexAccountUsageState>): Nothing {
            combine(stateChanges, targetFlow) { _, _ -> value }.distinctUntilChanged().collect(collector)
            awaitCancellation()
        }
    }

    init {
        scope.coroutineContext[Job]?.invokeOnCompletion { close() }
        scope.launch {
            // Re-read under stateLock: the emission may predate a manual refresh.
            targetFlow.collect { withCurrentTarget {} }
        }
    }

    private sealed interface RefreshOutcome {
        class Terminal(val result: CodexAccountUsageRefreshResult) : RefreshOutcome
        data object Superseded : RefreshOutcome
        data object Closed : RefreshOutcome
    }

    private inner class ActiveRefresh(val accountKey: AccountKey, val generation: Long) {
        val result = CompletableDeferred<RefreshOutcome>()
        val job: Job = scope.launch(start = CoroutineStart.LAZY) {
            val outcome = operationMutex.withLock { loadUsage(this@ActiveRefresh) }
            result.complete(outcome)
        }

        /** @return `null` while this exact load still owns the current account generation. */
        fun retiredOutcomeLocked(): RefreshOutcome? = when {
            !isOpenLocked() -> RefreshOutcome.Closed
            activeRefresh !== this || accountKey != currentAccountKey || generation != accountGeneration ->
                RefreshOutcome.Superseded
            else -> null
        }

        fun bindCompletion() {
            // Also runs if the parent cancelled the lazy job before its body started.
            job.invokeOnCompletion { cause ->
                if (result.isCompleted) return@invokeOnCompletion
                val fallback = synchronized(stateLock) {
                    if (activeRefresh === this) activeRefresh = null
                    if (isOpenLocked()) RefreshOutcome.Superseded else RefreshOutcome.Closed
                }
                if (cause is Error) result.completeExceptionally(cause) else result.complete(fallback)
            }
        }

        fun retire(outcome: RefreshOutcome) {
            result.complete(outcome)
            job.cancel()
        }
    }

    /** @property detached `null` when no previous generation's load needs retiring. */
    private class TargetChange(
        val accountChanged: Boolean,
        val targetChanged: Boolean,
        val detached: ActiveRefresh?,
    )

    private fun reconcileTargetLocked(target: ProviderTarget): TargetChange {
        val targetChanged = target != currentTarget
        val key = target.accountKey()
        currentTarget = target
        if (key == currentAccountKey) return TargetChange(false, targetChanged, null)

        currentAccountKey = key
        accountGeneration++
        boundState = AccountBoundState(null, CodexAccountUsageState.Loading())
        val detached = activeRefresh
        activeRefresh = null
        return TargetChange(true, false, detached)
    }

    private fun isOpenLocked(): Boolean = !closed && scope.isActive

    /** @return `null` if no snapshot belongs to this exact account generation. */
    private fun previousLocked(): CodexAccountUsageSnapshot? =
        if (snapshotAccountKey == currentAccountKey && snapshotAccountGeneration == accountGeneration) {
            boundState.state.snapshotOrNull()
        } else null

    private fun <S : CodexAccountUsageState> publishLocked(next: S): S {
        if (next is CodexAccountUsageState.Available) snapshotAccountGeneration = accountGeneration
        boundState = AccountBoundState(currentAccountKey, next)
        return next
    }

    // Whichever entry observes a switch must also arrange its successor. StateFlow may
    // conflate A -> B -> A, and even a rejected reset can be the first to observe B.
    private inline fun <T> withCurrentTarget(requestRefresh: Boolean = false, block: () -> T): T {
        // Null means this transition has no old job to retire / new job to bind, respectively.
        var detached: ActiveRefresh? = null
        var created: ActiveRefresh? = null
        var notify = false
        try {
            return synchronized(stateLock) {
                val before = boundState
                if (isOpenLocked()) {
                    val change = reconcileTargetLocked(targetFlow.value)
                    detached = change.detached
                    val current = boundState.state
                    val needsLoad = requestRefresh || change.accountChanged ||
                        (current is CodexAccountUsageState.Loading && snapshotAccountKey == null) ||
                        (change.targetChanged && current is CodexAccountUsageState.Failed)
                    if (activeRefresh == null && needsLoad) {
                        created = ActiveRefresh(currentAccountKey, accountGeneration)
                        activeRefresh = created
                        if (current !is CodexAccountUsageState.Redeeming) {
                            publishLocked(CodexAccountUsageState.Loading(previousLocked()))
                        }
                    }
                }
                try {
                    block()
                } finally {
                    notify = before !== boundState
                }
            }
        } finally {
            detached?.retire(RefreshOutcome.Superseded)
            created?.bindCompletion()
            if (notify) stateChanges.update { it + 1 }
            if (!requestRefresh) created?.job?.start()
        }
    }

    override suspend fun refresh(): CodexAccountUsageRefreshResult {
        while (true) {
            val flight = withCurrentTarget(requestRefresh = true) {
                if (isOpenLocked()) activeRefresh else null
            }
            flight?.job?.start()
            val outcome = flight?.result?.await() ?: RefreshOutcome.Closed
            currentCoroutineContext().ensureActive()
            when (outcome) {
                is RefreshOutcome.Terminal -> return outcome.result
                RefreshOutcome.Superseded -> continue
                RefreshOutcome.Closed -> return CodexAccountUsageRefreshResult.Closed
            }
        }
    }

    private suspend fun loadUsage(flight: ActiveRefresh): RefreshOutcome {
        var retriedAfterTokenRotation = false
        while (true) {
            val live = withCurrentTarget {
                flight.retiredOutcomeLocked()?.let { return it }
                // A reset ahead of us may have replaced the snapshot while we waited.
                publishLocked(CodexAccountUsageState.Loading(previousLocked()))
                currentTarget
            }
            val fetched = requestResult { fetchSnapshot(live) }
            val failureMessage = fetched.exceptionOrNull()?.let {
                "Couldn't load Codex account usage. ${openAiFailureSummary(it, live.bearerToken)}"
            }
            withCurrentTarget {
                flight.retiredOutcomeLocked()?.let { return it }
                if (failureMessage != null && currentTarget != live && !retriedAfterTokenRotation) {
                    retriedAfterTokenRotation = true
                } else {
                    activeRefresh = null
                    return RefreshOutcome.Terminal(
                        if (failureMessage == null) {
                            publishLocked(CodexAccountUsageState.Available(fetched.getOrThrow()))
                        } else {
                            publishLocked(CodexAccountUsageState.Failed(failureMessage, previousLocked()))
                        },
                    )
                }
            }
        }
    }

    private fun resetGenerationLocked(): Long {
        if (!isOpenLocked()) {
            throw CodexUsageResetNotAvailableException("This Codex account usage store is closed.")
        }
        return accountGeneration
    }

    @OptIn(ExperimentalUuidApi::class)
    override suspend fun consumeReset(creditId: String): CodexRateLimitResetOutcome {
        require(creditId.isNotBlank()) { "A specific reset credit is required." }
        val admittedGeneration = synchronized(stateLock) { resetGenerationLocked() }
        return operationMutex.withLock {
            val (target, generation, previous) = withCurrentTarget {
                if (resetGenerationLocked() != admittedGeneration) {
                    throw CodexUsageResetNotAvailableException("The Codex account changed while waiting for a reset.")
                }
                val previous = previousLocked()
                if (boundState.state !is CodexAccountUsageState.Available || previous == null) {
                    throw CodexUsageResetNotAvailableException("Refresh Codex account usage before using a reset.")
                }
                if (!previous.containsAvailableResetCredit(creditId)) {
                    throw CodexUsageResetNotAvailableException(
                        "The selected reset credit is not available in the current Codex account usage snapshot.",
                    )
                }
                // Claim under the same lock as close(). From here the caller owns the single POST.
                publishLocked(CodexAccountUsageState.Redeeming(previous))
                Triple(currentTarget, accountGeneration, previous)
            }

            val response = requestResult {
                client.consumeCodexRateLimitResetCredit(
                    request = CodexRateLimitResetConsumeRequest(
                        redeemRequestId = Uuid.generateV7().toString(),
                        creditId = creditId,
                    ),
                    target = target,
                ).getOrThrow()
            }.getOrElse { failure ->
                val failed = CodexAccountUsageState.Failed(
                    message = "Couldn't use the usage limit reset. ${openAiFailureSummary(failure, target.bearerToken)}",
                    previous = previous,
                )
                withCurrentTarget {
                    if (isOpenLocked() && accountGeneration == generation) publishLocked(failed)
                }
                throw failure
            }

            val outcome = response.code.toOutcome()
            val refreshTarget = withCurrentTarget {
                if (!isOpenLocked() || accountGeneration != generation) return@withLock outcome
                currentTarget
            }

            // We still own operationMutex; never await a queued load here.
            val updated = requestResult { fetchSnapshot(refreshTarget) }.fold(
                onSuccess = { CodexAccountUsageState.Available(it) },
                onFailure = { failure ->
                    CodexAccountUsageState.Failed(
                        message = "The reset result was received, but usage couldn't be refreshed. " +
                            openAiFailureSummary(failure, refreshTarget.bearerToken),
                        previous = previous,
                    )
                },
            )
            withCurrentTarget {
                if (isOpenLocked() && accountGeneration == generation) publishLocked(updated)
            }
            outcome
        }
    }

    override fun close() {
        val detached = synchronized(stateLock) {
            if (closed) return
            closed = true
            boundState = AccountBoundState(null, CodexAccountUsageState.Loading())
            activeRefresh.also { activeRefresh = null }
        }
        detached?.retire(RefreshOutcome.Closed)
        scope.cancel()
        stateChanges.update { it + 1 }
    }

    private suspend fun fetchSnapshot(target: ProviderTarget): CodexAccountUsageSnapshot = coroutineScope {
        val usageRequest = async {
            client.getCodexAccountUsage(target = target).getOrThrow()
        }
        val resetCreditsRequest = async {
            requestResult {
                client.listCodexRateLimitResetCredits(target = target).getOrThrow()
            }
        }
        val tokenUsageRequest = async {
            requestResult {
                client.getCodexTokenUsageProfile(target = target).getOrThrow()
            }
        }

        val usage = usageRequest.await()
        val resetCredits = resetCreditsRequest.await()
        val tokenUsage = tokenUsageRequest.await()
        val sectionFailures = buildMap {
            resetCredits.exceptionOrNull()?.let {
                put(CodexAccountUsageSection.ResetCreditDetails, openAiFailureSummary(it, target.bearerToken))
            }
            tokenUsage.exceptionOrNull()?.let {
                put(CodexAccountUsageSection.TokenUsage, openAiFailureSummary(it, target.bearerToken))
            }
        }
        buildAccountUsageSnapshot(
            usage = usage,
            resetCredits = resetCredits.getOrNull(),
            tokenUsage = tokenUsage.getOrNull(),
            unavailableSections = sectionFailures.keys,
            fetchedAt = Clock.System.now(),
            sectionFailures = sectionFailures,
        )
    }
}

/**
 * Returns whether this target and [other] identify the same Codex usage account,
 * without exposing credentials or internal account keys.
 */
public fun ProviderTarget.sameCodexUsageAccount(other: ProviderTarget): Boolean =
    accountKey() == other.accountKey()

/** Follows the provider's current target. The owner closes the store on logout. */
public fun CoroutineScope.ownedCodexAccountUsageStore(
    client: OpenAiClient,
    targetFlow: StateFlow<ProviderTarget>,
): CodexAccountUsageStore = CodexAccountUsageStoreImpl(
    client = client,
    targetFlow = targetFlow,
    scope = CoroutineScope(coroutineContext + SupervisorJob(coroutineContext[Job])),
)

/**
 * Creates a live Codex usage store bound to a fixed [target] and owned by this scope.
 */
public fun CoroutineScope.ownedCodexAccountUsageStore(
    client: OpenAiClient,
    target: ProviderTarget,
): CodexAccountUsageStore = ownedCodexAccountUsageStore(
    client = client,
    targetFlow = MutableStateFlow(target),
)

internal fun buildAccountUsageSnapshot(
    usage: CodexAccountUsageResponse,
    resetCredits: CodexRateLimitResetCreditsResponse?,
    tokenUsage: CodexTokenUsageProfile?,
    unavailableSections: Set<CodexAccountUsageSection> = emptySet(),
    fetchedAt: Instant,
    sectionFailures: Map<CodexAccountUsageSection, String> = emptyMap(),
): CodexAccountUsageSnapshot {
    val rateLimits = buildList {
        usage.rateLimit?.let { status ->
            add(
                CodexAccountRateLimit(
                    name = "Codex",
                    meteredFeature = "codex",
                    allowed = status.allowed,
                    limitReached = status.limitReached,
                    primaryWindow = status.primaryWindow?.toDomain(),
                    secondaryWindow = status.secondaryWindow?.toDomain(),
                ),
            )
        }
        usage.additionalRateLimits.orEmpty().forEach { additional ->
            additional.rateLimit?.let { status ->
                add(
                    CodexAccountRateLimit(
                        name = additional.limitName,
                        meteredFeature = additional.meteredFeature,
                        allowed = status.allowed,
                        limitReached = status.limitReached,
                        primaryWindow = status.primaryWindow?.toDomain(),
                        secondaryWindow = status.secondaryWindow?.toDomain(),
                    ),
                )
            }
        }
    }
    val detailedCredits = resetCredits?.credits
        ?.asSequence()
        ?.filter { credit ->
            credit.resetType == CodexRateLimitResetType &&
                credit.status == AvailableResetCreditStatus
        }
        ?.map { credit ->
            CodexRateLimitResetCredit(
                id = credit.id,
                grantedAt = credit.grantedAt.toInstantOrNull(),
                expiresAt = credit.expiresAt?.toInstantOrNull(),
                title = credit.title?.trim()?.takeIf(String::isNotEmpty),
                description = credit.description?.trim()?.takeIf(String::isNotEmpty),
            )
        }
        ?.sortedBy { credit -> credit.expiresAt ?: Instant.DISTANT_FUTURE }
        ?.toList()
    return CodexAccountUsageSnapshot(
        rateLimits = rateLimits,
        resetCredits = CodexRateLimitResetCredits(
            availableCount = (
                resetCredits?.availableCount
                    ?: usage.rateLimitResetCredits?.availableCount
                )?.coerceAtLeast(0L),
            credits = detailedCredits,
        ),
        tokenUsage = tokenUsage?.stats?.toDomain(),
        unavailableSections = unavailableSections,
        fetchedAt = fetchedAt,
        sectionFailures = sectionFailures,
    )
}

private fun io.github.stream29.kodex.openai.CodexRateLimitWindow.toDomain():
    CodexAccountRateLimitWindow =
    CodexAccountRateLimitWindow(
        usedPercent = usedPercent,
        durationSeconds = limitWindowSeconds,
        resetAfterSeconds = resetAfterSeconds,
        resetsAt = Instant.fromEpochSeconds(resetAt),
    )

private fun CodexTokenUsageProfileStats.toDomain(): CodexAccountTokenUsage =
    CodexAccountTokenUsage(
        lifetimeTokens = lifetimeTokens,
        peakDailyTokens = peakDailyTokens,
        longestRunningTurnSeconds = longestRunningTurnSeconds,
        currentStreakDays = currentStreakDays,
        longestStreakDays = longestStreakDays,
        dailyUsageBuckets = dailyUsageBuckets?.map { bucket ->
            CodexAccountTokenUsageDailyBucket(
                startDate = bucket.startDate,
                tokens = bucket.tokens,
            )
        },
    )

private suspend fun <T> requestResult(block: suspend () -> T): Result<T> =
    try {
        Result.success(block())
    } catch (failure: CancellationException) {
        throw failure
    } catch (failure: Exception) {
        Result.failure(failure)
    }

private fun CodexRateLimitResetConsumeCode.toOutcome(): CodexRateLimitResetOutcome =
    when (this) {
        CodexRateLimitResetConsumeCode.Reset -> CodexRateLimitResetOutcome.Reset
        CodexRateLimitResetConsumeCode.NothingToReset -> CodexRateLimitResetOutcome.NothingToReset
        CodexRateLimitResetConsumeCode.NoCredit -> CodexRateLimitResetOutcome.NoCredit
        CodexRateLimitResetConsumeCode.AlreadyRedeemed -> CodexRateLimitResetOutcome.AlreadyRedeemed
    }

private fun String.toInstantOrNull(): Instant? =
    runCatching { Instant.parse(this) }.getOrNull()

internal fun CodexAccountUsageSnapshot.containsAvailableResetCredit(creditId: String): Boolean =
    CodexAccountUsageSection.ResetCreditDetails !in unavailableSections &&
        resetCredits.credits?.any { it.id == creditId } == true

/** @property accountKey `null` when no account has published usage since initialization or retirement. */
internal data class AccountBoundState(
    val accountKey: AccountKey?,
    val state: CodexAccountUsageState,
)

internal fun AccountBoundState.projectFor(
    currentAccountKey: AccountKey,
): CodexAccountUsageState =
    if (accountKey == currentAccountKey) state else CodexAccountUsageState.Loading()

internal fun ProviderTarget.accountKey(): AccountKey = AccountKey(
    accountId = chatGptAccountId?.takeIf(String::isNotBlank),
    tokenFallback = bearerToken.takeIf { chatGptAccountId.isNullOrBlank() },
    accountBaseUrl = accountBaseUrl?.trimEnd('/')?.takeIf(String::isNotBlank),
)

internal data class AccountKey(
    val accountId: String?,
    val tokenFallback: String?,
    val accountBaseUrl: String?,
) {
    override fun toString(): String =
        "AccountKey(accountId=$accountId, hasTokenFallback=${tokenFallback != null}, accountBaseUrl=$accountBaseUrl)"
}

private const val CodexRateLimitResetType: String = "codex_rate_limits"
private const val AvailableResetCreditStatus: String = "available"
