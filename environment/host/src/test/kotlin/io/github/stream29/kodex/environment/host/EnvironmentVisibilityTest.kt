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
    private val tenant = TenantId("team")
    private val member = UserContext(UserId("member"), tenant, TenantRole.Member)
    private val admin = UserContext(UserId("admin"), tenant, TenantRole.Owner)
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
        assertNull(personal.forCaller(member.copy(tenantId = TenantId("elsewhere"))))
    }

    @Test
    fun foreignAndInvalidRegistrationsAreAbsentEvenForOwners() {
        assertNull(shared.copy(owner = null).forCaller(admin))
        assertNull(shared.copy(owner = ResourceOwner.Platform).forCaller(admin))
        assertNull(shared.copy(owner = ResourceOwner.Tenant(TenantId("other"))).forCaller(admin))
    }
}
