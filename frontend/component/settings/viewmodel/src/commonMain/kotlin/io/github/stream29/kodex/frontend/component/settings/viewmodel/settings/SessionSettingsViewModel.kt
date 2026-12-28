package io.github.stream29.kodex.frontend.component.settings.viewmodel.settings

import io.github.stream29.kodex.app.sessionrename.contract.SessionRenameDependencies
import io.github.stream29.kodex.app.settings.contract.SessionSettingsDataState
import io.github.stream29.kodex.app.settings.contract.SessionSettingsDataState.Available
import io.github.stream29.kodex.app.settings.contract.SessionSettingsDependencies
import io.github.stream29.kodex.app.settings.contract.SessionSettingsRename
import io.github.stream29.kodex.app.settings.contract.SessionSettingsSnapshot
import io.github.stream29.kodex.app.settings.contract.SessionSettingsViewModel
import io.github.stream29.kodex.frontend.component.settings.viewmodel.sessionrename.createSessionRenameViewModel
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

public actual fun createSessionSettingsViewModel(
    dependencies: SessionSettingsDependencies,
    ownerScope: CoroutineScope,
): SessionSettingsViewModel = SessionSettingsViewModelImpl(dependencies, ownerScope)

private class SessionSettingsViewModelImpl(
    dependencies: SessionSettingsDependencies,
    ownerScope: CoroutineScope,
) : SessionSettingsViewModel {
    private val source = dependencies.source
    private val owner = SupervisorJob(ownerScope.coroutineContext[Job])
    private val scope = CoroutineScope(ownerScope.coroutineContext + owner)
    private var closed = false
    private val active get() = !closed && owner.isActive
    private val mutableState = MutableStateFlow(source.state.value)
    private val mutableRename = MutableStateFlow<SessionSettingsRename?>(null)
    override val state = mutableState.asStateFlow()
    override val rename = mutableRename.asStateFlow()

    init {
        scope.launch {
            source.state.collect { next ->
                if (!active) return@collect
                mutableState.value = next
                if ((next as? Available)?.snapshot?.canRenameSession != true) {
                    mutableRename.value?.let(::dismissRename)
                }
            }
        }
        owner.invokeOnCompletion { close() }
    }

    private fun currentExpected(revision: Long): SessionSettingsSnapshot? =
        (source.state.value as? Available)?.snapshot
            ?.takeIf { active && it.revision == revision }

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
        mutableRename.value?.let(::dismissRename)
    }

    override fun close() {
        if (closed) return
        closed = true
        hidePage()
        owner.cancel()
        source.close()
        mutableState.value = SessionSettingsDataState.Unavailable
    }
}
