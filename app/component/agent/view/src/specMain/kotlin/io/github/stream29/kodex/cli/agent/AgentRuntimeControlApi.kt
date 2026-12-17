package io.github.stream29.kodex.cli.agent

import io.github.stream29.kodex.agentturn.contract.TurnState
import io.github.stream29.kodex.app.agent.contract.AgentCoreSyncState
import io.github.stream29.kodex.app.agent.contract.ComposerState
import io.github.stream29.kodex.rpc.models.AgentStateSnapshot

/** A timeline control available only when the Agent has no active turn. */
public enum class AgentIdleControl {
    ClearPending,
    ClearPendingAndResume,
    Resume,
    Compact,
    CompactAndResume,
}

/** Presentation only: the backend still checks command admission at execution. */
public expect fun AgentStateSnapshot.idleControls(): List<AgentIdleControl>

public expect fun AgentIdleControl.label(): String

public expect fun TurnState.isCancelling(): Boolean

public sealed interface ComposerPrimaryAction {
    public data class Send(public val enabled: Boolean) : ComposerPrimaryAction
    public data class Stop(public val enabled: Boolean, public val cancelling: Boolean) : ComposerPrimaryAction
}

/** Projects the one Composer button; a blank draft selects Stop only during an active turn. */
public expect fun composerPrimaryAction(
    turnState: TurnState,
    composer: ComposerState,
    coreSync: AgentCoreSyncState,
    providerSelectionRequired: Boolean,
): ComposerPrimaryAction
