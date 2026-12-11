package io.github.stream29.kodex.acp.backend

import io.github.stream29.kodex.agentruntime.contract.RecoverableTurnInterruptionException
import io.github.stream29.kodex.agentstate.contract.RequestFinish
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.AskId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCommit
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AskUserDeliveryMode
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableAcpToolCall
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableAgentMessage
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableAskUserEvent
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableAssistantMessage
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableError
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableScheduleEvent
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableSubagentCompletedEvent
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableTerminalExitedEvent
import io.github.stream29.kodex.agentstorage.contract.getAskUsersAt
import io.github.stream29.kodex.agentstorage.contract.getUnstableAtOrNull
import io.github.stream29.kodex.openai.AgentMessageInputContent
import io.github.stream29.kodex.openai.MessagePhase
import io.github.stream29.kodex.tool.requestuserinput.RequestUserInputAnswer
import io.github.stream29.kodex.tool.requestuserinput.RequestUserInputResponse
import kotlinx.coroutines.CancellationException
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
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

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
    fun terminalExitPreempts() = runTest {
        assertSteerPreempts(StableTerminalExitedEvent(sessionId = 4, name = "build", command = "gradle test", exitCode = 0))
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

    private suspend fun TestScope.assertSteerPreempts(event: AgentCommit.Steerable, pendingAsk: AskUserDeliveryMode? = null) {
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
            if (pendingAsk != null) assertNull(host.storage.getAskUsersAt(host.storage.latestIndex()).single().answer)

            host.leading = null
            val followingTurn = host.accept(event)
            val following = async { request(provider, host, followingTurn) }
            val next = wire.prompts.receive()
            assertEquals(first.sid, next.sid)
            assertEquals(formatSteerAsPromptParts(listOf(event)), next.texts.map { AcpPromptPart.Text(it) })
            wire.answer(next, "Done")
            assertEquals(RequestFinish.Finish, following.await())
            assertEquals(listOf(first.sid), wire.cancellations)
        }
    }

    @Test
    fun offlineCheckLeavesInputForTheRuntimeToConsumeAfterReconnect() = runTest {
        val host = seededHost("ext-offline")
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

            val resumed = async { request(provider, host, host.accept()) }
            val next = resumedWire.prompts.receive()
            assertEquals(first.sid, next.sid)
            assertEquals(listOf(AcpRecoveryContinuationPrompt), next.texts)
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
        }
    }

    @Test
    fun stalledSteerCancelRetiresAttachmentAndLeavesRecoveryToRuntime() = runTest {
        val host = seededHost("ext-live")
        val wire = ProviderWire(onCancel = { awaitCancellation() })
        withProvider(host, { wire }) { provider ->
            val running = async {
                assertFailsWith<RecoverableTurnInterruptionException> { request(provider, host, host.accept(user("Active"))) }
            }
            wire.prompts.receive()
            host.leading = user("Preempt")
            host.signalSteer()
            running.await()
            assertEquals(listOf("ext-live"), wire.cancellations)
            assertFalse(wire.isOpen)
            assertTrue(host.history().none { it is StableError })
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
            val message = host.history().filterIsInstance<StableError>().single().message
            assertTrue("Invalid prompt arguments" in message)
            assertTrue("Unexpected content type" in message)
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
}
