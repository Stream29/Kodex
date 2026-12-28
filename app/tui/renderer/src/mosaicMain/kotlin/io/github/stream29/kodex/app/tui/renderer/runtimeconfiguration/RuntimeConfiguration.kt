@file:Suppress("EXPECT_ACTUAL_CLASSIFIERS_ARE_IN_BETA_WARNING")

package io.github.stream29.kodex.app.tui.renderer.runtimeconfiguration

import io.github.stream29.kodex.frontend.component.agent.view.runtimeconfiguration.RuntimeConfigurationMenu
import io.github.stream29.kodex.frontend.component.agent.view.runtimeconfiguration.RuntimeConfigurationMenuContent
import io.github.stream29.kodex.app.runtimeconfiguration.RuntimeMenuEntry
import io.github.stream29.kodex.frontend.component.agent.view.runtimeconfiguration.runtimeConfigurationMenu

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.remember
import com.jakewharton.mosaic.layout.background
import com.jakewharton.mosaic.modifier.Modifier
import com.jakewharton.mosaic.ui.BoxScope
import com.jakewharton.mosaic.ui.Color
import com.jakewharton.mosaic.ui.Row
import com.jakewharton.mosaic.ui.Text
import com.jakewharton.mosaic.ui.TextStyle
import io.github.stream29.kodex.app.runtimeconfiguration.RuntimeConfigurationState
import io.github.stream29.kodex.app.runtimeconfiguration.RuntimeConfigurationViewModel
import io.github.stream29.kodex.app.runtimeconfiguration.RuntimeMenuControl
import io.github.stream29.kodex.app.runtimeconfiguration.RuntimeMenuSelection
import io.github.stream29.kodex.app.runtimeconfiguration.RuntimeRunnerConfiguration
import io.github.stream29.kodex.app.runtimeconfiguration.projectRuntimeMenuControls
import io.github.stream29.kodex.app.runtimeconfiguration.singleLineMenuText
import io.github.stream29.kodex.app.settings.contract.ExecutionUnavailableReason
import io.github.stream29.kodex.app.tui.components.TuiDropdownMenu
import io.github.stream29.kodex.app.tui.components.TuiDropdownState
import io.github.stream29.kodex.app.tui.components.TuiDropdownTrigger
import io.github.stream29.kodex.app.tui.components.TuiPopupMenuItem
import io.github.stream29.kodex.app.tui.components.TuiPopupMenuScope
import io.github.stream29.kodex.app.tui.components.TuiPopupSubmenuItem
import io.github.stream29.kodex.app.tui.components.TuiTheme
import io.github.stream29.kodex.app.tui.components.rememberTuiDropdownState
import io.github.stream29.kodex.cli.settings.PopupMenuBackground

@Stable
public actual class RuntimeConfigurationDropdowns private constructor(
    public actual val model: TuiDropdownState,
) {
    internal fun stateFor(controlId: String): TuiDropdownState = when (controlId) {
        RuntimeMenuControl.ProviderModelId -> model
        else -> error("Unknown runtime menu control: $controlId")
    }

    public actual companion object {
        @Composable
        public actual fun remember(owner: Any?): RuntimeConfigurationDropdowns = remember(owner) {}

        @Composable
        public actual fun remember(owner: Any?, onOpenInteractiveOverlay: () -> Unit): RuntimeConfigurationDropdowns = key(owner) {
            val model = rememberTuiDropdownState(onOpenInteractiveOverlay)
            androidx.compose.runtime.remember(model) { RuntimeConfigurationDropdowns(model) }
        }
    }
}

internal fun RuntimeConfigurationState.withExecutionUnavailable(
    reason: ExecutionUnavailableReason?,
): RuntimeConfigurationState {
    if (reason == null) return this
    return when (val current = runner) {
        is RuntimeRunnerConfiguration.Responses ->
            if (current.unavailableReason != null || reason !is ExecutionUnavailableReason.ProviderUnavailable) this
            else copy(runner = current.copy(unavailableReason = reason))
        is RuntimeRunnerConfiguration.Gemini ->
            if (current.unavailableReason != null || reason !is ExecutionUnavailableReason.ProviderUnavailable) this
            else copy(runner = current.copy(unavailableReason = reason))
        is RuntimeRunnerConfiguration.Acp ->
            if (current.unavailableReason != null || reason !is ExecutionUnavailableReason.AcpClientUnavailable) this
            else copy(runner = current.copy(unavailableReason = reason))
        is RuntimeRunnerConfiguration.LegacyResponses -> this
        is RuntimeRunnerConfiguration.Unselected -> this
    }
}

@Composable
internal fun RuntimeConfigurationStatusItemsWithoutSpacing(
    viewModel: RuntimeConfigurationViewModel,
    dropdowns: RuntimeConfigurationDropdowns,
    enabled: Boolean = true,
    executionUnavailable: ExecutionUnavailableReason? = null,
) {
    key(viewModel) {
        val state by viewModel.state.collectAsState()
        val controls by viewModel.controls.collectAsState()
        val effectiveState = state.withExecutionUnavailable(executionUnavailable)
        RuntimeConfigurationStatusItemsWithoutSpacing(
            controls = if (effectiveState === state) controls else remember(effectiveState) {
                projectRuntimeMenuControls(effectiveState)
            },
            dropdowns = dropdowns,
            enabled = enabled,
        )
    }
}

