package io.github.stream29.kodex.mcp.impl

import de.infix.testBalloon.framework.core.TestCompartment
import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.mcp.contract.McpClientState
import io.github.stream29.kodex.mcp.contract.McpClientFailureReason
import io.github.stream29.kodex.mcp.contract.McpSecret
import io.github.stream29.kodex.mcp.contract.McpServerConfiguration
import io.github.stream29.kodex.mcp.contract.McpSettings
import io.github.stream29.kodex.utils.osenvironment.requireUserHomeDirectory
import io.github.stream29.kodex.utils.processclient.ProcessClient
import io.github.stream29.kodex.utils.processclient.ProcessCommand
import io.github.stream29.kodex.utils.processclient.ProcessException
import io.github.stream29.kodex.utils.processclient.ProcessSession
import io.github.stream29.kodex.utils.shellclient.Shell
import io.github.stream29.kodex.utils.shellclient.argumentsBeforeCommand
import io.github.stream29.kodex.utils.shellclient.default
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.plugins.sse.SSE
import io.ktor.http.HttpMethod
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeout
import kotlin.coroutines.CoroutineContext
import kotlin.coroutines.EmptyCoroutineContext
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotSame
import kotlin.test.assertContains
import kotlin.test.assertFalse
import kotlin.time.Duration.Companion.seconds

