package io.github.stream29.kodex.cli.app

import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.acp.contract.AcpClientConfig
import io.github.stream29.kodex.acp.contract.AcpConfigOption
import io.github.stream29.kodex.acp.contract.AcpEnvironmentSummary
import io.github.stream29.kodex.backend.http.BusinessCallException
import io.github.stream29.kodex.backend.http.BusinessCallFailure
import io.github.stream29.kodex.backend.http.BusinessError
import io.github.stream29.kodex.backend.http.BusinessErrorCode
import io.github.stream29.kodex.env.protocol.EnvironmentCapabilities
import io.github.stream29.kodex.env.protocol.EnvironmentDescriptor
import io.github.stream29.kodex.env.protocol.EnvironmentId
import io.github.stream29.kodex.env.protocol.EnvironmentStatus
import io.github.stream29.kodex.env.protocol.OsPlatform
import io.github.stream29.kodex.rpc.client.http.BusinessHttpClient
import io.github.stream29.kodex.rpc.client.http.httpGlobalBusiness
import io.github.stream29.kodex.rpc.client.http.httpOAuthAttemptBusiness
import io.github.stream29.kodex.rpc.contract.http.AgentBusiness
import io.github.stream29.kodex.rpc.contract.http.BusinessHttpRoute
import io.github.stream29.kodex.rpc.contract.http.BusinessParameters
import io.github.stream29.kodex.rpc.contract.http.BusinessRequests
import io.github.stream29.kodex.rpc.contract.http.FrontendBusiness
import io.github.stream29.kodex.rpc.contract.http.GlobalBusiness
import io.github.stream29.kodex.rpc.contract.http.GlobalBusinessRoutes as G
import io.github.stream29.kodex.rpc.models.AttemptRef
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue
import kotlin.time.Instant
import kotlinx.coroutines.flow.Flow
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject

