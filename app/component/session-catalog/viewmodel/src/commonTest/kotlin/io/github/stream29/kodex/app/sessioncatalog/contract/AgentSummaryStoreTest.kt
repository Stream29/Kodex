package io.github.stream29.kodex.app.sessioncatalog.contract

import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCwd
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.SessionLifecycle
import io.github.stream29.kodex.rpc.models.AgentStateValue
import io.github.stream29.kodex.rpc.models.SubagentsSnapshot
import io.github.stream29.kodex.rpc.models.SubagentSummary
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentProviderConfig
import io.github.stream29.kodex.openai.OpenAiModelId
import kotlinx.coroutines.launch
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.*
import kotlin.test.*
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Instant

class AgentSummaryStoreTest {
    private val root = AgentId(1)
    private val tab = Any()
    private val store = MemorySummaries()
    private val row = AgentSummary(root, root, Known(null), Known("first"), Known(AgentCwd("env", "/")),
        lifecycle = Known(SessionLifecycle.Active), running = true, hasPendingAsk = false)
    private val current get() = store.summaries.value.getValue(root)

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test fun collapseReusesPagesWithoutRepublishingDormantTabFacts() = runTest {
        val other = AgentId(2)
        val first = Key("env", "/a")
        val second = Key("env", "/b")
        val calls = mutableListOf<CatalogReadQuery>()
        val revisions = MutableSharedFlow<Long>(replay = 1).apply { tryEmit(1L) }
        val reads = object : SessionGroupReads {
            override val environments = defaultSessionCatalogEnvironmentsState()
            override fun unifiedSessionCatalogNonce() = revisions
            override suspend fun listTaskSessions(query: UnifiedTasksQuery) = error("unexpected task read")
            override suspend fun readCatalog(query: CatalogReadQuery): CatalogReadResult {
                calls += query
                fun page(key: Key) = UnifiedSessionGroupPage("env", listOf(UnifiedSessionEntry(
                    if (key == first) root else other, name = "old", cwd = key.cwd, environmentId = "env",
                    lifecycle = SessionLifecycle.Active, running = false, hasPendingAsk = false, awaitingEvent = true,
                    hasError = false, environmentOnline = true, createdAt = null, updatedAt = null,
                )), 0)
                if (query is CatalogReadQuery.GroupPage) return CatalogReadResult.GroupPage(page(second))
                val keys = listOf(first, second)
                return CatalogReadResult.View(keys.map { key ->
                    UnifiedSessionGroupSummary("env", key.cwd, mapOf(SessionLifecycle.Active.kind to
                        UnifiedSessionGroupPartition(false, false, null)))
                }, keys.map { Page(it, page(it)) })
            }
        }
        val actions = object : SessionGroupActions {
            override val store = this@AgentSummaryStoreTest.store
            override suspend fun open(rootAgentId: AgentId) = Unit
            override suspend fun rename(rootAgentId: AgentId) = Unit
            override suspend fun requestDelete(rootAgentId: AgentId) = Unit
            override suspend fun setArchived(rootAgentId: AgentId, archived: Boolean) = Unit
            override suspend fun requestNewSession(environmentId: String?, cwd: String?) = Unit
        }
        store.openTab(tab, row)
        val groups = createSessionGroupsViewModel(backgroundScope, reads, actions)
        val seen = mutableListOf<TaskSessionStatus?>()
        val subscription = store.subscribe { table -> table[root]?.let { seen += it.taskStatus() } }
        backgroundScope.launch { groups.observeGroups(MutableStateFlow(null)) { throw it } }
        runCurrent()
        val tasks = store.beginRead()
        store.beginRead().use { it.commit(listOf(row.copy(name = Known("new"), awaitingEvent = false, hasError = false))) }
        tasks.use { it.commit(listOf(row.copy(running = false, awaitingEvent = false, hasError = false)), "tasks") }
        groups.toggleGroup(second, null)
        runCurrent()
        assertEquals(1, calls.size)
        assertNull(store.summaries.value[other])
        groups.toggleGroup(second, null)
        runCurrent()
        assertEquals(2, calls.size)
        assertIs<CatalogReadQuery.GroupPage>(calls.last())
        assertEquals("new", current.displayTitle())
        assertEquals(TaskSessionStatus.Running, current.taskStatus())
        assertFalse(TaskSessionStatus.Idle in seen)
        assertNotNull(store.summaries.value[other])
        subscription.close()
        groups.close()
    }

