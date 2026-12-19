@file:Suppress("EXPECT_ACTUAL_CLASSIFIERS_ARE_IN_BETA_WARNING")

package io.github.stream29.kodex.cli.rpc

import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentRunnerSettings
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.KodexAgentSettings
import io.github.stream29.kodex.agentturn.contract.ExecutionConfigurationIntent
import io.github.stream29.kodex.app.agent.contract.AgentCoreSyncState
import io.github.stream29.kodex.app.agent.contract.AgentLifecycleState
import io.github.stream29.kodex.app.session.contract.AgentTabRole
import io.github.stream29.kodex.app.settings.contract.SessionSettingsDataSource
import io.github.stream29.kodex.app.settings.contract.SessionSettingsDataState
import io.github.stream29.kodex.app.settings.contract.SessionSettingsSnapshot
import io.github.stream29.kodex.rpc.models.ReconfigureAgentExecutionRejection
import io.github.stream29.kodex.rpc.models.ReconfigureAgentExecutionResult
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

public actual class RpcSessionSettingsSource private constructor(
    private val binding: RpcSessionBinding,
    scope: CoroutineScope,
    currentChanges: Flow<Boolean>,
    private val isCurrent: () -> Boolean,
    private val canRenameSession: Boolean,
    sessionNameFlow: StateFlow<String>,
) : SessionSettingsDataSource {
    public actual constructor(view: RpcAgentTab, scope: CoroutineScope) : this(view, view.current(), scope, { true })

    internal constructor(
        view: RpcAgentTab, binding: RpcSessionBinding, scope: CoroutineScope, isPageCurrent: () -> Boolean,
    ) : this(
        binding, scope, view.binding.map { it === binding },
        { view.isOpenBinding(binding) && view.role.value == AgentTabRole.Root && isPageCurrent() },
        view.role.value == AgentTabRole.Root, view.name,
    )

    internal constructor(
        agent: RpcAgentViewModel, scope: CoroutineScope, isPageCurrent: () -> Boolean, canRenameSession: Boolean,
        sessionNameFlow: StateFlow<String>? = null,
    ) : this(
        agent.binding, scope, agent.lifecycle.map { it == AgentLifecycleState.Open },
        { agent.lifecycle.value == AgentLifecycleState.Open && isPageCurrent() },
        canRenameSession,
        sessionNameFlow ?: agent.binding.settings.projectState { it.name.ifBlank { "Agent #${agent.binding.agentId}" } },
    )

    private val owner = Job(scope.coroutineContext[Job])
    private val lock = Mutex()
    private val mutable = MutableStateFlow<SessionSettingsDataState>(
        SessionSettingsDataState.Available(snapshot(0, binding.settings.value, sessionNameFlow.value, binding.coreSync.value)),
    )
    actual override val state: StateFlow<SessionSettingsDataState> = mutable.asStateFlow()

    init {
        CoroutineScope(scope.coroutineContext + owner).launch {
            try {
                combine(binding.settings, sessionNameFlow, binding.coreSync, currentChanges) { settings, name, sync, current ->
                    if (current && isCurrent()) snapshot(0, settings, name, sync) else null
                }.collect { next ->
                    if (next == null) {
                        close()
                    } else {
                        val previous = (mutable.value as? SessionSettingsDataState.Available)?.snapshot ?: return@collect
                        val revision = if (next.revisionKey() == previous.revisionKey()) previous.revision else previous.revision + 1
                        mutable.value = SessionSettingsDataState.Available(next.copy(revision = revision))
                    }
                }
            } finally {
                mutable.value = SessionSettingsDataState.Unavailable
            }
        }
    }

    private fun snapshot(revision: Long, settings: KodexAgentSettings, name: String, sync: AgentCoreSyncState) =
        SessionSettingsSnapshot(
            revision, name, settings, editable = sync == AgentCoreSyncState.Ready, canRenameSession = canRenameSession,
        )

    private fun checkOwner() {
        owner.ensureActive()
        binding.ensureActive()
        check(isCurrent()) { "The settings target expired." }
    }

    actual override suspend fun tryUpdateSettings(expectedRevision: Long, settings: KodexAgentSettings): Boolean = lock.withLock {
        if (!isCurrent() || binding.coreSync.value != AgentCoreSyncState.Ready) return false
        val expected = (state.value as? SessionSettingsDataState.Available)?.snapshot ?: return false
        if (expected.revision != expectedRevision || !expected.editable || binding.settings.value.runner !is AgentRunnerSettings.Responses) return false
        checkOwner()
        when (val result = binding.applyExecutionIntent(
            ExecutionConfigurationIntent.AutoCompactionTokenLimit(settings.autoCompactionTokenLimit),
            resume = false,
            checkOwner = ::checkOwner,
        )) {
            is ReconfigureAgentExecutionResult.Updated -> true
            is ReconfigureAgentExecutionResult.Rejected -> {
                if (result.reason == ReconfigureAgentExecutionRejection.BaselineMismatch) false
                else error(result.message ?: "Could not update auto-compaction token limit (${result.reason}).")
            }
        }
    }

    actual override suspend fun tryRenameSession(expectedRevision: Long, sessionName: String): Boolean = lock.withLock {
        if (!canRenameSession || !isCurrent()) return false
        val trimmed = sessionName.trim()
        require(trimmed.isNotBlank())
        val expected = (state.value as? SessionSettingsDataState.Available)?.snapshot ?: return false
        if (expected.revision != expectedRevision) return false
        checkOwner()
        binding.renameAgent(trimmed)
        true
    }

    actual override fun close() {
        mutable.value = SessionSettingsDataState.Unavailable
        owner.cancel()
    }
}

private fun SessionSettingsSnapshot.revisionKey(): List<Any?> =
    listOf(sessionName, editable, settings.cwd, settings.runner.providerConfig, settings.autoCompactionTokenLimit)
