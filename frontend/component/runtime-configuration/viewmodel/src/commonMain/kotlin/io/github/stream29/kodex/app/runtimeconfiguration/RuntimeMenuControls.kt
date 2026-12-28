package io.github.stream29.kodex.app.runtimeconfiguration

import io.github.stream29.kodex.acp.contract.AcpClientConfig
import io.github.stream29.kodex.acp.contract.AcpConfigOption
import io.github.stream29.kodex.acp.contract.AcpConfigOptionMetadata
import io.github.stream29.kodex.acp.contract.filterVisibleAcpOptions
import io.github.stream29.kodex.acp.contract.isAgyCommand
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.LlmConfig
import io.github.stream29.kodex.app.settings.contract.ExecutionUnavailableReason
import io.github.stream29.kodex.app.settings.contract.ProviderProtocol
import io.github.stream29.kodex.app.settings.contract.displayLabel
import io.github.stream29.kodex.openai.ModelCatalogRowSource
import io.github.stream29.kodex.openai.OpenAiModelId
import io.github.stream29.kodex.openai.ReasoningEffort
import io.github.stream29.kodex.openai.ServiceTier

private data object StandardTierKey
private data object DefaultThinkingKey
private data object AcpFollowClientKey
private data class AcpClientMenuKey(val id: String)
private data class AcpRemoveOverrideKey(val optionId: String)
private data class ResponsesModelMenuKey(
    val model: OpenAiModelId,
    val singleEffort: ReasoningEffort.Known?,
    val hasSpecialTiers: Boolean,
)

private const val StandardTierLabel = "standard"
private const val AcpFollowClientLabel = "Follow client"
private const val AcpRetryProbeLabel = "Retry loading options"
private const val AcpClearOverridesLabel = "Follow client defaults"
private const val OutOfTableDescription = "Saved override is not listed by the client."
private const val OutOfTableDefaultDescription = "Saved default is not listed by the client."
private const val AgyDisabledDefaultDescription = "Default option 'mode' is disabled for agy clients; remove it to clear."
private const val AgyDisabledDefaultOnLaunchChangeDescription =
    "Default option 'mode' is disabled for agy clients; remove it before saving the new command."
private const val LaunchChangedLegacyDefaultDescription =
    "Saved launch settings changed. Remove to clear, or save and probe options before editing defaults."

public actual fun projectAcpClientDefaults(
    options: List<AcpConfigOptionMetadata>,
    defaults: Map<String, String>,
    isAgy: Boolean,
    launchChanged: Boolean,
    choiceButtonText: ((String) -> String)?,
): AcpClientDefaultsProjection {
    val context = AcpClientDisplayContext(
        optionItems = projectAcpOptionItems(options, isAgy),
        client = null,
        active = null,
        savedValues = defaults,
        retryPresent = false,
        summaryVisible = false,
        resourceDefaults = true,
        defaultsButtonText = choiceButtonText,
    )
    val dimensions = context.displayed.map { displayed ->
        val raw = displayed.raw
        val hasSaved = raw.id in defaults
        val savedValue = defaults[raw.id]
        val followChoice = AcpDefaultChoice(
            key = "",
            label = AcpFollowClientLabel,
            value = null,
            selected = !hasSaved,
        )
        val valueChoices = displayed.displayChoices
            .distinctBy { it.value }
            .map { choice ->
                val outOfTable = choice.value in displayed.outOfTableValues
                val description = if (outOfTable) {
                    listOfNotNull(choice.description, OutOfTableDefaultDescription).joinToString("\n")
                } else {
                    choice.description
                }
                AcpDefaultChoice(
                    key = "value:${choice.value}",
                    label = choice.name,
                    value = choice.value,
                    selected = hasSaved && savedValue == choice.value,
                    description = description,
                )
            }
        AcpDefaultDimension(
            optionId = raw.id,
            fieldLabel = raw.name.ifBlank { raw.id },
            selectedKey = if (hasSaved) "value:${savedValue.orEmpty()}" else "",
            outOfTable = displayed.outOfTableValues.isNotEmpty(),
            choices = listOf(followChoice) + valueChoices,
        )
    }
    val unknownDefaults = context.unknownOverrides.map { (savedId, savedValue) ->
        val disabledForAgy = isAgy && savedId == "mode"
        val displayId = savedId.ifBlank { "\"$savedId\"" }
        val displayValue = savedValue.ifBlank { "\"$savedValue\"" }
        val reason = when {
            disabledForAgy && launchChanged -> AgyDisabledDefaultOnLaunchChangeDescription
            disabledForAgy -> AgyDisabledDefaultDescription
            launchChanged -> LaunchChangedLegacyDefaultDescription
            else -> OutOfTableDefaultDescription
        }
        AcpUnknownDefault(
            optionId = savedId,
            value = savedValue,
            label = "$displayId: $displayValue",
            reason = reason,
            disabledForAgy = disabledForAgy,
        )
    }
    return AcpClientDefaultsProjection(
        dimensions = dimensions,
        unknownDefaults = unknownDefaults,
    )
}

