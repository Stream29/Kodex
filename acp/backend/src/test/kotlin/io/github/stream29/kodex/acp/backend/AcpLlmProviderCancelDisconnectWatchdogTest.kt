package io.github.stream29.kodex.acp.backend

import io.github.stream29.kodex.agentruntime.contract.RecoverableTurnInterruptionException
import io.github.stream29.kodex.agentstate.contract.RequestFinish
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.AskId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCommit
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AskUserCancellationReason
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AskUserDeliveryMode
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableAcpToolCall
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableAgentMessage
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableAskUserEvent
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableAssistantMessage
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableContinuation
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableContinuationInvalid
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableError
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableScheduleEvent
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableSubagentCompletedEvent
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableTerminalExitedEvent
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.UnstableSnapshot
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.PendingAcpToolCall
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.PendingSpawnTerminalAwait
import io.github.stream29.kodex.agentstorage.contract.RevertClock
import io.github.stream29.kodex.agentstorage.contract.getAskUsersAt
import io.github.stream29.kodex.agentstorage.contract.getUnstableAtOrNull
import io.github.stream29.kodex.agentturn.contract.ExecutionConfigurationIntent
import io.github.stream29.kodex.agentturn.contract.ResumeReason
import io.github.stream29.kodex.agentturn.contract.TurnControl
import io.github.stream29.kodex.openai.AgentMessageInputContent
import io.github.stream29.kodex.openai.MessagePhase
import io.github.stream29.kodex.tool.requestuserinput.RequestUserInputAnswer
import io.github.stream29.kodex.tool.requestuserinput.RequestUserInputResponse
import io.github.stream29.kodex.tool.spawnterminal.EnvironmentTerminalRef
import io.github.stream29.kodex.tool.spawnterminal.SpawnTerminalArguments
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonPrimitive
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant

@OptIn(ExperimentalCoroutinesApi::class)
class AcpLlmProviderCancelDisconnectWatchdogTest {
    @Test
    fun userMessagePreemptsEvenWithUnansweredSynchronousAsk() = runTest {
        assertSteerPreempts(user("Follow-up"), pendingAsk = AskUserDeliveryMode.SynchronousCli)
    }

    @Test
    fun subagentCompletedPreempts() = runTest {
        assertSteerPreempts(StableSubagentCompletedEvent(AgentId(12)))
    }

    @Test
    fun schedulePreempts() = runTest {
        assertSteerPreempts(StableScheduleEvent(9L, "Run nightly check"))
    }

    @Test
    fun legacyTerminalExitPreemptsAndForwardsTheNotice() = runTest {
        assertSteerPreempts(
            StableTerminalExitedEvent(sessionId = 4, name = "build", command = "gradle test", exitCode = 0),
            forwardedText = "[terminal #4 (build) exited with code 0: gradle test]",
        )
    }

    @Test
    fun disconnectedTerminalPreemptsAndForwardsItsOpaqueId() = runTest {
        val terminal = EnvironmentTerminalRef.random()
        assertSteerPreempts(
            StableTerminalExitedEvent(
                terminalId = terminal, name = "build", command = "gradle test",
                status = StableTerminalExitedEvent.Status.Disconnected,
            ),
            forwardedText = "[terminal ${terminal.value} (build) disconnected (exit code unknown): gradle test]",
        )
    }

    @Test
    fun askAnswerPreemptsEvenWithAnotherUnansweredProviderAsk() = runTest {
        assertSteerPreempts(
            StableAskUserEvent(AskId(3), testAskQuestion, RequestUserInputResponse(mapOf("q1" to RequestUserInputAnswer(listOf("yes"))))),
            pendingAsk = AskUserDeliveryMode.SteerTurn,
        )
    }

    @Test
    fun agentMessagePreempts() = runTest {
        assertSteerPreempts(StableAgentMessage("/root", "/root/child", listOf(AgentMessageInputContent.InputText("Peer message"))))
    }

