package io.github.stream29.kodex.agentruntime.impl

import io.github.stream29.kodex.agentruntime.contract.awaitsSpawnTerminal
import io.github.stream29.kodex.agentruntime.contract.isCurrentProgressNote
import io.github.stream29.kodex.agentruntime.contract.isStaleProgressNote
import io.github.stream29.kodex.agentstate.contract.AgentState
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.PendingRecord
import io.github.stream29.kodex.agentstorage.contract.RevertClock
import io.github.stream29.kodex.agentturn.contract.QueuedControlEntry
import io.github.stream29.kodex.agentturn.contract.RawControlsSnapshot
import io.github.stream29.kodex.agentturn.contract.TurnControl

internal enum class ControlSelectionMode { ToolPending, TerminalAwait, Ready }

internal data class SelectedControlEntry(
    val entry: QueuedControlEntry,
    val index: Int,
    val hasDeferredProgressNote: Boolean = false,
)

/**
 * Deterministic selection policy over the unified `:controls` FIFO:
 * 1. Isolate the earliest [QueuedControlEntry.Corrupted] entry.
 * 2. Silently discard the earliest stale [TurnControl.ProgressNote] (`targetRevertClock != revertClock`).
 * 3. In [AgentState.ToolPending], only yield to an effective [TurnControl.Revert] or
 *    [TurnControl.Compact] at the front of non-note controls (non-head manual compacts request
 *    tool-batch yielding separately without jumping ahead of preceding main-track controls).
 * 4. In [AgentState.AwaitPending] with any [PendingSpawnTerminalAwait], defer all ready [TurnControl.ProgressNote]
 *    entries and select the first main-track control (or `null` to park cleanly via version-fenced `finishTurnIfIdle`).
 * 5. In all other phases, honor an effective front [TurnControl.Revert] first; otherwise prioritize ready
 *    [TurnControl.ProgressNote] entries in FIFO order so completed-tool notes commit before concurrent Steer/Compact/Reconfigure;
 *    otherwise fall back to strict FIFO for main-track controls.
 */
internal fun selectRunnable(
    phase: AgentState,
    pending: List<PendingRecord>,
    snapshot: RawControlsSnapshot,
    revertClock: RevertClock,
): SelectedControlEntry? = selectRunnable(
    snapshot,
    revertClock,
    when {
        phase is AgentState.ToolPending -> ControlSelectionMode.ToolPending
        phase.awaitsSpawnTerminal() ->
            ControlSelectionMode.TerminalAwait
        else -> ControlSelectionMode.Ready
    },
)

internal fun selectRunnable(
    snapshot: RawControlsSnapshot,
    revertClock: RevertClock,
    mode: ControlSelectionMode,
): SelectedControlEntry? {
    val entries = snapshot.entries
    if (entries.isEmpty()) return null

    for (i in entries.indices) {
        val entry = entries[i]
        if (entry is QueuedControlEntry.Corrupted) {
            return SelectedControlEntry(entry, i)
        }
    }

    for (i in entries.indices) {
        val entry = entries[i]
        if (entry.isStaleProgressNote(revertClock)) {
            return SelectedControlEntry(entry, i)
        }
    }

    var firstNonNoteIndex = -1
    var firstReadyNoteIndex = -1
    for (i in entries.indices) {
        val entry = entries[i]
        if (entry.isCurrentProgressNote(revertClock)) {
            if (firstReadyNoteIndex < 0) firstReadyNoteIndex = i
        } else {
            if (firstNonNoteIndex < 0) firstNonNoteIndex = i
        }
    }

    if (mode == ControlSelectionMode.TerminalAwait) {
        return if (firstNonNoteIndex >= 0) {
            SelectedControlEntry(
                entries[firstNonNoteIndex],
                firstNonNoteIndex,
                hasDeferredProgressNote = firstReadyNoteIndex >= 0,
            )
        } else {
            null
        }
    }

    if (firstNonNoteIndex >= 0) {
        val firstNonNote = entries[firstNonNoteIndex] as QueuedControlEntry.Valid
        val control = firstNonNote.control
        if (control is TurnControl.Revert && control.targetRevertClock == revertClock) {
            return SelectedControlEntry(firstNonNote, firstNonNoteIndex)
        }
        if (mode == ControlSelectionMode.ToolPending &&
            control is TurnControl.Compact &&
            (control.targetRevertClock == null || control.targetRevertClock == revertClock)
        ) {
            return SelectedControlEntry(firstNonNote, firstNonNoteIndex)
        }
    }
    if (mode == ControlSelectionMode.ToolPending) return null
    if (firstReadyNoteIndex >= 0) {
        return SelectedControlEntry(entries[firstReadyNoteIndex], firstReadyNoteIndex)
    }
    return if (firstNonNoteIndex >= 0) {
        SelectedControlEntry(entries[firstNonNoteIndex], firstNonNoteIndex)
    } else {
        null
    }
}
