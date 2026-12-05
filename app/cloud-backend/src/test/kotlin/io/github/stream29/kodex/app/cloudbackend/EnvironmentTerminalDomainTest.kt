@file:OptIn(kotlin.time.ExperimentalTime::class)

package io.github.stream29.kodex.app.cloudbackend

import de.infix.testBalloon.framework.core.TestCompartment
import de.infix.testBalloon.framework.core.TestConfig
import de.infix.testBalloon.framework.core.disable
import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.backend.http.BusinessCallException
import io.github.stream29.kodex.backend.http.BusinessCallFailure
import io.github.stream29.kodex.backend.http.BusinessErrorCode
import io.github.stream29.kodex.env.protocol.ConnectionGeneration
import io.github.stream29.kodex.env.protocol.DisconnectReason
import io.github.stream29.kodex.env.protocol.EnvironmentId
import io.github.stream29.kodex.rpc.models.EnvironmentTerminalAwaitRequest
import io.github.stream29.kodex.rpc.models.EnvironmentTerminalSpawnRequest
import io.github.stream29.kodex.rpc.models.EnvironmentTerminalStatus
import io.github.stream29.kodex.rpc.models.EnvironmentTerminalWriteRequest
import io.github.stream29.kodex.utils.redis.RedisConnectionConfig
import io.github.stream29.kodex.utils.redis.SharedRedisClient
import io.ktor.client.request.bearerAuth
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.withTimeout
import java.util.UUID
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

val environmentTerminalStoreUnitTest by testSuite(
    compartment = { TestCompartment.RealTime },
    testConfig = if (System.getenv("KODEX_TEST_CLOUD_REDIS_URI") == null) TestConfig.disable() else TestConfig,
) {
    test("EnvironmentTerminalStore handles staged UTF-8 output, follow, observeList, await, quota, and disconnect in Redis") {
        val redisUri = checkNotNull(System.getenv("KODEX_TEST_CLOUD_REDIS_URI"))
        SharedRedisClient.open(RedisConnectionConfig(uri = redisUri)).use { redis ->
            EnvironmentTerminalStore(redis, keyPrefix = "env-term-unit:${UUID.randomUUID()}", maxRetainedBytes = 32).use { store ->
                val envId = EnvironmentId("env-unit")
                val gen = ConnectionGeneration(1L)
                val worldBytes = "世界!".encodeToByteArray()

                // Early output chunk split mid-UTF-8 char arrives before register() completes
                store.recordOutputPush(envId, gen, 42, "n42", offset = 6uL, bytes = worldBytes.copyOfRange(0, 2))
                val summary = store.register(
                    EnvironmentTerminalRegistration(envId, "MacBook", gen, sessionId = 42, registrationNonce = "n42", name = "Greet world", command = "echo", cwd = "/work", initialBytes = "hello ".encodeToByteArray(), initialTotalByteCount = 6uL, ttlSeconds = 30L),
                )
                assertEquals(8uL, summary.totalByteCount)
                assertEquals("Greet world", summary.name)

                val chunks = mutableListOf<String>()
                coroutineScope {
                    val followJob = async { store.followOutput(summary.ref, 6uL).collect { if (it.text.isNotEmpty()) chunks += it.text } }
                    val awaitJob = async { store.awaitTerminals(listOf(summary.ref), timeoutMs = 5_000L).toList().last() }
                    delay(40)
                    // Overlapping retry + rest of "世界!"
                    store.recordOutputPush(envId, gen, 42, "n42", offset = 7uL, bytes = byteArrayOf(worldBytes[1]) + worldBytes.copyOfRange(2, worldBytes.size))
                    delay(40)
                    store.markExited(envId, gen, 42, "n42", exitCode = 5)

                    followJob.await()
                    val awaited = awaitJob.await()
                    assertTrue(awaited.allDone && !awaited.timedOut)
                    assertEquals(5, awaited.terminals.single().exitCode)
                }
                assertEquals("世界!", chunks.joinToString(""))
                val read = assertIs<ReadTerminalResult.Chunk>(store.readOutput(summary.ref, 0uL, UInt.MAX_VALUE))
                assertEquals("hello 世界!", read.slice.head.decodeToString())

                val overflow = store.register(EnvironmentTerminalRegistration(envId, "MacBook", gen, sessionId = 43, registrationNonce = "n43", command = "big", cwd = "/work"))
                store.recordOutputPush(envId, gen, 43, "n43", offset = 0uL, bytes = "0123456789abcdef0123456789abcdefTAIL".encodeToByteArray())
                assertIs<ReadTerminalResult.NotRetained>(store.readOutput(overflow.ref, 0uL, 10u))
                val tail = assertIs<ReadTerminalResult.Chunk>(store.readOutput(overflow.ref, 4uL, 100u))
                assertEquals("456789abcdef0123456789abcdefTAIL", tail.slice.head.decodeToString())

                store.onConnectionDisconnected(envId, gen, DisconnectReason.SocketClosed)
                val afterDisconnect = assertNotNull(store.get(overflow.ref))
                assertEquals(EnvironmentTerminalStatus.Disconnected, afterDisconnect.status)
                assertNull(afterDisconnect.exitCode)
                assertTrue(store.observeList(envId, null).first().any { it.ref == overflow.ref })
            }
        }
    }
}

