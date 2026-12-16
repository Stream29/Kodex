@file:OptIn(kotlin.time.ExperimentalTime::class)

package io.github.stream29.kodex.app.cloudbackend

import de.infix.testBalloon.framework.core.TestCompartment
import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StablePatch
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StablePatchToolExecutionResult
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.PendingPatch
import io.github.stream29.kodex.env.protocol.AuthenticatedTokenContext
import io.github.stream29.kodex.env.protocol.BackendInstanceId
import io.github.stream29.kodex.env.protocol.ConnectionGeneration
import io.github.stream29.kodex.env.protocol.EnvironmentCallOutcome
import io.github.stream29.kodex.env.protocol.EnvironmentControlFrame
import io.github.stream29.kodex.env.protocol.EnvironmentControlJson
import io.github.stream29.kodex.env.protocol.EnvironmentId
import io.github.stream29.kodex.env.protocol.EnvironmentOperation
import io.github.stream29.kodex.env.protocol.EnvironmentOperationResult
import io.github.stream29.kodex.env.protocol.EnvironmentStatus
import io.github.stream29.kodex.env.protocol.OsPlatform
import io.github.stream29.kodex.env.protocol.TokenRole
import io.github.stream29.kodex.utils.applypatch.parsePatch
import io.ktor.client.HttpClient
import io.ktor.client.plugins.websocket.DefaultClientWebSocketSession
import io.ktor.client.plugins.websocket.WebSockets as ClientWebSockets
import io.ktor.client.plugins.websocket.webSocket
import io.ktor.server.application.install
import io.ktor.server.routing.routing
import io.ktor.server.testing.ApplicationTestBuilder
import io.ktor.server.testing.testApplication
import io.ktor.server.websocket.WebSockets
import io.ktor.server.websocket.webSocket
import io.ktor.websocket.Frame
import io.ktor.websocket.readText
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeout
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ConcurrentLinkedQueue
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.time.Clock
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant

