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
    val owner = UserContext(UserId("00000000-0000-4000-8000-000000000001"), TenantId("00000000-0000-4000-8000-000000000011"), TenantRole.Owner)
    val admin = owner.copy(userId = UserId("00000000-0000-4000-8000-000000000004"), role = TenantRole.Admin)
    val member = owner.copy(userId = UserId("00000000-0000-4000-8000-000000000005"), role = TenantRole.Member)
    val peerId = UserId("00000000-0000-4000-8000-000000000002")
    val peerAdmin = owner.copy(userId = peerId, role = TenantRole.Admin)
    val peerMember = owner.copy(userId = peerId, role = TenantRole.Member)
    val outside = owner.copy(userId = UserId("00000000-0000-4000-8000-000000000003"), tenantId = TenantId("00000000-0000-4000-8000-000000000012"))
    val env = EnvironmentId("env")

    test("three-role member transitions and ownership transfers enforce local authority and single-owner rules") {
        for (other in listOf(null, peerAdmin, peerMember)) {
            val active = listOfNotNull(owner, admin, member, other, outside)
            val callers = listOf(owner, admin, member, owner.copy(userId = UserId("00000000-0000-4000-8000-000000000006"), role = TenantRole.Admin), outside)
            val targets = listOf(owner.userId, admin.userId, member.userId, peerId, outside.userId)
            for (caller in callers) {
                val local = active.filter { it.tenantId == caller.tenantId }
                for (target in targets) {
                    val targetRow = local.singleOrNull { it.userId == target }
                    for (next in TenantRole.entries + null) {
                        val sameUser = target == caller.userId
                        val expected = when {
                            caller !in local || caller.role == TenantRole.Member || targetRow == null -> AuthReason.FORBIDDEN
                            sameUser && caller.role == TenantRole.Owner && targetRow.role == TenantRole.Owner && next != TenantRole.Owner ->
                                AuthReason.LAST_OWNER_PROTECTED
                            sameUser -> AuthReason.FORBIDDEN
                            targetRow.role == TenantRole.Owner || next == TenantRole.Owner ->
                                if (caller.role == TenantRole.Owner) AuthReason.LAST_OWNER_PROTECTED else AuthReason.FORBIDDEN
                            else -> null
                        }
                        val actual = try {
                            requireMemberTransition(caller, active, target, next)
                            null
                        } catch (failure: AuthRejected) { failure.reason }
                        assertEquals(expected, actual, "transition $active / $caller -> $target:$next")
                    }
                    val transferExpected = if (
                        caller in local && caller.role == TenantRole.Owner && targetRow != null &&
                        target != caller.userId && targetRow.role != TenantRole.Owner
                    ) null else AuthReason.FORBIDDEN
                    val transferActual = try {
                        requireOwnershipTransfer(caller, active, target)
                        null
                    } catch (failure: AuthRejected) { failure.reason }
                    assertEquals(transferExpected, transferActual, "transfer $active / $caller -> $target")
                }
            }
        }
    }

    test("device claims re-evaluate the persisted scope after role changes and fencing") {
        val daemon = DeviceTokenTarget(TokenRole.EnvironmentAgent, "daemon", env)
        val pat = DeviceTokenTarget(TokenRole.FrontendClient, "cli", null)
        for (current in listOf(owner, admin, member, null)) {
            val personal = current?.let { ResourceOwner.User(it.userId, it.tenantId) }
            val tenantExpected = if (current?.role == TenantRole.Owner || current?.role == TenantRole.Admin) {
                ResourceOwner.Tenant(current.tenantId)
            } else null
            assertEquals(tenantExpected, daemon.approvedOwner(current, ResourceScope.Tenant))
            assertNull(pat.approvedOwner(current, ResourceScope.Tenant))
            for (target in listOf(daemon, pat)) {
                assertEquals(personal, target.approvedOwner(current, null))
                assertEquals(personal, target.approvedOwner(current, ResourceScope.User))
            }
            assertNull(daemon.copy(environmentId = null).approvedOwner(current, null))
            assertNull(pat.copy(environmentId = env).approvedOwner(current, null))
            assertNull(pat.copy(role = TokenRole.AgentCli).approvedOwner(current, null))
        }
    }

    test("business identity is independent of host and credential; daemon is never a user") {
        fun credential(key: BusinessCredentialKey) = BusinessCredential(key, null, null) { true }
        val host = AgentCliHostKey(AgentId(1), "inv", env, ConnectionGeneration(1))
        for (user in listOf(owner, admin, member, outside)) {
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
