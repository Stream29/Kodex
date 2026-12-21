package io.github.stream29.kodex.agentsession

import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.agentsession.contract.AgentNeighborhood
import io.github.stream29.kodex.agentsession.contract.AgentSnapshotReadScope
import io.github.stream29.kodex.agentsession.contract.SessionApplicationService
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.CommitType
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.IndexedAgentCommit
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableUserMessage
import io.github.stream29.kodex.agentstorage.contract.CommitGroupPage
import io.github.stream29.kodex.agentstorage.contract.CommitGroupPageDirection
import io.github.stream29.kodex.agentstorage.contract.KodexAgentStorage
import io.github.stream29.kodex.agentstorage.contract.MainTrackFrontier
import io.github.stream29.kodex.agentstorage.contract.RevertClock
import io.github.stream29.kodex.agentstorage.contract.RevertClockMismatchException
import io.github.stream29.kodex.agentstorage.contract.TimelineHead
import io.github.stream29.kodex.agentstorage.contract.TurnClock
import io.github.stream29.kodex.openai.ContentItem
import io.github.stream29.kodex.utils.rpcexception.AgentNotFound
import java.lang.reflect.Proxy
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.time.Instant

private inline fun <reified T> unusedReadPagePort(): T = Proxy.newProxyInstance(
    T::class.java.classLoader,
    arrayOf(T::class.java),
) { _, method, _ -> error("Unexpected call: ${method.name}") } as T

private data class RecordedPageCall(
    val range: LongRange,
    val types: Set<CommitType>,
    val limit: Int,
    val direction: CommitGroupPageDirection,
    val expectedRevertClock: RevertClock?,
)

private class RecordingPageOnlyStorage(
    private val head: TimelineHead,
    private val response: (RecordedPageCall) -> CommitGroupPage,
) : KodexAgentStorage {
    val calls: MutableList<RecordedPageCall> = mutableListOf()

    override suspend fun currentHead(): TimelineHead = head

    override suspend fun currentMainTrackFrontier(): MainTrackFrontier =
        MainTrackFrontier(head.revertClock, TurnClock(0), head.headIndex)

    override suspend fun countCommitsIn(
        range: LongRange,
        types: Set<CommitType>,
        expectedRevertClock: RevertClock?,
    ): Int = error("readAgentCommits must not call countCommitsIn")

    override suspend fun getFirstCommitsIn(
        range: LongRange,
        types: Set<CommitType>,
        limit: Int,
        expectedRevertClock: RevertClock?,
    ): List<IndexedAgentCommit> = error("readAgentCommits must not call getFirstCommitsIn")

    override suspend fun getLastCommitsIn(
        range: LongRange,
        types: Set<CommitType>,
        limit: Int,
        expectedRevertClock: RevertClock?,
    ): List<IndexedAgentCommit> = error("readAgentCommits must not call getLastCommitsIn")

    override suspend fun readCommitGroupPage(
        range: LongRange,
        types: Set<CommitType>,
        limit: Int,
        direction: CommitGroupPageDirection,
        expectedRevertClock: RevertClock?,
    ): CommitGroupPage {
        val call = RecordedPageCall(range, types, limit, direction, expectedRevertClock)
        calls += call
        return response(call)
    }
}

