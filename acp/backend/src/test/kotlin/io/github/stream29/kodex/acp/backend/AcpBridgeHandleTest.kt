package io.github.stream29.kodex.acp.backend

import io.github.stream29.kodex.acp.contract.AcpClientConfig
import io.github.stream29.kodex.acp.contract.AcpContractJson
import io.github.stream29.kodex.acp.contract.AcpTransport
import io.github.stream29.kodex.agentruntime.contract.RecoverableTurnInterruptionException
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.yield
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

@OptIn(ExperimentalCoroutinesApi::class)
class AcpBridgeHandleTest {
    @Test
    fun resumedAttachmentReconcilesOnlyMismatchedPersistedOverrides() = runTest {
        val transport = HandleCompactTransport(
            advertiseCompact = false, openConfig = mapOf("model" to "default", "thought_level" to "high"), manualConfig = true,
        )
        val (handle, client) = createHandle(backgroundScope, transport)
        handle.use {
            val attaching = async {
                handle.ensureAttached(client, "/repo", "external", mapOf("model" to "saved", "thought_level" to "high"))
            }
            val call = transport.configCalls.receive()
            assertEquals("model", call.params.getValue("configId").jsonPrimitive.content)
            assertEquals("saved", call.params.getValue("value").jsonPrimitive.content)
            transport.replyConfig(call, "model" to "saved", "thought_level" to "high")
            val resumed = assertIs<AcpAttachResult.Resumed>(attaching.await())
            assertEquals("saved", resumed.configOptions.first().currentValue)
            assertEquals(resumed.configOptions, handle.sessionConfig.value?.options)
            assertTrue(transport.configCalls.tryReceive().isFailure)
        }
    }

    @Test
    fun reusedAttachmentReconcilesChangedOverridesWithoutRestartingTheSession() = runTest {
        val transport = HandleCompactTransport(
            advertiseCompact = false,
            openConfig = mapOf("model" to "old", "thought_level" to "low", "mode" to "normal"),
            manualConfig = true,
        )
        val (handle, client) = createHandle(backgroundScope, transport)
        handle.use {
            handle.ensureAttached(client, "/repo", "external", emptyMap())
            val desired = mapOf("mode" to "normal", "model" to "new", "thought_level" to "high")
            val attaching = async { handle.ensureAttached(client, "/repo", "external", desired) }
            val model = transport.configCalls.receive()
            assertEquals("model", model.params.getValue("configId").jsonPrimitive.content)
            assertEquals("new", model.params.getValue("value").jsonPrimitive.content)
            transport.replyConfig(model, "model" to "new", "thought_level" to "low", "mode" to "normal")
            val thought = transport.configCalls.receive()
            assertEquals("thought_level", thought.params.getValue("configId").jsonPrimitive.content)
            assertEquals("high", thought.params.getValue("value").jsonPrimitive.content)
            transport.replyConfig(thought, "model" to "new", "thought_level" to "high", "mode" to "normal")

            val reused = assertIs<AcpAttachResult.Reused>(attaching.await())
            assertEquals("external", reused.externalSessionId)
            assertEquals(desired, reused.configOptions.associate { it.id to it.currentValue })
            assertEquals(reused.configOptions, handle.sessionConfig.value?.options)
            assertEquals(reused, handle.ensureAttached(client, "/repo", "external", desired))
            assertEquals(
                listOf("initialize", "session/resume", "session/set_config_option", "session/set_config_option"),
                transport.calls.map { it.first },
            )
        }
    }

    @Test
    fun supportsNativeCompactReflectsAttachedSessionCommands() = runTest {
        val transport = HandleCompactTransport(advertiseCompact = true)
        val (handle, config) = createHandle(backgroundScope, transport)
        handle.use {
            handle.ensureAttached(config, "/repo", "external", emptyMap())
            assertTrue(handle.supportsNativeCompact)
            val result = handle.compactNative("external")
            assertEquals("end_turn", result.stopReason)
            assertEquals("external", transport.calls.last().second.getValue("sessionId").jsonPrimitive.content)
            assertTrue(handle.isAttached)
        }
    }

    @Test
    fun steerCancelAndExplicitStopRaceSendsOneFencedCancel() = runTest {
        val cancelStarted = CompletableDeferred<Unit>()
        val finishCancel = CompletableDeferred<Unit>()
        val transport = HandleCompactTransport(
            advertiseCompact = false,
            onCancel = {
                cancelStarted.complete(Unit)
                finishCancel.await()
            },
            hangPrompt = true,
        )
        val (handle, config) = createHandle(backgroundScope, transport)
        handle.use {
            handle.ensureAttached(config, "/repo", "external", emptyMap())
            assertFalse(handle.supportsNativeCompact)
            val steers = MutableSharedFlow<Unit>(extraBufferCapacity = 1)
            val prompt = async {
                handle.prompt("external", emptyList(), steers, canPreempt = { true })
            }
            transport.promptSent.await()
            steers.subscriptionCount.first { it > 0 }
            steers.emit(Unit)
            cancelStarted.await()
            prompt.cancel()
            finishCancel.complete(Unit)
            prompt.cancelAndJoin()
            assertEquals(1, transport.cancelCount)
        }
    }

    @Test
    fun disconnectRacingSteerDoesNotWriteCancelOnRetiredTransport() = runTest {
        val transport = HandleCompactTransport(
            advertiseCompact = false,
            hangPrompt = true,
        )
        val (handle, config) = createHandle(backgroundScope, transport)
        handle.use {
            handle.ensureAttached(config, "/repo", "external", emptyMap())
            val steers = MutableSharedFlow<Unit>(extraBufferCapacity = 1)
            val prompt = async {
                runCatching {
                    handle.prompt("external", emptyList(), steers, canPreempt = { true })
                }
            }
            transport.promptSent.await()
            handle.onEnvironmentDisconnected("env", generation = 1L)
            steers.emit(Unit)
            prompt.await()
            assertEquals(0, transport.cancelCount)
            assertFalse(handle.isAttached)
        }
    }

