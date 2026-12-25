package io.github.stream29.kodex.app.sessiontitlesettings

import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentProviderSelection
import io.github.stream29.kodex.frontend.component.settings.viewmodel.settings.SettingsModelOptions
import io.github.stream29.kodex.frontend.component.settings.viewmodel.settings.configuredModelHint
import io.github.stream29.kodex.app.settings.contract.*
import io.github.stream29.kodex.frontend.component.settings.viewmodel.settings.emptyModelOptionsMessage
import io.github.stream29.kodex.frontend.component.settings.viewmodel.settings.llmCatalogs
import io.github.stream29.kodex.frontend.component.settings.viewmodel.settings.selectableModel
import io.github.stream29.kodex.cli.settings.SessionTitleSettings
import io.github.stream29.kodex.openai.OpenAiModelId
import io.github.stream29.kodex.openai.ReasoningEffort
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.launch

public actual fun createSessionTitleSettingsViewModel(
    dependencies: SessionTitleSettingsDependencies,
    ownerScope: CoroutineScope,
): SessionTitleSettingsViewModel = DefaultSessionTitleSettingsViewModel(dependencies, ownerScope)

private class DefaultSessionTitleSettingsViewModel(
    private val dependencies: SessionTitleSettingsDependencies,
    ownerScope: CoroutineScope,
) : SessionTitleSettingsViewModel {
    private val owner = Job(ownerScope.coroutineContext[Job])
    private val scope = CoroutineScope(ownerScope.coroutineContext + owner)
    private var pending: Pair<SessionTitleSettings, PendingResponsesChoice>? = null
    private val mutable = MutableStateFlow(project())
    override val state: StateFlow<SessionTitleSettingsState> = mutable.asStateFlow()
    private val active: Boolean get() = owner.isActive && !mutable.value.closed

    init {
        scope.launch {
            combine(
                dependencies.settings,
                dependencies.providerCatalogs,
            ) { _, _ -> Unit }
                .collect { if (active) mutable.value = project() }
        }
        owner.invokeOnCompletion { close() }
        if (!owner.isActive) close()
    }

    private fun project(): SessionTitleSettingsState {
        val settings = dependencies.settings.value
        val entries = dependencies.providerCatalogs.value.llmCatalogs().filter { it.provider.protocol.responsesProtocol != null }
        val staged = pending?.let { (baseline, choice) ->
            if (baseline != settings) return@let null
            val entry = entries.firstOrNull { it.provider.id == choice.providerId } ?: return@let null
            val stagedModel = choice.model
            val candidate = stagedModel?.let { entry.selectableModel(it) }
            when {
                stagedModel == null -> choice.copy(reasoningEffort = null, serviceTier = null)
                candidate != null -> choice.copy(
                    reasoningEffort = choice.reasoningEffort?.takeIf { it in candidate.efforts },
                    serviceTier = null,
                )
                choice.providerId == settings.providerId -> null
                else -> choice.copy(model = null, reasoningEffort = null, serviceTier = null)
            }
        }
        pending = staged?.let { settings to it }
        val id = staged?.providerId ?: settings.providerId
        val entry = entries.firstOrNull { it.provider.id == id }
        val displayedModel = if (staged != null) staged.model else settings.model
        val options = SettingsModelOptions(entry, displayedModel)
        return SessionTitleSettingsState(
            providerId = settings.providerId,
            providerOptions = entries.map { it.provider },
            selectedProviderUnavailable = id != null && entry == null,
            effectiveModel = settings.model,
            modelOptions = options.models,
            reasoningEffort = settings.reasoningEffort,
            reasoningOptions = options.current?.efforts.orEmpty(),
            pendingResponses = staged,
            autoBindFirstResponses = settings.autoBindFirstResponses,
            modelLabels = options.labels,
            configuredModelIds = options.configuredModelIds,
            catalogDiagnostic = if (entry != null && options.models.isEmpty()) entry.emptyModelOptionsMessage() else null,
            configuredModelHint = if (entry != null && displayedModel != null && displayedModel in options.configuredModelIds) {
                entry.provider.protocol.configuredModelHint()
            } else null,
        )
    }

    override fun setProviderId(providerId: String?) {
        if (!active) return
        val id = providerId?.trim()?.takeIf(String::isNotEmpty)
        val current = dependencies.settings.value
        write {
            if (id == null) {
                save(current, current.copy(providerId = null, autoBindFirstResponses = false))
            } else if (id == current.providerId) {
                if (pending != null) {
                    pending = null
                    mutable.value = project()
                }
            } else {
                choose(current, id)
            }
        }
    }

    override fun setModel(model: OpenAiModelId) = edit(model = model)

    override fun setReasoningEffort(reasoningEffort: ReasoningEffort) = edit(effort = reasoningEffort)

    private fun edit(model: OpenAiModelId? = null, effort: ReasoningEffort? = null) {
        if (!active) return
        val current = dependencies.settings.value
        val prior = mutable.value.pendingResponses
        val staged = project().pendingResponses
        if (prior != staged) {
            mutable.value = project()
            return
        }
        val id = staged?.providerId ?: current.providerId ?: return
        val targetModel = model ?: if (staged != null) staged.model else current.model
        if (targetModel == null) return
        write { choose(current, id, targetModel, effort) }
    }

    private fun choose(current: SessionTitleSettings, id: String, model: OpenAiModelId? = null, effort: ReasoningEffort? = null) {
        val target = dependencies.providerCatalogs.value.llmCatalogs().firstOrNull {
            it.provider.id == id && it.provider.protocol.responsesProtocol != null
        } ?: return
        val old = AgentProviderSelection.Responses(current.providerId, current.model, current.reasoningEffort)
        val choice = target.chooseResponses(old, model, effort, forTitle = true)
        if (choice != null) {
            save(
                current,
                SessionTitleSettings(
                    providerId = id,
                    model = choice.model,
                    reasoningEffort = choice.reasoningEffort,
                    autoBindFirstResponses = false,
                ),
            )
            return
        }
        if (model == null) {
            require(effort == null) { "Choose a title model first." }
            pending = current to PendingResponsesChoice(providerId = id, model = null)
            mutable.value = project()
            return
        }
        val efforts = target.availableReasoningEfforts(model)
        require(efforts.isNotEmpty()) {
            "Model ${model.value} is not eligible for this protocol or has no supported reasoning options. Choose another model or provider."
        }
        require(effort == null) { "Choose a supported title reasoning effort." }
        pending = current to PendingResponsesChoice(providerId = id, model = model)
        mutable.value = project()
    }

    private fun save(current: SessionTitleSettings, requested: SessionTitleSettings) {
        if (current != requested) dependencies.setSettings(current, requested)
        if (pending != null) {
            pending = null
            mutable.value = project()
        }
    }

    private fun write(action: () -> Unit) {
        try {
            action()
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Throwable) {
            dependencies.reportFailure(failure)
        }
    }

    override fun cancelPending() {
        if (!active || pending == null) return
        pending = null
        mutable.value = project()
    }

    override fun dismissFailure() {
        if (active) dependencies.dismissFailure()
    }

    override fun close() {
        if (mutable.value.closed) return
        pending = null
        mutable.value = mutable.value.copy(closed = true, pendingResponses = null)
        owner.cancel()
    }
}
