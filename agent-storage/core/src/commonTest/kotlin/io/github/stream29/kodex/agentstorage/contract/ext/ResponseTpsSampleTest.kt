package io.github.stream29.kodex.agentstorage.contract.ext

import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCommitType
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.IndexedAgentCommit
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.LlmRequestMeta
import io.github.stream29.kodex.agentstorage.contract.KodexAgentStorage
import io.github.stream29.kodex.agentstorage.contract.RevertClock
import io.github.stream29.kodex.agentstorage.inmemory.InMemoryKodexAgentStorage
import kotlin.test.assertEquals
import kotlin.test.assertNull

private suspend fun KodexAgentStorage.latestResponseMetaAt(visibleIndex: Int): LlmRequestMeta.Response? =
    if (visibleIndex < 0) null
    else getLastCommitsIn(0..visibleIndex, setOf(AgentCommitType.LlmRequestMetaResponse), limit = 1)
        .lastOrNull()
        ?.commit as? LlmRequestMeta.Response

val responseTpsSampleTest by testSuite {
    test("only a response in this Agent's visible history is returned") {
        val parent = InMemoryKodexAgentStorage.empty()
        val child = InMemoryKodexAgentStorage.empty()
        assertNull(parent.latestResponseMetaAt(-1))
        parent.appendFixture(LlmRequestMeta.Initialization())
        child.appendFixture(LlmRequestMeta.Response(totalTokens = 200, elapsedNanoseconds = 5, outputTokens = 17))
        assertNull(parent.latestResponseMetaAt(parent.latestIndex()))
        assertEquals(5L to 17L, child.latestResponseMetaAt(child.latestIndex())?.let { it.elapsedNanoseconds to it.outputTokens })

        val older = parent.appendFixture(LlmRequestMeta.Response(totalTokens = 200, elapsedNanoseconds = 15, outputTokens = 4))
        parent.appendFixture(LlmRequestMeta.Compaction(totalTokens = 90))
        val latest = parent.appendFixture(LlmRequestMeta.Response(totalTokens = 100, elapsedNanoseconds = 20, outputTokens = 0))
        parent.appendFixture(LlmRequestMeta.Usage(totalTokens = 101))
        assertEquals(15L to 4L, parent.latestResponseMetaAt(older)?.let { it.elapsedNanoseconds to it.outputTokens })
        assertEquals(20L to 0L, parent.latestResponseMetaAt(parent.latestIndex())?.let { it.elapsedNanoseconds to it.outputTokens })
        val (_, frontier) = parent.beginTurn()
        parent.revertTo(frontier.revertClock, frontier.turnClock, latest - 1)
        assertEquals(15L to 4L, parent.latestResponseMetaAt(parent.latestIndex())?.let { it.elapsedNanoseconds to it.outputTokens })
    }

    test("lookup uses a single reverse range query limited to one response") {
        val storage = InMemoryKodexAgentStorage.empty()
        storage.appendFixture(LlmRequestMeta.Response(totalTokens = 100, elapsedNanoseconds = 20, outputTokens = 3))
        var queries = 0
        val observed = object : KodexAgentStorage by storage {
            override suspend fun getLastCommitsIn(
                range: IntRange,
                types: Set<AgentCommitType>,
                limit: Int,
                expectedRevertClock: RevertClock?,
            ): List<IndexedAgentCommit> {
                queries++
                assertEquals(0..7, range)
                assertEquals(setOf(AgentCommitType.LlmRequestMetaResponse), types)
                assertEquals(1, limit)
                return storage.getLastCommitsIn(range, types, limit, expectedRevertClock)
            }
        }
        assertEquals(20L to 3L, observed.latestResponseMetaAt(7)?.let { it.elapsedNanoseconds to it.outputTokens })
        assertEquals(1, queries)
    }
}
