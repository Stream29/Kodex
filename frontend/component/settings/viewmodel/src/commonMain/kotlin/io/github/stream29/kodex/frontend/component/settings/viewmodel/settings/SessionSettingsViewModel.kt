package io.github.stream29.kodex.frontend.component.settings.viewmodel.settings

import io.github.oshai.kotlinlogging.KotlinLogging
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentProviderConfig
import io.github.stream29.kodex.app.sessionrename.contract.SessionRenameDependencies
import io.github.stream29.kodex.app.settings.contract.*
import io.github.stream29.kodex.app.settings.contract.SessionSettingsDataState.Available
import io.github.stream29.kodex.frontend.component.settings.viewmodel.sessionrename.createSessionRenameViewModel
import io.github.stream29.kodex.openai.ModelCatalogSource
import io.github.stream29.kodex.openai.projectEffectiveModel
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.update

public actual fun createSessionSettingsViewModel(
    dependencies: SessionSettingsDependencies,
    ownerScope: CoroutineScope,
): SessionSettingsViewModel = SessionSettingsViewModelImpl(dependencies, ownerScope)

private fun SessionSettingsDataState.withBudget(catalogs: List<ProviderCatalogEntry>): SessionSettingsDataState =
    if (this is Available) copy(compaction = snapshot.compaction(catalogs)) else this

private fun SessionSettingsSnapshot.compaction(catalogs: List<ProviderCatalogEntry>): SessionCompaction? {
    val config = settings.runner.providerConfig
    val (entry, model) = when (config) {
        is AgentProviderConfig.Responses -> catalogs.responsesProviderFor(config.providerId) to config.model
        is AgentProviderConfig.Gemini -> catalogs.llmProviderFor(config.providerId)
            ?.takeIf { it.provider.protocol == ProviderProtocol.GeminiInteractions } to config.model
        is AgentProviderConfig.Acp -> return null
    }
    if (entry == null || !entry.isLlmCatalogConnected) return SessionCompaction.Ineligible
    val base = entry.exactCatalogRow(model)?.model
    if (base == null) {
        return if (entry.catalogStatus.source == ModelCatalogSource.Remote) SessionCompaction.Ineligible
        else SessionCompaction.CatalogNotReady
    }
    val eligible = when (config) {
        is AgentProviderConfig.Responses -> entry.chooseResponses(
            model = model, reasoningEffort = config.reasoningEffort, serviceTier = config.serviceTier,
        ) != null
        is AgentProviderConfig.Gemini -> entry.chooseGemini(model, config.reasoningEffort) != null
        is AgentProviderConfig.Acp -> return null
    }
    if (!eligible) return SessionCompaction.Ineligible
    val projection = projectEffectiveModel(base, entry.provider.modelOverrides, settings.autoCompactionTokenLimit)
    return SessionCompaction.Ready(
        projection.defaultCompaction, projection.currentCompaction,
        automaticCompactionDisabled = config is AgentProviderConfig.Responses &&
            entry.provider.compactionStrategy == ProviderCompactionStrategy.Disabled,
    )
}

private fun Available.feedbackAfter(previous: Available?): SessionLimitUpdateState {
    if (previous == null || !snapshot.editable || !snapshot.settings.runner.supportsSessionLimit() ||
        snapshot.settings.runner.providerConfig != previous.snapshot.settings.runner.providerConfig
    ) return SessionLimitUpdateState.Idle
    if (previous.snapshot.revision == snapshot.revision) return previous.limitUpdate
    val saving = previous.limitUpdate as? SessionLimitUpdateState.Saving ?: return SessionLimitUpdateState.Idle
    // A conflated revision may have skipped a different binding or a non-editable snapshot.
    if (snapshot.revision != previous.snapshot.revision + 1) return SessionLimitUpdateState.Idle
    return if (snapshot.settings.autoCompactionTokenLimit == saving.requestedLimit) {
        SessionLimitUpdateState.Applied(saving.requestedLimit)
    } else SessionLimitUpdateState.Idle
}

