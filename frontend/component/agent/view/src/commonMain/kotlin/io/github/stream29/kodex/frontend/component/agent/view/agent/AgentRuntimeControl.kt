package io.github.stream29.kodex.frontend.component.agent.view.agent

import io.github.stream29.kodex.agentturn.contract.TurnPhase
import io.github.stream29.kodex.agentturn.contract.TurnState
import io.github.stream29.kodex.frontend.component.agent.contract.AgentCoreSyncState
import io.github.stream29.kodex.frontend.component.composer.viewmodel.contract.ComposerLifecycle
import io.github.stream29.kodex.frontend.component.composer.viewmodel.contract.ComposerState
import io.github.stream29.kodex.frontend.component.composer.viewmodel.contract.ComposerSubmissionState
import io.github.stream29.kodex.rpc.models.AgentCoreView
import io.github.stream29.kodex.rpc.models.AgentStateSnapshot
import io.github.stream29.kodex.rpc.models.AgentStateValue

public actual fun AgentIdleControl.label(): String = when (this) {
    AgentIdleControl.Resume -> "Resume"
    AgentIdleControl.Compact -> "Compact"
    AgentIdleControl.CompactAndResume -> "Compact and resume"
}

public actual fun AgentStateSnapshot.idleControls(): List<AgentIdleControl> = buildList {
    if (canResume) add(AgentIdleControl.Resume)
    add(AgentIdleControl.Compact)
    add(AgentIdleControl.CompactAndResume)
}

public actual fun AgentCompactControl.label(): String = when (this) {
    AgentCompactControl.CompactPreserve -> "Compact"
    AgentCompactControl.CompactPark -> "Compact"
    AgentCompactControl.CompactAndResume -> "Compact and resume"
}

public actual fun AgentCompactControl.resumeIntent(): Boolean? = when (this) {
    AgentCompactControl.CompactPreserve -> null
    AgentCompactControl.CompactPark -> false
    AgentCompactControl.CompactAndResume -> true
}

public actual fun AgentStateSnapshot.compactControls(
    turnState: TurnState,
    canStopParked: Boolean,
): List<AgentCompactControl> =
    if (turnState is TurnState.Active || canStopParked) {
        listOf(AgentCompactControl.CompactPreserve)
    } else {
        listOf(AgentCompactControl.CompactPark, AgentCompactControl.CompactAndResume)
    }

public actual fun TurnState.isCancelling(): Boolean =
    (this as? TurnState.Active)?.phase is TurnPhase.Cancelling

public actual fun canStopParkedAwait(
    turnState: TurnState,
    core: AgentCoreView?,
): Boolean = core != null && canStopParkedAwait(
    turnState = turnState,
    state = core.state.value,
    pendingSnapshotIndex = core.pendingSnapshotIndex,
    hasPendingAsk = core.pendingAsk != null,
)

public actual fun canStopParkedAwait(
    turnState: TurnState,
    state: AgentStateValue,
    pendingSnapshotIndex: Long?,
    hasPendingAsk: Boolean,
): Boolean =
    turnState == TurnState.NotActive &&
        state.durablePosition is AgentStateValue.AwaitPending &&
        pendingSnapshotIndex != null &&
        pendingSnapshotIndex > 0L &&
        !hasPendingAsk

public actual fun canStopParkedAwait(
    turnState: TurnState,
    state: AgentStateSnapshot,
    hasPendingAsk: Boolean,
): Boolean =
    turnState == TurnState.NotActive &&
        state.value.durablePosition is AgentStateValue.AwaitPending &&
        !hasPendingAsk

public actual fun composerPrimaryAction(
    turnState: TurnState,
    composer: ComposerState,
    coreSync: AgentCoreSyncState,
    providerSelectionRequired: Boolean,
    canStopParked: Boolean,
): ComposerPrimaryAction {
    val coreReady = coreSync == AgentCoreSyncState.Ready
    val cancelling = turnState.isCancelling()
    val hasDraft = composer.text.isNotBlank()
    return if ((turnState is TurnState.Active || canStopParked) && !hasDraft) {
        ComposerPrimaryAction.Stop(enabled = coreReady && !cancelling, cancelling = cancelling)
    } else {
        ComposerPrimaryAction.Send(
            enabled = coreReady && !providerSelectionRequired && !cancelling && hasDraft &&
                composer.lifecycle == ComposerLifecycle.Open && composer.submitEnabled &&
                composer.submission !is ComposerSubmissionState.Submitting,
        )
    }
}
