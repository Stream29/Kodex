package io.github.stream29.kodex.rpc.contract.http

import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.AskId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.HistoryPosition
import io.github.stream29.kodex.agentstorage.contract.AgentHistoryQuery
import io.github.stream29.kodex.agentstorage.contract.RevertClock
import io.github.stream29.kodex.agentstorage.contract.TimelineHead
import io.github.stream29.kodex.backend.http.BusinessErrorCode
import io.github.stream29.kodex.backend.http.businessProtocolError
import io.github.stream29.kodex.env.protocol.EnvironmentEnrollmentRedeemPath
import io.github.stream29.kodex.identity.TenantId
import io.github.stream29.kodex.identity.TenantRole
import io.github.stream29.kodex.identity.UserId
import io.github.stream29.kodex.rpc.client.http.BusinessHttpReply
import io.github.stream29.kodex.rpc.client.http.BusinessHttpRequest
import io.github.stream29.kodex.rpc.client.http.BusinessHttpTransport
import io.github.stream29.kodex.rpc.client.http.ExpectedSubject
import io.github.stream29.kodex.rpc.client.http.businessHttpClient
import io.github.stream29.kodex.rpc.client.http.httpAgentBusiness
import io.github.stream29.kodex.rpc.models.AccountEmailCodeRequest
import io.github.stream29.kodex.rpc.models.AccountEmailStatus
import io.github.stream29.kodex.rpc.models.AgentSnapshotQuery
import io.github.stream29.kodex.rpc.models.AuthSession
import io.github.stream29.kodex.rpc.models.ConfirmEmailRequest
import io.github.stream29.kodex.rpc.models.EmailCodeResult
import io.github.stream29.kodex.rpc.models.EmailConfirmation
import io.github.stream29.kodex.rpc.models.InvitationAcceptance
import io.github.stream29.kodex.rpc.models.InviteEmailCodeRequest
import io.github.stream29.kodex.rpc.models.TenantInvitationPreview
import io.github.stream29.kodex.tool.spawnterminal.ScriptRunRef
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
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
    fun retiredConfigurationPathStillRequiresProtocolUpgrade() {
        assertTrue(BusinessRoutes.all.none { it.pathTemplate == "/api/agents/{agentId}/execution/reconfigure/result" })
        val expected = "0.23.1"
        for (headers in listOf(null, emptyList(), listOf("0.23.0"), listOf(expected, expected))) {
            val error = assertNotNull(businessProtocolError(expected, headers))
            assertEquals(BusinessErrorCode.UPGRADE_REQUIRED, error)
            assertEquals(426, error.status)
        }
        assertNull(businessProtocolError(expected, listOf(expected)))
    }

    @Test
    fun agentSnapshotAndHistoryRequireAndPropagateExpectedSubject() = runTest {
        assertTrue(AgentBusinessRoutes.snapshot.requiresExpectedSubject)
        assertTrue(AgentBusinessRoutes.history.requiresExpectedSubject)
        for (route in AgentBusinessRoutes.all) {
            if (route !== AgentBusinessRoutes.snapshot && route !== AgentBusinessRoutes.history) {
                assertFalse(route.requiresExpectedSubject, route.id)
            }
        }

        val captured = mutableListOf<BusinessHttpRequest>()
        val client = businessHttpClient(
            "0.23.2",
            object : BusinessHttpTransport {
                override suspend fun open(owner: CoroutineScope, request: BusinessHttpRequest): BusinessHttpReply {
                    captured += request
                    throw IllegalStateException("capture-only")
                }
            },
        )
        val userId = UserId("00000000-0000-4000-8000-000000000001")
        val tenantId = TenantId("00000000-0000-4000-8000-000000000002")
        val session = AuthSession(
            authenticated = true,
            businessProtocol = "0.23.2",
            backendInstanceId = "backend-1",
            userId = userId,
            username = "alice",
            displayName = "Alice",
            tenantId = tenantId,
            tenantName = "Tenant",
            role = TenantRole.Member,
        )
        val expected = encodeExpectedSubject("backend-1", userId, tenantId)
        val head = TimelineHead(RevertClock(3L), 40L)
        val cachedOlder = AgentHistoryQuery.CachedOlder(
            atHead = head,
            beforeInclusive = 35L,
            size = 32,
            candidates = listOf(
                AgentHistoryQuery.CachedOlder.Candidate(
                    anchorPosition = HistoryPosition(30L, 0),
                    firstPosition = HistoryPosition(10L, 0),
                    lastPosition = HistoryPosition(29L, 1),
                ),
            ),
        )

        val bound = httpAgentBusiness(client, session)
        assertFailsWith<IllegalStateException> { bound.snapshot(AgentId(7), AgentSnapshotQuery.Core(head)) }
        assertEquals(expected, captured.last().expectedSubject)

        assertFailsWith<IllegalStateException> { bound.history(AgentId(7), cachedOlder) }
        assertEquals(expected, captured.last().expectedSubject)

        assertFailsWith<IllegalStateException> { bound.renameAgent(AgentId(7), "next") }
        assertNull(captured.last().expectedSubject)

        val unbound = httpAgentBusiness(client)
        withContext(ExpectedSubject(expected)) {
            assertFailsWith<IllegalStateException> { unbound.snapshot(AgentId(7), AgentSnapshotQuery.Core(head)) }
            assertNull(captured.last().expectedSubject)

            assertFailsWith<IllegalStateException> { unbound.history(AgentId(7), cachedOlder) }
            assertNull(captured.last().expectedSubject)
        }

        assertFailsWith<IllegalArgumentException> {
            httpAgentBusiness(client, AuthSession(false, "0.23.2", passkeyAvailable = false))
        }
    }
}