    private suspend fun TestScope.assertSteerPreempts(
        event: AgentCommit.Steerable,
        pendingAsk: AskUserDeliveryMode? = null,
        forwardedText: String? = null,
    ) {
        val host = seededHost("ext-live")
        if (pendingAsk != null) host.createAskUser(testAskQuestion, pendingAsk)
        val wire = ProviderWire()
        withProvider(host, { wire }) { provider ->
            val turn = host.accept(user("Initial prompt"))
            val running = async { request(provider, host, turn) }
            val first = wire.prompts.receive()
            assertEquals("ext-live", first.sid)
            wire.update(first.sid, """{"sessionUpdate":"agent_message_chunk","content":{"type":"text","text":"Partial"}}""")

            // A stale observation alone cannot send the cancel; the live head must validate.
            host.signalSteer()
            runCurrent()
            assertTrue(wire.cancellations.isEmpty())
            host.leading = event
            host.signalSteer()
            runCurrent()
            host.signalSteer()
            runCurrent()
            assertEquals(listOf(first.sid), wire.cancellations)
            wire.complete(first, "cancelled")
            assertEquals(RequestFinish.Continue, running.await())
            assertEquals(event, host.leading)
            assertTrue(host.history().none { it is StableError })
            assertEquals(MessagePhase.Commentary, host.history().filterIsInstance<StableAssistantMessage>().single().phase)
            assertEquals(first.sid, host.externalId())
            if (pendingAsk != null) assertTrue(host.storage.getAskUsersAt(host.storage.latestIndex()).single().isPending)

            host.leading = null
            val followingTurn = host.accept(event)
            val following = async { request(provider, host, followingTurn) }
            val next = wire.prompts.receive()
            assertEquals(first.sid, next.sid)
            val expectedParts = forwardedText?.let { listOf(AcpPromptPart.Text(it)) } ?: formatSteerAsPromptParts(listOf(event))
            assertEquals(expectedParts, next.texts.map { AcpPromptPart.Text(it) })
            wire.answer(next, "Done")
            assertEquals(RequestFinish.Finish, following.await())
            assertEquals(listOf(first.sid), wire.cancellations)
        }
    }

    @Test
    fun reconfigurePreemptsWithoutFinalOutputAndHandsOffToNewSession() = runTest {
        val host = seededHost("ext-live")
        val firstWire = ProviderWire()
        val nextWire = ProviderWire(createdSessionId = "ext-reconfigured")
        val wires = ArrayDeque(listOf(firstWire, nextWire))
        withProvider(host, wires::removeFirst) { provider ->
            val running = async { request(provider, host, host.accept(user("Build the project"))) }
            val prompt = firstWire.prompts.receive()
            firstWire.update(prompt.sid, """{"sessionUpdate":"agent_message_chunk","content":{"type":"text","text":"Starting the build"}}""")
            val reconfigure = TurnControl.ReconfigureExecution(
                "change-directory", RevertClock(host.currentFrontier().revertClock.value + 1),
                ExecutionConfigurationIntent.Patch.WorkingDirectory("/next"),
            )
            host.leadingReconfigure = reconfigure
            host.signalControl()
            runCurrent()
            assertTrue(firstWire.cancellations.isEmpty())
            val valid = reconfigure.copy(targetEpoch = host.currentFrontier().revertClock)
            host.leadingReconfigure = valid
            host.signalControl()
            runCurrent()
            assertTrue(host.hasValidPreemptingControl())
            assertEquals(listOf(prompt.sid), firstWire.cancellations)
            firstWire.complete(prompt, "cancelled")
            assertEquals(RequestFinish.Continue, running.await())
            assertEquals(valid, host.leadingReconfigure)
            assertEquals(MessagePhase.Commentary, host.history().filterIsInstance<StableAssistantMessage>().single().phase)
            assertTrue(host.history().none { it is StableError })

            // Simulate the runtime applying the queued change after the prompt yields.
            host.leadingReconfigure = null
            val settings = host.settings()
            host.storage.commit(listOf(settings.copy(cwd = settings.cwd.copy(path = "/next")), StableContinuationInvalid("switch_llm")))
            closeAgent(AgentId(1))
            val resumed = async { request(provider, host, host.accept().copy(resumeReason = ResumeReason.ExecutionReconfigured)) }
            val next = nextWire.prompts.receive()
            assertEquals("ext-reconfigured", next.sid)
            assertEquals(JsonPrimitive("/next"), nextWire.newSessionParams.single()["cwd"])
            assertContains(
                next.texts,
                "The execution configuration was updated mid-turn (for example, the working directory, runner, " +
                    "or ACP options). Continue the task under the new configuration in the conversation's language.",
            )
            assertFalse(next.texts.any { "Connection was briefly interrupted" in it })
            nextWire.answer(next, "Build complete")
            assertEquals(RequestFinish.Finish, resumed.await())
        }
    }

    @Test
    fun clearingPendingWithoutAwaitsLeavesSpawnedTerminalPending() = runTest {
        val host = seededHost("ext-live")
        host.accept()
        val started = Instant.parse("2026-12-11T12:00:00Z")
        val awaiting = PendingSpawnTerminalAwait(
            callId = "spawn", arguments = SpawnTerminalArguments("gradle test", "build", timeout = 30),
            terminalId = EnvironmentTerminalRef.random(), startedAt = started, timeoutAt = started + 30.seconds,
        )
        host.storage.commit(listOf(UnstableSnapshot(listOf(awaiting, PendingAcpToolCall("remote", "Read")))))
        withProvider(host, { error("Clearing persisted state must not attach") }) { provider ->
            val cleared = provider.clearPending(host, "Recovering", includeAwaits = false) {}
            assertEquals(listOf(awaiting), host.storage.getUnstableAtOrNull(cleared))
            assertEquals("failed", host.history().filterIsInstance<StableAcpToolCall>().single().status)
        }
    }

