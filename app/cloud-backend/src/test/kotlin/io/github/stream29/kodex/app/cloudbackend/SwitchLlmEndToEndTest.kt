package io.github.stream29.kodex.app.cloudbackend

import de.infix.testBalloon.framework.core.TestCompartment
import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCommitType
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCwd
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentProviderConfig
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentRunnerSettings
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.CompactionCheckpoint
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.KodexAgentSettings
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableAcpToolCall
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableAssistantMessage
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableContextCompaction
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableTurnAborted
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableUserMessage
import io.github.stream29.kodex.agentstorage.contract.getSettingsAt
import io.github.stream29.kodex.agentstorage.contract.ext.initialize
import io.github.stream29.kodex.agentstorage.postgres.PostgresAgentStorage
import io.github.stream29.kodex.openai.ContentItem
import io.github.stream29.kodex.openai.ModelsResponse
import io.github.stream29.kodex.openai.OpenAiModelId
import io.github.stream29.kodex.openai.OpenAiResult
import io.github.stream29.kodex.openai.ResponsesStreamEvent
import io.github.stream29.kodex.openai.client.test.mockOpenAiClient
import io.github.stream29.kodex.rpc.models.ReconfigureAgentExecutionRequest
import io.github.stream29.kodex.rpc.models.ReconfigureAgentExecutionResult
import io.github.stream29.kodex.rpc.models.ExecutionReplayFailure
import io.github.stream29.kodex.agentturn.contract.ControlAdmission
import io.github.stream29.kodex.agentturn.contract.ControlResult
import io.github.stream29.kodex.agentturn.contract.ExecutionConfigurationIntent
import io.github.stream29.kodex.agentturn.contract.TurnControl
import io.ktor.client.HttpClient
import io.ktor.client.engine.cio.CIO
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.add
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.util.concurrent.atomic.AtomicInteger
import java.util.UUID
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Clock
import kotlin.time.Duration.Companion.seconds

private val onlineCwd = AgentCwd(TurnControlDaemonId.value, "/provider-switch")
private val initialInput = StableUserMessage(listOf(ContentItem.InputText("durable input")))

private suspend fun DualCloudContext.switch(
    id: AgentId,
    target: AgentProviderConfig,
    cwd: AgentCwd = onlineCwd,
): ReconfigureAgentExecutionResult.Updated {
    val settings = withTestBearerBusiness("http://127.0.0.1:${nodeA.handle.boundPort}", operatorToken) { api ->
        api.agent.reconfigureAgentExecution(id, ReconfigureAgentExecutionRequest(targetCwd = cwd, targetProviderConfig = target))
    }
    return assertIs<ReconfigureAgentExecutionResult.Updated>(settings)
}

private suspend fun PostgresAgentStorage.at(index: Int) =
    getFirstCommitsIn(index..index, AgentCommitType.All).map { it.commit }

private suspend fun PostgresAgentStorage.assertSwitchIndex(
    before: Int,
    result: ReconfigureAgentExecutionResult.Updated,
    expectCheckpoint: Boolean,
): CompactionCheckpoint? {
    assertEquals(before + 1, result.commitIndex)
    assertEquals(result.commitIndex, latestIndex())
    val commits = at(result.commitIndex)
    val checkpoint = commits.filterIsInstance<CompactionCheckpoint>().singleOrNull()
    assertEquals(expectCheckpoint, result.compacted, "switch to ${result.runner.providerConfig} at ${result.commitIndex}")
    assertEquals(expectCheckpoint, checkpoint != null)
    val settings = commits.filterIsInstance<KodexAgentSettings>().single()
    assertEquals(result.runner, settings.runner)
    assertEquals(result.workspace, settings.cwd)
    assertEquals(getSettingsAt(before).windowNumber + if (expectCheckpoint) 1 else 0, settings.windowNumber)
    return checkpoint
}

