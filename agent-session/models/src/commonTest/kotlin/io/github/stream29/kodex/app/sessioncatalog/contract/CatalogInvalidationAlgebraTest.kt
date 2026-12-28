package io.github.stream29.kodex.app.sessioncatalog.contract

import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.SessionLifecycleKind
import io.github.stream29.kodex.backend.http.BusinessJson
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue

class CatalogInvalidationAlgebraTest {
    private val json = Json { encodeDefaults = false }

    @Test
    fun childRenameHitsOnlyDirectParentAndOwnTab() {
        val parentA = AgentId(1)
        val parentB = AgentId(2)
        val childC = AgentId(3)
        val childOfC = AgentId(4)

        val renameC = CatalogInvalidation.Changed(
            parentAgentIds = setOf(parentB),
            tabAgentIds = setOf(childC),
        )

        assertFalse(CatalogScope.Sessions.matches(renameC))
        assertFalse(CatalogScope.Tasks(includeArchived = true, includeScheduled = true).matches(renameC))
        assertFalse(CatalogScope.Schedules.matches(renameC))
        assertFalse(CatalogScope.Subagents(parentA).matches(renameC))
        assertTrue(CatalogScope.Subagents(parentB).matches(renameC))
        assertFalse(renameC.affectsTab(parentA, parentAgentId = null))
        assertFalse(renameC.affectsTab(parentB, parentAgentId = null))
        assertTrue(renameC.affectsTab(childC, parentAgentId = parentB))
        assertTrue(renameC.affectsTab(childOfC, parentAgentId = childC))
    }

    @Test
    fun tasksLifecycleFilterMatchesUnionOnlyWhenVisible() {
        val archivedOnly = CatalogInvalidation.Changed(
            catalogChanged = true,
            taskLifecycles = setOf(SessionLifecycleKind.Archived),
        )
        assertTrue(CatalogScope.Sessions.matches(archivedOnly))
        assertFalse(CatalogScope.Tasks(includeArchived = false, includeScheduled = false).matches(archivedOnly))
        assertFalse(CatalogScope.Tasks(includeArchived = false, includeScheduled = true).matches(archivedOnly))
        assertTrue(CatalogScope.Tasks(includeArchived = true, includeScheduled = false).matches(archivedOnly))

        val archiveTransition = CatalogInvalidation.Changed(
            catalogChanged = true,
            taskLifecycles = setOf(SessionLifecycleKind.Active, SessionLifecycleKind.Archived),
        )
        assertTrue(CatalogScope.Tasks(includeArchived = false, includeScheduled = false).matches(archiveTransition))
    }

    @Test
    fun changedMergeIsCommutativeAssociativeIdempotentAndCollapsesOnOverflow() {
        val x = CatalogInvalidation.Changed(
            catalogChanged = true,
            taskLifecycles = setOf(SessionLifecycleKind.Active),
            parentAgentIds = setOf(AgentId(10)),
            tabAgentIds = setOf(AgentId(20)),
        )
        val y = CatalogInvalidation.Changed(
            schedulesChanged = true,
            taskLifecycles = setOf(SessionLifecycleKind.Scheduled),
            parentAgentIds = setOf(AgentId(11)),
            tabAgentIds = setOf(AgentId(20), AgentId(21)),
        )
        val z = CatalogInvalidation.Changed(
            parentAgentIds = setOf(AgentId(12)),
            tabAgentIds = setOf(AgentId(22)),
        )

        assertEquals(x, x.merge(x))
        assertEquals(x.merge(y), y.merge(x))
        val xyThenZ = assertIs<CatalogInvalidation.Changed>(x.merge(y)).merge(z)
        val xThenYz = x.merge(assertIs<CatalogInvalidation.Changed>(y.merge(z)))
        assertEquals(xyThenZ, xThenYz)

        val full = CatalogInvalidation.Changed(
            parentAgentIds = (1..MaxCatalogHintKeys).map(::AgentId).toSet(),
        )
        assertIs<CatalogInvalidation.Changed>(full.merge(CatalogInvalidation.Changed(parentAgentIds = setOf(AgentId(1)))))
        assertEquals(
            CatalogInvalidation.ResyncAll,
            full.merge(CatalogInvalidation.Changed(parentAgentIds = setOf(AgentId(MaxCatalogHintKeys + 1)))),
        )
        val fullTabs = CatalogInvalidation.Changed(
            tabAgentIds = (1..MaxCatalogHintKeys).map(::AgentId).toSet(),
        )
        assertEquals(
            CatalogInvalidation.ResyncAll,
            fullTabs.merge(CatalogInvalidation.Changed(tabAgentIds = setOf(AgentId(MaxCatalogHintKeys + 1)))),
        )
    }

