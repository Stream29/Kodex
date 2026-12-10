package io.github.stream29.kodex.acp.backend

import io.github.stream29.kodex.acp.contract.AcpContractJson
import io.github.stream29.kodex.acp.contract.AcpTransport
import io.github.stream29.kodex.agentruntime.contract.RecoverableTurnInterruptionException
import io.github.stream29.kodex.agentstate.contract.AgentStreamEvent
import io.github.stream29.kodex.agentstate.contract.AgentStreamKind
import io.github.stream29.kodex.agentstate.contract.ProviderCompaction
import io.github.stream29.kodex.agentstate.contract.ProviderContinuation
import io.github.stream29.kodex.agentstate.contract.ProviderHost
import io.github.stream29.kodex.agentstate.contract.ProviderTurn
import io.github.stream29.kodex.agentstate.contract.RequestFinish
import io.github.stream29.kodex.agentstate.contract.StreamingTurnScope
import io.github.stream29.kodex.agentstate.contract.SwitchLlmRequest
import io.github.stream29.kodex.agentstate.contract.withProviderContinuation
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.AskId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCommit
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCommitType
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCwd
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentProviderConfig
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentRunnerSettings
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AskUserDeliveryMode
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AskUserEntry
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.KodexAgentSettings
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.LlmRequestMeta
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableAcpPlanUpdate
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableAcpToolCall
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableAgentMessage
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableAskUserEvent
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableAssistantMessage
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableContextCompaction
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableScheduleEvent
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableSubagentCompletedEvent
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableSummaryCompaction
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableTerminalExitedEvent
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableTurnAborted
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableUserMessage
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.TurnAbortReason
import io.github.stream29.kodex.agentstorage.contract.StorageFrontier
import io.github.stream29.kodex.agentstorage.contract.ext.createAskUser
import io.github.stream29.kodex.agentstorage.contract.getAskUsersAt
import io.github.stream29.kodex.agentstorage.contract.getCommitsIn
import io.github.stream29.kodex.agentstorage.contract.getSettingsAt
import io.github.stream29.kodex.agentstorage.contract.getUnstableAtOrNull
import io.github.stream29.kodex.agentstorage.inmemory.InMemoryKodexAgentStorage
import io.github.stream29.kodex.openai.AgentMessageInputContent
import io.github.stream29.kodex.openai.CompactionPhase
import io.github.stream29.kodex.openai.CompactionReason
import io.github.stream29.kodex.openai.CompactionTrigger
import io.github.stream29.kodex.openai.ContentItem
import io.github.stream29.kodex.openai.MessagePhase
import io.github.stream29.kodex.openai.OpenAiModelId
import io.github.stream29.kodex.tool.requestuserinput.RequestUserInputAnswer
import io.github.stream29.kodex.tool.requestuserinput.RequestUserInputArgs
import io.github.stream29.kodex.tool.requestuserinput.RequestUserInputQuestion
import io.github.stream29.kodex.tool.requestuserinput.RequestUserInputResponse
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class)
class AcpLlmProviderTest {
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
            StableAskUserEvent(AskId(3), question, RequestUserInputResponse(mapOf("q1" to RequestUserInputAnswer(listOf("yes"))))),
            pendingAsk = AskUserDeliveryMode.SteerTurn,
        )
    }

    @Test
    fun agentMessagePreempts() = runTest {
        assertSteerPreempts(StableAgentMessage("/root", "/root/child", listOf(AgentMessageInputContent.InputText("Peer message"))))
    }

    private suspend fun TestScope.assertSteerPreempts(event: AgentCommit.Steerable, pendingAsk: AskUserDeliveryMode? = null) {
        val host = TestHost(acpSettings(externalId = "ext-live"))
        if (pendingAsk != null) host.createAskUser(question, pendingAsk)
        val wire = ProviderWire()
        withProvider({ wire }) { provider ->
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
            assertTrue(host.history().none { it is StableTurnAborted })
            assertEquals(MessagePhase.Commentary, host.history().filterIsInstance<StableAssistantMessage>().single().phase)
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
    fun nativeCompactKeepsCursorAndRecordsUsageWithoutAnAssistantMessage() = runTest {
        val host = TestHost(acpSettings(externalId = "ext-existing"))
        host.accept(user("Keep prior task history"))
        val wire = ProviderWire(advertiseCompact = true, onPrompt = { prompt ->
            update(prompt.sid, """{"sessionUpdate":"usage_update","used":42,"size":1000}""")
            complete(prompt, "end_turn")
        })
        withProvider({ wire }) { provider ->
            val index = compact(provider, host)
            assertEquals("ext-existing", host.externalId())
            assertTrue(wire.isOpen)
            val prompt = wire.prompts.receive()
            assertEquals("ext-existing", prompt.sid)
            assertEquals(listOf("/compact"), prompt.texts)
            val batch = host.storage.getCommitsIn(index..index, AgentCommitType.All).map { it.commit }
            assertEquals(LlmRequestMeta.Usage(42, 1000), batch.filterIsInstance<LlmRequestMeta>().single())
            assertTrue(batch.any { it is StableSummaryCompaction })
            assertTrue(host.history().none { it is StableTurnAborted || it is StableAssistantMessage })
            assertFalse(provider.supportsAutoCompaction(host.settings().copy(autoCompactionTokenLimit = 1L)))
        }
    }

    @Test
    fun noCompactCapabilityCommitsLocalCheckpointAndRebuildsOnNextTurn() = runTest {
        val host = TestHost(acpSettings(externalId = "ext-existing"))
        host.accept(user("Keep prior task history"))
        host.storage.commit(listOf(assistant("Previous work")))
        val oldWire = ProviderWire()
        val newWire = ProviderWire(createdSessionId = "ext-next")
        val wires = ArrayDeque(listOf(oldWire, newWire))
        withProvider(wires::removeFirst) { provider ->
            val index = compact(provider, host)
            assertNull(host.externalId())
            val checkpoint = host.history().filterIsInstance<StableSummaryCompaction>().single()
            assertTrue(checkpoint.summary.contains("Previous work"))
            assertEquals(listOf(user("Keep prior task history")), checkpoint.retainedItems)
            assertEquals(index, host.storage.latestIndex())
            assertTrue(oldWire.prompts.tryReceive().isFailure)
            assertFalse(oldWire.isOpen)

            val turn = host.accept(user("Next input"))
            val running = async { request(provider, host, turn) }
            val next = newWire.prompts.receive()
            assertEquals("ext-next", next.sid)
            assertTrue(next.texts.first().contains("Previous work"))
            assertTrue(next.texts.first().contains("Keep prior task history"))
            assertFalse(next.texts.first().contains("Next input"))
            assertEquals("Next input", next.texts.last())
            newWire.answer(next, "Done")
            assertEquals(RequestFinish.Finish, running.await())
        }
    }

    @Test
    fun liveConfigOnUnseededTargetDoesNotClaimAContinuation() = runTest {
        val host = TestHost(acpSettings())
        host.storage.commit(listOf(StableSummaryCompaction("Migrated task history")))
        val configWire = ProviderWire(createdSessionId = "config-only")
        val promptWire = ProviderWire(createdSessionId = "ext-seeded")
        val wires = ArrayDeque(listOf(configWire, promptWire))
        withProvider(wires::removeFirst) { provider ->
            provider.setConfigOption(host, "model", "requested")
            assertNull(host.externalId())
            val turn = host.accept(user("Continue"))
            val running = async { request(provider, host, turn) }
            val prompt = promptWire.prompts.receive()
            assertEquals("ext-seeded", prompt.sid)
            assertTrue(prompt.texts.first().contains("Migrated task history"))
            assertTrue(promptWire.methods.contains("session/set_config_option"))
            promptWire.answer(prompt, "Done")
            assertEquals(RequestFinish.Finish, running.await())
            assertEquals("ext-seeded", host.externalId())
        }
    }

    @Test
    fun switchCodecOnlyReusesTheExactCursorAndBinding() = runTest {
        val source = acpSettings(externalId = "ext-current")
        val cursor = ProviderContinuation.Acp("ext-current")
        val target = SwitchLlmRequest(source.cwd, AgentProviderConfig.Acp("acp", mapOf("model" to "new")))
        assertTrue(AcpSwitchCodec.canReuseContinuation(source, cursor, target))
        assertFalse(AcpSwitchCodec.canReuseContinuation(source, ProviderContinuation.Acp("stale"), target))
        assertFalse(AcpSwitchCodec.canReuseContinuation(source, cursor, target.copy(providerConfig = AgentProviderConfig.Acp("different"))))
        assertFalse(AcpSwitchCodec.canReuseContinuation(source, cursor, target.copy(cwd = source.cwd.copy(path = "/different"))))
        assertFalse(AcpSwitchCodec.canReuseContinuation(source, cursor, target.copy(cwd = source.cwd.copy(environmentId = "different"))))

        val responses = AgentProviderConfig.Responses(providerId = "test-provider", model = OpenAiModelId("other"))
        assertFalse(AcpSwitchCodec.canReuseContinuation(source, cursor, target.copy(providerConfig = responses)))
        assertFalse(AcpSwitchCodec.canReuseContinuation(
            source.copy(runner = AgentRunnerSettings.fresh(responses)),
            ProviderContinuation.Responses(null, "resp-old"),
            target,
        ))
    }

    @Test
    fun switchCodecRepairsOrSummarizesWithoutSourceAndTargetReceivesTheSeed() = runTest {
        val source = acpSettings(externalId = "offline-source")
        val target = SwitchLlmRequest(source.cwd.copy(path = "/new-target"), AgentProviderConfig.Acp("acp"))
        val user = user("Keep the requirements")
        val opaque = StableContextCompaction(encryptedContent = "source-only", retainedItems = listOf(user))
        val observedTool = StableAcpToolCall("remote", "Check status", status = "completed")
        val window = listOf(opaque, observedTool)
        assertTrue(AcpSwitchCodec.canReplayDirectly(listOf(user, assistant("Plain reply")), target))
        assertFalse(AcpSwitchCodec.canReplayDirectly(window, target))
        assertFalse(AcpSwitchCodec.canReplayDirectly(listOf(user("x".repeat(20_000))), target))
        val repaired = assertNotNull(AcpSwitchCodec.repairForReplay(window, target))
        assertEquals(listOf(user), repaired.retainedItems)
        assertEquals("", repaired.summary)
        assertNull(AcpSwitchCodec.repairForReplay(window + assistant("Work completed"), target))
        val summary = assertNotNull(AcpSwitchCodec.summarize(window + assistant("Work completed"), target))
        assertTrue(summary.summary.contains("Work completed"))
        assertFalse(summary.summary.contains("source-only"))

        val host = TestHost(KodexAgentSettings(cwd = target.cwd, runner = AgentRunnerSettings.fresh(target.providerConfig)))
        host.storage.commit(listOf(summary))
        val wire = ProviderWire(createdSessionId = "target-only")
        withProvider({ wire }) { provider ->
            val turn = host.accept(user("Continue on target"))
            val running = async { request(provider, host, turn) }
            val prompt = wire.prompts.receive()
            assertEquals("target-only", prompt.sid)
            assertEquals("Continue on target", prompt.texts.last())
            assertTrue(prompt.texts.first().contains("Keep the requirements"))
            assertTrue(prompt.texts.first().contains("Work completed"))
            assertTrue(wire.methods.none { it == "session/resume" || it == "session/load" })
            wire.answer(prompt, "Target done")
            assertEquals(RequestFinish.Finish, running.await())
        }
    }

    @Test
    fun offlineCheckLeavesInputForTheRuntimeToConsumeAfterReconnect() = runTest {
        val host = TestHost(acpSettings(externalId = "ext-offline"))
        val queued = user("Queued while offline")
        host.leading = queued
        withProvider({ error("Should not open a transport while offline") }, online = { false }) { provider ->
            val before = host.storage.latestIndex()
            assertFailsWith<AcpEnvironmentOfflineException> { provider.beforeConsumeSteer(host, host.settings()) }
            assertEquals(queued, host.leading)
            assertEquals(before, host.storage.latestIndex())
            assertTrue(host.history().none { it is StableTurnAborted })
        }
    }

    @Test
    fun disconnectLeavesNoTerminalRecordAndResumeUsesContinuationNotOriginalInput() = runTest {
        val host = TestHost(acpSettings())
        val firstWire = ProviderWire(createdSessionId = "ext-live")
        val resumedWire = ProviderWire()
        val wires = ArrayDeque(listOf(firstWire, resumedWire))
        withProvider(wires::removeFirst) { provider ->
            val firstTurn = host.accept(user("Run the build"))
            val failure = async {
                assertFailsWith<RecoverableTurnInterruptionException> { request(provider, host, firstTurn) }
            }
            val first = firstWire.prompts.receive()
            firstWire.update(first.sid, """{"sessionUpdate":"tool_call","toolCallId":"build","title":"Build","status":"in_progress"}""")
            runCurrent()
            provider.onEnvironmentDisconnected("env-1", 0L)
            assertTrue(firstWire.isOpen)
            provider.onEnvironmentDisconnected("env-1", 1L)
            failure.await()
            assertEquals("ext-live", host.externalId())
            assertTrue(host.history().none { it is StableTurnAborted })
            assertEquals("failed", host.history().filterIsInstance<StableAcpToolCall>().single().status)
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
    fun missingExternalSessionRebuildsFromDurableHistoryWithContinuation() = runTest {
        val host = TestHost(acpSettings(externalId = "ext-missing"))
        host.accept(user("Finish task X"))
        val firstWire = ProviderWire(resumeMissing = true)
        val newWire = ProviderWire(createdSessionId = "ext-rebuilt")
        val wires = ArrayDeque(listOf(firstWire, newWire))
        withProvider(wires::removeFirst) { provider ->
            val running = async { request(provider, host, host.accept()) }
            val next = newWire.prompts.receive()
            assertEquals("ext-rebuilt", next.sid)
            assertTrue(next.texts.first().contains("Finish task X"))
            assertEquals(AcpRecoveryContinuationPrompt, next.texts.last())
            newWire.answer(next, "Recovered after rebuild")
            assertEquals(RequestFinish.Finish, running.await())
            assertEquals("ext-rebuilt", host.externalId())
            assertEquals(1, host.settings().windowNumber)
        }
    }

    @Test
    fun stopDuringAttachmentDoesNotSendPrompt() = runTest {
        val host = TestHost(acpSettings())
        val wire = ProviderWire(beforeNew = { host.active = false })
        withProvider({ wire }) { provider ->
            assertFailsWith<CancellationException> { request(provider, host, host.accept(user("Do not transmit"))) }
            assertTrue(wire.prompts.tryReceive().isFailure)
            assertNull(host.externalId())
        }
    }

    @Test
    fun cancelledLocalTurnFlushesPartialOutputButLeavesTerminationToRuntime() = runTest {
        val host = TestHost(acpSettings(externalId = "ext-live"))
        val wire = ProviderWire()
        withProvider({ wire }) { provider ->
            val running = launch { request(provider, host, host.accept(user("Long task"))) }
            val prompt = wire.prompts.receive()
            wire.update(prompt.sid, """{"sessionUpdate":"agent_message_chunk","content":{"type":"text","text":"Partial output"}}""")
            runCurrent()
            running.cancelAndJoin()
            assertEquals(listOf(prompt.sid), wire.cancellations)
            assertEquals(MessagePhase.Commentary, host.history().filterIsInstance<StableAssistantMessage>().single().phase)
            assertTrue(host.history().none { it is StableTurnAborted })
        }
    }

    @Test
    fun stalledSteerCancelRetiresAttachmentAndLeavesRecoveryToRuntime() = runTest {
        val host = TestHost(acpSettings(externalId = "ext-live"))
        val wire = ProviderWire(onCancel = { awaitCancellation() })
        withProvider({ wire }) { provider ->
            val running = async {
                assertFailsWith<RecoverableTurnInterruptionException> { request(provider, host, host.accept(user("Active"))) }
            }
            wire.prompts.receive()
            host.leading = user("Preempt")
            host.signalSteer()
            running.await()
            assertEquals(listOf("ext-live"), wire.cancellations)
            assertFalse(wire.isOpen)
            assertTrue(host.history().none { it is StableTurnAborted })
        }
    }

    @Test
    fun rpcErrorWithHealthyTransportIsRecordedAsFailure() = runTest {
        val host = TestHost(acpSettings(externalId = "ext-live"))
        val wire = ProviderWire(onPrompt = { fail(it.id, "Invalid prompt arguments") })
        withProvider({ wire }) { provider ->
            assertFailsWith<AcpRpcException> { request(provider, host, host.accept(user("Error case"))) }
            assertEquals(TurnAbortReason.Failed, host.history().filterIsInstance<StableTurnAborted>().single().reason)
        }
    }

    @Test
    fun toolAndPlanUpdatesAreObservationsAndNativeAskUsesHost() = runTest {
        val host = TestHost(acpSettings(externalId = "ext-live"))
        val wire = ProviderWire(onPrompt = { prompt ->
            update(prompt.sid, """{"sessionUpdate":"tool_call","toolCallId":"build","title":"Build","status":"pending"}""")
            update(prompt.sid, """{"sessionUpdate":"tool_call_update","toolCallId":"build","status":"completed"}""")
            update(prompt.sid, """{"sessionUpdate":"plan","entries":[{"content":"Build","status":"completed"}]}""")
            update(prompt.sid, """{"sessionUpdate":"tool_call","toolCallId":"ask","name":"ask_question","status":"pending","args":{"questions":[{"id":"q1","question":"Ship now?","options":["yes","no"]}]}}""")
            answer(prompt, "Done")
        })
        withProvider({ wire }) { provider ->
            assertEquals(RequestFinish.Finish, request(provider, host, host.accept(user("Use tools"))))
            val commits = host.history()
            val tool = commits.filterIsInstance<StableAcpToolCall>().single()
            assertEquals("Build", tool.title)
            assertEquals("completed", tool.status)
            assertEquals("Build", commits.filterIsInstance<StableAcpPlanUpdate>().single().arguments.plan.single().step)
            assertEquals("q1", host.storage.getAskUsersAt(host.storage.latestIndex()).single().questions.questions.single().id)
            assertTrue(commits.none { it is AgentCommit.CompletedTool })
        }
    }

    @Test
    fun configOptionPersistsTheConfirmedValueAndUpdatesObservation() = runTest {
        val host = TestHost(acpSettings(externalId = "ext-live"))
        val wire = ProviderWire()
        withProvider({ wire }) { provider ->
            val options = provider.setConfigOption(host, "model", "requested")
            assertEquals("confirmed", options.single().currentValue)
            val current = assertIs<AgentRunnerSettings.Acp>(host.settings().runner)
            assertEquals(mapOf("model" to "confirmed"), current.providerConfig.configOverrides)
            assertEquals("ext-live", current.externalSessionId)
            assertEquals(options, provider.observeConfigOptions().first())
            val index = host.storage.latestIndex()
            provider.setConfigOption(host, "model", "requested")
            assertEquals(index, host.storage.latestIndex())
        }
    }

    @Test
    fun steerFormattingPreservesUserMedia() {
        val input = StableUserMessage(
            listOf(ContentItem.InputText("Inspect this"), ContentItem.InputImage("data:image/png;base64,iVBORw0KGgo=")),
        )
        assertEquals(
            listOf(AcpPromptPart.Text("Inspect this"), AcpPromptPart.Image("image/png", "iVBORw0KGgo=")),
            formatSteerAsPromptParts(listOf(input)),
        )
    }
}

private val question = RequestUserInputArgs(listOf(RequestUserInputQuestion("q1", "Ship", "Ship now?")))

private fun acpSettings(externalId: String? = null) = KodexAgentSettings(
    cwd = AgentCwd("env-1", "/repo"),
    runner = AgentRunnerSettings.Acp(AgentProviderConfig.Acp("acp"), externalSessionId = externalId),
)

private fun user(text: String) = StableUserMessage(listOf(ContentItem.InputText(text)))
private fun assistant(text: String) = StableAssistantMessage(listOf(ContentItem.OutputText(text)), phase = MessagePhase.FinalAnswer)

private suspend fun request(provider: AcpLlmProvider, host: TestHost, turn: ProviderTurn): RequestFinish =
    provider.requestLlm(host, turn) { error("ACP must not resolve the Responses prefix") }

private suspend fun compact(provider: AcpLlmProvider, host: TestHost): Int =
    provider.compact(host, host.accept(), CompactionTrigger.Manual, CompactionReason.UserRequested, CompactionPhase.MidTurn)

private suspend fun TestScope.withProvider(
    transport: () -> ProviderWire,
    online: () -> Boolean = { true },
    block: suspend (AcpLlmProvider) -> Unit,
) {
    val env = object : AcpEnvironmentBridgeProvider {
        private fun descriptor() = AcpEnvironmentDescriptor("env-1", "Dev", online(), agyAcp = true, generation = 1L)
        override fun listAcpEnvironments() = listOf(descriptor())
        override fun resolveEnvironmentByName(name: String) = descriptor().takeIf { it.displayName == name }
        override fun resolveEnvironmentById(environmentId: String) = descriptor().takeIf { it.environmentId == environmentId }
        override suspend fun openTransport(environmentId: String, command: String, args: List<String>, agentId: AgentId?) =
            1L to transport()
    }
    val service = AcpClientConfigService(backgroundScope, InMemoryAcpClientConfigStore(), env)
    service.upsertClientConfig("acp", "ACP", "env-1", "test-acp", emptyList(), emptyMap())
    val provider = AcpLlmProvider(backgroundScope, AgentId(1), service, env, injectKodexSystemPrompt = false)
    try {
        block(provider)
    } finally {
        provider.close()
    }
}

private class TestHost(initial: KodexAgentSettings) : ProviderHost {
    override val storage = InMemoryKodexAgentStorage(initial)
    var leading: AgentCommit.Steerable? = null
    var active = true
    private val observations = MutableStateFlow(0)

    fun signalSteer() { observations.value++ }
    override fun observeLeadingSteer() = observations.map { Unit }
    override suspend fun hasValidLeadingSteer() = leading != null
    override suspend fun requireActiveTurn() {
        currentCoroutineContext().ensureActive()
        if (!active) throw CancellationException("Runtime stopped this turn")
    }

    override suspend fun <T> withStreamingTurn(allowEmpty: Boolean, block: suspend StreamingTurnScope.() -> T): T {
        val snapshot = storage.currentFrontier()
        val snapshotSettings = storage.getSettingsAt(snapshot.latestIndex)
        return object : StreamingTurnScope {
            override val snapshotIndex = snapshot.latestIndex
            override val settings = snapshotSettings
            override fun startOutput(kind: AgentStreamKind) = MutableSharedFlow<AgentStreamEvent>(extraBufferCapacity = 16)
            override fun finishOutput() = Unit
            override suspend fun commitInFlight(commits: List<AgentCommit>) = storage.commit(commits)
            override suspend fun updateSettingsInFlight(transform: (KodexAgentSettings) -> KodexAgentSettings): Int? {
                val current = settings()
                val updated = transform(current)
                return if (updated == current) null else storage.commit(listOf(updated))
            }
        }.block()
    }

    override suspend fun withCompactingTurn(produce: suspend (Int, KodexAgentSettings) -> ProviderCompaction): Int {
        val frontier = storage.currentFrontier()
        val settings = settings()
        val result = produce(frontier.latestIndex, settings)
        val next = settings.copy(windowNumber = settings.windowNumber + 1, runner = settings.runner.withProviderContinuation(result.continuation))
        return commit(frontier, listOf(result.checkpoint, next, result.usage))
    }

    override suspend fun commit(expected: StorageFrontier, commits: List<AgentCommit>): Int =
        if (commits.isEmpty()) expected.latestIndex else storage.commitIfAt(expected, commits)

    override suspend fun createAskUser(questions: RequestUserInputArgs, deliveryMode: AskUserDeliveryMode): AskUserEntry =
        storage.createAskUser(questions, deliveryMode = deliveryMode)

    suspend fun accept(vararg inputs: AgentCommit.Steerable): ProviderTurn {
        val before = storage.latestIndex()
        if (inputs.isNotEmpty()) storage.commit(inputs.toList())
        return ProviderTurn(inputs.toList(), before)
    }

    suspend fun settings() = storage.getSettingsAt(storage.latestIndex())
    suspend fun externalId() = assertIs<AgentRunnerSettings.Acp>(settings().runner).externalSessionId
    suspend fun history() = storage.getCommitsIn(0..storage.latestIndex(), AgentCommitType.All).map { it.commit }
}

private class ProviderWire(
    private val createdSessionId: String = "ext-created",
    private val advertiseCompact: Boolean = false,
    private val resumeMissing: Boolean = false,
    private val beforeNew: () -> Unit = {},
    private val onCancel: suspend () -> Unit = {},
    private val onPrompt: suspend ProviderWire.(Prompt) -> Unit = {},
) : AcpTransport {
    data class Prompt(val id: JsonElement, val sid: String, val texts: List<String>)

    private val incoming = Channel<String>(Channel.UNLIMITED)
    val prompts = Channel<Prompt>(Channel.UNLIMITED)
    val methods = mutableListOf<String>()
    val cancellations = mutableListOf<String>()
    override val bridgeId = "provider-test"
    override val incomingLines = incoming.receiveAsFlow()
    override var isOpen = true
        private set

    override suspend fun sendLine(jsonRpcLine: String) {
        val request = parse(jsonRpcLine)
        val method = request.getValue("method").jsonPrimitive.content
        val params = request.getValue("params").jsonObject
        val sid = params["sessionId"]?.jsonPrimitive?.content ?: createdSessionId
        methods += method
        if (method == "session/cancel") {
            cancellations += sid
            onCancel()
            return
        }
        val id = request.getValue("id")
        when (method) {
            "session/new", "session/resume", "session/load" -> {
                if (method == "session/new") beforeNew()
                else if (resumeMissing) return fail(id, "Session not found")
                if (advertiseCompact) {
                    update(sid, """{"sessionUpdate":"available_commands_update","availableCommands":[{"name":"compact"}]}""")
                }
                reply(id, buildJsonObject { put("sessionId", sid) })
            }
            "session/prompt" -> {
                val texts = params.getValue("prompt").jsonArray.mapNotNull { it.jsonObject["text"]?.jsonPrimitive?.content }
                val prompt = Prompt(id, sid, texts)
                prompts.send(prompt)
                onPrompt(prompt)
            }
            "session/set_config_option" -> reply(id, parse(
                """{"configOptions":[{"id":"model","type":"select","name":"Model","currentValue":"confirmed","options":[{"value":"confirmed","name":"Confirmed"}]}]}""",
            ))
            else -> reply(id, buildJsonObject {})
        }
    }

    suspend fun answer(prompt: Prompt, text: String) {
        update(prompt.sid, buildJsonObject {
            put("sessionUpdate", "agent_message_chunk")
            put("content", buildJsonObject {
                put("type", "text")
                put("text", text)
            })
        }.toString())
        complete(prompt, "end_turn")
    }

    suspend fun complete(prompt: Prompt, stopReason: String) =
        reply(prompt.id, buildJsonObject { put("stopReason", stopReason) })

    suspend fun fail(id: JsonElement, message: String) = send(buildJsonObject {
        put("id", id)
        put("error", buildJsonObject {
            put("code", -32000)
            put("message", message)
        })
    })

    suspend fun update(sessionId: String, updateJson: String) = send(buildJsonObject {
        put("method", "session/update")
        put("params", buildJsonObject {
            put("sessionId", sessionId)
            put("update", parse(updateJson))
        })
    })

    private suspend fun reply(id: JsonElement, result: JsonObject) = send(buildJsonObject {
        put("id", id)
        put("result", result)
    })

    private suspend fun send(message: JsonObject) = incoming.send(buildJsonObject {
        put("jsonrpc", "2.0")
        for ((key, value) in message) put(key, value)
    }.toString())

    private fun parse(text: String) = AcpContractJson.parseToJsonElement(text).jsonObject

    override fun close() {
        isOpen = false
        incoming.close()
        prompts.close()
    }
}
