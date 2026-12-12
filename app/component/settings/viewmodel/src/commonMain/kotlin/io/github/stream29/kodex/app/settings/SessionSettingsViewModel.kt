package io.github.stream29.kodex.app.settings

import io.github.oshai.kotlinlogging.KotlinLogging
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentRunnerSettings
import io.github.stream29.kodex.app.sessionrename.contract.SessionRenameDependencies
import io.github.stream29.kodex.app.sessionrename.createSessionRenameViewModel
import io.github.stream29.kodex.app.settings.contract.*
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow

public actual fun createSessionSettingsViewModel(
    dependencies: SessionSettingsDependencies,
    ownerScope: CoroutineScope,
): SessionSettingsViewModel = SessionSettingsViewModelImpl(dependencies, ownerScope)

private class SessionSettingsViewModelImpl(
    private val dependencies: SessionSettingsDependencies,
    ownerScope: CoroutineScope,
) : SessionSettingsViewModel {
    private val source = dependencies.source
    private val owner = SupervisorJob(ownerScope.coroutineContext[Job])
    private val scope = CoroutineScope(ownerScope.coroutineContext + owner)
    private var closed = false
    private val active get() = !closed && owner.isActive
    private class Command(val cwd: String, val execute: suspend () -> Unit)
    private val commands = Channel<Command>(Channel.UNLIMITED)
    private val mutableState = MutableStateFlow(source.state.value)
    private val mutableRename = MutableStateFlow<SessionSettingsRename?>(null)
    override val state = mutableState.asStateFlow()
    override val rename = mutableRename.asStateFlow()

    init {
        scope.launch { source.state.collect { if (active) mutableState.value = it } }
        scope.launch {
            try {
                for (command in commands) {
                    try {
                        command.execute()
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (failure: Throwable) {
                        ensureActive()
                        if (active) {
                            dependencies.reportUnhandledError?.invoke(failure, command.cwd)
                                ?: logger.error(failure) { "Failed to persist a Settings update." }
                        }
                    }
                }
            } finally {
                close()
            }
        }
        owner.invokeOnCompletion { close() }
    }

    private fun currentExpected(revision: Long): SessionSettingsSnapshot? =
        (source.state.value as? SessionSettingsDataState.Available)?.snapshot
            ?.takeIf { active && it.revision == revision }

    override fun updateAutoCompactionTokenLimit(expectedRevision: Long, limit: Long?) {
        if (limit != null && limit <= 0L) return
        val snapshot = currentExpected(expectedRevision) ?: return
        if (!snapshot.editable || snapshot.settings.runner !is AgentRunnerSettings.Responses ||
            snapshot.settings.autoCompactionTokenLimit == limit
        ) return
        commands.trySend(Command(snapshot.settings.cwd.path) {
            check(source.tryUpdateSettings(expectedRevision, snapshot.settings.copy(autoCompactionTokenLimit = limit))) {
                "The session settings changed before the auto-compaction limit could be saved. Review the current limit and try again."
            }
        })
    }

    override fun requestRename(expectedRevision: Long) {
        val snapshot = currentExpected(expectedRevision) ?: return
        if (!snapshot.canRenameSession) return
        lateinit var handle: SessionSettingsRename
        handle = SessionSettingsRename(
            createSessionRenameViewModel(snapshot.sessionName, SessionRenameDependencies { name ->
                check(active && mutableRename.value === handle) { "This rename dialog is no longer active." }
                val current = (source.state.value as? SessionSettingsDataState.Available)?.snapshot
                check(current != null && current.canRenameSession) { "The session is no longer available for rename." }
                check(source.tryRenameSession(current.revision, name)) {
                    "The session changed before its name could be saved. Try again."
                }
            }),
        )
        hidePage()
        mutableRename.value = handle
    }

    override fun dismissRename(expected: SessionSettingsRename): Boolean {
        if (!mutableRename.compareAndSet(expected, null)) return false
        expected.viewModel.close()
        return true
    }

    override fun hidePage() {
        mutableRename.value?.let(::dismissRename)
    }

    override fun close() {
        if (closed) return
        closed = true
        hidePage()
        commands.cancel()
        owner.cancel()
        source.close()
        mutableState.value = SessionSettingsDataState.Unavailable
    }
}

private val logger by lazy { KotlinLogging.logger {} }