    @Test
    fun preSendDeferralAtBeforePromptAndBeforeSendFinalCheckSendsZeroBytes() = runTest {
        for (deferAtFinalCheck in listOf(false, true)) {
            val transport = HandleCompactTransport(advertiseCompact = false, hangPrompt = true)
            val (handle, config) = createHandle(backgroundScope, transport) { testScheduler.currentTime }
            handle.use {
                handle.ensureAttached(config, "/repo", "external", emptyMap())
                val steers = MutableSharedFlow<Unit>(extraBufferCapacity = 1)
                var sendEntered = false
                val outcome = handle.prompt(
                    externalSessionId = "external",
                    parts = listOf(AcpPromptPart.Text("Must not cross wire")),
                    preemptingControlChanges = steers,
                    beforePrompt = { deferAtFinalCheck },
                    beforeSendFinalCheck = { !deferAtFinalCheck },
                    onSendEntered = { sendEntered = true },
                    canPreempt = { true },
                )
                assertEquals(AcpPromptOutcome.NotSent, outcome)
                assertFalse(sendEntered)
                assertFalse(transport.promptSent.isCompleted)
                assertEquals(0, transport.cancelCount)
                assertTrue(handle.isAttached)
            }
        }
    }

    @Test
    fun fastAndSteadyCancelResendBackoffQuarantinesBeforeSecondCancelAndRespectsBudget() = runTest {
        // Case 1: Fast branch (t0 - tPrompt < 100ms) fires cancels at 0, 100, 600, 1800ms, quarantines before cancel_2,
        // and returns TimedOut at 8000ms.
        run {
            val cancelTimes = mutableListOf<Long>()
            val quarantineTimes = mutableListOf<Long>()
            val transport = HandleCompactTransport(
                advertiseCompact = false,
                hangPrompt = true,
                onCancel = { cancelTimes += testScheduler.currentTime },
            )
            val (handle, config) = createHandle(backgroundScope, transport) { testScheduler.currentTime }
            handle.use {
                handle.ensureAttached(config, "/repo", "external", emptyMap())
                val steers = MutableSharedFlow<Unit>(extraBufferCapacity = 1)
                val prompt = async {
                    handle.prompt(
                        externalSessionId = "external",
                        parts = listOf(AcpPromptPart.Text("fast")),
                        preemptingControlChanges = steers,
                        onQuarantineRequired = { quarantineTimes += testScheduler.currentTime },
                        canPreempt = { true },
                    )
                }
                transport.promptSent.await()
                steers.subscriptionCount.first { it > 0 }
                advanceTimeBy(10L)
                runCurrent()
                steers.emit(Unit)
                runCurrent()
                assertEquals(listOf(10L), cancelTimes)
                assertTrue(quarantineTimes.isEmpty(), "cancel_1 must not quarantine")

                advanceTimeBy(100L)
                runCurrent()
                assertEquals(listOf(110L), quarantineTimes)
                assertEquals(listOf(10L, 110L), cancelTimes)

                advanceTimeBy(500L)
                runCurrent()
                assertEquals(listOf(10L, 110L, 610L), cancelTimes)

                advanceTimeBy(1_200L)
                runCurrent()
                assertEquals(listOf(10L, 110L, 610L, 1_810L), cancelTimes)
                assertEquals(1, quarantineTimes.size)

                advanceTimeBy(6_200L)
                runCurrent()
                val outcome = assertIs<AcpPromptOutcome.TimedOut>(prompt.await())
                assertTrue(outcome.quarantined)
                assertEquals(4, transport.cancelCount)
            }
        }

        // Case 2: Steady branch (t0 - tPrompt >= 100ms) fires cancels at 0, 1200, 3500ms; reply before cancel_2 skips quarantine.
        run {
            val baseTime = testScheduler.currentTime
            val cancelTimes = mutableListOf<Long>()
            var quarantined = false
            val transport = HandleCompactTransport(
                advertiseCompact = false,
                hangPrompt = true,
                onCancel = { cancelTimes += testScheduler.currentTime - baseTime },
            )
            val (handle, config) = createHandle(backgroundScope, transport) { testScheduler.currentTime }
            handle.use {
                handle.ensureAttached(config, "/repo", "external", emptyMap())
                val steers = MutableSharedFlow<Unit>(extraBufferCapacity = 1)
                val prompt = async {
                    handle.prompt(
                        externalSessionId = "external",
                        parts = listOf(AcpPromptPart.Text("steady")),
                        preemptingControlChanges = steers,
                        onQuarantineRequired = { quarantined = true },
                        canPreempt = { true },
                    )
                }
                transport.promptSent.await()
                steers.subscriptionCount.first { it > 0 }
                advanceTimeBy(200L)
                runCurrent()
                steers.emit(Unit)
                runCurrent()
                assertEquals(listOf(200L), cancelTimes)
                advanceTimeBy(500L)
                runCurrent()
                assertEquals(listOf(200L), cancelTimes, "Steady branch waits 1200ms before cancel_2")
                transport.finishPrompt("cancelled")
                val outcome = assertIs<AcpPromptOutcome.Completed>(prompt.await())
                assertFalse(quarantined)
                assertFalse(outcome.dirtyCancelExit)
                assertEquals(1, outcome.cancelWritesEntered)
                assertTrue(handle.isAttached)
            }
        }
    }

