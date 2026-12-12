@file:OptIn(kotlin.time.ExperimentalTime::class)

package io.github.stream29.kodex.app.cloudbackend

import de.infix.testBalloon.framework.core.TestCompartment
import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.backend.http.BusinessCallException
import io.github.stream29.kodex.backend.http.BusinessCallFailure
import io.github.stream29.kodex.backend.http.BusinessErrorCode
import io.github.stream29.kodex.env.protocol.EnvironmentId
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
) {
    test("EnvironmentTerminalStore handles ordered HTTP UTF-8 output, follow, observation, quota, and kill tombstone in Redis") {
        val redisUri = requireCloudTestRedis()
        SharedRedisClient.open(RedisConnectionConfig(uri = redisUri)).use { redis ->
            EnvironmentTerminalStore(redis, keyPrefix = "env-term-unit:${UUID.randomUUID()}", maxRetainedBytes = 32).use { store ->
                val envId = EnvironmentId("env-unit")
                val worldBytes = "世界!".encodeToByteArray()

                val summary = store.createPendingRunning(
                    environmentId = envId,
                    environmentName = "MacBook",
                    name = "Greet world",
                    command = "echo",
                    cwd = "/work",
                    shell = "bash",
                    ttlSeconds = 30L,
                )
                assertEquals("Greet world", summary.name)
                assertEquals("bash", summary.shell)

                assertIs<TerminalHttpReportResult.Accepted>(
                    store.acceptHttpReport(summary.ref, envId, 0uL, "hello ".encodeToByteArray() + worldBytes.copyOfRange(0, 2), null),
                )
                assertEquals(8uL, store.get(summary.ref)?.totalByteCount)

                val chunks = mutableListOf<String>()
                coroutineScope {
                    val followJob = async { store.followOutput(summary.ref, 6uL).collect { if (it.text.isNotEmpty()) chunks += it.text } }
                    val exitObserver = async {
                        withTimeout(5.seconds) {
                            store.observe(summary.ref).first { it?.status == EnvironmentTerminalStatus.Exited }
                        }
                    }
                    delay(40)
                    // Overlapping retry + rest of "世界!" + final exitCode
                    assertIs<TerminalHttpReportResult.Accepted>(
                        store.acceptHttpReport(
                            summary.ref,
                            envId,
                            7uL,
                            byteArrayOf(worldBytes[1]) + worldBytes.copyOfRange(2, worldBytes.size),
                            exitCode = 5,
                        ),
                    )

                    followJob.await()
                    assertEquals(5, exitObserver.await()?.exitCode)
                }
                assertEquals("世界!", chunks.joinToString(""))
                val read = assertIs<ReadTerminalResult.Chunk>(store.readOutput(summary.ref, 0uL, UInt.MAX_VALUE))
                assertEquals("hello 世界!", read.slice.head.decodeToString())

                val overflow = store.createPendingRunning(
                    environmentId = envId,
                    environmentName = "MacBook",
                    command = "big",
                    cwd = "/work",
                )
                assertIs<TerminalHttpReportResult.Accepted>(
                    store.acceptHttpReport(overflow.ref, envId, 0uL, "0123456789abcdef0123456789abcdefTAIL".encodeToByteArray(), null),
                )
                val retained = assertIs<ReadTerminalResult.Chunk>(store.readOutput(overflow.ref, 0uL, 100u)).slice
                assertEquals(36uL, retained.totalByteCount)
                assertEquals(30uL, retained.omittedByteCount)
                assertEquals("012", retained.head.decodeToString())
                assertEquals("AIL", retained.tail.decodeToString())

                val afterKill = assertNotNull(store.markKilled(overflow.ref))
                assertEquals(EnvironmentTerminalStatus.Killed, afterKill.status)
                assertNull(afterKill.exitCode)
                assertEquals(TerminalHttpReportResult.Gone, store.acceptHttpReport(overflow.ref, envId, 36uL, ByteArray(0), null))
                assertTrue(store.observeList(envId, null).first().any { it.ref == overflow.ref })
            }
        }
    }
}

