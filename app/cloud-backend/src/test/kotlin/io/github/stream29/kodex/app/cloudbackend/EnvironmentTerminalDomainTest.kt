@file:OptIn(kotlin.time.ExperimentalTime::class)

package io.github.stream29.kodex.app.cloudbackend

import io.github.stream29.kodex.backend.http.CliResumeCursor
import io.github.stream29.kodex.backend.http.CliInvocation
import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.app.cloudbackend.cli.core.CliResult
import io.github.stream29.kodex.app.cloudbackend.cli.core.FakeCliCoreBackend
import io.github.stream29.kodex.app.cloudbackend.cli.core.createCliCoreEngine
import io.github.stream29.kodex.app.cloudbackend.cli.core.operatorContext
import io.github.stream29.kodex.app.cloudbackend.cli.streaming.CliTerminalFollowLine
import io.github.stream29.kodex.app.cloudbackend.cli.streaming.asCliTerminalFollowBackend
import io.github.stream29.kodex.app.cloudbackend.cli.streaming.registerCliTerminalFollowCommand
import io.github.stream29.kodex.backend.http.BusinessCallException
import io.github.stream29.kodex.backend.http.BusinessCallFailure
import io.github.stream29.kodex.backend.http.BusinessErrorCode
import io.github.stream29.kodex.backend.http.CliStreamFrame
import io.github.stream29.kodex.env.protocol.EnvironmentId
import io.github.stream29.kodex.rpc.models.EnvironmentTerminalRef
import io.github.stream29.kodex.rpc.models.ActiveTextMaxChunkBytes
import io.github.stream29.kodex.rpc.models.EnvironmentTerminalMaxRetainedBytes
import io.github.stream29.kodex.rpc.models.EnvironmentTerminalOutputFrame
import io.github.stream29.kodex.rpc.models.EnvironmentTerminalSpawnRequest
import io.github.stream29.kodex.rpc.models.EnvironmentTerminalSummary
import io.github.stream29.kodex.rpc.models.EnvironmentTerminalWriteRequest
import io.github.stream29.kodex.rpc.models.TerminalLifecycle
import io.github.stream29.kodex.tool.spawnterminal.TerminalExecutionStatus
import io.github.stream29.kodex.utils.redis.awaitRedisCancellable
import io.github.stream29.kodex.utils.shellclient.StdoutBufferHeadTailRetentionPercent
import io.github.stream29.kodex.utils.shellclient.renderedBytes
import io.github.stream29.kodex.utils.shellclient.retainedByteCount
import io.ktor.client.request.bearerAuth
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.flow.take
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.Json
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.assertContentEquals
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Clock
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