    @Test
    fun a34StopCancelSkipsHalfFrameAndLostLeaseAndReplyAdmittedBeatsLateTimer() = runTest {
        // 1) Half-frame prompt write interrupted by Stop sends zero cancel and retires bridge.
        run {
            val writeEntered = CompletableDeferred<Unit>()
            val transport = HandleCompactTransport(
                advertiseCompact = false,
                hangPrompt = true,
                onPrompt = {
                    writeEntered.complete(Unit)
                    awaitCancellation()
                },
            )
            val (handle, config) = createHandle(backgroundScope, transport) { testScheduler.currentTime }
            handle.use {
                handle.ensureAttached(config, "/repo", "external", emptyMap())
                val steers = MutableSharedFlow<Unit>(extraBufferCapacity = 1)
                val prompt = async {
                    handle.prompt("external", listOf(AcpPromptPart.Text("half")), steers, canPreempt = { false })
                }
                writeEntered.await()
                prompt.cancelAndJoin()
                assertEquals(0, transport.cancelCount)
                assertFalse(handle.isAttached)
            }
        }

        // 2) Stop after lease loss (canSendStopCancel == false) sends zero cancel and retires bridge.
        run {
            val transport = HandleCompactTransport(advertiseCompact = false, hangPrompt = true)
            val (handle, config) = createHandle(backgroundScope, transport) { testScheduler.currentTime }
            handle.use {
                handle.ensureAttached(config, "/repo", "external", emptyMap())
                val steers = MutableSharedFlow<Unit>(extraBufferCapacity = 1)
                val prompt = async {
                    handle.prompt(
                        "external",
                        listOf(AcpPromptPart.Text("lost-lease")),
                        steers,
                        canSendStopCancel = { false },
                        canPreempt = { false },
                    )
                }
                transport.promptSent.await()
                prompt.cancelAndJoin()
                assertEquals(0, transport.cancelCount)
                assertFalse(handle.isAttached)
            }
        }

        // 3) ReplyAdmitted winning while quarantine is running skips cancel_2 and preserves reply cleanly.
        run {
            val quarantineEntered = CompletableDeferred<Unit>()
            val releaseQuarantine = CompletableDeferred<Unit>()
            val transport = HandleCompactTransport(advertiseCompact = false, hangPrompt = true)
            val (handle, config) = createHandle(backgroundScope, transport) { testScheduler.currentTime }
            handle.use {
                handle.ensureAttached(config, "/repo", "external", emptyMap())
                val steers = MutableSharedFlow<Unit>(extraBufferCapacity = 1)
                val prompt = async {
                    handle.prompt(
                        externalSessionId = "external",
                        parts = listOf(AcpPromptPart.Text("race")),
                        preemptingControlChanges = steers,
                        onQuarantineRequired = {
                            quarantineEntered.complete(Unit)
                            releaseQuarantine.await()
                        },
                        canPreempt = { true },
                    )
                }
                transport.promptSent.await()
                steers.subscriptionCount.first { it > 0 }
                steers.emit(Unit)
                advanceTimeBy(100L)
                runCurrent()
                quarantineEntered.await()
                transport.finishPrompt("end_turn")
                releaseQuarantine.complete(Unit)
                val outcome = assertIs<AcpPromptOutcome.Completed>(prompt.await())
                assertEquals("end_turn", outcome.result.stopReason)
                assertEquals(1, transport.cancelCount, "Reply won before cancel_2 entered wire")
                assertTrue(outcome.dirtyCancelExit)
                assertTrue(outcome.quarantinedBeforeResend)
            }
        }
    }

    private fun createHandle(
        scope: CoroutineScope,
        transport: HandleCompactTransport,
        monotonicTimeMs: () -> Long = { System.nanoTime() / 1_000_000L },
    ): Pair<AcpBridgeHandle, AcpClientConfig> {
        val provider = object : AcpEnvironmentBridgeProvider {
            override fun listAcpEnvironments(): List<AcpEnvironmentDescriptor> = listOf(
                AcpEnvironmentDescriptor("env", "Test", online = true, generation = 1L),
            )

            override fun resolveEnvironmentByName(name: String): AcpEnvironmentDescriptor? =
                listAcpEnvironments().firstOrNull { it.displayName == name }

            override fun resolveEnvironmentById(environmentId: String): AcpEnvironmentDescriptor? =
                listAcpEnvironments().firstOrNull { it.environmentId == environmentId }

            override suspend fun openTransport(
                environmentId: String,
                command: String,
                args: List<String>,
                agentId: AgentId?,
            ): Pair<Long, AcpTransport> = 1L to transport
        }
        val service = AcpClientConfigService(scope, InMemoryAcpClientConfigStore(), provider)
        val config = AcpClientConfig(
            id = "config",
            name = "Test",
            environmentId = "env",
            command = "test",
            updatedAt = kotlin.time.Clock.System.now(),
        )
        return AcpBridgeHandle(
            scope = scope,
            agentId = null,
            configService = service,
            envProvider = provider,
            injectKodexSystemPrompt = false,
            monotonicTimeMs = monotonicTimeMs,
        ) to config
    }

