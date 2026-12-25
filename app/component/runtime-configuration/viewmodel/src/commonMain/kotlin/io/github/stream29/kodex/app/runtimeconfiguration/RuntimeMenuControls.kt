package io.github.stream29.kodex.app.runtimeconfiguration

import io.github.stream29.kodex.acp.contract.AcpClientConfig
import io.github.stream29.kodex.acp.contract.AcpConfigOption
import io.github.stream29.kodex.app.settings.contract.ExecutionUnavailableReason
import io.github.stream29.kodex.app.settings.contract.displayLabel
import io.github.stream29.kodex.app.settings.contract.ProviderProtocol
import io.github.stream29.kodex.openai.ModelCatalogRowSource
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
    val acpContexts = mutableMapOf<String, AcpClientDisplayContext>()
    fun acpContext(
        client: AcpClientConfig?,
        active: RuntimeRunnerConfiguration.Acp?,
        online: Boolean,
        retryPresent: Boolean,
        summaryVisible: Boolean,
    ): AcpClientDisplayContext {
        if (client == null) {
            return AcpClientDisplayContext(null, active, online, retryPresent, summaryVisible)
        }
        return acpContexts.getOrPut(client.id) {
            AcpClientDisplayContext(client, active, online, retryPresent, summaryVisible)
        }
    }
    val providers = state.providerOptions.map { provider ->
        if (provider.protocol == ProviderProtocol.GeminiInteractions) provider else provider.copy(
            models = provider.models.filter { it.efforts.isNotEmpty() && it.tiers.isNotEmpty() },
        )
    }
    val activeId = gemini?.providerId ?: responses?.providerId
    val activeProvider = providers.firstOrNull { it.providerId == activeId }
    val unavailableProvider = (responses?.unavailableReason ?: gemini?.unavailableReason)?.let { reason ->
        providers.firstOrNull { it.providerId == reason.providerId }
    }
    val showProvider = providers.size > 1
    val triggerLabel = when (runner) {
        is RuntimeRunnerConfiguration.Responses -> {
            val prefix = responsesPrefix(
                activeProvider?.label ?: unavailableProvider?.label,
                showProvider,
                runner.unavailableReason,
            )
            val suffix = responsesSuffix(runner.reasoning, runner.tier)
            val saved = state.providerOptions.firstOrNull { it.providerId == activeId }
                ?.models?.firstOrNull { it.model == runner.model }
            modelTrigger(activeProvider, runner.model.value, saved, prefix, suffix) { row ->
                suffix.takeIf { runner.reasoning in row.efforts && runner.tier in row.tiers }
            }
        }
        is RuntimeRunnerConfiguration.Acp -> {
            val triggerClient = activeClient ?: state.acpClients.firstOrNull { it.id == runner.clientConfigId }
            acpTriggerLabel(runner, triggerClient, acpUnavailable, acpOffline) {
                acpContext(
                    client = triggerClient,
                    active = runner,
                    online = true,
                    retryPresent = activeClient != null && runner.probeError != null,
                    summaryVisible = true,
                ).displayed
            }
        }
        is RuntimeRunnerConfiguration.Gemini -> {
            val provider = activeProvider?.takeIf { it.protocol == ProviderProtocol.GeminiInteractions }
            val row = provider?.models?.firstOrNull { it.model == runner.model }
            val effort = runner.reasoningEffort
            val prefix = when {
                runner.unavailableReason != null -> "${provider?.label ?: runner.providerId} (unavailable) / "
                provider != null && showProvider -> "${provider.label} / "
                else -> ""
            }
            val suffix = effort?.wireName ?: row?.defaultLabel() ?: "Server default"
            modelTrigger(provider, runner.model.value, row, prefix, suffix) { other ->
                when {
                    effort == null -> other.defaultLabel()
                    effort in other.efforts -> effort.wireName
                    else -> null
                }
            }
        }
        is RuntimeRunnerConfiguration.Unselected -> "Select provider"
    }
    val roots = buildList {
        providers.forEach { provider ->
            val labels = allocateLabels(provider.menuBaseLabels(), ::runtimeMenuText)
            if (provider.protocol == ProviderProtocol.GeminiInteractions) add(buildGeminiRoot(provider, gemini, labels))
            else add(buildResponsesRoot(provider, responses, labels))
        }
        clients.forEach { client ->
            val active = acp?.takeIf { it.clientConfigId == client.id }
            val online = client.online && active?.online != false
            val context = acpContext(
                client = client,
                active = active,
                online = online,
                retryPresent = online && active?.probeError != null,
                summaryVisible = active != null && !acpUnavailable && !acpOffline,
            )
            add(buildAcpRoot(client, context))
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
    labels: Map<String, String>,
): RuntimeMenuOption.Branch {
    val active = runner?.takeIf { it.providerId == provider.providerId }
    val label = provider.label.ifBlank { provider.protocol.displayLabel() }
    val emptySuffix = provider.emptyReason ?: "no candidates"
    return RuntimeMenuOption.Branch(
        key = provider.providerId,
        label = if (provider.models.isEmpty()) "$label ($emptySuffix)" else label,
        selected = active != null,
        initialChildKey = active?.model?.takeIf { model -> provider.models.any { it.model == model } }
            ?: provider.defaultModel?.takeIf { model -> provider.models.any { it.model == model } }
            ?: provider.models.firstOrNull()?.model ?: provider.providerId,
        enabled = provider.models.isNotEmpty(),
        description = if (provider.models.isEmpty()) {
            "Refresh the model catalog in Providers or add extra model IDs."
        } else null,
        children = {
            provider.models.map { row ->
                val current = active?.takeIf { it.model == row.model }
                val configuredNote = configuredModelNote(provider.protocol, row.source)
                RuntimeMenuOption.Branch(
                    key = row.model,
                    label = labels.getValue(row.model.value),
                    selected = current != null,
                    initialChildKey = current?.reasoningEffort?.takeIf { it in row.efforts } ?: "default",
                    description = configuredNote,
                    children = {
                        (listOf<ReasoningEffort?>(null) + row.efforts).map { effort ->
                            RuntimeMenuOption.Leaf(
                                key = effort ?: "default",
                                label = effort?.wireName ?: row.defaultLabel(),
                                selected = current != null && current.reasoningEffort == effort,
                                selection = RuntimeMenuSelection.GeminiModel(provider.providerId, row.model, effort),
                                description = configuredNote,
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
    val prefix = responsesPrefix(providerLabel, showProviderPrefix, unavailableReason)
    return "$prefix$modelLabel ${responsesSuffix(reasoning, tier)}"
}

private fun responsesPrefix(
    providerLabel: String?,
    showProviderPrefix: Boolean,
    unavailableReason: ExecutionUnavailableReason.ProviderUnavailable?,
): String = when {
    unavailableReason != null -> {
        val name = providerLabel?.takeIf(String::isNotBlank)
            ?: if (unavailableReason.providerId == "automatic") "Automatic" else unavailableReason.providerId
        "$name (unavailable) / "
    }
    showProviderPrefix && !providerLabel.isNullOrBlank() -> "$providerLabel / "
    else -> ""
}

private fun responsesSuffix(reasoning: ReasoningEffort, tier: ServiceTier): String =
    reasoning.wireName + if (tier == ServiceTier.Default) "" else " ${tier.label()}"

private fun RuntimeConfigurationProviderOption.baseLabels(): Map<String, String> =
    models.associate { it.model.value to it.label }

private fun RuntimeConfigurationProviderOption.menuBaseLabels(): Map<String, String> =
    models.associate { row ->
        row.model.value to if (row.source == ModelCatalogRowSource.Configured) {
            "${row.label} (configured)"
        } else {
            row.label
        }
    }

private fun configuredModelNote(protocol: ProviderProtocol, source: ModelCatalogRowSource): String? {
    if (source != ModelCatalogRowSource.Configured) return null
    return when (protocol) {
        ProviderProtocol.GeminiInteractions ->
            "User-configured model (unverified): server default or a listed thinking level. Requests may fail or incur charges."
        ProviderProtocol.DeepSeekResponses ->
            "User-configured model (unverified): Default tier only; select reasoning effort explicitly; requests may fail or incur charges."
        ProviderProtocol.ChatGptOAuth, ProviderProtocol.CodexApi ->
            "User-configured model (unverified): Medium or a listed effort, Default tier only. Requests may fail or incur charges."
    }
}

private fun modelTrigger(
    provider: RuntimeConfigurationProviderOption?,
    id: String,
    saved: RuntimeConfigurationModelOption?,
    prefix: String,
    suffix: String,
    availableSuffix: (RuntimeConfigurationModelOption) -> String?,
): String {
    val fallback = "$prefix${saved?.label ?: id} $suffix"
    if (provider == null || saved == null || provider.models.size < 2) return fallback
    val index = provider.models.indexOfFirst { it.model == saved.model }
    if (index < 0) return fallback
    val base = provider.baseLabels()
    val labels = if (firstLineTrigger) {
        fun firstLine(text: String): String = text.lineSequence().first()
        if (firstLine(prefix) != prefix) return "#${index + 1} $fallback"
        val suffixes = provider.models.associate { it.model.value to availableSuffix(it) }
        allocateLabels(base, ::runtimeTriggerText, button = { key, label ->
            suffixes[key]?.let { firstLine("$label $it") }
        }, visible = ::firstLine)
    } else {
        allocateLabels(base, ::runtimeTriggerText)
    }
    return "$prefix${labels.getValue(id)} $suffix"
}

private fun buildResponsesRoot(
    provider: RuntimeConfigurationProviderOption,
    responses: RuntimeRunnerConfiguration.Responses?,
    labels: Map<String, String>,
): RuntimeMenuOption.Branch {
    val current = responses?.takeIf { it.providerId == provider.providerId }
    val models = provider.models
    val first = models.firstOrNull()
    val emptySuffix = provider.emptyReason ?: "no models"
    return RuntimeMenuOption.Branch(
        key = provider.providerId,
        label = if (first == null) "${provider.label} ($emptySuffix)" else provider.label,
        selected = current != null,
        initialChildKey = current?.model?.takeIf { model -> models.any { it.model == model } }
            ?: provider.defaultModel?.takeIf { model -> models.any { it.model == model } }
            ?: first?.model ?: provider.providerId,
        children = { buildModelBranches(provider.providerId, provider.protocol, models, labels, current) },
        enabled = first != null,
        description = if (first == null) {
            "Refresh the model catalog in Providers or add extra model IDs."
        } else null,
    )
}

private fun buildModelBranches(
    providerId: String,
    protocol: ProviderProtocol,
    modelOptions: List<RuntimeConfigurationModelOption>,
    labels: Map<String, String>,
    current: RuntimeRunnerConfiguration.Responses?,
): List<RuntimeMenuOption> = modelOptions.map { option ->
    val model = option.model
    val currentModel = current?.takeIf { it.model == model }
    val configuredNote = configuredModelNote(protocol, option.source)
    RuntimeMenuOption.Branch(
        key = model,
        label = labels.getValue(model.value),
        selected = currentModel != null,
        initialChildKey = currentModel?.reasoning?.takeIf { it in option.efforts }
            ?: option.defaultEffort?.takeIf { it in option.efforts } ?: option.efforts.first(),
        description = configuredNote,
        children = {
            option.efforts.map { effort ->
                val currentEffort = currentModel?.takeIf { it.reasoning == effort }
                RuntimeMenuOption.Branch(
                    key = effort,
                    label = effort.wireName,
                    selected = currentEffort != null,
                    initialChildKey = currentEffort?.tier?.takeIf { it in option.tiers } ?: option.tiers.first(),
                    description = configuredNote,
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
                                description = configuredNote,
                            )
                        }
                    },
                )
            }
        },
    )
}

private data class AcpClientMenuKey(val id: String)

private data class AcpDisplayedOption(
    val raw: AcpConfigOption,
    val displayOption: AcpConfigOption,
)

private class AcpClientDisplayContext(
    val client: AcpClientConfig?,
    val active: RuntimeRunnerConfiguration.Acp?,
    val online: Boolean,
    private val retryPresent: Boolean,
    private val summaryVisible: Boolean,
) {
    val options: List<AcpConfigOption> = if (online) acpOptions(client, active) else emptyList()

    val displayed: List<AcpDisplayedOption> by lazy {
        val buttonIndex = if (summaryVisible && active != null) {
            summaryLastVisibleIndex(client, active, options)?.takeIf { options[it].isAcpModelOption() }
        } else null
        options.mapIndexed { index, option ->
            val choices = if (option.isAcpModelOption()) {
                option.displayChoices(
                    fixedMenuLabels = if (index == 0 && retryPresent) listOf("Retry loading options") else emptyList(),
                    menuText = ::runtimeMenuText,
                    buttonText = if (index == buttonIndex) ::runtimeSummaryButtonText else null,
                )
            } else {
                option.displayChoices()
            }
            AcpDisplayedOption(option, option.copy(options = choices))
        }
    }
}

private fun summaryLastVisibleIndex(
    client: AcpClientConfig?,
    active: RuntimeRunnerConfiguration.Acp,
    options: List<AcpConfigOption>,
): Int? {
    var last: Int? = null
    options.forEachIndexed { index, option ->
        val value = option.effectiveValue(client, active)
        val visible = if (option.isAcpModelOption()) {
            option.options.any { it.value == value } || foldAcpLineBreaks(value).isNotBlank()
        } else {
            option.displayValue(value).isNotBlank()
        }
        if (visible) last = index
    }
    return last
}

private fun buildAcpRoot(client: AcpClientConfig, context: AcpClientDisplayContext): RuntimeMenuOption {
    val key = AcpClientMenuKey(client.id)
    val active = context.active
    val online = context.online
    val options = context.options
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
                buildAcpChoices(client, active, context.displayed, 0, overrides, active != null)
            listOfNotNull(retry) + choices
        },
    )
}

private fun buildAcpChoices(
    client: AcpClientConfig,
    active: RuntimeRunnerConfiguration.Acp?,
    options: List<AcpDisplayedOption>,
    index: Int,
    overrides: Map<String, String>,
    selectedPath: Boolean,
): List<RuntimeMenuOption> {
    val displayed = options[index]
    val option = displayed.raw
    val currentValue = option.effectiveValue(client, active)
    val nextChoice = options.getOrNull(index + 1)?.raw?.preferredChoice(client, active)
    return displayed.displayOption.options.map { choice ->
        val selected = selectedPath && choice.value == currentValue
        val unchangedDefault = if (active != null) choice.value == currentValue else choice.value == client.defaults[option.id]
        val updated = if (unchangedDefault) overrides else overrides + (option.id to choice.value)
        if (nextChoice == null) {
            RuntimeMenuOption.Leaf(
                key = choice.value,
                label = choice.name,
                selected = selected,
                selection = acpSelection(client, active, updated),
                description = choice.description,
            )
        } else {
            RuntimeMenuOption.Branch(
                key = choice.value,
                label = choice.name,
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

private data class AcpSummarySegment(val text: String, val isModel: Boolean)

private fun acpTriggerLabel(
    runner: RuntimeRunnerConfiguration.Acp,
    client: AcpClientConfig?,
    unavailable: Boolean,
    offline: Boolean,
    displayedOptions: () -> List<AcpDisplayedOption>,
): String {
    val name = runner.clientName?.takeIf(String::isNotBlank) ?: client?.name?.takeIf(String::isNotBlank) ?: "Provider"
    if (unavailable) return "ACP ${runner.clientConfigId} (unavailable)"
    if (offline) return "$name (offline)"
    val segments = displayedOptions().map { displayed ->
        val value = displayed.raw.effectiveValue(client, runner)
        AcpSummarySegment(displayed.displayOption.displayValue(value), displayed.raw.isAcpModelOption())
    }.filter { it.text.isNotBlank() }
    if (segments.isEmpty()) return name
    val lastModelIndex = segments.indexOfLast { it.isModel }
    if (lastModelIndex < 0) return "$name / ${segments.joinToString(" ") { it.text }}"
    val summary = segments.mapIndexed { index, segment ->
        if (index < lastModelIndex) foldAcpLineBreaks(segment.text) else segment.text
    }.joinToString(" ")
    return "${foldAcpLineBreaks(name)} / $summary"
}

private fun ServiceTier.label(): String = when (this) {
    ServiceTier.Default -> "default"
    ServiceTier.Fast -> "fast"
    ServiceTier.Flex -> "flex"
    ServiceTier.Ultrafast -> "ultrafast"
}