val environmentTerminalEndToEndTest by testSuite(
    compartment = { TestCompartment.RealTime },
) {
    test("cross-device spawn/list/details/read/follow/write/kill via HTTP report, Auth, --ttl, and offline kill tombstone") {
        withTimeout(90.seconds) {
            withGlobalBusinessLiveFixture {
                val envAlpha = EnvironmentId("env-term-alpha")
                val envBeta = EnvironmentId("env-term-beta")
                daemon(envBeta, "WinBox") { betaDaemon ->
                    val sleeperRef = coroutineScope {
                        daemon(envAlpha, "MacBook") {
                            business { g ->
                                // 1. Short command completes during spawn timeout and remains inspectable
                                val fast = g.spawnEnvironmentTerminal(
                                    EnvironmentTerminalSpawnRequest("MacBook", "echo quick-ok", cwd = "/work", timeoutSeconds = 5L, tty = false, login = false),
                                )
                                assertEquals(EnvironmentTerminalStatus.Exited, fast.status)
                                assertEquals(0, fast.exitCode)
                                assertContains(fast.output, "quick-ok")
                                assertNotNull(fast.shell)
                                assertEquals(EnvironmentTerminalStatus.Exited, g.getEnvironmentTerminalDetails(fast.ref).status)

                                // 2. Streaming interactive terminal on WinBox: write + follow + read
                                val interactive = g.spawnEnvironmentTerminal(
                                    EnvironmentTerminalSpawnRequest(
                                        environmentName = "WinBox",
                                        command = "while IFS= read -r line; do echo \"GOT:${'$'}line\"; if [ \"${'$'}line\" = \"quit\" ]; then exit 7; fi; done",
                                        cwd = "/work", timeoutSeconds = 0L, tty = false, login = false,
                                    ),
                                )
                                assertEquals(EnvironmentTerminalStatus.Running, interactive.status)
                                assertTrue(g.listEnvironmentTerminals("WinBox").any { it.ref == interactive.ref })

                                val followChunks = mutableListOf<String>()
                                val liveTerminals = mutableListOf<List<io.github.stream29.kodex.rpc.models.EnvironmentTerminalSummary>>()
                                val listFlowJob = async { g.listEnvironmentTerminalsFlow("WinBox").collect { liveTerminals += it } }
                                val followJob = async { g.followEnvironmentTerminalOutput(interactive.ref, 0uL).collect { if (it.text.isNotEmpty()) followChunks += it.text } }
                                delay(120)

                                g.writeEnvironmentTerminal(interactive.ref, EnvironmentTerminalWriteRequest("alpha\n"))
                                g.writeEnvironmentTerminal(interactive.ref, EnvironmentTerminalWriteRequest("quit\n", closeInput = true))

                                followJob.await()
                                withTimeout(5.seconds) {
                                    while (liveTerminals.none { list -> list.any { it.ref == interactive.ref && it.status == EnvironmentTerminalStatus.Exited } }) delay(20)
                                }
                                listFlowJob.cancel()
                                val detailsAfterExit = g.getEnvironmentTerminalDetails(interactive.ref)
                                assertEquals(EnvironmentTerminalStatus.Exited, detailsAfterExit.status)
                                assertEquals(7, detailsAfterExit.exitCode)
                                val combined = followChunks.joinToString("")
                                assertContains(combined, "GOT:alpha")
                                assertContains(combined, "GOT:quit")
                                assertContains(g.readEnvironmentTerminalOutput(interactive.ref, 0uL, UInt.MAX_VALUE).head.decodeToString(), "GOT:quit")
                                assertTrue((checkNotNull(detailsAfterExit.expiresAt)).toEpochMilliseconds() > 0L)

                                // 3. AgentCli allowed (defaults to bound env); EnvironmentAgent forbidden (403)
                                val agentId = g.spawnTestSession("/work", envAlpha.value)
                                val cliCred = restricted(agentId, envAlpha)
                                business(cliCred.plaintextToken) { cli ->
                                    val ownSpawn = cli.spawnEnvironmentTerminal(
                                        EnvironmentTerminalSpawnRequest(command = "echo from-cli", cwd = "/work", timeoutSeconds = 5L, tty = false, login = false),
                                    )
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

                                // 4. --ttl 1 auto-reaps running terminal on WinBox as Killed
                                val ttlSpawn = g.spawnEnvironmentTerminal(
                                    EnvironmentTerminalSpawnRequest("WinBox", "sleep 30", cwd = "/work", timeoutSeconds = 0L, ttlSeconds = 1L, tty = false, login = false),
                                )
                                assertEquals(EnvironmentTerminalStatus.Running, ttlSpawn.status)
                                val reaped = withTimeout(10.seconds) {
                                    g.listEnvironmentTerminalsFlow("WinBox").first { terminals ->
                                        terminals.any { it.ref == ttlSpawn.ref && it.status == EnvironmentTerminalStatus.Killed }
                                    }
                                }
                                assertEquals(EnvironmentTerminalStatus.Killed, reaped.single { it.ref == ttlSpawn.ref }.status)

                                // 5. Running sleeper on MacBook can be killed offline via Redis tombstone
                                g.spawnEnvironmentTerminal(
                                    EnvironmentTerminalSpawnRequest("MacBook", "sleep 30", cwd = "/work", timeoutSeconds = 0L, tty = false, login = false),
                                ).ref
                            }
                        }
                    }

                    // Outside MacBook daemon block: offline kill succeeds via Killed tombstone and subsequent write rejects with SHELL_STDIN_CLOSED
                    business { g ->
                        g.killEnvironmentTerminal(sleeperRef)
                        val terminal = withTimeout(10.seconds) {
                            g.listEnvironmentTerminalsFlow(null).first { terminals ->
                                terminals.any { it.ref == sleeperRef && it.status == EnvironmentTerminalStatus.Killed }
                            }.single { it.ref == sleeperRef }
                        }
                        assertNull(terminal.exitCode)
                        val ex = assertFailsWith<BusinessCallException> {
                            g.writeEnvironmentTerminal(sleeperRef, EnvironmentTerminalWriteRequest("hi\n"))
                        }
                        val reported = assertIs<BusinessCallFailure.Reported>(ex.failure)
                        assertEquals(BusinessErrorCode.SHELL_STDIN_CLOSED, reported.error.code)
                    }
                }
            }
        }
    }
}
