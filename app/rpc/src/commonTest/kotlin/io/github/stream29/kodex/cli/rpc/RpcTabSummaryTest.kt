package io.github.stream29.kodex.cli.rpc

import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCwd
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.SessionLifecycle
import io.github.stream29.kodex.app.sessioncatalog.contract.*
import io.github.stream29.kodex.rpc.models.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.test.*
import kotlin.test.*
import kotlin.time.Instant

private class TabBackend(val lookup: suspend (TabsQuery) -> TabsSnapshot) : SessionViewsBackend {
    var archives = 0
    override suspend fun readTabs(query: TabsQuery) = lookup(query)
    override suspend fun archiveSession(rootAgentId: AgentId): SessionArchiveReceipt {
        archives++
        return SessionArchiveReceipt(rootAgentId, SessionLifecycle.Archived(Instant.fromEpochMilliseconds(1)), true)
    }
    override suspend fun unarchiveSession(rootAgentId: AgentId) = SessionArchiveReceipt(rootAgentId, SessionLifecycle.Active, true)
    override suspend fun resumeAgent(agentId: AgentId) = error("unexpected resume")
    override suspend fun deleteSession(rootAgentId: AgentId) = true
    override suspend fun openBinding(agentId: AgentId, scope: CoroutineScope, onAgentRenamed: (String) -> Unit,
        invalidate: (Throwable) -> Unit): RpcSessionBinding = awaitCancellation()
    override suspend fun validateEnvironmentDirectory(environmentId: String, query: DirectoryQuery) = error("unexpected validation")
    override suspend fun spawnSession(request: SessionSpawnRequest) = error("unexpected spawn")
    override suspend fun admitFirstSubmit(agentId: AgentId, request: TurnControlRequests.Submit) = error("unexpected submit")
}

@OptIn(ExperimentalCoroutinesApi::class)
class RpcTabSummaryTest {
    private fun found(id: AgentId, parent: AgentId? = null) = TabLookup.Found(
        id, parent ?: id, parent, "title-${id.value}", AgentCwd("test", "/"),
        if (parent == null) SessionLifecycle.Active else null, AgentStateValue.Running(AgentStateValue.Empty),
    )

    @Test fun chunksAreSerialAndSupplementalParentsCannotReviveExplicitMissing() = runTest {
        val calls = mutableListOf<List<AgentId>>()
        val gate = CompletableDeferred<Unit>()
        val missing = AgentId(1)
        val parent = AgentId(99)
        val backend = TabBackend { query ->
            calls += query.agentIds
            gate.await()
            val rows = query.agentIds.map { id -> when (id.value) {
                1 -> TabLookup.NotFound(id)
                33 -> found(id, missing)
                else -> found(id, parent)
            } }
            TabsSnapshot(rows, listOf(found(parent), found(missing)))
        }
        val views = RpcSessionViews.createForTest(backgroundScope, backend, MutableSharedFlow(replay = 1))
        try {
            val tabs = (1..33).map { views.dormant(AgentId(it)) }
            runCurrent()
            assertEquals(listOf(32), calls.map { it.size })
            gate.complete(Unit)
            runCurrent()
            assertEquals(listOf(32, 1), calls.take(2).map { it.size })
            assertEquals(listOf(tabs.first()), views.refreshDormant(tabs))
            assertEquals("title-99", tabs[1].parentNameFlow.value)
            assertNull(tabs.last().parentNameFlow.value)
            assertTrue(calls.drop(2).none { missing in it })
        } finally { views.shutdown() }
    }

    @Test fun activatedMissingKeepsTitleAndDropsOutOfSubsequentRevisions() = runTest {
        val revisions = MutableSharedFlow<Long>(replay = 1)
        revisions.emit(1L)
        val id = AgentId(4)
        var calls = 0
        val backend = TabBackend {
            calls++
            TabsSnapshot(listOf(if (calls == 1) found(id) else TabLookup.NotFound(id)))
        }
        val views = RpcSessionViews.createForTest(backgroundScope, backend, revisions)
        try {
            val tab = views.openImmediate(id)
            runCurrent()
            assertEquals("title-4", tab.name.value)
            views.archiveSession(id)
            assertEquals(1, backend.archives)
            assertTrue(tab.sessionLifecycle.value is SessionLifecycle.Archived)
            views.unarchiveSession(id)
            assertEquals(SessionLifecycle.Active, tab.sessionLifecycle.value)
            revisions.emit(2L)
            advanceTimeBy(301)
            runCurrent()
            assertEquals(SessionViewStatus.Missing, tab.status.value)
            assertEquals("title-4", tab.name.value)
            revisions.emit(3L)
            advanceTimeBy(301)
            runCurrent()
            assertEquals(2, calls)
            views.releaseAgent(tab)
            assertTrue(views.summaries.summaries.value.isEmpty())
        } finally { views.shutdown() }
    }
}