@Composable
internal fun RuntimeConfigurationStatusItemsWithoutSpacing(
    state: RuntimeConfigurationState,
    dropdowns: RuntimeConfigurationDropdowns,
    enabled: Boolean = true,
) {
    RuntimeConfigurationStatusItemsWithoutSpacing(
        remember(state) { projectRuntimeMenuControls(state) }, dropdowns, enabled,
    )
}

@Composable
private fun RuntimeConfigurationStatusItemsWithoutSpacing(
    controls: List<RuntimeMenuControl>,
    dropdowns: RuntimeConfigurationDropdowns,
    enabled: Boolean,
) {
    val colors = TuiTheme.colorScheme
    controls.forEach { control ->
        key(control.id) {
            val warning = (control as? RuntimeMenuControl.Cascade)?.warning == true
            val hasOptions = when (control) {
                is RuntimeMenuControl.Cascade -> control.roots.isNotEmpty()
                is RuntimeMenuControl.Picker -> control.choices.isNotEmpty()
            }
            TuiDropdownTrigger(
                dropdownState = dropdowns.stateFor(control.id),
                label = control.triggerLabel,
                modifier = Modifier.background(if (warning) colors.error else colors.primaryContainer),
                color = if (warning) colors.onError else colors.onPrimaryContainer,
                enabled = enabled && control.enabled && hasOptions,
            )
        }
    }
}

@Composable
public actual fun BoxScope.RuntimeConfigurationMenus(
    viewModel: RuntimeConfigurationViewModel,
    dropdowns: RuntimeConfigurationDropdowns,
    onOperationFailure: (Throwable) -> Unit,
    isCurrent: () -> Boolean,
) {
    RuntimeConfigurationMenuContent(viewModel, onOperationFailure, isCurrent) { menu ->
        RuntimeConfigurationMenus(menu, dropdowns)
    }
}

@Composable
internal fun BoxScope.RuntimeConfigurationMenus(
    state: RuntimeConfigurationState,
    dropdowns: RuntimeConfigurationDropdowns,
    onSelect: (RuntimeMenuSelection) -> Unit,
) {
    val menu = runtimeConfigurationMenu(state, onSelect) ?: return
    RuntimeConfigurationMenus(menu, dropdowns)
}

@Composable
private fun BoxScope.RuntimeConfigurationMenus(menu: RuntimeConfigurationMenu, dropdowns: RuntimeConfigurationDropdowns) {
    val background = PopupMenuBackground
    val activeControlIds = menu.controls.mapTo(mutableSetOf()) { it.id }
    LaunchedEffect(dropdowns, activeControlIds) {
        if (RuntimeMenuControl.ProviderModelId !in activeControlIds && dropdowns.model.expanded) {
            dropdowns.model.dismiss()
        }
    }
    menu.controls.forEach { control ->
        val dropdownState = dropdowns.stateFor(control.id)
        key(control.id) {
            if (control.roots.isEmpty() || !control.enabled) {
                LaunchedEffect(dropdownState, dropdownState.expanded) {
                    if (dropdownState.expanded) dropdownState.dismiss()
                }
            } else {
                TuiDropdownMenu(
                    dropdownState = dropdownState,
                    backgroundColor = background,
                ) {
                    RuntimeNodes(control.roots, background, enabled = control.enabled)
                }
            }
        }
    }
}

internal fun TuiPopupMenuScope.RuntimeNodes(entries: List<RuntimeMenuEntry>, background: Color, enabled: Boolean = true) {
    entries.forEach { entry ->
        val entryEnabled = enabled && entry.enabled
        when (entry) {
            is RuntimeMenuEntry.Branch -> TuiPopupSubmenuItem(
                key = entry.key, selected = entry.selected, initialSubmenuFocusedKey = entry.initialChildKey,
                enabled = entryEnabled,
                backgroundColor = background,
                submenuContent = { RuntimeNodes(entry.children(), background, entryEnabled) },
            ) { RuntimeNodeLabel(entry) }
            is RuntimeMenuEntry.Command -> TuiPopupMenuItem(
                key = entry.key, selected = entry.selected, enabled = entryEnabled,
                onClick = { if (entryEnabled) entry.onSelect() },
            ) { RuntimeNodeLabel(entry) }
        }
    }
}

@Composable
private fun RuntimeNodeLabel(entry: RuntimeMenuEntry) {
    val label = entry.label.singleLineMenuText()
    val supporting = entry.supportingText?.singleLineMenuText()?.takeIf(String::isNotEmpty)
    if (supporting == null) {
        Text(label)
    } else {
        Row {
            Text(label)
            Text("  $supporting", textStyle = TextStyle.Dim)
        }
    }
}
