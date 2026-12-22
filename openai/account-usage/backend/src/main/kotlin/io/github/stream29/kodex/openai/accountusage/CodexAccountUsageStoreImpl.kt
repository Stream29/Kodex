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
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalForInheritanceCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.FlowCollector
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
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
    private val operationMutex = Mutex()
    private val closed = AtomicBoolean(false)
    private var pendingAttempt: CodexRateLimitResetAttempt? = null
    private val boundState = MutableStateFlow(
        AccountBoundState(
            accountKey = null,
            state = CodexAccountUsageState.Loading(),
        ),
    )

    @OptIn(ExperimentalForInheritanceCoroutinesApi::class)
    override val state: StateFlow<CodexAccountUsageState> = object : StateFlow<CodexAccountUsageState> {
        override val value: CodexAccountUsageState
            get() = boundState.value.projectFor(targetFlow.value.accountKey())

        override val replayCache: List<CodexAccountUsageState>
            get() = listOf(value)

        override suspend fun collect(collector: FlowCollector<CodexAccountUsageState>): Nothing {
            combine(boundState, targetFlow) { bound, target ->
                bound.projectFor(target.accountKey())
            }.distinctUntilChanged().collect(collector)
            awaitCancellation()
        }
    }

    init {
        scope.launch {
            targetFlow.collectLatest { target ->
                refresh(target)
            }
        }
    }

    override suspend fun refresh() = refresh(targetFlow.value)

    @OptIn(ExperimentalUuidApi::class)
    override suspend fun createResetAttempt(creditId: String?): CodexRateLimitResetAttempt =
        operationMutex.withLock {
            check(!closed.get()) {
                "This Codex account usage store is closed."
            }
            val accountKey = targetFlow.value.accountKey()
            val currentBound = boundState.value
            val available = currentBound.state as? CodexAccountUsageState.Available
            check(currentBound.accountKey == accountKey && available != null) {
                "Refresh Codex account usage before using a reset."
            }
            val selectedCreditId = creditId?.takeIf(String::isNotBlank)
            if (selectedCreditId != null) {
                check(available.snapshot.containsAvailableResetCredit(selectedCreditId)) {
                    "The selected reset credit is not available in the current Codex account usage snapshot."
                }
            }
            val attempt = CodexRateLimitResetAttempt(
                idempotencyKey = Uuid.generateV7().toString(),
                creditId = selectedCreditId,
            )
            pendingAttempt = attempt
            attempt
        }

    override suspend fun consumeResetAttempt(
        attempt: CodexRateLimitResetAttempt,
    ): CodexRateLimitResetOutcome =
        operationMutex.withLock {
            require(attempt.idempotencyKey.isNotBlank()) {
                "A reset attempt requires a non-blank idempotency key."
            }
            check(!closed.get()) {
                "This Codex account usage store is closed."
            }
            val target = targetFlow.value
            val accountKey = target.accountKey()
            val currentBound = boundState.value
            check(pendingAttempt == attempt && currentBound.accountKey == accountKey) {
                "This reset attempt does not belong to the current Codex account."
            }
            val previous = currentBound.state.snapshotOrNull()
            check(previous != null) {
                "Refresh Codex account usage before using a reset."
            }
            boundState.value = AccountBoundState(
                accountKey = accountKey,
                state = CodexAccountUsageState.Redeeming(previous, attempt),
            )

            val response = try {
                client.consumeCodexRateLimitResetCredit(
                    request = CodexRateLimitResetConsumeRequest(
                        redeemRequestId = attempt.idempotencyKey,
                        creditId = attempt.creditId,
                    ),
                    target = target,
                ).getOrThrow()
            } catch (failure: CancellationException) {
                if (closed.get()) discardPreviousAccount()
                throw failure
            } catch (failure: Exception) {
                if (!closed.get() && targetFlow.value.accountKey() == accountKey) {
                    boundState.value = AccountBoundState(
                        accountKey = accountKey,
                        state = CodexAccountUsageState.Failed(
                            message = "Couldn't use the usage limit reset. ${openAiFailureSummary(failure, target.bearerToken)}",
                            previous = previous,
                        ),
                    )
                } else {
                    discardPreviousAccount()
                }
                throw failure
            }

            pendingAttempt = null
            val outcome = response.code.toOutcome()
            if (closed.get() || targetFlow.value.accountKey() != accountKey) {
                discardPreviousAccount()
                return@withLock outcome
            }

            try {
                val snapshot = fetchSnapshot(target)
                if (!closed.get() && targetFlow.value.accountKey() == accountKey) {
                    boundState.value = AccountBoundState(
                        accountKey = accountKey,
                        state = CodexAccountUsageState.Available(snapshot),
                    )
                } else {
                    discardPreviousAccount()
                }
            } catch (failure: CancellationException) {
                if (closed.get()) discardPreviousAccount()
                throw failure
            } catch (failure: Exception) {
                if (!closed.get() && targetFlow.value.accountKey() == accountKey) {
                    boundState.value = AccountBoundState(
                        accountKey = accountKey,
                        state = CodexAccountUsageState.Failed(
                            message = "The reset result was received, but usage couldn't be refreshed. " +
                                openAiFailureSummary(failure, target.bearerToken),
                            previous = previous,
                        ),
                    )
                } else {
                    discardPreviousAccount()
                }
            }
            outcome
        }

    override fun close() {
        closed.set(true)
        scope.cancel()
    }

    private suspend fun refresh(target: ProviderTarget) {
        operationMutex.withLock {
            if (closed.get() || target != targetFlow.value) {
                discardPreviousAccount()
                return
            }
            val accountKey = target.accountKey()
            val currentBound = boundState.value
            if (currentBound.accountKey != null && currentBound.accountKey != accountKey) {
                pendingAttempt = null
            }
            val previous = currentBound.state.snapshotOrNull()
                ?.takeIf { currentBound.accountKey == accountKey }
            boundState.value = AccountBoundState(
                accountKey = accountKey,
                state = CodexAccountUsageState.Loading(previous),
            )
            try {
                val snapshot = fetchSnapshot(target)
                if (!closed.get() && targetFlow.value == target) {
                    boundState.value = AccountBoundState(
                        accountKey = accountKey,
                        state = CodexAccountUsageState.Available(snapshot),
                    )
                } else {
                    discardPreviousAccount()
                }
            } catch (failure: CancellationException) {
                if (closed.get()) discardPreviousAccount()
                throw failure
            } catch (failure: Exception) {
                if (!closed.get() && targetFlow.value == target) {
                    boundState.value = AccountBoundState(
                        accountKey = accountKey,
                        state = CodexAccountUsageState.Failed(
                            message = "Couldn't load Codex account usage. ${openAiFailureSummary(failure, target.bearerToken)}",
                            previous = previous,
                        ),
                    )
                } else {
                    discardPreviousAccount()
                }
            }
        }
    }

    private suspend fun fetchSnapshot(target: ProviderTarget): CodexAccountUsageSnapshot = coroutineScope {
        val usageRequest = async {
            client.getCodexAccountUsage(target = target).getOrThrow()
        }
        val resetCreditsRequest = async {
            optionalSection {
                client.listCodexRateLimitResetCredits(target = target).getOrThrow()
            }
        }
        val tokenUsageRequest = async {
            optionalSection {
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

    private fun discardPreviousAccount() {
        if (closed.get() || targetFlow.value.accountKey() != boundState.value.accountKey) {
            pendingAttempt = null
            boundState.value = AccountBoundState(
                accountKey = null,
                state = CodexAccountUsageState.Loading(),
            )
        }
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
    scope = CoroutineScope(coroutineContext + SupervisorJob(coroutineContext[kotlinx.coroutines.Job])),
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

private suspend fun <T> optionalSection(block: suspend () -> T): Result<T> =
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
