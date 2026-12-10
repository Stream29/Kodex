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
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableSummaryCompaction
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
import io.ktor.client.HttpClient
import io.ktor.client.engine.cio.CIO
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.add
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.util.concurrent.atomic.AtomicInteger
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
                        "<context_handoff>\nUser: original prompt\n\nAssistant: original answer\n</context_handoff>",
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

    test("repair strips incompatible image and ACP tool records without generating a summary") {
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
                val checkpoint = assertIs<StableSummaryCompaction>(storage.assertSwitchIndex(before, result, true))
                assertEquals("", checkpoint.summary)
                assertEquals(listOf(initialInput), checkpoint.retainedItems)
                assertNull(assertIs<AgentRunnerSettings.Acp>(result.runner).externalSessionId)
            }
        }
    }

    test("offline ACP source and Responses source use target-side summaries in one commit per switch") {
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
                storage.commit(listOf(StableUserMessage(listOf(ContentItem.InputText("x".repeat(2_000_000))))), Clock.System.now())
                val beforeResponses = storage.commit(listOf(StableAssistantMessage(
                    listOf(ContentItem.OutputText("offline source answer")),
                )), Clock.System.now())
                val responses = ctx.switch(id, AgentProviderConfig.Responses(provider, OpenAiModelId("test-model")))
                val responsesCheckpoint = assertIs<StableSummaryCompaction>(storage.assertSwitchIndex(beforeResponses, responses, true))
                assertEquals("Responses target summary", responsesCheckpoint.summary)
                assertEquals(1, summaries.get())
                assertNull(assertIs<AgentRunnerSettings.Responses>(responses.runner).previousResponseId)
                ctx.nodeA.turnStore.subscribeTurnState(id).first { it == null }

                // Oversize the ACP target's replay window so the checkpoint is a summary,
                // not merely a repair-only replay of the previous compatible checkpoint.
                storage.commit(listOf(StableUserMessage(listOf(ContentItem.InputText("y".repeat(13_000))))), Clock.System.now())
                val beforeAcp = storage.commit(listOf(StableAssistantMessage(
                    listOf(ContentItem.OutputText("retain this Responses answer")),
                )), Clock.System.now())
                val acp = ctx.switch(id, AgentProviderConfig.Acp("controlled-acp"))
                val acpCheckpoint = assertIs<StableSummaryCompaction>(storage.assertSwitchIndex(beforeAcp, acp, true))
                assertTrue("retain this Responses answer" in acpCheckpoint.summary)
                assertTrue(acpCheckpoint.retainedItems.isEmpty())
                assertNull(assertIs<AgentRunnerSettings.Acp>(acp.runner).externalSessionId)
                assertEquals(1, summaries.get(), "The ACP target must not call the old Responses provider")
                peer.expectNoRequest()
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
