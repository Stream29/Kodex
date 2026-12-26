package io.github.stream29.kodex.rpc.contract.http

import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.AskId
import io.github.stream29.kodex.backend.http.BusinessErrorCode
import io.github.stream29.kodex.env.protocol.EnvironmentEnrollmentRedeemPath
import io.github.stream29.kodex.tool.spawnterminal.EnvironmentTerminalRef
import kotlinx.serialization.SerializationException
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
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
        for (route in listOf(AuthRoutes.acceptTenantInvitation, AuthRoutes.lookupTenantInvitation)) {
            assertEquals(BusinessHttpMethod.POST, route.method)
            assertTrue(route.url.query.isEmpty() && route.url.path.isEmpty())
            assertTrue(BusinessErrorCode.INVALID_INVITATION in route.domainErrors)
        }
        assertEquals(BusinessRecovery.NeverReplay, AuthRoutes.acceptTenantInvitation.recovery)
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
        val followParams = BusinessParameters.TerminalFollow(EnvironmentTerminalRef("AAAAAAAAAAAAAAAAAAAAAA"), ULong.MAX_VALUE)
        val followTokens = follow.encode(followParams)
        assertEquals("18446744073709551615", followTokens.query["offset"])
        assertEquals(
            followParams,
            follow.decode(followTokens.path.mapValues { listOf(it.value) }, followTokens.query.mapValues { listOf(it.value) }),
        )
    }
}