    @Test
    fun ensureAttachedReusesMatchingLaunchKeyReopensOnLaunchChangeTogglesAgyAndIgnoresLateOldCallbacks() = runTest {
        val opened = mutableListOf<Pair<String, List<String>>>()
        val invocations = mutableListOf<String>()
        val t1 = HandleCompactTransport(
            advertiseCompact = false,
            openConfig = mapOf("mode" to "review", "model" to "m1"),
            closeIncomingOnClose = false,
        )
        val t2 = HandleCompactTransport(
            advertiseCompact = false,
            openConfig = mapOf("mode" to "review", "model" to "m2"),
            optionChoices = mapOf("model" to listOf("m2")),
        )
        val t3 = HandleCompactTransport(
            advertiseCompact = false,
            openConfig = mapOf("mode" to "plan", "model" to "m3"),
        )
        val queue = ArrayDeque(listOf(t1, t2, t3))
        val provider = object : AcpEnvironmentBridgeProvider {
            override fun listAcpEnvironments() = listOf(AcpEnvironmentDescriptor("env", "Test", online = true, generation = 1L))
            override fun resolveEnvironmentByName(name: String) = listAcpEnvironments().firstOrNull { it.displayName == name }
            override fun resolveEnvironmentById(environmentId: String) = listAcpEnvironments().firstOrNull { it.environmentId == environmentId }
            override suspend fun openTransport(environmentId: String, command: String, args: List<String>, agentId: AgentId?) =
                error("Expected invocation-bound launch")
            override suspend fun openTransport(
                environmentId: String,
                command: String,
                args: List<String>,
                agentId: AgentId,
                invocationId: String,
            ): Pair<Long, AcpTransport> {
                opened += command to args
                invocations += invocationId
                return 1L to queue.removeFirst()
            }
        }
        val service = AcpClientConfigService(backgroundScope, InMemoryAcpClientConfigStore(), provider)
        val handle = AcpBridgeHandle(
            scope = backgroundScope,
            agentId = AgentId(7),
            configService = service,
            envProvider = provider,
            injectKodexSystemPrompt = false,
            registryManaged = true,
            expectedGeneration = 1L,
        )
        handle.use {
            val baseA = AcpClientConfig(
                id = "cfg-1",
                name = "Codex",
                environmentId = "env",
                command = "codex",
                args = listOf("--stdio"),
                updatedAt = kotlin.time.Clock.System.now(),
            )
            val first = assertIs<AcpAttachResult.Resumed>(handle.ensureAttached(baseA, "/repo", "external", emptyMap()))
            assertEquals(listOf("mode", "model"), first.configOptions.map { it.id })
            assertEquals(listOf("codex" to listOf("--stdio")), opened)
            assertTrue(handle.hasLiveProcess(invocations[0], "env", 1L))

            // Same K with updated name/defaults reuses existing transport without reopening.
            val sameK = baseA.copy(name = "Codex Renamed", defaults = mapOf("model" to "other"))
            assertIs<AcpAttachResult.Reused>(handle.ensureAttached(sameK, "/repo", "external", emptyMap()))
            assertEquals(1, opened.size)
            assertTrue(t1.isOpen)

            // Switching to agy (new command & args) closes old attachment, opens new process, forces mode=accept-edits, and hides mode.
            val agyB = baseA.copy(command = "/usr/local/bin/agy", args = listOf("acp", "--dangerously-skip-permissions"))
            val second = assertIs<AcpAttachResult.Resumed>(handle.ensureAttached(agyB, "/repo", "external", emptyMap()))
            assertFalse(t1.isOpen)
            assertTrue(t2.isOpen)
            assertEquals(listOf("model"), second.configOptions.map { it.id })
            assertEquals("m2", second.configOptions.single().currentValue)
            assertTrue(
                t2.calls.any { (m, p) ->
                    m == "session/set_config_option" &&
                        p["configId"]?.jsonPrimitive?.content == "mode" &&
                        p["value"]?.jsonPrimitive?.content == "accept-edits"
                },
            )
            assertFalse(handle.hasLiveProcess(invocations[0], "env", 1L))
            assertTrue(handle.hasLiveProcess(invocations[1], "env", 1L))
            assertEquals(
                listOf("codex" to listOf("--stdio"), "/usr/local/bin/agy" to listOf("acp", "--dangerously-skip-permissions")),
                opened,
            )

            // Late config notification & reader end on old transport t1 must not overwrite or clear t2's attachment.
            t1.emitConfigUpdate("external", mapOf("model" to "stale-from-t1"))
            t1.finishIncoming()
            runCurrent()
            assertTrue(handle.isAttached)
            assertEquals("m2", handle.sessionConfig.value?.options?.single()?.currentValue)

            // Switching back from agy -> codex restores mode visibility and does not force accept-edits.
            val codexC = baseA.copy(command = "codex", args = listOf("--stdio", "--v2"))
            val third = assertIs<AcpAttachResult.Resumed>(handle.ensureAttached(codexC, "/repo", "external", emptyMap()))
            assertFalse(t2.isOpen)
            assertTrue(t3.isOpen)
            assertEquals(listOf("mode", "model"), third.configOptions.map { it.id })
            assertFalse(t3.calls.any { it.first == "session/set_config_option" })
        }
    }