public actual fun projectLlmConfigMenuOptions(
    active: LlmConfig?,
    providerOptions: List<RuntimeConfigurationProviderOption>,
    acpClients: List<AcpClientConfig>,
    allowOfflineAcp: Boolean,
): List<RuntimeMenuOption> {
    val providers = providerOptions.selectableProviders()
    val acp = (active as? LlmConfig.Acp)?.let { RuntimeRunnerConfiguration.Acp(config = it) }
    return buildLlmConfigMenuOptions(
        active = active,
        providers = providers,
        acpClients = acpClients,
        activeAcp = acp,
        allowOfflineAcp = allowOfflineAcp,
        acpContext = { client, current, online, retryPresent, _ ->
            val readOptions = online || allowOfflineAcp
            AcpClientDisplayContext(
                optionItems = if (readOptions) acpOptions(client, current) else emptyList(),
                client = client,
                active = current,
                savedValues = current?.config?.overrides.orEmpty(),
                retryPresent = retryPresent,
                summaryVisible = false,
            )
        },
        acpUnavailable = false,
        acpOffline = false,
    )
}

public actual fun projectRuntimeMenuControls(state: RuntimeConfigurationState): List<RuntimeMenuControl> {
    if (state.closed) return emptyList()
    val runner = state.runner
    val responses = runner as? RuntimeRunnerConfiguration.Responses
    val gemini = runner as? RuntimeRunnerConfiguration.Gemini
    val legacy = runner as? RuntimeRunnerConfiguration.LegacyResponses
    val acp = runner as? RuntimeRunnerConfiguration.Acp
    val activeConfig: LlmConfig? = when (runner) {
        is RuntimeRunnerConfiguration.Responses -> runner.config
        is RuntimeRunnerConfiguration.Gemini -> runner.config
        is RuntimeRunnerConfiguration.Acp -> runner.config
        is RuntimeRunnerConfiguration.LegacyResponses, is RuntimeRunnerConfiguration.Unselected -> null
    }
    val environmentId = state.effectiveEnvironmentId.ifEmpty {
        (runner as? RuntimeRunnerConfiguration.Unselected)?.environmentId.orEmpty()
    }
    val clients = state.acpClients.filter { environmentId.isNotEmpty() && it.environmentId == environmentId }
    val activeClient = clients.firstOrNull { it.id == acp?.config?.clientConfigId }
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
            return AcpClientDisplayContext(
                optionItems = if (online) acpOptions(null, active) else emptyList(),
                client = null,
                active = active,
                savedValues = active?.config?.overrides.orEmpty(),
                retryPresent = retryPresent,
                summaryVisible = summaryVisible,
            )
        }
        return acpContexts.getOrPut(client.id) {
            AcpClientDisplayContext(
                optionItems = if (online) acpOptions(client, active) else emptyList(),
                client = client,
                active = active,
                savedValues = active?.config?.overrides.orEmpty(),
                retryPresent = retryPresent,
                summaryVisible = summaryVisible,
            )
        }
    }
    val providers = state.providerOptions.selectableProviders()
    val activeId = responses?.config?.providerId ?: gemini?.config?.providerId ?: legacy?.legacy?.providerId
    val activeProvider = providers.firstOrNull { it.providerId == activeId }
    val unavailableProvider = (responses?.unavailableReason ?: gemini?.unavailableReason ?: legacy?.unavailableReason)?.let { reason ->
        providers.firstOrNull { it.providerId == reason.providerId }
    }
    val showProvider = providers.size > 1
    val triggerLabel = when (runner) {
        is RuntimeRunnerConfiguration.Responses -> {
            val config = runner.config
            val prefix = responsesPrefix(
                activeProvider?.label ?: unavailableProvider?.label,
                showProvider,
                runner.unavailableReason,
            )
            val tier = (config as? LlmConfig.Codex)?.tier
            val suffix = responsesSuffix(config.effort, tier)
            val saved = state.providerOptions.firstOrNull { it.providerId == config.providerId }
                ?.models?.firstOrNull { it.model == config.model }
            modelTrigger(activeProvider, config.model.value, saved, prefix, suffix) { row ->
                suffix.takeIf { config.effort in row.efforts && (tier == null || tier in row.tiers) }
            }
        }
        is RuntimeRunnerConfiguration.LegacyResponses -> {
            val savedLegacy = runner.legacy
            val prefix = responsesPrefix(
                activeProvider?.label ?: unavailableProvider?.label,
                showProvider,
                runner.unavailableReason,
            )
            val suffix = responsesSuffix(savedLegacy.effort, savedLegacy.tier)
            val saved = state.providerOptions.firstOrNull { it.providerId == savedLegacy.providerId }
                ?.models?.firstOrNull { it.model == savedLegacy.model }
            modelTrigger(activeProvider, savedLegacy.model.value, saved, prefix, suffix) { row ->
                suffix.takeIf { savedLegacy.effort in row.efforts && (savedLegacy.tier == null || savedLegacy.tier in row.tiers) }
            }
        }
        is RuntimeRunnerConfiguration.Acp -> {
            val triggerClient = activeClient ?: state.acpClients.firstOrNull { it.id == runner.config.clientConfigId }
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
            val config = runner.config
            val provider = activeProvider?.takeIf { it.protocol == ProviderProtocol.GeminiInteractions }
            val row = provider?.models?.firstOrNull { it.model == config.model }
            val effort = config.thinkingLevel
            val prefix = when {
                runner.unavailableReason != null -> "${provider?.label ?: config.providerId} (unavailable) / "
                provider != null && showProvider -> "${provider.label} / "
                else -> ""
            }
            val suffix = effort?.wireName ?: row?.defaultLabel() ?: "Server default"
            modelTrigger(provider, config.model.value, row, prefix, suffix) { other ->
                when {
                    effort == null -> other.defaultLabel()
                    effort in other.efforts -> effort.wireName
                    else -> null
                }
            }
        }
        is RuntimeRunnerConfiguration.Unselected -> "Select provider"
    }
    val roots = buildLlmConfigMenuOptions(
        active = activeConfig,
        providers = providers,
        acpClients = clients,
        activeAcp = acp,
        allowOfflineAcp = false,
        acpContext = ::acpContext,
        acpUnavailable = acpUnavailable,
        acpOffline = acpOffline,
    )
    val acpHasOutOfTableOverride = acp != null && activeClient != null && !acpUnavailable && !acpOffline &&
        acpContexts[activeClient.id]?.hasOutOfTableOverride() == true
    return listOf(
        RuntimeMenuControl.Cascade(
            id = RuntimeMenuControl.ProviderModelId,
            fieldLabel = "Runtime",
            triggerLabel = triggerLabel,
            roots = roots,
            warning = runner is RuntimeRunnerConfiguration.Unselected ||
                runner is RuntimeRunnerConfiguration.LegacyResponses ||
                responses?.unavailableReason != null ||
                gemini?.unavailableReason != null ||
                acpUnavailable || acpOffline || acp?.probeError != null ||
                acpHasOutOfTableOverride,
        ),
    )
}