    @Test
    fun slotCoverageEnforcesPreReadyCatchUpInFlightTailReconnectAndAbaRejection() {
        // Initial read before Ready -> must catch up once Ready arrives.
        var slot = SlotCoverageState().onNewBinding(currentConnectionGen = 0L, currentReady = false)
        val earlyRead = slot.beginRead()
        slot = slot.completeRead(earlyRead)
        assertTrue(slot.needsPostReadyCatchUp)
        assertFalse(slot.needsFollowUp)
        slot = slot.onReady(1L)
        assertTrue(slot.needsFollowUp)

        // Post-ready read covers observed seqs; replay without new signal needs no follow-up.
        val readyRead = slot.beginRead()
        slot = slot.completeRead(readyRead)
        assertFalse(slot.needsFollowUp)
        slot = slot.onReady(1L)
        assertFalse(slot.needsFollowUp)

        // Signal arriving while reading leaves a single trailing obligation.
        val r1 = slot.beginRead()
        slot = slot.onSignal(SlotSignalKind.Changed)
        slot = slot.onSignal(SlotSignalKind.Changed)
        assertTrue(slot.hasInvalidationPending)
        slot = slot.completeRead(r1)
        assertTrue(slot.needsFollowUp)
        val r2 = slot.beginRead()
        slot = slot.completeRead(r2)
        assertFalse(slot.needsFollowUp)

        // Calibrate triggers follow-up without flagging invalidation.
        slot = slot.onSignal(SlotSignalKind.Calibrate)
        assertTrue(slot.needsFollowUp)
        assertFalse(slot.hasInvalidationPending)
        val calRead = slot.beginRead()
        slot = slot.completeRead(calRead)
        assertFalse(slot.needsFollowUp)

        // Reconnect advances gen; read from old gen can publish but cannot satisfy new gen.
        val oldGenRead = slot.beginRead()
        slot = slot.onReady(2L)
        assertTrue(slot.canPublish(oldGenRead))
        slot = slot.completeRead(oldGenRead)
        assertTrue(slot.needsFollowUp)
        val newGenRead = slot.beginRead()
        slot = slot.completeRead(newGenRead)
        assertFalse(slot.needsFollowUp)

        // A -> B -> A: stale A1 read must be rejected even after returning to A.
        val readA1 = slot.beginRead()
        slot = slot.onNewBinding() // B
        slot = slot.onNewBinding() // A again
        assertFalse(slot.canPublish(readA1))
        val afterRejected = slot.completeRead(readA1)
        assertEquals(slot, afterRejected)
    }

