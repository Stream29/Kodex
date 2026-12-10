package io.github.stream29.kodex.openai.accountusage

import io.github.stream29.kodex.openai.CodexAccountUsageResponse
import io.github.stream29.kodex.openai.CodexRateLimitResetConsumeCode
import io.github.stream29.kodex.openai.CodexRateLimitResetConsumeRequest
import io.github.stream29.kodex.openai.CodexRateLimitResetCreditsResponse
import io.github.stream29.kodex.openai.CodexTokenUsageProfile
import io.github.stream29.kodex.openai.CodexTokenUsageProfileStats
import io.github.stream29.kodex.openai.OpenAiAuthState
import io.github.stream29.kodex.openai.OpenAiSubscriptionAuthState
import io.github.stream29.kodex.openai.ProviderTarget
import io.github.stream29.kodex.openai.client.contract.OpenAiAuthStore
import io.github.stream29.kodex.openai.client.contract.OpenAiClient
import io.github.stream29.kodex.openai.client.contract.openAiFailureSummary
import io.github.stream29.kodex.openai.getOrThrow
import io.github.stream29.kodex.openai.unavailableMessage
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlin.time.Clock
import kotlin.time.Instant
import kotlin.uuid.ExperimentalUuidApi
import kotlin.uuid.Uuid

internal sealed interface UsageAuthSource {
    data class AuthStore(
        val store: OpenAiAuthStore,
        val targetForAccount: (OpenAiSubscriptionAuthState) -> ProviderTarget?,
    ) : UsageAuthSource

    data class Targets(
        val flow: StateFlow<ProviderTarget?>,
    ) : UsageAuthSource
}

private data class ResolvedUsageAuth(
    val authState: OpenAiAuthState,
    val target: ProviderTarget?,
)

private fun UsageAuthSource.current(): ResolvedUsageAuth = when (this) {
    is UsageAuthSource.AuthStore -> {
        val authState = store.state.value
        val target = (authState as? OpenAiAuthState.Authenticated)?.credentials?.let(targetForAccount)
        ResolvedUsageAuth(authState = authState, target = target)
    }

    is UsageAuthSource.Targets -> {
        val target = flow.value
        val authState = if (target != null) {
            OpenAiAuthState.Authenticated(target.toSubscriptionAuthState())
        } else {
            OpenAiAuthState.Unavailable.NotSelected
        }
        ResolvedUsageAuth(authState = authState, target = target)
    }
}

private fun ProviderTarget.toSubscriptionAuthState(): OpenAiSubscriptionAuthState =
    OpenAiSubscriptionAuthState(
        accessToken = bearerToken,
        accountId = chatGptAccountId?.takeIf(String::isNotBlank),
    )