val cliAcpTest by testSuite {
    test("ACP client and environment subcommands appear in tool discovery") {
        val lines = collectToolListLines(KodexCommand()).filter { it.startsWith("kodex acp ") }
        assertEquals(
            setOf("envs", "client list", "client add", "client probe", "client delete"),
            lines.map { it.removePrefix("kodex acp ").substringBefore('\t') }.toSet(),
        )
    }

    test("envs emits online environments from GlobalBusiness") {
        val acp = RecordingAcp()
        assertEquals(
            mapOf("environment_name" to JsonPrimitive("dev"), "online" to JsonPrimitive(true)),
            acp.run("envs").jsonArray.single().jsonObject.toMap(),
        )
        assertEquals<List<List<Any?>>>(listOf(listOf("envs")), acp.calls)
    }

    test("client list emits saved profiles as a JSON array") {
        val acp = RecordingAcp()
        val profile = acp.run("client", "list").jsonArray.single().jsonObject
        assertEquals(JsonPrimitive(fixtureClient.id), profile["id"])
        assertEquals(JsonPrimitive(fixtureEnvironment.displayName), profile["environment_name"])
        assertEquals(listOf("listClientConfigs"), acp.calls.single())
    }

    test("client add resolves the environment name and probes the generated ID") {
        val acp = RecordingAcp()
        val profile = acp.run(
            "client", "add", "--name", fixtureClient.name, "--env", fixtureEnvironment.displayName,
            "--command", fixtureClient.command, "--arg=--acp", "--arg", "settings with spaces",
            "--default", "model=test=v2", "--default", "mode=review", "--probe",
            environments = listOf(fixtureEnvironment),
        ).jsonObject
        assertEquals(JsonPrimitive(fixtureClient.id), profile["id"])
        assertEquals(JsonPrimitive("model"), profile.getValue("cached_config_options").jsonArray.single().jsonObject["id"])
        assertEquals<List<List<Any?>>>(
            listOf(
                listOf("getEnvironments"),
                listOf(
                    "upsertClientConfig", null, fixtureClient.name, fixtureEnvironment.environmentId.value,
                    fixtureClient.command, listOf("--acp", "settings with spaces"), mapOf("model" to "test=v2", "mode" to "review"),
                ),
                listOf("probeClientConfigOptions", fixtureClient.id, null),
            ),
            acp.calls,
        )
    }

    test("client add accepts an explicit profile ID and an environment ID without probing") {
        val acp = RecordingAcp()
        val profile = acp.run(
            "client", "add", "--id", "existing", "--name", fixtureClient.name,
            "--env", fixtureEnvironment.environmentId.value, "--command", fixtureClient.command,
            environments = listOf(fixtureEnvironment),
        ).jsonObject
        assertEquals(JsonPrimitive("existing"), profile["id"])
        assertTrue(profile.getValue("cached_config_options").jsonArray.isEmpty())
        assertEquals<List<List<Any?>>>(
            listOf(
                listOf("getEnvironments"),
                listOf(
                    "upsertClientConfig", "existing", fixtureClient.name, fixtureEnvironment.environmentId.value,
                    fixtureClient.command, emptyList<String>(), emptyMap<String, String>(),
                ),
            ),
            acp.calls,
        )
    }

    test("client add rejects unknown and ambiguous environment names before saving") {
        val acp = RecordingAcp()
        val matches = listOf(fixtureEnvironment, fixtureEnvironment.copy(environmentId = EnvironmentId("other-env")))
        for ((selector, diagnostic) in listOf("missing" to "Unknown execution environment", fixtureEnvironment.displayName to "multiple environments")) {
            val error = assertFailsWith<IllegalArgumentException> {
                acp.run(
                    "client", "add", "--name", fixtureClient.name, "--env", selector, "--command", fixtureClient.command,
                    environments = matches,
                )
            }
            assertContains(checkNotNull(error.message), diagnostic)
        }
        assertEquals<List<List<Any?>>>(listOf(listOf("getEnvironments"), listOf("getEnvironments")), acp.calls)
    }

    test("client probe forwards the profile ID and optional working directory") {
        val acp = RecordingAcp()
        val profile = acp.run("client", "probe", "--id", fixtureClient.id, "--cwd", "/work").jsonObject
        assertEquals(JsonPrimitive(fixtureClient.id), profile["id"])
        assertEquals(JsonPrimitive("model"), profile.getValue("cached_config_options").jsonArray.single().jsonObject["id"])
        acp.run("client", "probe", "--id", fixtureClient.id)
        assertEquals<List<List<Any?>>>(
            listOf(
                listOf("probeClientConfigOptions", fixtureClient.id, "/work"),
                listOf("probeClientConfigOptions", fixtureClient.id, null),
            ),
            acp.calls,
        )
    }

    test("client delete emits the profile ID and whether it was deleted") {
        val acp = RecordingAcp()
        val deleted = acp.run("client", "delete", "--id", fixtureClient.id).jsonObject
        assertEquals(JsonPrimitive(fixtureClient.id), deleted["id"])
        assertEquals(JsonPrimitive(true), deleted["deleted"])
        assertEquals(JsonPrimitive(false), acp.run("client", "delete", "--id", "missing").jsonObject["deleted"])
        assertEquals<List<List<Any?>>>(
            listOf(listOf("deleteClientConfig", fixtureClient.id), listOf("deleteClientConfig", "missing")),
            acp.calls,
        )
    }

    test("client delete explains a profile conflict without rewriting other business errors") {
        val acp = RecordingAcp()
        fun reported(code: BusinessErrorCode) = BusinessCallException(
            BusinessCallFailure.Reported(BusinessError(code, "fixture-request")),
        )
        acp.clientDeleteFailure = reported(BusinessErrorCode.ACP_CLIENT_CONFIG_CONFLICT)
        val conflict = assertFailsWith<IllegalStateException> { acp.run("client", "delete", "--id", fixtureClient.id) }
        assertContains(conflict.message.orEmpty(), "including archived sessions")
        assertEquals(acp.clientDeleteFailure, conflict.cause)

        acp.clientDeleteFailure = reported(BusinessErrorCode.FORBIDDEN)
        assertEquals(
            acp.clientDeleteFailure,
            assertFailsWith<BusinessCallException> { acp.run("client", "delete", "--id", fixtureClient.id) },
        )
    }

    test("retired session-level ACP subcommands and invalid flags fail parsing without invoking RPC or dynamic MCP") {
        val invalidArgs = listOf(
            listOf("list"),
            listOf("spawn", "--cwd", "/work", "--client", "example"),
            listOf("status", "--session", "7"),
            listOf("read", "--session", "7"),
            listOf("submit", "--session", "7", "--message", "hi"),
            listOf("stop", "--session", "7"),
            listOf("config", "--session", "7", "--set", "model=x"),
            listOf("rename", "--session", "7", "--title", "New"),
            listOf("archive", "--session", "7"),
            listOf("delete", "--session", "7"),
            listOf("sql", "--schema"),
            listOf("client", "add", "--name", "Profile", "--command", "client"),
            listOf("client", "add", "--name", "Profile", "--env", "dev", "--command", "client", "--default", "=value"),
            listOf("client", "probe"),
            listOf("client", "delete", "--id", ""),
        )
        for (args in invalidArgs) {
            val stderr = mutableListOf<String>()
            val code = dispatchCli(
                arguments = listOf("acp") + args,
                output = { message, isError -> if (isError) stderr += message else error("Unexpected stdout: $message") },
                withMcpDomains = { _, _ -> error("ACP must not use dynamic MCP discovery") },
                execute = { error("Unexpected execution for $args") },
            )
            assertNotEquals(0, code, "$args")
            assertTrue(stderr.isNotEmpty(), "$args")
        }
    }
}