    @Test
    fun coldAttachBudgetTimeoutClosesUndeliveredAttemptWithoutPublishingOrRetiringHandle() = runTest {
        val t1 = HandleCompactTransport(
            advertiseCompact = false,
            hangOpen = true,
            closeIncomingOnClose = false,
        )
        val t2 = HandleCompactTransport(
            advertiseCompact = false,
            openConfig = mapOf("mode" to "accept-edits", "model" to "m1"),
            optionChoices = mapOf("model" to listOf("m1")),
        )
        val queue = ArrayDeque(listOf(t1, t2))
        val invocations = mutableListOf<String>()
        val provider = object : AcpEnvironmentBridgeProvider {
            override fun listAcpEnvironments() = listOf(AcpEnvironmentDescriptor("env", "Test", online = true, generation = 1L))
            override fun resolveEnvironmentByName(name: String) = listAcpEnvironments().firstOrNull { it.displayName == name }
            override fun resolveEnvironmentById(environmentId: String) = listAcpEnvironments().firstOrNull { it.environmentId == environmentId }
            override suspend fun openTransport(environmentId: String, command: String, args: List<String>, agentId: AgentId?) =
                error("Expected invocation-bound launch")
            override suspend fun openTransport(
                environmentId: String,
                command: String,
                args: List<String>,
                agentId: AgentId,
                invocationId: String,
            ): Pair<Long, AcpTransport> {
                invocations += invocationId
                return 1L to queue.removeFirst()
            }
        }
        val service = AcpClientConfigService(backgroundScope, InMemoryAcpClientConfigStore(), provider)
        val handle = AcpBridgeHandle(
            scope = backgroundScope,
            agentId = AgentId(9),
            configService = service,
            envProvider = provider,
            injectKodexSystemPrompt = false,
            registryManaged = true,
            expectedGeneration = 1L,
            monotonicTimeMs = { testScheduler.currentTime },
        )
        val agy = AcpClientConfig(
            id = "agy-cfg",
            name = "Agy",
            environmentId = "env",
            command = "agy",
            args = listOf("acp"),
            updatedAt = kotlin.time.Clock.System.now(),
        )
        handle.use {
            val attaching = async {
                val thrown: Throwable = assertFailsWith<Exception> {
                    handle.ensureAttached(
                        clientConfig = agy,
                        cwd = "/repo",
                        expectedExternalSessionId = null,
                        configOverrides = emptyMap(),
                        coldAttachRemaining = 10.seconds,
                        attemptNumber = 1,
                    )
                }
                assertFalse(thrown is RecoverableTurnInterruptionException)
                assertIs<AcpColdAttachTimeoutException>(thrown)
            }
            advanceTimeBy(10.seconds)
            runCurrent()
            val timeout = attaching.await()
            assertTrue("session_new" in timeout.message.orEmpty())
            assertFalse(t1.isOpen)
            assertFalse(handle.isAttached)
            assertNull(handle.sessionConfig.value)
            assertFalse(handle.hasLiveProcess(invocations[0], "env", 1L))

            // Handle is not permanently retired; a subsequent healthy attach succeeds cleanly and
            // late frames/reader end on t1 cannot pollute or close t2.
            val recovered = assertIs<AcpAttachResult.Created>(
                handle.ensureAttached(
                    clientConfig = agy,
                    cwd = "/repo",
                    expectedExternalSessionId = null,
                    configOverrides = emptyMap(),
                    coldAttachRemaining = 45.seconds,
                    attemptNumber = 2,
                ),
            )
            assertEquals("m1", recovered.configOptions.single().currentValue)
            assertTrue(handle.hasLiveProcess(invocations[1], "env", 1L))
            t1.emitConfigUpdate(recovered.externalSessionId, mapOf("model" to "stale"))
            t1.finishIncoming()
            runCurrent()
            assertTrue(handle.isAttached)
            assertEquals("m1", handle.sessionConfig.value?.options?.single()?.currentValue)
        }
    }

    @Test
    fun reusedFastPathNonCancellableWriteIsNotTruncatedByColdAttachBudgetAndEmptiedReusedClosesByIdentity() = runTest {
        val transport = HandleCompactTransport(
            advertiseCompact = false,
            openConfig = mapOf("mode" to "accept-edits", "model" to "m1"),
            optionChoices = mapOf("model" to listOf("m1", "m2")),
            manualConfig = true,
        )
        val provider = object : AcpEnvironmentBridgeProvider {
            override fun listAcpEnvironments() = listOf(AcpEnvironmentDescriptor("env", "Test", online = true, generation = 1L))
            override fun resolveEnvironmentByName(name: String) = listAcpEnvironments().firstOrNull { it.displayName == name }
            override fun resolveEnvironmentById(environmentId: String) = listAcpEnvironments().firstOrNull { it.environmentId == environmentId }
            override suspend fun openTransport(environmentId: String, command: String, args: List<String>, agentId: AgentId?) = 1L to transport
        }
        val service = AcpClientConfigService(backgroundScope, InMemoryAcpClientConfigStore(), provider)
        val agy = AcpClientConfig(
            id = "agy-cfg",
            name = "Agy",
            environmentId = "env",
            command = "agy",
            args = listOf("acp"),
            updatedAt = kotlin.time.Clock.System.now(),
        )
        val handle = AcpBridgeHandle(
            scope = backgroundScope,
            agentId = null,
            configService = service,
            envProvider = provider,
            injectKodexSystemPrompt = false,
            monotonicTimeMs = { testScheduler.currentTime },
        )
        handle.use {
            assertIs<AcpAttachResult.Resumed>(handle.ensureAttached(agy, "/repo", "external", emptyMap()))

            // Even with a tiny 1 ms coldAttachRemaining, Reused fast path runs outside cold-attach timeout.
            val reusing = async {
                handle.ensureAttached(
                    clientConfig = agy,
                    cwd = "/repo",
                    expectedExternalSessionId = "external",
                    configOverrides = mapOf("model" to "m2"),
                    coldAttachRemaining = 1.milliseconds,
                )
            }
            val call = transport.configCalls.receive()
            advanceTimeBy(5.seconds)
            runCurrent()
            assertFalse(reusing.isCompleted)
            transport.replyConfigWithChoices(call, mapOf("mode" to "accept-edits", "model" to "m2"), mapOf("model" to listOf("m1", "m2")))
            val reused = assertIs<AcpAttachResult.Reused>(reusing.await())
            assertEquals("m2", reused.configOptions.single().currentValue)

            // Late empty catalog update on reused attachment causes ensureAttached to close by identity and throw AcpEmptyModelCatalogException.
            transport.emitEmptyConfigUpdate("external")
            runCurrent()
            assertFailsWith<AcpEmptyModelCatalogException> {
                handle.ensureAttached(agy, "/repo", "external", emptyMap())
            }
            assertFalse(transport.isOpen)
            assertFalse(handle.isAttached)
            assertNull(handle.sessionConfig.value)
        }
    }

