package io.github.stream29.kodex.agentstorage.contract.ext

import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableResume
import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCommit
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCommitType
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.IndexedAgentCommit
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.KodexAgentSettings
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCwd
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentProviderConfig
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentRunnerSettings
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableAssistantMessage
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableContextCompaction
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableMessageCommit
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableUserMessage
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableWebSearchCall
import io.github.stream29.kodex.agentstorage.contract.MutableKodexAgentStorage
import io.github.stream29.kodex.agentstorage.contract.AgentHistoryQuery
import io.github.stream29.kodex.agentstorage.contract.AgentHistoryResult
import io.github.stream29.kodex.agentstorage.contract.InitialWindow
import io.github.stream29.kodex.agentstorage.contract.UnitRow
import io.github.stream29.kodex.agentstorage.contract.WindowQuery
import io.github.stream29.kodex.agentstorage.contract.readHistory
import io.github.stream29.kodex.agentstorage.contract.readHistoryWindow
import io.github.stream29.kodex.agentstorage.contract.WorkIntervalRange
import io.github.stream29.kodex.agentstorage.contract.WorkIntervalSummary
import io.github.stream29.kodex.agentstorage.contract.getCommitExact
import io.github.stream29.kodex.agentstorage.inmemory.InMemoryKodexAgentStorage
import io.github.stream29.kodex.openai.ContentItem
import io.github.stream29.kodex.openai.OpenAiModelId
import io.github.stream29.kodex.openai.PlanItemArg
import io.github.stream29.kodex.openai.StepStatus
import io.github.stream29.kodex.openai.ResponseItem
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Clock
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant

internal suspend fun MutableKodexAgentStorage.appendFixture(commit: AgentCommit): Int =
    appendFixture(listOf(commit))

internal suspend fun MutableKodexAgentStorage.appendFixture(
    commits: List<AgentCommit>,
    timestamp: Instant = Clock.System.now(),
): Int {
    val (_, frontier) = beginTurn()
    return commitIfAt(frontier.revertClock, frontier.turnClock, frontier.mainTrackIndex, commits, timestamp)
}

private fun storage(): InMemoryKodexAgentStorage =
    InMemoryKodexAgentStorage(
        KodexAgentSettings(
            cwd = AgentCwd("test-env", "."),
            runner = AgentRunnerSettings.fresh(AgentProviderConfig.Responses(providerId = "test-provider", model = OpenAiModelId("test-model"))),
        ),
    )

private fun user(text: String): StableUserMessage =
    StableUserMessage(listOf(ContentItem.InputText(text)))

private fun assistant(text: String): StableAssistantMessage =
    StableAssistantMessage(listOf(ContentItem.OutputText(text)))

private fun work(status: String): StableWebSearchCall =
    StableWebSearchCall(ResponseItem.WebSearchCall(status = status))

