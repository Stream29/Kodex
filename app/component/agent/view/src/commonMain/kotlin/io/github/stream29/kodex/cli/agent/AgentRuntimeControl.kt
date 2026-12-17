package io.github.stream29.kodex.cli.agent

import io.github.stream29.kodex.agentturn.contract.TurnPhase
import io.github.stream29.kodex.agentturn.contract.TurnState
import io.github.stream29.kodex.app.agent.contract.AgentCoreSyncState
import io.github.stream29.kodex.app.agent.contract.ComposerLifecycle
import io.github.stream29.kodex.app.agent.contract.ComposerState
import io.github.stream29.kodex.app.agent.contract.ComposerSubmissionState
import io.github.stream29.kodex.rpc.models.AgentStateSnapshot
import io.github.stream29.kodex.rpc.models.AgentStateValue

public actual fun AgentIdleControl.label(): String = when (this) {
    AgentIdleControl.ClearPending -> "Clear pending"
    AgentIdleControl.ClearPendingAndResume -> "Clear pending and resume"
    AgentIdleControl.Resume -> "Resume"
    AgentIdleControl.Compact -> "Compact"
    AgentIdleControl.CompactAndResume -> "Compact and resume"
}

public actual fun AgentStateSnapshot.idleControls(): List<AgentIdleControl> = buildList {
    if (canResume) add(AgentIdleControl.Resume)
    if (canCompact) {
        add(AgentIdleControl.Compact)
        add(AgentIdleControl.CompactAndResume)
    }
    if (value is AgentStateValue.ToolPending || value is AgentStateValue.AwaitPending) {
        add(AgentIdleControl.ClearPending)
        add(AgentIdleControl.ClearPendingAndResume)
    }
}

public actual fun TurnState.isCancelling(): Boolean =
    (this as? TurnState.Active)?.phase is TurnPhase.Cancelling

public actual fun composerPrimaryAction(
    turnState: TurnState,
    composer: ComposerState,
    coreSync: AgentCoreSyncState,
    providerSelectionRequired: Boolean,
): ComposerPrimaryAction {
    val coreReady = coreSync == AgentCoreSyncState.Ready
    val cancelling = turnState.isCancelling()
    val hasDraft = composer.text.isNotBlank()
    return if (turnState is TurnState.Active && !hasDraft) {
        ComposerPrimaryAction.Stop(enabled = coreReady && !cancelling, cancelling = cancelling)
    } else {
        ComposerPrimaryAction.Send(
            enabled = coreReady && !providerSelectionRequired && !cancelling && hasDraft &&
                composer.lifecycle == ComposerLifecycle.Open && composer.submitEnabled &&
                composer.submission !is ComposerSubmissionState.Submitting,
        )
    }
}
