package io.github.stream29.kodex.cli.rpc

import io.github.stream29.kodex.agentturn.contract.TurnPhase
import io.github.stream29.kodex.agentturn.contract.TurnState
import io.github.stream29.kodex.frontend.component.agent.contract.AgentCoreSyncState
import io.github.stream29.kodex.frontend.component.composer.viewmodel.contract.ComposerDependencies
import io.github.stream29.kodex.frontend.component.composer.viewmodel.contract.ComposerFailureReporter
import io.github.stream29.kodex.frontend.component.composer.viewmodel.contract.ComposerOwnerId
import io.github.stream29.kodex.frontend.component.composer.viewmodel.contract.ComposerSubmitPort
import io.github.stream29.kodex.frontend.component.composer.viewmodel.contract.ComposerViewModel
import io.github.stream29.kodex.frontend.component.composer.viewmodel.agent.createComposerViewModel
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
            override val submitEnabled = combine(binding.coreSync, binding.turnState, sendBlocked, ::canSubmit)
                .stateIn(
                    ownerScope, SharingStarted.Eagerly,
                    canSubmit(binding.coreSync.value, binding.turnState.value, sendBlocked.value),
                )

            override val submit = ComposerSubmitPort { _, content ->
                submitContent(content)
            }

            override val failures = failureReporter
        },
        ownerScope = ownerScope,
    )
}

private fun canSubmit(sync: AgentCoreSyncState, turn: TurnState, blocked: Boolean): Boolean =
    sync == AgentCoreSyncState.Ready && (turn as? TurnState.Active)?.phase !is TurnPhase.Cancelling && !blocked
