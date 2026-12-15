package io.github.stream29.kodex.clientagent

import io.github.stream29.kodex.env.protocol.EnvironmentId
import io.github.stream29.kodex.env.protocol.HandshakeErrorCode
import io.github.stream29.kodex.utils.processclient.ProcessCommand
import io.github.stream29.kodex.utils.shellclient.HostShellDiscovery
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.server.response.respond
import io.ktor.server.response.respondText
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

class ClientAgentDaemonAutoUpdateLifecycleTest {
    @Test
    fun preReconnectUpgradeExitsZeroWithoutReconnectingTheOldCore() = runBlocking {
        withRunningDaemon {
            server.awaitConnection(UpdateEnvId)
            assertTrue(probes.tryReceive().isFailure, "No manifest check should delay the first connection")
            server.forceDropConnection(UpdateEnvId)

            val probe = probes.receive()
            assertNull(probe.ifNoneMatch)
            probe.manifest(TestNextSha256)
            launcherCommands.receive()
            assertIs<ClientAgentSessionState.Reconnecting>(daemon.await().state.value)
            assertEquals(1, server.connectionAttempts(UpdateEnvId))

            launcherResult.complete(validLauncherResult)
            assertEquals(0, exitCode.await())
            assertEquals(1, server.connectionAttempts(UpdateEnvId))
        }
    }

    @Test
    fun periodicChecksSendEtagAndDrainOnlyAfterAnUpdateIsStaged() = runBlocking {
        withRunningDaemon(pollDelayMillis = 30L) {
            val connected = server.awaitConnection(UpdateEnvId)
            val initialProbe = probes.receive()
            assertNull(initialProbe.ifNoneMatch)
            initialProbe.manifest(TestCurrentSha256)

            val unchanged = probes.receive()
            assertEquals(UpdateEtag, unchanged.ifNoneMatch)
            unchanged.status(HttpStatusCode.NotModified)

            val missing = probes.receive()
            assertEquals(UpdateEtag, missing.ifNoneMatch)
            missing.status(HttpStatusCode.NotFound)

            val changed = probes.receive()
            assertEquals(UpdateEtag, changed.ifNoneMatch)
            assertTrue(launcherCommands.tryReceive().isFailure)
            assertFalse(exitCode.isCompleted)
            changed.manifest(TestNextSha256, etag = "\"new-release\"")
            launcherCommands.receive()
            assertIs<ClientAgentSessionState.Connected>(daemon.await().state.value)
            assertFalse(exitCode.isCompleted)

            launcherResult.complete(validLauncherResult)
            val drain = server.awaitDraining(UpdateEnvId)
            assertEquals("auto-update", drain.reason)
            assertEquals(connected.generation, drain.generation)
            assertEquals(0, exitCode.await())
            assertEquals(1, server.connectionAttempts(UpdateEnvId))
        }
    }

    @Test
    fun failedOnlineUpdateKeepsTheSameConnectionRunning() = runBlocking {
        withRunningDaemon(pollDelayMillis = 30L) {
            val connected = server.awaitConnection(UpdateEnvId)
            probes.receive().manifest(TestNextSha256)
            launcherCommands.receive()
            launcherResult.complete(LauncherUpdateResult(2, ""))

            // A subsequent poll proves that the session survived processing the launcher result.
            probes.receive().status(HttpStatusCode.NotFound)
            assertFalse(exitCode.isCompleted)
            assertEquals(connected.generation, server.awaitHeartbeat(UpdateEnvId).generation)
            assertIs<ClientAgentSessionState.Connected>(daemon.await().state.value)
            daemon.await().shutdown("test")
            assertEquals("test", server.awaitDraining(UpdateEnvId).reason)
            assertEquals(0, exitCode.await())
            assertEquals(1, server.connectionAttempts(UpdateEnvId))
        }
    }

    @Test
    fun upgradeRequiredOnlyExitsZeroWhenAnUpdateWasStaged() = runBlocking {
        verifyEmergencyExitCodes(httpStatus = HttpStatusCode.UpgradeRequired)
    }

    @Test
    fun unsupportedProtocolOnlyExitsZeroWhenAnUpdateWasStaged() = runBlocking {
        verifyEmergencyExitCodes(handshakeCode = HandshakeErrorCode.UNSUPPORTED_PROTOCOL)
    }

    @Test
    fun invalidHelloOnlyExitsZeroWhenAnUpdateWasStaged() = runBlocking {
        verifyEmergencyExitCodes(handshakeCode = HandshakeErrorCode.INVALID_HELLO)
    }

    @Test
    fun shutdownCancelsAStagingLauncherBetweenConnections() = runBlocking {
        val sharedCache = createTempTestDirectory("daemon-shutdown-clear-guard")
        try {
            withRunningDaemon(suppliedCacheDir = sharedCache) {
                server.awaitConnection(UpdateEnvId)
                server.forceDropConnection(UpdateEnvId)
                probes.receive().manifest(TestNextSha256)
                launcherCommands.receive()

                daemon.await().shutdown("signal")
                launcherCancelled.await()
                assertEquals(0, exitCode.await())
                assertEquals(1, server.connectionAttempts(UpdateEnvId))
            }
            // A restarted daemon sharing the same cache must immediately upgrade on UNSUPPORTED_PROTOCOL
            // without being locked out by a 10-minute guard from the cancelled download.
            withRunningDaemon(
                handshakeCode = HandshakeErrorCode.UNSUPPORTED_PROTOCOL,
                suppliedCacheDir = sharedCache,
            ) {
                val probe = probes.receive()
                assertEquals("no-cache", probe.cacheControl)
                probe.manifest(TestNextSha256)
                launcherCommands.receive()
                launcherResult.complete(validLauncherResult)
                assertEquals(0, exitCode.await())
            }
        } finally {
            deleteRecursively(sharedCache)
        }
    }