private fun List<RuntimeConfigurationProviderOption>.selectableProviders(): List<RuntimeConfigurationProviderOption> =
    map { provider ->
        if (provider.protocol == ProviderProtocol.GeminiInteractions) provider
        else provider.copy(models = provider.models.filter { it.efforts.isNotEmpty() })
    }

private fun buildLlmConfigMenuOptions(
    active: LlmConfig?,
    providers: List<RuntimeConfigurationProviderOption>,
    acpClients: List<AcpClientConfig>,
    activeAcp: RuntimeRunnerConfiguration.Acp?,
    allowOfflineAcp: Boolean,
    acpContext: (
        client: AcpClientConfig,
        active: RuntimeRunnerConfiguration.Acp?,
        online: Boolean,
        retryPresent: Boolean,
        summaryVisible: Boolean,
    ) -> AcpClientDisplayContext,
    acpUnavailable: Boolean,
    acpOffline: Boolean,
): List<RuntimeMenuOption> = buildList {
    providers.forEach { provider ->
        val labels = allocateLabels(provider.menuBaseLabels(), ::runtimeMenuText)
        when (provider.protocol) {
            ProviderProtocol.GeminiInteractions ->
                add(buildGeminiRoot(provider, active as? LlmConfig.Gemini, labels))
            ProviderProtocol.DeepSeekResponses,
            ProviderProtocol.ChatGptOAuth,
            ProviderProtocol.CodexApi,
            -> add(buildResponsesRoot(provider, active as? LlmConfig.Responses, labels))
        }
    }
    acpClients.forEach { client ->
        val matchedAcp = activeAcp?.takeIf { it.config.clientConfigId == client.id }
        val online = client.online && matchedAcp?.online != false
        val context = acpContext(
            client,
            matchedAcp,
            online,
            online && matchedAcp?.probeError != null,
            matchedAcp != null && !acpUnavailable && !acpOffline,
        )
        add(buildAcpRoot(client, context, online, allowOfflineAcp))
    }
}

