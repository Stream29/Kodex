package io.github.stream29.kodex.cli.app

import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.acp.contract.AcpSessionId
import io.github.stream29.kodex.agentschedule.contract.ScheduleRecord
import io.github.stream29.kodex.agentschedule.contract.ScheduleTarget
import io.github.stream29.kodex.agentschedule.contract.ScheduleTriggerSpec
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.rpc.client.http.BusinessHttpClient
import io.github.stream29.kodex.rpc.client.http.httpGlobalBusiness
import io.github.stream29.kodex.rpc.client.http.httpOAuthAttemptBusiness
import io.github.stream29.kodex.rpc.contract.http.AgentBusiness
import io.github.stream29.kodex.rpc.contract.http.BusinessHttpRoute
import io.github.stream29.kodex.rpc.contract.http.BusinessParameters
import io.github.stream29.kodex.rpc.contract.http.BusinessRequests
import io.github.stream29.kodex.rpc.contract.http.FrontendBusiness
import io.github.stream29.kodex.rpc.contract.http.GlobalBusinessRoutes as G
import io.github.stream29.kodex.rpc.models.AttemptRef
import kotlinx.coroutines.flow.Flow
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue
import kotlin.time.Instant

val cliScheduleTest by testSuite {
    val acpOnly = mapOf("KODEX_ACP_SESSION_ID" to "7")
    val agentOnly = mapOf("KODEX_AGENT_ID" to "7")
    val both = acpOnly + agentOnly

    test("create and list select the correct RPC and retain the legacy Agent JSON") {
        val http = ScheduleHttp()
        val acp = http.runSchedule("create", "--description", "wake", "--delay-seconds", "10", env = acpOnly).jsonObject
        val builtin = http.runSchedule("create", "--description", "wake", "--delay-seconds", "10", env = agentOnly).jsonObject
        assertEquals(JsonPrimitive(7), acp["acp_session_id"])
        assertTrue("agent_id" !in acp)
        assertEquals(JsonPrimitive(7), builtin["agent_id"])
        assertTrue("acp_session_id" !in builtin)
        assertEquals(acp, http.runSchedule("list", "--acp-session", "7", env = both).jsonArray.single())
        assertEquals(builtin, http.runSchedule("list", "-a", "7", env = both).jsonArray.single())

        val create = BusinessRequests.CreateSchedule(ScheduleTriggerSpec.DelaySeconds(10), "wake")
        val acpPath = BusinessParameters.AcpSession(AcpSessionId(7))
        val agentPath = BusinessParameters.Agent(AgentId(7))
        assertEquals<List<Triple<String, Any?, Any?>>>(
            listOf(
                Triple("G77", acpPath, create), Triple("G48", agentPath, create),
                Triple("G78", acpPath, Unit), Triple("G49", agentPath, Unit),
            ),
            http.calls,
        )
    }

    test("explicit targets bypass even invalid environment values") {
        val env = mapOf("KODEX_AGENT_ID" to "bad", "KODEX_ACP_SESSION_ID" to "0")
        val http = ScheduleHttp()
        http.runSchedule("list", "--agent", "0", env = env)
        http.runSchedule("list", "--acp-session", "8", env = env)
        assertEquals<List<Triple<String, Any?, Any?>>>(
            listOf(
                Triple("G49", BusinessParameters.Agent(AgentId(0)), Unit),
                Triple("G78", BusinessParameters.AcpSession(AcpSessionId(8)), Unit),
            ),
            http.calls,
        )
    }

    test("conflicting flags and unresolved or invalid environment targets are rejected without RPC") {
        for (command in listOf(listOf("list"), listOf("create", "--delay-seconds", "10", "-d", "wake"))) {
            val output = mutableListOf<String>()
            val exit = dispatchCli(
                arguments = listOf("schedule") + command + listOf("--agent", "7", "--acp-session", "7"),
                output = { message, _ -> output += message },
                withMcpDomains = { _, _ -> error("Schedule must not use dynamic MCP discovery") },
                execute = { error("A conflicting target must not execute") },
            )
            assertNotEquals(0, exit)
            assertContains(output.joinToString(), "--agent and --acp-session")
        }

        val http = ScheduleHttp()
        for ((env, diagnostic) in listOf(
            emptyMap<String, String>() to "Missing schedule target",
            both to "Both KODEX_AGENT_ID and KODEX_ACP_SESSION_ID",
            mapOf("KODEX_ACP_SESSION_ID" to "0") to "Invalid KODEX_ACP_SESSION_ID",
            mapOf("KODEX_AGENT_ID" to "x") to "Invalid KODEX_AGENT_ID",
        )) {
            val failure = assertFailsWith<IllegalStateException> { http.runSchedule("list", env = env) }
            assertContains(failure.message.orEmpty(), diagnostic)
        }
        assertTrue(http.calls.isEmpty())
    }
}

private suspend fun ScheduleHttp.runSchedule(vararg arguments: String, env: Map<String, String>) =
    mutableListOf<String>().let { stdout ->
        val services = object : FrontendBusiness {
            override val global = httpGlobalBusiness(this@runSchedule, httpOAuthAttemptBusiness(this@runSchedule))
            override val agent: AgentBusiness get() = error("Schedule must not use agent business")
        }
        val exit = dispatchCli(
            arguments = listOf("schedule") + arguments,
            output = { message, _ -> error("Unexpected parser output: $message") },
            withMcpDomains = { _, _ -> error("Schedule must not use dynamic MCP discovery") },
            execute = { executeCliToolCommand(assertIs<ScheduleTargetCommand>(it), services, env::get, writeStdout = { stdout += it }) },
        )
        assertEquals(0, exit)
        Json.parseToJsonElement(stdout.single())
    }

private class ScheduleHttp : BusinessHttpClient {
    val calls = mutableListOf<Triple<String, Any?, Any?>>()
    private val createdAt = Instant.parse("2026-12-06T00:00:00Z")
    private val triggerAt = Instant.parse("2026-12-06T00:00:10Z")

    override suspend fun <P, B, R> unary(
        route: BusinessHttpRoute<P, B, R>, parameters: P, body: B, mayRetry: () -> Boolean,
    ): R {
        calls += Triple(route.id, parameters, body)
        val target = when (route.id) {
            G.createSchedule.id, G.listSchedules.id ->
                ScheduleTarget.BuiltInAgent(assertIs<BusinessParameters.Agent>(parameters).agentId)
            G.createAcpSessionSchedule.id, G.listAcpSessionSchedules.id ->
                ScheduleTarget.AcpSession(assertIs<BusinessParameters.AcpSession>(parameters).acpSessionId)
            else -> error("Unexpected route: ${route.id}")
        }
        val record = ScheduleRecord(12, target, triggerAt, description = "wake", createdAt = createdAt)
        @Suppress("UNCHECKED_CAST") // The four schedule route descriptors fix the result type.
        return (if (body is BusinessRequests.CreateSchedule) record else listOf(record)) as R
    }

    override fun <P, B, R> snapshots(route: BusinessHttpRoute<P, B, R>, parameters: P, body: B): Flow<R> =
        error("Schedule must not subscribe to snapshots")

    override fun oauthAttemptStates(ref: AttemptRef) = error("Schedule must not use OAuth")

    override suspend fun followText(
        start: BusinessParameters.Output, isCurrent: () -> Boolean, apply: (offset: UInt, text: String) -> Unit,
    ): Unit = error("Schedule must not follow text")
}
