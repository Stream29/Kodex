package io.github.stream29.kodex.app.sessioncatalog

import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.acp.contract.AcpSessionId
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.app.sessioncatalog.contract.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.test.*
import kotlin.test.*

@OptIn(ExperimentalCoroutinesApi::class)
val unifiedCatalogViewModelTest by testSuite {
    test("Sessions expands only visible groups and pages after applying both switches") {
        runTest {
            val reads = CatalogReads()
            val actions = RecordingActions()
            createSessionGroupsViewModel(backgroundScope, reads, actions).use { vm ->
                backgroundScope.launch { vm.observeGroups(flowOf(null)) { throw it } }
                for ((archive, scheduled, expected) in combinations) {
                    vm.setShowArchived(archive)
                    vm.setShowScheduled(scheduled)
                    runCurrent()
                    assertEquals(expected, vm.state.value.visibleGroups.orEmpty().size)
                    assertTrue(reads.groupQueries.takeLast(minOf(2, expected)).all {
                        it.includeArchived == archive && it.includeScheduled == scheduled && it.limit == 5
                    })
                }
                val key = SessionGroupKey("env", "/default")
                if (!vm.state.value.isDirectoryExpanded(key, null)) vm.toggleGroup(key, null)
                runCurrent()
                assertEquals(listOf(BuiltIn, Acp), vm.state.value.visibleEntries(key).map { it.ref })
                vm.toggleLimit(key)
                runCurrent()
                assertNull(reads.groupQueries.last { it.cwd == key.cwd }.limit)
                vm.open(BuiltIn)
                vm.open(Acp)
                vm.rename(Acp)
                vm.setArchived(BuiltIn, true)
                vm.requestDelete(Acp)
                assertFalse(actions.calls.any { it.first == "delete" })
                reads.entries = reads.entries.map { if (it.ref == Acp) it.copy(running = false) else it }
                reads.signal.value++
                runCurrent()
                vm.requestDelete(Acp)
                vm.requestNewSession(key.environmentId, key.cwd)
                assertEquals(listOf("open" to BuiltIn, "open" to Acp, "rename" to Acp,
                    "archive:true" to BuiltIn, "delete" to Acp), actions.calls)
                assertEquals("env" to "/default", actions.creation)
            }
            runCurrent()
            assertEquals(0, reads.signal.subscriptionCount.value)
        }
    }

    test("Tasks retains four ordered groups, precedence and independent running/offline markers") {
        runTest {
            val reads = CatalogReads()
            createTasksCatalogViewModel(backgroundScope, reads, RecordingActions()).use { vm ->
                backgroundScope.launch { vm.observeTasks { throw it } }
                for ((archive, scheduled, _) in combinations) {
                    vm.setShowArchived(archive)
                    vm.setShowScheduled(scheduled)
                    runCurrent()
                    assertEquals(UnifiedTasksQuery(archive, scheduled), reads.taskQueries.last())
                    val groups = assertNotNull(vm.state.value.groups)
                    assertEquals(listOf("Awaiting reply", "Running", "Awaiting event", "Idle"), groups.map { it.title })
                    val awaiting = groups.first().rows.single()
                    assertEquals(Acp, awaiting.ref)
                    assertTrue(awaiting.running && awaiting.offline && awaiting.hasPendingAsk)
                    assertEquals(reads.entries.count { (!it.archived || archive) && (!it.hasSchedule || scheduled) },
                        groups.sumOf { it.rows.size })
                }
            }
        }
    }

    test("Tasks rereads on reconnect even when the returned nonce did not change") {
        runTest {
            val reads = CatalogReads()
            reads.nonces = flow {
                emit(7L)
                if (++reads.subscriptions == 1) error("offline")
                awaitCancellation()
            }
            val failures = mutableListOf<String?>()
            createTasksCatalogViewModel(backgroundScope, reads, RecordingActions()).use { vm ->
                backgroundScope.launch { vm.observeTasks { failures += it.message } }
                runCurrent()
                assertEquals(listOf<String?>("offline"), failures)
                reads.entries = emptyList()
                advanceTimeBy(1_000)
                runCurrent()
                assertEquals(2, reads.subscriptions)
                assertTrue(assertNotNull(vm.state.value.groups).all { it.rows.isEmpty() })
            }
        }
    }

    test("removing the last schedule returns the session to both default catalogs without changing filters") {
        runTest {
            val reads = CatalogReads()
            val actions = RecordingActions()
            createSessionGroupsViewModel(backgroundScope, reads, actions).use { sessions ->
                createTasksCatalogViewModel(backgroundScope, reads, actions).use { tasks ->
                    backgroundScope.launch { sessions.observeGroups(flowOf(null)) { throw it } }
                    backgroundScope.launch { tasks.observeTasks { throw it } }
                    runCurrent()
                    assertTrue(tasks.state.value.groups.orEmpty().flatMap { it.rows }.none { it.cwd == "/scheduled" })
                    assertTrue(sessions.state.value.visibleGroups.orEmpty().none { it.cwd == "/scheduled" })
                    reads.entries = reads.entries.map { if (it.cwd == "/scheduled") it.copy(hasSchedule = false) else it }
                    reads.signal.value++
                    runCurrent()
                    assertTrue(tasks.state.value.groups.orEmpty().flatMap { it.rows }.any { it.cwd == "/scheduled" })
                    assertTrue(sessions.state.value.visibleGroups.orEmpty().any { it.cwd == "/scheduled" })
                    assertFalse(tasks.state.value.showScheduled)
                    assertFalse(sessions.state.value.showScheduled)
                }
            }
        }
    }

    test("Sessions mounts one signal, retains local choices and keeps equal paths on different daemons distinct") {
        runTest {
            val reads = CatalogReads()
            val otherRef = SessionRef.BuiltIn(AgentId(9))
            reads.entries = reads.entries.take(1) + entry(otherRef, "/default", TaskSessionStatus.Idle)
                .copy(environmentId = "other")
            val first = SessionGroupKey("env", "/default")
            val second = SessionGroupKey("other", "/default")
            val focus = MutableStateFlow<SessionGroupFocus?>(null)
            createSessionGroupsViewModel(backgroundScope, reads, RecordingActions()).use { vm ->
                val observer = backgroundScope.launch { vm.observeGroups(focus) { throw it } }
                runCurrent()
                assertEquals(1, reads.signal.subscriptionCount.value)
                assertEquals(BuiltIn, vm.state.value.visibleEntries(first).single().ref)
                assertEquals(otherRef, vm.state.value.visibleEntries(second).single().ref)
                vm.toggleGroup(first, null)
                runCurrent()
                assertTrue(vm.state.value.visibleEntries(first).isEmpty())
                observer.cancelAndJoin()
                assertEquals(0, reads.signal.subscriptionCount.value)
                assertEquals(otherRef, vm.state.value.visibleEntries(second).single().ref)
                focus.value = SessionGroupFocus(first, BuiltIn)
                backgroundScope.launch { vm.observeGroups(focus) { throw it } }
                runCurrent()
                assertEquals(1, reads.signal.subscriptionCount.value)
                assertFalse(vm.state.value.isDirectoryExpanded(first, focus.value))
                assertEquals(otherRef, vm.state.value.visibleEntries(second).single().ref)
            }
        }
    }
}

