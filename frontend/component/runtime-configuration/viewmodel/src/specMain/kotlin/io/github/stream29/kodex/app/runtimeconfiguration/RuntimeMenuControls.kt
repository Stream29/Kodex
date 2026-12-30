package io.github.stream29.kodex.app.runtimeconfiguration

import io.github.stream29.kodex.acp.contract.AcpClientConfig
import io.github.stream29.kodex.acp.contract.AcpConfigOptionMetadata
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.LlmConfig
import io.github.stream29.kodex.openai.ReasoningEffort
import io.github.stream29.kodex.openai.ServiceTier

/**
 * Typed leaf selection or action emitted from any [RuntimeMenuControl].
 * Dispatched through [RuntimeConfigurationViewModel.select] or [RuntimeConfigurationViewModel.submit]
 * without leaking host callbacks into state.
 */
public sealed interface RuntimeMenuSelection {
    /** Complete runner configuration committed atomically from a leaf selection. */
    public data class Configure(public val config: LlmConfig) : RuntimeMenuSelection

    /** Retry discovery for the selected draft client's options; performs no configuration write. */
    public data object RetryAcpProbe : RuntimeMenuSelection
}

/**
 * Lazy cascade menu node used by [RuntimeMenuControl.Cascade].
 * Keys preserve domain identity across updates; branch navigation never writes.
 */
public sealed interface RuntimeMenuOption {
    public val key: Any
    public val label: String
    public val selected: Boolean
    public val enabled: Boolean

    /** Submenu branch whose children are evaluated lazily when opened. */
    public data class Branch(
        override val key: Any,
        override val label: String,
        override val selected: Boolean,
        public val initialChildKey: Any,
        public val children: () -> List<RuntimeMenuOption>,
        override val enabled: Boolean = true,
        public val description: String? = null,
    ) : RuntimeMenuOption

    /** Selectable leaf entry carrying a typed [selection] payload. */
    public data class Leaf(
        override val key: Any,
        override val label: String,
        override val selected: Boolean,
        public val selection: RuntimeMenuSelection,
        public val description: String? = null,
        override val enabled: Boolean = true,
    ) : RuntimeMenuOption
}

/** Single selectable choice inside a flat [RuntimeMenuControl.Picker]. */
public data class RuntimePickerChoice(
    public val key: String,
    public val label: String,
    public val selected: Boolean,
    public val selection: RuntimeMenuSelection,
    public val description: String? = null,
    public val enabled: Boolean = true,
)

/**
 * Bottom-bar and config-panel controls for runner configuration.
 */
public sealed interface RuntimeMenuControl {
    public val id: String
    public val fieldLabel: String
    public val triggerLabel: String
    public val enabled: Boolean

    public companion object {
        public const val ProviderModelId: String = "provider_model"
    }

    /**
     * Multi-level cascading menu trigger.
     *
     * @property modelSummary Read-only model or ACP option summary, prefixed with the bound provider
     *   or client name and ` / ` when available. Names include generated ChatGPT OAuth labels.
     *   Adds no binding ID or status. `null` without a summary body, including unselected bindings
     *   and unavailable or offline ACP clients. Display only; do not parse for selection.
     * @property offline Whether the current trigger represents an offline ACP client binding
     *   (unavailable takes precedence, so `offline` is `false` when unavailable).
     */
    public data class Cascade(
        override val id: String,
        override val fieldLabel: String,
        override val triggerLabel: String,
        public val roots: List<RuntimeMenuOption>,
        override val enabled: Boolean = roots.isNotEmpty(),
        public val warning: Boolean = false,
        public val warningDetail: String? = null,
        public val modelSummary: String? = null,
        public val offline: Boolean = false,
    ) : RuntimeMenuControl

    /** Single-level flat option picker trigger. */
    public data class Picker(
        override val id: String,
        override val fieldLabel: String,
        override val triggerLabel: String,
        public val choices: List<RuntimePickerChoice>,
        public val category: String? = null,
        override val enabled: Boolean = choices.isNotEmpty(),
    ) : RuntimeMenuControl
}

/** Pure projection from [RuntimeConfigurationState] to polymorphic [RuntimeMenuControl] triggers. */
public expect fun projectRuntimeMenuControls(state: RuntimeConfigurationState): List<RuntimeMenuControl>

/**
 * Pure projection of complete [LlmConfig] menu branches shared by runtime controls and settings.
 *
 * When [allowOfflineAcp] is true (shared settings), offline ACP clients remain selectable and
 * navigate via cached options; empty option lists still emit an empty-override leaf.
 * Callers own surrounding choices such as inherit/unset or retry-probe actions.
 */
public expect fun projectLlmConfigMenuOptions(
    active: LlmConfig?,
    providerOptions: List<RuntimeConfigurationProviderOption>,
    acpClients: List<AcpClientConfig> = emptyList(),
    allowOfflineAcp: Boolean = false,
): List<RuntimeMenuOption>

/** One selectable choice (follow client or explicit value) inside an [AcpDefaultDimension]. */
public data class AcpDefaultChoice(
    public val key: String,
    public val label: String,
    public val value: String?,
    public val selected: Boolean,
    public val description: String? = null,
)

/** One declared selectable dimension in a fixed ACP client's resource defaults editor. */
public data class AcpDefaultDimension(
    public val optionId: String,
    public val fieldLabel: String,
    public val selectedKey: String,
    public val outOfTable: Boolean,
    public val choices: List<AcpDefaultChoice>,
)

/** One saved resource default whose dimension is absent or hidden in the current option table. */
public data class AcpUnknownDefault(
    public val optionId: String,
    public val value: String,
    public val label: String,
    public val reason: String,
    public val disabledForAgy: Boolean = false,
)

/**
 * Reusable resource-default projection for a single fixed ACP client, sharing option filtering,
 * model-first ordering, choice disambiguation, and out-of-table handling with [projectRuntimeMenuControls]
 * without merging resource defaults with session `LlmConfig.Acp` overrides or frozen values.
 */
public data class AcpClientDefaultsProjection(
    public val dimensions: List<AcpDefaultDimension>,
    public val unknownDefaults: List<AcpUnknownDefault>,
)

/** Projects a fixed ACP client's declared selectable options and sparse resource [defaults]. */
public expect fun projectAcpClientDefaults(
    options: List<AcpConfigOptionMetadata>,
    defaults: Map<String, String>,
    isAgy: Boolean = false,
    launchChanged: Boolean = false,
    choiceButtonText: ((String) -> String)? = null,
): AcpClientDefaultsProjection

/** Adapts flat picker choices into leaf [RuntimeMenuOption] entries for unified menu renderers. */
public expect fun RuntimeMenuControl.Picker.toMenuOptions(): List<RuntimeMenuOption.Leaf>

/** Formats the built-in Responses model trigger label (omits standard routing suffix when [tier] is null). */
public expect fun formatResponsesTriggerLabel(
    providerLabel: String?,
    showProviderPrefix: Boolean,
    modelLabel: String,
    reasoning: ReasoningEffort.Known,
    tier: ServiceTier? = null,
): String
