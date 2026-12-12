package io.github.stream29.kodex.cli.rpc

import io.github.stream29.kodex.app.agent.contract.AgentCoreSyncState
import io.github.stream29.kodex.app.agent.contract.ComposerDependencies
import io.github.stream29.kodex.app.agent.contract.ComposerFailureReporter
import io.github.stream29.kodex.app.agent.contract.ComposerOwnerId
import io.github.stream29.kodex.app.agent.contract.ComposerSubmitPort
import io.github.stream29.kodex.app.agent.contract.ComposerViewModel
import io.github.stream29.kodex.cli.agent.createComposerViewModel
import io.github.stream29.kodex.rpc.models.TurnControlAccepted
import io.github.stream29.kodex.rpc.models.TurnControlRequests
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn

internal fun createRpcComposerViewModel(
    binding: RpcSessionBinding,
    ownerScope: CoroutineScope,
    sendBlocked: StateFlow<Boolean> = MutableStateFlow(false),
    submitContent: suspend (TurnControlRequests.Submit) -> TurnControlAccepted = binding::admitSubmit,
    failureReporter: ComposerFailureReporter,
): ComposerViewModel {
    return createComposerViewModel(
        ownerId = ComposerOwnerId("agent-${binding.agentId}"),
        dependencies = object : ComposerDependencies {
            override val submitEnabled = combine(binding.coreSync, sendBlocked) { sync, blocked ->
                sync == AgentCoreSyncState.Ready && !blocked
            }.stateIn(ownerScope, SharingStarted.Eagerly, binding.coreSync.value == AgentCoreSyncState.Ready && !sendBlocked.value)

            override val submit = ComposerSubmitPort { _, content ->
                submitContent(content)
            }

            override val failures = failureReporter
        },
        ownerScope = ownerScope,
    )
}
