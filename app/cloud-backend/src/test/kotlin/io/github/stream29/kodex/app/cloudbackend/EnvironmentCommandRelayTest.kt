package io.github.stream29.kodex.app.cloudbackend

import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.env.protocol.AgentConnectWebSocketPath
import io.github.stream29.kodex.env.protocol.ConnectionGeneration
import io.github.stream29.kodex.env.protocol.EnvironmentControlFrame
import io.github.stream29.kodex.env.protocol.EnvironmentId
import io.github.stream29.kodex.env.protocol.EnvironmentOperation
import io.github.stream29.kodex.env.protocol.EnvironmentOperationResult
import io.github.stream29.kodex.env.protocol.ExecutionCallId
import io.github.stream29.kodex.env.protocol.OsPlatform
import io.github.stream29.kodex.env.protocol.RemoteCallState
import io.github.stream29.kodex.env.protocol.TokenRole
import io.github.stream29.kodex.rpc.models.EnvironmentTerminalRef
import io.github.stream29.kodex.utils.redis.RedisConnectionConfig
import io.github.stream29.kodex.utils.redis.SharedRedisClient
import io.github.stream29.kodex.utils.redis.awaitRedisCancellable
import io.github.stream29.kodex.utils.shellclient.ResolvedShellSpec
import io.github.stream29.kodex.utils.shellclient.ShellKind
import io.ktor.client.plugins.websocket.webSocketSession
import io.ktor.client.request.header
import io.ktor.http.HttpHeaders
import io.ktor.websocket.close
import io.lettuce.core.Range
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

private fun relaySpawn() = EnvironmentOperation.SpawnTerminal(
    terminalId = EnvironmentTerminalRef.random(), command = "echo relay", workingDirectory = "/tmp",
    shellSpec = ResolvedShellSpec(
        name = "bash", kind = ShellKind.Bash, baseKind = ShellKind.Bash, baseExecutable = "/bin/bash", baseLogin = true,
    ),
)

