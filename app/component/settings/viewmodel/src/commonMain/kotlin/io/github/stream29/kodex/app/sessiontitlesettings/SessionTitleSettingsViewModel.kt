package io.github.stream29.kodex.app.sessiontitlesettings

import kotlinx.coroutines.CancellationException
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentProviderSelection
import io.github.stream29.kodex.app.settings.contract.*
import io.github.stream29.kodex.app.settings.llmCatalogs
import io.github.stream29.kodex.app.settings.requireEffortChoice
import io.github.stream29.kodex.app.settings.selectableModels
import io.github.stream29.kodex.cli.settings.SessionTitleSettings
import io.github.stream29.kodex.openai.OpenAiModelId
import io.github.stream29.kodex.openai.ReasoningEffort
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
        val staged = pending?.takeIf { (baseline, choice) ->
            baseline == settings && entries.any { it.provider.id == choice.providerId && choice.model in it.selectableModels() }
        }?.second
        if (staged == null) pending = null
        val id = staged?.providerId ?: settings.providerId
        val entry = entries.firstOrNull { it.provider.id == id }
        return SessionTitleSettingsState(
            providerId = settings.providerId,
            providerOptions = entries.map { it.provider },
            selectedProviderUnavailable = id != null && entry == null,
            effectiveModel = settings.model,
            modelOptions = entry?.selectableModels().orEmpty(),
            reasoningEffort = settings.reasoningEffort,
            reasoningOptions = entry?.availableReasoningEfforts(staged?.model ?: settings.model).orEmpty(),
            pendingResponses = staged,
        )
    }

    override fun setProviderId(providerId: String?) {
        if (!active) return
        val id = providerId?.trim()?.takeIf(String::isNotEmpty)
        val current = dependencies.settings.value
        write {
            if (id == null) save(current, current.copy(providerId = null))
            else choose(current, id)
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
        write { choose(current, id, model ?: staged?.model ?: current.model, effort) }
    }

    private fun choose(current: SessionTitleSettings, id: String, model: OpenAiModelId? = null, effort: ReasoningEffort? = null) {
        val target = dependencies.providerCatalogs.value.llmCatalogs().firstOrNull {
            it.provider.id == id && it.provider.protocol.responsesProtocol != null
        } ?: return
        val old = AgentProviderSelection.Responses(current.providerId, current.model, current.reasoningEffort)
        val choice = target.chooseResponses(old, model, effort, forTitle = true)
        if (choice == null) {
            require(effort == null) { "Choose a supported title reasoning effort." }
            pending = current to target.requireEffortChoice(model)
            mutable.value = project()
            return
        }
        save(current, SessionTitleSettings(id, choice.model, choice.reasoningEffort))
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
