package io.github.stream29.kodex.frontend.component.agent.view.agent

import io.github.stream29.kodex.agentturn.contract.TurnState
import io.github.stream29.kodex.frontend.component.agent.contract.AgentCoreSyncState
import io.github.stream29.kodex.frontend.component.composer.viewmodel.contract.ComposerState
import io.github.stream29.kodex.rpc.models.AgentCoreView
import io.github.stream29.kodex.rpc.models.AgentStateSnapshot
import io.github.stream29.kodex.rpc.models.AgentStateValue

/** A timeline control available only when the Agent has no active turn. */
public enum class AgentIdleControl {
    Resume,
    Compact,
    CompactAndResume,
}

/** Manual compaction controls exposed in idle, active-turn, and parked-wait states. */
public enum class AgentCompactControl {
    /** Preserves execution intent at the execution head (`resume = null`). */
    CompactPreserve,
    /** Explicitly parks after settlement (`resume = false`). */
    CompactPark,
    /** Explicitly resumes after settlement when legally supported (`resume = true`). */
    CompactAndResume,
}

/** Presentation only: the backend still checks command admission at execution. */
public expect fun AgentStateSnapshot.idleControls(): List<AgentIdleControl>

public expect fun AgentIdleControl.label(): String

public expect fun AgentCompactControl.label(): String

public expect fun AgentCompactControl.resumeIntent(): Boolean?

/** Returns manual Compact controls for the current turn/parked-stop state; never empty. */
public expect fun AgentStateSnapshot.compactControls(
    turnState: TurnState,
    canStopParked: Boolean = false,
): List<AgentCompactControl>

public expect fun TurnState.isCancelling(): Boolean

/**
 * Authoritative predicate for whether a parked `AwaitPending` core projection is eligible for Stop:
 * requires no active turn, durable `AwaitPending`, positive `pendingSnapshotIndex`, and no
 * unanswered `AskUserEntry`.
 */
public expect fun canStopParkedAwait(
    turnState: TurnState,
    core: AgentCoreView?,
): Boolean

/**
 * Explicit-field predicate for parked `AwaitPending` Stop eligibility:
 * requires no active turn, durable `AwaitPending`, positive [pendingSnapshotIndex], and no
 * pending `AskUser`.
 */
public expect fun canStopParkedAwait(
    turnState: TurnState,
    state: AgentStateValue,
    pendingSnapshotIndex: Long?,
    hasPendingAsk: Boolean,
): Boolean

/**
 * Partial view-layer predicate over [AgentStateSnapshot] without `pendingSnapshotIndex`:
 * checks only that there is no active turn, durable `AwaitPending`, and no pending `AskUser`.
 *
 * Because this overload omits the authoritative `pendingSnapshotIndex` (for example, child agents
 * do not expose `AskUser` entries to the user), it is insufficient to authorize parked Stop on its
 * own. Prefer the 4-parameter `canStopParkedAwait(turnState, state, pendingSnapshotIndex, hasPendingAsk)`
 * overload (or the `AgentCoreView?` overload).
 */
public expect fun canStopParkedAwait(
    turnState: TurnState,
    state: AgentStateSnapshot,
    hasPendingAsk: Boolean = false,
): Boolean

public sealed interface ComposerPrimaryAction {
    public data class Send(public val enabled: Boolean) : ComposerPrimaryAction
    public data class Stop(public val enabled: Boolean, public val cancelling: Boolean) : ComposerPrimaryAction
}

/** Projects the one Composer button; a blank draft selects Stop during an active turn or stoppable parked await. */
public expect fun composerPrimaryAction(
    turnState: TurnState,
    composer: ComposerState,
    coreSync: AgentCoreSyncState,
    providerSelectionRequired: Boolean,
    canStopParked: Boolean = false,
): ComposerPrimaryAction
