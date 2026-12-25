@file:OptIn(kotlin.time.ExperimentalTime::class)

package io.github.stream29.kodex.acp.backend

import io.github.stream29.kodex.acp.contract.AcpClientConfig
import io.github.stream29.kodex.acp.contract.AcpConfigOption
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
import kotlin.time.Instant

class AcpResourceModelTest {
    private val tenant = TenantId("team")
    private val member = UserContext(UserId("member"), tenant, TenantRole.Member)
    private val admin = UserContext(UserId("admin"), tenant, TenantRole.Owner)
    private val shared = ResourceOwner.Tenant(tenant)
    private val personal = ResourceOwner.User(member.userId, tenant)
    private val other = ResourceOwner.User(admin.userId, tenant)
    private val foreign = ResourceOwner.Tenant(TenantId("elsewhere"))
    private val config = AcpClientConfig(
        id = "client", name = "Agent", environmentId = "env", environmentName = "Builder",
        command = "/private/agent", args = listOf("--profile", "local"), defaults = mapOf("profile" to "local"),
        cachedConfigOptions = listOf(AcpConfigOption("profile", "Profile", currentValue = "local")),
        online = true, updatedAt = Instant.fromEpochMilliseconds(0), owner = shared,
    )

    @Test
    fun environmentBindingsRespectResourceOwnershipNotTheEditorsRole() {
        val targets = listOf(personal, other, shared, foreign, personal.copy(tenantId = foreign.tenantId), ResourceOwner.Platform)
        assertEquals(listOf(shared), targets.filter(shared::canBindEnvironment))
        assertEquals(listOf(personal, shared), targets.filter(personal::canBindEnvironment))
        assertEquals(listOf(other, shared), targets.filter(other::canBindEnvironment))
        assertEquals(emptyList(), targets.filter(ResourceOwner.Platform::canBindEnvironment))
    }

    @Test
    fun tenantMemberGetsOnlyTheCatalogViewAndRuntimeDataRemainsIntact() {
        val view = config.forCaller(member)
        assertEquals(config.copy(
            command = "", args = emptyList(), defaults = emptyMap(), cachedConfigOptions = emptyList(), readOnly = true,
        ), view)
        assertEquals(config, config.forCaller(admin))
        assertEquals(AcpLaunchKey("env", "/private/agent", listOf("--profile", "local")), config.launchKey())
    }

    @Test
    fun privateForeignOrUnownedProfilesDoNotLeakToTenantOwners() {
        val own = config.copy(owner = personal)
        assertEquals(own, own.forCaller(member))
        for (owner in listOf(personal, foreign, ResourceOwner.Platform, null)) {
            assertNull(config.copy(owner = owner).forCaller(admin))
        }
    }

    @Test
    fun offlineIsDistinctFromRevokedOrMissingOwnership() {
        val env = EnvironmentDescriptor(
            EnvironmentId("env"), "Builder", OsPlatform.Linux, "host", EnvironmentStatus.Offline, owner = shared,
        )
        assertEquals(AcpEnvironmentDescriptor("env", "Builder", false, shared), env.acpDescriptor())
        assertNull(env.copy(status = EnvironmentStatus.Revoked).acpDescriptor())
        assertNull(env.copy(owner = ResourceOwner.Platform).acpDescriptor())
        assertNull(env.copy(owner = null).acpDescriptor())
    }
}