val remoteApplyPatchRoutingTest by testSuite(compartment = { TestCompartment.RealTime }) {
    test("apply_patch routes to explicit Environment ID by id or display name without leaking bound cwd") {
        val linuxId = EnvironmentId("thinkpad-ubuntu")
        val macId = EnvironmentId("344f968d-0220-4040-9a06-14e144293759")
        val linuxDispatches = ConcurrentLinkedQueue<EnvironmentOperation.ApplyPatch>()
        val macDispatches = ConcurrentLinkedQueue<EnvironmentOperation.ApplyPatch>()

        withPatchHub(PatchRoutingEnvironmentStore()) { hub ->
            testApplication {
                val wsClient = patchClient(hub)
                withTimeout(15.seconds) {
                    val tool = RemoteApplyPatchTool(
                        targetProvider = {
                            RemoteWorkspaceTarget(
                                environmentId = linuxId,
                                cwd = "/home/stream/ACodeSpace/push/BuildKodex",
                                gateway = RemoteEnvironmentExecutionGateway(hub, linuxId, AgentId(1828), "inv-1"),
                            )
                        },
                    )
                    coroutineScope {
                        val linuxPeer = async {
                            wsClient.connectPatchPeer(hub, linuxId, "ThinkPad Ubuntu", OsPlatform.Linux) {
                                // 1. Default patch without Environment ID
                                val op1 = nextPatchDispatch()
                                linuxDispatches.add(op1.operation as EnvironmentOperation.ApplyPatch)
                                replyPatchSuccess(op1)
                                // 2. Patch explicitly targeting the bound environment
                                val op2 = nextPatchDispatch()
                                linuxDispatches.add(op2.operation as EnvironmentOperation.ApplyPatch)
                                replyPatchSuccess(op2)
                            }
                        }
                        val macPeer = async {
                            wsClient.connectPatchPeer(hub, macId, "MacBook Pro", OsPlatform.Macos) {
                                // 3. Cross-environment patch by exact Environment ID
                                val op3 = nextPatchDispatch()
                                macDispatches.add(op3.operation as EnvironmentOperation.ApplyPatch)
                                replyPatchSuccess(op3)
                                // 4. Cross-environment patch by display name
                                val op4 = nextPatchDispatch()
                                macDispatches.add(op4.operation as EnvironmentOperation.ApplyPatch)
                                replyPatchSuccess(op4)
                            }
                        }

                        hub.environments.first { envs ->
                            envs.any { it.environmentId == linuxId && it.status == EnvironmentStatus.Online } &&
                                envs.any { it.environmentId == macId && it.status == EnvironmentStatus.Online }
                        }

                        // 1. Default patch -> bound linux env + bound cwd
                        val defaultPatch = """
                            *** Begin Patch
                            *** Add File: local.txt
                            +hello
                            *** End Patch
                        """.trimIndent()
                        val res1 = assertIs<StablePatch>(tool.handle(PendingPatch("call-1", diff = defaultPatch.parsePatch())))
                        assertIs<StablePatchToolExecutionResult.Success>(res1.result)

                        // 2. Explicit same environment -> bound linux env + bound cwd (relative path works)
                        val sameEnvPatch = """
                            *** Begin Patch
                            *** Environment ID: thinkpad-ubuntu
                            *** Add File: same-env.txt
                            +hello
                            *** End Patch
                        """.trimIndent()
                        val res2 = assertIs<StablePatch>(tool.handle(PendingPatch("call-2", diff = sameEnvPatch.parsePatch())))
                        assertIs<StablePatchToolExecutionResult.Success>(res2.result)

                        // 3. Explicit remote environment ID -> routes to MacBook Pro with "." workdir
                        val crossById = """
                            *** Begin Patch
                            *** Environment ID: 344f968d-0220-4040-9a06-14e144293759
                            *** Add File: /Users/stream/ACodeSpace/push/BuildKodex/note.md
                            +from mac
                            *** End Patch
                        """.trimIndent()
                        val res3 = assertIs<StablePatch>(tool.handle(PendingPatch("call-3", diff = crossById.parsePatch())))
                        assertIs<StablePatchToolExecutionResult.Success>(res3.result)

                        // 4. Explicit remote environment displayName -> routes to MacBook Pro
                        val crossByName = """
                            *** Begin Patch
                            *** Environment ID: macbook pro
                            *** Add File: /Users/stream/ACodeSpace/push/BuildKodex/note2.md
                            +from mac by name
                            *** End Patch
                        """.trimIndent()
                        val res4 = assertIs<StablePatch>(tool.handle(PendingPatch("call-4", diff = crossByName.parsePatch())))
                        assertIs<StablePatchToolExecutionResult.Success>(res4.result)

                        linuxPeer.await()
                        macPeer.await()
                    }
                }
            }
        }

        assertEquals(
            listOf("/home/stream/ACodeSpace/push/BuildKodex", "/home/stream/ACodeSpace/push/BuildKodex"),
            linuxDispatches.map { it.workingDirectory },
        )
        assertEquals(listOf(".", "."), macDispatches.map { it.workingDirectory })
    }

    test("cross-environment apply_patch fails fast on relative paths, unknown, revoked, or offline targets without falling back") {
        val linuxId = EnvironmentId("thinkpad-ubuntu")
        val macOfflineId = EnvironmentId("macbook-offline")
        val revokedId = EnvironmentId("revoked-env")
        val linuxDispatches = ConcurrentLinkedQueue<EnvironmentOperation>()

        val store = PatchRoutingEnvironmentStore()
        store.seed(macOfflineId, "MacBook Offline", OsPlatform.Macos, revoked = false)
        store.seed(revokedId, "Revoked Host", OsPlatform.Macos, revoked = true)
        withPatchHub(store) { hub ->
            testApplication {
                val wsClient = patchClient(hub)
                withTimeout(15.seconds) {
                    val tool = RemoteApplyPatchTool(
                        targetProvider = {
                            RemoteWorkspaceTarget(
                                environmentId = linuxId,
                                cwd = "/home/stream/repo",
                                gateway = RemoteEnvironmentExecutionGateway(hub, linuxId, AgentId(1828), "inv-2"),
                            )
                        },
                    )
                    coroutineScope {
                        val linuxPeer = async {
                            wsClient.connectPatchPeer(hub, linuxId, "ThinkPad Ubuntu", OsPlatform.Linux) {
                                // Only the final sentinel patch should ever reach linuxId.
                                val op = nextPatchDispatch()
                                linuxDispatches.add(op.operation)
                                replyPatchSuccess(op)
                            }
                        }
                        hub.environments.first { envs ->
                            envs.any { it.environmentId == linuxId && it.status == EnvironmentStatus.Online }
                        }

                        // Relative path to cross-environment target -> rejected before dispatch
                        val relativeCross = """
                            *** Begin Patch
                            *** Environment ID: macbook-offline
                            *** Add File: relative/file.txt
                            +nope
                            *** End Patch
                        """.trimIndent()
                        val relativeRes = assertIs<StablePatch>(tool.handle(PendingPatch("call-rel", diff = relativeCross.parsePatch())))
                        val relativeFailure = assertIs<StablePatchToolExecutionResult.Failure>(relativeRes.result)
                        assertContains(relativeFailure.reason, "FAILED_NOT_DISPATCHED")
                        assertContains(relativeFailure.reason, "absolute file paths")

                        // Unknown environment -> rejected before dispatch
                        val unknownCross = """
                            *** Begin Patch
                            *** Environment ID: does-not-exist
                            *** Add File: /Users/stream/a.txt
                            +nope
                            *** End Patch
                        """.trimIndent()
                        val unknownRes = assertIs<StablePatch>(tool.handle(PendingPatch("call-unk", diff = unknownCross.parsePatch())))
                        val unknownFailure = assertIs<StablePatchToolExecutionResult.Failure>(unknownRes.result)
                        assertContains(unknownFailure.reason, "FAILED_NOT_DISPATCHED")
                        assertContains(unknownFailure.reason, "Unknown environment")

                        // Revoked environment -> rejected before dispatch
                        val revokedCross = """
                            *** Begin Patch
                            *** Environment ID: revoked-env
                            *** Add File: /Users/stream/a.txt
                            +nope
                            *** End Patch
                        """.trimIndent()
                        val revokedRes = assertIs<StablePatch>(tool.handle(PendingPatch("call-rev", diff = revokedCross.parsePatch())))
                        val revokedFailure = assertIs<StablePatchToolExecutionResult.Failure>(revokedRes.result)
                        assertContains(revokedFailure.reason, "FAILED_NOT_DISPATCHED")
                        assertContains(revokedFailure.reason, "revoked")

                        // Offline target with absolute path -> offline failure naming macbook-offline, never falling back to linux
                        val offlineCross = """
                            *** Begin Patch
                            *** Environment ID: macbook-offline
                            *** Add File: /Users/stream/a.txt
                            +nope
                            *** End Patch
                        """.trimIndent()
                        val offlineRes = assertIs<StablePatch>(tool.handle(PendingPatch("call-off", diff = offlineCross.parsePatch())))
                        val offlineFailure = assertIs<StablePatchToolExecutionResult.Failure>(offlineRes.result)
                        assertContains(offlineFailure.reason, "FAILED_NOT_DISPATCHED")
                        assertContains(offlineFailure.reason, "macbook-offline")

                        // Confirm none of the rejected patches hit linuxId; send one valid sentinel patch to close linuxPeer cleanly.
                        assertTrue(linuxDispatches.isEmpty())
                        val sentinel = """
                            *** Begin Patch
                            *** Add File: sentinel.txt
                            +ok
                            *** End Patch
                        """.trimIndent()
                        val sentinelRes = assertIs<StablePatch>(tool.handle(PendingPatch("call-ok", diff = sentinel.parsePatch())))
                        assertIs<StablePatchToolExecutionResult.Success>(sentinelRes.result)
                        linuxPeer.await()
                    }
                }
            }
        }

        assertEquals(1, linuxDispatches.size)
        val op = assertIs<EnvironmentOperation.ApplyPatch>(linuxDispatches.single())
        assertContains(op.patch, "sentinel.txt")
    }
}

