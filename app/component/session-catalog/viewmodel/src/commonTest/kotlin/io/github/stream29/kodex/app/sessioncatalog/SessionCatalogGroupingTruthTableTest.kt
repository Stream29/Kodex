@file:OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)

package io.github.stream29.kodex.app.sessioncatalog

import de.infix.testBalloon.framework.core.TestCompartment
import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCompletionOutcome
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.SessionLifecycle
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.SessionLifecycleKind
import io.github.stream29.kodex.app.sessioncatalog.contract.*
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlin.test.*
import kotlin.time.Instant

val sessionCatalogStateTruthTableTest by testSuite(compartment = { TestCompartment.Concurrent }) {
    test("visibleGroups exhaustive 28-case truth table recomputes visibility, running, error, and latestUpdatedAt from visible partitions only") {
        val flags = listOf(false, true)
        val tActive = Instant.parse("2026-12-01T00:00:00Z")
        val tScheduled = Instant.parse("2026-12-02T00:00:00Z")
        val tArchived = Instant.parse("2026-12-03T00:00:00Z")
        for (showArchived in flags) {
            for (showScheduled in flags) {
                for (hasActive in flags) {
                    for (hasScheduled in flags) {
                        for (hasArchived in flags) {
                            if (!hasActive && !hasScheduled && !hasArchived) continue
                            val partitions = buildMap {
                                if (hasActive) put(
                                    SessionLifecycleKind.Active,
                                    UnifiedSessionGroupPartition(hasRunning = false, hasError = false, latestUpdatedAt = tActive),
                                )
                                if (hasScheduled) put(
                                    SessionLifecycleKind.Scheduled,
                                    UnifiedSessionGroupPartition(hasRunning = false, hasError = true, latestUpdatedAt = tScheduled),
                                )
                                if (hasArchived) put(
                                    SessionLifecycleKind.Archived,
                                    UnifiedSessionGroupPartition(hasRunning = true, hasError = true, latestUpdatedAt = tArchived),
                                )
                            }
                            val summary = UnifiedSessionGroupSummary(
                                environmentId = "env",
                                cwd = "/repo",
                                partitions = partitions,
                            )
                            val state = SessionGroupsState(
                                groups = listOf(summary),
                                showArchived = showArchived,
                                showScheduled = showScheduled,
                            )
                            val expectedPartitions = partitions.filterKeys { kind ->
                                when (kind) {
                                    SessionLifecycleKind.Active -> true
                                    SessionLifecycleKind.Scheduled -> showScheduled
                                    SessionLifecycleKind.Archived -> showArchived
                                }
                            }
                            val visible = assertNotNull(state.visibleGroups)
                            if (expectedPartitions.isEmpty()) {
                                assertEquals(emptyList(), visible)
                            } else {
                                val actual = visible.single()
                                assertEquals(summary.copy(partitions = expectedPartitions), actual)
                                assertEquals(expectedPartitions.values.any { it.hasRunning }, actual.hasRunning)
                                assertEquals(expectedPartitions.values.any { it.hasError }, actual.hasError)
                                assertEquals(expectedPartitions.values.mapNotNull { it.latestUpdatedAt }.maxOrNull(), actual.latestUpdatedAt)
                            }
                        }
                    }
                }
            }
        }
    }

    test("environment and directory expansion precedence: manual override > focus > top-2 default") {
        val g1 = groupSummary("env-1", "/a")
        val g2 = groupSummary("env-1", "/b")
        val g3 = groupSummary("env-2", "/c")
        val g4 = groupSummary("env-3", "/d")
        val base = SessionGroupsState(groups = listOf(g1, g2, g3, g4))

        // Default: first 2 distinct environments (env-1, env-2) and first 2 directories (g1, g2).
        assertTrue(base.isEnvironmentExpanded("env-1", null))
        assertTrue(base.isEnvironmentExpanded("env-2", null))
        assertFalse(base.isEnvironmentExpanded("env-3", null))
        assertTrue(base.isDirectoryExpanded(g1.key, null))
        assertTrue(base.isDirectoryExpanded(g2.key, null))
        assertFalse(base.isDirectoryExpanded(g3.key, null))
        assertFalse(base.isDirectoryExpanded(g4.key, null))

        // Focus expands 3rd environment and 4th directory automatically.
        val focusOnG4 = SessionGroupFocus(g4.key, AgentId(40))
        assertTrue(base.isEnvironmentExpanded("env-3", focusOnG4))
        assertTrue(base.isDirectoryExpanded(g4.key, focusOnG4))

        // Explicit manual false overrides BOTH top-2 default AND active focus.
        val manualCollapsed = base.copy(
            manualEnvironmentExpansion = mapOf("env-1" to false, "env-3" to false),
            manualExpansion = mapOf(g1.key to false, g4.key to false),
        )
        assertFalse(manualCollapsed.isEnvironmentExpanded("env-1", null))
        assertFalse(manualCollapsed.isEnvironmentExpanded("env-3", focusOnG4))
        assertFalse(manualCollapsed.isDirectoryExpanded(g1.key, null))
        assertFalse(manualCollapsed.isDirectoryExpanded(g4.key, focusOnG4))

        // Explicit manual true expands outside top-2 without focus.
        val manualExpanded = base.copy(
            manualEnvironmentExpansion = mapOf("env-3" to true),
            manualExpansion = mapOf(g4.key to true),
        )
        assertTrue(manualExpanded.isEnvironmentExpanded("env-3", null))
        assertTrue(manualExpanded.isDirectoryExpanded(g4.key, null))
    }

    test("visibleEntries respects visibleGroups membership, lifecycle filters (not completionStatus), and page budget") {
        val visibleGroup = groupSummary("env", "/visible")
        val archivedOnlyGroup = UnifiedSessionGroupSummary(
            environmentId = "env",
            cwd = "/archived",
            partitions = mapOf(
                SessionLifecycleKind.Archived to UnifiedSessionGroupPartition(false, false, null),
            ),
        )
        val completedActiveRow = row(AgentId(1), "/visible", "env", completionStatus = AgentCompletionOutcome.Success)
        val rows7 = listOf(completedActiveRow) + (2..7).map { row(AgentId(it), "/visible", "env") }
        val archivedRows = listOf(row(AgentId(99), "/archived", "env", lifecycle = SessionLifecycle.Archived(Instant.DISTANT_PAST)))
        val state = SessionGroupsState(
            groups = listOf(visibleGroup, archivedOnlyGroup),
            pages = mapOf(
                visibleGroup.key to SessionGroupRows(rows7, hiddenCount = 2),
                archivedOnlyGroup.key to SessionGroupRows(archivedRows, hiddenCount = 0),
            ),
            showArchived = false,
        )
        // A completed Active session stays visible even when showArchived=false.
        assertEquals(rows7.take(5), state.visibleEntries(visibleGroup.key))
        assertEquals(emptyList(), state.visibleEntries(archivedOnlyGroup.key))

        val expanded = state.copy(pageLimits = mapOf(visibleGroup.key to 30), showArchived = true)
        assertEquals(rows7, expanded.visibleEntries(visibleGroup.key))
        assertEquals(archivedRows, expanded.visibleEntries(archivedOnlyGroup.key))
    }

    test("SessionCatalogRow projects its title and environment display label") {
        val uuid = "12345678-1234-5678-9abc-1234567890ab"
        assertEquals("Session 7", row(AgentId(7), "/r", "e", name = null).title)
        assertEquals("Session 7", row(AgentId(7), "/r", "e", name = "   ").title)
        assertEquals("My Session", row(AgentId(7), "/r", "e", name = "My Session").title)

        assertEquals("MacBook", row(AgentId(1), "/r", uuid, envDisplayName = "MacBook").environmentDisplayLabel)
        assertEquals("Unknown", row(AgentId(1), "/r", uuid, envDisplayName = "  ").environmentDisplayLabel)
        assertEquals("Unknown", row(AgentId(1), "/r", "workstation", envDisplayName = null).environmentDisplayLabel)
        assertEquals("Unknown", row(AgentId(1), "/r", "   ", envDisplayName = null).environmentDisplayLabel)
    }

    test("TasksCatalogState displays exact status titles across all five buckets and defaults all TaskEnvironmentKeys to expanded") {
        assertEquals(
            listOf(
                TaskSessionStatus.AwaitingReply to "Awaiting reply",
                TaskSessionStatus.Running to "Running",
                TaskSessionStatus.AwaitingEvent to "Awaiting event",
                TaskSessionStatus.Error to "Error",
                TaskSessionStatus.Idle to "Idle",
            ),
            TaskSessionStatus.entries.map { it to it.displayTitle },
        )
        val empty = TasksCatalogState()
        for (status in TaskSessionStatus.entries) {
            assertTrue(empty.isEnvironmentExpanded(TaskEnvironmentKey(status, "macbook")))
        }
    }
}