val environmentTerminalStoreUnitTest by testSuite(
    compartment = { CloudStorageConcurrentCompartment },
) {
    val sharedRedis = testFixture { openCloudSharedRedis() } closeWith { closeAsync() }

    test("terminal snapshot reads retained running timeout and exited status") {
        withIsolatedRedisNamespaces(sharedRedis(), prefix = "env_term_snap") { redis, namespaces ->
            EnvironmentTerminalStore(redis, redis.bus, namespace = namespaces.terminalKeyPrefix).use { store ->
                val environment = EnvironmentId("snapshot-read")
                val summary = store.createPendingRunning(
                    environmentId = environment, command = "complete", cwd = "/work",
                )
                val startedAt = Clock.System.now()
                val client = RemoteSpawnTerminalClient(
                    targetProvider = { error("Snapshots do not start terminals.") },
                    terminalStoreProvider = { store },
                )
                val running = assertNotNull(
                    client.snapshotTerminal(summary.ref, 100, startedAt, timedOut = true),
                )
                assertEquals(TerminalExecutionStatus.Running, running.status)
                assertTrue(running.timedOut)
                assertIs<TerminalHttpReportResult.Accepted>(
                    store.acceptHttpReport(summary.ref, environment, 0uL, "completed".encodeToByteArray(), exitCode = 0),
                )
                val exited = assertNotNull(client.snapshotTerminal(summary.ref, 100, startedAt, timedOut = true))
                assertEquals(TerminalExecutionStatus.Exited, exited.status)
                assertEquals(0, exited.exitCode)
                assertEquals(false, exited.timedOut)
                assertContains(exited.output, "completed")
            }
        }
    }

    test("EnvironmentTerminalStore handles ordered HTTP UTF-8 output, follow, observation, quota, and kill tombstone in Redis") {
        withIsolatedRedisNamespaces(sharedRedis(), prefix = "env_term_unit") { redis, namespaces ->
            EnvironmentTerminalStore(redis, redis.bus, namespace = namespaces.terminalKeyPrefix, maxRetainedBytes = 32).use { store ->
                val envId = EnvironmentId("env-unit")
                val worldBytes = "世界!".encodeToByteArray()

                val summary = store.createPendingRunning(
                    environmentId = envId,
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
                assertEquals(8uL, store.getDetails(summary.ref)?.totalByteCount)

                val chunks = mutableListOf<String>()
                coroutineScope {
                    val followJob = async {
                        store.followOutput(summary.ref, 6uL).collect { chunks += it.slice.renderedBytes().decodeToString() }
                    }
                    val exitObserver = async {
                        withTimeout(5.seconds) {
                            store.observe(summary.ref).first { it?.lifecycle == TerminalLifecycle.Exited(5) }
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
                    assertEquals(TerminalLifecycle.Exited(5), exitObserver.await()?.lifecycle)
                }
                assertEquals("世界!", chunks.joinToString(""))
                val read = assertIs<ReadTerminalResult.Chunk>(store.readOutput(summary.ref, 0uL, UInt.MAX_VALUE))
                assertEquals("hello 世界!", read.slice.head.decodeToString())
                assertNotNull(summary.hardDeadlineAt)
                assertEquals(summary.hardDeadlineAt, store.getDetails(summary.ref)?.hardDeadlineAt)

                val overflow = store.createPendingRunning(
                    environmentId = envId,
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

                assertTrue(store.markKilled(overflow.ref))
                assertEquals(TerminalLifecycle.Killed, store.get(overflow.ref)?.lifecycle)
                assertEquals(TerminalHttpReportResult.Gone, store.acceptHttpReport(overflow.ref, envId, 36uL, ByteArray(0), null))
                assertTrue(store.observeList(envId, null).first().any { it.ref == overflow.ref })
            }
        }
    }

    test("terminal catalog uses scoped invalidation and never publishes heartbeat/output updates") {
        withTimeout(10.seconds) {
            withIsolatedRedisNamespaces(sharedRedis(), prefix = "env_term_scoped") { redis, namespaces ->
                val prefix = namespaces.terminalKeyPrefix
                val env = EnvironmentId("catalog")
                val agentA = AgentId(1)
                val agentB = AgentId(2)
                EnvironmentTerminalStore(redis, redis.bus, namespace = prefix).use { store ->
                    redis.bus.let { bus ->
                        bus.withSubscription("$prefix:changes:agent:${agentA.value}") { aChanges ->
                            bus.withSubscription("$prefix:changes:agent:${agentB.value}") { bChanges ->
                                bus.withSubscription("$prefix:changes:env:${env.value}") { envChanges ->
                                    bus.withSubscription("$prefix:changes:all") { allChanges ->
                                        val a = Channel<List<EnvironmentTerminalSummary>>(Channel.UNLIMITED)
                                        val b = Channel<List<EnvironmentTerminalSummary>>(Channel.UNLIMITED)
                                        val collectA = launch { store.observeList(env, agentA).collect { a.send(it) } }
                                        val collectB = launch { store.observeList(agentId = agentB).collect { b.send(it) } }
                                        try {
                                            assertEquals(emptyList(), a.receive())
                                            assertEquals(emptyList(), b.receive())
                                            val terminal = store.createPendingRunning(
                                                environmentId = env, agentId = agentA,
                                                command = "cat", cwd = "/work", notifyOnExit = false,
                                            )
                                            assertEquals(listOf(terminal), a.receive())
                                            aChanges.receive()
                                            envChanges.receive()
                                            allChanges.receive()
                                            assertIs<TerminalHttpReportResult.Accepted>(
                                                store.acceptHttpReport(terminal.ref, env, 0uL, ByteArray(0), null),
                                            )
                                            assertIs<TerminalHttpReportResult.Accepted>(
                                                store.acceptHttpReport(terminal.ref, env, 0uL, "ok".encodeToByteArray(), null),
                                            )
                                            assertNull(withTimeoutOrNull(150.milliseconds) { a.receive() })
                                            assertTrue(aChanges.tryReceive().isFailure)
                                            assertTrue(envChanges.tryReceive().isFailure)
                                            assertTrue(allChanges.tryReceive().isFailure)
                                            assertEquals(2uL, store.getDetails(terminal.ref)?.totalByteCount)
                                            assertIs<TerminalHttpReportResult.Accepted>(
                                                store.acceptHttpReport(terminal.ref, env, 2uL, ByteArray(0), 7),
                                            )
                                            assertEquals(listOf(terminal.copy(lifecycle = TerminalLifecycle.Exited(7))), a.receive())
                                            aChanges.receive()
                                            envChanges.receive()
                                            allChanges.receive()
                                            assertNull(withTimeoutOrNull(150.milliseconds) { b.receive() })
                                            assertTrue(bChanges.tryReceive().isFailure)
                                        } finally {
                                            collectA.cancelAndJoin()
                                            collectB.cancelAndJoin()
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
    }

    test("an empty catalog recovers a missed first insert without another publication") {
        withTimeout(5.seconds) {
            withIsolatedRedisNamespaces(sharedRedis(), prefix = "term_missed_insert") { redis, namespaces ->
                val prefix = namespaces.terminalKeyPrefix
                val env = EnvironmentId("missed-insert")
                val index = "$prefix:env:${env.value}:terminals"
                val commands = redis.connectStrings().async()
                EnvironmentTerminalStore(redis, redis.bus, prefix, emptyListRecheck = 200.milliseconds).use { store ->
                    val terminal = store.createPendingRunning(environmentId = env, command = "cat", cwd = "/work")
                    val score = checkNotNull(commands.zscore(index, terminal.ref.value).awaitRedisCancellable())
                    commands.zrem(index, terminal.ref.value).awaitRedisCancellable()
                    val snapshots = store.observeList(env).onEach { rows ->
                        // Restore the real index entry without publishing a change after the empty snapshot.
                        if (rows.isEmpty()) commands.zadd(index, score, terminal.ref.value).awaitRedisCancellable()
                    }.take(2).toList()
                    assertEquals(listOf(emptyList(), listOf(terminal)), snapshots)
                }
            }
        }
    }

    test("an empty catalog stays idle and both rolling lease and terminal retention expire without publications") {
        withTimeout(10.seconds) {
            withIsolatedRedisNamespaces(sharedRedis(), prefix = "env_term_exp") { redis, namespaces ->
                val prefix = namespaces.terminalKeyPrefix
                val env = EnvironmentId("expiry")
                val clockReads = AtomicInteger()
                val clock = object : Clock {
                    override fun now() = Clock.System.now().also { clockReads.incrementAndGet() }
                }
                EnvironmentTerminalStore(
                    redis, redis.bus, namespace = prefix, activeLease = 600.milliseconds,
                    postTerminalRetention = 350.milliseconds, clock = clock,
                ).use { store ->
                    val updates = Channel<List<EnvironmentTerminalSummary>>(Channel.UNLIMITED)
                    val collector = launch { store.observeList(env).collect { updates.send(it) } }
                    try {
                        assertEquals(emptyList(), updates.receive())
                        val idleReads = clockReads.get()
                        assertNull(withTimeoutOrNull(350.milliseconds) { updates.receive() })
                        assertEquals(idleReads, clockReads.get(), "Empty observer must not poll before the low-frequency recheck")
                        for (exitCode in listOf(null, 7)) {
                            val summary = store.createPendingRunning(
                                environmentId = env, command = "cat", cwd = "/work",
                                ttlSeconds = 30L,
                            )
                            assertEquals(listOf(summary), updates.receive())
                            if (exitCode != null) {
                                assertIs<TerminalHttpReportResult.Accepted>(
                                    store.acceptHttpReport(summary.ref, env, 0uL, ByteArray(0), exitCode),
                                )
                                assertEquals(listOf(summary.copy(lifecycle = TerminalLifecycle.Exited(exitCode))), updates.receive())
                            }
                            assertEquals(emptyList(), updates.receive())
                            assertNull(store.get(summary.ref))
                        }
                    } finally {
                        withTimeout(2.seconds) { collector.cancelAndJoin() }
                    }
                }
            }
        }
    }

    test("CLI terminal read --follow reuses Redis frames across Reconnect without splitting UTF-8") {
        withTimeout(10.seconds) {
            withIsolatedRedisNamespaces(sharedRedis(), prefix = "env_term_cli") { redis, namespaces ->
                EnvironmentTerminalStore(
                    redis, redis.bus, namespace = namespaces.terminalKeyPrefix, activeLease = 2.seconds,
                ).use { store ->
                    val env = EnvironmentId("cli")
                    val terminal = store.createPendingRunning(environmentId = env, command = "cat", cwd = "/work")
                    val rune = "界".encodeToByteArray()
                    assertIs<TerminalHttpReportResult.Accepted>(
                        store.acceptHttpReport(terminal.ref, env, 0uL, "hi-".encodeToByteArray() + rune.copyOfRange(0, 2), null),
                    )
                    val draining = CompletableDeferred<Unit>()
                    val firstEngine = createCliCoreEngine(FakeCliCoreBackend()) {
                        registerCliTerminalFollowCommand(store.asCliTerminalFollowBackend(segmentLimit = 5.seconds, draining = draining))
                    }
                    val initial = assertIs<CliResult.Stream>(
                        firstEngine.execute(operatorContext(listOf("terminal", "read", "--follow", "--", terminal.ref.value))),
                    )
                    val firstFrames = buildList {
                        initial.frames.collect { frame ->
                            add(frame)
                            if (frame is CliStreamFrame.Stdout) draining.complete(Unit)
                        }
                    }
                    val prefix = Json.decodeFromString<CliTerminalFollowLine>(assertIs<CliStreamFrame.Stdout>(firstFrames.first()).text)
                    val reconnect = assertIs<CliStreamFrame.Reconnect>(firstFrames.last())
                    assertEquals("hi-", prefix.text)
                    assertEquals(3uL, prefix.nextOffset)
                    assertEquals(5uL, prefix.totalByteCount)
                    assertEquals(CliResumeCursor.TerminalFollow(terminal.ref.value, 3uL), reconnect.cursor)
                    assertNull(reconnect.remainingMs)
                    assertIs<TerminalHttpReportResult.Accepted>(
                        store.acceptHttpReport(terminal.ref, env, 5uL, byteArrayOf(rune.last()) + "🙂\n".encodeToByteArray(), 7),
                    )
                    val nextEngine = createCliCoreEngine(FakeCliCoreBackend()) {
                        registerCliTerminalFollowCommand(store.asCliTerminalFollowBackend(segmentLimit = 5.seconds))
                    }
                    val resumed = assertIs<CliResult.Stream>(nextEngine.execute(operatorContext(CliInvocation.Resume(reconnect.cursor)))).frames.toList()
                    val tail = Json.decodeFromString<CliTerminalFollowLine>(assertIs<CliStreamFrame.Stdout>(resumed.first()).text)
                    assertEquals("hi-界🙂\n", prefix.text + tail.text)
                    assertEquals(prefix.nextOffset, tail.offset)
                    assertEquals(11uL, tail.nextOffset)
                    assertEquals("exited", tail.status)
                    assertEquals(7, tail.exitCode)
                    assertEquals(CliStreamFrame.Exit(0), resumed.last())

                    // The CLI forwards positional arguments after "--", including dash-prefixed base64url IDs.
                    val expiring = store.createPendingRunning(
                        ref = EnvironmentTerminalRef("-AAAAAAAAAAAAAAAAAAAAA"),
                        environmentId = env, command = "cat", cwd = "/work",
                    )
                    val expired = assertIs<CliResult.Stream>(
                        nextEngine.execute(operatorContext(listOf("terminal", "read", "--follow", "--", expiring.ref.value))),
                    ).frames.toList()
                    assertEquals(listOf(CliStreamFrame.Stderr("SHELL_NOT_REGISTERED\n"), CliStreamFrame.Exit(1)), expired)
                }
            }
        }
    }
}

val environmentTerminalEndToEndTest by testSuite(
    compartment = { CloudStorageConcurrentCompartment },
) {
    val adminPool = testFixture { openCloudPostgresAdminPool() } closeWith { closeAsync() }
    val sharedRedis = testFixture { openCloudSharedRedis() } closeWith { closeAsync() }

    test("G67 finite stream retains exact UTF-8 bytes and gaps across interruption, and terminates by lifecycle") {
        withTimeout(90.seconds) {
            withGlobalBusinessLiveFixture(
                terminalStoreFactory = { redis, prefix ->
                    EnvironmentTerminalStore(redis, redis.bus, namespace = prefix, activeLease = 3.seconds)
                },
                adminPool = adminPool(),
                sharedRedis = sharedRedis(),
                enableReadOnlyPool = false,
            ) {
                val store = checkNotNull(terminalStoreOverride)
                val env = EnvironmentId("g67")
                        suspend fun terminal() = store.createPendingRunning(
                            environmentId = env, command = "cat", cwd = "/work",
                        ).ref

                        // Distinct four-byte sequences straddle both chunk boundaries and the overflow edges.
                        val payload = buildString {
                            append('!')
                            repeat(EnvironmentTerminalMaxRetainedBytes / 4) { append(if (it % 2 == 0) "🙂" else "🙃") }
                            append("尾")
                        }.encodeToByteArray()
                        val finished = terminal()
                        assertIs<TerminalHttpReportResult.Accepted>(store.acceptHttpReport(finished, env, 0uL, payload, 7))

                        // Cancel the first HTTP subscription after its first frame; the new connection starts at its cursor.
                        val beforeCut = business(multiplexSubscriptions = true) { g ->
                            g.followEnvironmentTerminalOutput(finished, 0uL).take(1).toList().single()
                        }
                        assertEquals(TerminalLifecycle.Exited(7), beforeCut.lifecycle)
                        assertTrue(beforeCut.slice.nextOffset in 1uL..<payload.size.toULong())
                        val afterCut = business(multiplexSubscriptions = true) { g ->
                            g.followEnvironmentTerminalOutput(finished, beforeCut.slice.nextOffset).toList()
                        }
                        assertTrue(afterCut.isNotEmpty())
                        var cursor = 0uL
                        var omitted = 0uL
                        val frames: List<EnvironmentTerminalOutputFrame> = listOf(beforeCut) + afterCut
                        for ((ref, lifecycle, slice) in frames) {
                            assertEquals(finished, ref)
                            assertEquals(TerminalLifecycle.Exited(7), lifecycle)
                            assertEquals(cursor, slice.offset)
                            assertEquals(payload.size.toULong(), slice.totalByteCount)
                            assertTrue(slice.retainedByteCount <= ActiveTextMaxChunkBytes.toULong())
                            assertEquals(slice.retainedByteCount + slice.omittedByteCount, slice.nextOffset - slice.offset)
                            slice.head.decodeToString(throwOnInvalidSequence = true)
                            slice.tail.decodeToString(throwOnInvalidSequence = true)
                            val tailOffset = cursor + slice.head.size.toULong() + slice.omittedByteCount
                            assertContentEquals(payload.copyOfRange(cursor.toInt(), (cursor + slice.head.size.toULong()).toInt()), slice.head)
                            assertContentEquals(payload.copyOfRange(tailOffset.toInt(), slice.nextOffset.toInt()), slice.tail)
                            omitted += slice.omittedByteCount
                            cursor = slice.nextOffset
                        }
                        val segmentBudget = EnvironmentTerminalMaxRetainedBytes * StdoutBufferHeadTailRetentionPercent / 100
                        val headEnd = 1 + ((segmentBudget - 1) / 4) * 4
                        val tailStart = 1 + ((payload.size - segmentBudget - 1 + 3) / 4) * 4
                        assertEquals((tailStart - headEnd).toULong(), omitted)
                        assertEquals(payload.size.toULong(), cursor)

                        business(multiplexSubscriptions = true) { g ->
                            val atEnd = g.followEnvironmentTerminalOutput(finished, cursor).toList().single()
                            assertEquals(TerminalLifecycle.Exited(7), atEnd.lifecycle)
                            assertEquals(cursor, atEnd.slice.nextOffset)
                            assertEquals(0uL, atEnd.slice.retainedByteCount)
                            val outside = assertFailsWith<BusinessCallException> {
                                g.followEnvironmentTerminalOutput(finished, cursor + 1uL).toList()
                            }
                            assertEquals(BusinessErrorCode.OFFSET_OUT_OF_RANGE, assertIs<BusinessCallFailure.Reported>(outside.failure).error.code)

                            val running = terminal()
                            val killed = g.followEnvironmentTerminalOutput(running, 0uL).onEach {
                                if (it.lifecycle == TerminalLifecycle.Running) g.killEnvironmentTerminal(running)
                            }.toList()
                            assertEquals(listOf(TerminalLifecycle.Running, TerminalLifecycle.Killed), killed.map { it.lifecycle })

                            val expiring = terminal()
                            val seen = mutableListOf<TerminalLifecycle>()
                            val expired = withTimeout(8.seconds) {
                                assertFailsWith<BusinessCallException> {
                                    g.followEnvironmentTerminalOutput(expiring, 0uL).collect { seen += it.lifecycle }
                                }
                            }
                            assertEquals(listOf<TerminalLifecycle>(TerminalLifecycle.Running), seen)
                            assertEquals(BusinessErrorCode.SHELL_NOT_REGISTERED, assertIs<BusinessCallFailure.Reported>(expired.failure).error.code)
                        }
            }
        }
    }

    test("cross-device spawn/list/details/read/follow/write/kill via HTTP report, Auth, --ttl, and offline kill tombstone") {
        withTimeout(90.seconds) {
            withGlobalBusinessLiveFixture(adminPool = adminPool(), sharedRedis = sharedRedis(), enableReadOnlyPool = false) {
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
                                assertEquals(TerminalLifecycle.Exited(0), fast.lifecycle)
                                assertContains(fast.output, "quick-ok")
                                assertNotNull(fast.shell)
                                assertEquals(TerminalLifecycle.Exited(0), g.getEnvironmentTerminalDetails(fast.ref).lifecycle)

                                // 2. Streaming interactive terminal on WinBox: write + follow + read
                                val interactive = g.spawnEnvironmentTerminal(
                                    EnvironmentTerminalSpawnRequest(
                                        environmentName = "WinBox",
                                        command = "while IFS= read -r line; do echo \"GOT:${'$'}line\"; if [ \"${'$'}line\" = \"quit\" ]; then exit 7; fi; done",
                                        cwd = "/work", timeoutSeconds = 0L, tty = false, login = false,
                                    ),
                                )
                                assertEquals(TerminalLifecycle.Running, interactive.lifecycle)
                                assertTrue(g.listEnvironmentTerminals("WinBox").any { it.ref == interactive.ref })

                                val followChunks = mutableListOf<String>()
                                val liveTerminals = mutableListOf<List<io.github.stream29.kodex.rpc.models.EnvironmentTerminalSummary>>()
                                val listFlowJob = async { g.listEnvironmentTerminalsFlow("WinBox").collect { liveTerminals += it } }
                                val followJob = async {
                                    g.followEnvironmentTerminalOutput(interactive.ref, 0uL).collect {
                                        followChunks += it.slice.renderedBytes().decodeToString()
                                    }
                                }
                                delay(120)

                                g.writeEnvironmentTerminal(interactive.ref, EnvironmentTerminalWriteRequest("alpha\n"))
                                g.writeEnvironmentTerminal(interactive.ref, EnvironmentTerminalWriteRequest("quit\n", closeInput = true))

                                followJob.await()
                                withTimeout(5.seconds) {
                                    while (liveTerminals.none { list -> list.any { it.ref == interactive.ref && it.lifecycle == TerminalLifecycle.Exited(7) } }) delay(20)
                                }
                                listFlowJob.cancel()
                                val detailsAfterExit = g.getEnvironmentTerminalDetails(interactive.ref)
                                assertEquals(TerminalLifecycle.Exited(7), detailsAfterExit.lifecycle)
                                val combined = followChunks.joinToString("")
                                assertContains(combined, "GOT:alpha")
                                assertContains(combined, "GOT:quit")
                                assertContains(g.readEnvironmentTerminalOutput(interactive.ref, 0uL, UInt.MAX_VALUE).head.decodeToString(), "GOT:quit")
                                assertNull(detailsAfterExit.hardDeadlineAt)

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
                                    testBusinessProtocol()
                                    bearerAuth(betaDaemon.credential)
                                    contentType(ContentType.Application.Json)
                                    setBody("{}")
                                }
                                assertEquals(HttpStatusCode.Forbidden, agentResp.status)

                                // 4. --ttl 1 auto-reaps running terminal on WinBox as Killed
                                val ttlSpawn = g.spawnEnvironmentTerminal(
                                    EnvironmentTerminalSpawnRequest("WinBox", "sleep 30", cwd = "/work", timeoutSeconds = 0L, ttlSeconds = 1L, tty = false, login = false),
                                )
                                assertEquals(TerminalLifecycle.Running, ttlSpawn.lifecycle)
                                val deadline = assertNotNull(g.getEnvironmentTerminalDetails(ttlSpawn.ref).hardDeadlineAt)
                                val reaped = withTimeout(10.seconds) {
                                    g.listEnvironmentTerminalsFlow("WinBox").first { terminals ->
                                        terminals.any { it.ref == ttlSpawn.ref && it.lifecycle == TerminalLifecycle.Killed }
                                    }
                                }
                                assertEquals(deadline, reaped.single { it.ref == ttlSpawn.ref }.hardDeadlineAt)

                                // The retained terminal must follow the catalog even without a terminal update.
                                val renamed = withTimeout(5.seconds) {
                                    g.listEnvironmentTerminalsFlow(envBeta.value).onEach { rows ->
                                        if (rows.any { it.ref == interactive.ref && it.environmentName == "WinBox" }) {
                                            g.renameEnvironment(envBeta, "Renamed WinBox")
                                        }
                                    }.first { rows -> rows.any { it.ref == interactive.ref && it.environmentName == "Renamed WinBox" } }
                                }
                                assertEquals(TerminalLifecycle.Exited(7), renamed.single { it.ref == interactive.ref }.lifecycle)
                                assertEquals("Renamed WinBox", g.getEnvironmentTerminalDetails(interactive.ref).environmentName)
                                assertTrue(g.listEnvironmentTerminals("Renamed WinBox").any { it.ref == interactive.ref })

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
                                terminals.any { it.ref == sleeperRef && it.lifecycle == TerminalLifecycle.Killed }
                            }.single { it.ref == sleeperRef }
                        }
                        assertEquals(TerminalLifecycle.Killed, terminal.lifecycle)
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