private fun RuntimeConfigurationModelOption.defaultLabel(): String =
    defaultEffort?.let { "Server default (${it.wireName})" } ?: "Server default"

private fun buildGeminiRoot(
    provider: RuntimeConfigurationProviderOption,
    runner: LlmConfig.Gemini?,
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
                if (row.efforts.isEmpty()) {
                    RuntimeMenuOption.Leaf(
                        key = row.model,
                        label = labels.getValue(row.model.value),
                        selected = current != null && current.thinkingLevel == null,
                        selection = RuntimeMenuSelection.Configure(
                            LlmConfig.Gemini(provider.providerId, row.model, thinkingLevel = null),
                        ),
                        description = configuredNote,
                    )
                } else {
                    RuntimeMenuOption.Branch(
                        key = row.model,
                        label = labels.getValue(row.model.value),
                        selected = current != null,
                        initialChildKey = current?.thinkingLevel?.takeIf { it in row.efforts } ?: DefaultThinkingKey,
                        description = configuredNote,
                        children = {
                            (listOf<ReasoningEffort.Known?>(null) + row.efforts).map { effort ->
                                RuntimeMenuOption.Leaf(
                                    key = effort ?: DefaultThinkingKey,
                                    label = effort?.wireName ?: row.defaultLabel(),
                                    selected = current != null && current.thinkingLevel == effort,
                                    selection = RuntimeMenuSelection.Configure(
                                        LlmConfig.Gemini(provider.providerId, row.model, thinkingLevel = effort),
                                    ),
                                    description = configuredNote,
                                )
                            }
                        },
                    )
                }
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
    reasoning: ReasoningEffort.Known,
    tier: ServiceTier?,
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

private fun responsesSuffix(reasoning: ReasoningEffort, tier: ServiceTier?): String =
    reasoning.wireName + (tier?.let { " ${it.label()}" } ?: "")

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
            "User-configured model (unverified): standard routing only; select reasoning effort explicitly; requests may fail or incur charges."
        ProviderProtocol.ChatGptOAuth, ProviderProtocol.CodexApi ->
            "User-configured model (unverified): Medium or a listed effort, standard routing only. Requests may fail or incur charges."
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
    runner: LlmConfig.Responses?,
    labels: Map<String, String>,
): RuntimeMenuOption.Branch {
    val current = runner?.takeIf { it.providerId == provider.providerId && it.matchesProtocol(provider.protocol) }
    val models = provider.models
    val first = models.firstOrNull()
    val emptySuffix = provider.emptyReason ?: "no models"
    val initialModel = current?.let { active -> models.firstOrNull { it.model == active.model } }
        ?: provider.defaultModel?.let { model -> models.firstOrNull { it.model == model } }
        ?: first
    return RuntimeMenuOption.Branch(
        key = provider.providerId,
        label = if (first == null) "${provider.label} ($emptySuffix)" else provider.label,
        selected = current != null,
        initialChildKey = initialModel?.menuKey(provider.protocol) ?: provider.providerId,
        children = { buildResponsesModelOptions(provider.providerId, provider.protocol, models, labels, current) },
        enabled = first != null,
        description = if (first == null) {
            "Refresh the model catalog in Providers or add extra model IDs."
        } else null,
    )
}