    @Test
    fun parentCancelAndDisconnectBeatColdAttachTimeout() = runTest {
        // 1) Parent cancellation propagates CancellationException (not AcpColdAttachTimeoutException).
        run {
            val transport = HandleCompactTransport(advertiseCompact = false, hangOpen = true)
            val (handle, base) = createHandle(backgroundScope, transport) { testScheduler.currentTime }
            val agy = base.copy(command = "agy")
            handle.use {
                var caught: Throwable? = null
                val job = launch {
                    try {
                        handle.ensureAttached(agy, "/repo", null, emptyMap(), coldAttachRemaining = 45.seconds)
                    } catch (t: Throwable) {
                        caught = t
                        throw t
                    }
                }
                runCurrent()
                job.cancelAndJoin()
                assertIs<CancellationException>(caught)
                assertFalse(transport.isOpen)
                assertFalse(handle.isAttached)
            }
        }

        // 2) Real environment disconnect during hung attach throws AcpEnvironmentOfflineException (recoverable).
        run {
            val transport = HandleCompactTransport(advertiseCompact = false, hangOpen = true)
            val (handle, base) = createHandle(backgroundScope, transport) { testScheduler.currentTime }
            val agy = base.copy(command = "agy")
            handle.use {
                val attaching = async {
                    assertFailsWith<AcpEnvironmentOfflineException> {
                        handle.ensureAttached(agy, "/repo", null, emptyMap(), coldAttachRemaining = 45.seconds)
                    }
                }
                runCurrent()
                handle.onEnvironmentDisconnected("env", generation = 1L)
                attaching.await()
                assertFalse(transport.isOpen)
                assertFalse(handle.isAttached)
            }
        }
    }

    @Test
    fun sessionNewErrorFollowedByImmediateEofPreservesOnlineRejectionWhileRawEofStillInterrupts() = runTest {
        // 1) session/new returns -32603 and peer immediately EOFs (!isOpen + onReaderEnd clears process)
        // while environment stays online on same generation -> MUST remain AcpSessionNewRejectedException
        // (and collect transport close cleanup exception safely).
        val t1 = HandleCompactTransport(
            advertiseCompact = false,
            onCustomRpc = { method, id ->
                if (method == "session/new") {
                    replyError(id, -32603, AgySessionNewInternalErrorMessage)
                    finishIncomingAndMarkClosed()
                    // Yield so readerJob processes both the error frame and EOF (onReaderEnd clears process)
                    // before rpcCall inspects the result.
                    yield()
                    yield()
                    true
                } else {
                    false
                }
            },
            failClose = { IllegalStateException("cleanup-close-boom") },
        )
        val t2 = HandleCompactTransport(
            advertiseCompact = false,
            openConfig = mapOf("mode" to "accept-edits", "model" to "m1"),
            optionChoices = mapOf("model" to listOf("m1")),
        )
        // 2) Raw EOF without any RPC error frame MUST still produce AcpEnvironmentOfflineException.
        val t3 = HandleCompactTransport(
            advertiseCompact = false,
            onCustomRpc = { method, _ ->
                if (method == "session/new") {
                    finishIncomingAndMarkClosed()
                    true
                } else {
                    false
                }
            },
        )
        // 3) initialize returning "Session not found" (even with immediate EOF) MUST throw
        // AcpInitializeRejectedException rather than ExternalMissing or AcpEnvironmentOfflineException.
        val t4 = HandleCompactTransport(
            advertiseCompact = false,
            onCustomRpc = { method, id ->
                if (method == "initialize") {
                    replyError(id, -32000, "Session not found during init")
                    finishIncomingAndMarkClosed()
                    yield()
                    yield()
                    true
                } else {
                    false
                }
            },
        )
        val queue = ArrayDeque(listOf(t1, t2, t3, t4))
        val provider = object : AcpEnvironmentBridgeProvider {
            override fun listAcpEnvironments() = listOf(AcpEnvironmentDescriptor("env", "Test", online = true, generation = 1L))
            override fun resolveEnvironmentByName(name: String) = listAcpEnvironments().firstOrNull { it.displayName == name }
            override fun resolveEnvironmentById(environmentId: String) = listAcpEnvironments().firstOrNull { it.environmentId == environmentId }
            override suspend fun openTransport(environmentId: String, command: String, args: List<String>, agentId: AgentId?) =
                1L to queue.removeFirst()
        }
        val service = AcpClientConfigService(backgroundScope, InMemoryAcpClientConfigStore(), provider)
        val agy = AcpClientConfig(
            id = "agy-cfg",
            name = "Agy",
            environmentId = "env",
            command = "agy",
            args = listOf("acp"),
            updatedAt = kotlin.time.Clock.System.now(),
        )
        val handle = AcpBridgeHandle(
            scope = backgroundScope,
            agentId = null,
            configService = service,
            envProvider = provider,
            injectKodexSystemPrompt = false,
            expectedGeneration = 1L,
            monotonicTimeMs = { testScheduler.currentTime },
        )
        handle.use {
            val thrown1: Throwable = assertFailsWith<Exception> {
                handle.ensureAttached(agy, "/repo", null, emptyMap(), coldAttachRemaining = 45.seconds)
            }
            assertFalse(thrown1 is AcpEnvironmentOfflineException, "Immediate EOF after -32603 must NOT rewrite to offline")
            val rejected = assertIs<AcpSessionNewRejectedException>(thrown1)
            assertTrue(rejected.retryableAgyInternalError)
            assertEquals("-32603", rejected.rpcCause.code)
            assertFalse(t1.isOpen)
            assertFalse(handle.isAttached)
            assertTrue(
                rejected.suppressedExceptions.any { "cleanup-close-boom" in it.message.orEmpty() },
                rejected.suppressedExceptions.toString(),
            )

            // Handle is not retired and recovers cleanly on next attach.
            val created = assertIs<AcpAttachResult.Created>(
                handle.ensureAttached(agy, "/repo", null, emptyMap(), coldAttachRemaining = 45.seconds),
            )
            assertEquals("m1", created.configOptions.single().currentValue)

            // Raw EOF without error frame still maps to AcpEnvironmentOfflineException.
            handle.closeBridge()
            assertFailsWith<AcpEnvironmentOfflineException> {
                handle.ensureAttached(agy, "/repo", null, emptyMap(), coldAttachRemaining = 45.seconds)
            }

            // initialize error containing "not found" throws AcpInitializeRejectedException (not ExternalMissing).
            val thrownInit: Throwable = assertFailsWith<Exception> {
                handle.ensureAttached(agy, "/repo", "ext-keep", emptyMap(), coldAttachRemaining = 45.seconds)
            }
            assertFalse(thrownInit is AcpEnvironmentOfflineException)
            val initErr = assertIs<AcpInitializeRejectedException>(thrownInit)
            assertEquals("resumeSession", initErr.operation)
            assertTrue("initialize" in initErr.message.orEmpty())
            assertFalse(t4.isOpen)
        }
    }