internal class CodexAccountUsageStoreImpl(
    private val client: OpenAiClient,
    private val source: UsageAuthSource,
    private val scope: CoroutineScope,
) : CodexAccountUsageStore {
    private val operationMutex = Mutex()
    private val attemptAccountKeys = linkedMapOf<String, AccountKey>()
    private var snapshotAccountKey: AccountKey? = null

    override val state: StateFlow<CodexAccountUsageState>
        field = MutableStateFlow<CodexAccountUsageState>(
            CodexAccountUsageState.Unavailable,
        )

    init {
        scope.launch {
            var observedAccountKey: AccountKey? = null
            var observedAuth = false
            suspend fun handleUpdate(resolved: ResolvedUsageAuth) {
                val authState = resolved.authState
                val accountKey = (authState as? OpenAiAuthState.Authenticated)
                    ?.credentials
                    ?.accountKey(resolved.target)
                if (!observedAuth || accountKey != observedAccountKey) {
                    observedAuth = true
                    observedAccountKey = accountKey
                    state.value = when (authState) {
                        is OpenAiAuthState.Authenticated -> CodexAccountUsageState.Loading()
                        is OpenAiAuthState.Unavailable ->
                            CodexAccountUsageState.Unavailable
                    }
                }
                when (authState) {
                    is OpenAiAuthState.Authenticated ->
                        refresh(authState.credentials, accountKey!!, resolved.target)

                    is OpenAiAuthState.Unavailable -> operationMutex.withLock {
                        snapshotAccountKey = null
                        attemptAccountKeys.clear()
                    }
                }
            }
            when (source) {
                is UsageAuthSource.AuthStore -> source.store.state.collectLatest { authState ->
                    val target = (authState as? OpenAiAuthState.Authenticated)
                        ?.credentials
                        ?.let(source.targetForAccount)
                    handleUpdate(ResolvedUsageAuth(authState = authState, target = target))
                }

                is UsageAuthSource.Targets -> source.flow.collectLatest { target ->
                    val authState = if (target != null) {
                        OpenAiAuthState.Authenticated(target.toSubscriptionAuthState())
                    } else {
                        OpenAiAuthState.Unavailable.NotSelected
                    }
                    handleUpdate(ResolvedUsageAuth(authState = authState, target = target))
                }
            }
        }
    }

    override suspend fun refresh() {
        val resolved = source.current()
        when (val authState = resolved.authState) {
            is OpenAiAuthState.Authenticated ->
                refresh(authState.credentials, authState.credentials.accountKey(resolved.target), resolved.target)

            is OpenAiAuthState.Unavailable -> {
                state.value = CodexAccountUsageState.Unavailable
                operationMutex.withLock {
                    snapshotAccountKey = null
                    attemptAccountKeys.clear()
                }
            }
        }
    }

    @OptIn(ExperimentalUuidApi::class)
    override suspend fun createResetAttempt(creditId: String?): CodexRateLimitResetAttempt =
        operationMutex.withLock {
            val (auth, target) = requireAuthenticated()
            val accountKey = auth.accountKey(target)
            check(
                snapshotAccountKey == accountKey &&
                    state.value is CodexAccountUsageState.Available,
            ) {
                "Refresh Codex account usage before using a reset."
            }
            val attempt = CodexRateLimitResetAttempt(
                idempotencyKey = Uuid.generateV7().toString(),
                creditId = creditId?.takeIf(String::isNotBlank),
            )
            attemptAccountKeys.clear()
            attemptAccountKeys[attempt.idempotencyKey] = accountKey
            attempt
        }

    override suspend fun consumeResetAttempt(
        attempt: CodexRateLimitResetAttempt,
    ): CodexRateLimitResetOutcome =
        operationMutex.withLock {
            require(attempt.idempotencyKey.isNotBlank()) {
                "A reset attempt requires a non-blank idempotency key."
            }
            val (account, target) = requireAuthenticated()
            val accountKey = account.accountKey(target)
            check(attemptAccountKeys[attempt.idempotencyKey] == accountKey) {
                "This reset attempt does not belong to the current Codex account."
            }
            val previous = state.value.snapshotOrNull()
            check(previous != null && snapshotAccountKey == accountKey) {
                "Refresh Codex account usage before using a reset."
            }
            state.value = CodexAccountUsageState.Redeeming(previous, attempt)

            val response = try {
                client.consumeCodexRateLimitResetCredit(
                    request = CodexRateLimitResetConsumeRequest(
                        redeemRequestId = attempt.idempotencyKey,
                        creditId = attempt.creditId,
                    ),
                    expectedAccount = account,
                    target = target,
                ).getOrThrow()
            } catch (failure: CancellationException) {
                throw failure
            } catch (failure: Exception) {
                if (currentAccountKey() == accountKey) {
                    state.value = CodexAccountUsageState.Failed(
                        message = "Couldn't use the usage limit reset. ${openAiFailureSummary(failure, account.accessToken)}",
                        previous = previous,
                    )
                } else {
                    transitionToCurrentAuth()
                }
                throw failure
            }

            attemptAccountKeys.remove(attempt.idempotencyKey)
            val outcome = response.code.toOutcome()
            if (currentAccountKey() != accountKey) {
                transitionToCurrentAuth()
                return@withLock outcome
            }

            try {
                val snapshot = fetchSnapshot(target, account.accessToken)
                if (currentAccountKey() == accountKey) {
                    snapshotAccountKey = accountKey
                    state.value = CodexAccountUsageState.Available(snapshot)
                } else {
                    transitionToCurrentAuth()
                }
            } catch (failure: CancellationException) {
                throw failure
            } catch (failure: Exception) {
                if (currentAccountKey() == accountKey) {
                    state.value = CodexAccountUsageState.Failed(
                        message = "The reset result was received, but usage couldn't be refreshed. " +
                            openAiFailureSummary(failure, account.accessToken),
                        previous = previous,
                    )
                } else {
                    transitionToCurrentAuth()
                }
            }
            outcome
        }

    override fun close(): Unit = scope.cancel()

    private suspend fun refresh(
        account: OpenAiSubscriptionAuthState,
        accountKey: AccountKey,
        target: ProviderTarget?,
    ) {
        operationMutex.withLock {
            if (snapshotAccountKey != null && snapshotAccountKey != accountKey) {
                attemptAccountKeys.clear()
            }
            val previous = state.value.snapshotOrNull()
                ?.takeIf { snapshotAccountKey == accountKey }
            state.value = CodexAccountUsageState.Loading(previous)
            try {
                val snapshot = fetchSnapshot(target, account.accessToken)
                if (source.current().matches(account, accountKey)) {
                    snapshotAccountKey = accountKey
                    state.value = CodexAccountUsageState.Available(snapshot)
                } else {
                    transitionToCurrentAuth()
                }
            } catch (failure: CancellationException) {
                throw failure
            } catch (failure: Exception) {
                if (source.current().matches(account, accountKey)) {
                    state.value = CodexAccountUsageState.Failed(
                        message = "Couldn't load Codex account usage. ${openAiFailureSummary(failure, account.accessToken)}",
                        previous = previous,
                    )
                } else {
                    transitionToCurrentAuth()
                }
            }
        }
    }

    private suspend fun fetchSnapshot(target: ProviderTarget?, bearerToken: String): CodexAccountUsageSnapshot = coroutineScope {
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
                put(CodexAccountUsageSection.ResetCreditDetails, openAiFailureSummary(it, target?.bearerToken ?: bearerToken))
            }
            tokenUsage.exceptionOrNull()?.let {
                put(CodexAccountUsageSection.TokenUsage, openAiFailureSummary(it, target?.bearerToken ?: bearerToken))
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

    private fun requireAuthenticated(): Pair<OpenAiSubscriptionAuthState, ProviderTarget?> {
        val resolved = source.current()
        return when (val authState = resolved.authState) {
            is OpenAiAuthState.Authenticated -> authState.credentials to resolved.target
            is OpenAiAuthState.Unavailable ->
                throw IllegalStateException(authState.unavailableMessage())
        }
    }

    private fun currentAccountKey(): AccountKey? {
        val resolved = source.current()
        return (resolved.authState as? OpenAiAuthState.Authenticated)
            ?.credentials
            ?.accountKey(resolved.target)
    }

    private fun transitionToCurrentAuth() {
        val resolved = source.current()
        when (val authState = resolved.authState) {
            is OpenAiAuthState.Authenticated -> {
                if (authState.credentials.accountKey(resolved.target) != snapshotAccountKey) {
                    snapshotAccountKey = null
                    attemptAccountKeys.clear()
                    state.value = CodexAccountUsageState.Loading()
                }
            }

            is OpenAiAuthState.Unavailable -> {
                snapshotAccountKey = null
                attemptAccountKeys.clear()
                state.value = CodexAccountUsageState.Unavailable
            }
        }
    }
}

/**
 * Creates a live, account-isolated Codex usage store owned by this scope.
 *
 * Supply [targetForAccount] to route usage requests through a per-provider
 * [ProviderTarget] derived from the authenticated account.
 */
public fun CoroutineScope.ownedCodexAccountUsageStore(
    client: OpenAiClient,
    authStore: OpenAiAuthStore,
    targetForAccount: (OpenAiSubscriptionAuthState) -> ProviderTarget? = { null },
): CodexAccountUsageStore = CodexAccountUsageStoreImpl(
    client = client,
    source = UsageAuthSource.AuthStore(store = authStore, targetForAccount = targetForAccount),
    scope = CoroutineScope(coroutineContext + SupervisorJob(coroutineContext[kotlinx.coroutines.Job])),
)

/**
 * Creates a live, per-provider Codex usage store driven by [targetFlow] and owned
 * by this scope. Emitting `null` marks usage [CodexAccountUsageState.Unavailable].
 */
public fun CoroutineScope.ownedCodexAccountUsageStore(
    client: OpenAiClient,
    targetFlow: StateFlow<ProviderTarget?>,
): CodexAccountUsageStore = CodexAccountUsageStoreImpl(
    client = client,
    source = UsageAuthSource.Targets(flow = targetFlow),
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

private fun OpenAiSubscriptionAuthState.accountKey(target: ProviderTarget? = null): AccountKey =
    AccountKey(
        credentialId = credentialId?.takeIf(String::isNotBlank),
        accountId = accountId?.takeIf(String::isNotBlank),
        tokenFallback = accessToken.takeIf {
            credentialId.isNullOrBlank() && accountId.isNullOrBlank()
        },
        accountBaseUrl = target?.accountBaseUrl?.trimEnd('/')?.takeIf(String::isNotBlank),
    )

private fun ResolvedUsageAuth.matches(
    expectedAccount: OpenAiSubscriptionAuthState,
    expectedKey: AccountKey,
): Boolean =
    authState is OpenAiAuthState.Authenticated &&
        authState.credentials.accountKey(target) == expectedKey &&
        authState.credentials.accessToken == expectedAccount.accessToken

private data class AccountKey(
    val credentialId: String?,
    val accountId: String?,
    val tokenFallback: String?,
    val accountBaseUrl: String?,
)

private const val CodexRateLimitResetType: String = "codex_rate_limits"
private const val AvailableResetCreditStatus: String = "available"
