package io.github.stream29.kodex.auth

import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.backend.http.DeviceTokenTarget
import io.github.stream29.kodex.env.protocol.ConnectionGeneration
import io.github.stream29.kodex.env.protocol.EnvironmentId
import io.github.stream29.kodex.env.protocol.TokenRole
import io.github.stream29.kodex.identity.ResourceOwner
import io.github.stream29.kodex.identity.ResourceScope
import io.github.stream29.kodex.identity.TenantId
import io.github.stream29.kodex.identity.TenantRole
import io.github.stream29.kodex.identity.UserContext
import io.github.stream29.kodex.identity.UserId
import io.github.stream29.kodex.rpc.models.AgentCliHostKey
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull

val tenantIdentityModelTest by testSuite {
    val owner = UserContext(UserId("a"), TenantId("one"), TenantRole.Owner)
    val member = owner.copy(role = TenantRole.Member)
    val peer = owner.copy(userId = UserId("b"))
    val outside = owner.copy(userId = UserId("c"), tenantId = TenantId("two"))
    val env = EnvironmentId("env")

    test("only an active local owner can transition an active member while preserving a local owner") {
        for (other in listOf(null, peer, peer.copy(role = TenantRole.Member))) {
            val active = listOfNotNull(owner, other, outside)
            for (caller in listOf(owner, member, peer, outside)) {
                for (target in listOf(owner.userId, peer.userId, outside.userId)) {
                    for (next in TenantRole.entries + null) {
                        val local = active.filter { it.tenantId == caller.tenantId }
                        val expected = when {
                            caller !in local || caller.role != TenantRole.Owner || local.none { it.userId == target } -> AuthReason.FORBIDDEN
                            local.none { (if (it.userId == target) next else it.role) == TenantRole.Owner } -> AuthReason.LAST_OWNER_PROTECTED
                            else -> null
                        }
                        val actual = try {
                            requireMemberTransition(caller, active, target, next)
                            null
                        } catch (failure: AuthRejected) { failure.reason }
                        assertEquals(expected, actual, "$active / $caller -> $target:$next")
                    }
                }
            }
        }
    }

    test("device claims re-evaluate the persisted scope after demotion and fencing") {
        val daemon = DeviceTokenTarget(TokenRole.EnvironmentAgent, "daemon", env)
        val pat = DeviceTokenTarget(TokenRole.FrontendClient, "cli", null)
        val personal = ResourceOwner.User(owner.userId, owner.tenantId)
        for (current in listOf(owner, member, null)) {
            assertEquals(if (current == owner) ResourceOwner.Tenant(owner.tenantId) else null,
                daemon.approvedOwner(current, ResourceScope.Tenant))
            assertNull(pat.approvedOwner(current, ResourceScope.Tenant))
            for (target in listOf(daemon, pat)) {
                assertEquals(if (current == null) null else personal, target.approvedOwner(current, null))
                assertEquals(if (current == null) null else personal, target.approvedOwner(current, ResourceScope.User))
            }
            assertNull(daemon.copy(environmentId = null).approvedOwner(current, null))
            assertNull(pat.copy(environmentId = env).approvedOwner(current, null))
            assertNull(pat.copy(role = TokenRole.AgentCli).approvedOwner(current, null))
        }
    }

    test("business identity is independent of host and credential; daemon is never a user") {
        fun credential(key: BusinessCredentialKey) = BusinessCredential(key, null, null) { true }
        val host = AgentCliHostKey(AgentId(1), "inv", env, ConnectionGeneration(1))
        for (user in listOf(owner, member, outside)) {
            val identities = listOf(
                CallerIdentity.OperatorCookie(user, credential(BusinessCredentialKey.Browser("session"))),
                CallerIdentity.OperatorBearer(user, credential(BusinessCredentialKey.Device("device"))),
                CallerIdentity.AgentCli(user, host, credential(BusinessCredentialKey.AgentCli("cli"))),
                CallerIdentity.EnvironmentAgent(env, ResourceOwner.User(user.userId, user.tenantId)),
                CallerIdentity.EnvironmentAgent(env, ResourceOwner.Tenant(user.tenantId)),
            )
            assertEquals(List(3) { user }, identities.filterIsInstance<CallerIdentity.Business>().map { it.user })
            assertEquals(identities.subList(1, 3), identities.filterIsInstance<CallerIdentity.Cli>())
        }
        assertFailsWith<IllegalArgumentException> { CallerIdentity.EnvironmentAgent(env, ResourceOwner.Platform) }
    }
}