private val BuiltIn = SessionRef.BuiltIn(AgentId(1))
private val Acp = SessionRef.Acp(AcpSessionId(1))
private val combinations = listOf(Triple(false, false, 1), Triple(true, false, 2),
    Triple(false, true, 2), Triple(true, true, 4))

private class CatalogReads : SessionGroupReads {
    override val environments = defaultSessionCatalogEnvironmentsState()
    val signal = MutableStateFlow(0L)
    var nonces: Flow<Long> = signal
    var subscriptions = 0
    val groupQueries = mutableListOf<UnifiedSessionGroupQuery>()
    val taskQueries = mutableListOf<UnifiedTasksQuery>()
    var entries = listOf(
        entry(BuiltIn, "/default", TaskSessionStatus.Running),
        entry(Acp, "/default", TaskSessionStatus.AwaitingReply),
        entry(SessionRef.BuiltIn(AgentId(2)), "/archived", TaskSessionStatus.Idle, archived = true),
        entry(SessionRef.BuiltIn(AgentId(3)), "/scheduled", TaskSessionStatus.AwaitingEvent, scheduled = true),
        entry(SessionRef.BuiltIn(AgentId(4)), "/both", TaskSessionStatus.Idle, archived = true, scheduled = true),
    )

    override fun unifiedSessionCatalogNonce() = nonces
    override suspend fun listSessionGroups() = entries.groupBy { SessionGroupKey(it.environmentId, it.cwd) }.map { (key, rows) ->
        UnifiedSessionGroupSummary(key.environmentId, key.cwd, null, rows.any { it.running },
            rows.any { !it.archived && !it.hasSchedule }, rows.any { it.archived && !it.hasSchedule },
            rows.any { !it.archived && it.hasSchedule }, rows.any { it.archived && it.hasSchedule })
    }
    override suspend fun listSessionsInGroup(query: UnifiedSessionGroupQuery): UnifiedSessionGroupPage {
        groupQueries += query
        val rows = visible(query.includeArchived, query.includeScheduled).filter {
            it.cwd == query.cwd && it.environmentId == query.environmentId
        }
        val page = rows.take(query.limit ?: rows.size)
        return UnifiedSessionGroupPage(query.environmentId, page, rows.size - page.size)
    }
    override suspend fun listTaskSessions(query: UnifiedTasksQuery): UnifiedTasksSnapshot {
        taskQueries += query
        return UnifiedTasksSnapshot(visible(query.includeArchived, query.includeScheduled))
    }

    private fun visible(archive: Boolean, scheduled: Boolean) =
        entries.filter { (archive || !it.archived) && (scheduled || !it.hasSchedule) }
}

private fun entry(ref: SessionRef, cwd: String, status: TaskSessionStatus, archived: Boolean = false, scheduled: Boolean = false) =
    UnifiedSessionEntry(ref, null, cwd, "env", archived, scheduled,
        status == TaskSessionStatus.Running || status == TaskSessionStatus.AwaitingReply,
        status == TaskSessionStatus.AwaitingReply, status == TaskSessionStatus.AwaitingEvent, status, ref != Acp, null, null)

private class RecordingActions : SessionGroupActions {
    val calls = mutableListOf<Pair<String, SessionRef>>()
    var creation: Pair<String?, String?>? = null
    override suspend fun open(row: SessionCatalogRow) { calls += "open" to row.ref }
    override suspend fun rename(row: SessionCatalogRow) { calls += "rename" to row.ref }
    override suspend fun setArchived(ref: SessionRef, archived: Boolean) { calls += "archive:$archived" to ref }
    override suspend fun requestDelete(row: SessionCatalogRow) { calls += "delete" to row.ref }
    override suspend fun requestNewSession(environmentId: String?, cwd: String?) { creation = environmentId to cwd }
}