    @Test fun repeatedStreamingFramesDoNotCopyTheSummaryTable() {
        store.openTab(tab, row)
        val binding = Any()
        store.bind(tab, binding)
        val frame = AgentSummary(root, running = true)
        store.live(tab, binding, frame)
        val table = store.summaries.value
        repeat(100) { store.live(tab, binding, frame.copy()) }
        assertSame(table, store.summaries.value)
    }

    @Test fun firstInactiveFrameOwnsRunningAcrossAbaDisconnectAndClose() {
        store.openTab(tab, row)
        val before = store.beginRead()
        val binding = Any()
        store.bind(tab, binding)
        assertEquals(true, current.running)
        for (active in listOf(false, true, false)) {
            store.live(tab, binding, AgentSummary(root, running = active))
            before.commit(listOf(row.copy(running = !active)), "catalog")
            assertEquals(active, current.running)
        }
        store.bind(tab, Any())
        store.live(tab, binding, AgentSummary(root, running = true))
        assertEquals(false, current.running)
        store.closeTab(tab)
        before.commit(listOf(row.copy(name = Known("after"), hasPendingAsk = true,
            lifecycle = Known(SessionLifecycle.Scheduled))), "catalog")
        before.close()
        assertEquals(false, current.running)
        assertTrue(current.hasSchedule)
        assertEquals(true, current.hasPendingAsk)
        assertEquals("after", current.displayTitle())
        store.beginRead().use { it.commit(listOf(row)) }
        assertEquals(true, current.running)
    }

    @Test fun coreNeverDerivesRunningOrNameAndOpenCannotUndoLocalReceipts() {
        store.openTab(tab, row)
        val open = store.beginRead()
        val archived = SessionLifecycle.Archived(Instant.fromEpochMilliseconds(1))
        store.rename(root, "confirmed")
        store.lifecycle(root, archived)
        open.commit(listOf(row.copy(running = false, hasPendingAsk = true)))
        open.close()
        assertEquals(false, current.running)
        val binding = Any()
        store.bind(tab, binding)
        val cwd = AgentCwd("other", "/moved")
        store.live(tab, binding, AgentSummary(root, name = Known("settings"), cwd = Known(cwd),
            durablePosition = AgentStateValue.Completed.Success, lifecycle = Known(SessionLifecycle.Active)))
        assertEquals(cwd, current.cwd?.value)
        assertEquals(AgentStateValue.Completed.Success, current.durablePosition)
        assertEquals(true, current.hasPendingAsk)
        assertTrue(current.archived)
        assertEquals("confirmed", current.displayTitle())
        assertEquals(false, current.running)
        store.beginRead().use { it.commit(listOf(row.copy(name = Known(null)))) }
        assertFalse(current.archived)
        assertEquals(Known(null), current.name)
        assertEquals(cwd, current.cwd?.value)
        assertEquals(true, current.running)
    }

    @Test fun missingKeepsItsParentAndLastTitleButReopenRejectsOldReads() {
        val child = AgentId(2)
        val childRow = AgentSummary(child, root, Known(root), Known("child"))
        store.openTab(tab, AgentSummary(child))
        store.beginRead().use { it.commit(listOf(row, childRow)) }
        val late = store.beginRead()
        store.missing(tab)
        late.commit(listOf(childRow.copy(name = Known("lost"))))
        assertEquals("child", store.summaries.value.getValue(child).displayTitle())
        assertEquals("first", current.displayTitle())
        store.closeTab(tab)
        assertTrue(store.summaries.value.isEmpty())
        store.openTab(Any(), AgentSummary(child))
        late.commit(listOf(childRow))
        late.close()
        assertNull(store.summaries.value.getValue(child).name)
    }