val sessionCatalogGroupingTruthTableTest by testSuite {

    test("Sessions sorts groups (non-null cwd first, latestUpdatedAt desc, env asc, cwd asc) and isolates env collapse") {
        runTest {
            val tOld = Instant.parse("2026-12-01T00:00:00Z")
            val tNew = Instant.parse("2026-12-10T00:00:00Z")
            val reads = GroupingReads(
                summaries = listOf(
                    groupSummary("env-b", null, latestUpdatedAt = tNew),
                    groupSummary("env-b", "/app", latestUpdatedAt = tOld),
                    groupSummary("env-a", "/app", latestUpdatedAt = tOld),
                    groupSummary("env-a", "/zeta", latestUpdatedAt = tNew),
                    groupSummary("env-a", "/alpha", latestUpdatedAt = tNew),
                    groupSummary("env-c", "/no-time", latestUpdatedAt = null),
                ),
                entries = listOf(
                    catalogEntry(AgentId(1), "env-a", "/alpha", tNew),
                    catalogEntry(AgentId(2), "env-a", "/zeta", tNew),
                    catalogEntry(AgentId(3), "env-a", "/app", tOld),
                    catalogEntry(AgentId(4), "env-b", "/app", tOld),
                ),
            )
            val actions = GroupingActions()
            createSessionGroupsViewModel(backgroundScope, reads, actions).use { vm ->
                backgroundScope.launch { vm.observeGroups(flowOf(null)) { throw it } }
                runCurrent()

                val ordered = assertNotNull(vm.state.value.visibleGroups).map { it.key }
                assertEquals(
                    listOf(
                        SessionGroupKey("env-a", "/alpha"),
                        SessionGroupKey("env-a", "/zeta"),
                        SessionGroupKey("env-a", "/app"),
                        SessionGroupKey("env-b", "/app"),
                        SessionGroupKey("env-c", "/no-time"),
                        SessionGroupKey("env-b", null),
                    ),
                    ordered,
                )

                // Initially only top-2 groups (env-a:/alpha, env-a:/zeta) are expanded and queried.
                assertEquals(
                    setOf(SessionGroupKey("env-a", "/alpha"), SessionGroupKey("env-a", "/zeta")),
                    vm.state.value.pages.keys,
                )

                // Collapsing env-a drops its pages without clearing per-directory manual expansion.
                vm.toggleGroup(SessionGroupKey("env-a", "/app"), null)
                runCurrent()
                assertTrue(SessionGroupKey("env-a", "/app") in vm.state.value.pages)

                val queriesBeforeCollapse = reads.pageQueries.size
                vm.toggleEnvironment("env-a", null)
                runCurrent()
                assertTrue(vm.state.value.pages.isEmpty())
                assertEquals(queriesBeforeCollapse, reads.pageQueries.size)

                // Re-expanding env-a restores the manually expanded /app group too.
                vm.toggleEnvironment("env-a", null)
                runCurrent()
                assertEquals(
                    setOf(
                        SessionGroupKey("env-a", "/alpha"),
                        SessionGroupKey("env-a", "/zeta"),
                        SessionGroupKey("env-a", "/app"),
                    ),
                    vm.state.value.pages.keys,
                )

                // Same cwd on different environments dispatches exact target keys for new session.
                vm.requestNewSession("env-a", "/app")
                vm.requestNewSession("env-b", "/app")
                assertEquals<List<Pair<String?, String?>>>(listOf("env-a" to "/app", "env-b" to "/app"), actions.creations)
            }
        }
    }

    val invalidPages = mapOf(
        "page environment" to UnifiedSessionGroupPage(
            "env-b", listOf(catalogEntry(AgentId(10), "env-a", "/app", null)), 0,
        ),
        "row environment" to UnifiedSessionGroupPage(
            "env-a", listOf(catalogEntry(AgentId(10), "env-b", "/app", null)), 0,
        ),
        "row directory" to UnifiedSessionGroupPage(
            "env-a", listOf(catalogEntry(AgentId(10), "env-a", "/wrong", null)), 0,
        ),
    )
    for ((mismatch, page) in invalidPages) {
        test("rejects a mismatched $mismatch without publishing the page") {
            runTest {
                val reads = GroupingReads(
                    summaries = listOf(groupSummary("env-a", "/app")),
                    entries = emptyList(),
                    pageOverride = page,
                )
                val failures = mutableListOf<Throwable>()
                createSessionGroupsViewModel(backgroundScope, reads, GroupingActions()).use { vm ->
                    backgroundScope.launch { vm.observeGroups(flowOf(null)) { failures += it } }
                    runCurrent()
                    assertEquals("env-a", reads.pageQueries.single().environmentId)
                    assertEquals("/app", reads.pageQueries.single().cwd)
                    assertIs<IllegalStateException>(failures.single())
                    assertTrue(vm.state.value.pages.isEmpty())
                }
            }
        }
    }

    test("Tasks isolates environment toggles across all five statuses without restarting G87") {
        runTest {
            val reads = GroupingReads(
                summaries = emptyList(),
                entries = listOf(
                    catalogEntry(AgentId(1), "mac", "/a", null, TaskSessionStatus.AwaitingReply),
                    catalogEntry(AgentId(2), "mac", "/b", null, TaskSessionStatus.Running),
                    catalogEntry(AgentId(3), "mac", "/c", null, TaskSessionStatus.AwaitingEvent),
                    catalogEntry(AgentId(4), "mac", "/d", null, TaskSessionStatus.Error),
                    catalogEntry(AgentId(5), "mac", "/e", null, TaskSessionStatus.Idle),
                ),
            )
            var attempts = 0
            reads.customNonceFlow = flow {
                attempts++
                emit(1L)
                kotlinx.coroutines.awaitCancellation()
            }
            val failures = mutableListOf<String?>()
            createTasksCatalogViewModel(backgroundScope, reads, GroupingActions()).use { vm ->
                backgroundScope.launch { vm.observeTasks { failures += it.message } }
                runCurrent()
                assertEquals(1, attempts)

                val groups = assertNotNull(vm.state.value.groups)
                assertEquals(TaskSessionStatus.entries, groups.map { it.status })
                assertEquals(listOf(1, 1, 1, 1, 1), groups.map { it.rows.size })

                // Toggle "mac" in Running only -> other four statuses remain expanded, no re-query.
                val queriesBefore = reads.taskQueries.size
                vm.toggleEnvironment(TaskEnvironmentKey(TaskSessionStatus.Running, "mac"))
                runCurrent()
                assertEquals(queriesBefore, reads.taskQueries.size)
                assertFalse(vm.state.value.isEnvironmentExpanded(TaskEnvironmentKey(TaskSessionStatus.Running, "mac")))
                assertTrue(vm.state.value.isEnvironmentExpanded(TaskEnvironmentKey(TaskSessionStatus.AwaitingReply, "mac")))
                assertTrue(vm.state.value.isEnvironmentExpanded(TaskEnvironmentKey(TaskSessionStatus.AwaitingEvent, "mac")))
                assertTrue(vm.state.value.isEnvironmentExpanded(TaskEnvironmentKey(TaskSessionStatus.Error, "mac")))
                assertTrue(vm.state.value.isEnvironmentExpanded(TaskEnvironmentKey(TaskSessionStatus.Idle, "mac")))
                assertEquals(1, attempts)
                assertTrue(failures.isEmpty())
            }

            // Closed VM rejects suspended actions with CancellationException.
            val closedVm = createTasksCatalogViewModel(backgroundScope, reads, GroupingActions())
            closedVm.close()
            assertFailsWith<CancellationException> { closedVm.open(AgentId(1)) }
            assertFailsWith<CancellationException> { closedVm.rename(AgentId(1)) }
            assertFailsWith<CancellationException> { closedVm.setArchived(AgentId(1), true) }
            assertFailsWith<CancellationException> { closedVm.setCompletion(AgentId(1), AgentCompletionOutcome.Success) }
            assertFailsWith<CancellationException> { closedVm.requestDelete(AgentId(1)) }
        }
    }
}