private class SessionSettingsViewModelImpl(
    dependencies: SessionSettingsDependencies,
    ownerScope: CoroutineScope,
) : SessionSettingsViewModel {
    private val source = dependencies.source
    private val owner = SupervisorJob(ownerScope.coroutineContext[Job])
    private val scope = CoroutineScope(ownerScope.coroutineContext + owner)
    private var closed = false
    private val active get() = !closed && owner.isActive
    private class LimitUpdate(
        val snapshot: SessionSettingsSnapshot,
        val saving: SessionLimitUpdateState.Saving,
    )
    private val limitUpdates = Channel<LimitUpdate>(Channel.CONFLATED)
    private val mutableState = MutableStateFlow(source.state.value.withBudget(dependencies.providerCatalogs.value))
    private val mutableRename = MutableStateFlow<SessionSettingsRename?>(null)
    override val state = mutableState.asStateFlow()
    override val rename = mutableRename.asStateFlow()

    init {
        scope.launch {
            combine(source.state, dependencies.providerCatalogs) { data, catalogs -> data.withBudget(catalogs) }
                .collect { next ->
                    mutableState.update { previous ->
                        if (!active) return@collect
                        if (next is Available) {
                            next.copy(limitUpdate = next.feedbackAfter(previous as? Available))
                        } else next
                    }
                    if ((next as? Available)?.snapshot?.canRenameSession != true) {
                        mutableRename.value?.let(::dismissRename)
                    }
                }
        }
        scope.launch {
            try {
                for (update in limitUpdates) {
                    val snapshot = update.snapshot
                    if (!update.isCurrent()) continue
                    try {
                        val settings = snapshot.settings.copy(autoCompactionTokenLimit = update.saving.requestedLimit)
                        check(source.tryUpdateSettings(snapshot.revision, settings)) {
                            "The session settings changed before the auto-compaction limit could be saved. Review the current limit and try again."
                        }
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (failure: Throwable) {
                        ensureActive()
                        if (active) {
                            val diagnostic = failure.settingsDiagnostic("Auto-compaction limit")
                            logger.error(failure) { diagnostic }
                            mutableState.update { current ->
                                if (current is Available && update.isCurrent(current)) {
                                    current.copy(limitUpdate = SessionLimitUpdateState.Failed(diagnostic))
                                } else current
                            }
                        }
                    }
                }
            } finally {
                close()
            }
        }
        owner.invokeOnCompletion { close() }
    }

    private fun LimitUpdate.isCurrent(editor: SessionSettingsDataState = state.value): Boolean {
        if ((editor as? Available)?.limitUpdate !== saving) return false
        val current = currentExpected(snapshot.revision) ?: return false
        return current.editable && current.settings.runner.supportsSessionLimit() &&
            current.settings.runner.providerConfig == snapshot.settings.runner.providerConfig
    }

    private fun currentExpected(revision: Long): SessionSettingsSnapshot? =
        (source.state.value as? Available)?.snapshot
            ?.takeIf { active && it.revision == revision }

    override fun updateAutoCompactionTokenLimit(expectedRevision: Long, limit: Long?) {
        if (limit != null && limit <= 0L) return
        val snapshot = currentExpected(expectedRevision) ?: return
        if (!snapshot.editable || !snapshot.settings.runner.supportsSessionLimit()) return
        if (snapshot.settings.autoCompactionTokenLimit == limit) return
        val saving = SessionLimitUpdateState.Saving(limit)
        mutableState.update { current ->
            if (current !is Available || current.limitUpdate is SessionLimitUpdateState.Saving ||
                current.snapshot.revision != expectedRevision ||
                current.snapshot.settings.runner.providerConfig != snapshot.settings.runner.providerConfig
            ) return
            current.copy(limitUpdate = saving)
        }
        limitUpdates.trySend(LimitUpdate(snapshot, saving))
    }

    override fun requestRename(expectedRevision: Long) {
        val snapshot = currentExpected(expectedRevision) ?: return
        if (!snapshot.canRenameSession) return
        lateinit var handle: SessionSettingsRename
        handle = SessionSettingsRename(
            createSessionRenameViewModel(snapshot.sessionName, SessionRenameDependencies { name ->
                check(active && mutableRename.value === handle) { "This rename dialog is no longer active." }
                val current = (source.state.value as? Available)?.snapshot
                check(current != null && current.canRenameSession) { "The session is no longer available for rename." }
                check(source.tryRenameSession(current.revision, name)) {
                    "The session changed before its name could be saved. Try again."
                }
            }),
        )
        mutableRename.value?.let(::dismissRename)
        mutableRename.value = handle
    }

    override fun dismissRename(expected: SessionSettingsRename): Boolean {
        if (!mutableRename.compareAndSet(expected, null)) return false
        expected.viewModel.close()
        return true
    }

    override fun hidePage() {
        mutableState.update { if (it is Available) it.copy(limitUpdate = SessionLimitUpdateState.Idle) else it }
        mutableRename.value?.let(::dismissRename)
    }

    override fun close() {
        if (closed) return
        closed = true
        hidePage()
        limitUpdates.cancel()
        owner.cancel()
        source.close()
        mutableState.value = SessionSettingsDataState.Unavailable
    }
}

private val logger by lazy { KotlinLogging.logger {} }
