package io.github.stream29.kodex.app.sessioncatalog

import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.SessionLifecycle
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.SessionLifecycleKind
import io.github.stream29.kodex.app.sessioncatalog.contract.*
import io.github.stream29.kodex.env.protocol.EnvironmentCapabilities
import io.github.stream29.kodex.env.protocol.EnvironmentDescriptor
import io.github.stream29.kodex.env.protocol.EnvironmentId
import io.github.stream29.kodex.env.protocol.EnvironmentStatus
import io.github.stream29.kodex.env.protocol.OsPlatform
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.test.*
import kotlin.test.*
import kotlin.time.Instant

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
                val visible = vm.state.value.visibleEntries(key)
                assertEquals(listOf(BuiltIn, Acp), visible.map { it.rootAgentId })
                assertEquals(listOf(SessionRunnerKind.Responses, SessionRunnerKind.Acp), visible.map { it.runnerKind })
                assertEquals(listOf(null, "client-1"), visible.map { it.clientConfigId })
                for (limit in listOf(30, 55, 5)) {
                    val headsBefore = reads.groupHeadQueries
                    val pagesBefore = reads.groupQueries.size
                    if (limit > 5) vm.showMore(key) else vm.showLess(key)
                    assertEquals(visible, vm.state.value.visibleEntries(key))
                    runCurrent()
                    if (limit > 5) {
                        assertEquals(limit, reads.groupQueries.last { it.cwd == key.cwd }.limit)
                    } else {
                        assertEquals(headsBefore, reads.groupHeadQueries, "showLess must not re-query session groups")
                        assertEquals(pagesBefore, reads.groupQueries.size, "showLess must not re-query group pages")
                        assertEquals(5, vm.state.value.pageLimit(key))
                    }
                }
                assertTrue(reads.groupQueries.all { it.limit != null })
                vm.open(BuiltIn)
                vm.open(Acp)
                vm.rename(Acp)
                vm.setArchived(BuiltIn, true)
                // Scheduled session rejects archive at the catalog owner gate.
                val scheduledKey = SessionGroupKey("env", "/scheduled")
                if (!vm.state.value.isDirectoryExpanded(scheduledKey, null)) vm.toggleGroup(scheduledKey, null)
                runCurrent()
                assertTrue(vm.state.value.visibleEntries(scheduledKey).single().awaitingEvent)
                vm.setArchived(AgentId(3), true)
                vm.requestDelete(Acp)
                assertFalse(actions.calls.any { it.first == "delete" })
                reads.entries = reads.entries.map { if (it.rootAgentId == Acp) it.copy(running = false) else it }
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

    test("Tasks retains five ordered groups, precedence and independent running/error/offline markers") {
        runTest {
            val reads = CatalogReads()
            createTasksCatalogViewModel(backgroundScope, reads, RecordingActions()).use { vm ->
                backgroundScope.launch { vm.observeTasks { throw it } }
                for ((archive, scheduled, _) in combinations) {
                    vm.setShowArchived(archive)
                    vm.setShowScheduled(scheduled)
                    runCurrent()
                    assertEquals(UnifiedTasksQuery(archive, scheduled, idleLimit = 20), reads.taskQueries.last())
                    val groups = assertNotNull(vm.state.value.groups)
                    assertEquals(listOf("Awaiting reply", "Running", "Awaiting event", "Error", "Idle"), groups.map { it.title })
                    val awaiting = groups.first().rows.single()
                    assertEquals(Acp, awaiting.rootAgentId)
                    assertEquals(SessionRunnerKind.Acp, awaiting.runnerKind)
                    assertEquals("client-1", awaiting.clientConfigId)
                    assertTrue(awaiting.running && awaiting.offline && awaiting.hasPendingAsk)
                    assertEquals(reads.entries.count { entry ->
                        when (entry.lifecycle.kind) {
                            SessionLifecycleKind.Active -> true
                            SessionLifecycleKind.Archived -> archive
                            SessionLifecycleKind.Scheduled -> scheduled
                        }
                    }, groups.sumOf { it.rows.size })
                }
            }
        }
    }

    test("Sessions and Tasks wait for the first G87 frame and unmount independently") {
        runTest {
            val reads = CatalogReads()
            val broadcasts = MutableSharedFlow<Long>()
            reads.nonces = broadcasts
            val actions = RecordingActions()
            createSessionGroupsViewModel(backgroundScope, reads, actions).use { sessions ->
                createTasksCatalogViewModel(backgroundScope, reads, actions).use { tasks ->
                    backgroundScope.launch { sessions.observeGroups(flowOf(null)) { throw it } }
                    val taskObserver = backgroundScope.launch { tasks.observeTasks { throw it } }
                    runCurrent()
                    assertEquals(2, broadcasts.subscriptionCount.value)
                    sessions.setShowArchived(true)
                    sessions.refresh()
                    tasks.setShowArchived(true)
                    tasks.refresh()
                    runCurrent()
                    assertNull(sessions.state.value.groups)
                    assertNull(tasks.state.value.groups)
                    assertEquals(0, reads.groupHeadQueries)
                    assertTrue(reads.taskQueries.isEmpty())

                    broadcasts.emit(0L)
                    runCurrent()
                    assertEquals(1, reads.groupHeadQueries)
                    assertTrue(assertNotNull(sessions.state.value.visibleGroups).any { it.cwd == "/archived" })
                    assertEquals(listOf(UnifiedTasksQuery(includeArchived = true, idleLimit = 20)), reads.taskQueries)

                    taskObserver.cancelAndJoin()
                    assertEquals(1, broadcasts.subscriptionCount.value)
                    reads.entries = emptyList()
                    broadcasts.emit(0L)
                    runCurrent()
                    assertEquals(emptyList(), sessions.state.value.visibleGroups)
                    assertEquals(1, reads.taskQueries.size)
                }
            }
            runCurrent()
            assertEquals(0, broadcasts.subscriptionCount.value)
        }
    }

    test("Tasks rereads equal reconnect frames on the same transport subscription") {
        runTest {
            val reads = CatalogReads()
            val frames = MutableSharedFlow<Long>()
            reads.nonces = frames.onSubscription { reads.subscriptions++; emit(7L) }
            createTasksCatalogViewModel(backgroundScope, reads, RecordingActions()).use { vm ->
                backgroundScope.launch { vm.observeTasks { throw it } }
                runCurrent()
                reads.entries = emptyList()
                frames.emit(7L)
                runCurrent()
                assertTrue(assertNotNull(vm.state.value.groups).all { it.rows.isEmpty() })
                reads.entries = listOf(entry(BuiltIn, "/default", TaskSessionStatus.Idle))
                frames.emit(7L)
                runCurrent()
                assertEquals(1, reads.subscriptions)
                assertEquals(BuiltIn, assertNotNull(vm.state.value.groups).last().rows.single().rootAgentId)
            }
        }
    }

    test("Tasks cancels a superseded read before applying the latest invalidation") {
        runTest {
            val reads = CatalogReads()
            val broadcasts = MutableSharedFlow<Long>()
            reads.nonces = broadcasts
            var cancelled = false
            reads.beforeReturningTasks = {
                if (reads.taskQueries.size == 1) try { awaitCancellation() } finally { cancelled = true }
            }
            createTasksCatalogViewModel(backgroundScope, reads, RecordingActions()).use { vm ->
                backgroundScope.launch { vm.observeTasks { throw it } }
                runCurrent()
                broadcasts.emit(9L)
                runCurrent()
                assertEquals(1, reads.taskQueries.size)
                assertNull(vm.state.value.groups)

                reads.entries = emptyList()
                broadcasts.emit(9L)
                runCurrent()
                assertTrue(cancelled)
                assertEquals(2, reads.taskQueries.size)
                assertTrue(assertNotNull(vm.state.value.groups).all { it.rows.isEmpty() })
            }
        }
    }

    test("Tasks increments only the Idle budget and preserves rows while filters or pages load") {
        runTest {
            val reads = CatalogReads()
            reads.entries = listOf(entry(BuiltIn, "/active", TaskSessionStatus.Running)) +
                (10..79).map { entry(AgentId(it), "/idle", TaskSessionStatus.Idle) }
            createTasksCatalogViewModel(backgroundScope, reads, RecordingActions()).use { vm ->
                backgroundScope.launch { vm.observeTasks { throw it } }
                runCurrent()
                assertEquals(20, reads.taskQueries.single().idleLimit)
                assertEquals(50, vm.state.value.hiddenIdleCount)
                val changes = listOf<Pair<() -> Unit, Int>>(
                    vm::showMoreIdle to 45, vm::showMoreIdle to 70,
                    { vm.setShowArchived(true) } to 70, { vm.setShowScheduled(true) } to 70,
                    vm::showLessIdle to 20,
                )
                for ((change, expected) in changes) {
                    val previous = assertNotNull(vm.state.value.groups)
                    val pending = CompletableDeferred<Unit>()
                    reads.beforeReturningTasks = { pending.await() }
                    change()
                    runCurrent()
                    assertSame(previous, vm.state.value.groups)
                    assertEquals(expected, reads.taskQueries.last().idleLimit)
                    pending.complete(Unit)
                    runCurrent()
                    assertEquals(expected, vm.state.value.groups?.last()?.rows?.size)
                    assertEquals(70 - expected, vm.state.value.hiddenIdleCount)
                    assertEquals(BuiltIn, vm.state.value.groups?.get(1)?.rows?.single()?.rootAgentId)
                }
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
                    reads.entries = reads.entries.map { if (it.cwd == "/scheduled") it.copy(lifecycle = SessionLifecycle.Active) else it }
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
            val otherId = AgentId(9)
            reads.entries = reads.entries.take(1) + entry(otherId, "/default", TaskSessionStatus.Idle)
                .copy(environmentId = "other")
            val first = SessionGroupKey("env", "/default")
            val second = SessionGroupKey("other", "/default")
            val focus = MutableStateFlow<SessionGroupFocus?>(null)
            createSessionGroupsViewModel(backgroundScope, reads, RecordingActions()).use { vm ->
                val observer = backgroundScope.launch { vm.observeGroups(focus) { throw it } }
                runCurrent()
                assertEquals(1, reads.signal.subscriptionCount.value)
                assertEquals(BuiltIn, vm.state.value.visibleEntries(first).single().rootAgentId)
                assertEquals(otherId, vm.state.value.visibleEntries(second).single().rootAgentId)
                vm.toggleGroup(first, null)
                runCurrent()
                assertTrue(vm.state.value.visibleEntries(first).isEmpty())
                observer.cancelAndJoin()
                assertEquals(0, reads.signal.subscriptionCount.value)
                assertEquals(otherId, vm.state.value.visibleEntries(second).single().rootAgentId)
                focus.value = SessionGroupFocus(first, BuiltIn)
                backgroundScope.launch { vm.observeGroups(focus) { throw it } }
                runCurrent()
                assertEquals(1, reads.signal.subscriptionCount.value)
                assertFalse(vm.state.value.isDirectoryExpanded(first, focus.value))
                assertEquals(otherId, vm.state.value.visibleEntries(second).single().rootAgentId)
            }
        }
    }

    test("Tasks toggles environment expansion per (status, environmentId) and preserves it across filters and reloads") {
        runTest {
            val reads = CatalogReads()
            val idleMac = AgentId(21)
            val runningLinux = AgentId(22)
            reads.entries = listOf(
                entry(BuiltIn, "/work/BuildKodex", TaskSessionStatus.Running).copy(environmentId = "macbook"),
                entry(idleMac, "/work/BuildKodex", TaskSessionStatus.Idle).copy(environmentId = "macbook"),
                entry(runningLinux, "/work/BuildKodex", TaskSessionStatus.Running).copy(environmentId = "thinkpad"),
                entry(AgentId(23), "/work/BuildKodex", TaskSessionStatus.Idle, lifecycle = SessionLifecycle.Archived(Instant.DISTANT_PAST))
                    .copy(environmentId = "macbook"),
                entry(AgentId(24), "/work/BuildKodex", TaskSessionStatus.AwaitingEvent, lifecycle = SessionLifecycle.Scheduled)
                    .copy(environmentId = "macbook"),
            )
            val runningMacKey = TaskEnvironmentKey(TaskSessionStatus.Running, "macbook")
            val idleMacKey = TaskEnvironmentKey(TaskSessionStatus.Idle, "macbook")
            val runningLinuxKey = TaskEnvironmentKey(TaskSessionStatus.Running, "thinkpad")
            createTasksCatalogViewModel(backgroundScope, reads, RecordingActions()).use { vm ->
                backgroundScope.launch { vm.observeTasks { throw it } }
                runCurrent()
                val initialQueries = reads.taskQueries.size
                assertTrue(vm.state.value.isEnvironmentExpanded(runningMacKey))
                assertTrue(vm.state.value.isEnvironmentExpanded(idleMacKey))
                assertTrue(vm.state.value.isEnvironmentExpanded(runningLinuxKey))

                vm.toggleEnvironment(runningMacKey)
                runCurrent()
                assertEquals(initialQueries, reads.taskQueries.size, "Toggling local expansion must not re-query tasks")
                assertFalse(vm.state.value.isEnvironmentExpanded(runningMacKey))
                assertTrue(vm.state.value.isEnvironmentExpanded(idleMacKey))
                assertTrue(vm.state.value.isEnvironmentExpanded(runningLinuxKey))

                vm.setShowArchived(true)
                runCurrent()
                assertFalse(vm.state.value.isEnvironmentExpanded(runningMacKey))
                assertTrue(vm.state.value.isEnvironmentExpanded(idleMacKey))

                vm.setShowScheduled(true)
                runCurrent()
                assertFalse(vm.state.value.isEnvironmentExpanded(runningMacKey))
                assertTrue(vm.state.value.isEnvironmentExpanded(idleMacKey))

                reads.signal.value++
                runCurrent()
                assertFalse(vm.state.value.isEnvironmentExpanded(runningMacKey))
                assertTrue(vm.state.value.isEnvironmentExpanded(idleMacKey))

                vm.toggleEnvironment(runningMacKey)
                runCurrent()
                assertTrue(vm.state.value.isEnvironmentExpanded(runningMacKey))
            }
        }
    }

    test("running transitions hide and restore visibleUpdatedAt on reload while keeping raw updatedAt and order") {
        runTest {
            val t1 = Instant.parse("2026-12-09T10:00:00Z")
            val t2 = Instant.parse("2026-12-09T10:05:00Z")
            val reads = CatalogReads()
            reads.entries = listOf(
                entry(BuiltIn, "/default", TaskSessionStatus.Idle).copy(running = false, updatedAt = t1),
                entry(Acp, "/default", TaskSessionStatus.AwaitingReply, runnerKind = SessionRunnerKind.Acp, clientConfigId = "client-1")
                    .copy(running = true, hasPendingAsk = true, updatedAt = t1),
            )
            val key = SessionGroupKey("env", "/default")
            createSessionGroupsViewModel(backgroundScope, reads, RecordingActions()).use { sessions ->
                createTasksCatalogViewModel(backgroundScope, reads, RecordingActions()).use { tasks ->
                    backgroundScope.launch { sessions.observeGroups(flowOf(null)) { throw it } }
                    backgroundScope.launch { tasks.observeTasks { throw it } }
                    runCurrent()

                    fun sessionRow(id: AgentId) = sessions.state.value.visibleEntries(key).single { it.rootAgentId == id }
                    fun taskRow(id: AgentId) = tasks.state.value.groups.orEmpty().flatMap { it.rows }.single { it.rootAgentId == id }

                    assertEquals(t1, sessionRow(BuiltIn).visibleUpdatedAt)
                    assertEquals(t1, taskRow(BuiltIn).visibleUpdatedAt)
                    // AwaitingReply with running=true still hides visibleUpdatedAt while keeping raw updatedAt.
                    assertNull(sessionRow(Acp).visibleUpdatedAt)
                    assertNull(taskRow(Acp).visibleUpdatedAt)
                    assertEquals(t1, sessionRow(Acp).updatedAt)
                    assertEquals(t1, taskRow(Acp).updatedAt)

                    // BuiltIn starts running; Acp stops running while still AwaitingReply (updatedAt advances to t2).
                    reads.entries = listOf(
                        entry(BuiltIn, "/default", TaskSessionStatus.Running).copy(running = true, updatedAt = t1),
                        entry(Acp, "/default", TaskSessionStatus.AwaitingReply, runnerKind = SessionRunnerKind.Acp, clientConfigId = "client-1")
                            .copy(running = false, hasPendingAsk = true, updatedAt = t2),
                    )
                    reads.signal.value++
                    runCurrent()

                    assertEquals(listOf(BuiltIn, Acp), sessions.state.value.visibleEntries(key).map { it.rootAgentId })
                    assertNull(sessionRow(BuiltIn).visibleUpdatedAt)
                    assertNull(taskRow(BuiltIn).visibleUpdatedAt)
                    assertEquals(t1, sessionRow(BuiltIn).updatedAt)
                    assertEquals(t2, sessionRow(Acp).visibleUpdatedAt)
                    assertEquals(t2, taskRow(Acp).visibleUpdatedAt)

                    // BuiltIn stops with latest timestamp t2 -> restores visibleUpdatedAt to t2.
                    reads.entries = reads.entries.map {
                        if (it.rootAgentId == BuiltIn) it.copy(running = false, updatedAt = t2) else it
                    }
                    reads.signal.value++
                    runCurrent()

                    assertEquals(t2, sessionRow(BuiltIn).visibleUpdatedAt)
                    assertEquals(t2, taskRow(BuiltIn).visibleUpdatedAt)
                }
            }
        }
    }

    test("collapse, showLess, and focus changes within expanded groups perform zero network reads while G87 still refreshes") {
        runTest {
            val reads = CatalogReads()
            reads.entries = (1..8).map { index ->
                entry(AgentId(index), "/alpha", TaskSessionStatus.Idle)
            } + listOf(
                entry(AgentId(20), "/beta", TaskSessionStatus.Idle),
                entry(AgentId(30), "/gamma", TaskSessionStatus.Idle),
            )
            val alpha = SessionGroupKey("env", "/alpha")
            val beta = SessionGroupKey("env", "/beta")
            val focus = MutableStateFlow<SessionGroupFocus?>(SessionGroupFocus(alpha, AgentId(1)))
            createSessionGroupsViewModel(backgroundScope, reads, RecordingActions()).use { vm ->
                backgroundScope.launch { vm.observeGroups(focus) { throw it } }
                runCurrent()
                assertEquals(5, vm.state.value.visibleEntries(alpha).size)
                assertEquals(1, vm.state.value.visibleEntries(beta).size)

                // Expand alpha page limit so showLess has real rows to cap locally.
                vm.showMore(alpha)
                runCurrent()
                assertEquals(8, vm.state.value.visibleEntries(alpha).size)

                val headsAfterExpand = reads.groupHeadQueries
                val pagesAfterExpand = reads.groupQueries.size

                // 1. showLess caps locally to 5 rows with 0 network requests.
                vm.showLess(alpha)
                runCurrent()
                assertEquals(5, vm.state.value.visibleEntries(alpha).size)
                assertEquals(5, vm.state.value.pageLimit(alpha))
                assertEquals(headsAfterExpand, reads.groupHeadQueries)
                assertEquals(pagesAfterExpand, reads.groupQueries.size)

                // 2. Switching focus.rootAgentId within the same expanded group triggers 0 network requests.
                focus.value = SessionGroupFocus(alpha, AgentId(2))
                runCurrent()
                focus.value = SessionGroupFocus(alpha, AgentId(3))
                runCurrent()
                assertEquals(headsAfterExpand, reads.groupHeadQueries)
                assertEquals(pagesAfterExpand, reads.groupQueries.size)

                // 3. Switching focus between two already-expanded groups triggers 0 network requests.
                focus.value = SessionGroupFocus(beta, AgentId(20))
                runCurrent()
                assertEquals(headsAfterExpand, reads.groupHeadQueries)
                assertEquals(pagesAfterExpand, reads.groupQueries.size)

                // 4. Collapsing a directory and collapsing an environment trigger 0 network requests.
                vm.toggleGroup(alpha, focus.value)
                runCurrent()
                assertTrue(vm.state.value.visibleEntries(alpha).isEmpty())
                assertEquals(headsAfterExpand, reads.groupHeadQueries)
                assertEquals(pagesAfterExpand, reads.groupQueries.size)

                vm.toggleEnvironment("env", focus.value)
                runCurrent()
                assertTrue(vm.state.value.pages.isEmpty())
                assertEquals(headsAfterExpand, reads.groupHeadQueries)
                assertEquals(pagesAfterExpand, reads.groupQueries.size)

                // 5. External G87 invalidation still refreshes normally.
                vm.toggleEnvironment("env", focus.value)
                runCurrent()
                reads.entries = reads.entries.filterNot { it.rootAgentId == AgentId(20) } +
                    entry(AgentId(21), "/beta", TaskSessionStatus.Idle)
                val headsBeforeSignal = reads.groupHeadQueries
                val pagesBeforeSignal = reads.groupQueries.size
                reads.signal.value++
                runCurrent()
                assertEquals(headsBeforeSignal + 1, reads.groupHeadQueries)
                assertTrue(reads.groupQueries.size > pagesBeforeSignal)
                assertEquals(listOf(AgentId(21)), vm.state.value.visibleEntries(beta).map { it.rootAgentId })
            }
        }
    }
}