private fun groupSummary(
    env: String,
    cwd: String?,
    latestUpdatedAt: Instant? = null,
) = UnifiedSessionGroupSummary(
    environmentId = env,
    cwd = cwd,
    partitions = mapOf(
        SessionLifecycleKind.Active to UnifiedSessionGroupPartition(
            hasRunning = false,
            hasError = false,
            latestUpdatedAt = latestUpdatedAt,
        ),
    ),
)

private fun row(
    id: AgentId,
    cwd: String?,
    env: String,
    name: String? = "Row ${id.value}",
    lifecycle: SessionLifecycle = SessionLifecycle.Active,
    completionStatus: AgentCompletionOutcome? = null,
    envDisplayName: String? = null,
) = SessionCatalogRow(
    rootAgentId = id,
    name = name,
    cwd = cwd,
    environmentId = env,
    lifecycle = lifecycle,
    running = false,
    hasPendingAsk = false,
    hasError = false,
    offline = false,
    updatedAt = null,
    createdAt = null,
    environmentDisplayName = envDisplayName,
    completionStatus = completionStatus,
)

private fun catalogEntry(
    id: AgentId,
    env: String,
    cwd: String?,
    updatedAt: Instant?,
    status: TaskSessionStatus = TaskSessionStatus.Idle,
) = UnifiedSessionEntry(
    rootAgentId = id,
    runnerKind = SessionRunnerKind.Responses,
    name = "Session ${id.value}",
    cwd = cwd,
    environmentId = env,
    lifecycle = SessionLifecycle.Active,
    completionStatus = null,
    running = status == TaskSessionStatus.Running,
    hasPendingAsk = status == TaskSessionStatus.AwaitingReply,
    awaitingEvent = status == TaskSessionStatus.AwaitingEvent,
    hasError = status == TaskSessionStatus.Error,
    environmentOnline = true,
    createdAt = null,
    updatedAt = updatedAt,
)

