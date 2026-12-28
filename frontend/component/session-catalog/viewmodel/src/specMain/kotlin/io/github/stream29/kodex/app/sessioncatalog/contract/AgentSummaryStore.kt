package io.github.stream29.kodex.app.sessioncatalog.contract

import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.LlmConfig
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.Recorded
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.SessionLifecycle
import io.github.stream29.kodex.rpc.models.SubagentSummary
import kotlinx.coroutines.flow.StateFlow

/**
 * A changed table is committed before all synchronous observers are notified. The first failure
 * carries subsequent distinct failures as suppressed exceptions. The factory determines whether
 * this aggregate escapes the publishing operation. Equal tables never trigger a retry.
 */
public interface AgentSummaryStore {
    public val summaries: StateFlow<Map<AgentId, AgentSummary>>

    /**
     * Replays the current table synchronously before registration. Close the handle to unsubscribe.
     * @throws Throwable directly from initial replay, without registration or failure reporting.
     */
    public fun subscribe(observer: (Map<AgentId, AgentSummary>) -> Unit): AutoCloseable

    /** @throws Throwable if publication fails to notify observers and no handler returns normally. */
    public fun openTab(owner: Any, seed: AgentSummary): Unit

    /**
     * Registers each new tab owner and its seed in [entries] order, publishing once for the
     * whole batch. Each owner retains its summary independently of catalog ownership until
     * [closeTab] or [closeTabs], even if notification fails. Empty batches do nothing.
     * @throws Throwable if publication fails to notify observers and no handler returns normally.
     */
    public fun openTabs(entries: List<Pair<Any, AgentSummary>>): Unit

    /**
     * Retains the tab and metadata but makes execution facts unknown and rejects further writes
     * to this missing instance. Unknown owners and repeated reports have no effect.
     * @throws Throwable if notification fails without a normally returning handler.
     */
    public fun missing(owner: Any): Unit

    /** @throws Throwable if notification fails without a normally returning handler. */
    public fun closeTab(owner: Any): Unit

    /** @throws Throwable if notification fails without a normally returning handler. */
    public fun closeTabs(owners: Collection<Any>): Unit

    public fun bind(owner: Any, incarnation: Any): Unit

    /** @throws Throwable if notification fails without a normally returning handler. */
    public fun live(owner: Any, incarnation: Any, fields: AgentSummary): Unit

    /**
     * Marks the root and known members missing in one publication and returns their IDs.
     * @throws Throwable if notification fails without a normally returning handler.
     */
    public fun deleteRoot(id: AgentId): Set<AgentId>

    /** True only for a registered catalog that still holds every requested ID with a non-missing summary. */
    public fun holdsCatalogSummaries(owner: Any, ids: Collection<AgentId>): Boolean

    /** @throws Throwable if notification fails without a normally returning handler. */
    public fun releaseCatalog(owner: Any): Unit

    /** Obtain a ticket immediately before read or command I/O and close it on every exit. */
    public fun beginRead(): SummaryRead
}

/**
 * Valid from registration until close. Closed tickets ignore confirmations and accept no rows.
 * Confirm a successful command once on its original ticket. Confirmations require a present,
 * non-missing summary and cannot cross explicit absence or root deletion. Ordinary eviction
 * followed by reload is allowed. A supplied name or lifecycle (including explicit null)
 * is ordered independently by read start. Equal values count as observations; omissions do not.
 * A confirmation fences older reads of its field even across ordinary eviction. A conflicting
 * observation delivered since command start wins provisionally: success is not a server version.
 *
 * Both factories return null when no follow-up is needed. Otherwise hand off the returned
 * [SummaryRepair] before closing this ticket, read the target once and close the repair on
 * every exit. Overlapping observations or another in-flight ticket can require this read.
 * If notification throws, the store releases any repair it could not return.
 */
public interface SummaryRead : AutoCloseable {
    public val startSeq: Long

    /**
     * Returns accepted IDs. [missing] excludes rows from this batch without marking tabs missing.
     * @throws Throwable if notification fails without a normally returning handler.
     */
    public fun commit(rows: List<AgentSummary>, catalog: Any? = null, missing: Set<AgentId> = emptySet(), retained: Set<AgentId> = emptySet()): Set<AgentId>

    /**
     * Replaces the catalog only if every row is admissible. A closed ticket or a rejected
     * row leaves the previous page and summaries untouched. An admitted empty page clears it.
     * @throws Throwable if notification fails without a normally returning handler.
     */
    public fun commitPage(catalog: Any, rows: List<AgentSummary>): Boolean

    /**
     * Confirms the name sent by a successful rename. Pass the summary's [rootAtStart] after
     * taking this ticket and before sending, or null if unknown. Conflicting roots invalidate
     * the receipt. If ownership remains unknown only the follow-up read can supply a name.
     * @throws Throwable if notification fails without a normally returning handler.
     */
    public fun rename(id: AgentId, name: String, rootAtStart: AgentId?): SummaryRepair?

    /**
     * Confirms the returned lifecycle for the matching root even if the command changed nothing.
     * @throws Throwable if notification fails without a normally returning handler.
     */
    public fun lifecycle(id: AgentId, lifecycle: SessionLifecycle): SummaryRepair?
}

/** One-shot read for the original target and field only. Never creates a row or another repair. */
public interface SummaryRepair : AutoCloseable {
    /**
     * Consumes this ticket before publication. Only a malformed first result returns false:
     * the target and known roots must match, only roots have no parent, no agent is its own
     * parent, and lifecycle requires a root with a supplied lifecycle. True does not imply
     * publication: stale, closed and already consumed tickets have no effect.
     * @throws Throwable if notification fails without a normally returning handler.
     */
    public fun accept(found: TabLookup.Found): Boolean

    /** Releases an unused ticket, including on cancellation, NotFound or read failure. Idempotent. */
    public override fun close(): Unit
}

public fun SubagentSummary.summary(lifecycle: SessionLifecycle? = null): AgentSummary = AgentSummary(
    agentId, rootAgentId, Known(parentAgentId), Known(name), Known(cwd),
    lifecycle = if (parentAgentId != null || lifecycle != null) Known(lifecycle) else null,
    running = running, durablePosition = state.durablePosition, hasPendingAsk = hasPendingAsk,
    runnerKind = providerConfig.runnerKind(),
    clientConfigId = Known(
        when (val config = providerConfig) {
            is Recorded.Current -> when (val value = config.value) {
                is LlmConfig.Acp -> value.clientConfigId
                is LlmConfig.Responses, is LlmConfig.Gemini -> null
            }
            is Recorded.Legacy -> null
        },
    ),
    updatedAt = Known(updatedAt), createdAt = Known(createdAt), online = online,
)

/** Publishing operations throw the aggregate observer failure after notifying all observers. */
public expect fun createAgentSummaryStore(): AgentSummaryStore

/**
 * Publishing operations deliver the aggregate once to [onObserverFailure] after notifying all
 * observers and return their normal result. Initial subscription replay is not intercepted.
 * The handler runs under the store lock and must not block, reenter the store or throw.
 * If it throws, the publishing operation throws the original failure with the handler failure
 * suppressed unless both are the same object.
 */
public expect fun createAgentSummaryStore(onObserverFailure: (Throwable) -> Unit): AgentSummaryStore
