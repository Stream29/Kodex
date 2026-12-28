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
    val w = TenantId("00000000-0000-4000-8000-000000000001")
    val other = TenantId("00000000-0000-4000-8000-000000000002")
    val u = UserId("00000000-0000-4000-8000-000000000011")
    val self = User(u, w)
    val peer = User(UserId("00000000-0000-4000-8000-000000000012"), w)
    val foreign = User(u, other)
    val tenant = Tenant(w)
    val outside = Tenant(other)
    val owners = listOf(Platform, tenant, outside, self, peer, foreign)

    test("internal user and tenant IDs accept only canonical lowercase UUIDs without trimming") {
        for (value in listOf(
            "00000000-0000-0000-0000-000000000000",
            "01234567-89ab-cdef-0123-456789abcdef",
            "ffffffff-ffff-ffff-ffff-ffffffffffff",
            "a1b2c3d4-e5f6-7890-abcd-ef1234567890",
        )) {
            assertTrue(validUserId(value))
            assertEquals(value, UserId(value).value)
            assertEquals(value, TenantId(value).value)
        }
        for (value in listOf(
            "",
            "alice",
            "张",
            "a".repeat(36),
            "00000000-0000-0000-0000-00000000000",
            "00000000-0000-0000-0000-0000000000000",
            " 00000000-0000-0000-0000-000000000000",
            "00000000-0000-0000-0000-000000000000 ",
            "00000000-0000-0000-0000-000000000000\n",
            "\u00a00000000-0000-0000-0000-000000000000",
            "00000000-0000-0000-0000-00000000000A",
            "ABCDEF01-2345-6789-ABCD-EF0123456789",
            "g0000000-0000-0000-0000-000000000000",
            "000000000000000000000000000000000000",
            "0000000-00000-0000-0000-000000000000",
            "00000000-0000-0000-0000-00000000000\u0000",
            "\u007f",
            "\u0081",
        )) {
            assertFalse(validUserId(value))
            assertFailsWith<IllegalArgumentException> { UserId(value) }
            assertFailsWith<IllegalArgumentException> { TenantId(value) }
        }
    }

    test("tenant role changes write rights but never reveals a peer or another tenant") {
        assertEquals(mapOf(
            TenantRole.Owner to true,
            TenantRole.Admin to true,
            TenantRole.Member to false,
        ), TenantRole.entries.associateWith { it.canManageTenant })
        for (role in TenantRole.entries) {
            val caller = UserContext(u, w, role)
            assertEquals(listOf(Platform, tenant, self), owners.filter { it.isVisibleTo(caller) })
            val writable = if (role == TenantRole.Owner || role == TenantRole.Admin) listOf(tenant, self) else listOf(self)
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

    test("only an owner or admin approving a daemon can request tenant scope; AgentCli is never issued") {
        val scopes = listOf(null, ResourceScope.User, ResourceScope.Tenant)
        for (role in TenantRole.entries) {
            val caller = UserContext(u, w, role)
            val approvals = mapOf(
                TokenRole.FrontendClient to listOf(self, self, null),
                TokenRole.EnvironmentAgent to listOf(self, self, tenant.takeIf { role == TenantRole.Owner || role == TenantRole.Admin }),
                TokenRole.AgentCli to listOf(null, null, null),
            )
            for (token in TokenRole.entries) {
                assertEquals(approvals.getValue(token), scopes.map { resolveDeviceAuthOwner(token, caller, it) })
            }
        }
    }

    test("resource scope transfer is involutive, idempotent and strictly closed on caller private and tenant owners") {
        val transferable = setOf(self, tenant)
        for (role in TenantRole.entries) {
            val caller = UserContext(u, w, role)
            for (source in owners) {
                for (target in ResourceScope.entries) {
                    val expected = when {
                        !role.canManageTenant -> null
                        source !in transferable -> null
                        target == ResourceScope.User -> self
                        else -> tenant
                    }
                    assertEquals(expected, resolveResourceScopeTransfer(caller, source, target), "$role $source -> $target")
                }
            }
            if (role.canManageTenant) {
                // Idempotence on both fixed points.
                assertEquals(self, resolveResourceScopeTransfer(caller, self, ResourceScope.User))
                assertEquals(tenant, resolveResourceScopeTransfer(caller, tenant, ResourceScope.Tenant))
                // Involution across both directions.
                val shared = resolveResourceScopeTransfer(caller, self, ResourceScope.Tenant)
                assertEquals(tenant, shared)
                assertEquals(self, resolveResourceScopeTransfer(caller, shared!!, ResourceScope.User))
                val privatized = resolveResourceScopeTransfer(caller, tenant, ResourceScope.User)
                assertEquals(self, privatized)
                assertEquals(tenant, resolveResourceScopeTransfer(caller, privatized!!, ResourceScope.Tenant))
            }
        }
    }
}