private class GroupingReads(
    val summaries: List<UnifiedSessionGroupSummary>,
    val entries: List<UnifiedSessionEntry>,
    val pageOverride: UnifiedSessionGroupPage? = null,
) : SessionGroupReads {
    override val environments = MutableStateFlow(summaries.map { it.environmentId }
        .filter(String::isNotBlank).distinct().map(::onlineCatalogEnvironment))
    val signal = MutableStateFlow(1L)
    var customNonceFlow: Flow<Long>? = null
    val pageQueries = mutableListOf<UnifiedSessionGroupQuery>()
    val taskQueries = mutableListOf<UnifiedTasksQuery>()

    override fun unifiedSessionCatalogNonce(): Flow<Long> = customNonceFlow ?: signal
    override suspend fun listSessionGroups(): List<UnifiedSessionGroupSummary> = summaries
    override suspend fun listSessionsInGroup(query: UnifiedSessionGroupQuery): UnifiedSessionGroupPage {
        pageQueries += query
        pageOverride?.let { return it }
        val matched = entries.filter { it.environmentId == query.environmentId && it.cwd == query.cwd }
        val page = matched.take(checkNotNull(query.limit))
        return UnifiedSessionGroupPage(query.environmentId, page, matched.size - page.size)
    }
    override suspend fun listTaskSessions(query: UnifiedTasksQuery): UnifiedTasksSnapshot {
        taskQueries += query
        return UnifiedTasksSnapshot(entries)
    }
}

private class GroupingActions : SessionGroupActions {
    val creations = mutableListOf<Pair<String?, String?>>()
    override suspend fun open(row: SessionCatalogRow) = Unit
    override suspend fun rename(row: SessionCatalogRow) = Unit
    override suspend fun setArchived(rootAgentId: AgentId, archived: Boolean) = Unit
    override suspend fun setCompletion(agentId: AgentId, outcome: AgentCompletionOutcome?) = Unit
    override suspend fun requestDelete(row: SessionCatalogRow) = Unit
    override suspend fun requestNewSession(environmentId: String?, cwd: String?) {
        creations += environmentId to cwd
    }
}
