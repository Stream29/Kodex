package io.github.stream29.kodex.app.sessioncatalog

import de.infix.testBalloon.framework.core.TestCompartment
import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.SessionLifecycle
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.SessionLifecycleKind
import io.github.stream29.kodex.app.sessioncatalog.contract.*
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

    test("visibleEntries respects visibleGroups membership, lifecycle filters, and page budget") {
        val visibleGroup = groupSummary("env", "/visible")
        val archivedOnlyGroup = UnifiedSessionGroupSummary(
            environmentId = "env",
            cwd = "/archived",
            partitions = mapOf(
                SessionLifecycleKind.Archived to UnifiedSessionGroupPartition(false, false, null),
            ),
        )
        val erroredActiveRow = row(AgentId(1), "/visible", "env").copy(hasError = true, awaitingEvent = true)
        val rows7 = listOf(erroredActiveRow) + (2..7).map { row(AgentId(it), "/visible", "env") }
        val archivedRows = listOf(row(AgentId(99), "/archived", "env", lifecycle = SessionLifecycle.Archived(Instant.DISTANT_PAST)))
        val state = SessionGroupsState(
            groups = listOf(visibleGroup, archivedOnlyGroup),
            pages = mapOf(
                visibleGroup.key to SessionGroupRows(rows7, hiddenCount = 2),
                archivedOnlyGroup.key to SessionGroupRows(archivedRows, hiddenCount = 0),
            ),
            showArchived = false,
        )
        // An Active session with error/awaitingEvent stays visible even when showArchived=false.
        assertEquals(rows7.take(5), state.visibleEntries(visibleGroup.key))
        assertEquals(emptyList(), state.visibleEntries(archivedOnlyGroup.key))

        val expanded = state.copy(pageLimits = mapOf(visibleGroup.key to 30), showArchived = true)
        assertEquals(rows7, expanded.visibleEntries(visibleGroup.key))
        assertEquals(archivedRows, expanded.visibleEntries(archivedOnlyGroup.key))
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
)