    private suspend fun verifyEmergencyExitCodes(
        httpStatus: HttpStatusCode? = null,
        handshakeCode: HandshakeErrorCode? = null,
    ) {
        for ((sha, result, expectedExit) in listOf(
            Triple(TestNextSha256, validLauncherResult, 0),
            Triple(TestCurrentSha256, null, 1),
            Triple(TestNextSha256, LauncherUpdateResult(1, ""), 1),
        )) {
            withRunningDaemon(httpStatus = httpStatus, handshakeCode = handshakeCode) {
                val probe = probes.receive()
                assertNull(probe.ifNoneMatch)
                assertEquals("no-cache", probe.cacheControl)
                probe.manifest(sha)
                if (result != null) {
                    launcherCommands.receive()
                    launcherResult.complete(result)
                }
                assertEquals(expectedExit, exitCode.await())
                assertTrue(launcherCommands.tryReceive().isFailure)
                val expectedCode = handshakeCode ?: HandshakeErrorCode.UNSUPPORTED_PROTOCOL
                assertEquals(expectedExit == 1, messages.any { it.startsWith("Handshake rejected ($expectedCode)") })
            }
        }
    }
}

private suspend fun withRunningDaemon(
    pollDelayMillis: Long = 3_600_000L,
    httpStatus: HttpStatusCode? = null,
    handshakeCode: HandshakeErrorCode? = null,
    suppliedCacheDir: kotlinx.io.files.Path? = null,
    test: suspend UpdateDaemonFixture.() -> Unit,
) = withTimeout(15_000L) {
    val probes = Channel<ManifestProbe>(Channel.UNLIMITED)
    val server = MockBackendWsServer(
        manifestHandler = { call ->
            val probe = ManifestProbe(call.request.headers[HttpHeaders.IfNoneMatch], call.request.headers[HttpHeaders.CacheControl])
            probes.send(probe)
            val reply = probe.reply.await()
            reply.etag?.let { call.response.headers.append(HttpHeaders.ETag, it) }
            if (reply.sha == null) {
                call.respond(reply.status)
            } else {
                call.respondText(autoUpdateTestManifest(reply.sha), ContentType.Application.Json, reply.status)
            }
        },
        httpUpgradeRejection = httpStatus,
        handshakeDecider = { _, _ -> handshakeCode },
    )
    val cacheDir = suppliedCacheDir ?: createTempTestDirectory("daemon-upgrade-lifecycle")
    try {
        val baseUrl = server.start()
        val env = autoUpdateTestEnv(cacheDir)
        val daemon = CompletableDeferred<ClientAgentDaemon>()
        val commands = Channel<ProcessCommand>(Channel.UNLIMITED)
        val launcherResult = CompletableDeferred<LauncherUpdateResult>()
        val launcherCancelled = CompletableDeferred<Unit>()
        val messages = mutableListOf<String>()
        coroutineScope {
            val exitCode = async {
                runDaemonLoop(
                    ClientAgentDaemonOptions(
                        backendUrl = baseUrl,
                        token = "test-agent-token",
                        envId = UpdateEnvId.value,
                        displayName = "Auto-update test daemon",
                        allowInsecureLocal = true,
                        reconnectDelayMillis = 20L,
                    ),
                    output = { message, _ -> messages += message },
                    env = env::get,
                    protocolVersion = TestDaemonProtocolVersion,
                ) { config ->
                    ClientAgentDaemon(this, config, null, null, TestDaemonProtocolVersion, env::get, createAutoUpdater = { http ->
                        checkNotNull(ClientAgentAutoUpdater.create(
                            config.backendUrl, http, env::get,
                            pollDelayMillis = { pollDelayMillis },
                            reconnectJitterMillis = { 0L },
                            runLauncher = { command ->
                                commands.send(command)
                                try {
                                    launcherResult.await()
                                } catch (cancelled: CancellationException) {
                                    launcherCancelled.complete(Unit)
                                    throw cancelled
                                }
                            },
                        ))
                    }, probeHostShells = { HostShellDiscovery(emptyList(), null) }).also { daemon.complete(it) }
                }
            }
            UpdateDaemonFixture(server, probes, commands, launcherResult, launcherCancelled, daemon, exitCode, messages).test()
        }
    } finally {
        withContext(NonCancellable) {
            server.close()
            if (suppliedCacheDir == null) deleteRecursively(cacheDir)
        }
    }
}

private data class UpdateDaemonFixture(
    val server: MockBackendWsServer,
    val probes: Channel<ManifestProbe>,
    val launcherCommands: Channel<ProcessCommand>,
    val launcherResult: CompletableDeferred<LauncherUpdateResult>,
    val launcherCancelled: Deferred<Unit>,
    val daemon: Deferred<ClientAgentDaemon>,
    val exitCode: Deferred<Int>,
    val messages: List<String>,
)

private data class ManifestProbe(val ifNoneMatch: String?, val cacheControl: String?) {
    val reply = CompletableDeferred<ManifestResponse>()

    fun manifest(sha: String, etag: String = UpdateEtag) {
        reply.complete(ManifestResponse(HttpStatusCode.OK, sha, etag))
    }

    fun status(status: HttpStatusCode) {
        reply.complete(ManifestResponse(status))
    }
}

private data class ManifestResponse(val status: HttpStatusCode, val sha: String? = null, val etag: String? = null)

private const val UpdateEtag = "\"release\""
private val UpdateEnvId = EnvironmentId("daemon-auto-update-test")
private val validLauncherResult = LauncherUpdateResult(0, "1.2.3 $TestNextSha256\n")
