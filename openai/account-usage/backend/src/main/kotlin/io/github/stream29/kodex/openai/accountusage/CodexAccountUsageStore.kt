package io.github.stream29.kodex.openai.accountusage

import kotlinx.coroutines.flow.StateFlow

/**
 * Observable, non-persistent usage for the currently authenticated Codex account.
 *
 * Switching accounts must not expose the previous account's snapshot or use
 * it to authorize a reset. This store owns its observation and refresh work,
 * not the injected OpenAI client.
 */
public interface CodexAccountUsageStore : AutoCloseable {
    /**
     * Latest account-isolated state. Loading and failure may retain a previous
     * snapshot only for the same account; an unavailable account has none.
     */
    public val state: StateFlow<CodexAccountUsageState>

    /**
     * Joins the current account's in-flight load (including prefetch), or
     * starts one. Returns that load's Available or Failed, not a later [state].
     * An account switch redirects waiters to the new account; closing the
     * store returns [CodexAccountUsageRefreshResult.Closed]. Cancelling a
     * caller stops only its wait, not the shared load.
     *
     * A mandatory usage failure retains only a same-account previous snapshot.
     * An optional section failure preserves mandatory usage and is recorded in
     * [CodexAccountUsageSnapshot.unavailableSections].
     */
    public suspend fun refresh(): CodexAccountUsageRefreshResult

    /**
     * Consumes only [creditId] from the current account's Available snapshot.
     * Validation and submission form one operation with a fresh upstream
     * idempotency key. A failed submission is never replayed.
     *
     * A definitive result survives a failed follow-up refresh, account switch
     * or store closure. Only the same account may retain the prior snapshot
     * while redeeming or on failure.
     *
     * @throws IllegalArgumentException if [creditId] is blank.
     * @throws CodexUsageResetNotAvailableException before submission if the
     * store is closed, usage is not Available, or the current account's loaded
     * reset credit details do not include [creditId].
     */
    public suspend fun consumeReset(creditId: String): CodexRateLimitResetOutcome

    /** Stops owned observation/refresh work without closing injected dependencies. */
    override fun close()
}

/** Terminal receipt of one [CodexAccountUsageStore.refresh] call. */
public sealed interface CodexAccountUsageRefreshResult {
    /** The store was retired before it could provide a result. */
    public data object Closed : CodexAccountUsageRefreshResult
}

/** Loading and operation state for the current Codex account usage snapshot. */
public sealed interface CodexAccountUsageState {
    /** A snapshot is being loaded; [previous] remains account-safe fallback data when present. */
    public data class Loading(
        public val previous: CodexAccountUsageSnapshot? = null,
    ) : CodexAccountUsageState

    /** All mandatory usage data was loaded. */
    public data class Available(
        public val snapshot: CodexAccountUsageSnapshot,
    ) : CodexAccountUsageState, CodexAccountUsageRefreshResult

    /**
     * The latest request failed.
     * @property previous `null` when there is no same-account snapshot to retain.
     */
    public data class Failed(
        public val message: String,
        public val previous: CodexAccountUsageSnapshot? = null,
    ) : CodexAccountUsageState, CodexAccountUsageRefreshResult

    /** A reset is being submitted with a same-account snapshot. */
    public data class Redeeming(
        public val snapshot: CodexAccountUsageSnapshot,
    ) : CodexAccountUsageState
}

/** Returns the same-account snapshot retained by a usage state, when one exists. */
public fun CodexAccountUsageState.snapshotOrNull(): CodexAccountUsageSnapshot? =
    when (this) {
        is CodexAccountUsageState.Available -> snapshot
        is CodexAccountUsageState.Failed -> previous
        is CodexAccountUsageState.Loading -> previous
        is CodexAccountUsageState.Redeeming -> snapshot
    }

/** The store rejected the reset before sending any consumption request upstream. */
public class CodexUsageResetNotAvailableException(message: String) : Exception(message)
