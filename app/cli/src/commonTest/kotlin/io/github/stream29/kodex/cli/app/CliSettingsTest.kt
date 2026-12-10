package io.github.stream29.kodex.cli.app

import de.infix.testBalloon.framework.core.TestCompartment
import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentProviderConfig
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentProviderSelection
import io.github.stream29.kodex.app.faketest.fakeDefaultBackendSettings
import io.github.stream29.kodex.app.faketest.fakeDeleteTestDirectory
import io.github.stream29.kodex.app.faketest.withFakeBackendServices
import io.github.stream29.kodex.cli.rpc.RpcServices
import io.github.stream29.kodex.mcp.contract.McpServerConfiguration
import io.github.stream29.kodex.openai.OpenAiModelId
import io.github.stream29.kodex.rpc.client.RestoringRpcClient
import io.github.stream29.kodex.rpc.contract.GlobalRpc
import io.github.stream29.kodex.rpc.contract.http.FrontendBusiness
import io.github.stream29.kodex.rpc.inmemory.withInMemoryRpc
import io.github.stream29.kodex.rpc.models.BackendSettings
import kotlin.random.Random
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.test.fail
import kotlinx.io.files.Path
import kotlinx.io.files.SystemTemporaryDirectory
import kotlinx.rpc.registerService
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject

private val cliSettingsPayloadJson = Json { encodeDefaults = true }

val cliSettingsTest by testSuite(compartment = { TestCompartment.RealTime }) {
    test("settings get prints the full snapshot; set accepts inline JSON and stdin") {
        withSettingsBackend { backend, services ->
            val initial = backend.current
            val get = services.runSettings("get")
            get.assertSuccess()
            val json = get.stdout.single()
            assertEquals(initial, CliToolJson.decodeFromString(BackendSettings.serializer(), json))
            assertContains(CliToolJson.parseToJsonElement(json).jsonObject.keys, "hooks")
            assertContains(json, "fixture-embedded-credential")

            val stdio = assertIs<McpServerConfiguration.Stdio>(initial.mcpServers.getValue("fixture"))
            val inlineUpdate = initial.copy(
                mcpServers = mapOf("fixture" to stdio.copy(command = "cd 'new dir' && TOKEN='new fixture token' fixture --stdio")),
            )
            val inline = services.runSettings("set", "--json", cliSettingsPayloadJson.encodeToString(inlineUpdate))
            inline.assertSuccess()
            assertTrue(inline.stdout.isEmpty())
            assertEquals(inlineUpdate, backend.current)

            // Get output may be fed unchanged into set, including default-valued fields and credentials.
            val stdin = services.runSettings("set", "--stdin", stdin = json)
            stdin.assertSuccess()
            assertTrue(stdin.stdout.isEmpty())
            assertEquals(initial, backend.current)
            assertEquals(3, backend.reads)
            assertEquals(listOf(initial to inlineUpdate, inlineUpdate to initial), backend.writes)
        }
    }

    test("settings set requires exactly one payload source before entering execution") {
        for (args in listOf(listOf("settings", "set"), listOf("settings", "set", "--json", "{}", "--stdin"))) {
            val errors = mutableListOf<String>()
            val code = dispatchCli(
                arguments = args,
                output = { message, error -> assertTrue(error, message); errors += message },
                withMcpDomains = { _, _ -> fail("Settings is a reserved built-in domain") },
            ) { fail("Invalid usage must not enter execution") }
            assertTrue(code != 0)
            assertContains(errors.single(), "--json")
            assertContains(errors.single(), "--stdin")
        }
    }

    test("settings set rejects a CAS conflict without retrying or overwriting the concurrent update") {
        withSettingsBackend { backend, services ->
            val initial = backend.current
            val provider = assertIs<AgentProviderSelection.Responses>(initial.newSession.providerConfig)
            fun withModel(model: String) = initial.copy(
                newSession = initial.newSession.copy(providerConfig = provider.copy(model = OpenAiModelId(model))),
            )
            val competing = withModel("competing-model")
            val proposed = withModel("proposed-model")
            backend.beforeCas = { backend.current = competing }

            val result = services.runSettings("set", "--json", cliSettingsPayloadJson.encodeToString(proposed))
            val error = result.assertFailure()
            assertContains(error, "Settings conflict")
            assertContains(error, "kodex settings get")
            assertEquals(1, backend.reads)
            assertEquals(listOf(initial to proposed), backend.writes)
            assertEquals(competing, backend.current)
        }
    }

    test("settings set reports local and backend validation failures without leaking input") {
        withSettingsBackend { backend, services ->
            val initial = backend.current
            val malformed = """{"credential":"fixture-invalid-secret"} trailing"""
            val invalidInput = listOf(
                services.runSettings("set", "--json", malformed),
                services.runSettings("set", "--stdin", stdin = malformed),
                services.runSettings("set", "--json", "{}"),
            )
            for (reply in invalidInput) {
                val error = reply.assertFailure()
                assertContains(error, "Invalid settings input")
                assertContains(error, "complete, valid BackendSettings JSON")
                assertFalse("fixture-invalid-secret" in error)
            }
            assertEquals(0, backend.reads)
            assertTrue(backend.writes.isEmpty())

            backend.beforeCas = { throw IllegalArgumentException("Invalid configuration: fixture-rejected-secret") }
            val reply = services.runSettings("set", "--json", cliSettingsPayloadJson.encodeToString(initial))
            val error = reply.assertFailure()
            assertContains(error, "backend validation")
            assertFalse("fixture-rejected-secret" in error)
            assertEquals(1, backend.reads)
            assertEquals(listOf(initial to initial), backend.writes)
            assertEquals(initial, backend.current)
        }
    }
}

