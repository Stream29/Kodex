@file:OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)

package io.github.stream29.kodex.app.sessioncatalog

import de.infix.testBalloon.framework.core.TestCompartment
import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.app.sessioncatalog.contract.*
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlin.test.*
import kotlin.time.Instant

val sessionCatalogStateTruthTableTest by testSuite(compartment = { TestCompartment.Concurrent }) {
    test("visibleGroups exhaustive 64-case truth table across showArchived x showScheduled x 4 bucket flags") {
            val flags = listOf(false, true)
            for (showArchived in flags) {
                for (showScheduled in flags) {
                    for (hasDefault in flags) {
                        for (hasArchivedOnly in flags) {
                            for (hasScheduledOnly in flags) {
                                for (hasBoth in flags) {
                                    val summary = UnifiedSessionGroupSummary(
                                        environmentId = "env",
                                        cwd = "/repo",
                                        latestUpdatedAt = null,
                                        hasRunning = false,
                                        hasDefaultVisible = hasDefault,
                                        hasArchivedOnly = hasArchivedOnly,
                                        hasScheduledOnly = hasScheduledOnly,
                                        hasArchivedAndScheduled = hasBoth,
                                    )
                                    val state = SessionGroupsState(
                                        groups = listOf(summary),
                                        showArchived = showArchived,
                                        showScheduled = showScheduled,
                                    )
                                    val expectedVisible = hasDefault ||
                                        (showArchived && hasArchivedOnly) ||
                                        (showScheduled && hasScheduledOnly) ||
                                        (showArchived && showScheduled && hasBoth)
                                    assertEquals(
                                        if (expectedVisible) listOf(summary) else emptyList(),
                                        state.visibleGroups,
                                        "showArchived=$showArchived showScheduled=$showScheduled " +
                                            "flags=($hasDefault,$hasArchivedOnly,$hasScheduledOnly,$hasBoth)",
                                    )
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

        test("visibleEntries respects visibleGroups membership and 5-row page limit unless expandedLimitGroups contains key") {
            val visibleGroup = groupSummary("env", "/visible")
            val archivedOnlyGroup = UnifiedSessionGroupSummary(
                "env", "/archived", null, false,
                hasDefaultVisible = false, hasArchivedOnly = true,
                hasScheduledOnly = false, hasArchivedAndScheduled = false,
            )
            val rows7 = (1..7).map { row(AgentId(it), "/visible", "env") }
            val archivedRows = listOf(row(AgentId(99), "/archived", "env", archived = true))
            val state = SessionGroupsState(
                groups = listOf(visibleGroup, archivedOnlyGroup),
                pages = mapOf(
                    visibleGroup.key to SessionGroupRows(rows7, hiddenCount = 2),
                    archivedOnlyGroup.key to SessionGroupRows(archivedRows, hiddenCount = 0),
                ),
                showArchived = false,
            )
            assertEquals(rows7.take(5), state.visibleEntries(visibleGroup.key))
            assertEquals(emptyList(), state.visibleEntries(archivedOnlyGroup.key))

            val expanded = state.copy(expandedLimitGroups = setOf(visibleGroup.key), showArchived = true)
            assertEquals(rows7, expanded.visibleEntries(visibleGroup.key))
            assertEquals(archivedRows, expanded.visibleEntries(archivedOnlyGroup.key))
        }

        test("SessionCatalogRow projects title, environmentDisplayLabel, and acpRunnerLabel deterministically") {
            val uuid = "12345678-1234-5678-9abc-1234567890ab"
            assertEquals("Session 7", row(AgentId(7), "/r", "e", name = null).title)
            assertEquals("Session 7", row(AgentId(7), "/r", "e", name = "   ").title)
            assertEquals("My Session", row(AgentId(7), "/r", "e", name = "My Session").title)

            assertEquals("MacBook", row(AgentId(1), "/r", uuid, envDisplayName = "MacBook").environmentDisplayLabel)
            assertEquals("12345678…", row(AgentId(1), "/r", uuid, envDisplayName = "  ").environmentDisplayLabel)
            assertEquals("workstation", row(AgentId(1), "/r", "workstation", envDisplayName = null).environmentDisplayLabel)
            assertNull(row(AgentId(1), "/r", "   ", envDisplayName = null).environmentDisplayLabel)

            assertNull(row(AgentId(1), "/r", "e", runnerKind = SessionRunnerKind.Responses, clientName = "agy").acpRunnerLabel)
            assertEquals("ACP", row(AgentId(1), "/r", "e", runnerKind = SessionRunnerKind.Acp, clientName = null).acpRunnerLabel)
            assertEquals("ACP", row(AgentId(1), "/r", "e", runnerKind = SessionRunnerKind.Acp, clientName = "  ").acpRunnerLabel)
            assertEquals("ACP (agy)", row(AgentId(1), "/r", "e", runnerKind = SessionRunnerKind.Acp, clientName = "agy").acpRunnerLabel)
        }

        test("TasksCatalogState displays exact status titles and defaults all TaskEnvironmentKeys to expanded") {
            assertEquals(
                listOf(
                    TaskSessionStatus.AwaitingReply to "Awaiting reply",
                    TaskSessionStatus.Running to "Running",
                    TaskSessionStatus.AwaitingEvent to "Awaiting event",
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

                val ordered = assertNotNull(vm.state.value.groups).map { it.key }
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

    test("Tasks isolates environment toggles across all four statuses and caps reconnect backoff at 8s") {
        runTest {
            val reads = GroupingReads(
                summaries = emptyList(),
                entries = listOf(
                    catalogEntry(AgentId(1), "mac", "/a", null, TaskSessionStatus.AwaitingReply),
                    catalogEntry(AgentId(2), "mac", "/b", null, TaskSessionStatus.Running),
                    catalogEntry(AgentId(3), "mac", "/c", null, TaskSessionStatus.AwaitingEvent),
                    catalogEntry(AgentId(4), "mac", "/d", null, TaskSessionStatus.Idle),
                ),
            )
            var attempts = 0
            reads.customNonceFlow = flow {
                attempts++
                if (attempts <= 5) error("disconnect #$attempts")
                emit(1L)
                kotlinx.coroutines.awaitCancellation()
            }
            val failures = mutableListOf<String?>()
            createTasksCatalogViewModel(backgroundScope, reads, GroupingActions()).use { vm ->
                backgroundScope.launch { vm.observeTasks { failures += it.message } }
                runCurrent()
                assertEquals(1, attempts)

                // 1s -> 2s -> 4s -> 8s -> 8s capped.
                for ((expectedAttempt, delayMs) in listOf(2 to 1_000L, 3 to 2_000L, 4 to 4_000L, 5 to 8_000L, 6 to 8_000L)) {
                    advanceTimeBy(delayMs - 1); runCurrent()
                    assertEquals(expectedAttempt - 1, attempts)
                    advanceTimeBy(1); runCurrent()
                    assertEquals(expectedAttempt, attempts)
                }

                val groups = assertNotNull(vm.state.value.groups)
                assertEquals(TaskSessionStatus.entries, groups.map { it.status })
                assertEquals(listOf(1, 1, 1, 1), groups.map { it.rows.size })

                // Toggle "mac" in Running only -> other three statuses remain expanded, no re-query.
                val queriesBefore = reads.taskQueries.size
                vm.toggleEnvironment(TaskEnvironmentKey(TaskSessionStatus.Running, "mac"))
                runCurrent()
                assertEquals(queriesBefore, reads.taskQueries.size)
                assertFalse(vm.state.value.isEnvironmentExpanded(TaskEnvironmentKey(TaskSessionStatus.Running, "mac")))
                assertTrue(vm.state.value.isEnvironmentExpanded(TaskEnvironmentKey(TaskSessionStatus.AwaitingReply, "mac")))
                assertTrue(vm.state.value.isEnvironmentExpanded(TaskEnvironmentKey(TaskSessionStatus.AwaitingEvent, "mac")))
                assertTrue(vm.state.value.isEnvironmentExpanded(TaskEnvironmentKey(TaskSessionStatus.Idle, "mac")))
            }

            // Closed VM rejects suspended actions with CancellationException.
            val closedVm = createTasksCatalogViewModel(backgroundScope, reads, GroupingActions())
            closedVm.close()
            assertFailsWith<CancellationException> { closedVm.open(AgentId(1)) }
            assertFailsWith<CancellationException> { closedVm.rename(AgentId(1)) }
            assertFailsWith<CancellationException> { closedVm.setArchived(AgentId(1), true) }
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
    latestUpdatedAt = latestUpdatedAt,
    hasRunning = false,
    hasDefaultVisible = true,
    hasArchivedOnly = false,
    hasScheduledOnly = false,
    hasArchivedAndScheduled = false,
)

private fun row(
    id: AgentId,
    cwd: String?,
    env: String,
    name: String? = "Row ${id.value}",
    archived: Boolean = false,
    runnerKind: SessionRunnerKind = SessionRunnerKind.Responses,
    clientName: String? = null,
    envDisplayName: String? = null,
) = SessionCatalogRow(
    rootAgentId = id,
    name = name,
    cwd = cwd,
    environmentId = env,
    archived = archived,
    hasSchedule = false,
    running = false,
    hasPendingAsk = false,
    offline = false,
    updatedAt = null,
    createdAt = null,
    runnerKind = runnerKind,
    clientName = clientName,
    environmentDisplayName = envDisplayName,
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
    archived = false,
    hasSchedule = false,
    running = status == TaskSessionStatus.Running,
    hasPendingAsk = status == TaskSessionStatus.AwaitingReply,
    awaitingEvent = status == TaskSessionStatus.AwaitingEvent,
    taskStatus = status,
    environmentOnline = true,
    createdAt = null,
    updatedAt = updatedAt,
)

private class GroupingReads(
    val summaries: List<UnifiedSessionGroupSummary>,
    val entries: List<UnifiedSessionEntry>,
    val pageOverride: UnifiedSessionGroupPage? = null,
) : SessionGroupReads {
    override val environments = defaultSessionCatalogEnvironmentsState()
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
        val page = matched.take(query.limit ?: matched.size)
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
    override suspend fun requestDelete(row: SessionCatalogRow) = Unit
    override suspend fun requestNewSession(environmentId: String?, cwd: String?) {
        creations += environmentId to cwd
    }
}