    @Test
    fun offlineCheckLeavesInputForTheRuntimeToConsumeAfterReconnect() = runTest {
        val host = seededHost("ext-offline")
        host.accept()
        val queued = user("Queued while offline")
        host.leading = queued
        withProvider(host, { error("Should not open a transport while offline") }, online = { false }) { provider ->
            val before = host.storage.latestIndex()
            assertFailsWith<AcpEnvironmentOfflineException> { provider.beforeConsumeSteer(host, host.settings()) }
            assertEquals(queued, host.leading)
            assertEquals(before, host.storage.latestIndex())
            assertTrue(host.history().none { it is StableError })
        }
    }

    @Test
    fun disconnectLeavesNoTerminalRecordAndResumeUsesContinuationNotOriginalInput() = runTest {
        val host = TestHost(acpSettings())
        val firstWire = ProviderWire(createdSessionId = "ext-live")
        val resumedWire = ProviderWire()
        val wires = ArrayDeque(listOf(firstWire, resumedWire))
        withProvider(host, wires::removeFirst) { provider ->
            val firstTurn = host.accept(user("Run the build"))
            val failure = async {
                assertFailsWith<RecoverableTurnInterruptionException> { request(provider, host, firstTurn) }
            }
            val first = firstWire.prompts.receive()
            firstWire.update(first.sid, """{"sessionUpdate":"tool_call","toolCallId":"build","title":"Build","status":"in_progress"}""")
            firstWire.update(first.sid, """{"sessionUpdate":"tool_call","toolCallId":"read","title":"Read","status":"in_progress"}""")
            firstWire.update(first.sid, """{"sessionUpdate":"agent_message_chunk","content":{"type":"text","text":"Build started"}}""")
            runCurrent()
            onEnvironmentDisconnected("env-1", 0L)
            assertTrue(firstWire.isOpen)
            firstWire.exit(CancellationException("ACP process exited with code 17\nstderr tail:\nbuild subprocess crashed"))
            val interruption = failure.await()
            assertTrue(interruption.message.orEmpty().contains("exited with code 17"))
            assertTrue(interruption.cause?.cause?.message.orEmpty().contains("build subprocess crashed"))
            assertEquals("ext-live", host.externalId())
            assertTrue(host.history().none { it is StableError })
            val failedTools = host.history().filterIsInstance<StableAcpToolCall>()
            assertEquals(listOf("failed", "failed"), failedTools.map { it.status })
            assertTrue(failedTools.all { "build subprocess crashed" in it.summary.orEmpty() })
            assertTrue(host.storage.getUnstableAtOrNull(host.storage.latestIndex()).orEmpty().isEmpty())

            val resumed = async { request(provider, host, host.accept().copy(resumeReason = ResumeReason.RecoveryAfterDisconnect)) }
            val next = resumedWire.prompts.receive()
            assertEquals(first.sid, next.sid)
            assertEquals(
                listOf("Connection was briefly interrupted; continue your previous task in the conversation's language."),
                next.texts,
            )
            resumedWire.answer(next, "Resumed")
            assertEquals(RequestFinish.Finish, resumed.await())
        }
    }

    @Test
    fun stopDuringAttachmentDoesNotSendPrompt() = runTest {
        val host = TestHost(acpSettings())
        val wire = ProviderWire(beforeNew = { host.active = false })
        withProvider(host, { wire }) { provider ->
            assertFailsWith<CancellationException> { request(provider, host, host.accept(user("Do not transmit"))) }
            assertTrue(wire.prompts.tryReceive().isFailure)
            assertNull(host.externalId())
        }
    }

    @Test
    fun stopWhileNativeAskIsPendingCancelsAndPublishesBeforeWorkerExits() = runTest {
        val host = seededHost("ext-live")
        val wire = ProviderWire()
        withProvider(host, { wire }) { provider ->
            val running = launch { request(provider, host, host.accept(user("Long task"))) }
            val prompt = wire.prompts.receive()
            wire.emitNativeAsk(prompt.sid)
            runCurrent()
            val pending = host.storage.getAskUsersAt(host.storage.latestIndex()).single()
            assertTrue(pending.isPending)
            assertEquals(AskUserDeliveryMode.SteerTurn, pending.deliveryMode)

            host.active = false
            running.cancelAndJoin()

            val head = host.storage.currentHead()
            val ask = host.storage.getAskUsersAt(head.headIndex).single()
            assertEquals(pending.askId, ask.askId)
            assertFalse(ask.isPending)
            assertEquals(AskUserCancellationReason.WaiterDisconnected, ask.cancelled?.reason)
            assertEquals(listOf(head), host.publishedAskCleanupHeads)
            assertEquals(listOf(prompt.sid), wire.cancellations)
        }
    }

