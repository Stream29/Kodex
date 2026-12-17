package io.github.stream29.kodex.acp.backend

import io.github.stream29.kodex.agentruntime.contract.RecoverableTurnInterruptionException
import io.github.stream29.kodex.agentstate.contract.AgentState
import io.github.stream29.kodex.agentstate.contract.RequestFinish
import io.github.stream29.kodex.agentstate.contract.SwitchLlmRequest
import io.github.stream29.kodex.agentstate.contract.SwitchReplayInput
import io.github.stream29.kodex.agentstate.contract.SwitchReplaySelection
import io.github.stream29.kodex.agentstate.contract.getStateAt
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCommitType
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentProviderConfig
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentRunnerSettings
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.ContinuationCursor
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.KodexAgentSettings
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.LlmRequestMeta
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableAcpToolCall
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableAssistantMessage
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableContextCompaction
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableContinuation
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableContinuationInvalid
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableError
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableSpawnTerminal
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableSpawnTerminalResult
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableSummaryCompaction
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableUserMessage
import io.github.stream29.kodex.agentstorage.contract.MainTrackFrontierMismatchException
import io.github.stream29.kodex.agentstorage.contract.RevertClock
import io.github.stream29.kodex.agentstorage.contract.RevertClockMismatchException
import io.github.stream29.kodex.agentstorage.contract.getCommitsIn
import io.github.stream29.kodex.agentturn.contract.ResumeReason
import io.github.stream29.kodex.openai.MessagePhase
import io.github.stream29.kodex.openai.OpenAiModelId
import io.github.stream29.kodex.openai.RequestUserInputMode
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.yield
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds

