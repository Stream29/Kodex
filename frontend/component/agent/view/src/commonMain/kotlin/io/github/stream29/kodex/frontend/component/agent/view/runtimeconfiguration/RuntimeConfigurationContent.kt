package io.github.stream29.kodex.frontend.component.agent.view.runtimeconfiguration

import androidx.compose.runtime.*
import io.github.stream29.kodex.app.runtimeconfiguration.RuntimeConfigurationState
import io.github.stream29.kodex.app.runtimeconfiguration.RuntimeConfigurationViewModel
import io.github.stream29.kodex.app.runtimeconfiguration.RuntimeMenuControl
import io.github.stream29.kodex.app.runtimeconfiguration.RuntimeMenuSelection
import io.github.stream29.kodex.app.runtimeconfiguration.projectRuntimeMenuControls
import io.github.stream29.kodex.app.runtimeconfiguration.toEntry
import io.github.stream29.kodex.app.runtimeconfiguration.toMenuOptions

@Composable
@Suppress("UNUSED_PARAMETER")
public actual fun RuntimeConfigurationMenuContent(
    viewModel: RuntimeConfigurationViewModel,
    onOperationFailure: (Throwable) -> Unit,
    isCurrent: () -> Boolean,
    content: @Composable (RuntimeConfigurationMenu) -> Unit,
) {
    key(RuntimeConfigurationOwnerKey(viewModel)) {
        val controls = viewModel.controls.collectAsState().value
        if (controls.isNotEmpty()) {
            content(projectMenu(controls, viewModel.canApplyAndResume) { selection, resume ->
                if (isCurrent()) viewModel.submit(selection, resume)
            })
        }
    }
}

private class RuntimeConfigurationOwnerKey(private val viewModel: RuntimeConfigurationViewModel) {
    override fun equals(other: Any?): Boolean =
        other is RuntimeConfigurationOwnerKey && other.viewModel === viewModel

    override fun hashCode(): Int = 0
}

public actual fun runtimeConfigurationMenu(
    state: RuntimeConfigurationState,
    onSelect: (RuntimeMenuSelection) -> Unit,
): RuntimeConfigurationMenu? {
    if (state.closed) return null
    return projectMenu(projectRuntimeMenuControls(state), canApplyAndResume = false) { selection, _ -> onSelect(selection) }
}

private fun projectMenu(
    controls: List<RuntimeMenuControl>,
    canApplyAndResume: Boolean,
    onSelect: (RuntimeMenuSelection, Boolean) -> Unit,
): RuntimeConfigurationMenu = RuntimeConfigurationMenu(
    controls = controls.map { control ->
        val options = when (control) {
            is RuntimeMenuControl.Cascade -> control.roots
            is RuntimeMenuControl.Picker -> control.toMenuOptions()
        }
        RuntimeMenuControlEntry(
            id = control.id,
            fieldLabel = control.fieldLabel,
            triggerLabel = control.triggerLabel,
            roots = options.map { it.toEntry(canApplyAndResume, onSelect) },
            enabled = control.enabled,
            warning = (control as? RuntimeMenuControl.Cascade)?.warning == true,
            warningDetail = (control as? RuntimeMenuControl.Cascade)?.warningDetail,
        )
    },
)