private val BuiltIn = AgentId(1)
private val Acp = AgentId(101)
private val combinations = listOf(Triple(false, false, 1), Triple(true, false, 2),
    Triple(false, true, 2), Triple(true, true, 3))

private class CatalogReads : SessionGroupReads {
    override val environments = MutableStateFlow(listOf(onlineCatalogEnvironment("env")))
    val signal = MutableStateFlow(0L)
    var nonces: Flow<Long> = signal
    var subscriptions = 0
    var groupHeadQueries = 0
    val groupQueries = mutableListOf<UnifiedSessionGroupQuery>()
    val taskQueries = mutableListOf<UnifiedTasksQuery>()
    var beforeReturningTasks: suspend () -> Unit = {}
    var entries = listOf(
        entry(BuiltIn, "/default", TaskSessionStatus.Running),
        entry(Acp, "/default", TaskSessionStatus.AwaitingReply, runnerKind = SessionRunnerKind.Acp, clientConfigId = "client-1"),
        entry(AgentId(2), "/archived", TaskSessionStatus.Idle, lifecycle = SessionLifecycle.Archived(Instant.DISTANT_PAST)),
        entry(AgentId(3), "/scheduled", TaskSessionStatus.AwaitingEvent, lifecycle = SessionLifecycle.Scheduled),
    )

