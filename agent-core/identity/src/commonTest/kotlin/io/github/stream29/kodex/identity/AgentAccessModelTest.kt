package io.github.stream29.kodex.identity

import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.identity.AgentAccessDecision.Allowed
import io.github.stream29.kodex.identity.AgentAccessDecision.DeniedCrossTenant
import io.github.stream29.kodex.identity.AgentAccessDecision.DeniedNotSelf
import io.github.stream29.kodex.identity.AgentScope.None
import io.github.stream29.kodex.identity.AgentScope.Self
import io.github.stream29.kodex.identity.AgentScope.Tenant
import kotlin.test.assertEquals
import kotlin.test.assertTrue

val agentAccessModelTest by testSuite {
    val self = UserContext(UserId("00000000-0000-4000-8000-000000000001"), TenantId("00000000-0000-4000-8000-000000000011"), TenantRole.Member)
    val peer = self.copy(userId = UserId("00000000-0000-4000-8000-000000000002"))
    val foreign = TenantId("00000000-0000-4000-8000-000000000012")
    val owners = listOf(self, peer, self.copy(tenantId = foreign), peer.copy(tenantId = foreign))
    val members = mapOf(None to emptySet<UserContext>(), Self to setOf(self), Tenant to setOf(self, peer))

    test("point decisions and collection filters select the same owners for every role and action") {
        val tenantActions = setOf(
            AgentAction.History, AgentAction.ListAgents, AgentAction.Sql, AgentAction.Control,
            AgentAction.Configure, AgentAction.Derive, AgentAction.Ask, AgentAction.Schedule,
            AgentAction.Observe, AgentAction.Terminal, AgentAction.Media,
        )
        val limits = mapOf(TenantRole.Member to Self, TenantRole.Admin to Tenant, TenantRole.Owner to Tenant)
        assertEquals(AgentAction.entries.toSet(), tenantActions + AgentAction.Personal)
        assertEquals(TenantRole.entries.toSet(), limits.keys)

        // Columns: same identity, peer, same user ID outside the tenant, foreign peer.
        val personal = listOf(Allowed, DeniedNotSelf, DeniedCrossTenant, DeniedCrossTenant)
        val managed = listOf(Allowed, Allowed, DeniedCrossTenant, DeniedCrossTenant)
        val rows = mapOf(
            TenantRole.Member to mapOf(Self to Self, Tenant to Self),
            TenantRole.Admin to mapOf(Self to Self, Tenant to Tenant),
            TenantRole.Owner to mapOf(Self to Self, Tenant to Tenant),
        )
        for ((role, roleLimit) in limits) {
            val caller = self.copy(role = role)
            for (action in AgentAction.entries) {
                val actionLimit = if (action in tenantActions) Tenant else Self
                val expected = rows.getValue(role).getValue(actionLimit)
                val decisions = if (expected == Tenant) managed else personal
                val case = "$role $action"
                val filter = review(caller, action, target = null)
                assertEquals(AgentAccessDecision.ScopeFilter, filter.decision, case)
                assertEquals(roleLimit, filter.roleLimit, case)
                assertEquals(actionLimit, filter.actionLimit, case)
                assertEquals(expected, filter.scope, case)
                val scope = reviewAgentAccess(caller, action)
                assertEquals(expected, scope, case)
                for (ownerRole in TenantRole.entries) {
                    val visible = owners.filterIndexed { index, owner ->
                        val target = owner.copy(role = ownerRole)
                        val point = review(caller, action, target)
                        val input = "$case -> $target"
                        assertEquals(caller, point.originalCaller, input)
                        assertEquals(target, point.target, input)
                        assertEquals(decisions[index], point.decision, input)
                        assertEquals(if (decisions[index] == Allowed) expected else None, point.scope, input)
                        caller.canAccessAgent(target, action)
                    }
                    assertEquals(members.getValue(scope), visible.toSet(), "$case -> $ownerRole")
                }
            }
        }
    }

    test("scope intersection matches set intersection and tightening either limit is monotone") {
        assertEquals(AgentScope.entries.toSet(), members.keys)
        for ((left, a) in members) {
            for ((right, b) in members) {
                val intersection = members.getValue(left.intersect(right))
                assertEquals(a intersect b, intersection, "$left ∩ $right")
                for ((narrower, subset) in members) {
                    if (a.containsAll(subset)) {
                        assertTrue(intersection.containsAll(members.getValue(narrower.intersect(right))))
                    }
                    if (b.containsAll(subset)) {
                        assertTrue(intersection.containsAll(members.getValue(left.intersect(narrower))))
                    }
                }
            }
        }
    }
}