val switchLlmEndToEndTest by testSuite(compartment = { TestCompartment.RealTime }) {
    val stack = testFixture { ManagedTwoPieceStack.start() } closeWith { stop() }

    test("same ACP binding reuses its external continuation; another client replays losslessly") {
        val peer = ControlledAcpPeer()
        withTimeout(50.seconds) {
            withDualCloudBackend(stack(), acpPeer = peer) { ctx ->
                ctx.registerAcpProfile("other-client")
                val id = ctx.createAcpRoot()
                val storage = PostgresAgentStorage(ctx.database, id)
                val cwd = storage.getSettingsAt(0).cwd
                HttpClient(CIO).use { http ->
                    http.submitToA15(ctx, id, "original prompt")
                    val original = peer.nextPrompt("original prompt")
                    peer.message(original, "original answer")
                    peer.finish(original)
                    ctx.nodeA.turnStore.subscribeTurnState(id).first { it == null }

                    var before = storage.latestIndex()
                    val reuse = ctx.switch(id, AgentProviderConfig.Acp("controlled-acp", mapOf("fixture-option" to "ready")), cwd)
                    assertEquals(original.sessionId, assertIs<AgentRunnerSettings.Acp>(reuse.runner).externalSessionId)
                    storage.assertSwitchIndex(before, reuse, expectCheckpoint = false)
                    peer.expectNoRequest()

                    before = storage.latestIndex()
                    val replay = ctx.switch(id, AgentProviderConfig.Acp("other-client"), cwd)
                    assertNull(assertIs<AgentRunnerSettings.Acp>(replay.runner).externalSessionId)
                    storage.assertSwitchIndex(before, replay, expectCheckpoint = false)
                    peer.expectNoRequest()
                    http.submitToA15(ctx, id, "after lossless switch")
                    val seeded = peer.nextPrompt(
                        "This is a new ACP session for an existing Kodex agent. Before continuing, use " +
                            "`kodex agent history --agent ${id.value}` to review its persisted timeline, including prior decisions and results. " +
                            "Continue from that state without rerunning completed work.",
                        "after lossless switch",
                    )
                    assertNotEquals(original.sessionId, seeded.sessionId)
                    peer.message(seeded, "replayed")
                    peer.finish(seeded)
                    ctx.nodeA.turnStore.subscribeTurnState(id).first { it == null }
                }
            }
        }
    }

    test("switching ACP bindings leaves image and tool records intact without generating a checkpoint") {
        withTimeout(45.seconds) {
            withDualCloudBackend(stack(), acpPeer = ControlledAcpPeer()) { ctx ->
                ctx.registerAcpProfile("repair-target")
                val id = ctx.createAcpRoot()
                val storage = PostgresAgentStorage(ctx.database, id)
                storage.commit(listOf(initialInput.copy(content = initialInput.content + ContentItem.InputImage(
                    imageUrl = "data:image/png;base64,AA==",
                ))), Clock.System.now())
                val before = storage.commit(listOf(StableAcpToolCall(
                    toolCallId = "old-tool", title = "Old tool", status = "completed",
                )), Clock.System.now())
                val result = ctx.switch(id, AgentProviderConfig.Acp("repair-target"))
                storage.assertSwitchIndex(before, result, expectCheckpoint = false)
                assertIs<StableAcpToolCall>(storage.at(before).single())
                assertEquals(2, assertIs<StableUserMessage>(storage.at(before - 1).single()).content.size)
                assertNull(assertIs<AgentRunnerSettings.Acp>(result.runner).externalSessionId)
            }
        }
    }

    test("offline ACP source and Responses source switch without issuing summary requests") {
        val peer = ControlledAcpPeer()
        val summaries = AtomicInteger()
        withTimeout(60.seconds) {
            withDualCloudBackend(stack(), acpPeer = peer, clientB = {
                mockOpenAiClient {
                    listModels { OpenAiResult.Success(ModelsResponse(emptyList())) }
                    createResponse {
                        summaries.incrementAndGet()
                        flowOf(ResponsesStreamEvent.OutputTextDelta("summary", 0, 0, "Responses target summary"))
                    }
                }
            }) { ctx ->
                ctx.registerAcpProfile()
                val provider = checkNotNull(ctx.nodeA.services.providerStore.defaultLlmProviderId())
                // Seed an ACP continuation whose original environment/bridge cannot be reached.
                val source = AgentCwd("offline-source", "/old")
                val runner = AgentRunnerSettings.Acp(AgentProviderConfig.Acp("offline-acp"), "offline-external")
                val repo = ctx.nodeA.services.sessionRepository
                val id = repo.create(source, runner.providerConfig)
                val storage = PostgresAgentStorage(ctx.database, id)
                val session = repo.open(id)
                session.runtime.modify { s ->
                    s.initialize(KodexAgentSettings(cwd = source, runner = runner))
                }
                repo.closeSession(id)
                assertFalse(ctx.nodeB.handle.environmentHub.environments.value.any { it.environmentId.value == source.environmentId })
                storage.commit(listOf(initialInput), Clock.System.now())
                val beforeResponses = storage.commit(listOf(StableAssistantMessage(
                    listOf(ContentItem.OutputText("offline source answer")),
                )), Clock.System.now())
                val responses = ctx.switch(id, AgentProviderConfig.Responses(provider, OpenAiModelId("test-model")))
                storage.assertSwitchIndex(beforeResponses, responses, expectCheckpoint = false)
                assertEquals(0, summaries.get())
                assertNull(assertIs<AgentRunnerSettings.Responses>(responses.runner).previousResponseId)
                ctx.nodeA.turnStore.subscribeTurnState(id).first { it == null }

                storage.commit(listOf(initialInput), Clock.System.now())
                val beforeAcp = storage.commit(listOf(StableAssistantMessage(
                    listOf(ContentItem.OutputText("retain this Responses answer")),
                )), Clock.System.now())
                val acp = ctx.switch(id, AgentProviderConfig.Acp("controlled-acp"))
                storage.assertSwitchIndex(beforeAcp, acp, expectCheckpoint = false)
                assertEquals("retain this Responses answer", assertIs<StableAssistantMessage>(storage.at(beforeAcp).single()).text)
                assertNull(assertIs<AgentRunnerSettings.Acp>(acp.runner).externalSessionId)
                assertEquals(0, summaries.get(), "The ACP target must not call the old Responses provider")
                peer.expectNoRequest()
            }
        }
    }

    test("an unreadable checkpoint returns structured direct replay rejection for both Patch and Target") {
        withTimeout(45.seconds) {
            withDualCloudBackend(stack(), acpPeer = ControlledAcpPeer()) { ctx ->
                val provider = checkNotNull(ctx.nodeA.services.providerStore.defaultLlmProviderId())
                val original = AgentProviderConfig.Responses(provider, OpenAiModelId("test-model"))
                val id = createInitializedUnopenedRootAgent(ctx, runner = AgentRunnerSettings.Responses(original))
                val storage = PostgresAgentStorage(ctx.database, id)
                val settings = storage.getSettingsAt(0)
                storage.commit(listOf(initialInput), Clock.System.now())
                val before = storage.commit(listOf(StableContextCompaction(encryptedContent = "")), Clock.System.now())
                val frontier = storage.currentFrontier()
                withTestBearerBusiness("http://127.0.0.1:${ctx.nodeA.handle.boundPort}", ctx.operatorToken) { api ->
                    val patch = TurnControl.ReconfigureExecution(
                        UUID.randomUUID().toString(), frontier.epoch, ExecutionConfigurationIntent.Patch.Model(OpenAiModelId("changed")),
                    )
                    assertEquals(ControlAdmission.Accepted, api.agent.submitControl(id, patch))
                    var result = api.agent.getControlResult(id, patch.commandId)
                    while (result == null) {
                        delay(25)
                        result = api.agent.getControlResult(id, patch.commandId)
                    }
                    val queued = assertIs<ControlResult.Rejected>(result)
                    assertEquals("DIRECT_REPLAY:UnreadableNativeCheckpoint", queued.failureCode)
                    assertTrue(queued.detail.orEmpty().contains("checkpoint"))
                    val target = api.agent.reconfigureAgentExecution(id, ReconfigureAgentExecutionRequest(
                        targetCwd = settings.cwd, targetProviderConfig = original.copy(model = OpenAiModelId("changed")),
                    ))
                    val rejected = assertIs<ReconfigureAgentExecutionResult.Rejected>(target)
                    assertEquals(ExecutionReplayFailure.UnreadableNativeCheckpoint, rejected.replayFailure)
                    assertEquals(queued.detail, rejected.message)
                }
                assertEquals(before, storage.latestIndex())
            }
        }
    }

    test("a resident ACP configuration patch settles during the prompt and idle notifications persist") {
        val peer = ControlledAcpPeer(confirmConfigWrites = true)
        withTimeout(45.seconds) {
            withDualCloudBackend(stack(), acpPeer = peer) { ctx ->
                val id = ctx.createAcpRoot()
                val storage = PostgresAgentStorage(ctx.database, id)
                HttpClient(CIO).use { http ->
                    http.submitToA15(ctx, id, "hold this prompt")
                    val prompt = peer.nextPrompt("hold this prompt")
                    val lease = checkNotNull(ctx.nodeB.turnStore.getTurnState(id)).leaseId
                    withTestBearerBusiness("http://127.0.0.1:${ctx.nodeB.handle.boundPort}", ctx.operatorToken) { api ->
                        val patch = TurnControl.ReconfigureExecution(
                            UUID.randomUUID().toString(), storage.currentFrontier().epoch,
                            ExecutionConfigurationIntent.Patch.AcpOption("fixture-option", "live"),
                        )
                        val settled = assertIs<ControlAdmission.AlreadySettled>(api.agent.submitControl(id, patch))
                        val applied = assertIs<ControlResult.Applied>(settled.result)
                        assertEquals(applied, api.agent.getControlResult(id, patch.commandId))
                        val runner = assertIs<AgentRunnerSettings.Acp>(storage.getSettingsAt(applied.commitIndex).runner)
                        assertEquals("live", runner.providerConfig.configOverrides["fixture-option"])
                        assertEquals("live", runner.lastKnownConfigOptions.single().currentValue)
                        assertEquals(lease, ctx.nodeB.turnStore.getTurnState(id)?.leaseId)
                    }
                    peer.message(prompt, "done")
                    peer.finish(prompt)
                    ctx.nodeB.turnStore.subscribeTurnState(id).first { it == null }
                    peer.update(prompt, buildJsonObject {
                        put("sessionUpdate", "config_option_update")
                        put("configOptions", buildJsonArray {
                            add(buildJsonObject { put("id", "fixture-option"); put("currentValue", "idle-observed") })
                        })
                    })
                    var runner: AgentRunnerSettings.Acp
                    do {
                        delay(25)
                        runner = assertIs<AgentRunnerSettings.Acp>(storage.getSettingsAt(storage.latestIndex()).runner)
                    } while (runner.lastKnownConfigOptions.singleOrNull()?.currentValue != "idle-observed")
                    assertEquals("live", runner.providerConfig.configOverrides["fixture-option"])
                }
            }
        }
    }

    test("ACP busy fallback retains earlier overrides and resumes after the idle write") {
        val peer = ControlledAcpPeer(confirmConfigWrites = true, rejectConfigWriteOnce = "idle-only")
        withTimeout(45.seconds) {
            withDualCloudBackend(stack(), acpPeer = peer) { ctx ->
                val id = ctx.createAcpRoot()
                val storage = PostgresAgentStorage(ctx.database, id)
                HttpClient(CIO).use { http ->
                    http.submitToA15(ctx, id, "continue this work")
                    val prompt = peer.nextPrompt("continue this work")
                    withTestBearerBusiness("http://127.0.0.1:${ctx.nodeB.handle.boundPort}", ctx.operatorToken) { api ->
                        val epoch = storage.currentFrontier().epoch
                        fun patch(id: String, value: String) = TurnControl.ReconfigureExecution(
                            UUID.randomUUID().toString(), epoch, ExecutionConfigurationIntent.Patch.AcpOption(id, value),
                        )
                        val live = assertIs<ControlAdmission.AlreadySettled>(api.agent.submitControl(id, patch("fixture-option", "first")))
                        assertIs<ControlResult.Applied>(live.result)
                        val idle = patch("idle-only", "second")
                        assertEquals(ControlAdmission.Accepted, api.agent.submitControl(id, idle))
                        val cancel = peer.requests.receive()
                        assertEquals("session/cancel", cancel.method)
                        assertEquals(prompt.sessionId, cancel.sessionId)
                        val resumed = peer.nextPrompt("Please continue where you left off and review the latest session state.")
                        assertEquals(prompt.sessionId, resumed.sessionId)
                        val applied = assertIs<ControlResult.Applied>(api.agent.getControlResult(id, idle.commandId))
                        val runner = assertIs<AgentRunnerSettings.Acp>(storage.getSettingsAt(applied.commitIndex).runner)
                        assertEquals(mapOf("fixture-option" to "first", "idle-only" to "second"), runner.providerConfig.configOverrides)
                        peer.message(resumed, "done")
                        peer.finish(resumed)
                    }
                    ctx.nodeB.turnStore.subscribeTurnState(id).first { it == null }
                }
            }
        }
    }

    for (native in listOf(true, false)) {
        test("manual ACP compact: ${if (native) "native in-place" else "summary fallback"}") {
            val peer = ControlledAcpPeer()
            withTimeout(50.seconds) {
                withDualCloudBackend(stack(), acpPeer = peer) { ctx ->
                    val id = ctx.createAcpRoot()
                    val storage = PostgresAgentStorage(ctx.database, id)
                    HttpClient(CIO).use { http ->
                        http.submitToA15(ctx, id, "remember violet")
                        val prompt = peer.nextPrompt("remember violet")
                        peer.update(prompt, buildJsonObject {
                            put("sessionUpdate", "available_commands_update")
                            put("availableCommands", buildJsonArray {
                                if (native) add(buildJsonObject { put("name", "compact"); put("description", "Compact") })
                            })
                        })
                        peer.message(prompt, "violet noted")
                        peer.finish(prompt)
                        ctx.nodeA.turnStore.subscribeTurnState(id).first { it == null }
                        val compact = async {
                            withTestBearerBusiness("http://127.0.0.1:${ctx.nodeA.handle.boundPort}", ctx.operatorToken) {
                                it.agent.forcedCompact(id)
                            }
                        }
                        if (native) {
                            val slash = peer.nextPrompt("/compact")
                            assertEquals(prompt.bridgeId, slash.bridgeId)
                            assertEquals(prompt.sessionId, slash.sessionId)
                            peer.finish(slash)
                        } else {
                            peer.expectNoRequest()
                        }
                        val index = compact.await()
                        assertIs<CompactionCheckpoint>(storage.at(index).filterIsInstance<CompactionCheckpoint>().single())
                        val cursor = assertIs<AgentRunnerSettings.Acp>(storage.getSettingsAt(index).runner).externalSessionId
                        assertEquals(prompt.sessionId.takeIf { native }, cursor)
                        assertTrue(storage.acpHistory().none { it.commit is StableTurnAborted })
                        if (native) {
                            http.submitToA15(ctx, id, "what color?")
                            val followup = peer.nextPrompt("what color?")
                            assertEquals(prompt.sessionId, followup.sessionId)
                            peer.message(followup, "violet")
                            peer.finish(followup)
                            ctx.nodeA.turnStore.subscribeTurnState(id).first { it == null }
                        }
                    }
                }
            }
        }
    }
}
