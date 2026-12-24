package io.github.stream29.kodex.app.runtimeconfiguration

import io.github.stream29.kodex.acp.contract.AcpClientConfig
import io.github.stream29.kodex.acp.contract.AcpConfigOption
import io.github.stream29.kodex.app.settings.contract.ExecutionUnavailableReason
import io.github.stream29.kodex.app.settings.contract.displayLabel
import io.github.stream29.kodex.app.settings.contract.ProviderProtocol
import io.github.stream29.kodex.openai.ReasoningEffort
import io.github.stream29.kodex.openai.ServiceTier

public actual fun projectRuntimeMenuControls(state: RuntimeConfigurationState): List<RuntimeMenuControl> {
    if (state.closed) return emptyList()
    val runner = state.runner
    val responses = runner as? RuntimeRunnerConfiguration.Responses
    val gemini = runner as? RuntimeRunnerConfiguration.Gemini
    val acp = runner as? RuntimeRunnerConfiguration.Acp
    val environmentId = state.effectiveEnvironmentId.ifEmpty {
        (runner as? RuntimeRunnerConfiguration.Unselected)?.environmentId.orEmpty()
    }
    val clients = state.acpClients.filter { environmentId.isNotEmpty() && it.environmentId == environmentId }
    val activeClient = clients.firstOrNull { it.id == acp?.clientConfigId }
    val acpUnavailable = acp?.unavailableReason != null
    val acpOffline = acp != null && (!acp.online || activeClient?.online == false)
    val activeProvider = state.providerOptions.firstOrNull { it.providerId == (gemini?.providerId ?: responses?.providerId) }
    val triggerLabel = when (runner) {
        is RuntimeRunnerConfiguration.Responses -> formatResponsesTriggerLabel(
            providerLabel = activeProvider?.label,
            showProviderPrefix = state.providerOptions.size > 1,
            modelLabel = activeProvider?.models?.firstOrNull { it.model == runner.model }?.label ?: runner.model.value,
            reasoning = runner.reasoning,
            tier = runner.tier,
            unavailableReason = runner.unavailableReason,
        )
        is RuntimeRunnerConfiguration.Acp -> acpTriggerLabel(
            runner, activeClient ?: state.acpClients.firstOrNull { it.id == runner.clientConfigId }, acpUnavailable, acpOffline,
        )
        is RuntimeRunnerConfiguration.Gemini -> {
            val provider = activeProvider?.takeIf { it.protocol == ProviderProtocol.GeminiInteractions }
            val row = provider?.models?.firstOrNull { it.model == runner.model }
            val effort = runner.reasoningEffort?.wireName ?: row?.defaultLabel() ?: "Server default"
            val base = "${row?.label ?: runner.model.value} $effort"
            when {
                runner.unavailableReason != null -> "${runner.providerId} (unavailable) / $base"
                provider != null && state.providerOptions.size > 1 -> "${provider.label} / $base"
                else -> base
            }
        }
        is RuntimeRunnerConfiguration.Unselected -> "Select provider"
    }
    val roots = buildList {
        state.providerOptions.forEach {
            add(if (it.protocol == ProviderProtocol.GeminiInteractions) buildGeminiRoot(it, gemini) else buildResponsesRoot(it, responses))
        }
        clients.forEach { client ->
            add(buildAcpRoot(client, acp?.takeIf { it.clientConfigId == client.id }))
        }
    }
    return buildList {
        add(RuntimeMenuControl.Cascade(
            id = RuntimeMenuControl.ProviderModelId,
            fieldLabel = "Runtime",
            triggerLabel = triggerLabel,
            roots = roots,
            warning = runner is RuntimeRunnerConfiguration.Unselected || responses?.unavailableReason != null ||
                gemini?.unavailableReason != null || acpUnavailable || acpOffline || acp?.probeError != null,
        ))
    }
}

private fun RuntimeConfigurationModelOption.defaultLabel(): String =
    defaultEffort?.let { "Server default (${it.wireName})" } ?: "Server default"