val agentStorageContractExtTest by testSuite {
    test("a todo travels with its own note through paging, sealing and work group expansion") {
        val mutable = storage()
        val snapshots = listOf(listOf(PlanItemArg("Review", StepStatus.Pending)), null, emptyList())
        val notes = snapshots.mapIndexed { position, todo ->
            val time = Instant.fromEpochSeconds(10L * position + 1)
            val row = mutable.appendMessageCommit("note $position", time, todo = todo)
            val tail = mutable.readHistoryWindow(InitialWindow.Latest(1), mutable.currentHead())
            val stable = tail.items.single() as UnitRow.Stable
            assertEquals(todo, (stable.row.commit as StableMessageCommit).todo)
            if (position != 1) mutable.appendFixture(listOf(work("completed")), time + 3.seconds)
            row.index
        }
        mutable.appendMessageCommit("next", Instant.fromEpochSeconds(31))
        val head = mutable.currentHead()
        val sealed = notes.map { index ->
            mutable.readHistoryWindow(WindowQuery.Older(head, index, 1), head).items.single() as UnitRow.MessageGroup
        }
        assertEquals(snapshots, sealed.map { it.todo })
        assertEquals(listOf(1, 0, 1), sealed.map { it.workItemCount })
        assertEquals(listOf(3.seconds, 0.seconds, 3.seconds), sealed.map { it.elapsed })

        mutable.appendFixture(user("seal"))
        val latest = mutable.currentHead()
        val group = mutable.readHistoryWindow(InitialWindow.Latest(2), latest).items.filterIsInstance<UnitRow.WorkGroup>().single()
        assertEquals(2, group.itemCount)
        assertEquals(4, group.messageCommitCount)
        val expanded = mutable.readHistory(AgentHistoryQuery.Group(latest, group.indexRange), latest) as AgentHistoryResult.Group
        assertEquals(sealed, expanded.messages.dropLast(1))
        assertEquals(null, expanded.messages.last().todo)
    }

    test("interval summary includes message-only spans and the latest timestamp across both types") {
        val mutable = storage()
        val notesTime = Instant.fromEpochSeconds(2)
        val first = mutable.appendMessageCommit("first", notesTime).index
        val last = mutable.appendFixture(listOf(work("a"), work("b")), timestamp = Instant.fromEpochSeconds(1))
        assertEquals(
            listOf(
                WorkIntervalSummary(first, first, 0, notesTime, messageCommitCount = 1),
                WorkIntervalSummary(first, last, 2, notesTime, messageCommitCount = 1),
                WorkIntervalSummary(),
            ),
            mutable.summarizeWorkIntervals(
                listOf(WorkIntervalRange(first, first), WorkIntervalRange(0, last), WorkIntervalRange(0, 0)),
            ),
        )
    }

    test("interval summaries serialize message_commit_count and still decode without it") {
        val legacy = Json.decodeFromString<WorkIntervalSummary>("""{"first_index":1,"last_index":2,"item_count":3}""")
        assertEquals(WorkIntervalSummary(1, 2, 3), legacy)
        val summary = legacy.copy(messageCommitCount = 2)
        val encoded = Json.encodeToJsonElement(WorkIntervalSummary.serializer(), summary)
        assertEquals(JsonPrimitive(2), encoded.jsonObject["message_commit_count"])
        assertEquals(summary, Json.decodeFromJsonElement(WorkIntervalSummary.serializer(), encoded))
    }

    test("first and last pages preserve complete matching groups and their write order") {
        val mutable = storage()
        val u1 = user("one")
        val a2 = assistant("two")
        val u2a = user("two-a")
        val u2b = user("two-b")
        val u3 = user("three")
        mutable.appendFixture(u1) // 1
        mutable.appendFixture(listOf(a2, u2a, u2b)) // 2
        mutable.appendFixture(u3) // 3

        val middle = listOf(
            IndexedAgentCommit(2, a2),
            IndexedAgentCommit(2, u2a, ordinal = 1),
            IndexedAgentCommit(2, u2b, ordinal = 2),
        )

        assertEquals(
            listOf(IndexedAgentCommit(1, u1)) + middle,
            mutable.getFirstCommitsIn(0..3, AgentCommitType.IndexTypes, limit = 2),
        )
        assertEquals(
            middle + IndexedAgentCommit(3, u3),
            mutable.getLastCommitsIn(0..3, AgentCommitType.IndexTypes, limit = 2),
        )
        assertEquals(middle.drop(1), mutable.getCommitExact(2, setOf(AgentCommitType.UserMessage)))
        assertEquals(5, mutable.countCommitsIn(0..3, AgentCommitType.IndexTypes))
    }

    test("compaction retention is bounded by the token budget") {
        val mutable = storage()
        repeat(500) {
            mutable.appendFixture(user("x".repeat(1_000)))
            mutable.appendFixture(assistant("y".repeat(1_000)))
        }

        val retained = mutable.buildCompactionRetainedItems(upToIndex = mutable.latestIndex())

        assertTrue(retained.isNotEmpty())
        assertTrue(retained.size < 500)
    }

    test("active message window starts at latest compaction point and preserves post-point events") {
        val mutable = storage()
        mutable.appendFixture(user("retained")) // 1
        mutable.appendFixture(listOf(
            StableContextCompaction(
                encryptedContent = "encrypted",
                retainedItems = listOf(user("retained")),
            ),
            StableResume(),
        )) // 2
        mutable.appendFixture(user("current")) // 3
        mutable.appendFixture(work("current-work")) // 4

        val window = mutable.activeMessageWindowAt(4)

        assertEquals(
            listOf(
                StableContextCompaction::class,
                StableResume::class,
                StableUserMessage::class,
                StableWebSearchCall::class,
            ),
            window.map { it::class },
        )
        assertEquals(listOf(user("retained")), (window.first() as StableContextCompaction).retainedItems)
    }

    test("active message window keeps the whole history when no point exists") {
        val mutable = InMemoryKodexAgentStorage.empty()
        mutable.appendFixture(user("first")) // 0
        mutable.appendFixture(work("second")) // 1

        val window = mutable.activeMessageWindowAt(1)

        assertEquals(
            listOf(StableUserMessage::class, StableWebSearchCall::class),
            window.map { it::class },
        )
    }
}