    override fun unifiedSessionCatalogNonce() = nonces
    override suspend fun listSessionGroups(): List<UnifiedSessionGroupSummary> {
        groupHeadQueries++
        return entries.groupBy { SessionGroupKey(it.environmentId, it.cwd) }.map { (key, rows) ->
            UnifiedSessionGroupSummary(
                environmentId = key.environmentId,
                cwd = key.cwd,
                partitions = rows.groupBy { it.lifecycle.kind }.mapValues { (_, partition) ->
                    UnifiedSessionGroupPartition(
                        hasRunning = partition.any { it.running },
                        hasError = partition.any { it.hasError },
                        latestUpdatedAt = partition.mapNotNull { it.updatedAt }.maxOrNull(),
                    )
                },
            )
        }
    }
    override suspend fun listSessionsInGroup(query: UnifiedSessionGroupQuery): UnifiedSessionGroupPage {
        groupQueries += query
        val rows = visible(query.includeArchived, query.includeScheduled).filter {
            it.cwd == query.cwd && it.environmentId == query.environmentId
        }
        val page = rows.take(checkNotNull(query.limit))
        return UnifiedSessionGroupPage(query.environmentId, page, rows.size - page.size)
    }
    override suspend fun listTaskSessions(query: UnifiedTasksQuery): UnifiedTasksSnapshot {
        taskQueries += query
        val (idle, active) = visible(query.includeArchived, query.includeScheduled).partition { it.taskStatus == TaskSessionStatus.Idle }
        val limit = checkNotNull(query.idleLimit)
        val snapshot = UnifiedTasksSnapshot(active + idle.take(limit), (idle.size - limit).coerceAtLeast(0))
        beforeReturningTasks()
        return snapshot
    }

