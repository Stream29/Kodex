package io.github.stream29.kodex.frontend.component.settings.viewmodel.settings

import io.github.oshai.kotlinlogging.KotlinLogging
import io.github.stream29.kodex.app.sessionrename.contract.SessionRenameDependencies
import io.github.stream29.kodex.frontend.component.settings.viewmodel.sessionrename.createSessionRenameViewModel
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
    private var latestLimitRequestId = 0L
    private var pageEpoch = 0L
    private class LimitUpdate(
        val requestId: Long,
        val pageEpoch: Long,
        val snapshot: SessionSettingsSnapshot,
        val limit: Long?,
    )
    private val limitUpdates = Channel<LimitUpdate>(Channel.CONFLATED)
    private val mutableState = MutableStateFlow(source.state.value)
    private val mutableRename = MutableStateFlow<SessionSettingsRename?>(null)
    private val mutableLimitUpdateState = MutableStateFlow<SessionLimitUpdateState>(SessionLimitUpdateState.Idle)
    override val state = mutableState.asStateFlow()
    override val rename = mutableRename.asStateFlow()
    override val limitUpdateState = mutableLimitUpdateState.asStateFlow()

    init {
        scope.launch {
            source.state.collect { next ->
                if (active) {
                    val previous = (mutableState.value as? SessionSettingsDataState.Available)?.snapshot
                    val current = (next as? SessionSettingsDataState.Available)?.snapshot
                    if (current?.revision != previous?.revision) {
                        val saving = mutableLimitUpdateState.value as? SessionLimitUpdateState.Saving
                        mutableLimitUpdateState.value = if (saving != null && current != null && current.editable &&
                            current.settings.runner.supportsSessionLimit() &&
                            current.settings.autoCompactionTokenLimit == saving.requestedLimit
                        ) SessionLimitUpdateState.Applied(saving.requestedLimit) else SessionLimitUpdateState.Idle
                    }
                    mutableState.value = next
                    val canRename = (next as? SessionSettingsDataState.Available)?.snapshot?.canRenameSession == true
                    if (!canRename) {
                        mutableRename.value?.let(::dismissRename)
                    }
                }
            }
        }
        scope.launch {
            try {
                for (update in limitUpdates) {
                    val snapshot = update.snapshot
                    if (!update.isCurrent()) continue
                    try {
                        check(source.tryUpdateSettings(snapshot.revision, snapshot.settings.copy(autoCompactionTokenLimit = update.limit))) {
                            "The session settings changed before the auto-compaction limit could be saved. Review the current limit and try again."
                        }
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (failure: Throwable) {
                        ensureActive()
                        if (active) {
                            val diagnostic = failure.settingsDiagnostic("Auto-compaction limit")
                            logger.error(failure) { diagnostic }
                            if (update.isCurrent()) {
                                mutableLimitUpdateState.value = SessionLimitUpdateState.Failed(diagnostic)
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

    private fun LimitUpdate.isCurrent(): Boolean {
        if (requestId != latestLimitRequestId || pageEpoch != this@SessionSettingsViewModelImpl.pageEpoch) return false
        val current = currentExpected(snapshot.revision) ?: return false
        return current.editable && current.settings.runner.supportsSessionLimit() &&
            current.settings.runner.providerConfig == snapshot.settings.runner.providerConfig
    }

    private fun currentExpected(revision: Long): SessionSettingsSnapshot? =
        (source.state.value as? SessionSettingsDataState.Available)?.snapshot
            ?.takeIf { active && it.revision == revision }

    override fun updateAutoCompactionTokenLimit(expectedRevision: Long, limit: Long?) {
        if (limit != null && limit <= 0L) return
        val snapshot = currentExpected(expectedRevision) ?: return
        if (!snapshot.editable || !snapshot.settings.runner.supportsSessionLimit()) return
        if (mutableLimitUpdateState.value is SessionLimitUpdateState.Saving) return
        if (snapshot.settings.autoCompactionTokenLimit == limit) return
        val requestId = ++latestLimitRequestId
        mutableLimitUpdateState.value = SessionLimitUpdateState.Saving(limit)
        limitUpdates.trySend(LimitUpdate(requestId, pageEpoch, snapshot, limit))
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
        mutableRename.value?.let(::dismissRename)
        mutableRename.value = handle
    }

    override fun dismissRename(expected: SessionSettingsRename): Boolean {
        if (!mutableRename.compareAndSet(expected, null)) return false
        expected.viewModel.close()
        return true
    }

    override fun hidePage() {
        pageEpoch++
        mutableLimitUpdateState.value = SessionLimitUpdateState.Idle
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
