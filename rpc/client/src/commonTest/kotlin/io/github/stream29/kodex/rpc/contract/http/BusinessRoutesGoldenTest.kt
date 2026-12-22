package io.github.stream29.kodex.rpc.contract.http

import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.AskId
import io.github.stream29.kodex.backend.http.BusinessErrorCode
import io.github.stream29.kodex.rpc.models.EnvironmentTerminalRef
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
        val routes = BusinessRoutes.all
        assertTrue(routes.isNotEmpty())
        assertEquals(routes.size, routes.map { it.id }.toSet().size)
        assertEquals(routes.size, routes.map { it.family to it.businessMethod }.toSet().size)
        assertEquals(routes.size * 2, routes.flatMap { listOf(it.positiveTestId, it.negativeTestId) }.toSet().size)
        assertEquals(routes.size, routes.map { it.method to it.pathTemplate }.toSet().size)

        for (row in routes) {
            assertTrue(row.pathTemplate.startsWith("/api/"), row.id)
            val holes = Regex("\\{([a-zA-Z]+)}").findAll(row.pathTemplate).map { it.groupValues[1] }.toList()
            assertEquals(holes, row.url.path.map { it.name }, row.id)
            if (row.method == BusinessHttpMethod.GET) assertNull(row.requestSerializer, row.id)
            if (row.requestSerializer == null) assertEquals(0, row.requestBytes, row.id)
            if (row.response.event != null) assertNotNull(row.budget.streamIdleTimeout, row.id)
        }

        for (control in StatelessAgentRoutes.controls) {
            assertEquals(202, control.successStatus, control.id)
            assertEquals(BusinessRecovery.TurnControl, control.recovery, control.id)
            assertTrue(BusinessErrorCode.CONTROL_PAYLOAD_CONFLICT in control.domainErrors, control.id)
        }

        for (route in listOf(
            AgentBusinessRoutes.snapshot,
            AgentBusinessRoutes.history,
            GlobalBusinessRoutes.readCatalog,
            GlobalBusinessRoutes.readTabs,
        )) {
            assertEquals(BusinessHttpMethod.POST, route.method, route.id)
            assertEquals(BusinessHttpResponse.Json, route.response, route.id)
            assertNotNull(route.requestSerializer, route.id)
            assertEquals(BusinessRecovery.RetrySameQuery, route.recovery, route.id)
            assertEquals(BusinessCancellation.ReadWaitOnly, route.budget.cancellation, route.id)
        }
        assertFalse(routes.any { "workspace" in it.pathTemplate.split('/') })

        val reset = GlobalBusinessRoutes.consumeProviderUsageReset
        assertEquals("G100", reset.id)
        assertTrue(BusinessErrorCode.USAGE_RESET_NOT_AVAILABLE in reset.domainErrors)
        assertEquals(BusinessRecovery.NeverReplay, reset.recovery)
        assertEquals(BusinessCancellation.AcceptedWorkOwned, reset.budget.cancellation)

        val redirectRoute = GlobalBusinessRoutes.getMcpOAuthRedirectUri
        assertEquals("G122", redirectRoute.id)
        assertEquals(BusinessHttpMethod.GET, redirectRoute.method)
        assertEquals("/api/oauth/mcp/redirect-uri", redirectRoute.pathTemplate)
        assertEquals(BusinessRecovery.RetrySameQuery, redirectRoute.recovery)
        assertEquals(BusinessCancellation.ReadWaitOnly, redirectRoute.budget.cancellation)
        assertTrue(BusinessErrorCode.UNAVAILABLE in redirectRoute.domainErrors)
        assertTrue(BusinessErrorCode.UNAVAILABLE in GlobalBusinessRoutes.startOAuthAttempt.domainErrors)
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
