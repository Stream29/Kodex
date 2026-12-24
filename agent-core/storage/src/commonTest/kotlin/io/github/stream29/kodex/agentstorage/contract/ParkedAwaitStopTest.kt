package io.github.stream29.kodex.agentstorage.contract

import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.*
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.PendingAcpToolCall
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.PendingAwait
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.PendingRecord
import io.github.stream29.kodex.tool.awaitevent.AwaitEventArguments
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

val parkedAwaitStopTest by testSuite {
    test("effective completion types and raw checkpoint variants") {
        assertEquals(
            setOf(
                CommitType.CompletedSuccess, CommitType.CompletedFailure,
                CommitType.AssistantMessageFinal, CommitType.CompactionPoint,
            ),
            CommitType.entries.filter { it.isEffectiveExecutionCompletion() }.toSet(),
        )
        val completions = listOf(
            Completed.Success, Completed.Failure(), AssistantMessage.Final(emptyList()),
            CompactionPoint.Native(encryptedContent = "data"), CompactionPoint.Summary("summary"),
        )
        val others = listOf(
            AssistantMessage.Commentary(emptyList()), CompactionPoint.Repaired(emptyList()),
            CompactionPoint.Pruned(emptyList()), CompactionPoint.Handoff(1L, 0),
        )
        assertEquals(completions, (completions + others).filter { it.isExecutionCompletion() })
    }

    val wait = PendingAwait("first", arguments = AwaitEventArguments("wait", eventIds = listOf("agent:9:stopped:1")))
    val second = wait.copy(callId = "second")
    test("eligibility preserves the pending index unless an exclusion applies") {
        val tool = PendingAcpToolCall("ordinary", "read")
        fun index(
            pending: Long = 7L,
            items: List<PendingRecord> = listOf(wait, second),
            state: Long? = null,
            completed: Boolean = false,
            ask: Boolean = false,
        ) = stoppableParkedAwaitSnapshotIndex(pending, items, state, completed, ask)

        assertEquals(null, index(pending = -1L))
        assertEquals(null, index(pending = 0L))
        assertEquals(1L, index(pending = 1L, items = listOf(wait)))
        assertEquals(null, index(items = emptyList()))
        assertEquals(null, index(items = listOf(tool)))
        assertEquals(null, index(items = listOf(wait, tool)))
        assertEquals(null, index(ask = true))
        for (state in listOf(null, 6L, 7L, 8L)) {
            assertEquals(7L, index(state = state))
        }
        assertEquals(7L, index(completed = true))
        assertEquals(7L, index(state = 6L, completed = true))
        assertEquals(null, index(state = 7L, completed = true))
        assertEquals(null, index(state = 8L, completed = true))
    }

    test("first uncommitted source wins and maps to the exact note part after all waits and the clear") {
        val batch = buildParkedAwaitStopBatch(
            listOf(wait, second),
            listOf(
                DeferredProgressNote("one", "control:a"),
                DeferredProgressNote("already committed", "control:b"),
                DeferredProgressNote("duplicate", "control:a"),
                DeferredProgressNote("two", "control:c"),
            ),
            setOf("control:b"),
        )
        val commits = batch.commits
        assertEquals(7, commits.size)
        for ((index, pending) in listOf(wait, second).withIndex()) {
            val failed = assertIs<StableAwait>(commits[index])
            assertEquals(pending.callId, failed.callId)
            assertEquals(pending.itemId, failed.itemId)
            assertEquals(pending.arguments, failed.arguments)
            assertIs<StableAwaitEventResult.Failure>(failed.result)
        }
        assertEquals(
            listOf(
                Snapshot.PendingTools(emptyList()),
                IndexEvent.NoSteer.ProgressNote("one"),
                IndexEvent.NoSteer.ProgressNote("two"),
            ),
            commits.subList(2, 5),
        )
        assertEquals(TurnAbortReason.Cancelled, assertIs<IndexEvent.Steer.TurnAborted>(commits[5]).abortReason)
        val completion = assertIs<Completed.Failure>(commits.last())
        assertEquals(TurnAbortReason.Cancelled, completion.abortReason)
        assertTrue(completion.wasCancelled)
        assertEquals(mapOf(3 to "control:a", 4 to "control:c"), batch.explicitSourceEventIds)
    }
}