    @Test
    fun unknownParentTrackerPreservesUnionAndOverflowSemantics() {
        val parentP = AgentId(100)
        val unrelated = AgentId(101)
        var tracker = UnknownParentTabTracker.Empty
        tracker = tracker.record(setOf(unrelated))
        assertFalse(tracker.matchesResolvedParent(resolvedParentKnown = false, resolvedParentAgentId = null))
        assertFalse(tracker.matchesResolvedParent(resolvedParentKnown = true, resolvedParentAgentId = parentP))

        tracker = tracker.record(setOf(parentP))
        assertTrue(tracker.matchesResolvedParent(resolvedParentKnown = true, resolvedParentAgentId = parentP))
        assertFalse(tracker.matchesResolvedParent(resolvedParentKnown = true, resolvedParentAgentId = null))
        assertFalse(tracker.matchesResolvedParent(resolvedParentKnown = false, resolvedParentAgentId = null))

        val overflowed = tracker.record((1..MaxCatalogHintKeys).map { AgentId(1000 + it) }.toSet())
        assertTrue(overflowed.overflow)
        assertTrue(overflowed.pendingKeys.isEmpty())
        assertTrue(overflowed.matchesResolvedParent(resolvedParentKnown = false, resolvedParentAgentId = null))
        assertTrue(overflowed.matchesResolvedParent(resolvedParentKnown = true, resolvedParentAgentId = unrelated))
        assertEquals(UnknownParentTabTracker.Empty, overflowed.clear())
    }

    @Test
    fun invalidationFramesRoundTripStrictly() {
        val frames = listOf(
            CatalogInvalidation.Ready,
            CatalogInvalidation.Calibrate,
            CatalogInvalidation.ResyncAll,
            CatalogInvalidation.Changed(
                catalogChanged = true,
                taskLifecycles = setOf(SessionLifecycleKind.Active, SessionLifecycleKind.Scheduled),
                schedulesChanged = true,
                parentAgentIds = setOf(AgentId(7)),
                tabAgentIds = setOf(AgentId(8), AgentId(9)),
            ),
        )
        for (frame in frames) {
            val encoded = json.encodeToString(CatalogInvalidation.serializer(), frame)
            assertEquals(frame, json.decodeFromString(CatalogInvalidation.serializer(), encoded))
        }
    }

