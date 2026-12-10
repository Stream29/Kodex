package io.github.stream29.kodex.app.runtimeconfiguration

import io.github.stream29.kodex.acp.contract.AcpClientConfig
import io.github.stream29.kodex.acp.contract.AcpConfigOption
import io.github.stream29.kodex.agentturn.contract.ControlsSnapshot
import io.github.stream29.kodex.agentturn.contract.TurnError
import io.github.stream29.kodex.app.settings.contract.ExecutionUnavailableReason
import io.github.stream29.kodex.app.settings.contract.ProviderCatalogEntry
import io.github.stream29.kodex.app.settings.contract.ProviderHealth
import io.github.stream29.kodex.app.settings.contract.ProviderProtocol
import io.github.stream29.kodex.openai.OpenAiModelId
import io.github.stream29.kodex.openai.ReasoningEffort
import io.github.stream29.kodex.openai.RequestUserInputMode
import io.github.stream29.kodex.openai.ServiceTier
import io.github.stream29.kodex.rpc.models.ReconfigureAgentExecutionResult
import io.github.stream29.kodex.rpc.models.TurnControlAccepted
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.emptyFlow

/**
 * Runtime-editable Responses values, not a complete settings snapshot or a writable settings store.
 *
 * [tier] is the owner's requested configuration, not the provider-reported
 * tier or proof that the current account can use it.
 */
public data class RuntimeConfiguration(
    public val model: OpenAiModelId,
    public val reasoning: ReasoningEffort,
    public val tier: ServiceTier,
    public val requestUserInputMode: RequestUserInputMode,
    public val providerId: String? = null,
)

/**
 * Polymorphic runtime-editable configuration bound to ONE exact Agent binding or New Session draft.
 */
public sealed interface RuntimeRunnerConfiguration {
    /** Built-in OpenAI/Responses runner configuration. */
    public data class Responses(
        public val providerId: String? = null,
        public val model: OpenAiModelId,
        public val reasoning: ReasoningEffort,
        public val tier: ServiceTier,
        public val requestUserInputMode: RequestUserInputMode,
        public val unavailableReason: ExecutionUnavailableReason.ProviderUnavailable? = null,
    ) : RuntimeRunnerConfiguration

    /** External ACP client runner configuration with dynamic config options. */
    public data class Acp(
        public val clientConfigId: String,
        public val clientName: String? = null,
        public val configOverrides: Map<String, String> = emptyMap(),
        /** Active or probed options; an empty list falls back to the client's cached options. */
        public val configOptions: List<AcpConfigOption> = emptyList(),
        public val unavailableReason: ExecutionUnavailableReason.AcpClientUnavailable? = null,
        public val probingOptions: Boolean = false,
        public val probeError: String? = null,
        public val online: Boolean = true,
        public val lastKnownConfigOptions: List<AcpConfigOption> = emptyList(),
    ) : RuntimeRunnerConfiguration

    /** Frontend-only state while the owner waits for a valid provider for this environment. */
    public data class Unselected(public val environmentId: String) : RuntimeRunnerConfiguration
}

/** Outcome of a configuration command. Transport failures and cancellation still propagate. */
public sealed interface RuntimeConfigurationResult {
    public data object Applied : RuntimeConfigurationResult
    public data class Rejected(
        public val rejection: ReconfigureAgentExecutionResult.Rejected,
        public val message: String,
    ) : RuntimeConfigurationResult
    public data class TurnRejected(public val error: TurnError) : RuntimeConfigurationResult
    public data class OutcomeUnknown(public val commandId: String) : RuntimeConfigurationResult
    public data object Closed : RuntimeConfigurationResult
}

/** A local/synchronous result or the v0.15 admission of an asynchronous switch. */
public sealed interface RuntimeConfigurationSubmission {
    public data class Immediate(public val result: RuntimeConfigurationResult) : RuntimeConfigurationSubmission
    public data class Accepted(public val receipt: TurnControlAccepted) : RuntimeConfigurationSubmission
}

/** Most recent local selection; retained after rejection or an unknown outcome. */
public data class RuntimeConfigurationDraft(
    public val commandId: String,
    public val selection: RuntimeMenuSelection,
)

/**
 * Read-only inputs and writes bound to ONE exact Agent binding or New Session draft.
 *
 * [runner] reads through that owner's current settings, never a child-maintained copy.
 * [providerCatalog] preserves provider and per-provider model order. Neither observation transfers
 * ownership of either source. The adapter must reject an invalidated target using its existing
 * identity/revision safeguards; it must never look up the currently selected owner to redirect a
 * delayed command.
 *
 * Writes transform the owner's latest complete settings, preserving cwd, thread and all unrelated
 * fields. Model configuration is one atomic 4-field update (`providerId`, `model`, `effort`, `tier`),
 * routing live switches through `switchLlm` in the host adapter when
 * needed. ACP configuration selects a client and its overrides together; mode and the synchronous
 * single-option ACP command are independent field updates. These suspend operations run
 * in the caller, not a durable application/owner queue. Failure reporting remains with the existing
 * host/adapter; ports do not expose raw RPC or stores.
 */