    @Test
    fun createdReadyRacingColdAttachDeadlinePublishesNothingWhenDeadlineWinsAndDeliversOutsideTimeoutWhenReadyWins() = runTest {
        val tDeadlineWins = HandleCompactTransport(
            advertiseCompact = false,
            openConfig = mapOf("mode" to "accept-edits", "model" to "m1"),
            optionChoices = mapOf("model" to listOf("m1")),
            onCustomRpc = { method, _ ->
                if (method == "session/new") {
                    delay(10.seconds)
                    // Reply only after 10 s virtual time: deadline at 10 s wins or races same tick.
                    delay(1.milliseconds)
                    false
                } else {
                    false
                }
            },
        )
        val tReadyWins = HandleCompactTransport(
            advertiseCompact = false,
            openConfig = mapOf("mode" to "accept-edits", "model" to "m1"),
            optionChoices = mapOf("model" to listOf("m1")),
            onCustomRpc = { method, _ ->
                if (method == "session/new") {
                    delay(9_900.milliseconds)
                    false
                } else {
                    false
                }
            },
        )
        val tSameTick = HandleCompactTransport(
            advertiseCompact = false,
            openConfig = mapOf("mode" to "accept-edits", "model" to "m1"),
            optionChoices = mapOf("model" to listOf("m1")),
            onCustomRpc = { method, _ ->
                if (method == "session/new") {
                    delay(10.seconds)
                    false
                } else {
                    false
                }
            },
        )
        val queue = ArrayDeque(listOf(tDeadlineWins, tSameTick, tReadyWins))
        val invocations = mutableListOf<String>()
        val provider = object : AcpEnvironmentBridgeProvider {
            override fun listAcpEnvironments() = listOf(AcpEnvironmentDescriptor("env", "Test", online = true, generation = 1L))
            override fun resolveEnvironmentByName(name: String) = listAcpEnvironments().firstOrNull { it.displayName == name }
            override fun resolveEnvironmentById(environmentId: String) = listAcpEnvironments().firstOrNull { it.environmentId == environmentId }
            override suspend fun openTransport(environmentId: String, command: String, args: List<String>, agentId: AgentId?) =
                error("Expected invocation-bound launch")
            override suspend fun openTransport(
                environmentId: String,
                command: String,
                args: List<String>,
                agentId: AgentId,
                invocationId: String,
            ): Pair<Long, AcpTransport> {
                invocations += invocationId
                return 1L to queue.removeFirst()
            }
        }
        val store = InMemoryAcpClientConfigStore()
        val service = AcpClientConfigService(backgroundScope, store, provider)
        val agy = service.upsertClientConfig("agy-cfg", "Agy", "env", "agy", listOf("acp"), emptyMap())
        val handle = AcpBridgeHandle(
            scope = backgroundScope,
            agentId = AgentId(11),
            configService = service,
            envProvider = provider,
            injectKodexSystemPrompt = false,
            registryManaged = true,
            expectedGeneration = 1L,
            monotonicTimeMs = { testScheduler.currentTime },
        )
        handle.use {
            val timedOut = async {
                assertFailsWith<AcpColdAttachTimeoutException> {
                    handle.ensureAttached(agy, "/repo", null, emptyMap(), coldAttachRemaining = 10.seconds)
                }
            }
            advanceTimeBy(10.seconds)
            runCurrent()
            timedOut.await()
            assertFalse(tDeadlineWins.isOpen)
            assertFalse(handle.isAttached)
            assertNull(handle.sessionConfig.value)
            assertTrue(store.getClientConfig("agy-cfg")!!.cachedConfigOptions.isEmpty(), "Deadline win must not cacheOptions")
            assertFalse(handle.hasLiveProcess(invocations[0], "env", 1L))

            // Exact same-tick race at 10 s: whichever side wins, state MUST remain atomic (no leaked bridge/cache on timeout).
            val sameTick = async {
                runCatching {
                    handle.ensureAttached(agy, "/repo", null, emptyMap(), coldAttachRemaining = 10.seconds)
                }
            }
            advanceTimeBy(10.seconds)
            runCurrent()
            val sameTickOutcome = sameTick.await()
            if (sameTickOutcome.isFailure) {
                assertIs<AcpColdAttachTimeoutException>(sameTickOutcome.exceptionOrNull())
                assertFalse(tSameTick.isOpen)
                assertFalse(handle.isAttached)
                assertNull(handle.sessionConfig.value)
                assertTrue(store.getClientConfig("agy-cfg")!!.cachedConfigOptions.isEmpty())
                assertFalse(handle.hasLiveProcess(invocations[1], "env", 1L))
            } else {
                val createdSameTick = assertIs<AcpAttachResult.Created>(sameTickOutcome.getOrThrow())
                assertEquals("m1", createdSameTick.configOptions.single().currentValue)
                assertTrue(handle.isAttached)
                handle.closeBridge()
            }

            val delivered = async {
                assertIs<AcpAttachResult.Created>(
                    handle.ensureAttached(agy, "/repo", null, emptyMap(), coldAttachRemaining = 10.seconds),
                )
            }
            advanceTimeBy(10.seconds)
            runCurrent()
            val created = delivered.await()
            assertEquals("m1", created.configOptions.single().currentValue)
            assertTrue(handle.isAttached)
            assertTrue(handle.hasLiveProcess(invocations[2], "env", 1L))
            assertEquals(listOf("model"), store.getClientConfig("agy-cfg")!!.cachedConfigOptions.map { it.id })
        }
    }
}

