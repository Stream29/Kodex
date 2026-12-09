package io.github.stream29.kodex.app.runtimeconfiguration

import io.github.stream29.kodex.app.settings.contract.ExecutionUnavailableReason
import io.github.stream29.kodex.openai.OpenAiModelId
import io.github.stream29.kodex.openai.ReasoningEffort
import io.github.stream29.kodex.openai.RequestUserInputMode
import io.github.stream29.kodex.openai.ServiceTier

public actual fun projectRuntimeMenuControls(state: RuntimeConfigurationState): List<RuntimeMenuControl> {
    if (state.closed) return emptyList()
    return when (val runner = state.runner) {
        is RuntimeRunnerConfiguration.Responses -> projectResponsesControls(state, runner)
        is RuntimeRunnerConfiguration.Acp -> projectAcpControls(runner)
    }
}

public actual fun RuntimeMenuControl.Picker.toMenuOptions(): List<RuntimeMenuOption.Leaf> =
    choices.map { choice ->
        RuntimeMenuOption.Leaf(
            key = choice.key,
            label = choice.label,
            selected = choice.selected,
            selection = choice.selection,
            description = choice.description,
            enabled = choice.enabled,
        )
    }

public actual fun formatResponsesTriggerLabel(
    providerLabel: String?,
    showProviderPrefix: Boolean,
    model: OpenAiModelId,
    reasoning: ReasoningEffort,
    tier: ServiceTier,
    unavailableReason: ExecutionUnavailableReason.ProviderUnavailable?,
): String {
    val base = "${model.value} ${reasoning.wireName}" + if (tier == ServiceTier.Default) "" else " ${tier.label()}"
    return when {
        unavailableReason != null -> "Provider unavailable / $base"
        showProviderPrefix && !providerLabel.isNullOrBlank() -> "$providerLabel / $base"
        else -> base
    }
}

public actual fun formatRequestUserInputModeLabel(mode: RequestUserInputMode): String = when (mode) {
    RequestUserInputMode.AskUser -> "ask user"
    RequestUserInputMode.NoQuestion -> "no question"
}

private fun projectResponsesControls(
    state: RuntimeConfigurationState,
    runner: RuntimeRunnerConfiguration.Responses,
): List<RuntimeMenuControl> {
    val providerLabel = state.providerOptions.firstOrNull { it.providerId == runner.providerId }?.label
    val showProviderPrefix = state.providerOptions.size > 1 || runner.unavailableReason != null
    val triggerLabel = formatResponsesTriggerLabel(
        providerLabel = providerLabel,
        showProviderPrefix = showProviderPrefix,
        model = runner.model,
        reasoning = runner.reasoning,
        tier = runner.tier,
        unavailableReason = runner.unavailableReason,
    )
    val roots = if (state.providerOptions.isNotEmpty()) {
        state.providerOptions.map { providerOption ->
            val isCurrentProvider = providerOption.providerId == runner.providerId
            if (providerOption.models.isEmpty()) {
                RuntimeMenuOption.Leaf(
                    key = providerOption.providerId,
                    label = "${providerOption.label} (no models)",
                    selected = isCurrentProvider,
                    selection = RuntimeMenuSelection.ResponsesModel(
                        providerId = providerOption.providerId,
                        model = runner.model,
                        effort = runner.reasoning,
                        tier = runner.tier,
                    ),
                    enabled = false,
                )
            } else {
                val initialModelKey = runner.model.takeIf {
                    isCurrentProvider && providerOption.models.any { option -> option.model == it }
                } ?: providerOption.models.first().model
                RuntimeMenuOption.Branch(
                    key = providerOption.providerId,
                    label = providerOption.label,
                    selected = isCurrentProvider,
                    initialChildKey = initialModelKey,
                    children = {
                        buildModelBranches(
                            providerId = providerOption.providerId,
                            isCurrentProvider = isCurrentProvider,
                            modelOptions = providerOption.models,
                            runner = runner,
                        )
                    },
                )
            }
        }
    } else {
        buildModelBranches(
            providerId = runner.providerId,
            isCurrentProvider = true,
            modelOptions = state.modelOptions,
            runner = runner,
        )
    }
    val modelControl = RuntimeMenuControl.Cascade(
        id = "responses_model",
        fieldLabel = "Runtime model",
        triggerLabel = triggerLabel,
        roots = roots,
        enabled = roots.isNotEmpty(),
    )
    val questionsControl = RuntimeMenuControl.Picker(
        id = "questions_mode",
        fieldLabel = "Questions",
        triggerLabel = formatRequestUserInputModeLabel(runner.requestUserInputMode),
        choices = RequestUserInputMode.entries.map { mode ->
            RuntimePickerChoice(
                key = mode.name,
                label = formatRequestUserInputModeLabel(mode),
                selected = mode == runner.requestUserInputMode,
                selection = RuntimeMenuSelection.QuestionsMode(mode),
            )
        },
        enabled = true,
    )
    return listOf(modelControl, questionsControl)
}