private suspend fun withPatchHub(store: PatchRoutingEnvironmentStore, block: suspend (EnvironmentConnectionHub) -> Unit) {
    withIsolatedRedisNamespaces(prefix = "patch-routing") { redis, ns ->
        val hub = EnvironmentConnectionHub(
            tokenStore = store,
            agentCliRegistry = AgentCliCredentialRegistry(redis, ns.turnKeyPrefix, ns.leaseId),
            redis = redis,
            bus = redis.bus,
            namespace = ns.turnKeyPrefix,
            replicaId = ns.leaseId,
        )
        try {
            block(hub)
        } finally {
            hub.closeAll()
        }
    }
}

private fun ApplicationTestBuilder.patchClient(hub: EnvironmentConnectionHub): HttpClient {
    application {
        install(WebSockets)
        routing {
            webSocket("/patch-daemon/{id}") {
                val id = EnvironmentId(checkNotNull(call.parameters["id"]))
                hub.handleAgentWebSocket(
                    this,
                    AuthenticatedTokenContext("daemon-${id.value}", TokenRole.EnvironmentAgent, id),
                )
            }
        }
    }
    return createClient { install(ClientWebSockets) }
}

private suspend fun HttpClient.connectPatchPeer(
    hub: EnvironmentConnectionHub,
    id: EnvironmentId,
    displayName: String,
    osPlatform: OsPlatform,
    block: suspend DefaultClientWebSocketSession.() -> Unit,
) {
    webSocket(urlString = "ws://localhost/patch-daemon/${id.value}") {
        sendPatchControl(
            EnvironmentControlFrame.AgentHello(
                TestBusinessProtocolVersion,
                hub.backendInstanceId,
                id,
                displayName,
                osPlatform,
                id.value,
                kodexHome = "/tmp/${id.value}/.kodex",
            ),
        )
        assertEquals(id, assertIs<EnvironmentControlFrame.BackendWelcome>(receivePatchControl()).environmentId)
        hub.environments.first { environments -> environments.any { it.environmentId == id && it.status == EnvironmentStatus.Online } }
        block()
    }
}