private fun buildResponsesModelOptions(
    providerId: String,
    protocol: ProviderProtocol,
    modelOptions: List<RuntimeConfigurationModelOption>,
    labels: Map<String, String>,
    current: LlmConfig.Responses?,
): List<RuntimeMenuOption> = modelOptions.map { option ->
    val model = option.model
    val currentModel = current?.takeIf { it.model == model }
    val configuredNote = configuredModelNote(protocol, option.source)
    val label = labels.getValue(model.value)
    val singleEffort = option.efforts.singleOrNull()
    val specialTiers = option.specialTiers(protocol)
    val key = ResponsesModelMenuKey(model, singleEffort, specialTiers.isNotEmpty())
    if (singleEffort != null) {
        buildResponsesEffortOption(
            providerId = providerId,
            protocol = protocol,
            model = model,
            effort = singleEffort,
            specialTiers = specialTiers,
            key = key,
            label = label,
            description = configuredNote,
            currentEffort = currentModel?.takeIf { it.effort == singleEffort },
        )
    } else {
        RuntimeMenuOption.Branch(
            key = key,
            label = label,
            selected = currentModel != null,
            initialChildKey = currentModel?.effort?.takeIf { it in option.efforts }
                ?: option.defaultEffort?.takeIf { it in option.efforts } ?: option.efforts.first(),
            description = configuredNote,
            children = {
                option.efforts.map { effort ->
                    buildResponsesEffortOption(
                        providerId = providerId,
                        protocol = protocol,
                        model = model,
                        effort = effort,
                        specialTiers = specialTiers,
                        key = effort,
                        label = effort.wireName,
                        description = configuredNote,
                        currentEffort = currentModel?.takeIf { it.effort == effort },
                    )
                }
            },
        )
    }
}

private fun buildResponsesEffortOption(
    providerId: String,
    protocol: ProviderProtocol,
    model: OpenAiModelId,
    effort: ReasoningEffort.Known,
    specialTiers: List<ServiceTier>,
    key: Any,
    label: String,
    description: String?,
    currentEffort: LlmConfig.Responses?,
): RuntimeMenuOption {
    val currentTier = (currentEffort as? LlmConfig.Codex)?.tier
    fun leaf(tier: ServiceTier?, leafKey: Any, leafLabel: String): RuntimeMenuOption.Leaf {
        val config = when (protocol) {
            ProviderProtocol.DeepSeekResponses -> LlmConfig.DeepSeek(providerId, model, effort)
            ProviderProtocol.ChatGptOAuth, ProviderProtocol.CodexApi -> LlmConfig.Codex(providerId, model, effort, tier)
            ProviderProtocol.GeminiInteractions -> error("Unexpected Gemini protocol in Responses menu.")
        }
        return RuntimeMenuOption.Leaf(
            key = leafKey,
            label = leafLabel,
            selected = currentEffort != null && currentTier == tier,
            selection = RuntimeMenuSelection.Configure(config),
            description = description,
        )
    }
    if (specialTiers.isEmpty()) {
        return leaf(tier = null, leafKey = key, leafLabel = label)
    }
    return RuntimeMenuOption.Branch(
        key = key,
        label = label,
        selected = currentEffort != null,
        initialChildKey = currentTier?.takeIf { it in specialTiers } ?: StandardTierKey,
        description = description,
        children = {
            buildList {
                add(leaf(tier = null, leafKey = StandardTierKey, leafLabel = StandardTierLabel))
                specialTiers.forEach { tier ->
                    add(leaf(tier = tier, leafKey = tier, leafLabel = tier.label()))
                }
            }
        },
    )
}

private fun LlmConfig.Responses.matchesProtocol(protocol: ProviderProtocol): Boolean = when (protocol) {
    ProviderProtocol.DeepSeekResponses -> this is LlmConfig.DeepSeek
    ProviderProtocol.ChatGptOAuth, ProviderProtocol.CodexApi -> this is LlmConfig.Codex
    ProviderProtocol.GeminiInteractions -> false
}

private fun RuntimeConfigurationModelOption.specialTiers(protocol: ProviderProtocol): List<ServiceTier> =
    if (protocol == ProviderProtocol.DeepSeekResponses) emptyList() else tiers

private fun RuntimeConfigurationModelOption.menuKey(protocol: ProviderProtocol): ResponsesModelMenuKey =
    ResponsesModelMenuKey(model, efforts.singleOrNull(), specialTiers(protocol).isNotEmpty())

