package io.github.stream29.kodex.app.settings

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
        val staged = draft?.takeIf { choice ->
            llmEntries.any { it.provider.id == choice.providerId && choice.model in it.selectableModels() } &&
                (!choice.automatic || llmEntries.responsesProviderFor(null)?.provider?.id == choice.providerId)
        }
        val selectedId = pendingGeminiId ?: staged?.providerId ?: responses?.providerId ?: gemini?.providerId
        val selectedEntry = when {
            selectedId != null -> llmEntries.firstOrNull { it.provider.id == selectedId }
            responses != null -> llmEntries.responsesProviderFor(null)
            else -> null
        }
        val selectingGemini = pendingGeminiId != null || (gemini != null && staged == null)
        val model = if (pendingGeminiId == null) staged?.model ?: responses?.model ?: gemini?.model else null
        val modelOptions = if (selectingGemini) {
            selectedEntry?.baseModels.orEmpty().mapNotNull { selectedEntry?.chooseGemini(it.slug)?.model }.distinct()
        } else selectedEntry?.selectableModels().orEmpty()
        val rows = selectedEntry?.baseModels.orEmpty().associateBy { it.slug }
        val names = modelOptions.associateWith { rows.getValue(it).displayName.ifBlank { it.value } }
        val counts = names.values.groupingBy { it }.eachCount()
        return NewSessionSettingsState(
            revision = if (draft != staged) revision + 1 else revision,
            settings = value,
            providerOptions = llmEntries.map { it.provider },
            modelOptions = modelOptions,
            pendingGeminiId = pendingGeminiId,
            modelLabels = names.mapValues { (id, name) -> if (counts.getValue(name) > 1) "$name (${id.value})" else name },
            defaultEffort = model?.let { rows[it]?.defaultReasoningLevel },
            pendingResponses = staged,
            reasoningOptions = model?.takeIf { it in modelOptions }?.let { selectedEntry?.availableReasoningEfforts(it) }.orEmpty(),
            serviceTierOptions = model?.takeIf { it in modelOptions }?.let { selectedEntry?.availableServiceTiers(it) }.orEmpty(),
            selectedProviderUnavailable = selectedId != null && selectedEntry == null,
            environments = dependencies.environments?.value.orEmpty(),
            acpClients = acpProvidersForEnvironment(
                if (pending == null) value.defaultEnvironmentId else pending.environmentId,
                dependencies.acpClients?.value.orEmpty(),
                dependencies.environments?.value.orEmpty(),
            ),
            pendingEnvironment = pending,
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
        if (choice == null) {
            require(effort == null && tier == null) { "Choose a supported model, reasoning effort and service tier." }
            val pending = target.requireEffortChoice(model, automatic)
            mutableState.value = project(snapshot.revision + 1, snapshot.settings, snapshot.pendingEnvironment, pending)
            return
        }
        saveProvider(snapshot, if (automatic) choice.copy(providerId = null) else choice)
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
        val entry = entries.responsesProviderFor(id)
        if (entry != null) choose(snapshot, entry, staged?.automatic ?: (id == null), model ?: staged?.model ?: current?.model, effort, tier)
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