private suspend fun DefaultClientWebSocketSession.nextPatchDispatch(): EnvironmentControlFrame.DispatchCall {
    while (true) {
        when (val frame = receivePatchControl()) {
            is EnvironmentControlFrame.Heartbeat -> sendPatchControl(frame)
            is EnvironmentControlFrame.McpStdioConfigSync -> Unit
            else -> return assertIs<EnvironmentControlFrame.DispatchCall>(frame)
        }
    }
}

private suspend fun DefaultClientWebSocketSession.replyPatchSuccess(call: EnvironmentControlFrame.DispatchCall) =
    sendPatchControl(
        EnvironmentControlFrame.CallResult(
            call.callId,
            call.generation,
            EnvironmentCallOutcome.Succeeded(EnvironmentOperationResult.PatchApplied("Applied", emptyList())),
        ),
    )

private suspend fun DefaultClientWebSocketSession.sendPatchControl(frame: EnvironmentControlFrame) =
    send(Frame.Text(EnvironmentControlJson.encodeToString(EnvironmentControlFrame.serializer(), frame)))

private suspend fun DefaultClientWebSocketSession.receivePatchControl(): EnvironmentControlFrame =
    EnvironmentControlJson.decodeFromString(
        EnvironmentControlFrame.serializer(),
        assertIs<Frame.Text>(incoming.receive()).readText(),
    )

private class PatchRoutingEnvironmentStore : EnvironmentConnectionStore {
    private val records = ConcurrentHashMap<EnvironmentId, PersistedEnvironmentRecord>()
    private val generations = mutableMapOf<EnvironmentId, ConnectionGeneration>()
    override val ioDispatcher = Dispatchers.Default
    override fun getBackendInstanceId() = BackendInstanceId("patch-routing-fixture")
    override fun listEnvironments() = records.values.toList()
    override fun isEnvironmentRevoked(environmentId: EnvironmentId) = records[environmentId]?.revokedAt != null

    fun seed(id: EnvironmentId, displayName: String, osPlatform: OsPlatform, revoked: Boolean) {
        val now = Clock.System.now()
        records[id] = PersistedEnvironmentRecord(
            environmentId = id,
            displayName = displayName,
            osPlatform = osPlatform,
            hostname = id.value,
            capabilities = DefaultEnvironmentCapabilities,
            revokedAt = if (revoked) now else null,
            createdAt = now,
        )
    }

    override fun upsertEnvironment(
        environmentId: EnvironmentId,
        displayName: String,
        osPlatform: OsPlatform,
        hostname: String,
    ): PersistedEnvironmentRecord = checkNotNull(records.compute(environmentId) { _, current ->
        current?.copy(displayName = displayName, osPlatform = osPlatform, hostname = hostname)
            ?: PersistedEnvironmentRecord(
                environmentId, displayName, osPlatform, hostname, DefaultEnvironmentCapabilities,
                createdAt = Clock.System.now(),
            )
    })

    @Synchronized
    override fun nextConnectionGeneration(environmentId: EnvironmentId): ConnectionGeneration? {
        val record = records[environmentId] ?: return null
        if (record.revokedAt != null) return null
        return ConnectionGeneration((generations[environmentId]?.value ?: 0L) + 1L)
            .also { generations[environmentId] = it }
    }

    @Synchronized
    override fun isCurrentGeneration(environmentId: EnvironmentId, generation: ConnectionGeneration): Boolean =
        generations[environmentId] == generation && !isEnvironmentRevoked(environmentId)

    @Synchronized
    override fun updateEnvironmentHeartbeat(
        environmentId: EnvironmentId,
        heartbeatAt: Instant,
        generation: ConnectionGeneration,
    ): Boolean {
        if (!isCurrentGeneration(environmentId, generation)) return false
        return records.computeIfPresent(environmentId) { _, record -> record.copy(lastHeartbeatAt = heartbeatAt) } != null
    }

    override fun revokeEnvironmentAndCollectTokenIds(environmentId: EnvironmentId): Pair<Boolean, List<String>> =
        error("No revocation expected")

    override fun renameEnvironment(environmentId: EnvironmentId, displayName: String): PersistedEnvironmentRecord? =
        error("No rename expected")

    override fun isTokenActive(tokenId: String) = true
}
