package io.github.stream29.kodex.agentruntime.impl

import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.agentstate.contract.AgentState
import io.github.stream29.kodex.agentstate.contract.readDurablePosition
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.PendingReadMedia
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.PendingRecord
import io.github.stream29.kodex.agentstorage.contract.RevertClock
import io.github.stream29.kodex.agentstorage.inmemory.InMemoryKodexAgentStorage
import io.github.stream29.kodex.agentturn.contract.QueuedControlEntry
import io.github.stream29.kodex.agentturn.contract.RawControlsSnapshot
import io.github.stream29.kodex.agentturn.contract.TurnControl
import io.github.stream29.kodex.tool.readmedia.ReadMediaToolArguments
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

private fun snapshot(vararg controls: TurnControl?) = RawControlsSnapshot(
    1L,
    controls.mapIndexed { index, control ->
        if (control == null) QueuedControlEntry.Corrupted("bad-$index", index, "malformed")
        else QueuedControlEntry.Valid("tok-$index", index, control)
    },
)

val controlSelectionPolicyTest by testSuite {
    test("selectRunnable satisfies all five selection rules deterministically") {
        val cur = RevertClock(5)
        val stale = RevertClock(4)
        val read = listOf(PendingReadMedia(callId = "read", arguments = ReadMediaToolArguments(path = "a.png")))
        val terminal = listOf(pendingSpawnTerminalAwait("term"))
        val event = listOf(pendingAwait("event"))
        val toolPhase = AgentState.ToolPending(read)
        val termPhase = AgentState.AwaitPending(terminal)
        val note = TurnControl.ProgressNote("n1", cur, "first")
        val second = TurnControl.ProgressNote("n2", cur, "second")
        val input = steer("s1").copy(targetRevertClock = cur)
        val revert = TurnControl.Revert("rev", cur, untilExclusive = 1L, resume = false)
        val compact = TurnControl.Compact("c1", cur, resume = false)
        val stable = listOf<Pair<AgentState, List<PendingRecord>>>(
            AgentState.ToolCompleted to emptyList(),
            AgentState.UserMessage to emptyList(),
            AgentState.Completed.Success to emptyList(),
            AgentState.Empty to emptyList(),
            AgentState.AwaitPending(event) to event,
        )
        val corrupted = snapshot(note.copy(targetRevertClock = stale), null, null)
        val staleNotes = snapshot(input, note.copy(targetRevertClock = stale), second.copy(targetRevertClock = RevertClock(3)))
        for ((phase, pending) in stable + listOf(toolPhase to read, termPhase to terminal)) {
            assertEquals(SelectedControlEntry(corrupted.entries[1], 1), selectRunnable(phase, pending, corrupted, cur))
            assertEquals(SelectedControlEntry(staleNotes.entries[1], 1), selectRunnable(phase, pending, staleNotes, cur))
        }

        val noteThenRevert = snapshot(note, revert)
        assertEquals(1, selectRunnable(toolPhase, read, noteThenRevert, cur)?.index)
        assertEquals(null, selectRunnable(toolPhase, read, snapshot(note, revert.copy(targetRevertClock = stale)), cur))
        assertEquals(1, selectRunnable(toolPhase, read, snapshot(note, compact), cur)?.index)
        assertEquals(null, selectRunnable(toolPhase, read, snapshot(note, compact.copy(targetRevertClock = stale)), cur))
        assertEquals(null, selectRunnable(toolPhase, read, snapshot(input, revert), cur))
        assertEquals(null, selectRunnable(toolPhase, read, snapshot(note), cur))

        assertEquals(null, selectRunnable(termPhase, terminal, snapshot(note), cur))
        val deferred = snapshot(note, second, input, compact)
        assertEquals(
            SelectedControlEntry(deferred.entries[2], 2, hasDeferredProgressNote = true),
            selectRunnable(termPhase, terminal, deferred, cur),
        )
        val main = snapshot(input, compact)
        assertEquals(SelectedControlEntry(main.entries[0], 0), selectRunnable(termPhase, terminal, main, cur))
        for ((phase, pending) in stable) {
            assertEquals(1, selectRunnable(phase, pending, noteThenRevert, cur)?.index)
            assertEquals(1, selectRunnable(phase, pending, snapshot(input, note, second), cur)?.index)
            assertEquals(0, selectRunnable(phase, pending, main, cur)?.index)
        }
    }

    test("checkControlPreemption ignores ProgressNote without shadowing subsequent Steer or Revert") {
        val storage = InMemoryKodexAgentStorage(testSettings, testAgent)
        val position = storage.readDurablePosition()
        val revertClock = position.boundary.frontier.revertClock
        val note = TurnControl.ProgressNote("n1", revertClock, "first")
        suspend fun preempts(vararg controls: TurnControl): Boolean = checkControlPreemption(
            position = position,
            snapshot = snapshot(note, *controls),
            storage = storage,
            admission = scriptedAdmission,
            scope = ControlPreemptionScope.Sampling,
        ).isBlocked

        assertFalse(preempts())
        assertTrue(preempts(steer("s1").copy(targetRevertClock = revertClock)))
        assertTrue(preempts(TurnControl.Revert("r1", revertClock, untilExclusive = 1L, resume = false)))
        assertFalse(preempts(TurnControl.Resume("res-1", revertClock)))
    }
}
