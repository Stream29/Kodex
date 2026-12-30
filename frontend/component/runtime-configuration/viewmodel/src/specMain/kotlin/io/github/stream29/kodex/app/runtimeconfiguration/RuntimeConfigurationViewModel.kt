package io.github.stream29.kodex.app.runtimeconfiguration

import io.github.stream29.kodex.acp.contract.AcpClientConfig
import io.github.stream29.kodex.acp.contract.AcpConfigOption
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.FixedLegacyResponses
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.LlmConfig
import io.github.stream29.kodex.app.settings.contract.ExecutionUnavailableReason
import io.github.stream29.kodex.app.settings.contract.LlmAdmission
import io.github.stream29.kodex.app.settings.contract.ProviderCatalogEntry
import io.github.stream29.kodex.app.settings.contract.ProviderProtocol
import io.github.stream29.kodex.openai.ModelCatalogRowSource
import io.github.stream29.kodex.openai.ModelInfo
import io.github.stream29.kodex.openai.OpenAiModelId
import io.github.stream29.kodex.openai.ReasoningEffort
import io.github.stream29.kodex.openai.ServiceTier
import io.github.stream29.kodex.rpc.models.ReconfigureAgentExecutionResult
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

/** Projects one LLM-capable provider catalog snapshot into a menu branch model. */
public expect fun ProviderCatalogEntry.toRuntimeProviderOption(
    forTitle: Boolean = false,
): RuntimeConfigurationProviderOption

/**
 * Polymorphic runtime-editable configuration bound to ONE exact Agent binding or New Session draft.
 * Each branch wraps a complete [LlmConfig] value; availability, online, snapshot and probe fields
 * are independent display state.
 */
public sealed interface RuntimeRunnerConfiguration {
    /** Built-in Responses (Codex or DeepSeek) configuration. */
    public data class Responses(
        public val config: LlmConfig.Responses,
    ) : RuntimeRunnerConfiguration

    /** Built-in Gemini configuration. */
    public data class Gemini(
        public val config: LlmConfig.Gemini,
    ) : RuntimeRunnerConfiguration

    /** External ACP client configuration with dynamic config options and independent probe/online state. */
    public data class Acp(
        public val config: LlmConfig.Acp,
        public val clientName: String? = null,
        /** Active or probed options; an empty list falls back to last-known or client cached options. */
        public val configOptions: List<AcpConfigOption> = emptyList(),
        public val unavailableReason: ExecutionUnavailableReason.AcpClientUnavailable? = null,
        public val probingOptions: Boolean = false,
        public val probeError: String? = null,
        public val online: Boolean = true,
        public val lastKnownConfigOptions: List<AcpConfigOption> = emptyList(),
        public val frozenDefaultModel: String? = null,
    ) : RuntimeRunnerConfiguration

    /** Pre-family Responses history kept readable; eligibility comes from the same-frame catalog snapshot. */
    public data class LegacyResponses(
        public val legacy: FixedLegacyResponses,
    ) : RuntimeRunnerConfiguration

    /** Unresolved followed legacy default retaining original model, effort/tier text, and admission result. */
    public data class UnresolvedLegacyDefault(
        public val providerId: String,
        public val model: OpenAiModelId,
        public val effortLabel: String,
        public val tierLabel: String? = null,
        public val admission: LlmAdmission<LlmConfig.Responses>,
    ) : RuntimeRunnerConfiguration {
        init {
            require(providerId.isNotBlank()) { "providerId must not be blank." }
            require(admission !is LlmAdmission.Ready) {
                "Resolved legacy defaults must use RuntimeRunnerConfiguration.Responses."
            }
        }
    }

    /** Frontend-only state while the owner waits for a valid selection for this environment. */
    public data class Unselected(public val environmentId: String) : RuntimeRunnerConfiguration
}

/** Single atomic frame bundling runner, provider catalog, effective environment, and ACP clients. */
public data class RuntimeConfigurationInput(
    public val runner: RuntimeRunnerConfiguration,
    public val providerCatalog: List<ProviderCatalogEntry> = emptyList(),
    public val effectiveEnvironmentId: String = "",
    public val acpClients: List<AcpClientConfig> = emptyList(),
)

