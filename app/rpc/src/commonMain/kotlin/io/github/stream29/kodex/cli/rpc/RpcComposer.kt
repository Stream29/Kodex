package io.github.stream29.kodex.cli.rpc

import io.github.stream29.kodex.app.agent.contract.AgentCoreSyncState
import io.github.stream29.kodex.app.agent.contract.ComposerDependencies
import io.github.stream29.kodex.app.agent.contract.ComposerFailureReporter
import io.github.stream29.kodex.app.agent.contract.ComposerOwnerId
import io.github.stream29.kodex.app.agent.contract.ComposerRequestInputPort
import io.github.stream29.kodex.app.agent.contract.ComposerRequestInputPresentation
import io.github.stream29.kodex.app.agent.contract.ComposerRuntimePort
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
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn

internal fun createRpcComposerViewModel(
    binding: RpcSessionBinding,
    ownerScope: CoroutineScope,
    sendBlocked: StateFlow<Boolean> = MutableStateFlow(false),
    submitContent: suspend (TurnControlRequests.Submit) -> TurnControlAccepted = binding::admitSubmit,
    failureReporter: ComposerFailureReporter,
): ComposerViewModel {
    val presentation = binding.pendingAskUser.map { pending ->
        pending?.let {
            ComposerRequestInputPresentation.Pending(
                title = "Request user input",
                questionCount = it.questions.questions.size,
            )
        } ?: ComposerRequestInputPresentation.None
    }.stateIn(ownerScope, SharingStarted.Eagerly, ComposerRequestInputPresentation.None)

    return createComposerViewModel(
        ownerId = ComposerOwnerId("agent-${binding.agentId}"),
        dependencies = object : ComposerDependencies {
            override val runtime = object : ComposerRuntimePort {
                override val running: StateFlow<Boolean> = binding.running
                override val controlsSnapshot = binding.controls
                override val turnErrors = binding.turnErrors
                override val submitEnabled = combine(binding.coreSync, sendBlocked) { sync, blocked ->
                    sync == AgentCoreSyncState.Ready && !blocked
                }.stateIn(ownerScope, SharingStarted.Eagerly, binding.coreSync.value == AgentCoreSyncState.Ready && !sendBlocked.value)
            }

            override val submit = ComposerSubmitPort { _, content ->
                submitContent(content)
            }

            override val requestInput = object : ComposerRequestInputPort {
                override val presentation: StateFlow<ComposerRequestInputPresentation> = presentation
            }

            override val failures = failureReporter
        },
        ownerScope = ownerScope,
    )
}
