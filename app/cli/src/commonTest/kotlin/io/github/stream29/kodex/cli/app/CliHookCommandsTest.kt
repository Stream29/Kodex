package io.github.stream29.kodex.cli.app

import de.infix.testBalloon.framework.core.TestCompartment
import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.app.faketest.fakeDefaultBackendSettings
import io.github.stream29.kodex.app.faketest.fakeDeleteTestDirectory
import io.github.stream29.kodex.app.faketest.withFakeBackendServices
import io.github.stream29.kodex.cli.rpc.RpcServices
import io.github.stream29.kodex.env.protocol.EnvironmentCapabilities
import io.github.stream29.kodex.env.protocol.EnvironmentDescriptor
import io.github.stream29.kodex.env.protocol.EnvironmentId
import io.github.stream29.kodex.env.protocol.EnvironmentStatus
import io.github.stream29.kodex.env.protocol.OsPlatform
import io.github.stream29.kodex.mcp.contract.ReservedMcpServerNames
import io.github.stream29.kodex.rpc.client.RestoringRpcClient
import io.github.stream29.kodex.rpc.contract.GlobalRpc
import io.github.stream29.kodex.rpc.contract.http.FrontendBusiness
import io.github.stream29.kodex.rpc.inmemory.withInMemoryRpc
import io.github.stream29.kodex.rpc.models.BackendSettings
import io.github.stream29.kodex.rpc.models.CliFrontendSettings
import io.github.stream29.kodex.rpc.models.NotificationHookType
import kotlin.random.Random
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlinx.io.files.Path
import kotlinx.io.files.SystemTemporaryDirectory
import kotlinx.rpc.registerService
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

val cliHookCommandsTest by testSuite(compartment = { TestCompartment.RealTime }) {
    test("hook is reserved from MCP top-level domains") {
        assertTrue("hook" in ReservedMcpServerNames)
    }

    test("hook add, list, and remove resolve env_name to env_id without exposing raw env_id") {
        withHookCliBackend { backend, services ->
            val addBackend = services.runHook(
                "add", "--name", "notify-mac", "--env", "MacBook Pro",
                "--command", "osascript -e 'beep'", "--type", "stop_assistant_message",
            )
            assertEquals(0, addBackend.code, addBackend.stderr.joinToString("\n"))
            assertEquals("env-mac-001", backend.backendSettings.hooks.single().environmentId)

            val addFrontend = services.runHook(
                "add", "--scope", "frontend", "--name", "warn-mac",
                "--env", "MacBook Pro", "--command", "osascript -e 'display alert'",
            )
            assertEquals(0, addFrontend.code, addFrontend.stderr.joinToString("\n"))
            assertEquals("env-mac-001", backend.frontendSettings.hooks.single().environmentId)
            assertEquals(setOf(NotificationHookType.StopUnhandledError), backend.frontendSettings.hooks.single().types)

            val listed = services.runHook("list")
            assertEquals(0, listed.code, listed.stderr.joinToString("\n"))
            val raw = listed.stdout.single()
            assertFalse("env-mac-001" in raw, "CLI hook list must not leak raw env_id: $raw")
            val rows = CliToolJson.parseToJsonElement(raw).jsonArray
            assertEquals(2, rows.size)
            assertEquals("MacBook Pro", rows[0].jsonObject.getValue("env_name").jsonPrimitive.content)
            assertEquals("backend", rows[0].jsonObject.getValue("scope").jsonPrimitive.content)
            assertEquals("frontend", rows[1].jsonObject.getValue("scope").jsonPrimitive.content)

            val removed = services.runHook("remove", "--name", "notify-mac")
            assertEquals(0, removed.code, removed.stderr.joinToString("\n"))
            assertTrue(backend.backendSettings.hooks.isEmpty())
            assertEquals(1, backend.frontendSettings.hooks.size)
        }
    }

    test("hook add rejects unknown env_name, raw env_id fallback, and unsupported frontend types") {
        withHookCliBackend { _, services ->
            val unknown = services.runHook(
                "add", "--name", "bad-env", "--env", "env-mac-001", "--command", "true",
            )
            assertTrue(unknown.code != 0)
            assertContains(unknown.stderr.joinToString("\n"), "env-mac-001")

            val badType = services.runHook(
                "add", "--scope", "frontend", "--name", "bad-type",
                "--env", "MacBook Pro", "--command", "true", "--type", "ask_user_created",
            )
            assertTrue(badType.code != 0)
            assertContains(badType.stderr.joinToString("\n"), "stop_unhandled_error")
        }
    }
}

private class HookCliBackend(private val delegate: GlobalRpc) : GlobalRpc by delegate {
    var backendSettings: BackendSettings = fakeDefaultBackendSettings()
    var frontendSettings: CliFrontendSettings = CliFrontendSettings()
    var envList: List<EnvironmentDescriptor> = listOf(
        EnvironmentDescriptor(
            environmentId = EnvironmentId("env-mac-001"),
            displayName = "MacBook Pro",
            osPlatform = OsPlatform.Macos,
            hostname = "macbook.local",
            capabilities = EnvironmentCapabilities(),
            status = EnvironmentStatus.Online,
        ),
    )

    override suspend fun getEnvironments(): List<EnvironmentDescriptor> = envList
    override suspend fun getSettings(): BackendSettings = backendSettings
    override suspend fun compareAndSetSettings(expect: BackendSettings, update: BackendSettings): Boolean {
        if (backendSettings != expect) return false
        backendSettings = update
        return true
    }

    override suspend fun getFrontendSettings(): CliFrontendSettings = frontendSettings
    override suspend fun compareAndSetFrontendSettings(expect: CliFrontendSettings, update: CliFrontendSettings): Boolean {
        if (frontendSettings != expect) return false
        frontendSettings = update
        return true
    }
}

private data class HookCliRunResult(val code: Int, val stdout: List<String>, val stderr: List<String>)

private suspend fun withHookCliBackend(
    block: suspend (HookCliBackend, FrontendBusiness) -> Unit,
) {
    val root = Path(SystemTemporaryDirectory, "kodex-cli-hook-${Random.nextLong()}")
    try {
        withFakeBackendServices(home = root) { backend ->
            val fake = HookCliBackend(backend.global)
            withInMemoryRpc(registerServices = {
                registerService<GlobalRpc> { fake }
            }) { client ->
                val services = RpcServices(RestoringRpcClient(client))
                block(fake, services.asFrontendBusiness())
            }
        }
    } finally {
        fakeDeleteTestDirectory(root)
    }
}

private suspend fun FrontendBusiness.runHook(vararg args: String): HookCliRunResult {
    val stdout = mutableListOf<String>()
    val stderr = mutableListOf<String>()
    val code = dispatchCli(
        arguments = listOf("hook", *args),
        output = { message, error -> if (error) stderr += message else stdout += message },
    ) { leaf ->
        executeCliToolCommand(
            command = leaf as KodexToolLeafCommand,
            services = this,
            writeStdout = { stdout += it },
            writeStderr = { stderr += it },
        )
    }
    return HookCliRunResult(code, stdout, stderr)
}