private suspend fun RecordingAcp.run(
    vararg args: String,
    expectedExit: Int = 0,
    environments: List<EnvironmentDescriptor>? = null,
): JsonElement {
    this.environments = environments
    val stdout = mutableListOf<String>()
    val services = object : FrontendBusiness {
        override val global: GlobalBusiness = httpGlobalBusiness(this@run, httpOAuthAttemptBusiness(this@run))
        override val agent: AgentBusiness get() = error("ACP must not use agent business")
    }
    val code = dispatchCli(
        arguments = listOf("acp") + args,
        output = { message, _ -> error("Unexpected parser output: $message") },
        withMcpDomains = { _, _ -> error("ACP must not use dynamic MCP discovery") },
        execute = {
            executeCliToolCommand(
                assertIs<AcpToolCommand>(it), services,
                writeStdout = { stdout += it },
                writeStderr = { error("Unexpected stderr: $it") },
            )
        },
    )
    assertEquals(expectedExit, code, args.joinToString(" "))
    return Json.parseToJsonElement(stdout.single())
}

private val fixtureInstant = Instant.parse("2026-12-06T00:00:00Z")
private val fixtureEnvironment = EnvironmentDescriptor(
    environmentId = EnvironmentId("env-001"),
    displayName = "thinkpad-ubuntu",
    osPlatform = OsPlatform.Linux,
    hostname = "thinkpad",
    capabilities = EnvironmentCapabilities(),
    status = EnvironmentStatus.Online,
)
private val fixtureClient = AcpClientConfig(
    id = "custom-desktop",
    name = "Custom desktop",
    environmentId = fixtureEnvironment.environmentId.value,
    environmentName = fixtureEnvironment.displayName,
    command = "fixture-acp",
    online = true,
    updatedAt = fixtureInstant,
)

private class RecordingAcp : BusinessHttpClient {
    val calls = mutableListOf<List<Any?>>()
    var environments: List<EnvironmentDescriptor>? = null
    var clientDeleteFailure: BusinessCallException? = null

    private fun <T> record(result: T, vararg call: Any?): T = result.also { calls += call.toList() }

    override suspend fun <P, B, R> unary(
        route: BusinessHttpRoute<P, B, R>, parameters: P, body: B, mayRetry: () -> Boolean,
    ): R {
        val result: Any = when (route.id) {
            G.getEnvironments.id -> record(checkNotNull(environments) { "Unexpected getEnvironments call" }, "getEnvironments")
            G.listAcpEnvironments.id -> record(listOf(AcpEnvironmentSummary("dev", true)), "envs")
            G.listAcpClientConfigs.id -> record(listOf(fixtureClient), "listClientConfigs")
            G.upsertAcpClientConfig.id -> {
                val req = assertIs<BusinessRequests.UpsertAcpClientConfig>(body)
                record(
                    fixtureClient.copy(
                        id = req.id ?: fixtureClient.id,
                        name = req.name,
                        environmentId = req.environmentId,
                        command = req.command,
                        args = req.args,
                        defaults = req.defaults,
                    ),
                    "upsertClientConfig", req.id, req.name, req.environmentId, req.command, req.args, req.defaults,
                )
            }
            G.probeAcpClientConfigOptions.id -> {
                val req = assertIs<BusinessRequests.ProbeAcpClientConfig>(body)
                record(
                    fixtureClient.copy(
                        id = req.id,
                        cachedConfigOptions = listOf(AcpConfigOption("model", "Model", currentValue = "test")),
                    ),
                    "probeClientConfigOptions", req.id, req.cwd,
                )
            }
            G.deleteAcpClientConfig.id -> {
                val req = assertIs<BusinessRequests.DeleteAcpClientConfig>(body)
                clientDeleteFailure?.let { throw it }
                record(req.id == fixtureClient.id, "deleteClientConfig", req.id)
            }
            else -> error("Unexpected global business route: ${route.id}")
        }
        @Suppress("UNCHECKED_CAST")
        return result as R
    }

    override fun <P, B, R> snapshots(route: BusinessHttpRoute<P, B, R>, parameters: P, body: B): Flow<R> =
        error("Unexpected snapshot subscription: ${route.id}")

    override fun oauthAttemptStates(ref: AttemptRef) = error("Unexpected OAuth lookup")

    override suspend fun followText(
        start: BusinessParameters.Output, isCurrent: () -> Boolean, apply: (offset: UInt, text: String) -> Unit,
    ): Unit = error("Unexpected text follow")
}
