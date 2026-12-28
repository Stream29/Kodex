package io.github.stream29.kodex.cli.rpc

import io.github.stream29.kodex.frontend.component.agent.contract.AgentLifecycleState
import io.github.stream29.kodex.app.session.contract.AgentTabRole
import io.github.stream29.kodex.app.sessioncatalog.contract.role
import io.github.stream29.kodex.app.settings.contract.SessionSettingsDataSource
import io.github.stream29.kodex.app.settings.contract.SessionSettingsDataState
import io.github.stream29.kodex.app.settings.contract.SessionSettingsSnapshot
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

internal class RpcSessionSettingsSource private constructor(
    private val binding: RpcSessionBinding,
    scope: CoroutineScope,
    currentChanges: Flow<Boolean>,
    private val isCurrent: () -> Boolean,
    private val renameAgent: (suspend (String) -> Unit)?,
    private val sessionNameFlow: StateFlow<String>,
) : SessionSettingsDataSource {
    private val canRenameSession: Boolean get() = renameAgent != null

    constructor(view: RpcAgentTab, scope: CoroutineScope) : this(view, view.current(), scope, { true })

    internal constructor(
        view: RpcAgentTab, binding: RpcSessionBinding, scope: CoroutineScope, isPageCurrent: () -> Boolean,
    ) : this(
        binding, scope, view.binding.map { it === binding },
        { view.isOpenBinding(binding) && view.summary?.role == AgentTabRole.Root && isPageCurrent() },
        if (view.summary?.role == AgentTabRole.Root) view::renameAgent else null,
        binding.summaryName,
    )

    internal constructor(
        agent: RpcAgentViewModel, scope: CoroutineScope, isPageCurrent: () -> Boolean,
    ) : this(
        agent.binding, scope, agent.lifecycle.map { it == AgentLifecycleState.Open },
        { agent.lifecycle.value == AgentLifecycleState.Open && isPageCurrent() },
        null,
        agent.binding.summaryName,
    )

    private val owner = Job(scope.coroutineContext[Job])
    private val lock = Mutex()
    private val mutable = MutableStateFlow<SessionSettingsDataState>(
        if (isCurrent()) {
            SessionSettingsDataState.Available(snapshot(0, sessionNameFlow.value))
        } else {
            SessionSettingsDataState.Expired
        },
    )
    override val state: StateFlow<SessionSettingsDataState> = mutable.asStateFlow()

    init {
        if (mutable.value is SessionSettingsDataState.Available) {
            CoroutineScope(scope.coroutineContext + owner).launch {
                try {
                    combine(sessionNameFlow, currentChanges) { name, current ->
                        name to current
                    }.collect { (name, current) ->
                        if (!current || !isCurrent()) {
                            expire()
                        } else {
                            val previous = (mutable.value as? SessionSettingsDataState.Available)?.snapshot ?: return@collect
                            val next = snapshot(previous.revision, name)
                            if (next.revisionKey() != previous.revisionKey()) {
                                mutable.value = SessionSettingsDataState.Available(next.copy(revision = previous.revision + 1))
                            }
                        }
                    }
                } finally {
                    if (mutable.value !is SessionSettingsDataState.Expired) {
                        mutable.value = SessionSettingsDataState.Unavailable
                    }
                }
            }
        } else {
            owner.cancel()
        }
    }

    private fun expire() {
        mutable.value = SessionSettingsDataState.Expired
        owner.cancel()
    }

    private fun snapshot(revision: Long, name: String) =
        SessionSettingsSnapshot(revision, name, canRenameSession = canRenameSession)

    private fun checkOwner() {
        owner.ensureActive()
        binding.ensureActive()
        check(isCurrent()) { "The settings target expired." }
    }

    override suspend fun tryRenameSession(expectedRevision: Long, sessionName: String): Boolean = lock.withLock {
        val performRename = renameAgent ?: return false
        if (!isCurrent()) return false
        require(sessionName.isNotBlank())
        val expected = (state.value as? SessionSettingsDataState.Available)?.snapshot ?: return false
        if (expected.revision != expectedRevision) return false
        checkOwner()
        binding.renameAgent { performRename(sessionName) }
        true
    }

    override fun close() {
        if (mutable.value !is SessionSettingsDataState.Expired) {
            mutable.value = SessionSettingsDataState.Unavailable
        }
        owner.cancel()
    }
}

private fun SessionSettingsSnapshot.revisionKey(): List<Any?> =
    listOf(sessionName, canRenameSession)