@OptIn(ExperimentalCoroutinesApi::class)
class AcpLlmProviderCompactionContinuationTest {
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
                StableContinuation(
                    ContinuationCursor.Acp("acp", host.settings().cwd, "ext-existing", lastDispatchedCommitIndex = 0),
                    host.storage.cacheNonce(),
                ),
                batch.filterIsInstance<StableContinuation>().single(),
            )
            assertEquals(1L, batch.filterIsInstance<KodexAgentSettings>().single().windowNumber)
            assertTrue(batch.any { it is StableSummaryCompaction })
            assertTrue(host.history().none { it is StableError || it is StableAssistantMessage })
        }
    }

    @Test
    fun sameTurnCompactionFrontierConflictIsRecordedAndPropagated() = runTest {
        val host = seededHost("ext-existing")
        val wire = ProviderWire(advertiseCompact = true)
        withProvider(host, { wire }) { provider ->
            val running = async { assertFailsWith<MainTrackFrontierMismatchException> { compact(provider, host) } }
            val prompt = wire.prompts.receive()
            val expected = host.currentFrontier()
            val renamed = host.storage.commit(listOf(host.settings().copy(name = "Renamed")))
            wire.complete(prompt, "end_turn")

            val failure = running.await()
            assertEquals(expected.turnClock, failure.actual.turnClock)
            assertEquals(renamed, failure.actual.mainTrackIndex)
            assertEquals("Renamed", host.settings().name)
            assertTrue(host.history().none { it is StableSummaryCompaction || it is StableError })
        }
    }

    @Test
    fun abandonedCompactionOmitsStableErrorForTurnAndRevertClockChanges() = runTest {
        for (revert in listOf(false, true)) {
            val host = seededHost("ext-existing")
            val wire = ProviderWire(advertiseCompact = true)
            withProvider(host, { wire }) { provider ->
                val running = async { assertFailsWith<IllegalStateException> { compact(provider, host) } }
                val prompt = wire.prompts.receive()
                val frontier = host.currentFrontier()
                if (revert) {
                    host.storage.revertTo(frontier.revertClock, frontier.turnClock, frontier.mainTrackIndex)
                } else {
                    host.storage.beginTurn()
                }
                val head = host.storage.currentHead()
                wire.complete(prompt, "end_turn")

                val failure = running.await()
                if (revert) {
                    assertIs<RevertClockMismatchException>(failure)
                } else {
                    assertEquals(frontier.turnClock, assertIs<MainTrackFrontierMismatchException>(failure).expectedTurnClock)
                }
                assertEquals(head, host.storage.currentHead())
                assertTrue(host.history().none { it is StableSummaryCompaction || it is StableError })
            }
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
            assertEquals(renderAcpHistoryReadInstruction(AgentId(1), 4, RevertClock(1L)), next.texts.first())
            assertContains(next.texts.first(), "Continue from the recorded state in the conversation's language")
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
            assertEquals(listOf(renderAcpHistoryReadInstruction(AgentId(1), 2, RevertClock(1L)), "Continue"), prompt.texts)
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
            val beforeNext = host.currentFrontier()
            request(provider, host, host.accept(user("Next input")))
            assertEquals(
                listOf(
                    renderAcpHistoryReadInstruction(AgentId(1), beforeNext.mainTrackIndex, beforeNext.revertClock),
                    "Next input",
                ),
                newWire.prompts.receive().texts,
            )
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
            assertEquals(false, (AcpSwitchCodec.validateReplay(SwitchReplayInput(history), target, targetSettings, nativeCheckpointProviderId = "source") as SwitchReplaySelection).continuationReused)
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
            assertEquals(renderAcpHistoryReadInstruction(AgentId(1), 3, RevertClock(1L)), prompt.texts.first())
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
        host.storage.commit(listOf(assistant("Earlier answer")))
        val wire = ProviderWire(supportsAppend = true, onPrompt = { answer(it, "Done") })
        withProvider(host, { wire }, injectKodexSystemPrompt = true) { provider ->
            request(provider, host, host.accept(user("The actual next task")))
            val args = wire.newSessionParams.single()
            val append = args.getValue("systemPrompt").jsonObject
            assertEquals("append", append.getValue("mode").jsonPrimitive.content)
            val appendText = append.getValue("content").jsonArray.single().jsonObject.getValue("text").jsonPrimitive.content
            assertContains(appendText, renderAcpHistoryReadInstruction(AgentId(1), 2, RevertClock(1L)))
            assertFalse("Earlier private input" in append.toString())
            val promptTexts = wire.prompts.receive().texts
            assertEquals("The actual next task", promptTexts.last())
            assertTrue(promptTexts.none { "kodex agent sql" in it })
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
    fun missingExternalSessionRebuildsFromDurableHistoryWithContinuation() = runTest {
        val host = TestHost(acpSettings())
        host.accept(user("Finish task X"))
        host.seedContinuation("ext-missing")
        val firstWire = ProviderWire(resumeMissing = true)
        val newWire = ProviderWire(createdSessionId = "ext-rebuilt")
        val wires = ArrayDeque(listOf(firstWire, newWire))
        withProvider(host, wires::removeFirst) { provider ->
            val running = async { request(provider, host, host.accept().copy(resumeReason = ResumeReason.RecoveryAfterDisconnect)) }
            val next = newWire.prompts.receive()
            assertEquals("ext-rebuilt", next.sid)
            assertEquals(renderAcpHistoryReadInstruction(AgentId(1), 3, RevertClock(1L)), next.texts.first())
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
    fun completionRecoveryDeliversTheSharedPromptAndSealsAfterOnlyTheShellCall() = runTest {
        val promptText = renderAcpSubagentCompletionRequiredPrompt(RequestUserInputMode.AskUser)
        assertContains(promptText, "`kodex agent complete --success`")
        assertContains(promptText, "`kodex agent complete --failure --reason \"<reason>\"`")
        assertContains(promptText, "`kodex event await --timeout <sec>`")
        assertContains(promptText, "`kodex ask create --wait`")
        for (rebuild in listOf(false, true)) {
            val host = TestHost(acpSettings())
            val liveWire = ProviderWire(createdSessionId = "ext-live")
            val missingWire = ProviderWire(resumeMissing = true)
            val rebuiltWire = ProviderWire(createdSessionId = "ext-rebuilt")
            val wires = ArrayDeque(listOf(liveWire, missingWire, rebuiltWire))
            var generation = 1L
            withProvider(host, wires::removeFirst, generation = { generation }) { provider ->
                val input = user("Do the delegated work")
                val initial = async { request(provider, host, host.accept(input)) }
                val first = liveWire.prompts.receive()
                assertEquals(listOf("Do the delegated work"), first.texts)
                liveWire.answer(first, "Full final reply")
                assertEquals(RequestFinish.Finish, initial.await())
                assertEquals(listOf(assistant("Full final reply")), host.history().filterIsInstance<StableAssistantMessage>())

                if (rebuild) {
                    onEnvironmentDisconnected("env-1", generation)
                    generation++
                }
                val recovery = async {
                    request(provider, host, host.accept().copy(resumeReason = ResumeReason.SubagentCompletionRequired))
                }
                val wire = if (rebuild) rebuiltWire else liveWire
                val next = wire.prompts.receive()
                if (rebuild) {
                    assertEquals(listOf("initialize", "session/resume", "session/load"), missingWire.methods)
                    assertEquals("ext-rebuilt", next.sid)
                    assertEquals(listOf(renderAcpHistoryReadInstruction(AgentId(1), 4, RevertClock(1L)), promptText), next.texts)
                } else {
                    assertEquals(first.sid, next.sid)
                    assertEquals(listOf(promptText), next.texts)
                }
                wire.update(next.sid, """
                    {"sessionUpdate":"tool_call","toolCallId":"complete","name":"run_command","status":"completed",
                     "rawInput":{"CommandLine":"kodex agent complete --success"},"rawOutput":{"exit_code":0}}
                """.trimIndent())
                wire.complete(next, "end_turn")
                assertEquals(RequestFinish.Finish, recovery.await())

                val history = host.history()
                val shell = history.filterIsInstance<StableSpawnTerminal>().single()
                assertEquals("kodex agent complete --success", shell.arguments.cmd)
                assertEquals(0, assertIs<StableSpawnTerminalResult.Output>(shell.result).value.exitCode)
                assertEquals(
                    listOf(assistant("Full final reply"), StableAssistantMessage(emptyList(), phase = MessagePhase.FinalAnswer)),
                    history.filterIsInstance<StableAssistantMessage>(),
                )
                assertEquals(listOf(input), history.filterIsInstance<StableUserMessage>())
                assertTrue(history.none { it is StableError })
                val frontier = host.currentFrontier()
                assertEquals(AgentState.Completed.Success, host.storage.getStateAt(frontier.revertClock, frontier.mainTrackIndex))
            }
        }
    }

    @Test
    fun unsampleableTurnsAreSkippedWithoutOpeningABridgeOrWritingHistory() = runTest {
        for (scenario in listOf("unrenderable input", "no main-track commit", "settings-only history")) {
            val host = TestHost(acpSettings())
            val turn = when (scenario) {
                "unrenderable input" -> host.accept(user(""))
                "no main-track commit" -> {
                    val frontier = host.currentFrontier()
                    host.storage.revertTo(frontier.revertClock, frontier.turnClock, -1)
                    assertEquals(-1, host.currentFrontier().mainTrackIndex)
                    host.accept()
                }
                else -> {
                    assertTrue(host.currentFrontier().mainTrackIndex >= 0)
                    host.accept()
                }
            }
            val before = host.storage.currentHead()
            withProvider(host, { error("Skipped turn opened a bridge: $scenario") }) { provider ->
                assertEquals(RequestFinish.Skipped, request(provider, host, turn), scenario)
            }
            assertEquals(before, host.storage.currentHead(), scenario)
            assertTrue(host.outputs.isEmpty(), scenario)
        }
    }

    @Test
    fun userRequestedResumeUsesNeutralPromptAndFreshInputIsNotPrefixed() = runTest {
        val host = seededHost("ext-live")
        val wire = ProviderWire(onPrompt = { answer(it, "Done") })
        withProvider(host, { wire }) { provider ->
            request(provider, host, host.accept().copy(resumeReason = ResumeReason.UserRequested))
            assertEquals(
                listOf("Continue where you left off in the conversation's language and review the latest session state."),
                wire.prompts.receive().texts,
            )
            assertEquals(AcpRecoveryContinuationPrompt, AcpLlmProvider.continuationPrompt())
            request(provider, host, host.accept(user("New task")).copy(resumeReason = ResumeReason.UserRequested))
            assertEquals(listOf("New task"), wire.prompts.receive().texts)
        }
    }

    @Test
    fun queuedCompactionUsesUpdatedLaunchConfigAndPreservesExternalMissingVersusOrdinaryResumeFailure() = runTest {
        // 1) Queued compaction waits behind promptMutex, reads K_B inside the lock (after K edit), and switches transport.
        run {
            val host = seededHost("ext-live")
            val opened = mutableListOf<Pair<String, List<String>>>()
            val wireA = ProviderWire(advertiseCompact = true, onPrompt = { answer(it, "Done A") })
            val wireB = ProviderWire(advertiseCompact = true, onPrompt = { prompt ->
                if (prompt.texts == listOf("/compact")) complete(prompt, "end_turn")
            })
            val wires = ArrayDeque(listOf(wireA, wireB))
            lateinit var configService: AcpClientConfigService
            withProvider(
                host,
                wires::removeFirst,
                command = "cmd-a",
                args = listOf("--a"),
                onOpenTransport = { cmd, args -> opened += cmd to args },
                onServiceReady = { configService = it },
            ) { provider ->
                // Attach wireA cleanly first.
                assertEquals(RequestFinish.Finish, request(provider, host, host.accept(user("Work on A"))))
                assertEquals(listOf("cmd-a" to listOf("--a")), opened)
                assertTrue(wireA.isOpen)

                // Hold promptMutex, queue compaction while K_A is still active, then edit K to K_B before releasing lock.
                val lockHeld = CompletableDeferred<Unit>()
                val releaseLock = CompletableDeferred<Unit>()
                val holder = async {
                    withBridge(host.bridgeKey()) { _, _ ->
                        lockHeld.complete(Unit)
                        releaseLock.await()
                    }
                }
                lockHeld.await()
                val queuedCompact = async { compact(provider, host) }
                runCurrent()
                assertFalse(queuedCompact.isCompleted)
                configService.upsertClientConfig("acp", "B", "env-1", "cmd-b", listOf("--b"), emptyMap())
                assertEquals(listOf("cmd-a" to listOf("--a")), opened)

                releaseLock.complete(Unit)
                holder.await()
                queuedCompact.await()
                assertFalse(wireA.isOpen)
                assertTrue(wireB.isOpen)
                assertEquals(listOf("cmd-a" to listOf("--a"), "cmd-b" to listOf("--b")), opened)
                assertEquals("ext-live", host.externalId())
            }
        }

        // 2) ExternalMissing on new launch config invalidates cursor and rebuilds with history instruction + new defaults.
        run {
            val host = seededHost("ext-stale")
            val firstWire = ProviderWire(resumeMissing = true)
            val rebuiltWire = ProviderWire(
                createdSessionId = "ext-rebuilt",
                openConfigValue = "initial",
                onPrompt = { answer(it, "Rebuilt") },
            )
            val wires = ArrayDeque(listOf(firstWire, rebuiltWire))
            lateinit var configService: AcpClientConfigService
            withProvider(
                host,
                wires::removeFirst,
                command = "cmd-a",
                onServiceReady = { configService = it },
            ) { provider ->
                configService.upsertClientConfig("acp", "B", "env-1", "cmd-b", listOf("--new"), mapOf("model" to "confirmed"))
                assertEquals(RequestFinish.Finish, request(provider, host, host.accept(user("Continue after edit"))))
                assertEquals("ext-rebuilt", host.externalId())
                assertTrue(host.history().any { it is StableContinuationInvalid && it.reason == "external_session_missing" })
                assertEquals(listOf("initialize", "session/resume", "session/load"), firstWire.methods)
                assertTrue("session/new" in rebuiltWire.methods)
                assertTrue("session/set_config_option" in rebuiltWire.methods)
            }
        }

        // 3) Ordinary non-missing resume failure on new launch config propagates without dropping cursor or sending prompt.
        run {
            val host = seededHost("ext-keep")
            val wireDenied = ProviderWire(resumeErrorMessage = "Permission denied")
            lateinit var configService: AcpClientConfigService
            withProvider(
                host,
                { wireDenied },
                command = "cmd-a",
                onServiceReady = { configService = it },
            ) { provider ->
                configService.upsertClientConfig("acp", "B", "env-1", "cmd-b", listOf("--strict"), emptyMap())
                assertFailsWith<AcpRpcException> {
                    request(provider, host, host.accept(user("Should not drop cursor")))
                }
                assertEquals("ext-keep", host.externalId())
                assertTrue(wireDenied.prompts.tryReceive().isFailure)
                assertTrue(host.history().none { it is StableContinuationInvalid })
            }
        }
    }

    @Test
    fun agyNativeCompactRecoversOnceFromEmptyCatalogIgnoresOrdinarySteerAndRejectsUnconfirmedModel() = runTest {
        // 1) Attempt 1 empty catalog -> Attempt 2 healthy -> runs native /compact, preserves cursor & watermark,
        // and does NOT let a leading ordinary Steer preempt an already-claimed compact.
        run {
            val host = seededHost("ext-agy-compact", lastDispatchedCommitIndex = 0)
            host.accept(user("Keep history"))
            host.leading = user("Queued ordinary steer must not preempt claimed compact")
            val w1 = ProviderWire(advertiseCompact = true, openConfigOptionsJson = """{"configOptions":[]}""")
            val w2 = ProviderWire(
                advertiseCompact = true,
                openConfigOptionsJson = HealthyAgyConfigOptionsJson,
                onPrompt = { prompt ->
                    update(prompt.sid, """{"sessionUpdate":"usage_update","used":88,"size":1000}""")
                    complete(prompt, "end_turn")
                },
            )
            val wires = ArrayDeque(listOf(w1, w2))
            withProvider(host, wires::removeFirst, command = "agy") { provider ->
                val index = compact(provider, host)
                assertFalse(w1.isOpen)
                assertTrue(w2.isOpen)
                assertNotEquals(assertNotNull(w1.invocationId), assertNotNull(w2.invocationId))
                assertTrue(w1.prompts.tryReceive().isFailure)
                val prompt = w2.prompts.receive()
                assertEquals("ext-agy-compact", prompt.sid)
                assertEquals(listOf("/compact"), prompt.texts)
                assertEquals("ext-agy-compact", host.externalId())
                val batch = host.storage.getCommitsIn(index..index, AgentCommitType.All).map { it.commit }
                assertEquals(
                    StableContinuation(
                        ContinuationCursor.Acp("acp", host.settings().cwd, "ext-agy-compact", lastDispatchedCommitIndex = 0),
                        host.storage.cacheNonce(),
                    ),
                    batch.filterIsInstance<StableContinuation>().single(),
                )
                assertTrue(host.history().none { it is StableError || it is StableAssistantMessage })
            }
        }

        // 2) Consecutive empty catalog during compact stops after 1 extra open and does NOT invalidate cursor.
        run {
            val host = seededHost("ext-agy-keep", lastDispatchedCommitIndex = 0)
            val w1 = ProviderWire(advertiseCompact = true, openConfigOptionsJson = """{"configOptions":[]}""")
            val w2 = ProviderWire(advertiseCompact = true, openConfigOptionsJson = """{"configOptions":[]}""")
            val wires = ArrayDeque(listOf(w1, w2))
            var opens = 0
            withProvider(host, { opens++; wires.removeFirst() }, command = "agy") { provider ->
                assertFailsWith<AcpEmptyModelCatalogException> { compact(provider, host) }
                assertEquals(2, opens)
                assertFalse(w1.isOpen || w2.isOpen)
                assertTrue(w1.prompts.tryReceive().isFailure && w2.prompts.tryReceive().isFailure)
                assertEquals("ext-agy-keep", host.externalId())
                assertTrue(host.history().none { it is StableContinuationInvalid })
            }
        }

        // 3) Healthy catalog with unactivated model refuses to send /compact, does NOT retry, preserves cursor.
        run {
            val host = seededHost("ext-agy-unactivated", lastDispatchedCommitIndex = 0)
            val wire = ProviderWire(
                advertiseCompact = true,
                openConfigOptionsJson = agyCatalogJson(activeModel = "", models = listOf("gemini-pro")),
            )
            var opens = 0
            withProvider(host, { opens++; wire }, command = "agy") { provider ->
                assertFailsWith<AcpConfigOptionRejectedException> { compact(provider, host) }
                assertEquals(1, opens)
                assertTrue(wire.prompts.tryReceive().isFailure)
                assertEquals("ext-agy-unactivated", host.externalId())
                assertTrue(host.history().none { it is StableContinuationInvalid })
            }
        }
    }

    @Test
    fun manualCompactPreservesCursorOnInitializeNotFoundDoesNotRetryPromptInternalErrorAndNeverCallsNewSession() = runTest {
        // 1) initialize returning "Session not found" (even with immediate EOF) during manual compact
        // MUST throw AcpInitializeRejectedException, zero retry, and MUST NOT invalidate the existing cursor.
        run {
            val host = seededHost("ext-compact-keep", lastDispatchedCommitIndex = 0)
            val wire = ProviderWire(
                advertiseCompact = true,
                onInitialize = { id, _ ->
                    fail(id, "Session not found during compact init", code = -32000)
                    finishIncoming()
                    yield()
                    yield()
                    true
                },
            )
            var opens = 0
            withProvider(host, { opens++; wire }, command = "agy") { provider ->
                val thrown: Throwable = assertFailsWith<Exception> { compact(provider, host) }
                assertFalse(thrown is RecoverableTurnInterruptionException)
                val initErr = assertIs<AcpInitializeRejectedException>(thrown)
                assertEquals("resumeSession", initErr.operation)
                assertEquals(1, opens)
                assertEquals(listOf("initialize"), wire.methods)
                assertEquals("ext-compact-keep", host.externalId(), "initialize not-found must NOT drop cursor on compact")
                assertTrue(host.history().none { it is StableContinuationInvalid })
                assertFalse(wire.isOpen)
            }
        }

        // 2) /compact prompt returning -32603 "Failed to start Antigravity conversation" does NOT retry and preserves cursor.
        run {
            val host = seededHost("ext-compact-prompt-err", lastDispatchedCommitIndex = 0)
            val wire = ProviderWire(
                advertiseCompact = true,
                openConfigOptionsJson = HealthyAgyConfigOptionsJson,
                onPrompt = { prompt ->
                    fail(prompt.id, AgySessionNewInternalErrorMessage, code = -32603)
                },
            )
            var opens = 0
            withProvider(host, { opens++; wire }, command = "agy") { provider ->
                val err = assertFailsWith<AcpRpcException> { compact(provider, host) }
                assertEquals("-32603", err.code)
                assertEquals(1, opens)
                assertEquals("ext-compact-prompt-err", host.externalId())
                assertTrue(host.history().none { it is StableContinuationInvalid })
            }
        }

        // 3) Manual compact with no cursor or with ExternalMissing writes summary checkpoint directly and NEVER calls session/new.
        run {
            val noCursorHost = TestHost(acpSettings())
            noCursorHost.accept(user("No cursor history"))
            var opens = 0
            withProvider(noCursorHost, { opens++; ProviderWire() }, command = "agy") { provider ->
                compact(provider, noCursorHost)
                assertEquals(0, opens)
                assertTrue(noCursorHost.history().any { it is StableSummaryCompaction })
            }
        }
        run {
            val missingHost = seededHost("ext-compact-missing", lastDispatchedCommitIndex = 0)
            val wire = ProviderWire(resumeMissing = true)
            var opens = 0
            withProvider(missingHost, { opens++; wire }, command = "agy") { provider ->
                compact(provider, missingHost)
                assertEquals(1, opens)
                assertFalse("session/new" in wire.methods)
                assertNull(missingHost.externalId())
                assertTrue(missingHost.history().any { it is StableSummaryCompaction })
                assertTrue(missingHost.history().any { it is StableContinuationInvalid && it.reason == "external_session_missing" })
            }
        }
    }

    @Test
    fun inPlaceClientConfigEditChangingLaunchKeyMidAttachOrBackoffIsolatesOperationAAndAppliesBOnNextOperation() = runTest {
        // 1) Operation A hits -32603 and enters 100 ms backoff; mid-backoff config B edits args (changes K):
        // A keeps snapshot K_A for its retry, does NOT pollute B's cache, and next operation B retires A's bridge and opens K_B.
        run {
            val host = TestHost(acpSettings())
            val opened = mutableListOf<Pair<String, List<String>>>()
            val w1 = ProviderWire(
                onOpenSession = { method, id, _, _ ->
                    if (method == "session/new") {
                        fail(id, AgySessionNewInternalErrorMessage, code = -32603)
                        true
                    } else {
                        false
                    }
                },
            )
            val w2 = ProviderWire(
                createdSessionId = "ext-op-a",
                openConfigOptionsJson = HealthyAgyConfigOptionsJson,
                onPrompt = { answer(it, "Done under A") },
            )
            val w3 = ProviderWire(
                openConfigOptionsJson = agyCatalogJson(activeModel = "gemini-4-neon", models = listOf("gemini-4-neon")),
                onPrompt = { answer(it, "Done under B") },
            )
            val wires = ArrayDeque(listOf(w1, w2, w3))
            lateinit var configService: AcpClientConfigService
            withProvider(
                host,
                wires::removeFirst,
                command = "agy",
                args = listOf("acp", "--v1"),
                onOpenTransport = { cmd, args -> opened += cmd to args },
                onServiceReady = { configService = it },
            ) { provider ->
                val opA = async { request(provider, host, host.accept(user("Operation A"))) }
                // Wait 30 ms into the 100 ms retry backoff, then edit K in place to B.
                advanceTimeBy(30.milliseconds)
                runCurrent()
                assertEquals(listOf("agy" to listOf("acp", "--v1")), opened)
                assertFalse(w1.isOpen)
                configService.upsertClientConfig("acp", "Agy v2", "env-1", "agy", listOf("acp", "--v2"), emptyMap())
                assertTrue(assertNotNull(configService.getClientConfig("acp")).cachedConfigOptions.isEmpty())

                // Finish remaining 70 ms backoff: A must still reopen with K_A and MUST NOT pollute B's cache.
                advanceTimeBy(70.milliseconds)
                runCurrent()
                assertEquals(RequestFinish.Finish, opA.await())
                assertEquals(
                    listOf("agy" to listOf("acp", "--v1"), "agy" to listOf("acp", "--v1")),
                    opened,
                    "Operation A must remain pinned to its original launch snapshot K_A",
                )
                assertTrue(w2.isOpen)
                assertEquals(listOf("Operation A"), w2.prompts.receive().texts)
                assertTrue(
                    assertNotNull(configService.getClientConfig("acp")).cachedConfigOptions.isEmpty(),
                    "CAS cache write for K_A must not pollute edited config K_B",
                )

                // Next operation reads K_B, retires K_A's bridge, opens K_B, and caches K_B's options.
                assertEquals(RequestFinish.Finish, request(provider, host, host.accept(user("Operation B"))))
                assertFalse(w2.isOpen, "Operation B must not reuse bridge opened under K_A")
                assertTrue(w3.isOpen)
                assertEquals(
                    listOf(
                        "agy" to listOf("acp", "--v1"),
                        "agy" to listOf("acp", "--v1"),
                        "agy" to listOf("acp", "--v2"),
                    ),
                    opened,
                )
                assertEquals("ext-op-a", w3.prompts.receive().sid)
                assertEquals(
                    listOf("gemini-4-neon"),
                    assertNotNull(configService.getClientConfig("acp")).cachedConfigOptions.single().validChoiceValues(),
                )
            }
        }

        // 2) Operation A blocked waiting for session/new reply; mid-attach config B changes command from agy to non-agy codex-acp:
        // A finishes its agy retry using its own snapshot K_A without being polluted, and next operation runs under codex-acp.
        run {
            val host = TestHost(acpSettings())
            val opened = mutableListOf<Pair<String, List<String>>>()
            val newEntered = CompletableDeferred<Unit>()
            val releaseNew = CompletableDeferred<Unit>()
            val w1 = ProviderWire(
                onOpenSession = { method, id, _, _ ->
                    if (method == "session/new") {
                        newEntered.complete(Unit)
                        releaseNew.await()
                        fail(id, AgySessionNewInternalErrorMessage, code = -32603)
                        true
                    } else {
                        false
                    }
                },
            )
            val w2 = ProviderWire(
                createdSessionId = "ext-agy-snap",
                openConfigOptionsJson = HealthyAgyConfigOptionsJson,
                onPrompt = { answer(it, "A finished as agy") },
            )
            val w3 = ProviderWire(
                onPrompt = { answer(it, "B finished as codex") },
            )
            val wires = ArrayDeque(listOf(w1, w2, w3))
            lateinit var configService: AcpClientConfigService
            withProvider(
                host,
                wires::removeFirst,
                command = "agy",
                args = listOf("acp"),
                onOpenTransport = { cmd, args -> opened += cmd to args },
                onServiceReady = { configService = it },
            ) { provider ->
                val opA = async { request(provider, host, host.accept(user("Op A mid-new"))) }
                newEntered.await()
                configService.upsertClientConfig("acp", "Codex", "env-1", "codex-acp", listOf("--stdio"), emptyMap())
                releaseNew.complete(Unit)
                advanceTimeBy(100.milliseconds)
                runCurrent()
                assertEquals(RequestFinish.Finish, opA.await())
                assertEquals(listOf("agy" to listOf("acp"), "agy" to listOf("acp")), opened)
                assertTrue(assertNotNull(configService.getClientConfig("acp")).cachedConfigOptions.isEmpty())

                assertEquals(RequestFinish.Finish, request(provider, host, host.accept(user("Op B codex"))))
                assertFalse(w2.isOpen)
                assertTrue(w3.isOpen)
                assertEquals(
                    listOf("agy" to listOf("acp"), "agy" to listOf("acp"), "codex-acp" to listOf("--stdio")),
                    opened,
                )
            }
        }
    }
}
