package io.github.stream29.kodex.app.sessioncatalog.contract

import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCompletionOutcome
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCwd
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentProviderConfig
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.SessionLifecycle
import kotlinx.serialization.Serializable
import kotlin.time.Instant

/**
 * Lightweight persisted Session summary that does not open its runtime.
 *
 * Render identity by [rootAgentId], an optional human label by [name],
 * and [lifecycle], [completionStatus], [hasError], [running], and [isActive] independently;
 * none implies another. Missing timestamps mean unavailable metadata, not an epoch value.
 *
 * @property rootAgentId Persisted root Agent ID uniquely addressing this Session.
 * @property cwd Current working location of the root Agent.
 * @property providerConfig Current provider configuration of the root Agent, without runtime state.
 * @property name Optional non-blank title; null renders as `Session <rootAgentId>`.
 * @property lifecycle Mutually exclusive Session container lifecycle (`Active | Scheduled | Archived`).
 * @property completionStatus Persisted manual completion outcome; independent of lifecycle and running.
 * @property hasError Whether the root Agent's current durable execution frontier is `Error`.
 * @throws IllegalArgumentException if the name is blank.
 */
@Serializable
public data class SessionCatalogEntry(
    public val rootAgentId: AgentId,
    public val cwd: AgentCwd,
    public val providerConfig: AgentProviderConfig,
    public val name: String? = null,
    /** Exact timestamp at index zero; null when that record is absent. */
    public val createdAt: Instant? = null,
    /** Latest persisted timestamp, also used for catalog activity ordering and relative labels. */
    public val updatedAt: Instant? = null,
    public val lifecycle: SessionLifecycle = SessionLifecycle.Active,
    public val completionStatus: AgentCompletionOutcome? = null,
    public val hasError: Boolean = false,
    /**
     * Root Agent runningTurn presence sampled when querying the catalog, not a live subscription.
     * Includes ordinary execution and manual compaction, not history operations or frontend waits.
     * Independent of frontend tabs, lifecycle, and owner residency; not a TTL eviction gate.
     * The default preserves existing callers; an RPC backend must supply its actual observation.
     */
    public val running: Boolean = false,
    /**
     * Backend Session owner residency sampled when querying the catalog, independently of [running].
     * An idle open Session is active; a frontend tab or an archived entry need not be.
     * This snapshot is not a keepalive or permission for later live access.
     */
    public val isActive: Boolean = false,
) {
    init {
        require(name == null || name.isNotBlank()) {
            "A Session catalog name must be null or non-blank."
        }
    }
}