private fun buildGeminiRoot(
    provider: RuntimeConfigurationProviderOption,
    runner: RuntimeRunnerConfiguration.Gemini?,
): RuntimeMenuOption.Branch {
    val active = runner?.takeIf { it.providerId == provider.providerId }
    val label = provider.label.ifBlank { provider.protocol.displayLabel() }
    return RuntimeMenuOption.Branch(
        key = provider.providerId,
        label = if (provider.models.isEmpty()) "$label (no candidates; refresh or reselect)" else label,
        description = if (provider.models.isEmpty()) null else
            "Tool calls and continuation unverified. Requests may fail, incur charges or return unexpected content.",
        selected = active != null,
        initialChildKey = active?.model?.takeIf { model -> provider.models.any { it.model == model } }
            ?: provider.defaultModel ?: provider.models.firstOrNull()?.model ?: provider.providerId,
        enabled = provider.models.isNotEmpty(),
        children = {
            provider.models.map { row ->
                val current = active?.takeIf { it.model == row.model }
                RuntimeMenuOption.Branch(
                    key = row.model,
                    label = row.label,
                    selected = current != null,
                    initialChildKey = current?.reasoningEffort?.takeIf { it in row.efforts } ?: "default",
                    children = {
                        (listOf<ReasoningEffort?>(null) + row.efforts).map { effort ->
                            RuntimeMenuOption.Leaf(
                                key = effort ?: "default",
                                label = effort?.wireName ?: row.defaultLabel(),
                                selected = current != null && current.reasoningEffort == effort,
                                selection = RuntimeMenuSelection.GeminiModel(provider.providerId, row.model, effort),
                            )
                        }
                    },
                )
            }
        },
    )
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
    modelLabel: String,
    reasoning: ReasoningEffort,
    tier: ServiceTier,
    unavailableReason: ExecutionUnavailableReason.ProviderUnavailable?,
): String {
    val base = "$modelLabel ${reasoning.wireName}" + if (tier == ServiceTier.Default) "" else " ${tier.label()}"
    return when {
        unavailableReason != null -> "${unavailableReason.providerId} (unavailable) / $base"
        showProviderPrefix && !providerLabel.isNullOrBlank() -> "$providerLabel / $base"
        else -> base
    }
}

private fun buildResponsesRoot(
    provider: RuntimeConfigurationProviderOption,
    responses: RuntimeRunnerConfiguration.Responses?,
): RuntimeMenuOption.Branch {
    val current = responses?.takeIf { it.providerId == provider.providerId }
    val models = provider.models.filter { it.efforts.isNotEmpty() && it.tiers.isNotEmpty() }
    val first = models.firstOrNull()
    return RuntimeMenuOption.Branch(
        key = provider.providerId,
        label = if (first == null) "${provider.label} (no models)" else provider.label,
        selected = current != null,
        initialChildKey = current?.model?.takeIf { model -> models.any { it.model == model } }
            ?: provider.defaultModel?.takeIf { model -> models.any { it.model == model } }
            ?: first?.model ?: provider.providerId,
        children = { buildModelBranches(provider.providerId, models, current) },
        enabled = first != null,
    )
}