    @Test
    fun retiringActiveBridgeCancelsAndPublishesPendingNativeAsk() = runTest {
        assertRetiringBridgeSettlesAsk { closeAgent(AgentId(1)) }
    }

    @Test
    fun disconnectingActiveBridgeCancelsAndPublishesPendingNativeAsk() = runTest {
        assertRetiringBridgeSettlesAsk { onEnvironmentDisconnected("env-1", 1L) }
    }

    private suspend fun TestScope.assertRetiringBridgeSettlesAsk(retire: suspend DefaultAcpBridgeRegistry.() -> Unit) {
        val host = seededHost("ext-live")
        val wire = ProviderWire()
        withProvider(host, { wire }) { provider ->
            val running = async {
                assertFailsWith<RecoverableTurnInterruptionException> { request(provider, host, host.accept(user("Long task"))) }
            }
            val prompt = wire.prompts.receive()
            wire.emitNativeAsk(prompt.sid)
            runCurrent()
            val pending = host.storage.getAskUsersAt(host.storage.latestIndex()).single()
            assertTrue(pending.isPending)

            retire()
            running.await()

            val head = host.storage.currentHead()
            val ask = host.storage.getAskUsersAt(head.headIndex).single()
            assertEquals(pending.askId, ask.askId)
            assertFalse(ask.isPending)
            assertEquals(AskUserCancellationReason.WaiterDisconnected, ask.cancelled?.reason)
            assertEquals(listOf(head), host.publishedAskCleanupHeads)
        }
    }

    @Test
    fun staleBridgeRetirementCannotCancelReplacementTurnAsks() = runTest {
        val host = seededHost("ext-live")
        val wire = ProviderWire()
        withProvider(host, { wire }) { provider ->
            val running = async {
                assertFailsWith<RecoverableTurnInterruptionException> { request(provider, host, host.accept(user("Long task"))) }
            }
            wire.prompts.receive()
            host.storage.beginTurn()
            val replacementAsk = host.storage.createAskUser(testAskQuestion)
            val head = host.storage.currentHead()

            closeAgent(AgentId(1))
            running.await()

            assertEquals(head, host.storage.currentHead())
            assertEquals(listOf(replacementAsk), host.storage.getAskUsersAt(head.headIndex))
            assertTrue(host.publishedAskCleanupHeads.isEmpty())
        }
    }

    private suspend fun ProviderWire.emitNativeAsk(sessionId: String) = update(
        sessionId,
        """{"sessionUpdate":"tool_call","toolCallId":"ask","name":"ask_question","status":"pending","args":{"questions":[{"id":"q1","question":"Ship now?"}]}}""",
    )

    @Test
    fun cancelledLocalTurnFlushesPartialOutputButLeavesTerminationToRuntime() = runTest {
        val host = seededHost("ext-live")
        val wire = ProviderWire()
        withProvider(host, { wire }) { provider ->
            val running = launch { request(provider, host, host.accept(user("Long task"))) }
            val prompt = wire.prompts.receive()
            wire.update(prompt.sid, """{"sessionUpdate":"agent_message_chunk","content":{"type":"text","text":"Partial output"}}""")
            runCurrent()
            running.cancelAndJoin()
            assertEquals(listOf(prompt.sid), wire.cancellations)
            assertEquals(MessagePhase.Commentary, host.history().filterIsInstance<StableAssistantMessage>().single().phase)
            assertEquals(prompt.sid, host.externalId())
            assertTrue(host.history().none { it is StableError })
            assertTrue(host.publishedAskCleanupHeads.isEmpty())
        }
    }