    @Test fun deletionFencesUnresolvedGrandchildrenUntilLastReadEvenAfterCancellation() {
        val grandchild = AgentId(3)
        val grandRow = AgentSummary(grandchild, root, Known(AgentId(2)), Known("grandchild"))
        store.openTab(tab, AgentSummary(grandchild))
        val slow = store.beginRead()
        val cancelled = store.beginRead()
        store.deleteRoot(root)
        cancelled.close()
        assertEquals(1, store.deletionCount)
        assertTrue(slow.commit(listOf(grandRow)).isEmpty())
        slow.close()
        assertEquals(0, store.deletionCount)
        assertTrue(cancelled.commit(listOf(grandRow)).isEmpty())
        assertNull(store.summaries.value.getValue(grandchild).name)
    }

    @Test fun catalogMembershipIsAUnionAndPartialReadsPreserveKnownExtras() {
        val created = Known(Instant.fromEpochMilliseconds(42))
        val older = store.beginRead()
        store.beginRead().use { it.commit(listOf(row.copy(name = Known("latest"))), "tasks") }
        older.commit(listOf(row.copy(createdAt = created)), "sessions")
        older.close()
        store.releaseCatalog("tasks")
        assertEquals("latest", current.displayTitle())
        assertEquals(created, current.createdAt)
        store.releaseCatalog("sessions")
        assertTrue(store.summaries.value.isEmpty())
    }

    @Test fun subagentOwnerRetainsTheNeighborhoodAndNeverClearsRootAskFromAChild() {
        val provider = AgentProviderConfig.Responses("test", OpenAiModelId("test"))
        val parent = SubagentSummary(root, null, root, "root", AgentCwd("test", "/"), provider,
            AgentStateValue.Empty, null, true, hasPendingAsk = true)
        val selected = parent.copy(agentId = AgentId(2), parentAgentId = root, name = "child")
        val child = selected.copy(agentId = AgentId(3), parentAgentId = selected.agentId)
        val snapshot = SubagentsSnapshot(listOf(child), parent, selected = selected)
        store.beginRead().use { it.subagents("sidebar", snapshot) }
        assertEquals(setOf(root, selected.agentId, child.agentId), store.summaries.value.keys)
        store.openTab(tab, AgentSummary(selected.agentId))
        val binding = Any()
        store.bind(tab, binding)
        store.live(tab, binding, AgentSummary(selected.agentId, cwd = Known(selected.cwd), hasPendingAsk = null))
        assertEquals(false, store.summaries.value.getValue(selected.agentId).hasPendingAsk)
        assertEquals(true, current.hasPendingAsk)
        store.releaseCatalog("sidebar")
        assertEquals(setOf(root, selected.agentId), store.summaries.value.keys)
        store.closeTab(tab)
        assertTrue(store.summaries.value.isEmpty())
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test fun replayDoesNotCancelOrDuplicateAndNewFramesCoalesce() = runTest {
        val revisions = MutableSharedFlow<Long>(replay = 1)
        revisions.emit(1L)
        val query = MutableStateFlow<String?>("a")
        val reads = mutableListOf<Pair<String, String?>>()
        val gate = CompletableDeferred<Unit>()
        val slot = observeQuery<String, String>(backgroundScope, query, revisions, 250.milliseconds,
            onFailure = { _, failure -> throw failure }) { key, _, previous ->
            reads += key to previous
            gate.await()
            key
        }
        runCurrent()
        for (i in 2L..5L) revisions.emit(i)
        runCurrent()
        assertEquals(1, reads.size)
        gate.complete(Unit)
        runCurrent()
        advanceTimeBy(250)
        runCurrent()
        assertEquals("a" to "a", reads.last())
        query.value = "b"
        runCurrent()
        advanceTimeBy(300)
        runCurrent()
        assertEquals(3, reads.size)
        slot.retry()
        runCurrent()
        assertEquals(4, reads.size)
        query.value = null
        runCurrent()
        revisions.emit(6L)
        runCurrent()
        assertEquals(4, reads.size)
        slot.close()
    }
}
