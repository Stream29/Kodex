package io.github.stream29.kodex.frontend.component.settings.viewmodel.settings

import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentProviderConfig
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentProviderSelection
import io.github.stream29.kodex.app.settings.contract.*
import io.github.stream29.kodex.cli.settings.KodexNewSessionSettings
import io.github.stream29.kodex.env.protocol.EnvironmentStatus
import io.github.stream29.kodex.openai.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*

public actual fun createNewSessionDefaultsViewModel(
    dependencies: NewSessionDefaultsDependencies,
    ownerScope: CoroutineScope,
): NewSessionSettingsViewModel = DefaultNewSessionSettingsViewModel(dependencies, ownerScope)

private class DefaultNewSessionSettingsViewModel(
    private val dependencies: NewSessionDefaultsDependencies,
    ownerScope: CoroutineScope,
) : NewSessionSettingsViewModel {
    private val owner = SupervisorJob(ownerScope.coroutineContext[Job])
    private val scope = CoroutineScope(ownerScope.coroutineContext + owner)
    private var closed = false
    private val active get() = !closed && owner.isActive
    private val mutableState = MutableStateFlow(project(0, dependencies.defaults.value))
    override val state = mutableState.asStateFlow()

    init {
        scope.launch {
            combine(
                dependencies.defaults, dependencies.providerCatalogs,
                dependencies.environments ?: flowOf(emptyList()),
                dependencies.acpClients ?: flowOf(emptyList()),
            ) { _, _, _, _ -> Unit }.collect {
                if (active) refresh()
            }
        }
        owner.invokeOnCompletion { close() }
        if (!owner.isActive) close()
    }

    private fun project(
        revision: Long,
        value: KodexNewSessionSettings,
        pending: PendingDefaultEnvironment? = null,
        draft: PendingResponsesChoice? = null,
        pendingGeminiId: String? = null,
    ): NewSessionSettingsState {
        val llmEntries = dependencies.providerCatalogs.value.llmCatalogs()
        val responses = value.providerConfig as? AgentProviderSelection.Responses
        val gemini = value.providerConfig as? AgentProviderConfig.Gemini
        val validPendingGeminiId = pendingGeminiId?.takeIf { id ->
            llmEntries.any { it.provider.id == id && it.provider.protocol == ProviderProtocol.GeminiInteractions }
        }
        val staged = draft?.let { choice ->
            val entry = llmEntries.firstOrNull {
                it.provider.id == choice.providerId && it.provider.protocol.responsesProtocol != null
            } ?: return@let null
            if (choice.automatic && llmEntries.responsesProviderFor(null)?.provider?.id != choice.providerId) {
                return@let null
            }
            val stagedModel = choice.model
            val candidate = stagedModel?.let { entry.selectableModel(it) }
            val sameAsSaved = responses != null &&
                (if (choice.automatic) responses.providerId == null else responses.providerId == choice.providerId)
            if (stagedModel == null) {
                choice.copy(reasoningEffort = null, serviceTier = null)
            } else if (candidate != null) {
                val nextEffort = choice.reasoningEffort?.takeIf { it in candidate.efforts }
                val nextTier = choice.serviceTier?.takeIf { it in candidate.tiers }
                if (sameAsSaved && stagedModel == responses.model && nextEffort == null && nextTier == null) {
                    null
                } else {
                    choice.copy(reasoningEffort = nextEffort, serviceTier = nextTier)
                }
            } else {
                if (sameAsSaved) null else choice.copy(model = null, reasoningEffort = null, serviceTier = null)
            }
        }
        val selectedId = validPendingGeminiId ?: staged?.providerId ?: responses?.providerId ?: gemini?.providerId
        val selectedEntry = when {
            selectedId != null -> llmEntries.firstOrNull { it.provider.id == selectedId }
            responses != null -> llmEntries.responsesProviderFor(null)
            else -> null
        }
        val model = when {
            validPendingGeminiId != null -> null
            staged != null -> staged.model
            else -> responses?.model ?: gemini?.model
        }
        val options = SettingsModelOptions(selectedEntry, model)
        return NewSessionSettingsState(
            revision = if (draft != staged || pendingGeminiId != validPendingGeminiId) revision + 1 else revision,
            settings = value,
            providerOptions = llmEntries.map { it.provider },
            modelOptions = options.models,
            pendingGeminiId = validPendingGeminiId,
            modelLabels = options.labels,
            defaultEffort = options.defaultEffort,
            pendingResponses = staged,
            reasoningOptions = options.current?.efforts.orEmpty(),
            serviceTierOptions = options.current?.tiers.orEmpty(),
            selectedProviderUnavailable = selectedId != null && selectedEntry == null,
            environments = dependencies.environments?.value.orEmpty(),
            acpClients = acpProvidersForEnvironment(
                if (pending == null) value.defaultEnvironmentId else pending.environmentId,
                dependencies.acpClients?.value.orEmpty(),
                dependencies.environments?.value.orEmpty(),
            ),
            pendingEnvironment = pending,
            configuredModelIds = options.configuredModelIds,
            catalogDiagnostic = if (selectedEntry != null && options.models.isEmpty()) {
                selectedEntry.emptyModelOptionsMessage()
            } else null,
            unavailableModelHint = if (selectedEntry != null && model != null && options.current == null) {
                selectedEntry.unavailableModelMessage(model)
            } else null,
            configuredModelHint = if (selectedEntry != null && model != null && model in options.configuredModelIds) {
                selectedEntry.provider.protocol.configuredModelHint()
            } else null,
        )
    }

    override fun updateDefaultEnvironment(expectedRevision: Long, environmentId: String?) {
        edit(expectedRevision) { snapshot ->
            val current = snapshot.settings
            if (environmentId == snapshot.effectiveEnvironmentId) return@edit
            if (environmentId != null && dependencies.environments?.value?.none {
                    it.environmentId.value == environmentId && it.status != EnvironmentStatus.Revoked
                } != false
            ) return@edit
            if (current.providerConfig is AgentProviderConfig.Acp) {
                setPending(snapshot, if (environmentId == current.defaultEnvironmentId) null else PendingDefaultEnvironment(environmentId))
            } else {
                dependencies.admitExecutionDefaults(current, environmentId, current.providerConfig)
            }
        }
    }

    override fun selectAcpClient(expectedRevision: Long, clientConfigId: String) {
        edit(expectedRevision) { snapshot ->
            val client = snapshot.acpClients.firstOrNull { it.id == clientConfigId && it.online } ?: return@edit
            val current = snapshot.settings.providerConfig as? AgentProviderConfig.Acp
            saveProvider(snapshot, current?.takeIf { it.clientConfigId == client.id }
                ?: AgentProviderConfig.Acp(client.id))
        }
    }

    private fun saveProvider(snapshot: NewSessionSettingsState, provider: AgentProviderSelection) {
        val current = snapshot.settings
        setPending(snapshot, null)
        if (snapshot.pendingEnvironment == null && current.providerConfig == provider) return
        dependencies.admitExecutionDefaults(current, snapshot.effectiveEnvironmentId, provider)
    }

    private fun setPending(snapshot: NewSessionSettingsState, pending: PendingDefaultEnvironment?) {
        if (snapshot.pendingEnvironment == pending && snapshot.pendingResponses == null && snapshot.pendingGeminiId == null) return
        val canonical = dependencies.defaults.value
        mutableState.value = project(snapshot.revision + 1, canonical, pending.takeIf { canonical == snapshot.settings })
    }

    private fun refresh() {
        val previous = mutableState.value
        val value = dependencies.defaults.value
        val unchanged = value == previous.settings
        mutableState.value = project(
            previous.revision + if (unchanged) 0 else 1,
            value,
            previous.pendingEnvironment.takeIf { unchanged },
            previous.pendingResponses.takeIf { unchanged },
            previous.pendingGeminiId.takeIf { unchanged },
        )
    }

    private fun edit(revision: Long, admission: (NewSessionSettingsState) -> Unit) {
        if (!active) return
        // Do not admit against an old projection if a source changed before its collector ran.
        refresh()
        val snapshot = mutableState.value
        if (snapshot.revision != revision) return
        try {
            admission(snapshot)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Throwable) {
            dependencies.reportFailure(failure)
        }
    }

    override fun updateProvider(expectedRevision: Long, providerId: String?) {
        edit(expectedRevision) { snapshot ->
            val id = providerId?.trim()
            if (id != null && id.isEmpty()) return@edit
            val entries = dependencies.providerCatalogs.value.llmCatalogs()
            if (id == null && entries.responsesProviderFor(null) == null) {
                saveProvider(snapshot, KodexNewSessionSettings().providerConfig)
                return@edit
            }
            val target = (if (id == null) entries.responsesProviderFor(null) else entries.llmProviderFor(id)) ?: return@edit
            if (target.provider.protocol == ProviderProtocol.GeminiInteractions) {
                val saved = snapshot.settings.providerConfig as? AgentProviderConfig.Gemini
                if (saved?.providerId == target.provider.id) {
                    setPending(snapshot, null)
                } else {
                    val default = target.chooseGemini()
                    if (default != null) saveProvider(snapshot, default)
                    else mutableState.value = project(snapshot.revision + 1, snapshot.settings, snapshot.pendingEnvironment, pendingGeminiId = target.provider.id)
                }
                return@edit
            }
            val savedResponses = snapshot.settings.providerConfig as? AgentProviderSelection.Responses
            val matchesSaved = savedResponses != null &&
                (if (id == null) savedResponses.providerId == null else savedResponses.providerId == target.provider.id)
            if (matchesSaved && snapshot.pendingEnvironment == null) {
                setPending(snapshot, null)
                return@edit
            }
            choose(snapshot, target, automatic = id == null)
        }
    }

    private fun choose(
        snapshot: NewSessionSettingsState,
        target: ProviderCatalogEntry,
        automatic: Boolean,
        model: OpenAiModelId? = null,
        effort: ReasoningEffort? = null,
        tier: ServiceTier? = null,
    ) {
        val current = snapshot.settings.providerConfig as? AgentProviderSelection.Responses
        val old = current?.let { if (it.providerId == null && automatic) it.copy(providerId = target.provider.id) else it }
        val choice = target.chooseResponses(old, model, effort, tier)
        if (choice != null) {
            saveProvider(snapshot, if (automatic) choice.copy(providerId = null) else choice)
            return
        }
        if (model == null) {
            require(effort == null && tier == null) { "Choose a model first." }
            val pending = PendingResponsesChoice(
                providerId = target.provider.id,
                model = null,
                automatic = automatic,
            )
            mutableState.value = project(snapshot.revision + 1, snapshot.settings, snapshot.pendingEnvironment, pending)
            return
        }
        val efforts = target.availableReasoningEfforts(model)
        val tiers = target.availableServiceTiers(model)
        require(efforts.isNotEmpty() && tiers.isNotEmpty()) {
            "Model ${model.value} is not eligible for this protocol or has no supported reasoning options. Choose another model or provider."
        }
        if (effort != null) {
            require(effort in efforts) { "Choose a supported reasoning effort for ${model.value}." }
        }
        if (tier != null) {
            require(tier in tiers) { "Choose a supported service tier for ${model.value}." }
        }
        val pending = PendingResponsesChoice(
            providerId = target.provider.id,
            model = model,
            automatic = automatic,
            reasoningEffort = effort,
            serviceTier = tier,
        )
        mutableState.value = project(snapshot.revision + 1, snapshot.settings, snapshot.pendingEnvironment, pending)
    }

    private fun editModelSettings(
        revision: Long,
        model: OpenAiModelId? = null,
        effort: ReasoningEffort? = null,
        tier: ServiceTier? = null,
    ) = edit(revision) { snapshot ->
        val gemini = snapshot.settings.providerConfig as? AgentProviderConfig.Gemini
        val geminiId = snapshot.pendingGeminiId ?: gemini?.providerId
        if (geminiId != null && snapshot.pendingResponses == null) {
            if (tier != null || (model == null && snapshot.pendingGeminiId != null)) return@edit
            val selected = model ?: gemini?.model ?: return@edit
            val level = if (model != null && snapshot.pendingGeminiId == null) {
                gemini?.takeIf { it.model == model }?.reasoningEffort
            } else effort
            val choice = requireNotNull(dependencies.providerCatalogs.value.llmProviderFor(geminiId)?.chooseGemini(selected, level)) {
                "This model or reasoning effort is unavailable. Refresh the catalog or choose another option."
            }
            saveProvider(snapshot, choice)
            return@edit
        }
        if (model == null && effort == null && tier == null) return@edit
        val current = snapshot.settings.providerConfig as? AgentProviderSelection.Responses
        val staged = snapshot.pendingResponses
        if (current == null && staged == null) return@edit
        val id = staged?.providerId ?: current?.providerId
        val entries = dependencies.providerCatalogs.value.llmCatalogs()
        val entry = entries.responsesProviderFor(id) ?: return@edit
        val targetModel = model ?: if (staged != null) staged.model else current?.model
        if (targetModel == null) return@edit
        val sameStagedModel = staged != null && (model == null || model == staged.model)
        val targetEffort = effort ?: staged?.reasoningEffort?.takeIf { sameStagedModel }
        val targetTier = tier ?: staged?.serviceTier?.takeIf { sameStagedModel }
        choose(
            snapshot = snapshot,
            target = entry,
            automatic = staged?.automatic ?: (id == null),
            model = targetModel,
            effort = targetEffort,
            tier = targetTier,
        )
    }

    override fun updateModel(expectedRevision: Long, model: OpenAiModelId) = editModelSettings(expectedRevision, model = model)

    override fun updateReasoningEffort(expectedRevision: Long, reasoningEffort: ReasoningEffort?) =
        editModelSettings(expectedRevision, effort = reasoningEffort)

    override fun updateServiceTier(expectedRevision: Long, serviceTier: ServiceTier) =
        editModelSettings(expectedRevision, tier = serviceTier)

    override fun dismissOperationFailure() {
        if (active) dependencies.dismissFailure()
    }

    override fun cancelPending() {
        if (!active) return
        val snapshot = mutableState.value
        if (snapshot.pendingEnvironment == null && snapshot.pendingResponses == null && snapshot.pendingGeminiId == null) return
        mutableState.value = project(snapshot.revision + 1, dependencies.defaults.value, pending = null, draft = null)
    }

    override fun hidePage() {
        cancelPending()
    }

    override fun close() {
        if (closed) return
        closed = true
        setPending(mutableState.value, null)
        mutableState.value = mutableState.value.copy(active = false)
        owner.cancel()
    }
}
