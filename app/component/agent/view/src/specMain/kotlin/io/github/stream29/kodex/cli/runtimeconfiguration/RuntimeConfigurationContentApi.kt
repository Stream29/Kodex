package io.github.stream29.kodex.cli.runtimeconfiguration

import androidx.compose.runtime.Composable
import io.github.stream29.kodex.app.runtimeconfiguration.RuntimeConfigurationState
import io.github.stream29.kodex.app.runtimeconfiguration.RuntimeConfigurationViewModel
import io.github.stream29.kodex.app.runtimeconfiguration.RuntimeMenuSelection
import io.github.stream29.kodex.openai.*

/** Renderer presentation only; keys preserve provider/model/effort/tier or ACP option identity. */
public sealed interface RuntimeMenuEntry {
    public val key: Any
    public val label: String
    public val selected: Boolean

    /** Children are evaluated only for an opened level, avoiding a catalog-wide Cartesian product. */
    public data class Branch(
        override val key: Any,
        override val label: String,
        override val selected: Boolean,
        public val initialChildKey: Any,
        public val children: () -> List<RuntimeMenuEntry>,
    ) : RuntimeMenuEntry

    /** Only a leaf admits a command; branch navigation and dismissal never write. */
    public data class Command(
        override val key: Any,
        override val label: String,
        override val selected: Boolean,
        public val onSelect: () -> Unit,
    ) : RuntimeMenuEntry
}

/** One rendered runtime control trigger (Responses cascade, Questions picker, or ACP dynamic option). */
public data class RuntimeMenuControlEntry(
    public val id: String,
    public val fieldLabel: String,
    public val triggerLabel: String,
    public val roots: List<RuntimeMenuEntry>,
    public val enabled: Boolean = true,
)

public data class RuntimeConfigurationMenu(
    public val controls: List<RuntimeMenuControlEntry>,
) {
    public val modelLabel: String
        get() = controls.firstOrNull { it.id == "model" }?.triggerLabel.orEmpty()
    public val models: List<RuntimeMenuEntry>
        get() = controls.firstOrNull { it.id == "model" }?.roots.orEmpty()
    public val modeLabel: String
        get() = controls.firstOrNull { it.id == "questions" }?.triggerLabel.orEmpty()
    public val modes: List<RuntimeMenuEntry>
        get() = controls.firstOrNull { it.id == "questions" }?.roots.orEmpty()
}

/**
 * Commands and their feedback belong to this mount and exact [viewModel].
 * [isCurrent] lets the host also check selection and binding before the next composition.
 * Cancellation propagates without invoking [onOperationFailure].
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
