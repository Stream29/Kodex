package io.github.stream29.kodex.cli.rpc

import io.github.stream29.kodex.app.settings.contract.supportsSessionLimit
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.KodexAgentSettings
import io.github.stream29.kodex.agentturn.contract.ExecutionConfigurationIntent
import io.github.stream29.kodex.app.agent.contract.AgentCoreSyncState
import io.github.stream29.kodex.app.agent.contract.AgentLifecycleState
import io.github.stream29.kodex.app.session.contract.AgentTabRole
import io.github.stream29.kodex.app.sessioncatalog.contract.role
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
    private fun version() = binding.publishedCore.value?.let { it.head.revertClock to it.core.settingsCommitIndex }
    private var publishedVersion = version()
    private val mutable = MutableStateFlow<SessionSettingsDataState>(
        if (isCurrent()) {
            SessionSettingsDataState.Available(snapshot(0, binding.settings.value, sessionNameFlow.value, binding.coreSync.value))
        } else {
            SessionSettingsDataState.Expired
        },
    )
    override val state: StateFlow<SessionSettingsDataState> = mutable.asStateFlow()

    init {
        if (mutable.value is SessionSettingsDataState.Available) {
            CoroutineScope(scope.coroutineContext + owner).launch {
                try {
                    combine(binding.publishedCore, sessionNameFlow, binding.coreSync, currentChanges) { published, name, sync, current ->
                        if (current && isCurrent() && published != null) {
                            snapshot(0, published.core.settings, name, sync) to (published.head.revertClock to published.core.settingsCommitIndex)
                        } else null
                    }.collect { next ->
                        if (!isCurrent()) {
                            expire()
                        } else if (next != null) {
                            val (snapshot, version) = next
                            val previous = (mutable.value as? SessionSettingsDataState.Available)?.snapshot ?: return@collect
                            val unchanged = version == publishedVersion && snapshot.revisionKey() == previous.revisionKey()
                            publishedVersion = version
                            mutable.value = SessionSettingsDataState.Available(snapshot.copy(revision = if (unchanged) previous.revision else previous.revision + 1))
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

    private fun snapshot(revision: Long, settings: KodexAgentSettings, name: String, sync: AgentCoreSyncState) =
        SessionSettingsSnapshot(
            revision, name, settings, editable = sync == AgentCoreSyncState.Ready, canRenameSession = canRenameSession,
        )

    private fun checkOwner() {
        owner.ensureActive()
        binding.ensureActive()
        check(isCurrent()) { "The settings target expired." }
    }

    override suspend fun tryUpdateSettings(expectedRevision: Long, settings: KodexAgentSettings): Boolean = lock.withLock {
        if (!isCurrent() || binding.coreSync.value != AgentCoreSyncState.Ready) return false
        val expected = (state.value as? SessionSettingsDataState.Available)?.snapshot ?: return false
        val baseline = publishedVersion ?: return false
        fun writable(): Boolean = expected.revision == expectedRevision && expected.editable &&
            (state.value as? SessionSettingsDataState.Available)?.snapshot?.revision == expectedRevision &&
            baseline == version() && baseline.first == binding.head.value.revertClock &&
            binding.coreSync.value == AgentCoreSyncState.Ready && sessionNameFlow.value == expected.sessionName &&
            binding.settings.value.runner.supportsSessionLimit() &&
            binding.settings.value.runner.providerConfig == expected.settings.runner.providerConfig
        if (!writable()) return false
        checkOwner()
        when (val result = binding.applyExecutionIntent(
            ExecutionConfigurationIntent.AutoCompactionTokenLimit(settings.autoCompactionTokenLimit),
            resume = false,
            expectedEpoch = baseline.first.value,
            checkOwner = {
                checkOwner()
                check(writable()) { "Session settings changed. Review the current limit." }
            },
        )) {
            is ReconfigureAgentExecutionResult.Updated -> true
            is ReconfigureAgentExecutionResult.Rejected -> {
                if (result.reason == ReconfigureAgentExecutionRejection.BaselineMismatch) false
                else error(result.message ?: "Could not update auto-compaction token limit (${result.reason}).")
            }
        }
    }

    override suspend fun tryRenameSession(expectedRevision: Long, sessionName: String): Boolean = lock.withLock {
        val performRename = renameAgent ?: return false
        if (!isCurrent()) return false
        val trimmed = sessionName.trim()
        require(trimmed.isNotBlank())
        val expected = (state.value as? SessionSettingsDataState.Available)?.snapshot ?: return false
        if (expected.revision != expectedRevision) return false
        checkOwner()
        binding.renameAgent { performRename(trimmed) }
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
    listOf(sessionName, editable, settings.cwd, settings.runner.providerConfig, settings.autoCompactionTokenLimit)
