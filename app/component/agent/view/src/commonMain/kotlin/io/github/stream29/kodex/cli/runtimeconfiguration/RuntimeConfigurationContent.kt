package io.github.stream29.kodex.cli.runtimeconfiguration

import androidx.compose.runtime.*
import io.github.stream29.kodex.app.runtimeconfiguration.RuntimeConfigurationResult
import io.github.stream29.kodex.app.runtimeconfiguration.RuntimeConfigurationState
import io.github.stream29.kodex.app.runtimeconfiguration.RuntimeConfigurationViewModel
import io.github.stream29.kodex.app.runtimeconfiguration.RuntimeMenuControl
import io.github.stream29.kodex.app.runtimeconfiguration.RuntimeMenuOption
import io.github.stream29.kodex.app.runtimeconfiguration.RuntimeMenuSelection
import io.github.stream29.kodex.app.runtimeconfiguration.formatRequestUserInputModeLabel
import io.github.stream29.kodex.app.runtimeconfiguration.formatResponsesTriggerLabel
import io.github.stream29.kodex.app.runtimeconfiguration.projectRuntimeMenuControls
import io.github.stream29.kodex.app.runtimeconfiguration.toMenuOptions
import io.github.stream29.kodex.openai.*
import io.github.stream29.kodex.rpc.models.ReconfigureAgentExecutionRejection
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch

@Composable
public actual fun RuntimeConfigurationMenuContent(
    viewModel: RuntimeConfigurationViewModel,
    onOperationFailure: (Throwable) -> Unit,
    isCurrent: () -> Boolean,
    content: @Composable (RuntimeConfigurationMenu) -> Unit,
) {
    key(RuntimeConfigurationOwnerKey(viewModel)) {
        val state = viewModel.state.collectAsState().value
        val scope = rememberCoroutineScope()
        runtimeConfigurationMenu(
            state = state,
            onSelect = { selection ->
                scope.launch {
                    if (!isCurrent() || viewModel.state.value.closed) return@launch
                    val failure = try {
                        when (val result = viewModel.select(selection)) {
                            RuntimeConfigurationResult.Applied, RuntimeConfigurationResult.Closed -> null
                            is RuntimeConfigurationResult.Rejected -> IllegalStateException(
                                if (result.rejection.reason == ReconfigureAgentExecutionRejection.AgentBusy) {
                                    "The current turn is still running. Try again after it finishes."
                                } else {
                                    result.message
                                },
                            )
                        }
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (failure: Throwable) {
                        failure
                    }
                    ensureActive()
                    if (failure != null && isCurrent() && !viewModel.state.value.closed) onOperationFailure(failure)
                }
            },
        )?.let { content(it) }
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
    val projected = projectRuntimeMenuControls(state)
    return RuntimeConfigurationMenu(
        controls = projected.map { control ->
            val options = when (control) {
                is RuntimeMenuControl.Cascade -> control.roots
                is RuntimeMenuControl.Picker -> control.toMenuOptions()
            }
            RuntimeMenuControlEntry(
                id = control.id,
                fieldLabel = control.fieldLabel,
                triggerLabel = control.triggerLabel,
                roots = options.map { it.toEntry(onSelect) },
                enabled = control.enabled,
                warning = (control as? RuntimeMenuControl.Cascade)?.warning == true,
            )
        },
    )
}

private fun RuntimeMenuOption.toEntry(onSelect: (RuntimeMenuSelection) -> Unit): RuntimeMenuEntry = when (this) {
    is RuntimeMenuOption.Branch -> RuntimeMenuEntry.Branch(
        key = key,
        label = label,
        selected = selected,
        initialChildKey = initialChildKey,
        enabled = enabled,
        children = { children().map { it.toEntry(onSelect) } },
    )
    is RuntimeMenuOption.Leaf -> RuntimeMenuEntry.Command(
        key = key,
        label = label,
        selected = selected,
        enabled = enabled,
        onSelect = { if (enabled) onSelect(selection) },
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

public actual fun runtimeRequestUserInputModeLabel(mode: RequestUserInputMode): String =
    formatRequestUserInputModeLabel(mode)
