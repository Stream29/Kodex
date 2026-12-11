@file:Suppress("EXPECT_ACTUAL_CLASSIFIERS_ARE_IN_BETA_WARNING")

package io.github.stream29.kodex.cli.rpc

import io.github.stream29.kodex.acp.contract.AcpConfigOption
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentRunnerSettings
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.KodexAgentSettings
import io.github.stream29.kodex.agentturn.contract.ControlsSnapshot
import io.github.stream29.kodex.agentturn.contract.ExecutionConfigurationIntent
import io.github.stream29.kodex.agentturn.contract.TurnError
import io.github.stream29.kodex.app.agent.contract.AgentCoreSyncState
import io.github.stream29.kodex.app.agent.contract.AgentLifecycleState
import io.github.stream29.kodex.app.settings.contract.ExecutionUnavailableReason
import io.github.stream29.kodex.app.settings.contract.SessionSettingsDataSource
import io.github.stream29.kodex.app.settings.contract.SessionSettingsDataState
import io.github.stream29.kodex.app.settings.contract.SessionSettingsSnapshot
import io.github.stream29.kodex.rpc.models.TurnControlAccepted
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

@OptIn(ExperimentalCoroutinesApi::class)
public actual class RpcSessionSettingsSource private constructor(
    private val binding: RpcSessionBinding,
    scope: CoroutineScope,
    currentChanges: Flow<Boolean>,
    private val isCurrent: () -> Boolean,
    private val canRenameSession: Boolean,
    private val unavailableReasonFlow: Flow<ExecutionUnavailableReason?>,
    private val currentUnavailableReason: () -> ExecutionUnavailableReason?,
) : SessionSettingsDataSource {
    public actual constructor(view: RpcSessionView, scope: CoroutineScope) : this(view, view.current(), scope)

    private constructor(view: RpcSessionView, binding: RpcSessionBinding, scope: CoroutineScope) : this(
        binding = binding,
        scope = scope,
        currentChanges = view.binding.map { it === binding },
        isCurrent = { view.binding.value === binding },
        canRenameSession = true,
        unavailableReasonFlow = view.rootAgent.flatMapLatest { it?.executionUnavailable ?: flowOf(null) },
        currentUnavailableReason = { view.rootAgent.value?.executionUnavailable?.value },
    )

    internal constructor(
        agent: RpcAgentViewModel, scope: CoroutineScope, isPageCurrent: () -> Boolean, canRenameSession: Boolean,
    ) : this(
        binding = agent.binding,
        scope = scope,
        currentChanges = agent.lifecycle.map { it == AgentLifecycleState.Open },
        isCurrent = { agent.lifecycle.value == AgentLifecycleState.Open && isPageCurrent() },
        canRenameSession = canRenameSession,
        unavailableReasonFlow = agent.executionUnavailable,
        currentUnavailableReason = { agent.executionUnavailable.value },
    )

    private val owner = Job(scope.coroutineContext[Job])
    private val local = CoroutineScope(scope.coroutineContext + owner)
    private val lock = Mutex()
    private val mutable = MutableStateFlow<SessionSettingsDataState>(
        available(
            0, binding.settings.value, binding.acpConfigOptions.value, currentUnavailableReason(),
            binding.executionConfigurationQueued.value,
        ),
    )
    private val mutableControls = MutableStateFlow(
        binding.controls.value.takeIf { binding.coreSync.value == AgentCoreSyncState.Ready && isCurrent() },
    )
    actual override val state: StateFlow<SessionSettingsDataState> = mutable.asStateFlow()
    actual override val controlsSnapshot: StateFlow<ControlsSnapshot?> = mutableControls.asStateFlow()
    actual override val turnErrors: Flow<TurnError> = binding.turnErrors

    init {
        local.launch {
            try {
                combine(binding.coreSync, binding.controls, currentChanges) { sync, controls, current ->
                    controls.takeIf { sync == AgentCoreSyncState.Ready && current && isCurrent() }
                }.collect { mutableControls.value = it }
            } finally {
                mutableControls.value = null
            }
        }
        local.launch {
            try {
                combine(
                    binding.settings,
                    currentChanges,
                    binding.acpConfigOptions,
                    binding.executionConfigurationQueued,
                    unavailableReasonFlow,
                ) { settings, current, liveOptions, executionQueued, unavailable ->
                    Quint(settings, current, liveOptions, unavailable, executionQueued)
                }.collect { (settings, current, liveOptions, unavailable, executionQueued) ->
                    if (!current || !isCurrent()) {
                        mutable.value = SessionSettingsDataState.Unavailable
                        owner.cancel()
                    } else {
                        val previous = mutable.value as? SessionSettingsDataState.Available ?: return@collect
                        val candidate = available(previous.snapshot.revision, settings, liveOptions, unavailable, executionQueued)
                        if (candidate.snapshot.revisionKey() != previous.snapshot.revisionKey()) {
                            mutable.value = candidate.copy(
                                snapshot = candidate.snapshot.copy(
                                    revision = previous.snapshot.revision + 1,
                                ),
                            )
                        } else if (candidate != previous) {
                            mutable.value = candidate
                        }
                    }
                }
            } finally {
                mutable.value = SessionSettingsDataState.Unavailable
            }
        }
    }

    private fun available(
        revision: Long,
        value: KodexAgentSettings,
        liveAcpOptions: List<AcpConfigOption>,
        unavailableReason: ExecutionUnavailableReason?,
        executionQueued: Boolean,
    ): SessionSettingsDataState.Available {
        return SessionSettingsDataState.Available(
            SessionSettingsSnapshot(
                revision = revision,
                sessionName = value.name.ifBlank { "Agent #${binding.agentId}" },
                settings = value,
                editable = true,
                canRenameSession = canRenameSession,
                unavailableReason = unavailableReason,
                liveAcpConfigOptions = if (value.runner is AgentRunnerSettings.Acp) liveAcpOptions else emptyList(),
                executionConfigurationQueued = executionQueued,
            ),
        )
    }

    private fun checkOwner() {
        owner.ensureActive()
        binding.ensureActive()
        check(isCurrent()) { "The settings target expired." }
    }

    actual override suspend fun tryUpdateSettings(
        expectedRevision: Long,
        settings: KodexAgentSettings,
    ): Boolean = lock.withLock {
        if (!isCurrent()) return false
        val expected = (state.value as? SessionSettingsDataState.Available)?.snapshot ?: return false
        if (expected.revision != expectedRevision) return false
        val original = expected.settings
        fun select(value: KodexAgentSettings): List<Any?> = buildList {
            if (original.autoCompactionTokenLimit != settings.autoCompactionTokenLimit) {
                add(value.autoCompactionTokenLimit)
            }
            if (original.requestUserInputMode != settings.requestUserInputMode) {
                add(value.requestUserInputMode)
            }
        }
        binding.settings.editField(
            select(original),
            ::select,
            { current ->
                current.copy(
                    autoCompactionTokenLimit = if (original.autoCompactionTokenLimit != settings.autoCompactionTokenLimit) {
                        settings.autoCompactionTokenLimit
                    } else {
                        current.autoCompactionTokenLimit
                    },
                    requestUserInputMode = if (original.requestUserInputMode != settings.requestUserInputMode) {
                        settings.requestUserInputMode
                    } else {
                        current.requestUserInputMode
                    },
                )
            },
            ::checkOwner,
        )
    }

    actual override suspend fun submitExecutionConfiguration(
        expectedRevision: Long,
        commandId: String,
        intent: ExecutionConfigurationIntent,
    ): TurnControlAccepted? = lock.withLock {
        if (!isCurrent()) return null
        val expected = (state.value as? SessionSettingsDataState.Available)?.snapshot ?: return null
        if (expected.revision != expectedRevision || !expected.editable) return null
        if (intent is ExecutionConfigurationIntent.Patch.AcpOption && expected.settings.runner !is AgentRunnerSettings.Acp) {
            return null
        }
        checkOwner()
        binding.admitExecutionConfiguration(commandId, intent)
    }

    actual override suspend fun tryRenameSession(expectedRevision: Long, sessionName: String): Boolean = lock.withLock {
        if (!canRenameSession || !isCurrent()) return false
        val trimmed = sessionName.trim()
        require(trimmed.isNotBlank())
        val expected = (state.value as? SessionSettingsDataState.Available)?.snapshot ?: return false
        if (expected.revision != expectedRevision) return false
        checkOwner()
        binding.renameSession(trimmed)
        true
    }

    actual override fun close() {
        mutable.value = SessionSettingsDataState.Unavailable
        mutableControls.value = null
        owner.cancel()
    }
}

private data class Quint<A, B, C, D, E>(val a: A, val b: B, val c: C, val d: D, val e: E)

private fun SessionSettingsSnapshot.revisionKey(): List<Any?> = listOf(
    sessionName,
    editable,
    canRenameSession,
    unavailableReason,
    liveAcpConfigOptions,
    settings.cwd,
    settings.runner.providerConfig,
    (settings.runner as? AgentRunnerSettings.Acp)?.lastKnownConfigOptions,
    settings.autoCompactionTokenLimit,
    settings.requestUserInputMode,
)