    @Test
    fun acpClientsChangedFlagPreservesAlgebraAndWireOmissionRules() {
        val serializer = CatalogInvalidation.serializer()
        val empty = CatalogInvalidation.Changed()
        val acpOnly = CatalogInvalidation.Changed(acpClientsChanged = true)
        val nonAcp = CatalogInvalidation.Changed(
            catalogChanged = true,
            taskLifecycles = setOf(SessionLifecycleKind.Active, SessionLifecycleKind.Scheduled, SessionLifecycleKind.Archived),
            schedulesChanged = true,
            parentAgentIds = setOf(AgentId(1)),
            tabAgentIds = setOf(AgentId(2)),
        )

        assertTrue(empty.isEmpty)
        assertFalse(empty.hasCatalogChange)
        assertFalse(acpOnly.isEmpty)
        assertFalse(acpOnly.hasCatalogChange)
        assertFalse(nonAcp.isEmpty)
        assertTrue(nonAcp.hasCatalogChange)

        assertTrue(CatalogScope.AcpClients.matches(acpOnly))
        assertFalse(CatalogScope.Sessions.matches(acpOnly))
        assertFalse(CatalogScope.Tasks(includeArchived = true, includeScheduled = true).matches(acpOnly))
        assertFalse(CatalogScope.Schedules.matches(acpOnly))
        assertFalse(CatalogScope.Subagents(AgentId(1)).matches(acpOnly))
        assertFalse(acpOnly.affectsTab(AgentId(1), parentAgentId = AgentId(2)))

        assertFalse(CatalogScope.AcpClients.matches(nonAcp))
        assertFalse(CatalogScope.AcpClients.matches(CatalogInvalidation.Changed(catalogChanged = true)))
        assertFalse(CatalogScope.AcpClients.matches(CatalogInvalidation.Changed(taskLifecycles = setOf(SessionLifecycleKind.Active))))
        assertFalse(CatalogScope.AcpClients.matches(CatalogInvalidation.Changed(schedulesChanged = true)))
        assertFalse(CatalogScope.AcpClients.matches(CatalogInvalidation.Changed(parentAgentIds = setOf(AgentId(1)))))
        assertFalse(CatalogScope.AcpClients.matches(CatalogInvalidation.Changed(tabAgentIds = setOf(AgentId(2)))))

        assertEquals(empty, empty.merge(empty))
        assertEquals(acpOnly, acpOnly.merge(empty))
        assertEquals(acpOnly, empty.merge(acpOnly))
        assertEquals(acpOnly, acpOnly.merge(acpOnly))

        val mixedLeft = assertIs<CatalogInvalidation.Changed>(acpOnly.merge(nonAcp))
        val mixedRight = assertIs<CatalogInvalidation.Changed>(nonAcp.merge(acpOnly))
        assertEquals(mixedLeft, mixedRight)
        assertTrue(mixedLeft.acpClientsChanged)
        assertTrue(mixedLeft.hasCatalogChange)
        assertEquals(mixedLeft, mixedLeft.merge(mixedLeft))
        assertEquals(mixedLeft, mixedLeft.merge(empty))
        assertEquals(mixedLeft, empty.merge(mixedLeft))
        val extra = CatalogInvalidation.Changed(parentAgentIds = setOf(AgentId(3)))
        assertEquals(
            assertIs<CatalogInvalidation.Changed>(acpOnly.merge(nonAcp)).merge(extra),
            acpOnly.merge(assertIs<CatalogInvalidation.Changed>(nonAcp.merge(extra))),
        )

        val fullParents = CatalogInvalidation.Changed(
            parentAgentIds = (1..MaxCatalogHintKeys).map(::AgentId).toSet(),
        )
        val mergedAtBound = assertIs<CatalogInvalidation.Changed>(fullParents.merge(acpOnly))
        assertTrue(mergedAtBound.acpClientsChanged)
        assertEquals(
            CatalogInvalidation.ResyncAll,
            fullParents.merge(CatalogInvalidation.Changed(parentAgentIds = setOf(AgentId(MaxCatalogHintKeys + 1)), acpClientsChanged = true)),
        )
        val fullTabs = CatalogInvalidation.Changed(
            tabAgentIds = (1..MaxCatalogHintKeys).map(::AgentId).toSet(),
        )
        assertEquals(
            CatalogInvalidation.ResyncAll,
            fullTabs.merge(CatalogInvalidation.Changed(tabAgentIds = setOf(AgentId(MaxCatalogHintKeys + 1)), acpClientsChanged = true)),
        )
        assertEquals(
            CatalogInvalidation.ResyncAll,
            mergePendingCatalogInvalidation(
                null,
                CatalogInvalidation.Changed(
                    parentAgentIds = (1..(MaxCatalogHintKeys + 1)).map(::AgentId).toSet(),
                    acpClientsChanged = true,
                ),
            ),
        )
        assertEquals(acpOnly, mergePendingCatalogInvalidation(null, acpOnly))

        val encodedTrue = BusinessJson.encode(serializer, acpOnly)
        val trueObj = Json.parseToJsonElement(encodedTrue).jsonObject
        assertEquals(true, trueObj["acpClientsChanged"]?.jsonPrimitive?.boolean)
        assertEquals(acpOnly, BusinessJson.decode(serializer, encodedTrue))

        val encodedFalse = BusinessJson.encode(serializer, empty)
        val falseObj = Json.parseToJsonElement(encodedFalse).jsonObject
        assertFalse("acpClientsChanged" in falseObj)
        assertEquals(empty, BusinessJson.decode(serializer, encodedFalse))

        val encodedMixedFalse = BusinessJson.encode(serializer, nonAcp)
        assertFalse("acpClientsChanged" in Json.parseToJsonElement(encodedMixedFalse).jsonObject)
        assertEquals(nonAcp, BusinessJson.decode(serializer, encodedMixedFalse))

        assertEquals(empty, BusinessJson.decode(serializer, """{"type":"changed"}"""))
        assertEquals(
            CatalogInvalidation.Changed(catalogChanged = true, acpClientsChanged = false),
            BusinessJson.decode(serializer, """{"type":"changed","catalogChanged":true}"""),
        )
    }
}
