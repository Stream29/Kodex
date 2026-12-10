package io.github.stream29.kodex.app.settings.contract

import io.github.stream29.kodex.acp.contract.AcpClientConfig
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentProviderSelection
import io.github.stream29.kodex.cli.settings.KodexNewSessionSettings
import io.github.stream29.kodex.env.protocol.EnvironmentDescriptor
import io.github.stream29.kodex.openai.*
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.StateFlow

/**
 * Canonical persisted defaults, not a current draft or existing Session's configuration.
 * Responses model choices
 * dynamically reflect the selected provider's [ProviderCatalogEntry.models] plus the missing
 * current model; reasoning uses None/Minimal/Low/Medium/High/XHigh/Max, tier and questions
 * use enum entries. Stored custom effort remains displayable.
 * [revision] advances on persisted or staged changes, never for catalog-only changes.
 * [active] false disables all fields/menus, retaining the last projection for passive display.
 *
 * @throws IllegalArgumentException if revision is negative or Responses model options are invalid.
 */
public data class NewSessionSettingsState(
    public val revision: Long,
    public val settings: KodexNewSessionSettings,
    public val providerOptions: List<ProviderSummary> = emptyList(),
    public val modelOptions: List<OpenAiModelId>,
    public val selectedProviderUnavailable: Boolean = false,
    public val active: Boolean = true,
    public val environments: List<EnvironmentDescriptor> = emptyList(),
    public val acpClients: List<AcpClientConfig> = emptyList(),
    public val pendingEnvironment: PendingDefaultEnvironment? = null,
) {
    public val effectiveEnvironmentId: String?
        get() = if (pendingEnvironment == null) settings.defaultEnvironmentId else pendingEnvironment.environmentId

    init {
        require(revision >= 0) { "A New Session Settings revision must not be negative." }
        require(modelOptions.distinct().size == modelOptions.size) {
            "New Session Settings model options must be unique."
        }
        val responses = settings.providerConfig as? AgentProviderSelection.Responses
        require(responses == null || responses.model in modelOptions) { "The default New Session model must be selectable." }
    }
}

/** A frontend-only environment edit awaiting a Provider choice. Null ID means Automatic. */
public data class PendingDefaultEnvironment(public val environmentId: String?)

/**
 * Typed field-admission ports, bound by the host to the original independent defaults queue.
 * Each admission freezes its `expected` field baseline and requested value before returning (true when
 * admitted, false when rejected for expired ownership/queue/field baseline); accepted work survives
 * component close. Adapter CAS merges only that field with latest backend settings and preserves
 * title/toolRouting/context/MCP and other fields. No optimistic persisted projection.
 */
public interface NewSessionDefaultsDependencies {
    /** Borrowed complete canonical defaults; no locally copied model defaults. */
    public val defaults: StateFlow<KodexNewSessionSettings>
    /** Borrowed per-provider isolated model catalogs; preserves ordering. */
    public val providerCatalogs: StateFlow<List<ProviderCatalogEntry>>
    /** Existing application-level failure authority, not a component-local error store. */
    public val operationFailure: StateFlow<Boolean>
    public val environments: StateFlow<List<EnvironmentDescriptor>>? get() = null
    public val acpClients: StateFlow<List<AcpClientConfig>>? get() = null

    /** Admits the environment and provider together, so ACP defaults never have a mismatched host. */
    public fun admitExecutionDefaults(
        expected: KodexNewSessionSettings,
        environmentId: String?,
        providerConfig: AgentProviderSelection,
    ): Boolean = false

    /**
     * Freezes the model field baseline and admits into the host queue.
     * @throws CancellationException if synchronous admission is cancelled.
     * @throws Exception if synchronous admission fails.
     */
    public fun admitModel(expected: OpenAiModelId, requested: OpenAiModelId): Boolean

    /**
     * Freezes the effort field baseline; fixed UI choices do not constrain programmatic stored values.
     * @throws CancellationException if synchronous admission is cancelled.
     * @throws Exception if synchronous admission fails.
     */
    public fun admitReasoningEffort(expected: ReasoningEffort, requested: ReasoningEffort): Boolean

    /**
     * Freezes the tier field baseline.
     * @throws CancellationException if synchronous admission is cancelled.
     * @throws Exception if synchronous admission fails.
     */
    public fun admitServiceTier(expected: ServiceTier, requested: ServiceTier): Boolean

    /**
     * Freezes the questions field baseline.
     * @throws CancellationException if synchronous admission is cancelled.
     * @throws Exception if synchronous admission fails.
     */
    public fun admitRequestUserInputMode(
        expected: RequestUserInputMode,
        requested: RequestUserInputMode,
    ): Boolean

    /** Records synchronous non-cancellation failure in shared authority; must not throw. */
    public fun reportFailure(failure: Throwable): Unit

    /** Acknowledges the existing shared failure; must not throw. */
    public fun dismissFailure(): Unit
}

/**
 * Defaults state owner. All field commands check active/current revision before invoking
 * their typed field port with a frozen field baseline; stale/closed commands are no-ops.
 */
public interface NewSessionSettingsViewModel : AutoCloseable {
    public val state: StateFlow<NewSessionSettingsState>
    /** Borrowed failure projection; host should render it once or disable this panel's banner. */
    public val operationFailure: StateFlow<Boolean>

    public fun updateDefaultEnvironment(expectedRevision: Long, environmentId: String?): Unit = Unit
    public fun selectAcpClient(expectedRevision: Long, clientConfigId: String): Unit

    /**
     * Admits the selected Responses provider, effective environment and compatible model together.
     * @throws CancellationException if synchronous admission is cancelled.
     */
    public fun updateProvider(expectedRevision: Long, providerId: String?): Unit

    /**
     * Admits a model change against the current field baseline.
     * @throws CancellationException if synchronous admission is cancelled.
     */
    public fun updateModel(expectedRevision: Long, model: OpenAiModelId): Unit

    /**
     * Admits an effort change against the current field baseline.
     * @throws CancellationException if synchronous admission is cancelled.
     */
    public fun updateReasoningEffort(expectedRevision: Long, reasoningEffort: ReasoningEffort): Unit

    /**
     * Admits a tier change against the current field baseline.
     * @throws CancellationException if synchronous admission is cancelled.
     */
    public fun updateServiceTier(expectedRevision: Long, serviceTier: ServiceTier): Unit

    /**
     * Admits a questions change against the current field baseline.
     * @throws CancellationException if synchronous admission is cancelled.
     */
    public fun updateRequestUserInputMode(expectedRevision: Long, mode: RequestUserInputMode): Unit

    /** Acknowledges shared failure while active; closed child does nothing. */
    public fun dismissOperationFailure(): Unit

    /** Discards environment staging without closing the defaults owner. */
    public fun hidePage(): Unit

    override fun close(): Unit
}
