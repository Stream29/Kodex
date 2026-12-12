package io.github.stream29.kodex.app.runtimeconfiguration

import io.github.stream29.kodex.app.settings.contract.ExecutionUnavailableReason
import io.github.stream29.kodex.openai.OpenAiModelId
import io.github.stream29.kodex.openai.ReasoningEffort
import io.github.stream29.kodex.openai.RequestUserInputMode
import io.github.stream29.kodex.openai.ServiceTier

/**
 * Typed leaf selection emitted when the operator chooses a value from any [RuntimeMenuControl].
 * Dispatched through [RuntimeConfigurationViewModel.select] without leaking host callbacks into state.
 */
public sealed interface RuntimeMenuSelection {
    /** Atomic 4-tuple selection for the built-in Responses runner (`Provider -> Model -> Effort -> Tier`). */
    public data class ResponsesModel(
        public val providerId: String?,
        public val model: OpenAiModelId,
        public val effort: ReasoningEffort,
        public val tier: ServiceTier,
    ) : RuntimeMenuSelection

    /** Questions policy (`RequestUserInputMode`) selection. */
    public data class QuestionsMode(
        public val mode: RequestUserInputMode,
    ) : RuntimeMenuSelection

    /** Dynamic ACP session config option update (`configId -> value`). */
    public data class AcpOption(
        public val configId: String,
        public val value: String,
    ) : RuntimeMenuSelection

    /** Complete override map for the selected client; unchanged active values need not become overrides. */
    public data class AcpConfiguration(
        public val clientConfigId: String,
        public val configOverrides: Map<String, String>,
    ) : RuntimeMenuSelection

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
 * Bottom-bar and config-panel controls: one provider cascade for all runners, with a Questions
 * picker when Responses is selected.
 */
public sealed interface RuntimeMenuControl {
    public val id: String
    public val fieldLabel: String
    public val triggerLabel: String
    public val enabled: Boolean

    public companion object {
        public const val ProviderModelId: String = "provider_model"
    }

    /** Multi-level cascading menu trigger. */
    public data class Cascade(
        override val id: String,
        override val fieldLabel: String,
        override val triggerLabel: String,
        public val roots: List<RuntimeMenuOption>,
        override val enabled: Boolean = roots.isNotEmpty(),
        public val warning: Boolean = false,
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

/** Adapts flat picker choices into leaf [RuntimeMenuOption] entries for unified menu renderers. */
public expect fun RuntimeMenuControl.Picker.toMenuOptions(): List<RuntimeMenuOption.Leaf>

/** Formats the built-in Responses model trigger label (omits Default tier suffix). */
public expect fun formatResponsesTriggerLabel(
    providerLabel: String?,
    showProviderPrefix: Boolean,
    model: OpenAiModelId,
    reasoning: ReasoningEffort,
    tier: ServiceTier,
    unavailableReason: ExecutionUnavailableReason.ProviderUnavailable? = null,
): String

/** Formats a [RequestUserInputMode] label shared by triggers and picker choices. */
public expect fun formatRequestUserInputModeLabel(mode: RequestUserInputMode): String
