package io.github.stream29.kodex.cli.app

import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.acp.contract.AcpClientConfig
import io.github.stream29.kodex.acp.contract.AcpAskUserAnswer
import io.github.stream29.kodex.acp.contract.AcpAskUserArgs
import io.github.stream29.kodex.acp.contract.AcpCommitDirection
import io.github.stream29.kodex.acp.contract.AcpCommitRecord
import io.github.stream29.kodex.acp.contract.AcpCommitType
import io.github.stream29.kodex.acp.contract.AcpConfigOption
import io.github.stream29.kodex.acp.contract.AcpContextUsage
import io.github.stream29.kodex.acp.contract.AcpEnvironmentSummary
import io.github.stream29.kodex.acp.contract.AcpPromptPart
import io.github.stream29.kodex.acp.contract.AcpReadPage
import io.github.stream29.kodex.acp.contract.AcpReadView
import io.github.stream29.kodex.acp.contract.AcpSessionId
import io.github.stream29.kodex.acp.contract.AcpSessionStateValue
import io.github.stream29.kodex.acp.contract.AcpSessionStreamEvent
import io.github.stream29.kodex.acp.contract.AcpSessionSummary
import io.github.stream29.kodex.acp.contract.AcpSubmitReceipt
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
import io.github.stream29.kodex.rpc.contract.http.AcpBusiness
import io.github.stream29.kodex.rpc.contract.http.AgentBusiness
import io.github.stream29.kodex.rpc.contract.http.BusinessHttpRoute
import io.github.stream29.kodex.rpc.contract.http.BusinessParameters
import io.github.stream29.kodex.rpc.contract.http.FrontendBusiness
import io.github.stream29.kodex.rpc.contract.http.GlobalBusiness
import io.github.stream29.kodex.rpc.contract.http.GlobalBusinessRoutes
import io.github.stream29.kodex.rpc.models.AgentSqlDiagnostic
import io.github.stream29.kodex.rpc.models.AgentSqlError
import io.github.stream29.kodex.rpc.models.AgentSqlQueryResult
import io.github.stream29.kodex.rpc.models.AgentSqlRelation
import io.github.stream29.kodex.rpc.models.AgentSqlSchemaResult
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
    test("ACP session and client subcommands appear in tool discovery") {
        val lines = collectToolListLines(KodexCommand()).filter { it.startsWith("kodex acp ") }
        assertEquals(
            setOf(
                "envs", "list", "spawn", "status", "read", "submit", "stop", "config", "rename", "archive", "delete", "sql",
                "client list", "client add", "client probe", "client delete",
            ),
            lines.map { it.removePrefix("kodex acp ").substringBefore('\t') }.toSet(),
        )
    }

    test("envs, list, status, and read emit one JSON value from the ACP business") {
        val acp = RecordingAcp()
        assertEquals(
            mapOf("environment_name" to JsonPrimitive("dev"), "online" to JsonPrimitive(true)),
            acp.run("envs").jsonArray.single().jsonObject.toMap(),
        )
        assertEquals(JsonPrimitive(7), acp.run("list", "--env", "dev", "--include-archived").jsonArray.single().jsonObject["session_id"])
        val status = acp.run("status", "--session", "7").jsonObject
        assertEquals(JsonPrimitive(fixtureClient.id), status["client_config_id"])
        assertEquals(JsonPrimitive(fixtureClient.name), status["client_name"])
        assertTrue("provider" !in status)
        assertEquals(JsonPrimitive(0), status["pending_input_count"])
        assertEquals(JsonPrimitive("idle"), status.getValue("state").jsonObject["type"])
        assertEquals(JsonPrimitive(false), status["awaiting_recovery"])
        assertEquals(JsonPrimitive(10), status.getValue("usage").jsonObject["used"])
        assertEquals(JsonPrimitive("model"), status.getValue("config_options").jsonArray.single().jsonObject["id"])
        val page = acp.run("read", "--session", "7", "--after", "-1", "--before", "42", "--limit", "9", "--view", "messages").jsonObject
        val record = page.getValue("records").jsonArray.single().jsonObject
        assertEquals(JsonPrimitive(0), record["commit_index"])
        assertEquals(JsonPrimitive("user_message"), record["type"])
        assertTrue("seq" !in record)
        assertEquals(JsonPrimitive(50), page["latest_seq"])
        assertEquals(JsonPrimitive(true), page["has_more"])
        acp.run("read", "--session", "7")
        assertEquals<List<List<Any?>>>(
            listOf(
                listOf("envs"),
                listOf("list", "dev", true),
                listOf("status", fixtureSessionId),
                listOf("read", fixtureSessionId, -1, 42, 9, AcpReadView.Messages),
                listOf("read", fixtureSessionId, null, null, 100, AcpReadView.Full),
            ),
            acp.calls,
        )
    }

    test("spawn and submit forward raw prompts and return without streaming") {
        val acp = RecordingAcp()
        val spawned = acp.run(
            "spawn", "--client", fixtureClient.id, "--cwd", "/work",
            "--config", "model=test=v2", "--config", "mode=review", "--message", "First prompt",
        )
        assertEquals(JsonPrimitive(7), spawned.jsonObject["session_id"])
        acp.run("spawn", "--client", fixtureClient.id, "--cwd", "/work")
        acp.run("spawn", "--client", fixtureClient.id, "--cwd", "/work", "--stdin", stdin = "first line\nsecond line\n")
        val submitted = acp.run("submit", "--session", "7", "--command-id", "retry-1", "--stdin", stdin = "answer\n").jsonObject
        assertEquals(JsonPrimitive("retry-1"), submitted["command_id"])
        assertEquals(JsonPrimitive(true), submitted["accepted"])
        assertEquals(setOf("session_id", "command_id", "accepted"), submitted.keys)
        val generated = acp.run("submit", "--session", "7", "--message", "another prompt").jsonObject["command_id"]
        assertTrue(generated is JsonPrimitive && generated.content.isNotBlank())
        assertEquals<List<List<Any?>>>(
            listOf(
                listOf("spawn", fixtureClient.id, "/work", mapOf("model" to "test=v2", "mode" to "review"),
                    listOf(AcpPromptPart.Text("First prompt"))),
                listOf("spawn", fixtureClient.id, "/work", emptyMap<String, String>(), null),
                listOf("spawn", fixtureClient.id, "/work", emptyMap<String, String>(),
                    listOf(AcpPromptPart.Text("first line\nsecond line\n"))),
                listOf("submit", fixtureSessionId, listOf(AcpPromptPart.Text("answer\n")), "retry-1"),
                listOf("submit", fixtureSessionId, listOf(AcpPromptPart.Text("another prompt")), generated.content),
            ),
            acp.calls,
        )
    }

    test("status reports offline recovery and stopped; stop needs no online preflight") {
        val acp = RecordingAcp()
        acp.summary = acp.summary.copy(online = false, state = AcpSessionStateValue.Detached(), awaitingRecovery = true)
        val recovering = acp.run("status", "--session", "7").jsonObject
        assertEquals(JsonPrimitive(false), recovering["online"])
        assertEquals(JsonPrimitive(true), recovering["awaiting_recovery"])
        acp.calls.clear()
        assertEquals(JsonPrimitive(true), acp.run("stop", "--session", "7").jsonObject["stop_requested"])
        assertEquals<List<Any?>>(listOf("stop", fixtureSessionId), acp.calls.single())
        val stopped = acp.run("status", "--session", "7").jsonObject
        assertEquals(JsonPrimitive("stopped"), stopped.getValue("state").jsonObject["type"])
        assertEquals(JsonPrimitive(false), stopped["awaiting_recovery"])
        acp.run("stop", "--session", "7")
    }

    test("submit returns a nonzero exit code when the queue declines admission") {
        val acp = RecordingAcp().apply { accepted = false }
        val result = acp.run("submit", "--session", "7", "--command-id", "retry-1", "--message", "prompt", expectedExit = 1)
        assertEquals(JsonPrimitive(false), result.jsonObject["accepted"])
        assertEquals(JsonPrimitive("retry-1"), result.jsonObject["command_id"])
        assertEquals(1, acp.calls.size)
    }

    test("spawn forwards a client profile ID without requiring an environment") {
        val acp = RecordingAcp()
        val result = acp.run("spawn", "--cwd", "/work", "--client", "custom-desktop")
        assertEquals(JsonPrimitive("custom-desktop"), result.jsonObject["client_config_id"])
        assertEquals<List<Any?>>(listOf("spawn", "custom-desktop", "/work", emptyMap<String, String>(), null), acp.calls.single())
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

    test("management commands use the ACP ID and config updates the session") {
        val acp = RecordingAcp()
        assertEquals(JsonPrimitive(true), acp.run("stop", "--session", "7").jsonObject["stop_requested"])
        acp.run("config", "--session", "7", "--set", "model=test=v3")
        assertEquals(JsonPrimitive("New title"), acp.run("rename", "--session", "7", "--title", "New title").jsonObject["title"])
        assertEquals(JsonPrimitive(true), acp.run("archive", "--session", "7").jsonObject["archived"])
        assertEquals(JsonPrimitive(false), acp.run("archive", "--session", "7", "--unarchive").jsonObject["archived"])
        assertEquals(JsonPrimitive(true), acp.run("delete", "--session", "7").jsonObject["deleted"])
        assertEquals<List<List<Any?>>>(
            listOf(
                listOf("stop", fixtureSessionId),
                listOf("setSessionConfig", fixtureSessionId, "model", "test=v3"),
                listOf("rename", fixtureSessionId, "New title"),
                listOf("archive", fixtureSessionId, true),
                listOf("archive", fixtureSessionId, false),
                listOf("delete", fixtureSessionId),
            ),
            acp.calls,
        )
    }

    test("session commands fall back to KODEX_ACP_SESSION_ID but explicit options take precedence") {
        val acp = RecordingAcp()
        val env = mapOf(KodexAcpSessionIdEnvironmentVariable to " 7 ")
        acp.run("status", env = env)
        acp.run("read", env = env)
        acp.run("submit", "--message", "hello", env = env)
        acp.run("stop", env = env)
        acp.run("config", "--set", "model=fast", env = env)
        acp.run("rename", "--title", "Renamed", env = env)
        acp.run("archive", env = env)
        assertEquals<List<Any?>>(
            listOf("status", "read", "submit", "stop", "setSessionConfig", "rename", "archive"),
            acp.calls.map { it[0] },
        )
        assertTrue(acp.calls.all { it[1] == fixtureSessionId })

        acp.run("status", "--session", "8", env = env)
        assertEquals<List<Any?>>(listOf("status", AcpSessionId(8)), acp.calls.last())
    }

    test("missing or invalid ACP environment IDs do not invoke the service") {
        val acp = RecordingAcp()
        for (raw in listOf(null, "0", "-1", "abc", "2147483648")) {
            val env = if (raw == null) emptyMap() else mapOf(KodexAcpSessionIdEnvironmentVariable to raw)
            val failure = assertFailsWith<IllegalStateException> {
                acp.run("config", "--set", "model=x", env = env)
            }
            assertContains(failure.message.orEmpty(), KodexAcpSessionIdEnvironmentVariable)
        }
        assertTrue(acp.calls.isEmpty())
    }

    test("SQL uses ACP schema and query endpoints with a nonzero exit on query errors") {
        val acp = RecordingAcp()
        val schema = acp.run("sql", "--schema").jsonObject
        assertEquals(JsonPrimitive("acp_sessions"), schema.getValue("relations").jsonArray.single().jsonObject["name"])
        val query = "SELECT title FROM acp_sessions"
        assertEquals(JsonPrimitive(false), acp.run("sql", query).jsonObject["truncated"])
        val invalid = "SELECT title FROM agent_sessions"
        val result = acp.run("sql", invalid, expectedExit = 1).jsonObject
        assertEquals(JsonPrimitive("DENIED"), result.getValue("error").jsonObject["code"])
        assertEquals<List<List<Any?>>>(listOf(listOf("schema"), listOf("sql", query), listOf("sql", invalid)), acp.calls)
    }

    test("invalid flags fail parsing without invoking ACP or dynamic MCP") {
        val invalidArgs = listOf(
            listOf("spawn"),
            listOf("spawn", "--cwd", "/work"),
            listOf("spawn", "--cwd", "/work", "--client", "example", "--provider", "agy"),
            listOf("spawn", "--cwd", "/work", "--client", "example", "--env", "dev"),
            listOf("spawn", "--cwd", "/work", "--client", ""),
            listOf("spawn", "--client", "example"),
            listOf("spawn", "--cwd", "/work", "--client", "example", "--config", "=value"),
            listOf("spawn", "--cwd", "/work", "--client", "example", "--message", "text", "--stdin"),
            listOf("status", "--session", "0"),
            listOf("read", "--session", "7", "--view", "raw"),
            listOf("read", "--session", "7", "--limit", "0"),
            listOf("submit", "--session", "7"),
            listOf("config", "--provider", "agy", "--set", "model=x"),
            listOf("config", "--session", "7", "--defaults", "--set", "model=x"),
            listOf("config", "--session", "7"),
            listOf("config", "--session", "7", "--set", "model=x", "--set", "mode=y"),
            listOf("config", "--session", "7", "--set", "model"),
            listOf("rename", "--session", "7"),
            listOf("delete"),
            listOf("sql", "--schema", "SELECT 1"),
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
    stdin: String? = null,
    expectedExit: Int = 0,
    environments: List<EnvironmentDescriptor>? = null,
    env: Map<String, String> = emptyMap(),
): JsonElement {
    val stdout = mutableListOf<String>()
    val services = object : FrontendBusiness {
        override val acp: AcpBusiness = this@run
        override val global: GlobalBusiness by lazy {
            val http = EnvironmentLookupClient(checkNotNull(environments) { "Unexpected global business call" }) {
                calls += listOf("getEnvironments")
            }
            httpGlobalBusiness(http, httpOAuthAttemptBusiness(http))
        }
        override val agent: AgentBusiness get() = error("ACP must not use agent business")
    }
    val code = dispatchCli(
        arguments = listOf("acp") + args,
        output = { message, _ -> error("Unexpected parser output: $message") },
        withMcpDomains = { _, _ -> error("ACP must not use dynamic MCP discovery") },
        execute = {
            executeCliToolCommand(
                assertIs<AcpToolCommand>(it), services,
                env = env::get,
                readStdin = { checkNotNull(stdin) { "Unexpected stdin read" } },
                writeStdout = { stdout += it },
                writeStderr = { error("Unexpected stderr: $it") },
            )
        },
    )
    assertEquals(expectedExit, code, args.joinToString(" "))
    return Json.parseToJsonElement(stdout.single())
}

private val fixtureSessionId = AcpSessionId(7)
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

private class EnvironmentLookupClient(
    private val environments: List<EnvironmentDescriptor>,
    private val onLookup: () -> Unit,
) : BusinessHttpClient {
    override suspend fun <P, B, R> unary(
        route: BusinessHttpRoute<P, B, R>, parameters: P, body: B, mayRetry: () -> Boolean,
    ): R {
        check(route == GlobalBusinessRoutes.getEnvironments) { "Unexpected global business route: $route" }
        onLookup()
        @Suppress("UNCHECKED_CAST") // This route returns List<EnvironmentDescriptor>.
        return environments as R
    }

    override fun <P, B, R> snapshots(route: BusinessHttpRoute<P, B, R>, parameters: P, body: B): Flow<R> =
        error("Unexpected snapshot subscription")

    override fun oauthAttemptStates(ref: AttemptRef) = error("Unexpected OAuth lookup")

    override suspend fun followText(
        start: BusinessParameters.Output, isCurrent: () -> Boolean, apply: (offset: UInt, text: String) -> Unit,
    ): Unit = error("Unexpected text follow")
}

private class RecordingAcp : AcpBusiness {
    override fun streamCatalogNonce(): Nothing = error("Unexpected catalog watch")
    override fun followText(textKey: String): Nothing = error("Unexpected live text")
    override suspend fun countCommitsIn(sessionId: AcpSessionId, fromInclusive: Int, toInclusive: Int, types: Set<AcpCommitType>): Nothing =
        error("Unexpected commit count")
    override suspend fun queryCommits(
        sessionId: AcpSessionId, fromInclusive: Int, toInclusive: Int, types: Set<AcpCommitType>, direction: AcpCommitDirection, limit: Int,
    ): Nothing = error("Unexpected commit query")
    override suspend fun createAcpAskUser(sessionId: AcpSessionId, args: AcpAskUserArgs, waitForAnswer: Boolean): Nothing =
        error("Unexpected ask creation")
    override suspend fun submitAcpAskUserAnswer(sessionId: AcpSessionId, askId: Int, answers: AcpAskUserAnswer): Nothing =
        error("Unexpected answer")
    override suspend fun awaitAcpAskUserAnswer(sessionId: AcpSessionId, askId: Int): Nothing = error("Unexpected ask wait")
    override suspend fun keepSessionAlive(sessionId: AcpSessionId): Nothing = error("Unexpected keep-alive")

    val calls = mutableListOf<List<Any?>>()
    var accepted = true
    var clientDeleteFailure: BusinessCallException? = null
    var summary = AcpSessionSummary(
        sessionId = fixtureSessionId, environmentName = "dev", cwd = "/work", title = "Fixture", online = true,
        state = AcpSessionStateValue.Idle, configOptions = listOf(AcpConfigOption("model", "Model", currentValue = "test")),
        usage = AcpContextUsage(10, 100), createdAt = fixtureInstant, updatedAt = fixtureInstant,
        clientConfigId = fixtureClient.id, clientName = fixtureClient.name,
    )

    private fun <T> record(result: T, vararg call: Any?): T = result.also { calls += call.toList() }

    override suspend fun listEnvironments() =
        record(listOf(AcpEnvironmentSummary("dev", true)), "envs")

    override suspend fun listClientConfigs() = record(listOf(fixtureClient), "listClientConfigs")

    override suspend fun upsertClientConfig(
        id: String?, name: String, environmentId: String, command: String, args: List<String>, defaults: Map<String, String>,
    ) = record(
        fixtureClient.copy(id = id ?: fixtureClient.id, name = name, environmentId = environmentId, command = command, args = args, defaults = defaults),
        "upsertClientConfig", id, name, environmentId, command, args, defaults,
    )

    override suspend fun probeClientConfigOptions(id: String, cwd: String?) = record(
        fixtureClient.copy(id = id, cachedConfigOptions = listOf(AcpConfigOption("model", "Model", currentValue = "test"))),
        "probeClientConfigOptions", id, cwd,
    )

    override suspend fun deleteClientConfig(id: String): Boolean {
        clientDeleteFailure?.let { throw it }
        return record(id == fixtureClient.id, "deleteClientConfig", id)
    }

    override suspend fun listSessions(environmentName: String?, includeArchived: Boolean) =
        record(listOf(summary), "list", environmentName, includeArchived)

    override suspend fun spawnSession(
        clientConfigId: String, cwd: String, configOverrides: Map<String, String>, initialParts: List<AcpPromptPart>?,
    ) = record(summary.copy(clientConfigId = clientConfigId), "spawn", clientConfigId, cwd, configOverrides, initialParts)

    override suspend fun getSession(sessionId: AcpSessionId) = record(summary, "status", sessionId)

    override suspend fun readEvents(
        sessionId: AcpSessionId, afterSeq: Int?, beforeSeq: Int?, limit: Int, view: AcpReadView,
    ) = record(
        AcpReadPage(sessionId, listOf(AcpCommitRecord(0, AcpCommitType.UserMessage, fixtureInstant, "{}")), 50, true),
        "read", sessionId, afterSeq, beforeSeq, limit, view,
    )

    override fun streamSession(sessionId: AcpSessionId): Flow<AcpSessionStreamEvent> =
        error("CLI operations must not stream ACP turns")

    override suspend fun submitPrompt(sessionId: AcpSessionId, parts: List<AcpPromptPart>, commandId: String) =
        record(AcpSubmitReceipt(sessionId, commandId, accepted), "submit", sessionId, parts, commandId)

    override suspend fun stopSession(sessionId: AcpSessionId) {
        record(Unit, "stop", sessionId)
        summary = summary.copy(state = AcpSessionStateValue.Stopped, awaitingRecovery = false)
    }

    override suspend fun setSessionConfig(sessionId: AcpSessionId, configId: String, value: String) =
        record(summary, "setSessionConfig", sessionId, configId, value)

    override suspend fun renameSession(sessionId: AcpSessionId, title: String) =
        record(summary.copy(title = title), "rename", sessionId, title)

    override suspend fun setArchived(sessionId: AcpSessionId, archived: Boolean) =
        record(summary.copy(archived = archived), "archive", sessionId, archived)

    override suspend fun deleteSession(sessionId: AcpSessionId) = record(true, "delete", sessionId)

    override suspend fun queryAcpSql(sql: String): AgentSqlQueryResult = record(
        if ("agent_sessions" in sql) {
            AgentSqlQueryResult(0, error = AgentSqlDiagnostic(AgentSqlError.DENIED, "Not an ACP relation"), engine = "postgresql")
        } else {
            AgentSqlQueryResult(0, listOf("title"), listOf(listOf(JsonPrimitive("Fixture"))), false, engine = "postgresql")
        },
        "sql", sql,
    )

    override suspend fun getAcpSqlSchema() = record(
        AgentSqlSchemaResult(
            listOf(AgentSqlRelation("acp_sessions", false, emptyList(), emptyList(), emptyList())),
            emptyList(), emptyMap(), emptyList(), engine = "postgresql",
        ),
        "schema",
    )
}