private data class AcpOptionItem(
    val id: String,
    val name: String,
    val category: String?,
    val type: String,
    val options: List<AcpChoiceDisplayInput>,
    val liveOption: AcpConfigOption?,
) {
    val isModel: Boolean get() = id == "model" || category == "model"

    fun displayValue(value: String): String {
        val display = options.firstOrNull { it.value == value }?.name?.ifBlank { value } ?: value
        return if (isModel) foldAcpLineBreaks(display) else display
    }

    fun effectiveValueOrNull(client: AcpClientConfig?, active: RuntimeRunnerConfiguration.Acp?): String? =
        if (liveOption != null) {
            resolveAcpOptionValue(
                liveOption,
                active?.config?.overrides.orEmpty(),
                client?.defaults.orEmpty(),
                active?.lastKnownConfigOptions.orEmpty(),
                active?.configOptions.orEmpty(),
                frozenDefaultModel = active?.frozenDefaultModel,
            )
        } else {
            active?.config?.overrides?.get(id)
        }
}

private fun AcpConfigOptionMetadata.toOptionItem(): AcpOptionItem {
    val live = this as? AcpConfigOption
    val choices = if (live != null) {
        live.options.map { AcpChoiceDisplayInput(it.value, it.name, it.description) }
    } else {
        options.map { AcpChoiceDisplayInput(it.value, it.name, description = null) }
    }
    return AcpOptionItem(
        id = id,
        name = name,
        category = category,
        type = type,
        options = choices,
        liveOption = live,
    )
}

private data class AcpDisplayedOption(
    val raw: AcpOptionItem,
    val displayChoices: List<AcpChoiceDisplayOutput>,
    val outOfTableValues: Set<String>,
) {
    fun displayValue(value: String): String {
        val display = displayChoices.firstOrNull { it.value == value }?.name?.ifBlank { value } ?: value
        return if (raw.isModel) foldAcpLineBreaks(display) else display
    }
}

private class AcpClientDisplayContext(
    optionItems: List<AcpOptionItem>,
    val client: AcpClientConfig?,
    val active: RuntimeRunnerConfiguration.Acp?,
    private val savedValues: Map<String, String>,
    retryPresent: Boolean,
    private val summaryVisible: Boolean,
    private val resourceDefaults: Boolean = false,
    private val defaultsButtonText: ((String) -> String)? = null,
) {
    private val retryPresent: Boolean = retryPresent && client?.readOnly != true
    val options: List<AcpOptionItem> = optionItems
    val unknownOverrides: List<Pair<String, String>> = savedValues.entries
        .filter { (id, _) -> options.none { it.id == id } }
        .map { it.key to it.value }

    val displayed: List<AcpDisplayedOption> by lazy {
        val buttonIndex = if (!resourceDefaults && summaryVisible && active != null) {
            summaryLastVisibleIndex(client, active, options)?.takeIf { options[it].isModel }
        } else null
        val unknownLabels = if (resourceDefaults) emptyList() else {
            unknownOverrides.map { (id, value) -> removeOverrideLabel(id, value) }
        }
        options.mapIndexed { index, option ->
            val extra = savedValues[option.id]?.takeIf { saved -> option.options.none { it.value == saved } }
            val choices = if (option.isModel) {
                val fixedMenu = buildList {
                    add(AcpFollowClientLabel)
                    if (!resourceDefaults && index == 0) {
                        if (retryPresent) add(AcpRetryProbeLabel)
                        addAll(unknownLabels)
                    }
                }
                val fixedButtons = if (resourceDefaults) listOf(AcpFollowClientLabel) else emptyList()
                val buttonText = when {
                    resourceDefaults -> defaultsButtonText
                    index == buttonIndex -> ::runtimeSummaryButtonText
                    else -> null
                }
                projectAcpDisplayChoices(
                    isModel = true,
                    options = option.options,
                    extraValues = listOfNotNull(extra),
                    fixedMenuLabels = fixedMenu,
                    fixedButtonLabels = fixedButtons,
                    menuText = ::runtimeMenuText,
                    buttonText = buttonText,
                )
            } else {
                projectAcpDisplayChoices(isModel = false, options = option.options) + listOfNotNull(
                    extra?.let { AcpChoiceDisplayOutput(value = it, name = it.ifBlank { "\"$it\"" }) },
                )
            }
            AcpDisplayedOption(option, choices, setOfNotNull(extra))
        }
    }

    fun hasOutOfTableOverride(): Boolean {
        if (options.isEmpty() || savedValues.isEmpty()) return false
        return savedValues.any { (id, value) ->
            val option = options.firstOrNull { it.id == id } ?: return@any true
            option.options.none { it.value == value }
        }
    }
}