private class SettingsBackendProbe(delegate: GlobalRpc, var current: BackendSettings) : GlobalRpc by delegate {
    var reads = 0
    val writes = mutableListOf<Pair<BackendSettings, BackendSettings>>()
    var beforeCas: () -> Unit = {}

    override suspend fun getSettings(): BackendSettings {
        reads++
        return current
    }

    override suspend fun compareAndSetSettings(expect: BackendSettings, update: BackendSettings): Boolean {
        writes += expect to update
        beforeCas()
        if (expect != current) return false
        current = update
        return true
    }
}

private suspend fun withSettingsBackend(block: suspend (SettingsBackendProbe, FrontendBusiness) -> Unit) {
    val home = Path(SystemTemporaryDirectory, "kodex-cli-settings-${Random.nextLong()}")
    val initial = fakeDefaultBackendSettings().copy(
        mcpServers = mapOf(
            "fixture" to McpServerConfiguration.Stdio(
                command = "TOKEN='fixture-embedded-credential' fixture",
                environmentId = "execution-host",
                description = "Example stdio MCP server.",
            ),
        ),
    )
    try {
        withFakeBackendServices(home = home) { backend ->
            val probe = SettingsBackendProbe(backend.global, initial)
            withInMemoryRpc(registerServices = { registerService<GlobalRpc> { probe } }) { raw ->
                block(probe, RpcServices(RestoringRpcClient(raw)).asFrontendBusiness())
            }
        }
    } finally {
        fakeDeleteTestDirectory(home)
    }
}

private data class SettingsCliResult(val status: Int, val stdout: List<String>, val stderr: List<String>) {
    fun assertSuccess() {
        assertEquals(0, status, stderr.joinToString())
        assertTrue(stderr.isEmpty())
    }

    fun assertFailure(): String {
        assertTrue(status != 0)
        assertTrue(stdout.isEmpty())
        return stderr.single()
    }
}

private suspend fun FrontendBusiness.runSettings(vararg args: String, stdin: String? = null): SettingsCliResult {
    val stdout = mutableListOf<String>()
    val stderr = mutableListOf<String>()
    val status = dispatchCliWithToolRpc(
        arguments = listOf("settings") + args,
        output = { message, error -> (if (error) stderr else stdout) += message },
        resolveBackend = { CloudBackendConfig("https://kodex.example.test", "fixture-token") },
        openServices = { _, use -> use(this) },
        executeTool = stdin?.let {
            { command, services ->
                executeCliToolCommand(command, services, readStdin = { it }, writeStdout = stdout::add, writeStderr = stderr::add)
            }
        },
    ) { leaf, invokeTool -> invokeTool(assertIs<KodexToolLeafCommand>(leaf)) }
    return SettingsCliResult(status, stdout, stderr)
}
