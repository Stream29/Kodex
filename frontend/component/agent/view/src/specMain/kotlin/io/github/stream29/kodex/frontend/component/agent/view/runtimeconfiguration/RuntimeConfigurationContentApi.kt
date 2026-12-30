package io.github.stream29.kodex.frontend.component.agent.view.runtimeconfiguration

import androidx.compose.runtime.Composable
import io.github.stream29.kodex.app.runtimeconfiguration.RuntimeConfigurationState
import io.github.stream29.kodex.app.runtimeconfiguration.RuntimeConfigurationViewModel
import io.github.stream29.kodex.app.runtimeconfiguration.RuntimeMenuEntry
import io.github.stream29.kodex.app.runtimeconfiguration.RuntimeMenuSelection

/** One rendered runtime control trigger. */
public data class RuntimeMenuControlEntry(
    public val id: String,
    public val fieldLabel: String,
    public val triggerLabel: String,
    public val roots: List<RuntimeMenuEntry>,
    public val enabled: Boolean = true,
    public val warning: Boolean = false,
    public val warningDetail: String? = null,
)

public data class RuntimeConfigurationMenu(
    public val controls: List<RuntimeMenuControlEntry>,
)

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
