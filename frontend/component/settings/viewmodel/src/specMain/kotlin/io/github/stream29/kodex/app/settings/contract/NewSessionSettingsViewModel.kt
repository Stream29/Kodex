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
 * Only exact, executable catalog rows appear in the menus. The saved value remains visible
 * even after a catalog refresh withdraws its capabilities. [pendingResponses] holds a model
 * awaiting an explicit effort when its catalog does not advertise a usable default.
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
    public val modelLabels: Map<OpenAiModelId, String> = emptyMap(),
    public val defaultEffort: ReasoningEffort? = null,
    /** A Gemini provider without Hydrogen awaits an explicit model before admission. */
    public val pendingGeminiId: String? = null,
    public val selectedProviderUnavailable: Boolean = false,
    public val active: Boolean = true,
    public val environments: List<EnvironmentDescriptor> = emptyList(),
    public val acpClients: List<AcpClientConfig> = emptyList(),
    public val reasoningOptions: List<ReasoningEffort> = emptyList(),
    public val serviceTierOptions: List<ServiceTier> = emptyList(),
    public val pendingResponses: PendingResponsesChoice? = null,
    public val pendingEnvironment: PendingDefaultEnvironment? = null,
    public val configuredModelIds: Set<OpenAiModelId> = emptySet(),
    public val catalogDiagnostic: String? = null,
    public val unavailableModelHint: String? = null,
    public val configuredModelHint: String? = null,
) {
    public val effectiveEnvironmentId: String?
        get() = if (pendingEnvironment == null) settings.defaultEnvironmentId else pendingEnvironment.environmentId

    init {
        require(revision >= 0) { "A New Session Settings revision must not be negative." }
        require(modelOptions.distinct().size == modelOptions.size) {
            "New Session Settings model options must be unique."
        }
    }
}

/**
 * A staged Responses choice held locally until the user completes a valid provider, model,
 * reasoning effort, and service tier tuple (e.g. when no remote default exists or a model has
 * no default reasoning effort).
 */
public data class PendingResponsesChoice(
    public val providerId: String,
    public val model: OpenAiModelId? = null,
    public val automatic: Boolean = false,
    public val reasoningEffort: ReasoningEffort? = null,
    public val serviceTier: ServiceTier? = null,
)

/** A frontend-only environment edit awaiting a Provider choice. Null ID means Automatic. */
public data class PendingDefaultEnvironment(public val environmentId: String?)

/**
 * Freeze the execution group or independent questions baseline on admission. The host queue
 * preserves unrelated settings on CAS and drains admitted work even after component close.
 */
public interface NewSessionDefaultsDependencies {
    /** Borrowed complete canonical defaults; no locally copied model defaults. */
    public val defaults: StateFlow<KodexNewSessionSettings>
    /** Borrowed per-provider isolated model catalogs; preserves ordering. */
    public val providerCatalogs: StateFlow<List<ProviderCatalogEntry>>
    /** Existing application-level failure authority, not a component-local error store. */
    public val environments: StateFlow<List<EnvironmentDescriptor>>? get() = null
    public val acpClients: StateFlow<List<AcpClientConfig>>? get() = null

    /** Admits the environment and provider together, so ACP defaults never have a mismatched host. */
    public fun admitExecutionDefaults(
        expected: KodexNewSessionSettings,
        environmentId: String?,
        providerConfig: AgentProviderSelection,
    ): Unit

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

    public fun updateDefaultEnvironment(expectedRevision: Long, environmentId: String?): Unit = Unit
    public fun selectAcpClient(expectedRevision: Long, clientConfigId: String): Unit

    /**
     * Admits the selected provider, effective environment and compatible model together.
     * @throws CancellationException if synchronous admission is cancelled.
     */
    public fun updateProvider(expectedRevision: Long, providerId: String?): Unit

    /**
     * Admits a model and its protocol defaults together.
     * @throws CancellationException if synchronous admission is cancelled.
     */
    public fun updateModel(expectedRevision: Long, model: OpenAiModelId): Unit

    /**
     * Admits an effort change against the execution group baseline. Null selects the Gemini server default.
     * @throws CancellationException if synchronous admission is cancelled.
     */
    public fun updateReasoningEffort(expectedRevision: Long, reasoningEffort: ReasoningEffort?): Unit

    /**
     * Admits a tier change against the execution group baseline.
     * @throws CancellationException if synchronous admission is cancelled.
     */
    public fun updateServiceTier(expectedRevision: Long, serviceTier: ServiceTier): Unit

    /** Acknowledges shared failure while active; closed child does nothing. */
    public fun dismissOperationFailure(): Unit

    /** Explicitly discards any staged environment or model choice without modifying persisted settings. */
    public fun cancelPending(): Unit

    /** Discards environment staging without closing the defaults owner. */
    public fun hidePage(): Unit

    override fun close(): Unit
}
