package io.github.stream29.kodex.app.runtimeconfiguration

import io.github.stream29.kodex.acp.contract.AcpClientConfig
import io.github.stream29.kodex.acp.contract.AcpConfigOption
import io.github.stream29.kodex.app.settings.contract.ExecutionUnavailableReason
import io.github.stream29.kodex.app.settings.contract.ProviderCatalogEntry
import io.github.stream29.kodex.app.settings.contract.ProviderProtocol
import io.github.stream29.kodex.openai.ModelCatalogRowSource
import io.github.stream29.kodex.openai.ModelInfo
import io.github.stream29.kodex.openai.OpenAiModelId
import io.github.stream29.kodex.openai.ReasoningEffort
import io.github.stream29.kodex.openai.ServiceTier
import io.github.stream29.kodex.rpc.models.ReconfigureAgentExecutionResult
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow

/**
 * Derives base display labels for model picker rows from one provider's catalog.
 *
 * [rows] must contain one [ModelInfo] per [OpenAiModelId] in provider order, and this whole
 * input is the duplicate-counting scope. Each row carries its own slug and original display
 * name: IDs alone cannot determine names, and selectable options alone cannot determine
 * duplicates. A blank display name falls back to the slug value; non-blank names are equal only
 * by exact string match without trimming or case folding, and every label whose fallback name
 * occurs more than once becomes `name (slug)`. The result does not guarantee final uniqueness
 * after suffixing, and labels are presentation text rather than model identity.
 */
public expect fun modelPickerBaseLabels(rows: List<ModelInfo>): Map<OpenAiModelId, String>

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
        public val unavailableReason: ExecutionUnavailableReason.ProviderUnavailable? = null,
    ) : RuntimeRunnerConfiguration

    public data class Gemini(
        public val providerId: String,
        public val model: OpenAiModelId,
        public val reasoningEffort: ReasoningEffort? = null,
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
        public val frozenDefaultModel: String? = null,
    ) : RuntimeRunnerConfiguration

    /** Frontend-only state while the owner waits for a valid provider for this environment. */
    public data class Unselected(public val environmentId: String) : RuntimeRunnerConfiguration
}

/** Outcome of a configuration command. Transport failures and cancellation still propagate. */
public sealed interface RuntimeConfigurationResult {
    /** The requested configuration is already current. No command was submitted. */
    public data object Unchanged : RuntimeConfigurationResult
    /** Observed settings, not evidence of command attribution, continuation or a model response. */
    public data class Observed(public val settingsCommitIndex: Long) : RuntimeConfigurationResult
    public data object Applied : RuntimeConfigurationResult
    public data class Rejected(
        public val rejection: ReconfigureAgentExecutionResult.Rejected,
        public val message: String,
    ) : RuntimeConfigurationResult
    public data object Closed : RuntimeConfigurationResult
}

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
 * needed. ACP configuration selects a client and its overrides together; mode and the
 * single-option ACP command are independent field updates. Each write port accepts an explicit
 * `resume` flag (`true` to apply and continue the bound Agent; owners that cannot continue must
 * reject `resume = true`). Ports do not expose raw RPC or stores.
 */
public interface RuntimeConfigurationDependencies {
    public val runner: StateFlow<RuntimeRunnerConfiguration>
    public val canApplyAndResume: Boolean get() = false
    /** Bound sessions supply live options only while the configuration controls are displayed. */
    public val liveAcpConfigOptions: StateFlow<List<AcpConfigOption>>? get() = null
    public val providerCatalog: StateFlow<List<ProviderCatalogEntry>>
    /** Pending workspace environment when present, otherwise the current workspace environment. */
    public val effectiveEnvironmentId: StateFlow<String>
        get() = MutableStateFlow("")
    /** Catalog with online status accounting for both the client and its host environment. */
    public val acpClients: StateFlow<List<AcpClientConfig>>
        get() = MutableStateFlow(emptyList())

    /**
     * Selects the explicit Responses tuple once from any runner state, without capability correction
     * or a new running-state lock. When [resume] is `true`, applies and continues the bound Agent;
     * owners without continuation support must reject `resume = true`.
     * @throws UnsupportedOperationException [resume] is `true` on an owner that cannot continue.
     * @throws IllegalStateException The bound owner is stale, closed or unavailable.
     * @throws kotlinx.coroutines.CancellationException The caller or target wait was cancelled.
     * @throws Exception The bound owner's update failed; propagate the existing failure unchanged.
     */
    public suspend fun updateModelConfiguration(
        providerId: String?,
        model: OpenAiModelId,
        effort: ReasoningEffort,
        tier: ServiceTier,
        resume: Boolean,
    ): RuntimeConfigurationResult

