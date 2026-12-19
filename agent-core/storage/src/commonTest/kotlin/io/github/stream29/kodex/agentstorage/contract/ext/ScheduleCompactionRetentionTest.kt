package io.github.stream29.kodex.agentstorage.contract.ext

import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableResume
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableMessageCommit
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.ManualCompactionResult
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableError
import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.CompactionRetainedItem
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableAwait
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableAwaitEventResult
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableContextCompaction
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableScheduleEvent
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableSubagentCompletedEvent
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableSubagentCreatedEvent
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableTerminalExitedEvent
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.TurnAbortReason
import io.github.stream29.kodex.agentstorage.inmemory.InMemoryKodexAgentStorage
import io.github.stream29.kodex.tool.awaitevent.AwaitEventArguments
import io.github.stream29.kodex.tool.awaitevent.AwaitEventInput
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StablePlanUpdate
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StablePlanUpdateResult
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableSummaryCompaction
import io.github.stream29.kodex.openai.PlanItemArg
import io.github.stream29.kodex.openai.StepStatus
import io.github.stream29.kodex.openai.UpdatePlanArgs
import kotlin.test.assertEquals

val scheduleCompactionRetentionTest by testSuite {
    test("only the latest todo survives repeated checkpoints and identical notes keep their positions") {
        val storage = InMemoryKodexAgentStorage.empty()
        val a = StableMessageCommit("first", todo = listOf(PlanItemArg("A", StepStatus.Pending)))
        val b = StableMessageCommit("second", todo = listOf(PlanItemArg("B", StepStatus.Completed)))
        val note = StableMessageCommit("duplicate")
        val first = storage.appendFixture(listOf(StableSummaryCompaction("prior", listOf(a)), note, StableResume()))
        assertEquals(listOf<CompactionRetainedItem>(a, note), storage.buildCompactionRetainedItems(first))
        val next = storage.appendFixture(listOf(b, note))
        val selected = storage.buildCompactionRetainedItems(next)
        assertEquals(listOf<CompactionRetainedItem>(a.copy(todo = null), note, b, note), selected)
        val clear = StableMessageCommit("clear", todo = emptyList())
        var head = storage.appendFixture(listOf(StableSummaryCompaction("prior", selected), clear, StableResume()))
        repeat(2) {
            val items = storage.buildCompactionRetainedItems(head)
            assertEquals(listOf(clear), items.filterIsInstance<StableMessageCommit>().filter { it.todo != null })
            head = storage.appendFixture(listOf(StableSummaryCompaction("again", items), StableResume()))
        }
    }

    test("an oversized recent note does not hide a snapshot or required input beyond the first page") {
        val storage = InMemoryKodexAgentStorage.empty()
        val snapshot = StableMessageCommit("plan", todo = listOf(PlanItemArg("A", StepStatus.Pending)))
        val input = StableScheduleEvent(4, "unanswered")
        storage.appendFixture(input)
        storage.appendFixture(snapshot)
        repeat(40) { storage.appendFixture(StableMessageCommit("note")) }
        val end = storage.appendFixture(StableMessageCommit("x".repeat(256_000)))
        assertEquals(listOf<CompactionRetainedItem>(input, snapshot),
            storage.buildCompactionRetainedItems(end, requiredInbound = listOf(input)))
    }

    test("failed plans remain historical and cannot supersede a successful snapshot") {
        val storage = InMemoryKodexAgentStorage.empty()
        val success = StablePlanUpdate("old", arguments = UpdatePlanArgs(plan = listOf(PlanItemArg("kept", StepStatus.Pending))))
        val failure = success.copy(callId = "bad", result = StablePlanUpdateResult.Failure("rejected"))
        val end = storage.appendFixture(listOf(success, failure, StableMessageCommit("History reverted.")))
        assertEquals(listOf<CompactionRetainedItem>(success, failure), storage.buildCompactionRetainedItems(end))
    }

    test("progress is retained without revert notices or manual compaction receipts") {
        val storage = InMemoryKodexAgentStorage.empty()
        val note = StableMessageCommit("Review")
        storage.appendFixture(note)
        storage.appendFixture(StableMessageCommit("History reverted.", systemNotice = true))
        val result = ManualCompactionResult("compact", ManualCompactionResult.Status.Rejected)
        val end = storage.appendFixture(StableMessageCommit("Rejected", compaction = result))
        assertEquals(listOf<CompactionRetainedItem>(note), storage.buildCompactionRetainedItems(end))
    }

    test("creation and not completion survives across the first and successive checkpoints") {
        val storage = InMemoryKodexAgentStorage.empty()
        val first = StableSubagentCreatedEvent(AgentId(71), "Review", "First task")
        val second = StableSubagentCreatedEvent(AgentId(72), "Verify", "Second task")
        val firstIndex = storage.appendFixture(first)
        val i0 = storage.appendFixture(StableSubagentCompletedEvent(AgentId(71)))
        val firstCheckpoint = storage.buildCompactionRetainedItems(i0)
        assertEquals(listOf<CompactionRetainedItem>(first.copy(prompt = "")), firstCheckpoint)
        assertEquals(first, storage.getFirstCommitsIn(firstIndex..firstIndex, setOf(first.commitType), 1).single().commit)
        storage.appendFixture(listOf(StableContextCompaction(encryptedContent = "first", retainedItems = firstCheckpoint), second, StableResume()))
        val i1 = storage.appendFixture(StableSubagentCompletedEvent(AgentId(72)))
        val retained = storage.buildCompactionRetainedItems(i1)
        assertEquals(listOf<CompactionRetainedItem>(first.copy(prompt = ""), second.copy(prompt = "")), retained)
        val i2 = storage.appendFixture(listOf(StableContextCompaction(encryptedContent = "second", retainedItems = retained), StableResume()))
        assertEquals(retained, storage.buildCompactionRetainedItems(i2))
    }

    test("a creation notice is charged against the same retention budget") {
        val storage = InMemoryKodexAgentStorage.empty()
        val spawn = StableSubagentCreatedEvent(AgentId(73))
        storage.appendFixture(spawn)
        val fillsBudget = StableScheduleEvent(2, "x".repeat(256_000))
        val index = storage.appendFixture(fillsBudget)
        assertEquals(listOf<CompactionRetainedItem>(fillsBudget), storage.buildCompactionRetainedItems(index))
    }

    test("schedules survive repeated compaction but await and stop events do not") {
        val storage = InMemoryKodexAgentStorage.empty()
        val first = StableScheduleEvent(1, "")
        val second = StableScheduleEvent(2, "next task", "check results")
        storage.appendFixture(first)
        storage.appendFixture(
            StableAwait(
                "await", null,
                AwaitEventArguments(listOf(AwaitEventInput.TerminalExited(37)), name = "Wait for fixture"),
                StableAwaitEventResult.Failure("fixture"),
            ),
        )
        storage.appendFixture(StableTerminalExitedEvent(37, name = "Run fixture", command = "fixture", exitCode = 0))
        val acpStop = StableError("Done", abortReason = TurnAbortReason.NonMessageStop, rawStopReason = "fixture_stop", modelVisible = true)
        val acpIndex = storage.appendFixture(acpStop)
        val retained = storage.buildCompactionRetainedItems(acpIndex)
        assertEquals(listOf<CompactionRetainedItem>(first), retained)
        storage.appendFixture(listOf(StableContextCompaction(encryptedContent = "first checkpoint", retainedItems = retained), StableResume()))
        val secondIndex = storage.appendFixture(second)
        val repeated = storage.buildCompactionRetainedItems(secondIndex)
        assertEquals(listOf<CompactionRetainedItem>(first, second), repeated)
        val checkpoint = storage.appendFixture(listOf(StableContextCompaction(encryptedContent = "second checkpoint", retainedItems = repeated), StableResume()))
        assertEquals(repeated, storage.buildCompactionRetainedItems(checkpoint))
        val storedStop = storage.getFirstCommitsIn(acpIndex..acpIndex, setOf(acpStop.commitType), 1).single().commit as StableError
        assertEquals(acpStop.copy(turnClock = storedStop.turnClock, revertClock = storedStop.revertClock), storedStop)
    }

    test("the schedule's full model input is charged to the 64000 token budget") {
        val storage = InMemoryKodexAgentStorage.empty()
        storage.appendFixture(StableScheduleEvent(1, "older"))
        val exact = StableScheduleEvent(2, "label", "x".repeat(256_000))
        assertEquals(
            listOf<CompactionRetainedItem>(exact),
            storage.buildCompactionRetainedItems(storage.appendFixture(exact)),
        )
        val overBudget = exact.copy(message = exact.promptText + "x")
        assertEquals(emptyList(), storage.buildCompactionRetainedItems(storage.appendFixture(overBudget)))
    }
}