private class HandleCompactTransport(
    private val advertiseCompact: Boolean,
    private val onPrompt: suspend () -> Unit = {},
    private val onCancel: suspend () -> Unit = {},
    private val hangPrompt: Boolean = false,
    private val hangOpen: Boolean = false,
    private val openConfig: Map<String, String> = emptyMap(),
    private val optionChoices: Map<String, List<String>> = emptyMap(),
    private val manualConfig: Boolean = false,
    private val closeIncomingOnClose: Boolean = true,
    private val onCustomRpc: (suspend HandleCompactTransport.(String, JsonElement) -> Boolean)? = null,
    private val failClose: (() -> Exception)? = null,
) : AcpTransport {
    data class ConfigCall(val id: kotlinx.serialization.json.JsonElement, val params: JsonObject)
    private val incoming = kotlinx.coroutines.channels.Channel<String>(kotlinx.coroutines.channels.Channel.UNLIMITED)
    val calls = mutableListOf<Pair<String, JsonObject>>()
    val configCalls = Channel<ConfigCall>(Channel.UNLIMITED)
    private lateinit var promptId: kotlinx.serialization.json.JsonElement
    val promptSent = CompletableDeferred<Unit>()
    var cancelCount = 0
        private set
    override val bridgeId: String = "handle-compact-test"
    override val incomingLines = incoming.receiveAsFlow()
    override var isOpen: Boolean = true
        private set

    override suspend fun sendLine(jsonRpcLine: String) {
        val request = AcpContractJson.parseToJsonElement(jsonRpcLine).jsonObject
        val method = request.getValue("method").jsonPrimitive.content
        val params = request["params"]?.jsonObject ?: buildJsonObject {}
        calls += method to params
        if (method == "session/cancel") {
            cancelCount++
            onCancel()
            return
        }
        if (method == "session/prompt") {
            promptId = request.getValue("id")
            promptSent.complete(Unit)
            onPrompt()
            if (hangPrompt) return
        }
        val custom = onCustomRpc
        if (custom != null && custom(method, request.getValue("id"))) {
            return
        }
        if ((method == "session/new" || method == "session/resume" || method == "session/load") && hangOpen) {
            return
        }
        if (method == "session/set_config_option" && manualConfig) {
            configCalls.send(ConfigCall(request.getValue("id"), params))
            return
        }
        val result = when (method) {
            "initialize" -> buildJsonObject { put("agentCapabilities", buildJsonObject {}) }
            "session/prompt" -> buildJsonObject { put("stopReason", "end_turn") }
            "session/new", "session/resume", "session/load" -> buildJsonObject {
                put("sessionId", "external")
                put("configOptions", options(openConfig, optionChoices))
                if (advertiseCompact) {
                    incoming.send(buildJsonObject {
                        put("jsonrpc", "2.0")
                        put("method", "session/update")
                        put("params", buildJsonObject {
                            put("sessionId", "external")
                            put("update", AcpContractJson.parseToJsonElement(
                                """{"sessionUpdate":"available_commands_update","availableCommands":[{"name":"compact"}]}""",
                            ))
                        })
                    }.toString())
                }
            }
            else -> buildJsonObject {}
        }
        reply(request.getValue("id"), result)
    }

    suspend fun finishPrompt(reason: String = "end_turn") =
        reply(promptId, buildJsonObject { put("stopReason", reason) })

    suspend fun replyConfig(call: ConfigCall, vararg values: Pair<String, String>) =
        reply(call.id, buildJsonObject { put("configOptions", options(values.toMap(), optionChoices)) })

    suspend fun replyConfigWithChoices(
        call: ConfigCall,
        values: Map<String, String>,
        choices: Map<String, List<String>>,
    ) = reply(call.id, buildJsonObject { put("configOptions", options(values, choices)) })

    private fun options(values: Map<String, String>, choices: Map<String, List<String>> = emptyMap()) =
        kotlinx.serialization.json.JsonArray(values.map { (id, value) ->
            buildJsonObject {
                put("id", id)
                put("currentValue", value)
                choices[id]?.let { list ->
                    put(
                        "options",
                        buildJsonArray {
                            for (choice in list) {
                                add(buildJsonObject { put("value", choice); put("name", choice) })
                            }
                        },
                    )
                }
            }
        })

    private suspend fun reply(id: kotlinx.serialization.json.JsonElement, result: JsonObject) {
        incoming.send(buildJsonObject {
            put("jsonrpc", "2.0")
            put("id", id)
            put("result", result)
        }.toString())
    }

    suspend fun emitConfigUpdate(sessionId: String, values: Map<String, String>) {
        incoming.send(buildJsonObject {
            put("jsonrpc", "2.0")
            put("method", "session/update")
            put("params", buildJsonObject {
                put("sessionId", sessionId)
                put("update", buildJsonObject {
                    put("sessionUpdate", "config_option_update")
                    put("configOptions", options(values, optionChoices))
                })
            })
        }.toString())
    }

    suspend fun emitEmptyConfigUpdate(sessionId: String) {
        incoming.send(buildJsonObject {
            put("jsonrpc", "2.0")
            put("method", "session/update")
            put("params", buildJsonObject {
                put("sessionId", sessionId)
                put("update", buildJsonObject {
                    put("sessionUpdate", "config_option_update")
                    put("configOptions", buildJsonArray {})
                })
            })
        }.toString())
    }

    suspend fun replyError(id: JsonElement, code: Int, message: String) {
        incoming.send(buildJsonObject {
            put("jsonrpc", "2.0")
            put("id", id)
            put("error", buildJsonObject {
                put("code", code)
                put("message", message)
            })
        }.toString())
    }

    fun finishIncoming() {
        incoming.close()
    }

    fun finishIncomingAndMarkClosed() {
        isOpen = false
        incoming.close()
    }

    override fun close() {
        isOpen = false
        if (closeIncomingOnClose) incoming.close()
        failClose?.invoke()?.let { throw it }
    }
}