    /**
     * Selects the ACP client and its overrides once, including any workspace staged by the owner.
     * When [resume] is `true`, applies and continues the bound Agent; owners without continuation
     * support must reject `resume = true`.
     */
    public suspend fun selectAcpConfiguration(
        clientConfigId: String,
        configOverrides: Map<String, String>,
        resume: Boolean,
    ): RuntimeConfigurationResult = throw UnsupportedOperationException("ACP provider selection is not bound to this owner.")

    /**
     * Selects the Gemini provider and model once, including any workspace staged by the owner.
     * When [resume] is `true`, applies and continues the bound Agent; owners without continuation
     * support must reject `resume = true`.
     */
    public suspend fun selectGeminiConfiguration(
        providerId: String,
        model: OpenAiModelId,
        reasoningEffort: ReasoningEffort?,
        resume: Boolean,
    ): RuntimeConfigurationResult =
        throw UnsupportedOperationException("Gemini provider selection is not bound to this owner.")

    /**
     * Applies one dynamic ACP session config option (`configId -> value`). When [resume] is `true`,
     * applies and continues the bound Agent; owners without continuation support must reject
     * `resume = true`.
     * @throws UnsupportedOperationException [resume] is `true` on an owner that cannot continue.
     * @throws IllegalStateException The bound owner is stale, closed or unavailable.
     * @throws kotlinx.coroutines.CancellationException The caller or target wait was cancelled.
     * @throws Exception The bound owner's update failed; propagate the existing failure unchanged.
     */
    public suspend fun applyAcpConfigOption(
        configId: String,
        value: String,
        resume: Boolean,
    ): RuntimeConfigurationResult

    /** Retries a failed options probe on a New Session draft only. */
    public fun retryAcpProbe(): Unit = throw UnsupportedOperationException("ACP probing is not bound to this owner.")
}

/**
 * One model's menu capabilities. Responses options have nonempty efforts and tiers; Gemini options
 * may have empty lists when only server default thinking is allowed (including user-configured IDs).
 * Exact advertised efforts and tiers are constrained by the provider protocol and row [source].
 * Missing capabilities do not inherit a saved value. A missing default requires explicit selection.
 * Capability choices never correct the saved configuration, even when it is not among them.
 * Ultrafast requires its exact id in the metadata; a menu capability is not account entitlement.
 */
public data class RuntimeConfigurationModelOption(
    public val model: OpenAiModelId,
    public val efforts: List<ReasoningEffort>,
    public val tiers: List<ServiceTier>,
    public val defaultEffort: ReasoningEffort? = null,
    public val label: String = model.value,
    public val source: ModelCatalogRowSource = ModelCatalogRowSource.Remote,
)

/**
 * One LLM-capable provider's menu branch (`Provider -> Model -> Effort -> Tier`).
 */
public data class RuntimeConfigurationProviderOption(
    public val providerId: String,
    public val label: String,
    public val protocol: ProviderProtocol,
    public val models: List<RuntimeConfigurationModelOption>,
    public val defaultModel: OpenAiModelId? = null,
    public val emptyReason: String? = null,
)

/**
 * Pure projection of runner configuration and multi-provider catalog, plus local lifecycle.
 *
 * - [providerOptions] lists LLM-capable providers in catalog order (distinct by provider ID, first wins).
 * - Each provider offers distinct executable models in catalog order. Missing saved values remain visible via [runner].
 * - Only clients in [acpClients] matching [effectiveEnvironmentId] are eligible for the provider menu.
 *
 * [closed] freezes the last projection and emits no menu controls.
 */
public data class RuntimeConfigurationState(
    public val runner: RuntimeRunnerConfiguration,
    public val providerOptions: List<RuntimeConfigurationProviderOption> = emptyList(),
    public val closed: Boolean = false,
    public val effectiveEnvironmentId: String = "",
    public val acpClients: List<AcpClientConfig> = emptyList(),
)

/**
 * Stable child of one exact settings owner. Commands/close are confined to the owner's dispatcher;
 * observations are collected there. Commands retain their supplied values across suspension/catalog changes;
 * they never resolve a replacement active owner or revalidate against a newer menu capability list.
 *
 * Every call independently invokes one port. The binding settles live writes; the ViewModel
 * does not mirror pending, applied, or rejected commands as presentation state. Concurrent calls
 * retain the bound owner's ordering/CAS policy. Closing the ViewModel cancels local waits;
 * backend acceptance is not rolled back.
 */
public interface RuntimeConfigurationViewModel : AutoCloseable {
    public val state: StateFlow<RuntimeConfigurationState>
    public val canApplyAndResume: Boolean get() = false

    /** Polymorphic bottom-bar and config-panel controls projected from [state]; empty when closed. */
    public val controls: StateFlow<List<RuntimeMenuControl>>

    /** Starts a menu selection in the ViewModel owner scope and reports failure through its owner. */
    public fun submit(selection: RuntimeMenuSelection, resume: Boolean): Unit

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