private fun buildModelBranches(
    providerId: String,
    modelOptions: List<RuntimeConfigurationModelOption>,
    current: RuntimeRunnerConfiguration.Responses?,
): List<RuntimeMenuOption> = modelOptions.map { option ->
    val model = option.model
    val currentModel = current?.takeIf { it.model == model }
    RuntimeMenuOption.Branch(
        key = model,
        label = option.label,
        selected = currentModel != null,
        initialChildKey = currentModel?.reasoning?.takeIf { it in option.efforts }
            ?: option.defaultEffort?.takeIf { it in option.efforts } ?: option.efforts.first(),
        children = {
            option.efforts.map { effort ->
                val currentEffort = currentModel?.takeIf { it.reasoning == effort }
                RuntimeMenuOption.Branch(
                    key = effort,
                    label = effort.wireName,
                    selected = currentEffort != null,
                    initialChildKey = currentEffort?.tier?.takeIf { it in option.tiers } ?: option.tiers.first(),
                    children = {
                        option.tiers.map { tier ->
                            RuntimeMenuOption.Leaf(
                                key = tier,
                                label = tier.label(),
                                selected = tier == currentEffort?.tier,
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

private data class AcpClientMenuKey(val id: String)

private fun buildAcpRoot(client: AcpClientConfig, active: RuntimeRunnerConfiguration.Acp?): RuntimeMenuOption {
    val key = AcpClientMenuKey(client.id)
    val online = client.online && active?.online != false
    val options = if (online) acpOptions(client, active) else emptyList()
    val overrides = active?.configOverrides ?: emptyMap()
    val retry = active?.probeError?.takeIf { online }?.let { message ->
        RuntimeMenuOption.Leaf(
            key = RuntimeMenuSelection.RetryAcpProbe,
            label = "Retry loading options",
            selected = false,
            selection = RuntimeMenuSelection.RetryAcpProbe,
            description = message,
        )
    }
    if (!online || (options.isEmpty() && retry == null)) {
        return RuntimeMenuOption.Leaf(
            key = key,
            label = if (online) client.name else "${client.name} (offline)",
            selected = active != null,
            selection = RuntimeMenuSelection.AcpConfiguration(client.id, overrides),
            description = active?.probeError,
            enabled = online,
        )
    }
    return RuntimeMenuOption.Branch(
        key = key,
        label = client.name,
        selected = active != null,
        initialChildKey = retry?.key ?: options.first().preferredChoice(client, active),
        children = {
            val choices = if (options.isEmpty()) emptyList() else
                buildAcpChoices(client, active, options, 0, overrides, active != null)
            listOfNotNull(retry) + choices
        },
    )
}

private fun buildAcpChoices(
    client: AcpClientConfig,
    active: RuntimeRunnerConfiguration.Acp?,
    options: List<AcpConfigOption>,
    index: Int,
    overrides: Map<String, String>,
    selectedPath: Boolean,
): List<RuntimeMenuOption> {
    val option = options[index]
    val currentValue = option.effectiveValue(client, active)
    val nextChoice = options.getOrNull(index + 1)?.preferredChoice(client, active)
    return option.options.map { choice ->
        val selected = selectedPath && choice.value == currentValue
        val label = choice.name.ifBlank { choice.value }
        val unchangedDefault = if (active != null) choice.value == currentValue else choice.value == client.defaults[option.id]
        val updated = if (unchangedDefault) overrides else overrides + (option.id to choice.value)
        if (nextChoice == null) {
            RuntimeMenuOption.Leaf(
                key = choice.value,
                label = label,
                selected = selected,
                selection = acpSelection(client, active, updated),
                description = choice.description,
            )
        } else {
            RuntimeMenuOption.Branch(
                key = choice.value,
                label = label,
                selected = selected,
                initialChildKey = nextChoice,
                children = { buildAcpChoices(client, active, options, index + 1, updated, selected) },
                description = choice.description,
            )
        }
    }
}

private fun acpSelection(
    client: AcpClientConfig,
    active: RuntimeRunnerConfiguration.Acp?,
    updated: Map<String, String>,
): RuntimeMenuSelection {
    val changed = active?.let { updated.filter { (id, value) -> it.configOverrides[id] != value }.entries.singleOrNull() }
    return if (changed == null) RuntimeMenuSelection.AcpConfiguration(client.id, updated)
    else RuntimeMenuSelection.AcpOption(changed.key, changed.value)
}

private fun acpOptions(client: AcpClientConfig?, active: RuntimeRunnerConfiguration.Acp?): List<AcpConfigOption> =
    acpOptionMetadata(client?.cachedConfigOptions.orEmpty(), active?.lastKnownConfigOptions.orEmpty(), active?.configOptions.orEmpty())
        .filter { it.type == "select" && it.options.isNotEmpty() }
        .sortedBy { it.category != "model" }

private fun AcpConfigOption.effectiveValue(client: AcpClientConfig?, active: RuntimeRunnerConfiguration.Acp?): String =
    resolveAcpOptionValue(
        this,
        active?.configOverrides.orEmpty(),
        client?.defaults.orEmpty(),
        active?.lastKnownConfigOptions.orEmpty(),
        active?.configOptions.orEmpty(),
        frozenDefaultModel = active?.frozenDefaultModel,
    )

private fun AcpConfigOption.preferredChoice(client: AcpClientConfig, active: RuntimeRunnerConfiguration.Acp?): String =
    effectiveValue(client, active).takeIf { value -> options.any { it.value == value } } ?: options.first().value

private fun acpTriggerLabel(
    runner: RuntimeRunnerConfiguration.Acp,
    client: AcpClientConfig?,
    unavailable: Boolean,
    offline: Boolean,
): String {
    val name = runner.clientName?.takeIf(String::isNotBlank) ?: client?.name?.takeIf(String::isNotBlank) ?: "Provider"
    if (unavailable) return "ACP ${runner.clientConfigId} (unavailable)"
    if (offline) return "$name (offline)"
    val summary = acpOptions(client, runner).map { option ->
        val value = option.effectiveValue(client, runner)
        option.displayValue(value)
    }.filter(String::isNotBlank)
    return if (summary.isEmpty()) name else "$name / ${summary.joinToString(" ")}"
}

private fun ServiceTier.label(): String = when (this) {
    ServiceTier.Default -> "default"
    ServiceTier.Fast -> "fast"
    ServiceTier.Flex -> "flex"
    ServiceTier.Ultrafast -> "ultrafast"
}
