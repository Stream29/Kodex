package io.github.stream29.kodex.rpc.contract.http

import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.AskId
import io.github.stream29.kodex.backend.http.BusinessErrorCode
import io.github.stream29.kodex.env.protocol.EnvironmentEnrollmentRedeemPath
import io.github.stream29.kodex.rpc.models.AccountEmailCodeRequest
import io.github.stream29.kodex.rpc.models.AccountEmailStatus
import io.github.stream29.kodex.rpc.models.AuthSession
import io.github.stream29.kodex.rpc.models.ConfirmEmailRequest
import io.github.stream29.kodex.rpc.models.EmailCodeResult
import io.github.stream29.kodex.rpc.models.EmailConfirmation
import io.github.stream29.kodex.rpc.models.InvitationAcceptance
import io.github.stream29.kodex.rpc.models.InviteEmailCodeRequest
import io.github.stream29.kodex.rpc.models.SwitchResult
import io.github.stream29.kodex.rpc.models.SwitchResultQuery
import io.github.stream29.kodex.rpc.models.TenantInvitationPreview
import io.github.stream29.kodex.tool.spawnterminal.ScriptRunRef
import kotlinx.serialization.SerializationException
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class BusinessRoutesGoldenTest {
    @Test
    fun routeRegistryUpHoldsStructuralAndContractInvariants() {
        val routes = BusinessRoutes.all + AuthRoutes.all
        assertTrue(routes.isNotEmpty())
        assertEquals(routes.size, routes.map { it.id }.toSet().size)
        assertEquals(routes.size, routes.map { it.family to it.businessMethod }.toSet().size)
        assertEquals(routes.size, routes.map { it.method to it.pathTemplate }.toSet().size)

        for (row in routes) {
            val holes = Regex("\\{([a-zA-Z]+)}").findAll(row.pathTemplate).map { it.groupValues[1] }.toList()
            assertEquals(holes, row.url.path.map { it.name }, row.id)
            if (row.method == BusinessHttpMethod.GET) assertNull(row.requestSerializer, row.id)
            if (row.requestSerializer == null) assertEquals(0, row.requestBytes, row.id)
            if (row.response.event != null) assertNotNull(row.budget.streamIdleTimeout, row.id)
        }
    }

    @Test
    fun accountBoundaryAndRevisionContracts() {
        assertTrue(BusinessRoutes.all.none { it.relativePath.startsWith("/settings/backend/") || it.family == BusinessFamily.Auth })
        assertTrue(AuthRoutes.all.all { it.family == BusinessFamily.Auth && it.pathTemplate.startsWith("/api/v1/") })
        assertEquals(EnvironmentEnrollmentRedeemPath, AuthRoutes.redeemEnvironment.pathTemplate)
        assertEquals(
            setOf("/api/v1/auth/device/pending", "/api/v1/auth/device/decide",
                "/api/v1/auth/passkey/register/options", "/api/v1/auth/passkey/register/verify"),
            AuthRoutes.authenticated.map { it.pathTemplate }.toSet(),
        )
        for (route in listOf(
            AuthRoutes.lookupTenantInvitation,
            AuthRoutes.sendInvitationEmailCode,
            AuthRoutes.acceptTenantInvitation,
        )) {
            assertEquals(BusinessHttpMethod.POST, route.method)
            assertEquals(BusinessHttpResponse.Json, route.response)
            assertEquals(200, route.successStatus)
            assertTrue(route.url.query.isEmpty() && route.url.path.isEmpty())
            assertFalse(route.requiresExpectedSubject)
            assertTrue(route !in AuthRoutes.authenticated)
            assertTrue(BusinessErrorCode.INVALID_INVITATION in route.domainErrors)
        }
        assertEquals(TenantInvitationPreview.serializer(), AuthRoutes.lookupTenantInvitation.responseSerializer)
        assertEquals(
            setOf(BusinessErrorCode.INVALID_INVITATION, BusinessErrorCode.RATE_LIMITED, BusinessErrorCode.FORBIDDEN),
            AuthRoutes.lookupTenantInvitation.domainErrors,
        )
        assertEquals("AU17", AuthRoutes.sendInvitationEmailCode.id)
        assertEquals("/api/v1/auth/invitations/email-code", AuthRoutes.sendInvitationEmailCode.pathTemplate)
        assertEquals(InviteEmailCodeRequest.serializer(), AuthRoutes.sendInvitationEmailCode.requestSerializer)
        assertEquals(EmailCodeResult.serializer(), AuthRoutes.sendInvitationEmailCode.responseSerializer)
        assertEquals(BusinessBudget.W, AuthRoutes.sendInvitationEmailCode.budget)
        assertEquals(BusinessRecovery.NeverReplay, AuthRoutes.sendInvitationEmailCode.recovery)
        assertEquals(
            setOf(
                BusinessErrorCode.INVALID_INVITATION,
                BusinessErrorCode.EMAIL_VERIFICATION_DISABLED,
                BusinessErrorCode.BUSY,
                BusinessErrorCode.RATE_LIMITED,
                BusinessErrorCode.FORBIDDEN,
            ),
            AuthRoutes.sendInvitationEmailCode.domainErrors,
        )
        assertEquals(InvitationAcceptance.serializer(), AuthRoutes.acceptTenantInvitation.responseSerializer)
        assertEquals(BusinessBudget.W, AuthRoutes.acceptTenantInvitation.budget)
        assertEquals(
            setOf(
                BusinessErrorCode.INVALID_INVITATION,
                BusinessErrorCode.EMAIL_VERIFICATION_DISABLED,
                BusinessErrorCode.RESOURCE_NAME_CONFLICT,
                BusinessErrorCode.BUSY,
                BusinessErrorCode.RATE_LIMITED,
                BusinessErrorCode.FORBIDDEN,
            ),
            AuthRoutes.acceptTenantInvitation.domainErrors,
        )
        assertEquals(BusinessRecovery.NeverReplay, AuthRoutes.acceptTenantInvitation.recovery)
        assertTrue(AuthRoutes.all.none { BusinessErrorCode.UPGRADE_REQUIRED in it.domainErrors })

        val accountStatus = GlobalBusinessRoutes.accountEmail
        val accountCode = GlobalBusinessRoutes.sendAccountEmailCode
        val accountConfirm = GlobalBusinessRoutes.confirmAccountEmail
        for (route in listOf(accountStatus, accountCode, accountConfirm)) {
            assertTrue(route in GlobalBusinessRoutes.all)
            assertEquals(BusinessScope.Access, route.scope)
            assertEquals(BusinessHttpResponse.Json, route.response)
            assertEquals(200, route.successStatus)
            assertTrue(route.url.query.isEmpty() && route.url.path.isEmpty())
            assertTrue(route.requiresExpectedSubject)
        }
        assertEquals("G147", accountStatus.id)
        assertEquals(BusinessHttpMethod.GET, accountStatus.method)
        assertEquals("/api/access/email", accountStatus.pathTemplate)
        assertNull(accountStatus.requestSerializer)
        assertEquals(AccountEmailStatus.serializer(), accountStatus.responseSerializer)
        assertEquals(BusinessBudget.Q, accountStatus.budget)
        assertEquals(BusinessRecovery.RetrySameQuery, accountStatus.recovery)
        assertTrue(accountStatus.domainErrors.isEmpty())

        assertEquals("G148", accountCode.id)
        assertEquals(BusinessHttpMethod.POST, accountCode.method)
        assertEquals("/api/access/email/code", accountCode.pathTemplate)
        assertEquals(AccountEmailCodeRequest.serializer(), accountCode.requestSerializer)
        assertEquals(EmailCodeResult.serializer(), accountCode.responseSerializer)
        assertEquals(BusinessBudget.W, accountCode.budget)
        assertEquals(BusinessRecovery.NeverReplay, accountCode.recovery)
        assertEquals(setOf(BusinessErrorCode.EMAIL_VERIFICATION_DISABLED), accountCode.domainErrors)

        assertEquals("G149", accountConfirm.id)
        assertEquals(BusinessHttpMethod.POST, accountConfirm.method)
        assertEquals("/api/access/email/confirm", accountConfirm.pathTemplate)
        assertEquals(ConfirmEmailRequest.serializer(), accountConfirm.requestSerializer)
        assertEquals(EmailConfirmation.serializer(), accountConfirm.responseSerializer)
        assertEquals(BusinessBudget.W, accountConfirm.budget)
        assertEquals(BusinessRecovery.NeverReplay, accountConfirm.recovery)
        assertEquals(setOf(BusinessErrorCode.EMAIL_VERIFICATION_DISABLED), accountConfirm.domainErrors)
    }

    @Test
    fun sharedSettingsRecoveryAndNullConflictAreLayerIndependent() {
        val read = GlobalBusinessRoutes.getSharedSettings
        val stream = GlobalBusinessRoutes.getSharedSettingsFlow
        assertEquals(BusinessRecovery.RetrySameQuery, read.recovery)
        assertEquals(BusinessRecovery.RefreshSnapshot, stream.recovery)
        assertEquals(BusinessHttpResponse.Snapshot, stream.response)
        for (route in listOf(read, stream)) {
            assertTrue(route.requiresExpectedSubject)
            assertFailsWith<IllegalArgumentException> { route.decodeValue("null".encodeToByteArray()) }
        }
        for (route in listOf(GlobalBusinessRoutes.compareAndSetUserSettings, GlobalBusinessRoutes.compareAndSetTenantSettings)) {
            assertTrue(route.requiresExpectedSubject)
            assertEquals(BusinessRecovery.NeverReplay, route.recovery)
            assertNull(route.decodeValue("null".encodeToByteArray()))
        }
    }

    @Test
    fun typedUrlBoundsAndStrictMultiplicity() {
        val ask = StatelessAgentRoutes.submitAskUserAnswer.url
        assertEquals(
            BusinessParameters.Ask(AgentId(Int.MAX_VALUE), AskId(2_147_483_648L)),
            ask.decode(mapOf("agentId" to listOf("2147483647"), "askId" to listOf("2147483648")), emptyMap()),
        )
        assertFailsWith<SerializationException> {
            ask.decode(mapOf("agentId" to listOf("2147483648"), "askId" to listOf("3")), emptyMap())
        }
        assertFailsWith<SerializationException> {
            ask.decode(mapOf("agentId" to listOf("1"), "askId" to listOf("3", "4")), emptyMap())
        }
        for (bad in listOf("-1", "-0", "+1", "01", "9223372036854775808", "1e0", "١")) {
            assertFailsWith<SerializationException> {
                ask.decode(mapOf("agentId" to listOf("1"), "askId" to listOf(bad)), emptyMap())
            }
        }
        for (value in listOf(0L, 3L, 2_147_483_648L, Long.MAX_VALUE)) {
            val params = BusinessParameters.Ask(AgentId(3556), AskId(value))
            val tokens = ask.encode(params)
            assertEquals(mapOf("agentId" to "3556", "askId" to value.toString()), tokens.path)
            assertTrue(tokens.query.isEmpty())
            assertEquals(params, ask.decode(tokens.path.mapValues { listOf(it.value) }, emptyMap()))
        }
        assertEquals(AgentId(1), StatelessAgentRoutes.headChanges.url.decode(mapOf("agentId" to listOf("1")), emptyMap()).agentId)
        assertEquals(Unit, GlobalBusinessRoutes.listPasskeys.url.decode(emptyMap(), emptyMap()))

        val follow = GlobalBusinessRoutes.followEnvironmentTerminalOutput.url
        val followParams = BusinessParameters.TerminalFollow(ScriptRunRef("AAAAAAAAAAAAAAAAAAAAAA"), ULong.MAX_VALUE)
        val followTokens = follow.encode(followParams)
        assertEquals("18446744073709551615", followTokens.query["offset"])
        assertEquals(
            followParams,
            follow.decode(followTokens.path.mapValues { listOf(it.value) }, followTokens.query.mapValues { listOf(it.value) }),
        )
    }

    @Test
    fun switchResultRouteContractIsReadOnlyAndAgentScoped() {
        val route = StatelessAgentRoutes.switchResult
        assertTrue(route in StatelessAgentRoutes.routes)
        assertTrue(route in AgentBusinessRoutes.all)
        assertTrue(route in BusinessRoutes.all)
        assertTrue(StatelessAgentRoutes.controls.none { it.id == route.id })
        assertTrue(StatelessAgentRoutes.subscriptions.none { it.id == route.id })
        assertEquals("A70", route.id)
        assertEquals(BusinessFamily.Agent, route.family)
        assertEquals(BusinessHttpMethod.POST, route.method)
        assertEquals("/agents/{agentId}/execution/reconfigure/result", route.relativePath)
        assertEquals("/api/agents/{agentId}/execution/reconfigure/result", route.pathTemplate)
        assertEquals("switchResult", route.businessMethod)
        assertEquals(BusinessScope.AgentConfiguration, route.scope)
        assertEquals(BusinessHttpResponse.Json, route.response)
        assertEquals(200, route.successStatus)
        assertEquals(BusinessBudget.Q, route.budget)
        assertEquals(BusinessRecovery.RetrySameQuery, route.recovery)
        assertEquals(
            setOf(BusinessErrorCode.AGENT_NOT_FOUND, BusinessErrorCode.REVERT_CLOCK_MISMATCH),
            route.domainErrors,
        )
        assertFalse(route.requiresExpectedSubject)
        assertEquals(SwitchResultQuery.serializer(), route.requestSerializer)
        assertEquals(SwitchResult.serializer(), route.responseSerializer)

        val params = BusinessParameters.Agent(AgentId(42))
        val tokens = route.url.encode(params)
        assertEquals(mapOf("agentId" to "42"), tokens.path)
        assertTrue(tokens.query.isEmpty())
        assertEquals(params, route.url.decode(tokens.path.mapValues { listOf(it.value) }, emptyMap()))
    }
}