val mcpTransportCompositionTest by testSuite(compartment = { TestCompartment.RealTime }) {
    test("production service stdio route reaches the actual ProcessClient spec without creating HttpClient") {
        val captured = CompletableDeferred<ProcessCommand>()
        var closes = 0
        var httpFactoryCalls = 0
        var processFactoryCalls = 0
        val processClient: ProcessClient = object : ProcessClient {
            override val coroutineContext: CoroutineContext = EmptyCoroutineContext
            override suspend fun start(command: ProcessCommand): ProcessSession {
                captured.complete(command)
                throw ProcessException("Cannot start with ${command.arguments.last()}", IllegalStateException("OS denied startup"))
            }
            override fun close() {
                closes++
            }
        }
        val owner = Job()
        val configuration = McpServerConfiguration.Stdio(
            environmentId = "dev",
            command = "SENTINEL_TOKEN=secret-value sentinel-stdio 'literal arg'",
        )
        val settings = MutableStateFlow(transportSettings(configuration))
        val service = McpServiceImpl(
            scope = CoroutineScope(owner),
            settings = settings,
            configurationStore = null,
            tokenRefresher = null,
            httpClientFactory = {
                httpFactoryCalls++
                error("Stdio must not instantiate HttpClient.")
            },
            processClientFactory = {
                processFactoryCalls++
                processClient
            },
        )
        try {
            val shell = Shell.default
            assertEquals(
                ProcessCommand(
                    shell.path.toString(), shell.type.argumentsBeforeCommand(login = false) + configuration.command,
                    requireUserHomeDirectory(),
                ),
                withTimeout(5.seconds) { captured.await() },
            )
            assertEquals(0, httpFactoryCalls)
            assertEquals(1, processFactoryCalls)
            val client = service.clients.value.getValue("sentinel")
            val failed = assertIs<McpClientState.Failed>(
                withTimeout(5.seconds) { client.state.first { it is McpClientState.Failed } },
            )
            assertEquals(McpClientFailureReason.Transport, failed.reason)
            val detail = checkNotNull(failed.diagnostic)
            assertContains(detail, "ProcessException")
            assertContains(detail, "sentinel-stdio")
            assertContains(detail, "OS denied startup")
            assertFalse("secret-value" in detail)
            settings.value = transportSettings(configuration.copy(environmentId = "other-dev"))
            val rebound = withTimeout(5.seconds) {
                service.clients.first { it["sentinel"] != null && it["sentinel"] !== client }.getValue("sentinel")
            }
            assertNotSame(client, rebound)
            withTimeout(5.seconds) {
                client.state.first { it == McpClientState.Closed }
                rebound.state.first { it is McpClientState.Failed }
            }
            assertEquals(0, httpFactoryCalls)
            assertEquals(1, processFactoryCalls)
        } finally {
            service.cancel()
            owner.cancelAndJoin()
        }
        assertEquals(1, closes)
    }

    test("production service HTTP route uses configured transport URL and headers without creating ProcessClient") {
        val captured = CompletableDeferred<Pair<String, String?>>()
        var httpFactoryCalls = 0
        var processFactoryCalls = 0
        val httpClient = HttpClient(
            MockEngine { request ->
                assertEquals(HttpMethod.Post, request.method)
                captured.complete(request.url.toString() to request.headers["X-Sentinel"])
                error("sentinel-http-request")
            },
        ) {
            install(SSE)
        }
        val owner = Job()
        val service = McpServiceImpl(
            scope = CoroutineScope(owner),
            settings = MutableStateFlow(
                transportSettings(
                    McpServerConfiguration.StreamableHttp(
                        url = "https://sentinel.example.test/mcp",
                        headers = mapOf("X-Sentinel" to McpSecret("configured-value")),
                    ),
                ),
            ),
            configurationStore = null,
            tokenRefresher = null,
            httpClientFactory = {
                httpFactoryCalls++
                httpClient
            },
            processClientFactory = {
                processFactoryCalls++
                error("HTTP must not instantiate ProcessClient.")
            },
        )
        try {
            assertEquals(
                "https://sentinel.example.test/mcp" to "configured-value",
                withTimeout(5.seconds) { captured.await() },
            )
            assertEquals(1, httpFactoryCalls)
            assertEquals(0, processFactoryCalls)
            val client = service.clients.value.getValue("sentinel")
            assertIs<McpClientState.Failed>(
                withTimeout(5.seconds) { client.state.first { it is McpClientState.Failed } },
            )
        } finally {
            service.cancel()
            owner.cancelAndJoin()
            httpClient.close()
        }
    }

    test("caller-supplied shared ProcessClient is reused without closing on service shutdown and startup connects concurrently") {
        val slowEntered = CompletableDeferred<Unit>()
        val fastStarted = CompletableDeferred<Unit>()
        var closes = 0
        val sharedProcessClient: ProcessClient = object : ProcessClient {
            override val coroutineContext: CoroutineContext = EmptyCoroutineContext
            override suspend fun start(command: ProcessCommand): ProcessSession {
                val shellCommand = command.arguments.last()
                if ("slow" in shellCommand) {
                    slowEntered.complete(Unit)
                    awaitCancellation()
                }
                fastStarted.complete(Unit)
                throw ProcessException("fast-sentinel-failure")
            }
            override fun close() {
                closes++
            }
        }
        val owner = Job()
        val settings = MutableStateFlow<McpSettings>(
            object : McpSettings {
                override val mcpServers: Map<String, McpServerConfiguration> = mapOf(
                    "a-slow" to McpServerConfiguration.Stdio("slow-server", "dev"),
                    "b-fast" to McpServerConfiguration.Stdio("fast-server", "dev"),
                )
            },
        )
        val service = CoroutineScope(owner).McpServiceImpl(
            settings = settings,
            httpClientFactory = { error("Stdio must not instantiate HttpClient.") },
            processClientFactory = { sharedProcessClient },
        )
        try {
            withTimeout(5.seconds) {
                slowEntered.await()
                fastStarted.await()
                val fastClient = service.clients.first { "b-fast" in it }.getValue("b-fast")
                assertIs<McpClientState.Failed>(fastClient.state.first { it is McpClientState.Failed })
            }
            assertEquals(McpClientState.Connecting, service.clients.value.getValue("a-slow").state.value)
        } finally {
            service.close()
            service.coroutineContext[Job]?.join()
            owner.cancelAndJoin()
        }
        assertEquals(0, closes)
    }
}

private fun transportSettings(configuration: McpServerConfiguration): McpSettings = object : McpSettings {
    override val mcpServers: Map<String, McpServerConfiguration> = mapOf("sentinel" to configuration)
}
