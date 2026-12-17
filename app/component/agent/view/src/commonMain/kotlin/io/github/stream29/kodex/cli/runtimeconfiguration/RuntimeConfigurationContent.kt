package io.github.stream29.kodex.cli.runtimeconfiguration

import androidx.compose.runtime.*
import io.github.stream29.kodex.app.runtimeconfiguration.RuntimeConfigurationState
import io.github.stream29.kodex.app.runtimeconfiguration.RuntimeConfigurationViewModel
import io.github.stream29.kodex.app.runtimeconfiguration.RuntimeMenuControl
import io.github.stream29.kodex.app.runtimeconfiguration.RuntimeMenuOption
import io.github.stream29.kodex.app.runtimeconfiguration.RuntimeMenuSelection
import io.github.stream29.kodex.app.runtimeconfiguration.formatResponsesTriggerLabel
import io.github.stream29.kodex.app.runtimeconfiguration.projectRuntimeMenuControls
import io.github.stream29.kodex.app.runtimeconfiguration.toMenuOptions
import io.github.stream29.kodex.openai.*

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
        )
    },
)

private fun RuntimeMenuOption.toEntry(
    canApplyAndResume: Boolean,
    onSelect: (RuntimeMenuSelection, Boolean) -> Unit,
): RuntimeMenuEntry = when (this) {
    is RuntimeMenuOption.Branch -> RuntimeMenuEntry.Branch(
        key = key,
        label = label,
        selected = selected,
        initialChildKey = initialChildKey,
        enabled = enabled,
        children = { children().map { it.toEntry(canApplyAndResume, onSelect) } },
        supportingText = description,
    )
    is RuntimeMenuOption.Leaf -> if (canApplyAndResume && selection != RuntimeMenuSelection.RetryAcpProbe) {
        RuntimeMenuEntry.Branch(
            key = key,
            label = label,
            selected = selected,
            enabled = enabled,
            initialChildKey = false,
            children = {
                listOf(
                    RuntimeMenuEntry.Command(false, "Apply only", false, enabled, { if (enabled) onSelect(selection, false) }),
                    RuntimeMenuEntry.Command(true, "Apply and resume", false, enabled, { if (enabled) onSelect(selection, true) }),
                )
            },
            supportingText = description,
        )
    } else RuntimeMenuEntry.Command(
        key = key,
        label = label,
        selected = selected,
        enabled = enabled,
        onSelect = { if (enabled) onSelect(selection, false) },
        supportingText = description,
    )
}

public actual fun runtimeConfigurationLabel(model: OpenAiModelId, reasoning: ReasoningEffort, tier: ServiceTier): String =
    formatResponsesTriggerLabel(
        providerLabel = null,
        showProviderPrefix = false,
        model = model,
        reasoning = reasoning,
        tier = tier,
    )