    @Test
    fun stalledSteerCancelSplitsOnlineContinueVsTimeoutAndOfflineWatchdog() = runTest {
        // F2 Case 1: Online cancel write timeout with valid preempting control remaining -> durable quarantine + retire + Continue.
        run {
            val host = seededHost("ext-live")
            val wire = ProviderWire(onCancel = { awaitCancellation() })
            withProvider(host, { wire }, online = { true }) { provider ->
                val running = async { request(provider, host, host.accept(user("Active"))) }
                wire.prompts.receive()
                host.leading = user("Preempt")
                host.signalSteer()
                assertEquals(RequestFinish.Continue, running.await())
                assertEquals(listOf("ext-live"), wire.cancellations)
                assertFalse(wire.isOpen)
                assertNull(host.externalId())
                assertEquals(
                    listOf(StableContinuationInvalid("cancel_unfenced")),
                    host.history().filterIsInstance<StableContinuationInvalid>(),
                )
                assertTrue(host.history().none { it is StableError })
            }
        }

        // F2 Case 2: Online 8s cancel budget exhaustion with no remaining preempting control -> AcpCancelTimeoutException (not recoverable).
        run {
            val host = seededHost("ext-live")
            val wire = ProviderWire()
            withProvider(host, { wire }, online = { true }) { provider ->
                val running = async {
                    assertFailsWith<AcpCancelTimeoutException> {
                        request(provider, host, host.accept(user("Hung peer")))
                    }
                }
                wire.prompts.receive()
                host.leading = user("Preempt")
                host.signalSteer()
                runCurrent()
                // Clear leading control before budget ends (simulating stale/revoked wakeup).
                host.leading = null
                advanceTimeBy(8_500L)
                runCurrent()
                running.await()
                assertFalse(wire.isOpen)
                assertNull(host.externalId())
                assertEquals(
                    listOf(StableContinuationInvalid("cancel_unfenced")),
                    host.history().filterIsInstance<StableContinuationInvalid>(),
                )
            }
        }

        // F2 Case 3: Environment actually went offline during stalled cancel -> RecoverableTurnInterruptionException for Watchdog.
        run {
            var isOnline = true
            val host = seededHost("ext-live")
            val wire = ProviderWire(onCancel = {
                isOnline = false
                awaitCancellation()
            })
            withProvider(host, { wire }, online = { isOnline }) { provider ->
                val running = async {
                    assertFailsWith<RecoverableTurnInterruptionException> {
                        request(provider, host, host.accept(user("Offline during cancel")))
                    }
                }
                wire.prompts.receive()
                host.leading = user("Preempt")
                host.signalSteer()
                running.await()
                assertFalse(wire.isOpen)
                assertTrue(host.history().none { it is StableError })
            }
        }
    }

    @Test
    fun dirtyExitAfterCancelQuarantinesAndRetiresPlannedWithoutCancellingNativeSteerAsk() = runTest {
        val host = seededHost("ext-live")
        val firstWire = ProviderWire()
        val freshWire = ProviderWire(createdSessionId = "ext-isolated-next")
        val wires = ArrayDeque(listOf(firstWire, freshWire))
        withProvider(host, wires::removeFirst) { provider ->
            val running = async { request(provider, host, host.accept(user("Start task"))) }
            val prompt = firstWire.prompts.receive()
            firstWire.emitNativeAsk(prompt.sid)
            runCurrent()
            val pendingAsk = host.storage.getAskUsersAt(host.storage.latestIndex()).single()
            assertTrue(pendingAsk.isPending)

            // Preempt sends cancel_1, but peer races and replies natural end_turn (dirty exit).
            host.leading = user("Late steer")
            host.signalSteer()
            runCurrent()
            assertEquals(listOf("ext-live"), firstWire.cancellations)
            firstWire.answer(prompt, "Completed anyway")
            assertEquals(RequestFinish.Finish, running.await())

            // Dirty exit durably quarantines ext-live and retires old bridge via planned retirement,
            // preserving the pending SteerTurn ask for handoff!
            assertFalse(firstWire.isOpen)
            assertNull(host.externalId())
            assertEquals(
                listOf(StableContinuationInvalid("cancel_unfenced")),
                host.history().filterIsInstance<StableContinuationInvalid>(),
            )
            assertTrue(host.storage.getAskUsersAt(host.storage.latestIndex()).single().isPending)
            assertTrue(host.publishedAskCleanupHeads.isEmpty())

            // Next prompt cold-starts on an isolated fresh session so delayed cancel on ext-live cannot hit it.
            host.leading = null
            val nextRun = async { request(provider, host, host.accept(user("Next isolated task"))) }
            val nextPrompt = freshWire.prompts.receive()
            assertEquals("ext-isolated-next", nextPrompt.sid)
            freshWire.answer(nextPrompt, "Safe on fresh session")
            assertEquals(RequestFinish.Finish, nextRun.await())
        }
    }

    @Test
    fun quarantineFailureBeforeSecondCancelAbortsResendRetiresBridgeAndPropagatesError() = runTest {
        val host = seededHost("ext-live")
        host.failInvalidate = IllegalStateException("PG quarantine transient failure")
        val wire = ProviderWire()
        withProvider(host, { wire }) { provider ->
            val running = async {
                assertFailsWith<IllegalStateException> {
                    request(provider, host, host.accept(user("Active task")))
                }
            }
            wire.prompts.receive()
            host.leading = user("Preempt")
            host.signalSteer()
            runCurrent()
            assertEquals(listOf("ext-live"), wire.cancellations)
            advanceTimeBy(150L)
            runCurrent()
            val failure = running.await()
            assertContains(failure.message.orEmpty(), "PG quarantine transient failure")
            assertEquals(listOf("ext-live"), wire.cancellations, "Must not send cancel_2 when quarantine fails")
            assertFalse(wire.isOpen)
        }
    }

