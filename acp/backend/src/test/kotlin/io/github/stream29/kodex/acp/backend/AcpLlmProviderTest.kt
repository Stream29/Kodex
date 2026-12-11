package io.github.stream29.kodex.acp.backend

import io.github.stream29.kodex.acp.contract.AcpContractJson
import io.github.stream29.kodex.acp.contract.AcpConfigOption
import io.github.stream29.kodex.acp.contract.AcpTransport
import io.github.stream29.kodex.agentruntime.contract.AcpBridgeKey
import io.github.stream29.kodex.agentruntime.contract.RecoverableTurnInterruptionException
import io.github.stream29.kodex.agentstate.contract.AgentStreamEvent
import io.github.stream29.kodex.agentstate.contract.ProviderHost
import io.github.stream29.kodex.agentstate.contract.ProviderStreamSink
import io.github.stream29.kodex.agentstate.contract.ProviderTurn
import io.github.stream29.kodex.agentstate.contract.RequestFinish
import io.github.stream29.kodex.agentstate.contract.SwitchLlmRequest
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.AskId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCommit
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCommitType
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCwd
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentProviderConfig
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentRunnerSettings
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AskUserDeliveryMode
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AskUserEntry
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.ContinuationCursor
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.KodexAgentSettings
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.LlmRequestMeta
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableAcpToolCall
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableAgentMessage
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableAskUserEvent
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableAssistantMessage
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableCommandExecution
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableCommandExecutionAction
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableCommandExecutionResult
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableContextCompaction
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableContinuation
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableContinuationInvalid
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableError
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StablePatch
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StablePatchToolExecutionResult
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StablePlanUpdate
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableScheduleEvent
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableSubagentCompletedEvent
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableSummaryCompaction
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableTerminalExitedEvent
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableUserMessage
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableWebSearchCall
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.UnstableSnapshot
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.PendingAcpToolCall
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.PendingCommandExecution
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.PendingPatch
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.PendingPlanUpdate
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.PendingRecord
import io.github.stream29.kodex.agentstorage.contract.MainTrackFrontier
import io.github.stream29.kodex.agentstorage.contract.MutableKodexAgentStorage
import io.github.stream29.kodex.agentstorage.contract.getAskUsersAt
import io.github.stream29.kodex.agentstorage.contract.getCommitsIn
import io.github.stream29.kodex.agentstorage.contract.getSettingsAt
import io.github.stream29.kodex.agentstorage.contract.getUnstableAtOrNull
import io.github.stream29.kodex.agentstorage.inmemory.InMemoryKodexAgentStorage
import io.github.stream29.kodex.agentturn.contract.ResumeReason
import io.github.stream29.kodex.openai.AgentMessageInputContent
import io.github.stream29.kodex.openai.CompactionPhase
import io.github.stream29.kodex.openai.CompactionReason
import io.github.stream29.kodex.openai.CompactionTrigger
import io.github.stream29.kodex.openai.ContentItem
import io.github.stream29.kodex.openai.MessagePhase
import io.github.stream29.kodex.openai.OpenAiModelId
import io.github.stream29.kodex.openai.StepStatus
import io.github.stream29.kodex.openai.WebSearchAction
import io.github.stream29.kodex.utils.applypatch.AddFileHunk
import io.github.stream29.kodex.utils.applypatch.UpdateFileHunk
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
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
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
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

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
        val host = seededHost("ext-live")
        if (pendingAsk != null) host.createAskUser(question, pendingAsk)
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
    fun nativeCompactKeepsCursorAndRecordsUsageWithoutAnAssistantMessage() = runTest {
        val host = seededHost("ext-existing")
        host.accept(user("Keep prior task history"))
        val wire = ProviderWire(advertiseCompact = true, onPrompt = { prompt ->
            update(prompt.sid, """{"sessionUpdate":"usage_update","used":42,"size":1000}""")
            complete(prompt, "end_turn")
        })
        withProvider(host, { wire }) { provider ->
            val index = compact(provider, host)
            assertEquals("ext-existing", host.externalId())
            assertTrue(wire.isOpen)
            val prompt = wire.prompts.receive()
            assertEquals("ext-existing", prompt.sid)
            assertEquals(listOf("/compact"), prompt.texts)
            val batch = host.storage.getCommitsIn(index..index, AgentCommitType.All).map { it.commit }
            assertEquals(LlmRequestMeta.Compaction(42), batch.filterIsInstance<LlmRequestMeta>().single())
            assertEquals(
                StableContinuation(ContinuationCursor.Acp("acp", host.settings().cwd, "ext-existing"), host.storage.cacheNonce()),
                batch.filterIsInstance<StableContinuation>().single(),
            )
            assertEquals(1L, batch.filterIsInstance<KodexAgentSettings>().single().windowNumber)
            assertTrue(batch.any { it is StableSummaryCompaction })
            assertTrue(host.history().none { it is StableError || it is StableAssistantMessage })
        }
    }

    @Test
    fun noCompactCapabilityCommitsLocalCheckpointAndRebuildsOnNextTurn() = runTest {
        val host = TestHost(acpSettings())
        host.accept(user("Keep prior task history"))
        host.storage.commit(listOf(assistant("Previous work")))
        host.seedContinuation("ext-existing")
        val oldWire = ProviderWire()
        val newWire = ProviderWire(createdSessionId = "ext-next")
        val wires = ArrayDeque(listOf(oldWire, newWire))
        withProvider(host, wires::removeFirst) { provider ->
            val index = compact(provider, host)
            assertNull(host.externalId())
            val checkpoint = host.history().filterIsInstance<StableSummaryCompaction>().single()
            assertTrue(checkpoint.summary.contains("Previous work"))
            assertEquals(listOf(user("Keep prior task history")), checkpoint.retainedItems)
            assertEquals(index, host.storage.latestIndex())
            val batch = host.storage.getCommitsIn(index..index, AgentCommitType.All).map { it.commit }
            assertEquals(StableContinuationInvalid(reason = "compaction_summary"), batch.filterIsInstance<StableContinuationInvalid>().single())
            assertEquals(1L, batch.filterIsInstance<KodexAgentSettings>().single().windowNumber)
            assertEquals(LlmRequestMeta.Compaction(), batch.filterIsInstance<LlmRequestMeta>().single())
            assertTrue(oldWire.prompts.tryReceive().isFailure)
            assertFalse(oldWire.isOpen)

            val turn = host.accept(user("Next input"))
            val running = async { request(provider, host, turn) }
            val next = newWire.prompts.receive()
            assertEquals("ext-next", next.sid)
            assertEquals(renderAcpHistoryReadInstruction(AgentId(1)), next.texts.first())
            assertFalse(next.texts.first().contains("Previous work"))
            assertFalse(next.texts.first().contains("Keep prior task history"))
            assertEquals("Next input", next.texts.last())
            newWire.answer(next, "Done")
            assertEquals(RequestFinish.Finish, running.await())
        }
    }

    @Test
    fun firstPromptAfterSwitchSeedsAResumableSessionWithoutAttachingForIdleConfig() = runTest {
        val target = acpSettings()
        val responses = AgentProviderConfig.Responses("prior-provider", OpenAiModelId("prior-model"))
        val host = TestHost(target.copy(runner = AgentRunnerSettings.fresh(responses)))
        host.accept(user("Migrated task history"))
        val configured = target.copy(runner = AgentRunnerSettings.Acp(AgentProviderConfig.Acp("acp", mapOf("model" to "confirmed"))))
        host.storage.commit(listOf(configured, StableContinuationInvalid(reason = "switch")))
        val promptWire = ProviderWire(createdSessionId = "ext-seeded")
        val resumeWire = ProviderWire()
        val wires = ArrayDeque(listOf(promptWire, resumeWire))
        var generation = 1L
        withProvider(host, wires::removeFirst, generation = { generation }) { provider ->
            assertEquals(2, wires.size)
            assertNull(host.externalId())
            assertEquals(mapOf("model" to "confirmed"), assertIs<AgentRunnerSettings.Acp>(host.settings().runner).providerConfig.configOverrides)
            val turn = host.accept(user("Continue"))
            val running = async { request(provider, host, turn) }
            val prompt = promptWire.prompts.receive()
            assertEquals("ext-seeded", prompt.sid)
            assertEquals(listOf(renderAcpHistoryReadInstruction(AgentId(1)), "Continue"), prompt.texts)
            assertEquals(1, promptWire.methods.count { it == "session/new" })
            assertTrue(promptWire.methods.contains("session/set_config_option"))
            assertEquals("ext-seeded", host.externalId(), "The cursor must be durable before the prompt replies")
            promptWire.answer(prompt, "Done")
            assertEquals(RequestFinish.Finish, running.await())
            assertEquals("ext-seeded", host.externalId())
            val tail = host.storage.latestIndex()
            val output = host.storage.getCommitsIn(tail..tail, AgentCommitType.All).map { it.commit }
            assertTrue(output.any { it is StableContinuation } && output.any { it is StableAssistantMessage })

            onEnvironmentDisconnected("env-1", generation)
            generation++
            val resumed = async { request(provider, host, host.accept(user("Follow up"))) }
            val next = resumeWire.prompts.receive()
            assertEquals("ext-seeded", next.sid)
            assertEquals(listOf("Follow up"), next.texts)
            assertTrue("session/resume" in resumeWire.methods)
            assertFalse("session/new" in resumeWire.methods)
            resumeWire.answer(next, "Resumed")
            assertEquals(RequestFinish.Finish, resumed.await())
        }
    }

    @Test
    fun changedRevertClockCannotReuseTheOldSession() = runTest {
        assertInvalidatedSessionRebuilds { host ->
            val oldClock = host.storage.cacheNonce()
            val removed = host.storage.commit(listOf(user("Reverted input")))
            val frontier = host.currentFrontier()
            host.storage.revertTo(frontier.revertClock, frontier.turnClock, removed - 1)
            assertTrue(host.storage.cacheNonce() > oldClock)
        }
    }

    @Test
    fun explicitInvalidationCannotReuseTheOldSession() = runTest {
        assertInvalidatedSessionRebuilds { host ->
            host.storage.commit(listOf(StableContinuationInvalid(reason = "test")))
        }
    }

    private suspend fun TestScope.assertInvalidatedSessionRebuilds(invalidate: suspend (TestHost) -> Unit) {
        val host = TestHost(acpSettings())
        val oldWire = ProviderWire(createdSessionId = "ext-old", onPrompt = { answer(it, "Prior work") })
        val newWire = ProviderWire(createdSessionId = "ext-new", onPrompt = { answer(it, "Done") })
        val wires = ArrayDeque(listOf(oldWire, newWire))
        withProvider(host, wires::removeFirst) { provider ->
            request(provider, host, host.accept(user("Prior task")))
            assertEquals("ext-old", host.externalId())
            invalidate(host)
            assertNull(host.externalId())
            request(provider, host, host.accept(user("Next input")))
            assertEquals(listOf(renderAcpHistoryReadInstruction(AgentId(1)), "Next input"), newWire.prompts.receive().texts)
            assertEquals(listOf("initialize", "session/new", "session/prompt"), newWire.methods)
            assertFalse(oldWire.isOpen)
            assertEquals("ext-new", host.externalId())
        }
    }

    @Test
    fun switchCodecOnlyReusesAnAcpCursorMatchingTheTargetBinding() = runTest {
        val source = acpSettings()
        val cursor = ContinuationCursor.Acp("acp", source.cwd, "ext-current")
        val target = SwitchLlmRequest(source.cwd, AgentProviderConfig.Acp("acp", mapOf("model" to "new")))
        assertTrue(AcpSwitchCodec.canReuseContinuation(source, cursor, target))
        assertFalse(AcpSwitchCodec.canReuseContinuation(source.copy(cwd = source.cwd.copy(path = "/unrelated")), cursor, target))
        assertFalse(AcpSwitchCodec.canReuseContinuation(source, cursor, target.copy(providerConfig = AgentProviderConfig.Acp("different"))))
        assertFalse(AcpSwitchCodec.canReuseContinuation(source, cursor, target.copy(cwd = source.cwd.copy(path = "/different"))))
        assertFalse(AcpSwitchCodec.canReuseContinuation(source, cursor, target.copy(cwd = source.cwd.copy(environmentId = "different"))))

        val responses = AgentProviderConfig.Responses(providerId = "test-provider", model = OpenAiModelId("other"))
        assertFalse(AcpSwitchCodec.canReuseContinuation(source, cursor, target.copy(providerConfig = responses)))
        assertFalse(AcpSwitchCodec.canReuseContinuation(
            source.copy(runner = AgentRunnerSettings.fresh(responses)),
            ContinuationCursor.Responses("test-provider", OpenAiModelId("other"), source.cwd, previousResponseId = "resp-old"),
            target,
        ))
    }

    @Test
    fun switchCodecLeavesOpaqueAndLongHistoryUntouchedAndTargetReadsItByCli() = runTest {
        val source = acpSettings()
        val target = SwitchLlmRequest(source.cwd.copy(path = "/new-target"), AgentProviderConfig.Acp("acp"))
        val user = user("Keep the requirements")
        val opaque = StableContextCompaction(encryptedContent = "source-only", retainedItems = listOf(user))
        val observedTool = StableAcpToolCall("remote", "Check status", status = "completed")
        val window = listOf(opaque, observedTool)
        val targetSettings = KodexAgentSettings(cwd = target.cwd, runner = AgentRunnerSettings.fresh(target.providerConfig))
        for (history in listOf(listOf(user, assistant("Plain reply")), window, listOf(user("x".repeat(20_000))))) {
            assertNull(AcpSwitchCodec.validateReplay(history, target, targetSettings, nativeCheckpointProviderId = "source"))
        }
        val host = TestHost(targetSettings)
        for (commit in window + assistant("Work completed")) host.storage.commit(listOf(commit))
        val wire = ProviderWire(createdSessionId = "target-only")
        withProvider(host, { wire }) { provider ->
            val turn = host.accept(user("Continue on target"))
            val running = async { request(provider, host, turn) }
            val prompt = wire.prompts.receive()
            assertEquals("target-only", prompt.sid)
            assertEquals("Continue on target", prompt.texts.last())
            assertEquals(renderAcpHistoryReadInstruction(AgentId(1)), prompt.texts.first())
            assertTrue(prompt.texts.none { "Keep the requirements" in it || "Work completed" in it || "context_handoff" in it })
            assertTrue(wire.methods.none { it == "session/resume" || it == "session/load" })
            wire.answer(prompt, "Target done")
            assertEquals(RequestFinish.Finish, running.await())
            assertTrue(host.history().none { it is StableSummaryCompaction })
            assertEquals(0L, host.settings().windowNumber)
            val next = async { request(provider, host, host.accept(user("Normal follow-up"))) }
            val followUp = wire.prompts.receive()
            assertEquals(listOf("Normal follow-up"), followUp.texts)
            wire.answer(followUp, "Follow-up done")
            next.await()
        }
    }

    @Test
    fun newSessionWithAppendCapabilityAddsTheHistoryInstructionWithoutAnOnboardingPrompt() = runTest {
        val host = TestHost(acpSettings())
        host.storage.commit(listOf(user("Earlier private input")))
        val wire = ProviderWire(supportsAppend = true, onPrompt = { answer(it, "Done") })
        withProvider(host, { wire }) { provider ->
            request(provider, host, host.accept(user("The actual next task")))
            val args = wire.newSessionParams.single()
            val append = args.getValue("systemPrompt").jsonObject
            assertEquals("append", append.getValue("mode").jsonPrimitive.content)
            assertEquals(
                renderAcpHistoryReadInstruction(AgentId(1)),
                append.getValue("content").jsonArray.single().jsonObject.getValue("text").jsonPrimitive.content,
            )
            assertFalse("Earlier private input" in append.toString())
            assertEquals(listOf("The actual next task"), wire.prompts.receive().texts)
            assertEquals(1, wire.methods.count { it == "session/prompt" })
        }
    }

    @Test
    fun firstPromptWithoutPriorHistoryHasNoOnboarding() = runTest {
        val host = TestHost(acpSettings())
        val wire = ProviderWire(supportsAppend = true, onPrompt = { answer(it, "Done") })
        withProvider(host, { wire }) { provider ->
            request(provider, host, host.accept(user("Start here")))
            assertEquals(listOf("Start here"), wire.prompts.receive().texts)
            assertFalse("systemPrompt" in wire.newSessionParams.single())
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
    fun missingExternalSessionRebuildsFromDurableHistoryWithContinuation() = runTest {
        val host = seededHost("ext-missing")
        host.accept(user("Finish task X"))
        val firstWire = ProviderWire(resumeMissing = true)
        val newWire = ProviderWire(createdSessionId = "ext-rebuilt")
        val wires = ArrayDeque(listOf(firstWire, newWire))
        withProvider(host, wires::removeFirst) { provider ->
            val running = async { request(provider, host, host.accept()) }
            val next = newWire.prompts.receive()
            assertEquals("ext-rebuilt", next.sid)
            assertEquals(renderAcpHistoryReadInstruction(AgentId(1)), next.texts.first())
            assertEquals(listOf("initialize", "session/resume", "session/load"), firstWire.methods)
            assertFalse(next.texts.first().contains("Finish task X"))
            assertEquals(AcpRecoveryContinuationPrompt, next.texts.last())
            newWire.answer(next, "Recovered after rebuild")
            assertEquals(RequestFinish.Finish, running.await())
            assertEquals("ext-rebuilt", host.externalId())
            assertEquals(0L, host.settings().windowNumber)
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
    fun inProgressAskNeverPublishesAToolRowAndFollowingAssistantTextIsPreserved() = runTest {
        val host = seededHost("ext-live")
        val wire = ProviderWire(onPrompt = { prompt ->
            update(prompt.sid, """{"sessionUpdate":"tool_call","toolCallId":"ask","name":"ask_question","status":"in_progress"}""")
            update(prompt.sid, """{"sessionUpdate":"tool_call_update","toolCallId":"ask","status":"in_progress","args":{"questions":[{"id":"q1","question":"Ship now?","options":["yes","no"]}]}}""")
            update(prompt.sid, """{"sessionUpdate":"tool_call_update","toolCallId":"ask","status":"completed"}""")
            update(prompt.sid, """{"sessionUpdate":"assistant_message","content":{"text":"Ship now? \n"}}""")
            complete(prompt, "end_turn")
        })
        withProvider(host, { wire }) { provider ->
            assertEquals(RequestFinish.Finish, request(provider, host, host.accept(user("Use tools"))))
            val commits = host.history()
            val ask = host.storage.getAskUsersAt(host.storage.latestIndex()).single()
            assertEquals("q1", ask.questions.questions.single().id)
            assertEquals(AskUserDeliveryMode.SteerTurn, ask.deliveryMode)
            assertTrue(commits.none { it is StableAcpToolCall || it is UnstableSnapshot })
            assertEquals(listOf(ContentItem.OutputText("Ship now? \n")), commits.filterIsInstance<StableAssistantMessage>().single().content)
        }
    }

    @Test
    fun nativeAskCreationUsesOnlyTheParallelTrackAndDoesNotPreemptThePrompt() = runTest {
        val host = seededHost("ext-live")
        val wire = ProviderWire()
        withProvider(host, { wire }) { provider ->
            val running = async { request(provider, host, host.accept(user("Work"))) }
            val prompt = wire.prompts.receive()
            val before = host.currentFrontier()
            wire.update(prompt.sid, """{"sessionUpdate":"tool_call","toolCallId":"ask","name":"ask_question","status":"pending","args":{"questions":[{"id":"q1","question":"Ship now?"}]}}""")
            runCurrent()
            assertEquals(before, host.currentFrontier())
            assertEquals(AskUserDeliveryMode.SteerTurn, host.storage.getAskUsersAt(host.storage.latestIndex()).single().deliveryMode)
            assertTrue(wire.cancellations.isEmpty())
            wire.answer(prompt, "Done")
            assertEquals(RequestFinish.Finish, running.await())
        }
    }

    @Test
    fun oneTypedStreamKeepsTextAndThoughtInWireOrderButNeverPublishesTools() = runTest {
        val host = TestHost(acpSettings())
        val wire = ProviderWire(onPrompt = { prompt ->
            update(prompt.sid, """{"sessionUpdate":"agent_thought_chunk","content":{"text":"Thinking"}}""")
            update(prompt.sid, """{"sessionUpdate":"agent_message_chunk","content":{"text":"Working"}}""")
            update(prompt.sid, """{"sessionUpdate":"tool_call","toolCallId":"remote","title":"Observe","status":"in_progress"}""")
            update(prompt.sid, """{"sessionUpdate":"tool_call_update","toolCallId":"remote","status":"completed"}""")
            answer(prompt, "Done")
        })
        withProvider(host, { wire }) { provider ->
            assertEquals(RequestFinish.Finish, request(provider, host, host.accept(user("Work"))))
            val stream = host.outputs.single()
            assertEquals(
                listOf("Thinking", "Working", "Done"),
                stream.mapNotNull { event ->
                    when (event) {
                        is AgentStreamEvent.ReasoningDelta -> event.delta
                        is AgentStreamEvent.TextDelta -> event.delta
                        else -> null
                    }
                },
            )
            assertEquals(3, stream.count { it == AgentStreamEvent.PartEnded })
            assertTrue(stream.none { it is AgentStreamEvent.ToolCallStarted || it is AgentStreamEvent.ToolStatusChanged })
            val history = host.history()
            assertEquals(listOf(MessagePhase.Commentary, MessagePhase.FinalAnswer), history.filterIsInstance<StableAssistantMessage>().map { it.phase })
            assertEquals("remote", history.filterIsInstance<StableAcpToolCall>().single().toolCallId)
        }
    }

    @Test
    fun commandNormalizationPreservesNonZeroExitAndStripsDecodedNul() = runTest {
        val host = TestHost(acpSettings())
        val wire = ProviderWire(onPrompt = { prompt ->
            update(prompt.sid, """{"sessionUpdate":"tool_call","toolCallId":"cmd","kind":"execute","status":"in_progress","rawInput":{"CommandLine":"printf test","toolSummary":"Print\ntext\u0000"}}""")
            update(prompt.sid, """{"sessionUpdate":"tool_call_update","toolCallId":"cmd","status":"completed","rawOutput":{"stdout":"a\u0000b\\u0000","stderr":"permission denied","message":"Spawn failed","error":{"code":"EACCES"},"exit_code":7}}""")
            answer(prompt, "Done")
        })
        withProvider(host, { wire }) { provider ->
            request(provider, host, host.accept(user("Run command")))
            val pending = host.history().filterIsInstance<UnstableSnapshot>().flatMap { it.events }.filterIsInstance<PendingCommandExecution>().single()
            val completed = host.history().filterIsInstance<StableCommandExecution>().single()
            val args = assertIs<StableCommandExecutionAction.ExecCommand>(completed.action).arguments
            assertEquals(pending.callId, completed.callId)
            assertEquals("printf test", args.command)
            assertEquals("Print text", args.name)
            val result = assertIs<StableCommandExecutionResult.Output>(completed.result).value
            assertEquals(7, result.exitCode)
            assertEquals("ab\\u0000\npermission denied\nSpawn failed\n{\"code\":\"EACCES\"}", result.output)
        }
    }

    @Test
    fun editUsesStandardDiffOrAgyInputsAndFallsBackForUnknownOverwrite() = runTest {
        val host = TestHost(acpSettings())
        val wire = ProviderWire(onPrompt = { prompt ->
            update(prompt.sid, """{"sessionUpdate":"tool_call","toolCallId":"diff","kind":"edit","status":"in_progress","content":[{"type":"diff","path":"/repo/file","oldText":"old\n","newText":"new\n"}]}""")
            update(prompt.sid, """{"sessionUpdate":"tool_call_update","toolCallId":"diff","status":"completed","rawOutput":{}}""")
            update(prompt.sid, """{"sessionUpdate":"tool_call","toolCallId":"edit","name":"edit_file","status":"completed","rawInput":{"Path":"/repo/file","Edits":[{"Target":"new","Replacement":"first"},{"Target":"second","Replacement":""}]}}""")
            update(prompt.sid, """{"sessionUpdate":"tool_call","toolCallId":"write","name":"write_file","status":"completed","rawInput":{"Path":"/repo/new","Content":"hello\n","Overwrite":false}}""")
            update(prompt.sid, """{"sessionUpdate":"tool_call","toolCallId":"overwrite","name":"write_file","status":"completed","rawInput":{"Path":"/repo/file","Content":"replacement\n","Overwrite":true}}""")
            answer(prompt, "Done")
        })
        withProvider(host, { wire }) { provider ->
            request(provider, host, host.accept(user("Edit files")))
            val pending = host.history().filterIsInstance<UnstableSnapshot>().flatMap { it.events }.filterIsInstance<PendingPatch>().single()
            val patches = host.history().filterIsInstance<StablePatch>().associateBy { it.callId }
            assertEquals(pending.diff, patches.getValue("diff").diff)
            val standard = assertIs<UpdateFileHunk>(pending.diff.hunks.single()).chunks.single()
            assertEquals(listOf("old"), standard.oldLines)
            assertEquals(listOf("new"), standard.newLines)
            val edits = assertIs<UpdateFileHunk>(patches.getValue("edit").diff.hunks.single()).chunks
            assertEquals(listOf(listOf("first"), emptyList()), edits.map { it.newLines })
            assertEquals("hello\n", assertIs<AddFileHunk>(patches.getValue("write").diff.hunks.single()).contents)
            assertTrue(patches.values.all { it.result is StablePatchToolExecutionResult.Success })
            assertEquals("overwrite", host.history().filterIsInstance<StableAcpToolCall>().single().toolCallId)
        }
    }

    @Test
    fun invalidNativePatchDiagnosticStaysInProjectedSummary() = runTest {
        val host = TestHost(acpSettings())
        val wire = ProviderWire(onPrompt = { prompt ->
            update(prompt.sid, """{"sessionUpdate":"tool_call","toolCallId":"bad","kind":"edit","status":"completed","content":[{"type":"diff","path":"/repo/file","oldText":"old\r\n","newText":"new\r\n"}]}""")
            answer(prompt, "Done")
        })
        withProvider(host, { wire }) { provider ->
            request(provider, host, host.accept(user("Edit")))
            val call = host.history().filterIsInstance<StableAcpToolCall>().single()
            assertEquals("bad", call.toolCallId)
            assertTrue("CR or CRLF line endings" in call.summary.orEmpty(), call.summary)
            assertTrue(call.content.orEmpty().isNotEmpty())
        }
    }

    @Test
    fun nativePlanAndUpdateStepsProjectTerminalStatesAndKeepActivePlanInSettings() = runTest {
        val host = TestHost(acpSettings())
        val wire = ProviderWire(onPrompt = { prompt ->
            update(prompt.sid, """{"sessionUpdate":"plan","entries":[{"content":"Build","status":"in_progress"},{"content":"Optional","status":"skipped"}]}""")
            update(prompt.sid, """{"sessionUpdate":"tool_call","toolCallId":"steps","name":"update_steps","status":"in_progress","rawInput":{"steps":[{"title":"Build","status":"failed"},{"title":"Optional","status":"skipped"},{"title":"Verify","status":"pending"}]}}""")
            update(prompt.sid, """{"sessionUpdate":"tool_call_update","toolCallId":"steps","status":"completed"}""")
            answer(prompt, "Done")
        })
        withProvider(host, { wire }) { provider ->
            request(provider, host, host.accept(user("Make a plan")))
            val pending = host.history().filterIsInstance<UnstableSnapshot>().flatMap { it.events }.filterIsInstance<PendingPlanUpdate>().single()
            val plans = host.history().filterIsInstance<StablePlanUpdate>()
            assertEquals(2, plans.size)
            assertEquals(listOf(StepStatus.InProgress, StepStatus.Completed), plans.first().arguments.plan.map { it.status })
            val tool = plans.last()
            assertEquals("steps", tool.callId)
            assertEquals(pending.arguments, tool.arguments)
            assertEquals(listOf(StepStatus.Completed, StepStatus.Completed, StepStatus.Pending), tool.arguments.plan.map { it.status })
            assertEquals("Build: failed\nOptional: skipped", tool.arguments.explanation)
            assertEquals(tool.arguments, host.settings().plan)
        }
    }

    @Test
    fun searchProjectsItsQueryAndFallbackKeepsStandardPayloadsInPendingAndStableRecords() = runTest {
        val host = TestHost(acpSettings())
        val wire = ProviderWire(onPrompt = { prompt ->
            update(prompt.sid, """{"sessionUpdate":"tool_call","toolCallId":"search","kind":"search","status":"completed","rawInput":{"Query":"Kotlin coroutines"}}""")
            update(prompt.sid, """{"sessionUpdate":"tool_call","toolCallId":"unknown-search","kind":"search","status":"in_progress","content":[{"type":"terminal","terminalId":"term"},{"type":"content","content":{"type":"text","text":"some\u0000 text"}}],"locations":[{"path":"/a\u0000/b","line":7}]}""")
            update(prompt.sid, """{"sessionUpdate":"tool_call_update","toolCallId":"unknown-search","status":"completed","rawOutput":{"nest":[{"a\u0000b":"c\u0000d","bool":true,"number":9,"empty":null}]}}""")
            answer(prompt, "Done")
        })
        withProvider(host, { wire }) { provider ->
            request(provider, host, host.accept(user("Search docs")))
            val search = host.history().filterIsInstance<StableWebSearchCall>().single()
            assertEquals("Kotlin coroutines", assertIs<WebSearchAction.Search>(search.item.action).query)
            val pending = host.history().filterIsInstance<UnstableSnapshot>().flatMap { it.events }.filterIsInstance<PendingAcpToolCall>().single()
            val fallback = host.history().filterIsInstance<StableAcpToolCall>().single()
            assertEquals("unknown-search", fallback.toolCallId)
            assertEquals(pending.content, fallback.content)
            assertEquals(pending.locations, fallback.locations)
            assertEquals("/a/b", fallback.locations?.single()?.jsonObject?.get("path")?.jsonPrimitive?.content)
            assertTrue("some text" in pending.content.toString())
            assertEquals("""{"nest":[{"ab":"cd","bool":true,"number":9,"empty":null}]}""", fallback.rawOutput.toString())
        }
    }

    @Test
    fun nonNormalStopReasonsAreObservedWithoutMakingPartialTextFinal() = runTest {
        for (reason in listOf("max_tokens", "max_turn_requests", "refusal")) {
            val host = TestHost(acpSettings())
            val wire = ProviderWire(onPrompt = { prompt ->
                update(prompt.sid, """{"sessionUpdate":"agent_message_chunk","content":{"text":"Partial answer"}}""")
                complete(prompt, reason)
            })
            withProvider(host, { wire }) { provider ->
                assertEquals(RequestFinish.Finish, request(provider, host, host.accept(user("Answer"))))
                assertTrue(host.history().filterIsInstance<StableError>().single().message.contains(reason))
                val partial = host.history().filterIsInstance<StableAssistantMessage>().single()
                assertEquals(MessagePhase.Commentary, partial.phase)
                assertEquals(listOf(ContentItem.OutputText("Partial answer")), partial.content)
            }
        }
    }

    @Test
    fun knownAgyQuotaNoticeIsTaggedAfterChunksAreAssembled() = runTest {
        val host = TestHost(acpSettings())
        val wire = ProviderWire(onPrompt = { prompt ->
            update(prompt.sid, """{"sessionUpdate":"agent_message_chunk","content":{"text":"⚠ 5-hour third-"}}""")
            answer(prompt, "party usage limit reached. Try again later.")
        })
        withProvider(host, { wire }, command = "agy") { provider ->
            request(provider, host, host.accept(user("Work")))
            val notice = host.history().filterIsInstance<StableAssistantMessage>().single()
            assertEquals("quota_limit", notice.alertKind)
            assertEquals(listOf(ContentItem.OutputText("⚠ 5-hour third-party usage limit reached. Try again later.")), notice.content)
        }
    }

    @Test
    fun userRequestedResumeUsesNeutralPromptAndFreshInputIsNotPrefixed() = runTest {
        val host = seededHost("ext-live")
        val wire = ProviderWire(onPrompt = { answer(it, "Done") })
        withProvider(host, { wire }) { provider ->
            request(provider, host, host.accept().copy(resumeReason = ResumeReason.UserRequested))
            assertEquals(listOf("Please continue where you left off and review the latest session state."), wire.prompts.receive().texts)
            assertEquals(AcpRecoveryContinuationPrompt, AcpLlmProvider.continuationPrompt())
            request(provider, host, host.accept(user("New task")).copy(resumeReason = ResumeReason.UserRequested))
            assertEquals(listOf("New task"), wire.prompts.receive().texts)
        }
    }

    @Test
    fun configOptionPersistsTheConfirmedValueAndUpdatesObservation() = runTest {
        val host = seededHost("ext-live")
        val wire = ProviderWire()
        withProvider(host, { wire }) { _ ->
            val key = host.bridgeKey()
            val options = setConfigOption(key, "model", "requested")
            assertEquals("confirmed", options.single().currentValue)
            val current = assertIs<AgentRunnerSettings.Acp>(host.settings().runner)
            assertEquals(mapOf("model" to "confirmed"), current.providerConfig.configOverrides)
            assertEquals("ext-live", host.externalId())
            assertEquals(options, current.lastKnownConfigOptions)
            assertEquals(options, observeConfigOptions(key).first())
            val index = host.storage.latestIndex()
            setConfigOption(key, "model", "requested")
            assertEquals(index, host.storage.latestIndex())
        }
    }

    @Test
    fun attachAndConfigNotificationPersistSessionObservationWithoutInventingOverrides() = runTest {
        val host = seededHost("ext-live")
        val wire = ProviderWire(openConfigValue = "default-model")
        withProvider(host, { wire }) { provider ->
            val running = async { request(provider, host, host.accept(user("Work"))) }
            val prompt = wire.prompts.receive()
            assertEquals("default-model", assertIs<AgentRunnerSettings.Acp>(host.settings().runner).lastKnownConfigOptions.single().currentValue)
            wire.update(prompt.sid, """{"sessionUpdate":"config_option_update","configOptions":[{"id":"model","currentValue":"remote-model","options":[]}]}""")
            runCurrent()
            val settings = assertIs<AgentRunnerSettings.Acp>(host.settings().runner)
            assertEquals("remote-model", settings.lastKnownConfigOptions.single().currentValue)
            assertTrue(settings.providerConfig.configOverrides.isEmpty())
            val key = host.bridgeKey()
            assertEquals("remote-model", observeConfigOptions(key).first().single().currentValue)
            assertFailsWith<IllegalStateException> {
                setConfigOption(key.copy(cwd = key.cwd.copy(path = "/wrong-binding")), "model", "requested")
            }
            val observed = setConfigOption(key, "model", "requested")
            assertEquals("confirmed", observed.single().currentValue)
            assertEquals(observed, observeConfigOptions(key).first())
            assertFalse(running.isCompleted)
            wire.answer(prompt, "Done")
            running.await()
            assertEquals(observed, assertIs<AgentRunnerSettings.Acp>(host.settings().runner).lastKnownConfigOptions)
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
    fun offlineRegistryShowsSavedOptionsButNeverPersistsAnUnconfirmedChange() = runTest {
        val host = seededHost("ext-live")
        val saved = AcpConfigOption(id = "model", name = "Model", currentValue = "saved")
        val settings = host.settings()
        host.storage.commit(listOf(settings.copy(
            runner = (settings.runner as AgentRunnerSettings.Acp).copy(lastKnownConfigOptions = listOf(saved)),
        )))
        withProvider(host, { error("Offline config must not attach") }, online = { false }) { _ ->
            val key = host.bridgeKey()
            val before = host.currentFrontier()
            assertEquals(listOf(saved), observeConfigOptions(key).first())
            assertFailsWith<AcpEnvironmentOfflineException> { setConfigOption(key, "model", "new") }
            assertEquals(before, host.currentFrontier())
            assertEquals(listOf(saved), observeConfigOptions(key).first())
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

private fun acpSettings() = KodexAgentSettings(
    cwd = AgentCwd("env-1", "/repo"),
    runner = AgentRunnerSettings.Acp(AgentProviderConfig.Acp("acp")),
)

private suspend fun seededHost(externalId: String) = TestHost(acpSettings()).also { it.seedContinuation(externalId) }

private fun user(text: String) = StableUserMessage(listOf(ContentItem.InputText(text)))
private fun assistant(text: String) = StableAssistantMessage(listOf(ContentItem.OutputText(text)), phase = MessagePhase.FinalAnswer)

private suspend fun request(provider: AcpLlmProvider, host: TestHost, turn: ProviderTurn): RequestFinish =
    provider.requestLlm(host, turn) { error("ACP must not resolve the Responses prefix") }

private suspend fun compact(provider: AcpLlmProvider, host: TestHost): Int =
    provider.compact(host, host.accept(), CompactionTrigger.Manual, CompactionReason.UserRequested, CompactionPhase.MidTurn)

private suspend fun TestScope.withProvider(
    host: TestHost,
    transport: () -> ProviderWire,
    online: () -> Boolean = { true },
    command: String = "test-acp",
    generation: () -> Long = { 1L },
    idleTtl: Duration = 60.seconds,
    block: suspend DefaultAcpBridgeRegistry.(AcpLlmProvider) -> Unit,
) {
    val env = object : AcpEnvironmentBridgeProvider {
        private fun descriptor() = AcpEnvironmentDescriptor("env-1", "Dev", online(), agyAcp = true, generation = generation())
        override fun listAcpEnvironments() = listOf(descriptor())
        override fun resolveEnvironmentByName(name: String) = descriptor().takeIf { it.displayName == name }
        override fun resolveEnvironmentById(environmentId: String) = descriptor().takeIf { it.environmentId == environmentId }
        override suspend fun openTransport(environmentId: String, command: String, args: List<String>, agentId: AgentId?) =
            generation() to transport()
        override suspend fun openTransport(
            environmentId: String,
            command: String,
            args: List<String>,
            agentId: AgentId,
            invocationId: String,
        ) = generation() to transport().also { it.invocationId = invocationId }
    }
    val service = AcpClientConfigService(backgroundScope, InMemoryAcpClientConfigStore(), env)
    service.upsertClientConfig("acp", "ACP", "env-1", command, emptyList(), emptyMap())
    val registry = DefaultAcpBridgeRegistry(
        backgroundScope, service, env, storageForAgent = { host.storage },
        injectKodexSystemPrompt = false, idleTtl = idleTtl,
    )
    try {
        registry.block(AcpLlmProvider(AgentId(1), registry))
    } finally {
        registry.close()
    }
}

private class TestHost(initial: KodexAgentSettings) : ProviderHost {
    override val storage: MutableKodexAgentStorage = InMemoryKodexAgentStorage(initial, AgentId(1))
    val outputs = mutableListOf<List<AgentStreamEvent>>()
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

    override suspend fun <T> withStreamingOutput(
        expected: MainTrackFrontier,
        block: suspend ProviderStreamSink.() -> T,
    ): T {
        assertEquals(currentFrontier(), expected)
        val events = mutableListOf<AgentStreamEvent>()
        outputs.add(events)
        return block(ProviderStreamSink { events.add(it) })
    }

    override suspend fun currentFrontier(): MainTrackFrontier = storage.currentMainTrackFrontier()

    override suspend fun commit(expected: MainTrackFrontier, commits: List<AgentCommit>): Int =
        storage.commitIfAt(expected.revertClock, expected.turnClock, expected.mainTrackIndex, commits)

    override suspend fun settlePending(pending: PendingRecord, completed: AgentCommit.CompletedTool?): Int =
        currentFrontier().let { storage.settlePendingIfAt(it.revertClock, it.turnClock, pending, completed) }

    override suspend fun createAskUser(questions: RequestUserInputArgs, deliveryMode: AskUserDeliveryMode): AskUserEntry =
        storage.createAskUser(questions, deliveryMode = deliveryMode)

    suspend fun accept(vararg inputs: AgentCommit.Steerable): ProviderTurn {
        val before = storage.beginTurn().second.mainTrackIndex
        if (inputs.isNotEmpty()) storage.commit(inputs.toList())
        return ProviderTurn(inputs.toList(), before)
    }

    suspend fun settings() = storage.getSettingsAt(storage.latestIndex())
    suspend fun seedContinuation(id: String) {
        val settings = settings()
        val config = assertIs<AgentRunnerSettings.Acp>(settings.runner).providerConfig
        storage.commit(listOf(StableContinuation(ContinuationCursor.Acp(config.clientConfigId, settings.cwd, id), storage.cacheNonce())))
    }
    suspend fun bridgeKey() = settings().let {
        AcpBridgeKey(AgentId(1), it.cwd, (it.runner as AgentRunnerSettings.Acp).providerConfig.clientConfigId)
    }
    suspend fun externalId() = storage.activeAcpContinuation(settings(), currentFrontier())?.externalSessionId
    suspend fun history() = storage.getCommitsIn(0..storage.latestIndex(), AgentCommitType.All).map { it.commit }
}

private suspend fun MutableKodexAgentStorage.commit(commits: List<AgentCommit>): Int =
    currentMainTrackFrontier().let { commitIfAt(it.revertClock, it.turnClock, it.mainTrackIndex, commits) }

private class ProviderWire(
    private val createdSessionId: String = "ext-created",
    private val advertiseCompact: Boolean = false,
    private val resumeMissing: Boolean = false,
    private val supportsAppend: Boolean = false,
    private val openConfigValue: String? = null,
    private val beforeNew: () -> Unit = {},
    private val onCancel: suspend () -> Unit = {},
    private val onPrompt: suspend ProviderWire.(Prompt) -> Unit = {},
) : AcpTransport {
    data class Prompt(val id: JsonElement, val sid: String, val texts: List<String>)

    private val incoming = Channel<String>(Channel.UNLIMITED)
    val prompts = Channel<Prompt>(Channel.UNLIMITED)
    val methods = mutableListOf<String>()
    val newSessionParams = mutableListOf<JsonObject>()
    val cancellations = mutableListOf<String>()
    var invocationId: String? = null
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
                if (method == "session/new") {
                    newSessionParams += params
                    beforeNew()
                }
                else if (resumeMissing) return fail(id, "Session not found")
                if (advertiseCompact) {
                    update(sid, """{"sessionUpdate":"available_commands_update","availableCommands":[{"name":"compact"}]}""")
                }
                reply(id, buildJsonObject {
                    put("sessionId", sid)
                    if (openConfigValue != null) put("configOptions", parse(
                        """{"configOptions":[{"id":"model","currentValue":"$openConfigValue","options":[]}]}""",
                    ).getValue("configOptions"))
                })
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
            "initialize" -> reply(id, if (supportsAppend) parse(
                """{"agentCapabilities":{"sessionCapabilities":{"systemPrompt":{"append":true}}}}""",
            ) else buildJsonObject {})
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

    suspend fun fail(id: JsonElement, message: String, data: JsonElement? = null) = send(buildJsonObject {
        put("id", id)
        put("error", buildJsonObject {
            put("code", -32000)
            put("message", message)
            data?.let { put("data", it) }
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

    fun exit(failure: Throwable) {
        isOpen = false
        incoming.close(failure)
    }

    override fun close() {
        isOpen = false
        incoming.close()
        prompts.close()
    }
}