public interface RuntimeConfigurationDependencies {
    public val runner: StateFlow<RuntimeRunnerConfiguration>
    public val providerCatalog: StateFlow<List<ProviderCatalogEntry>>
    /** Pending workspace environment when present, otherwise the current workspace environment. */
    public val effectiveEnvironmentId: StateFlow<String>
        get() = MutableStateFlow("")
    /** Catalog with online status accounting for both the client and its host environment. */
    public val acpClients: StateFlow<List<AcpClientConfig>>
        get() = MutableStateFlow(emptyList())
    /** Latest authoritative queue snapshot; null before subscription or while reconnecting. */
    public val controlsSnapshot: StateFlow<ControlsSnapshot?>
        get() = MutableStateFlow(null)

    /** Settings and active ACP options, without workspace staging, defaults, or probe overlays. Null until refreshed after reconnect. */
    public val appliedRunner: StateFlow<RuntimeRunnerConfiguration?>
        get() = runner

    /** Live, non-replayed rejections for this exact owner. Keep the flow alive across reconnects. */
    public val turnErrors: Flow<TurnError>
        get() = emptyFlow()

    /**
     * Submit with the given client-generated ID. A live adapter must send it unchanged and return
     * the admission only; the ViewModel reconciles that ID against the independent projections above.
     * Draft adapters apply synchronously using the default dispatch.
     */
    public suspend fun submitConfiguration(
        commandId: String,
        selection: RuntimeMenuSelection,
    ): RuntimeConfigurationSubmission = RuntimeConfigurationSubmission.Immediate(
        when (selection) {
            is RuntimeMenuSelection.ResponsesModel ->
                updateModelConfiguration(selection.providerId, selection.model, selection.effort, selection.tier)
            is RuntimeMenuSelection.AcpConfiguration ->
                selectAcpConfiguration(selection.clientConfigId, selection.configOverrides)
            is RuntimeMenuSelection.AcpOption -> applyAcpConfigOption(selection.configId, selection.value)
            is RuntimeMenuSelection.QuestionsMode -> {
                updateRequestUserInputMode(selection.mode)
                RuntimeConfigurationResult.Applied
            }
        },
    )

    /**
     * Selects the explicit Responses tuple once from any runner state, without capability correction
     * or a new running-state lock.
     * @throws IllegalStateException The bound owner is stale, closed or unavailable.
     * @throws kotlinx.coroutines.CancellationException The caller or target wait was cancelled.
     * @throws Exception The bound owner's update failed; propagate the existing failure unchanged.
     */
    public suspend fun updateModelConfiguration(
        providerId: String?,
        model: OpenAiModelId,
        effort: ReasoningEffort,
        tier: ServiceTier,
    ): RuntimeConfigurationResult

    /** Selects the ACP client and its overrides once, including any workspace staged by the owner. */
    public suspend fun selectAcpConfiguration(
        clientConfigId: String,
        configOverrides: Map<String, String>,
    ): RuntimeConfigurationResult = throw UnsupportedOperationException("ACP provider selection is not bound to this owner.")

    /**
     * Updates only questions mode on the bound owner's latest settings.
     * @throws IllegalStateException The bound owner is stale, closed or unavailable.
     * @throws kotlinx.coroutines.CancellationException The caller or target wait was cancelled.
     * @throws Exception The bound owner's update failed; propagate the existing failure unchanged.
     */
    public suspend fun updateRequestUserInputMode(mode: RequestUserInputMode): Unit

    /**
     * Updates one dynamic ACP session config option (`configId -> value`).
     * @throws IllegalStateException The bound owner is stale, closed or unavailable.
     * @throws kotlinx.coroutines.CancellationException The caller or target wait was cancelled.
     * @throws Exception The bound owner's update failed; propagate the existing failure unchanged.
     */
    public suspend fun updateAcpConfigOption(configId: String, value: String): Unit

    /** Typed single-option result for the bound session; draft adapters may keep the legacy update. */
    public suspend fun applyAcpConfigOption(configId: String, value: String): RuntimeConfigurationResult {
        updateAcpConfigOption(configId, value)
        return RuntimeConfigurationResult.Applied
    }
}

/**
 * One model's menu capabilities. Both lists are nonempty in ViewModel-produced state.
 * Efforts retain the first matching ModelInfo's advertised order (including custom values); when
 * absent/empty they contain only the CURRENT configuration's effort. Tiers use the canonical
 * ModelInfo.availableServiceTiers order, always including Default; missing metadata gives Default.
 * Capability choices never correct the saved configuration, even when it is not among them.
 * Ultrafast requires its exact id in the metadata; a menu capability is not account entitlement.
 */
public data class RuntimeConfigurationModelOption(
    public val model: OpenAiModelId,
    public val efforts: List<ReasoningEffort>,
    public val tiers: List<ServiceTier>,
)

/**
 * One LLM-capable provider's menu branch (`Provider -> Model -> Effort -> Tier`).
 */