    @Test
    fun preSendDeferralOnCreatedSessionClosesAttemptWithZeroPromptAndZeroRollback() = runTest {
        val host = TestHost(acpSettings())
        val wire = ProviderWire(
            createdSessionId = "ext-deferred",
            beforeNew = { host.leading = user("Arrived during session/new") },
        )
        withProvider(host, { wire }) { provider ->
            assertEquals(RequestFinish.Deferred, request(provider, host, host.accept(user("Initial"))))
            assertTrue(wire.prompts.tryReceive().isFailure, "Deferred pre-send must send zero prompt bytes")
            assertFalse(wire.isOpen, "Unattempted Created attachment must be closed on deferral")
            assertNull(host.externalId())
            assertTrue(host.history().filterIsInstance<StableContinuationInvalid>().isEmpty())
        }
    }

    @Test
    fun rpcErrorWithHealthyTransportIsRecordedAsFailure() = runTest {
        val host = seededHost("ext-live")
        val wire = ProviderWire(onPrompt = {
            fail(it.id, "Invalid prompt arguments", JsonPrimitive("Unexpected content type"))
        })
        withProvider(host, { wire }) { provider ->
            val failure = assertFailsWith<AcpRpcException> { request(provider, host, host.accept(user("Error case"))) }
            assertEquals(JsonPrimitive("Unexpected content type"), failure.data)
            assertTrue("Invalid prompt arguments" in failure.message.orEmpty())
            assertTrue(host.history().none { it is StableError })
        }
    }

    @Test
    fun idleExpiryDoesNotCloseAnActivePromptAndLateDisconnectDoesNotRetireReplacement() = runTest {
        val host = seededHost("ext-live")
        val first = ProviderWire()
        val replacement = ProviderWire(onPrompt = { answer(it, "resumed") })
        val wires = ArrayDeque(listOf(first, replacement))
        var generation = 1L
        withProvider(host, wires::removeFirst, generation = { generation }, idleTtl = 1.seconds) { provider ->
            val running = async { request(provider, host, host.accept(user("Long prompt"))) }
            val prompt = first.prompts.receive()
            val invocation = assertNotNull(first.invocationId)
            assertTrue(hasLiveBridge(AgentId(1), invocation, "env-1", 1L))
            assertFalse(hasLiveBridge(AgentId(1), "wrong", "env-1", 1L))
            assertFalse(hasLiveBridge(AgentId(2), invocation, "env-1", 1L))
            assertFalse(hasLiveBridge(AgentId(1), invocation, "other", 1L))
            assertFalse(hasLiveBridge(AgentId(1), invocation, "env-1", 2L))
            advanceTimeBy(3.seconds)
            assertTrue(first.isOpen)
            first.answer(prompt, "Done")
            assertEquals(RequestFinish.Finish, running.await())
            advanceTimeBy(1.seconds)
            runCurrent()
            assertFalse(first.isOpen)
            assertFalse(hasLiveBridge(AgentId(1), invocation, "env-1", 1L))
            assertEquals("ext-live", host.externalId())

            generation = 2L
            assertEquals(RequestFinish.Finish, request(AcpLlmProvider(AgentId(1), this), host, host.accept(user("Return"))))
            assertEquals("ext-live", replacement.prompts.receive().sid)
            val nextInvocation = assertNotNull(replacement.invocationId)
            assertTrue(nextInvocation != invocation)
            assertTrue(hasLiveBridge(AgentId(1), nextInvocation, "env-1", 2L))
            onEnvironmentDisconnected("env-1", 1L)
            assertTrue(replacement.isOpen)
            onEnvironmentDisconnected("env-1", 2L)
            assertFalse(replacement.isOpen)
            assertFalse(hasLiveBridge(AgentId(1), nextInvocation, "env-1", 2L))
        }
    }

