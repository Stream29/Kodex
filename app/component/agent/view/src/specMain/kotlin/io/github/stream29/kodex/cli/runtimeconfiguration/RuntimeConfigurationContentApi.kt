package io.github.stream29.kodex.cli.runtimeconfiguration

import androidx.compose.runtime.Composable
import io.github.stream29.kodex.app.runtimeconfiguration.RuntimeConfigurationState
import io.github.stream29.kodex.app.runtimeconfiguration.RuntimeConfigurationViewModel
import io.github.stream29.kodex.app.runtimeconfiguration.RuntimeMenuControl
import io.github.stream29.kodex.app.runtimeconfiguration.RuntimeMenuSelection
import io.github.stream29.kodex.openai.*

/** Renderer presentation only; keys preserve provider/model/effort/tier or ACP option identity. */
public sealed interface RuntimeMenuEntry {
    public val key: Any
    public val label: String
    public val selected: Boolean
    public val enabled: Boolean
    public val supportingText: String?

    /** Children are evaluated only for an opened level, avoiding a catalog-wide Cartesian product. */
    public data class Branch(
        override val key: Any,
        override val label: String,
        override val selected: Boolean,
        public val initialChildKey: Any,
        override val enabled: Boolean = true,
        public val children: () -> List<RuntimeMenuEntry>,
        override val supportingText: String? = null,
    ) : RuntimeMenuEntry {
        public constructor(key: Any, label: String, selected: Boolean, initialChildKey: Any, items: () -> List<RuntimeMenuEntry>) :
            this(key, label, selected, initialChildKey, true, items)
    }

    /** Only a leaf admits a command; branch navigation and dismissal never write. */
    public data class Command(
        override val key: Any,
        override val label: String,
        override val selected: Boolean,
        override val enabled: Boolean = true,
        public val onSelect: () -> Unit,
        override val supportingText: String? = null,
    ) : RuntimeMenuEntry {
        public constructor(key: Any, label: String, selected: Boolean, action: () -> Unit) :
            this(key, label, selected, true, action)
    }
}

/** One rendered runtime control trigger (provider cascade or Questions picker). */
public data class RuntimeMenuControlEntry(
    public val id: String,
    public val fieldLabel: String,
    public val triggerLabel: String,
    public val roots: List<RuntimeMenuEntry>,
    public val enabled: Boolean = true,
    public val warning: Boolean = false,
)

public data class RuntimeConfigurationMenu(
    public val controls: List<RuntimeMenuControlEntry>,
) {
    public val modelLabel: String
        get() = controls.firstOrNull { it.id == RuntimeMenuControl.ProviderModelId }?.triggerLabel.orEmpty()
    public val models: List<RuntimeMenuEntry>
        get() = controls.firstOrNull { it.id == RuntimeMenuControl.ProviderModelId }?.roots.orEmpty()
    public val modeLabel: String
        get() = controls.firstOrNull { it.id == "questions_mode" }?.triggerLabel.orEmpty()
    public val modes: List<RuntimeMenuEntry>
        get() = controls.firstOrNull { it.id == "questions_mode" }?.roots.orEmpty()
}

/**
 * A displayed selection is admitted only for the exact current [viewModel].
 * Once admitted, the owner completes the command and reports failures even if this mount closes.
 * [onOperationFailure] is retained for compatibility with hosts; the owner reports failures.
 */
@Composable
public expect fun RuntimeConfigurationMenuContent(
    viewModel: RuntimeConfigurationViewModel,
    onOperationFailure: (Throwable) -> Unit,
    isCurrent: () -> Boolean = { true },
    content: @Composable (RuntimeConfigurationMenu) -> Unit,
): Unit

/** Captures this displayed snapshot and dispatches polymorphic [RuntimeMenuSelection]s. */
public expect fun runtimeConfigurationMenu(
    state: RuntimeConfigurationState,
    onSelect: (RuntimeMenuSelection) -> Unit,
): RuntimeConfigurationMenu?

/** Exact trigger text, also shared with Native host measurements. Only Default omits its suffix. */
public expect fun runtimeConfigurationLabel(model: OpenAiModelId, reasoning: ReasoningEffort, tier: ServiceTier): String

public expect fun runtimeRequestUserInputModeLabel(mode: RequestUserInputMode): String