public data class RuntimeConfigurationProviderOption(
    public val providerId: String,
    public val label: String,
    public val protocol: ProviderProtocol,
    public val models: List<RuntimeConfigurationModelOption>,
    public val health: ProviderHealth = ProviderHealth.Active,
)

/**
 * Pure projection of runner configuration and multi-provider catalog, plus local lifecycle.
 *
 * - [providerOptions] lists LLM-capable providers in catalog order (distinct by provider ID, first wins).
 * - Each provider's [RuntimeConfigurationProviderOption.models] is distinct by slug in first-occurrence order;
 *   for the currently bound provider, the current model is included in a nonempty catalog even if unlisted.
 * - [modelOptions] reflects the active Responses provider's models (or the current Responses model alone
 *   when the binding is absent from the catalog). Otherwise it is empty.
 * - Only clients in [acpClients] matching [effectiveEnvironmentId] are eligible for the provider menu.
 *
 * [closed] freezes the last projection and emits no menu controls.
 */
public data class RuntimeConfigurationState(
    public val runner: RuntimeRunnerConfiguration,
    public val providerOptions: List<RuntimeConfigurationProviderOption> = emptyList(),
    public val modelOptions: List<RuntimeConfigurationModelOption> = emptyList(),
    public val closed: Boolean = false,
    public val executionConfigurationQueued: Boolean = false,
    public val effectiveEnvironmentId: String = "",
    public val acpClients: List<AcpClientConfig> = emptyList(),
    public val pendingConfigurationLabel: String? = configurationPendingLabel(executionConfigurationQueued, false),
    public val configurationDraft: RuntimeConfigurationDraft? = null,
    public val configurationFeedback: String? = null,
) {
    /** Active Responses tuple when [runner] is [RuntimeRunnerConfiguration.Responses], otherwise null. */
    public val responsesConfiguration: RuntimeConfiguration?
        get() = (runner as? RuntimeRunnerConfiguration.Responses)?.let {
            RuntimeConfiguration(
                model = it.model,
                reasoning = it.reasoning,
                tier = it.tier,
                requestUserInputMode = it.requestUserInputMode,
                providerId = it.providerId,
            )
        }
}

/**
 * Stable child of one exact settings owner. Commands/close are confined to the owner's dispatcher;
 * observations are collected there. Commands retain their supplied values across suspension/catalog changes;
 * they never resolve a replacement active owner or revalidate against a newer menu capability list.
 *
 * Every call independently invokes its one port once; pending feedback does not replace the applied
 * configuration. An admitted switch waits for persisted state, rejection, or an unconfirmed
 * dequeue. No retry, serialization queue, automatic correction or cancellation-as-business-failure is added. Concurrent calls
 * retain the bound owner's existing ordering/CAS policy, not a new component ordering authority.
 * Caller cancellation and component close cancel local waits. Backend acceptance is not rolled back.
 */
public interface RuntimeConfigurationViewModel : AutoCloseable {
    public val state: StateFlow<RuntimeConfigurationState>

    /** Polymorphic bottom-bar and config-panel controls projected from [state]; empty when closed. */
    public val controls: StateFlow<List<RuntimeMenuControl>>

    /**
     * Dispatches any typed leaf [selection] from [controls] once through the bound owner port.
     * After close, returns [RuntimeConfigurationResult.Closed] without invoking the port.
     */
    public suspend fun select(selection: RuntimeMenuSelection): RuntimeConfigurationResult

    /**
     * Submits the provider/model/effort/tier leaf tuple once; branch navigation does not call this.
     * A business rejection is returned as data; after close, no port is invoked.
     * @throws IllegalStateException The bound owner rejects a stale, closed or unavailable target.
     * @throws kotlinx.coroutines.CancellationException An active call's caller or local wait is cancelled.
     * @throws Exception The dependency update fails; propagated unchanged without retry/reporting.
     */
    public suspend fun updateModelConfiguration(
        providerId: String?,
        model: OpenAiModelId,
        effort: ReasoningEffort,
        tier: ServiceTier,
    ): RuntimeConfigurationResult

    /**
     * Submits mode alone once. After close, returns without invoking the port.
     * @throws IllegalStateException The bound owner rejects a stale, closed or unavailable target.
     * @throws kotlinx.coroutines.CancellationException An active call's caller or local wait is cancelled.
     * @throws Exception The dependency update fails; propagated unchanged without retry/reporting.
     */
    public suspend fun updateRequestUserInputMode(mode: RequestUserInputMode): Unit

    /**
     * Submits one ACP config option change once. After close, returns without invoking the port.
     * @throws IllegalStateException The bound owner rejects a stale, closed or unavailable target.
     * @throws kotlinx.coroutines.CancellationException An active call's caller or local wait is cancelled.
     * @throws Exception The dependency update fails; propagated unchanged without retry/reporting.
     */
    public suspend fun updateAcpConfigOption(configId: String, value: String): Unit

    /**
     * Idempotently freezes projection, clears [controls], stops local observation and cancels local command waits.
     * Does not close borrowed ports, Agent/Draft/binding or parent scope, and does not undo accepted
     * backend work. Owner-scope completion has the same effect.
     */
    public override fun close(): Unit
}