    private fun visible(archive: Boolean, scheduled: Boolean) =
        entries.filter {
            when (it.lifecycle.kind) {
                SessionLifecycleKind.Active -> true
                SessionLifecycleKind.Archived -> archive
                SessionLifecycleKind.Scheduled -> scheduled
            }
        }
}

internal fun onlineCatalogEnvironment(id: String): EnvironmentDescriptor = EnvironmentDescriptor(
    environmentId = EnvironmentId(id),
    displayName = id,
    osPlatform = OsPlatform.Linux,
    hostname = id,
    capabilities = EnvironmentCapabilities(),
    status = EnvironmentStatus.Online,
)

private fun entry(
    rootAgentId: AgentId,
    cwd: String,
    status: TaskSessionStatus,
    lifecycle: SessionLifecycle = SessionLifecycle.Active,
    runnerKind: SessionRunnerKind = SessionRunnerKind.Responses,
    clientConfigId: String? = null,
) = UnifiedSessionEntry(
    rootAgentId = rootAgentId,
    runnerKind = runnerKind,
    name = null,
    cwd = cwd,
    environmentId = "env",
    lifecycle = lifecycle,
    running = status == TaskSessionStatus.Running || status == TaskSessionStatus.AwaitingReply,
    hasPendingAsk = status == TaskSessionStatus.AwaitingReply,
    awaitingEvent = status == TaskSessionStatus.AwaitingEvent,
    hasError = status == TaskSessionStatus.Error,
    environmentOnline = rootAgentId != Acp,
    createdAt = null,
    updatedAt = null,
    clientConfigId = clientConfigId,
)

private class RecordingActions : SessionGroupActions {
    val calls = mutableListOf<Pair<String, AgentId>>()
    var creation: Pair<String?, String?>? = null
    override suspend fun open(row: SessionCatalogRow) { calls += "open" to row.rootAgentId }
    override suspend fun rename(row: SessionCatalogRow) { calls += "rename" to row.rootAgentId }
    override suspend fun setArchived(rootAgentId: AgentId, archived: Boolean) {
        calls += "archive:$archived" to rootAgentId
    }
    override suspend fun requestDelete(row: SessionCatalogRow) { calls += "delete" to row.rootAgentId }
    override suspend fun requestNewSession(environmentId: String?, cwd: String?) { creation = environmentId to cwd }
}