    @Test
    fun preemptionStopLeaseLossAndGenerationChangeAtRecoveryPointsAbortCleanlyWithoutOrphanBridgeOrAskCleanup() = runTest {
        // 1) Preemption inserted between Attempt 1 (empty catalog) and Attempt 2 (reopen) -> Deferred,
        // zero 2nd open, zero prompt, zero cancel, zero PG pre-commit, preserves pending Ask.
        run {
            val host = TestHost(acpSettings())
            val pendingAsk = host.createAskUser(testAskQuestion, AskUserDeliveryMode.SteerTurn)
            val w1 = ProviderWire(
                openConfigOptionsJson = """{"configOptions":[]}""",
                onOpenSession = { _, _, _, _ ->
                    host.leading = user("Arrived during empty-catalog open")
                    false
                },
            )
            var opens = 0
            withProvider(host, { opens++; w1 }, command = "agy") { provider ->
                val turn = host.accept(user("Initial"))
                assertEquals(RequestFinish.Deferred, request(provider, host, turn))
                assertEquals(1, opens, "Preemption between attempts must prevent reopen")
                assertFalse(w1.isOpen)
                assertTrue(w1.prompts.tryReceive().isFailure)
                assertTrue(w1.cancellations.isEmpty())
                assertNull(host.externalId())
                assertTrue(host.history().none { it is StableContinuation || it is StableContinuationInvalid })
                assertTrue(host.publishedAskCleanupHeads.isEmpty())
                assertTrue(host.storage.getAskUsersAt(host.storage.latestIndex()).single { it.askId == pendingAsk.askId }.isPending)
            }
        }

        // 2) Preemption inserted after Attempt 2 (healthy attach) completes -> closes unattempted Created, Deferred, zero prompt/pre-commit.
        run {
            val host = TestHost(acpSettings())
            val w1 = ProviderWire(openConfigOptionsJson = """{"configOptions":[]}""")
            val w2 = ProviderWire(
                createdSessionId = "ext-deferred-after-retry",
                openConfigOptionsJson = HealthyAgyConfigOptionsJson,
                onOpenSession = { _, _, _, _ ->
                    host.leading = user("Arrived during healthy retry open")
                    false
                },
            )
            val wires = ArrayDeque(listOf(w1, w2))
            withProvider(host, wires::removeFirst, command = "agy") { provider ->
                assertEquals(RequestFinish.Deferred, request(provider, host, host.accept(user("Initial"))))
                assertFalse(w1.isOpen)
                assertFalse(w2.isOpen, "Unattempted Created attachment must be closed on post-attach deferral")
                assertTrue(w2.prompts.tryReceive().isFailure)
                assertTrue(w2.cancellations.isEmpty())
                assertNull(host.externalId())
                assertTrue(host.history().none { it is StableContinuation || it is StableContinuationInvalid })
            }
        }

        // 3) Steer G: Preemption inserted AFTER PG pre-commit in beforeSendFinalCheck -> rolls back Created, closes Created, Deferred.
        run {
            val host = TestHost(acpSettings())
            val w1 = ProviderWire(openConfigOptionsJson = """{"configOptions":[]}""")
            val w2 = ProviderWire(createdSessionId = "ext-rollback-g", openConfigOptionsJson = HealthyAgyConfigOptionsJson)
            val wires = ArrayDeque(listOf(w1, w2))
            var preempted = false
            host.afterAppend = { commits, _ ->
                if (!preempted && commits.any { it is StableContinuation }) {
                    preempted = true
                    host.leading = user("Preempt after pre-commit")
                }
            }
            withProvider(host, wires::removeFirst, command = "agy") { provider ->
                assertEquals(RequestFinish.Deferred, request(provider, host, host.accept(user("Initial"))))
                assertFalse(w1.isOpen)
                assertFalse(w2.isOpen)
                assertTrue(w2.prompts.tryReceive().isFailure)
                assertNull(host.externalId())
                assertEquals(
                    listOf(StableContinuationInvalid("prompt_not_attempted")),
                    host.history().filterIsInstance<StableContinuationInvalid>(),
                )
            }
        }

        // 4) Steer D6-升级: Legacy null-watermark cursor + S1 -> empty catalog + preempted before Attempt 2 ->
        // ZERO legacy_watermark_unknown written, Deferred preserves b so next turn delivers [S1, S2] once.
        run {
            val host = TestHost(acpSettings())
            host.accept(user("Legacy v8 prior"))
            host.seedContinuation("ext-v8", lastDispatchedCommitIndex = null)
            val w1 = ProviderWire(
                openConfigOptionsJson = """{"configOptions":[]}""",
                onOpenSession = { _, _, _, _ ->
                    host.leading = user("S2 arrived mid-attach")
                    false
                },
            )
            val w2 = ProviderWire(
                createdSessionId = "ext-v9-upgraded",
                openConfigOptionsJson = HealthyAgyConfigOptionsJson,
                onPrompt = { answer(it, "Upgraded cleanly") },
            )
            val wires = ArrayDeque(listOf(w1, w2))
            withProvider(host, wires::removeFirst, command = "agy") { provider ->
                val turn1 = host.accept(user("S1"))
                assertEquals(RequestFinish.Deferred, request(provider, host, turn1))
                assertTrue(host.history().filterIsInstance<StableContinuationInvalid>().isEmpty())
                // Same lease consumes S2 (preserving original b from turn1) and sends [S1, S2] together.
                host.leading = null
                host.storage.commit(listOf(user("S2")))
                assertEquals(RequestFinish.Finish, request(provider, host, turn1))
                val prompt = w2.prompts.receive()
                assertEquals("ext-v9-upgraded", prompt.sid)
                assertTrue(prompt.texts.any { "S1" in it } && prompt.texts.any { "S2" in it }, prompt.texts.toString())
                assertEquals(
                    listOf(StableContinuationInvalid("legacy_watermark_unknown")),
                    host.history().filterIsInstance<StableContinuationInvalid>(),
                )
            }
        }

        // 5) Lease loss (turnClock advance) between attempts aborts without reopening.
        run {
            val host = TestHost(acpSettings())
            val w1 = ProviderWire(
                openConfigOptionsJson = """{"configOptions":[]}""",
                onOpenSession = { _, _, _, _ ->
                    host.storage.beginTurn()
                    false
                },
            )
            var opens = 0
            withProvider(host, { opens++; w1 }, command = "agy") { provider ->
                assertFailsWith<Exception> { request(provider, host, host.accept(user("Lost lease"))) }
                assertEquals(1, opens)
                assertFalse(w1.isOpen)
                assertTrue(w1.prompts.tryReceive().isFailure)
            }
        }

        // 6) Stop during Attempt 1 empty-catalog open propagates CancellationException (does NOT retry or classify as empty catalog).
        run {
            val host = TestHost(acpSettings())
            val w1 = ProviderWire(
                openConfigOptionsJson = """{"configOptions":[]}""",
                onOpenSession = { _, _, _, _ ->
                    host.active = false
                    false
                },
            )
            var opens = 0
            withProvider(host, { opens++; w1 }, command = "agy") { provider ->
                assertFailsWith<CancellationException> { request(provider, host, host.accept(user("Stopped"))) }
                assertEquals(1, opens)
                assertFalse(w1.isOpen)
                assertTrue(w1.prompts.tryReceive().isFailure)
            }
        }

        // 7) Generation change during Attempt 1 open takes precedence over empty catalog (throws recoverable, zero 2nd open).
        run {
            val host = TestHost(acpSettings())
            var generation = 1L
            val openEntered = CompletableDeferred<Unit>()
            val releaseOpen = CompletableDeferred<Unit>()
            val w1 = ProviderWire(
                openConfigOptionsJson = """{"configOptions":[]}""",
                onOpenSession = { _, _, _, _ ->
                    openEntered.complete(Unit)
                    releaseOpen.await()
                    false
                },
            )
            var opens = 0
            withProvider(host, { opens++; w1 }, command = "agy", generation = { generation }) { provider ->
                val running = async {
                    assertFailsWith<RecoverableTurnInterruptionException> {
                        request(provider, host, host.accept(user("Gen changed")))
                    }
                }
                openEntered.await()
                onEnvironmentDisconnected("env-1", 1L)
                generation = 2L
                releaseOpen.complete(Unit)
                running.await()
                assertEquals(1, opens)
                assertFalse(w1.isOpen)
            }
        }

        // 8) Active empty-catalog retry & exhaustion NEVER cancel pending Ask, and late old reader frames cannot affect replacement.
        run {
            val host = seededHost("ext-keep")
            val pendingAsk = host.createAskUser(testAskQuestion, AskUserDeliveryMode.SteerTurn)
            val w1 = ProviderWire(
                openConfigOptionsJson = """{"configOptions":[]}""",
                closeIncomingOnClose = false,
            )
            val w2 = ProviderWire(
                openConfigOptionsJson = HealthyAgyConfigOptionsJson,
            )
            val wires = ArrayDeque(listOf(w1, w2))
            withProvider(host, wires::removeFirst, command = "agy") { provider ->
                val running = async { request(provider, host, host.accept(user("Recover without ask cleanup"))) }
                val prompt = w2.prompts.receive()
                // Late frame and reader end from dead w1 must not corrupt or close w2.
                w1.update("ext-keep", """{"sessionUpdate":"config_option_update","configOptions":[]}""")
                w1.finishIncoming()
                runCurrent()
                assertTrue(w2.isOpen)
                w2.answer(prompt, "Done cleanly")
                assertEquals(RequestFinish.Finish, running.await())
                assertTrue(host.publishedAskCleanupHeads.isEmpty())
                assertTrue(host.storage.getAskUsersAt(host.storage.latestIndex()).single { it.askId == pendingAsk.askId }.isPending)
            }
        }
    }
}