val environmentTerminalEndToEndTest by testSuite(
    compartment = { TestCompartment.RealTime },
    testConfig = if (System.getenv("KODEX_TEST_CLOUD_PG_HOST") == null || System.getenv("KODEX_TEST_CLOUD_REDIS_URI") == null) {
        TestConfig.disable()
    } else {
        TestConfig
    },
) {
    test("cross-device spawn/list/details/read/follow/write/await/kill via Redis, Auth, Disconnect, and --ttl") {
        withTimeout(90.seconds) {
            withGlobalBusinessLiveFixture {
                val envAlpha = EnvironmentId("env-term-alpha")
                val envBeta = EnvironmentId("env-term-beta")
                daemon(envBeta, "WinBox") { betaDaemon ->
                    val interactiveRef = coroutineScope {
                        daemon(envAlpha, "MacBook") {
                            business { g ->
                                // 1. Short command completes during spawn yield and remains inspectable
                                val fast = g.spawnEnvironmentTerminal(
                                    EnvironmentTerminalSpawnRequest("MacBook", "echo quick-ok", "/work", yieldTimeMs = 5_000L, tty = false, login = false),
                                )
                                assertEquals(EnvironmentTerminalStatus.Exited, fast.status)
                                assertEquals(0, fast.exitCode)
                                assertContains(fast.output, "quick-ok")
                                assertEquals(EnvironmentTerminalStatus.Exited, g.getEnvironmentTerminalDetails(fast.ref).status)

                                // 2. Streaming interactive terminal on WinBox: write + follow + await + read
                                val interactive = g.spawnEnvironmentTerminal(
                                    EnvironmentTerminalSpawnRequest(
                                        environmentName = "WinBox",
                                        command = "while IFS= read -r line; do echo \"GOT:${'$'}line\"; if [ \"${'$'}line\" = \"quit\" ]; then exit 7; fi; done",
                                        cwd = "/work", yieldTimeMs = 200L, tty = false, login = false,
                                    ),
                                )
                                assertEquals(EnvironmentTerminalStatus.Running, interactive.status)
                                assertTrue(g.listEnvironmentTerminals("WinBox").any { it.ref == interactive.ref })

                                val followChunks = mutableListOf<String>()
                                val liveTerminals = mutableListOf<List<io.github.stream29.kodex.rpc.models.EnvironmentTerminalSummary>>()
                                val listFlowJob = async { g.listEnvironmentTerminalsFlow("WinBox").collect { liveTerminals += it } }
                                val followJob = async { g.followEnvironmentTerminalOutput(interactive.ref, 0uL).collect { if (it.text.isNotEmpty()) followChunks += it.text } }
                                val awaitJob = async { g.awaitEnvironmentTerminals(EnvironmentTerminalAwaitRequest(listOf(interactive.ref), 15_000L)).toList().last() }
                                delay(120)

                                assertEquals(EnvironmentTerminalStatus.Running, g.writeEnvironmentTerminal(interactive.ref, EnvironmentTerminalWriteRequest("alpha\n", yieldTimeMs = 500L)).status)
                                val w2 = g.writeEnvironmentTerminal(interactive.ref, EnvironmentTerminalWriteRequest("quit\n", yieldTimeMs = 2_000L))
                                assertEquals(EnvironmentTerminalStatus.Exited, w2.status)
                                assertEquals(7, w2.exitCode)

                                followJob.await()
                                val awaited = awaitJob.await()
                                withTimeout(5.seconds) { while (liveTerminals.none { list -> list.any { it.ref == interactive.ref && it.status == EnvironmentTerminalStatus.Exited } }) delay(20) }
                                listFlowJob.cancel()
                                assertTrue(awaited.allDone)
                                assertEquals(7, awaited.terminals.single().exitCode)
                                val combined = followChunks.joinToString("")
                                assertContains(combined, "GOT:alpha")
                                assertContains(combined, "GOT:quit")
                                assertContains(g.readEnvironmentTerminalOutput(interactive.ref, 0uL, UInt.MAX_VALUE).head.decodeToString(), "GOT:quit")
                                assertTrue((checkNotNull(g.getEnvironmentTerminalDetails(interactive.ref).expiresAt)).toEpochMilliseconds() > 0L)

                                // 3. AgentCli allowed (defaults to bound env); EnvironmentAgent forbidden (403)
                                val agentId = g.createSession("/work", envAlpha.value)
                                val cliCred = restricted(agentId, envAlpha)
                                business(cliCred.plaintextToken) { cli ->
                                    val ownSpawn = cli.spawnEnvironmentTerminal(EnvironmentTerminalSpawnRequest(command = "echo from-cli", cwd = "/work", yieldTimeMs = 5_000L, tty = false, login = false))
                                    assertEquals("MacBook", ownSpawn.environmentName)
                                    assertContains(ownSpawn.output, "from-cli")
                                    assertTrue(cli.listEnvironmentTerminals(null).any { it.ref == interactive.ref })
                                }
                                val agentResp = http.post("$origin/api/environments/terminals/list") {
                                    bearerAuth(betaDaemon.credential)
                                    contentType(ContentType.Application.Json)
                                    setBody("{}")
                                }
                                assertEquals(HttpStatusCode.Forbidden, agentResp.status)

                                // 4. --ttl 1 auto-reaps running terminal on WinBox
                                val ttlSpawn = g.spawnEnvironmentTerminal(
                                    EnvironmentTerminalSpawnRequest("WinBox", "sleep 30", "/work", yieldTimeMs = 150L, ttlSeconds = 1L, tty = false, login = false),
                                )
                                assertEquals(EnvironmentTerminalStatus.Running, ttlSpawn.status)
                                val reaped = g.awaitEnvironmentTerminals(EnvironmentTerminalAwaitRequest(listOf(ttlSpawn.ref), 10_000L)).toList().last()
                                assertTrue(reaped.allDone)
                                assertEquals(EnvironmentTerminalStatus.Exited, reaped.terminals.single().status)

                                // 5. Running sleeper on MacBook transitions to Disconnected when daemon block exits
                                g.spawnEnvironmentTerminal(
                                    EnvironmentTerminalSpawnRequest("MacBook", "sleep 30", "/work", yieldTimeMs = 150L, tty = false, login = false),
                                ).ref
                            }
                        }
                    }

                    // Outside MacBook daemon block: sleeper is Disconnected and rejects write (SHELL_STDIN_CLOSED)
                    business { g ->
                        val awaited = g.awaitEnvironmentTerminals(EnvironmentTerminalAwaitRequest(listOf(interactiveRef), 10_000L)).toList().last()
                        assertTrue(awaited.allDone)
                        assertEquals(EnvironmentTerminalStatus.Disconnected, awaited.terminals.single().status)
                        assertNull(awaited.terminals.single().exitCode)
                        val ex = assertFailsWith<BusinessCallException> {
                            g.writeEnvironmentTerminal(interactiveRef, EnvironmentTerminalWriteRequest("hi\n"))
                        }
                        val reported = assertIs<BusinessCallFailure.Reported>(ex.failure)
                        assertEquals(BusinessErrorCode.SHELL_STDIN_CLOSED, reported.error.code)
                    }
                }
            }
        }
    }
}
