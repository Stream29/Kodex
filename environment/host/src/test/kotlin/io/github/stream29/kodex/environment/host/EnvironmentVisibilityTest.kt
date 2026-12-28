package io.github.stream29.kodex.environment.host

import io.github.stream29.kodex.env.protocol.ConnectionGeneration
import io.github.stream29.kodex.env.protocol.EnvironmentDescriptor
import io.github.stream29.kodex.env.protocol.EnvironmentId
import io.github.stream29.kodex.env.protocol.EnvironmentStatus
import io.github.stream29.kodex.env.protocol.OsPlatform
import io.github.stream29.kodex.identity.ResourceOwner
import io.github.stream29.kodex.identity.TenantId
import io.github.stream29.kodex.identity.TenantRole
import io.github.stream29.kodex.identity.UserContext
import io.github.stream29.kodex.identity.UserId
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class EnvironmentVisibilityTest {
    private val tenant = TenantId("00000000-0000-4000-8000-000000000011")
    private val member = UserContext(UserId("00000000-0000-4000-8000-000000000001"), tenant, TenantRole.Member)
    private val admin = UserContext(UserId("00000000-0000-4000-8000-000000000002"), tenant, TenantRole.Owner)
    private val shared = EnvironmentDescriptor(
        EnvironmentId("env"), "Builder", OsPlatform.Linux, "build.internal", EnvironmentStatus.Online,
        connectionGeneration = ConnectionGeneration(1), owner = ResourceOwner.Tenant(tenant),
    )

    @Test
    fun sharedStatusRetainsRoutingButNotHostDetailsForMembers() {
        assertEquals(shared.copy(hostname = "", readOnly = true), shared.forCaller(member))
        assertEquals(shared, shared.forCaller(admin))
    }

    @Test
    fun tenantRoleNeverGrantsAccessToPrivateEnvironments() {
        val personal = shared.copy(owner = ResourceOwner.User(member.userId, tenant))
        assertEquals(personal, personal.forCaller(member))
        assertNull(personal.forCaller(admin))
        assertNull(personal.forCaller(member.copy(tenantId = TenantId("00000000-0000-4000-8000-000000000012"))))
    }

    @Test
    fun foreignAndInvalidRegistrationsAreAbsentEvenForOwners() {
        assertNull(shared.copy(owner = null).forCaller(admin))
        assertNull(shared.copy(owner = ResourceOwner.Platform).forCaller(admin))
        assertNull(shared.copy(owner = ResourceOwner.Tenant(TenantId("00000000-0000-4000-8000-000000000013"))).forCaller(admin))
    }
}