private fun summaryLastVisibleIndex(
    client: AcpClientConfig?,
    active: RuntimeRunnerConfiguration.Acp,
    options: List<AcpOptionItem>,
): Int? {
    var last: Int? = null
    options.forEachIndexed { index, option ->
        val value = option.effectiveValueOrNull(client, active) ?: return@forEachIndexed
        val visible = if (option.isModel) {
            option.options.any { it.value == value } || foldAcpLineBreaks(value).isNotBlank()
        } else {
            option.displayValue(value).isNotBlank()
        }
        if (visible) last = index
    }
    return last
}

private fun removeOverrideLabel(optionId: String, value: String): String = "Remove $optionId ($value)"

private fun buildAcpRoot(
    client: AcpClientConfig,
    context: AcpClientDisplayContext,
    online: Boolean,
    allowOfflineAcp: Boolean,
): RuntimeMenuOption {
    val key = AcpClientMenuKey(client.id)
    val active = context.active
    val allowSelect = online || allowOfflineAcp
    val options = context.options
    val overrides = active?.config?.overrides ?: emptyMap()
    val clientLabel = if (online) client.name else "${client.name} (offline)"
    val retry = active?.probeError?.takeIf { online && !client.readOnly }?.let { message ->
        RuntimeMenuOption.Leaf(
            key = RuntimeMenuSelection.RetryAcpProbe,
            label = AcpRetryProbeLabel,
            selected = false,
            selection = RuntimeMenuSelection.RetryAcpProbe,
            description = message,
        )
    }
    if (!allowSelect) {
        return RuntimeMenuOption.Leaf(
            key = key,
            label = clientLabel,
            selected = active != null,
            selection = RuntimeMenuSelection.Configure(LlmConfig.Acp(client.id, overrides.toMap())),
            description = active?.probeError,
            enabled = false,
        )
    }
    val removeUnknown = context.unknownOverrides.map { (savedId, savedValue) ->
        RuntimeMenuOption.Leaf(
            key = AcpRemoveOverrideKey(savedId),
            label = removeOverrideLabel(savedId, savedValue),
            selected = false,
            selection = RuntimeMenuSelection.Configure(LlmConfig.Acp(client.id, overrides - savedId)),
            description = OutOfTableDescription,
        )
    }
    if (options.isEmpty() && retry == null && removeUnknown.isEmpty()) {
        return RuntimeMenuOption.Leaf(
            key = key,
            label = clientLabel,
            selected = active != null && overrides.isEmpty(),
            selection = RuntimeMenuSelection.Configure(LlmConfig.Acp(client.id, emptyMap())),
            description = active?.probeError,
            enabled = true,
        )
    }
    return RuntimeMenuOption.Branch(
        key = key,
        label = clientLabel,
        selected = active != null,
        initialChildKey = retry?.key
            ?: options.firstOrNull()?.preferredChildKey(overrides)
            ?: removeUnknown.firstOrNull()?.key
            ?: AcpFollowClientKey,
        children = {
            if (options.isEmpty()) {
                val clearAll = if (overrides.size > 1) {
                    RuntimeMenuOption.Leaf(
                        key = AcpFollowClientKey,
                        label = AcpClearOverridesLabel,
                        selected = false,
                        selection = RuntimeMenuSelection.Configure(LlmConfig.Acp(client.id, emptyMap())),
                        description = "Removes all saved overrides for this client.",
                    )
                } else null
                listOfNotNull(retry, clearAll) + removeUnknown
            } else {
                listOfNotNull(retry) + removeUnknown +
                    buildAcpChoices(client, context.displayed, 0, overrides, active != null)
            }
        },
    )
}