val environmentCommandRelayTest by testSuite(compartment = { CloudStorageConcurrentCompartment }) {
    test("remote operations carry identity only and abandoned queued calls are never sent") {
        withTimeout(15_000) {
            withIsolatedRedisNamespaces(prefix = "relay") { redis, namespaces ->
                val caller = workspaceHub(redis, namespaces.turnKeyPrefix, "caller")
                val id = EnvironmentId("relay-queued")
                val owner = EnvironmentOwner(ConnectionGeneration(7L), "paused-owner", FixtureKodexHome)
                val stream = "${caller.namespace.trimEnd(':')}:env:cmd:${id.value}:7"
                val commands = redis.connectStrings().async()
                try {
                    assertTrue(caller.owners.claim(id, owner))
                    caller.bus.withSubscription(stream) { wakeups ->
                        val pending = async { caller.dispatchCall(id, relaySpawn(), AgentId(21), invocationId = "queued") }
                        wakeups.receive()
                        val entry = commands.xrange(stream, Range.unbounded<String>()).awaitRedisCancellable().single()
                        val payload = entry.body.getValue("payload")
                        assertTrue("queued" in payload && "echo relay" in payload)
                        assertFalse("kdx_cli_" in payload || "KODEX_BACKEND_TOKEN" in payload || "injectedEnv" in payload)
                        assertTrue(commands.pttl(entry.body.getValue("key")).awaitRedisCancellable() > 0)
                        pending.cancelAndJoin()
                        assertEquals(0L, commands.xlen(stream).awaitRedisCancellable())
                        assertEquals(0L, commands.exists(entry.body.getValue("key")).awaitRedisCancellable())
                    }
                    assertTrue(caller.owners.release(id, owner))
                    assertIs<RemoteCallState.FailedNotDispatched>(
                        caller.relayEnvironmentCommand(
                            id, owner, ExecutionCallId("late"), relaySpawn(), AgentId(21), "late", null,
                        ),
                    )
                    assertEquals(0L, commands.xlen(stream).awaitRedisCancellable())
                } finally {
                    caller.closeAll()
                }
            }
        }
    }

    test("separate Redis clients forward spawn, kill, cancellation and preserve unknown outcome on WS loss") {
        withTimeout(45_000) {
            withStage404LiveServerLease { ctx ->
                val hub = ctx.handle.environmentHub
                val id = EnvironmentId("relay-live")
                val token = ctx.tokenStore.createToken("relay-peer", TokenRole.EnvironmentAgent, id)
                SharedRedisClient.open(RedisConnectionConfig(uri = ctx.lease.redisUri)).use { redis ->
                    val caller = workspaceHub(redis, hub.namespace, "remote-caller", hub.tokenStore)
                    val peer = ctx.httpClient.webSocketSession(
                        urlString = "${ctx.baseWs}$AgentConnectWebSocketPath",
                        block = { header(HttpHeaders.Authorization, "Bearer ${token.plaintextToken}") },
                    )
                    try {
                        peer.sendControl(
                            EnvironmentControlFrame.AgentHello(
                                TestBusinessProtocolVersion, hub.backendInstanceId, id, id.value,
                                OsPlatform.Linux, id.value, FixtureKodexHome,
                            ),
                        )
                        val welcome = assertIs<EnvironmentControlFrame.BackendWelcome>(peer.receiveControl())
                        while (caller.activeGeneration(id) != welcome.connectionGeneration) delay(10)
                        // A dead caller's entry and a duplicate of a claimed entry precede the first valid call.
                        val stream = "${caller.namespace.trimEnd(':')}:env:cmd:${id.value}:${welcome.connectionGeneration.value}"
                        val commands = redis.connectStrings().async()
                        val old = EnvironmentCommandRequest(
                            ExecutionCallId("replayed"), EnvironmentOperation.ProbeShells, null, null, null,
                        )
                        val payload = Json.encodeToString(old)
                        val replay = "$stream:reply:replay"
                        commands.psetex(replay, 30_000L, "running").awaitRedisCancellable()
                        for (key in listOf("$stream:reply:expired", replay)) {
                            commands.xadd(stream, mapOf("kind" to "call", "key" to key, "payload" to payload))
                                .awaitRedisCancellable()
                        }
                        commands.publish(stream, "1").awaitRedisCancellable()
                        while (commands.xlen(stream).awaitRedisCancellable() != 0L) delay(10)
                        assertEquals("running", commands.get(replay).awaitRedisCancellable())
                        commands.del(replay).awaitRedisCancellable()
                        val spawn = relaySpawn()
                        val started = async { caller.dispatchCall(id, spawn, AgentId(23), invocationId = "remote") }
                        val dispatch = peer.dispatch(spawn)
                        assertEquals(welcome.connectionGeneration, dispatch.generation)
                        assertEquals("remote", dispatch.injectedEnv["KODEX_INVOCATION_ID"])
                        val cli = assertNotNull(caller.agentCliRegistry.verify(dispatch.injectedEnv.getValue("KODEX_BACKEND_TOKEN")))
                        peer.reply(dispatch, EnvironmentOperationResult.SpawnTerminalStarted)
                        assertIs<RemoteCallState.Succeeded>(started.await())
                        assertTrue(caller.agentCliRegistry.isActive(cli.credentialId))

                        val kill = EnvironmentOperation.KillTerminal(spawn.terminalId)
                        // No command returns a result until three cancellations have bypassed a full pump.
                        val backlog = 3
                        val calls = List(MaxActiveRelayCommands + backlog) { ExecutionCallId("busy-$it") }
                            .associateWith { callId -> async { caller.dispatchCall(id, kill, callId = callId) } }
                        val inFlight = ArrayDeque<EnvironmentControlFrame.DispatchCall>()
                        repeat(MaxActiveRelayCommands) { inFlight.addLast(peer.dispatch(kill)) }
                        while (commands.xlen(stream).awaitRedisCancellable() != backlog.toLong()) delay(10)
                        repeat(backlog) { round ->
                            val victim = inFlight.removeFirst()
                            calls.getValue(victim.callId).cancelAndJoin()
                            var frame = peer.receiveControl()
                            while (frame is EnvironmentControlFrame.Heartbeat) {
                                peer.sendControl(frame)
                                frame = peer.receiveControl()
                            }
                            val cancel = assertIs<EnvironmentControlFrame.CancelCall>(frame)
                            assertEquals(victim.callId, cancel.callId)
                            assertEquals(victim.generation, cancel.generation)
                            inFlight.addLast(peer.dispatch(kill))
                            assertEquals((backlog - round - 1).toLong(), commands.xlen(stream).awaitRedisCancellable())
                        }
                        for (call in inFlight) peer.reply(call, EnvironmentOperationResult.KillTerminalAccepted)
                        for (call in inFlight) assertIs<RemoteCallState.Succeeded>(calls.getValue(call.callId).await())
                        caller.agentCliRegistry.revokeByCredentialId(cli.credentialId)

                        val lost = async { caller.dispatchCall(id, EnvironmentOperation.ProbeShells) }
                        peer.dispatch(EnvironmentOperation.ProbeShells)
                        peer.close()
                        val unknown = assertIs<RemoteCallState.FailedDisconnectedUnknownOutcome>(lost.await())
                        assertEquals(welcome.connectionGeneration, unknown.generation)
                        assertIs<RemoteCallState.FailedNotDispatched>(caller.dispatchCall(id, kill))
                    } finally {
                        peer.close()
                        caller.closeAll()
                    }
                }
            }
        }
    }
}