val agentReadCommitGroupPageTest by testSuite {
    val targetAgent = AgentId(77)
    val timestamp = Instant.parse("2026-12-21T05:00:00Z")
    val sampleGroupA = listOf(
        IndexedAgentCommit(2L, StableUserMessage(listOf(ContentItem.InputText("A"))), timestamp, 0),
    )
    val sampleGroupB = listOf(
        IndexedAgentCommit(3L, StableUserMessage(listOf(ContentItem.InputText("B0"))), timestamp, 0),
        IndexedAgentCommit(3L, StableUserMessage(listOf(ContentItem.InputText("B1"))), timestamp, 1),
        IndexedAgentCommit(3L, StableUserMessage(listOf(ContentItem.InputText("B2"))), timestamp, 2),
    )

    fun sessionsFor(storage: KodexAgentStorage?): SessionApplicationService =
        object : SessionApplicationService by unusedReadPagePort<SessionApplicationService>() {
            override suspend fun <T> withAgentReadSnapshot(
                agentId: AgentId,
                block: suspend AgentSnapshotReadScope.() -> T,
            ): T? {
                if (agentId != targetAgent || storage == null) return null
                return object : AgentSnapshotReadScope {
                    override val storage: KodexAgentStorage = storage
                    override suspend fun readNeighborhood(
                        agentId: AgentId,
                        includeChildren: Boolean,
                        activeAgentIds: Set<AgentId>,
                    ): AgentNeighborhood? = error("Unexpected readNeighborhood")
                }.block()
            }
        }

    test("readAgentCommits delegates exact limit, direction, clamped range, and head revertClock to readCommitGroupPage without calling getFirst/LastCommitsIn") {
        val head = TimelineHead(RevertClock(4L), 5L)
        val filterTypes = setOf(CommitType.IndexEventSteer, CommitType.IndexEventNoSteer)
        val storage = RecordingPageOnlyStorage(head) { call ->
            when (call.direction) {
                CommitGroupPageDirection.First -> CommitGroupPage(listOf(sampleGroupA), hasMore = true)
                CommitGroupPageDirection.Last -> CommitGroupPage(listOf(sampleGroupB), hasMore = false)
            }
        }
        val sessions = sessionsFor(storage)

        // 1. Explicit first=1 passes limit=1 (not 2), First, clamped range, and head.revertClock.
        val firstPage = sessions.readAgentCommits(
            agentId = targetAgent,
            types = filterTypes,
            from = 2L,
            to = 99L,
            first = 1,
            last = null,
            expectedEpoch = RevertClock(4L),
        )
        assertEquals(AgentCommitPage(head, 2L..5L, listOf(sampleGroupA), hasMore = true), firstPage)
        assertEquals(
            RecordedPageCall(
                range = 2L..5L,
                types = filterTypes,
                limit = 1,
                direction = CommitGroupPageDirection.First,
                expectedRevertClock = RevertClock(4L),
            ),
            storage.calls.single(),
        )

        // 2. Explicit last=3 passes limit=3 (not 4), Last, exact range, and head.revertClock.
        storage.calls.clear()
        val lastPage = sessions.readAgentCommits(
            agentId = targetAgent,
            types = setOf(CommitType.IndexEventSteer),
            from = 1L,
            to = 4L,
            first = null,
            last = 3,
            expectedEpoch = null,
        )
        assertEquals(AgentCommitPage(head, 1L..4L, listOf(sampleGroupB), hasMore = false), lastPage)
        assertEquals(
            RecordedPageCall(
                range = 1L..4L,
                types = setOf(CommitType.IndexEventSteer),
                limit = 3,
                direction = CommitGroupPageDirection.Last,
                expectedRevertClock = RevertClock(4L),
            ),
            storage.calls.single(),
        )

        // 3. Default first=null, last=null passes limit=20 and Last.
        storage.calls.clear()
        sessions.readAgentCommits(agentId = targetAgent)
        assertEquals(
            RecordedPageCall(
                range = 1L..5L,
                types = CommitType.entries.toSet(),
                limit = 20,
                direction = CommitGroupPageDirection.Last,
                expectedRevertClock = RevertClock(4L),
            ),
            storage.calls.single(),
        )
    }

    test("readAgentCommits enforces expectedEpoch before empty range short-circuit and skips storage paging on matching empty ranges") {
        val emptyHead = TimelineHead(RevertClock(3L), 0L)
        val nonEmptyHead = TimelineHead(RevertClock(3L), 5L)

        // 1. head_index == 0 with mismatched expectedEpoch throws RevertClockMismatchException.
        val emptyStorage = RecordingPageOnlyStorage(emptyHead) { error("must not be called") }
        val emptySessions = sessionsFor(emptyStorage)
        val mismatchOnZeroHead = assertFailsWith<RevertClockMismatchException> {
            emptySessions.readAgentCommits(targetAgent, from = 1L, first = 1, expectedEpoch = RevertClock(2L))
        }
        assertEquals(RevertClock(2L), mismatchOnZeroHead.expected)
        assertEquals(RevertClock(3L), mismatchOnZeroHead.actual)
        assertTrue(emptyStorage.calls.isEmpty())

        // 2. head_index == 0 with matching epoch returns empty page without calling readCommitGroupPage.
        val emptyResult = emptySessions.readAgentCommits(targetAgent, from = 1L, first = 1, expectedEpoch = RevertClock(3L))
        assertEquals(AgentCommitPage(emptyHead, 1L..0L, emptyList(), hasMore = false), emptyResult)
        assertFalse(emptyResult.hasMore)
        assertTrue(emptyStorage.calls.isEmpty())

        // 3. from > to and from > head_index prioritize RevertClockMismatchException on mismatch, and short-circuit on match.
        val nonEmptyStorage = RecordingPageOnlyStorage(nonEmptyHead) { error("must not be called") }
        val nonEmptySessions = sessionsFor(nonEmptyStorage)
        assertFailsWith<RevertClockMismatchException> {
            nonEmptySessions.readAgentCommits(targetAgent, from = 4L, to = 2L, first = 1, expectedEpoch = RevertClock(9L))
        }
        assertFailsWith<RevertClockMismatchException> {
            nonEmptySessions.readAgentCommits(targetAgent, from = 6L, to = 10L, last = 1, expectedEpoch = RevertClock(9L))
        }
        assertEquals(
            AgentCommitPage(nonEmptyHead, 4L..2L, emptyList(), hasMore = false),
            nonEmptySessions.readAgentCommits(targetAgent, from = 4L, to = 2L, first = 1, expectedEpoch = RevertClock(3L)),
        )
        assertEquals(
            AgentCommitPage(nonEmptyHead, 6L..5L, emptyList(), hasMore = false),
            nonEmptySessions.readAgentCommits(targetAgent, from = 6L, to = 10L, last = 1, expectedEpoch = RevertClock(3L)),
        )
        assertTrue(nonEmptyStorage.calls.isEmpty())

        // 4. Unknown agent throws AgentNotFound.
        assertFailsWith<AgentNotFound> {
            sessionsFor(null).readAgentCommits(targetAgent)
        }
    }
}