private fun buildAcpChoices(
    client: AcpClientConfig,
    options: List<AcpDisplayedOption>,
    index: Int,
    overrides: Map<String, String>,
    selectedPath: Boolean,
): List<RuntimeMenuOption> {
    val displayed = options[index]
    val option = displayed.raw
    val nextOption = options.getOrNull(index + 1)
    val followUpdated = overrides - option.id
    val followSelected = selectedPath && option.id !in overrides
    val followDescription = if (client.readOnly) {
        null
    } else {
        client.defaults[option.id]?.let { "Client default: ${option.displayValue(it)}" }
    }
    val followEntry = if (nextOption == null) {
        RuntimeMenuOption.Leaf(
            key = AcpFollowClientKey,
            label = AcpFollowClientLabel,
            selected = followSelected,
            selection = RuntimeMenuSelection.Configure(LlmConfig.Acp(client.id, followUpdated)),
            description = followDescription,
        )
    } else {
        RuntimeMenuOption.Branch(
            key = AcpFollowClientKey,
            label = AcpFollowClientLabel,
            selected = followSelected,
            initialChildKey = nextOption.raw.preferredChildKey(followUpdated),
            children = { buildAcpChoices(client, options, index + 1, followUpdated, followSelected) },
            description = followDescription,
        )
    }
    val choiceEntries = displayed.displayChoices.map { choice ->
        val selected = selectedPath && overrides[option.id] == choice.value
        val updated = overrides + (option.id to choice.value)
        // Read-only candidate profiles omit choice descriptions even when merging duplicate model names.
        val choiceDescription = if (option.liveOption != null) choice.description else null
        val description = if (choice.value in displayed.outOfTableValues) {
            listOfNotNull(choiceDescription, OutOfTableDescription).joinToString("\n")
        } else choiceDescription
        if (nextOption == null) {
            RuntimeMenuOption.Leaf(
                key = choice.value,
                label = choice.name,
                selected = selected,
                selection = RuntimeMenuSelection.Configure(LlmConfig.Acp(client.id, updated)),
                description = description,
            )
        } else {
            RuntimeMenuOption.Branch(
                key = choice.value,
                label = choice.name,
                selected = selected,
                initialChildKey = nextOption.raw.preferredChildKey(updated),
                children = { buildAcpChoices(client, options, index + 1, updated, selected) },
                description = description,
            )
        }
    }
    return listOf(followEntry) + choiceEntries
}

private fun AcpOptionItem.preferredChildKey(overrides: Map<String, String>): Any =
    if (id in overrides) overrides.getValue(id) else AcpFollowClientKey

private fun acpOptions(client: AcpClientConfig?, active: RuntimeRunnerConfiguration.Acp?): List<AcpOptionItem> {
    val liveOrCached = acpOptionMetadata(
        client?.cachedConfigOptions.orEmpty(),
        active?.lastKnownConfigOptions.orEmpty(),
        active?.configOptions.orEmpty(),
    )
    // Read-only profiles carry candidateOptions without currentValue, defaults, or descriptions.
    val source: List<AcpConfigOptionMetadata> = liveOrCached.ifEmpty {
        if (client?.readOnly == true) client.candidateOptions else emptyList()
    }
    val isAgy = client != null && !client.readOnly && isAgyCommand(client.command)
    return projectAcpOptionItems(source, isAgy)
}

private fun projectAcpOptionItems(
    options: List<AcpConfigOptionMetadata>,
    isAgy: Boolean,
): List<AcpOptionItem> =
    filterVisibleAcpOptions(options, isAgy)
        .filter { it.type == "select" && it.options.isNotEmpty() }
        .distinctBy { it.id }
        .map(AcpConfigOptionMetadata::toOptionItem)
        .sortedBy { !it.isModel }

private data class AcpSummarySegment(val text: String, val isModel: Boolean)

private fun acpTriggerLabel(
    runner: RuntimeRunnerConfiguration.Acp,
    client: AcpClientConfig?,
    unavailable: Boolean,
    offline: Boolean,
    displayedOptions: () -> List<AcpDisplayedOption>,
): String {
    val name = runner.clientName?.takeIf(String::isNotBlank) ?: client?.name?.takeIf(String::isNotBlank) ?: "Provider"
    if (unavailable) return "ACP ${runner.config.clientConfigId} (unavailable)"
    if (offline) return "$name (offline)"
    val segments = displayedOptions().mapNotNull { displayed ->
        val value = displayed.raw.effectiveValueOrNull(client, runner) ?: return@mapNotNull null
        AcpSummarySegment(displayed.displayValue(value), displayed.raw.isModel)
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
    ServiceTier.Fast -> "fast"
    ServiceTier.Flex -> "flex"
    ServiceTier.Ultrafast -> "ultrafast"
}
