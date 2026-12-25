package io.github.stream29.kodex.identity

import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.env.protocol.TokenRole
import io.github.stream29.kodex.identity.ResourceOwner.Platform
import io.github.stream29.kodex.identity.ResourceOwner.Tenant
import io.github.stream29.kodex.identity.ResourceOwner.User
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

val multiTenantIdentityModelTest by testSuite {
    val w = TenantId("w")
    val other = TenantId("other")
    val u = UserId("user")
    val self = User(u, w)
    val peer = User(UserId("peer"), w)
    val foreign = User(u, other)
    val tenant = Tenant(w)
    val outside = Tenant(other)
    val owners = listOf(Platform, tenant, outside, self, peer, foreign)

    test("login identifiers preserve valid input and reject whitespace, controls and excess length") {
        for (value in listOf("张", "a".repeat(128), "a/B:?")) {
            assertTrue(validUserId(value))
            assertEquals(value, UserId(value).value)
        }
        for (value in listOf("", "a".repeat(129), " x", "x\u00a0y", "x\n", "a\u0000", "\u007f", "\u0081")) {
            assertFalse(validUserId(value))
            assertFailsWith<IllegalArgumentException> { UserId(value) }
        }
    }

    test("tenant role changes write rights but never reveals a peer or another tenant") {
        for (role in TenantRole.entries) {
            val caller = UserContext(u, w, role)
            assertEquals(listOf(Platform, tenant, self), owners.filter { it.isVisibleTo(caller) })
            val writable = if (role == TenantRole.Owner) listOf(tenant, self) else listOf(self)
            assertEquals(writable, owners.filter { it.canWriteBy(caller) })
        }
    }

    test("each holder references exactly its own lower set") {
        val lowerSets = listOf(
            listOf(Platform), listOf(Platform, tenant), listOf(Platform, outside),
            listOf(Platform, tenant, self), listOf(Platform, tenant, peer), listOf(Platform, outside, foreign),
        )
        for ((holder, expected) in owners.zip(lowerSets)) {
            assertEquals(expected, owners.filter(holder::isDownwardClosedReference), holder.toString())
        }
    }

    test("only an owner approving a daemon can request tenant scope; AgentCli is never issued") {
        val scopes = listOf(null, ResourceScope.User, ResourceScope.Tenant)
        for (role in TenantRole.entries) {
            val caller = UserContext(u, w, role)
            val approvals = mapOf(
                TokenRole.FrontendClient to listOf(self, self, null),
                TokenRole.EnvironmentAgent to listOf(self, self, tenant.takeIf { role == TenantRole.Owner }),
                TokenRole.AgentCli to listOf(null, null, null),
            )
            for (token in TokenRole.entries) {
                assertEquals(approvals.getValue(token), scopes.map { resolveDeviceAuthOwner(token, caller, it) })
            }
        }
    }
}