private fun buildModelBranches(
    providerId: String?,
    isCurrentProvider: Boolean,
    modelOptions: List<RuntimeConfigurationModelOption>,
    runner: RuntimeRunnerConfiguration.Responses,
): List<RuntimeMenuOption> = modelOptions.map { option ->
    val model = option.model
    val isCurrentModel = isCurrentProvider && model == runner.model
    RuntimeMenuOption.Branch(
        key = model,
        label = model.value,
        selected = isCurrentModel,
        initialChildKey = runner.reasoning.takeIf { isCurrentModel && it in option.efforts } ?: option.efforts.first(),
        children = {
            option.efforts.map { effort ->
                val isCurrentEffort = isCurrentModel && effort == runner.reasoning
                RuntimeMenuOption.Branch(
                    key = effort,
                    label = effort.wireName,
                    selected = isCurrentEffort,
                    initialChildKey = runner.tier.takeIf { isCurrentEffort && it in option.tiers }
                        ?: ServiceTier.Default,
                    children = {
                        option.tiers.map { tier ->
                            RuntimeMenuOption.Leaf(
                                key = tier,
                                label = tier.label(),
                                selected = isCurrentEffort && tier == runner.tier,
                                selection = RuntimeMenuSelection.ResponsesModel(
                                    providerId = providerId,
                                    model = model,
                                    effort = effort,
                                    tier = tier,
                                ),
                            )
                        }
                    },
                )
            }
        },
    )
}

private fun projectAcpControls(runner: RuntimeRunnerConfiguration.Acp): List<RuntimeMenuControl> {
    val unavailable = runner.unavailableReason
    if (unavailable != null) {
        return listOf(
            RuntimeMenuControl.Picker(
                id = "acp_unavailable",
                fieldLabel = "ACP client",
                triggerLabel = "ACP client unavailable (${unavailable.clientConfigId})",
                choices = emptyList(),
                enabled = false,
            ),
        )
    }
    return runner.configOptions.map { option ->
        val effectiveValue = runner.configOverrides[option.id] ?: option.currentValue
        val displayValue = option.options.firstOrNull { it.value == effectiveValue }?.name?.takeIf(String::isNotBlank)
            ?: effectiveValue
        val triggerLabel = if (displayValue.isBlank()) option.name else "${option.name}: $displayValue"
        val editable = option.type == "select" && option.options.isNotEmpty()
        val choices = if (editable) {
            option.options.map { choice ->
                RuntimePickerChoice(
                    key = choice.value,
                    label = choice.name.ifBlank { choice.value },
                    selected = choice.value == effectiveValue,
                    selection = RuntimeMenuSelection.AcpOption(option.id, choice.value),
                    description = choice.description,
                )
            }
        } else {
            emptyList()
        }
        RuntimeMenuControl.Picker(
            id = "acp:${option.id}",
            fieldLabel = option.name,
            triggerLabel = triggerLabel,
            choices = choices,
            category = option.category,
            enabled = editable,
        )
    }
}

private fun ServiceTier.label(): String = when (this) {
    ServiceTier.Default -> "default"
    ServiceTier.Fast -> "fast"
    ServiceTier.Flex -> "flex"
    ServiceTier.Ultrafast -> "ultrafast"
}