/** Outcome of a configuration command. Transport failures and cancellation still propagate. */
public sealed interface RuntimeConfigurationResult {
    /** The requested configuration is already current. No command was submitted. */
    public data object Unchanged : RuntimeConfigurationResult
    /** Observed settings, not evidence of command attribution, continuation or a model response. */
    public data class Observed(public val settingsCommitIndex: Long) : RuntimeConfigurationResult
    public data object Applied : RuntimeConfigurationResult
    /**
     * Durable `A70 switchResult` outcome that took effect locally only; never proves target
     * takeover or task completion. When [blocked] is `true`, unfinished work is retained and the
     * target has not taken over.
     */
    public data class LocalApplied(
        public val settingsCommitIndex: Long? = null,
        public val unchanged: Boolean = false,
        public val blocked: Boolean = false,
        public val notice: String,
    ) : RuntimeConfigurationResult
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
 * Every selection commits one complete [LlmConfig] value, preserving cwd, thread and all unrelated
 * fields. Live switches route through `switchLlm` in the host adapter when needed. When [resume]
 * is `true`, applies and continues the bound Agent; owners without continuation support must
 * reject `resume = true`. Ports do not expose raw RPC or stores.
 */
public interface RuntimeConfigurationDependencies {
    /** Single same-frame source carrying runner, catalog, effective environment, and ACP clients. */
    public val input: StateFlow<RuntimeConfigurationInput>
    public val canApplyAndResume: Boolean get() = false
    /** Bound sessions supply live options only while the configuration controls are displayed. */
    public val liveAcpConfigOptions: StateFlow<List<AcpConfigOption>>? get() = null

    /**
     * Selects one complete [config] once from any runner state, without capability correction
     * or a new running-state lock. When [resume] is `true`, applies and continues the bound Agent;
     * owners without continuation support must reject `resume = true`.
     * @throws UnsupportedOperationException [resume] is `true` on an owner that cannot continue.
     * @throws IllegalStateException The bound owner is stale, closed or unavailable.
     * @throws kotlinx.coroutines.CancellationException The caller or target wait was cancelled.
     * @throws Exception The bound owner's update failed; propagate the existing failure unchanged.
     */
    public suspend fun select(
        config: LlmConfig,
        resume: Boolean,
    ): RuntimeConfigurationResult

    /** Retries a failed options probe on a New Session draft only. */
    public fun retryAcpProbe(): Unit = throw UnsupportedOperationException("ACP probing is not bound to this owner.")
}

/**
 * One model's menu capabilities. Responses options have nonempty [efforts] and list only
 * recognized special [tiers] (empty when only standard routing is supported). Gemini options
 * may have empty [efforts] when only server default thinking is allowed (including user-configured IDs).
 * Exact advertised efforts and tiers are constrained by the provider protocol and row [source].
 * Missing capabilities do not inherit a saved value. A missing default requires explicit selection.
 * Capability choices never correct the saved configuration, even when it is not among them.
 * Ultrafast requires its exact id in the metadata; a menu capability is not account entitlement.
 */
public data class RuntimeConfigurationModelOption(
    public val model: OpenAiModelId,
    public val efforts: List<ReasoningEffort.Known>,
    public val tiers: List<ServiceTier>,
    public val defaultEffort: ReasoningEffort? = null,
    public val label: String = model.value,
    public val source: ModelCatalogRowSource = ModelCatalogRowSource.Remote,
    /** Unoverridden Gemini remote default hint; unaffected by user default rules or clears. */
    public val serverDefaultHint: ReasoningEffort? = null,
    /** Effective user-rule default effort for menu initial focus when no current selection exists. */
    public val userDefaultEffort: ReasoningEffort.Known? = null,
)

/**
 * One LLM-capable provider's menu branch.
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
    /** Same-frame static admission for cloud runners; `null` for ACP, unselected, or settings-only width checks. */
    public val runnerAdmission: LlmAdmission<LlmConfig.Structured>? = null,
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

    /** Starts a menu selection or action in the ViewModel owner scope and reports failure through its owner. */
    public fun submit(selection: RuntimeMenuSelection, resume: Boolean): Unit

    /**
     * Dispatches any typed leaf [selection] from [controls] once through the bound owner port.
     * After close, returns [RuntimeConfigurationResult.Closed] without invoking the port.
     */
    public suspend fun select(selection: RuntimeMenuSelection): RuntimeConfigurationResult

    /**
     * Idempotently freezes projection, clears [controls], stops local observation and cancels local command waits.
     * Does not close borrowed ports, Agent/Draft/binding or parent scope, and does not undo accepted
     * backend work. Owner-scope completion has the same effect.
     */
    public override fun close(): Unit
}
