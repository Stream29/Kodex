@file:Suppress("EXPECT_ACTUAL_CLASSIFIERS_ARE_IN_BETA_WARNING")

package io.github.stream29.kodex.cli.runtimeconfiguration

import androidx.compose.runtime.Composable
import androidx.compose.runtime.Stable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.remember
import com.jakewharton.mosaic.layout.background
import com.jakewharton.mosaic.modifier.Modifier
import com.jakewharton.mosaic.ui.BoxScope
import com.jakewharton.mosaic.ui.Color
import com.jakewharton.mosaic.ui.Text
import io.github.stream29.kodex.app.runtimeconfiguration.RuntimeConfigurationState
import io.github.stream29.kodex.app.runtimeconfiguration.RuntimeConfigurationViewModel
import io.github.stream29.kodex.app.runtimeconfiguration.RuntimeMenuSelection
import io.github.stream29.kodex.app.runtimeconfiguration.RuntimeRunnerConfiguration
import io.github.stream29.kodex.app.settings.contract.ExecutionUnavailableReason
import io.github.stream29.kodex.cli.components.TuiDropdownMenu
import io.github.stream29.kodex.cli.components.TuiDropdownState
import io.github.stream29.kodex.cli.components.TuiDropdownTrigger
import io.github.stream29.kodex.cli.components.TuiPopupMenuItem
import io.github.stream29.kodex.cli.components.TuiPopupMenuScope
import io.github.stream29.kodex.cli.components.TuiPopupSubmenuItem
import io.github.stream29.kodex.cli.components.TuiTheme
import io.github.stream29.kodex.cli.components.rememberTuiDropdownState
import io.github.stream29.kodex.cli.settings.PopupMenuBackground

@Stable
public actual class RuntimeConfigurationDropdowns private constructor(
    public actual val model: TuiDropdownState,
    public actual val requestUserInputMode: TuiDropdownState,
) {
    private val extra: MutableMap<String, TuiDropdownState> = mutableMapOf()

    @Composable
    internal fun stateFor(controlId: String): TuiDropdownState = when (controlId) {
        "responses_model", "model" -> model
        "questions_mode", "questions" -> requestUserInputMode
        else -> extra[controlId] ?: key(controlId) {
            rememberTuiDropdownState().also { extra[controlId] = it }
        }
    }

    public actual companion object {
        @Composable
        public actual fun remember(owner: Any?): RuntimeConfigurationDropdowns = key(owner) {
            val model = rememberTuiDropdownState()
            val mode = rememberTuiDropdownState()
            remember(model, mode) { RuntimeConfigurationDropdowns(model, mode) }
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
        is RuntimeRunnerConfiguration.Acp ->
            if (current.unavailableReason != null || reason !is ExecutionUnavailableReason.AcpClientUnavailable) this
            else copy(runner = current.copy(unavailableReason = reason))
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
        RuntimeConfigurationStatusItemsWithoutSpacing(
            state = state.withExecutionUnavailable(executionUnavailable),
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
    val menu = runtimeConfigurationMenu(state) {} ?: return
    val colors = TuiTheme.colorScheme
    val isProviderUnavailable = (state.runner as? RuntimeRunnerConfiguration.Responses)?.unavailableReason != null
    menu.controls.forEach { control ->
        key(control.id) {
            val isError = control.id == "acp_unavailable" ||
                (isProviderUnavailable && (control.id == "responses_model" || control.id == "model"))
            TuiDropdownTrigger(
                dropdownState = dropdowns.stateFor(control.id),
                label = control.triggerLabel,
                modifier = Modifier.background(if (isError) colors.error else colors.primaryContainer),
                color = if (isError) colors.onError else colors.onPrimaryContainer,
                enabled = enabled && control.enabled,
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
    menu.controls.forEach { control ->
        if (control.roots.isNotEmpty()) {
            key(control.id) {
                TuiDropdownMenu(
                    dropdownState = dropdowns.stateFor(control.id),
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
        when (entry) {
            is RuntimeMenuEntry.Branch -> TuiPopupSubmenuItem(
                key = entry.key, selected = entry.selected, initialSubmenuFocusedKey = entry.initialChildKey,
                enabled = enabled,
                backgroundColor = background,
                submenuContent = { RuntimeNodes(entry.children(), background, enabled) },
            ) { Text(entry.label) }
            is RuntimeMenuEntry.Command -> TuiPopupMenuItem(
                key = entry.key, selected = entry.selected, enabled = enabled,
                onClick = { if (enabled) entry.onSelect() },
            ) { Text(entry.label) }
        }
    }
}
