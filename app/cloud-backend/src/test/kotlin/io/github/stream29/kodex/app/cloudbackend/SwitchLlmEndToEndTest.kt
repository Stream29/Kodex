package io.github.stream29.kodex.app.cloudbackend

import de.infix.testBalloon.framework.core.TestCompartment
import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCommitType
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCwd
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentProviderConfig
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentRunnerSettings
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AskUserDeliveryMode
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.CompactionCheckpoint
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.ContinuationCursor
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.KodexAgentSettings
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableAcpToolCall
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableAssistantMessage
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableAskUserEvent
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableAwait
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableAwaitEventResult
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableContinuation
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableContinuationInvalid
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableContextCompaction
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableTurnAborted
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableUserMessage
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.UnstableSnapshot
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.PendingAcpToolCall
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.PendingAwait
import io.github.stream29.kodex.agentstorage.contract.getAskUsersAt
import io.github.stream29.kodex.agentstorage.contract.getSettingsAt
import io.github.stream29.kodex.agentstorage.contract.getUnstableAtOrNull
import io.github.stream29.kodex.agentstorage.contract.ext.initialize
import io.github.stream29.kodex.agentstorage.contract.ext.latestActiveContinuation
import io.github.stream29.kodex.agentstorage.postgres.PostgresAgentStorage
import io.github.stream29.kodex.agentstorage.postgres.PostgresCredentials
import io.github.stream29.kodex.agentstorage.postgres.PostgresDatabase
import io.github.stream29.kodex.agentstorage.postgres.queryAgentAwaitDeadline
import io.github.stream29.kodex.openai.ContentItem
import io.github.stream29.kodex.openai.MessageRole
import io.github.stream29.kodex.openai.ModelsResponse
import io.github.stream29.kodex.openai.OpenAiModelId
import io.github.stream29.kodex.openai.OpenAiResult
import io.github.stream29.kodex.openai.Response
import io.github.stream29.kodex.openai.ResponseItem
import io.github.stream29.kodex.openai.ResponseItemId
import io.github.stream29.kodex.openai.ResponsesStreamEvent
import io.github.stream29.kodex.openai.client.test.mockOpenAiClient
import io.github.stream29.kodex.rpc.models.ReconfigureAgentExecutionRequest
import io.github.stream29.kodex.rpc.models.ReconfigureAgentExecutionRejection
import io.github.stream29.kodex.rpc.models.ReconfigureAgentExecutionResult
import io.github.stream29.kodex.rpc.models.ExecutionReplayFailure
import io.github.stream29.kodex.agentturn.contract.ControlAdmission
import io.github.stream29.kodex.agentturn.contract.ControlResult
import io.github.stream29.kodex.agentturn.contract.ExecutionConfigurationIntent
import io.github.stream29.kodex.agentturn.contract.ExecutionRunnerTarget
import io.github.stream29.kodex.agentturn.contract.TurnControl
import io.github.stream29.kodex.tool.awaitevent.AwaitEventArguments
import io.github.stream29.kodex.tool.awaitevent.AwaitEventInput
import io.github.stream29.kodex.tool.requestuserinput.RequestUserInputAnswer
import io.github.stream29.kodex.tool.requestuserinput.RequestUserInputArgs
import io.github.stream29.kodex.tool.requestuserinput.RequestUserInputQuestion
import io.github.stream29.kodex.tool.requestuserinput.RequestUserInputResponse
import io.ktor.client.HttpClient
import io.ktor.client.engine.cio.CIO
import kotlinx.coroutines.async
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.add
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import java.util.concurrent.atomic.AtomicInteger
import java.util.UUID
import kotlin.test.assertEquals
import kotlin.test.assertContains
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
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

private suspend fun PostgresAgentStorage.activeCursor(index: Int? = null): ContinuationCursor? =
    latestActiveContinuation(cacheNonce(), index ?: latestIndex())?.cursor

private fun ControlledAcpPeer.Request.historyOnboardingSql(id: AgentId, input: String): String {
    assertEquals("session/prompt", method)
    val (onboarding, prompt) = texts.also { assertEquals(2, it.size) }
    assertEquals(input, prompt)
    assertContains(onboarding, "kodex agent sql --stdin")
    assertContains(onboarding, "Check `truncated`")
    assertContains(onboarding, "query `payload_json` from `agent_commits`")
    val sql = onboarding.substringAfter("<<'SQL'\n").substringBefore("\nSQL")
    assertContains(sql, "FROM agent_timeline_preview_view")
    assertContains(sql, "WHERE agent_id = ${id.value} AND")
    assertContains(sql, "ORDER BY commit_index, type")
    return sql
}

private suspend fun PostgresBackendAgentSqlService.readOnboarding(
    prompt: ControlledAcpPeer.Request,
    id: AgentId,
    input: String,
): List<String> {
    val result = query(prompt.historyOnboardingSql(id, input))
    assertNull(result.error, result.toString())
    assertEquals(false, result.truncated)
    assertEquals(listOf("commit_index", "type", "preview"), result.columns)
    return assertNotNull(result.rows).map { it[2].jsonPrimitive.content }
}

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

val cloudTurnControlEndToEndTestSwitchLlm by testSuite(compartment = { TestCompartment.RealTime }) {
    val stack = testFixture { ManagedTwoPieceStack.fromEnvironment() }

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
                    storage.assertSwitchIndex(before, reuse, expectCheckpoint = false)
                    assertEquals(original.sessionId, assertIs<ContinuationCursor.Acp>(storage.activeCursor(reuse.commitIndex)).externalSessionId)
                    peer.expectNoRequest()

                    before = storage.latestIndex()
                    val replay = ctx.switch(id, AgentProviderConfig.Acp("other-client"), cwd)
                    storage.assertSwitchIndex(before, replay, expectCheckpoint = false)
                    assertNull(storage.activeCursor(replay.commitIndex))
                    peer.expectNoRequest()
                    http.submitToA15(ctx, id, "after lossless switch")
                    val seeded = peer.requests.receive()
                    seeded.historyOnboardingSql(id, "after lossless switch")
                    assertNotEquals(original.sessionId, seeded.sessionId)
                    peer.message(seeded, "replayed")
                    peer.finish(seeded)
                    ctx.nodeA.turnStore.subscribeTurnState(id).first { it == null }
                }
            }
        }
    }

    test("ACP fork, mixed-provider history fork, and revert each open a fresh external session using retained SQL history") {
        val peer = ControlledAcpPeer()
        val responsesDone = CompletableDeferred<Unit>()
        val fixture = stack()
        withTimeout(60.seconds) {
            withDualCloudBackend(fixture, acpPeer = peer, clientB = {
                mockOpenAiClient {
                    listModels { OpenAiResult.Success(ModelsResponse(emptyList())) }
                    createResponse {
                        responsesDone.complete(Unit)
                        val message = ResponseItem.Message(
                            id = ResponseItemId("mixed-message"),
                            role = MessageRole.Assistant, content = listOf(ContentItem.OutputText("Responses retained answer")),
                        )
                        flowOf(
                            ResponsesStreamEvent.OutputItemAdded(0, message.copy(content = emptyList())),
                            ResponsesStreamEvent.OutputItemDone(0, message),
                            ResponsesStreamEvent.Completed(Response(id = "mixed-response", endTurn = true)),
                        )
                    }
                }
            }) { ctx ->
                ctx.registerAcpProfile()
                val source = createInitializedUnopenedRootAgent(
                    ctx, runner = AgentRunnerSettings.Acp(AgentProviderConfig.Acp("controlled-acp")),
                )
                val storage = PostgresAgentStorage(ctx.database, source)
                val acp = storage.getSettingsAt(0)
                val responses = AgentProviderConfig.Responses(
                    checkNotNull(ctx.nodeB.services.providerStore.defaultLlmProviderId()), OpenAiModelId("test-model"),
                )
                withTestBearerBusiness("http://127.0.0.1:${ctx.nodeB.handle.boundPort}", ctx.operatorToken) { api ->
                    suspend fun idle(id: AgentId) = api.agent.getRunningTurnFlow(id).first { !it }
                    suspend fun submit(id: AgentId, text: String) = api.agent.submit(id, listOf(ContentItem.InputText(text)))

                    submit(source, "original ACP question")
                    val original = peer.nextPrompt("original ACP question")
                    assertEquals("session/new", peer.sessionOpens.receive().method)
                    peer.message(original, "original ACP answer")
                    peer.finish(original)
                    idle(source)
                    val acpBoundary = storage.latestIndex() + 1
                    assertEquals(original.sessionId, assertIs<ContinuationCursor.Acp>(storage.activeCursor()).externalSessionId)

                    ctx.switch(source, responses, acp.cwd)
                    idle(source)
                    submit(source, "Responses retained question")
                    responsesDone.await()
                    idle(source)
                    assertEquals("mixed-response", assertIs<ContinuationCursor.Responses>(storage.activeCursor()).previousResponseId)

                    api.agent.keepAgentAlive(source)
                    val historical = api.global.forkAgentHistory(source, acpBoundary, storage.cacheNonce())
                    ctx.switch(source, acp.runner.providerConfig, acp.cwd)
                    idle(source)

                    val externalIds = mutableSetOf(original.sessionId)
                    suspend fun PostgresBackendAgentSqlService.expectFresh(id: AgentId, input: String, retainsResponses: Boolean) {
                        val target = PostgresAgentStorage(ctx.database, id)
                        assertEquals(acp.runner.providerConfig, target.getSettingsAt(target.latestIndex()).runner.providerConfig)
                        assertNull(target.activeCursor())
                        submit(id, input)
                        val prompt = peer.requests.receive()
                        val opened = peer.sessionOpens.receive()
                        assertEquals("session/new", opened.method)
                        assertEquals(prompt.bridgeId, opened.bridgeId)
                        assertTrue(externalIds.add(prompt.sessionId), "Reused ACP session ${prompt.sessionId}")
                        val previews = readOnboarding(prompt, id, input)
                        assertTrue(previews.any { "original ACP answer" in it }, previews.toString())
                        assertEquals(retainsResponses, previews.any { "Responses retained answer" in it }, previews.toString())
                        peer.message(prompt, "continued $input")
                        peer.finish(prompt)
                        idle(id)
                        assertEquals(prompt.sessionId, assertIs<ContinuationCursor.Acp>(target.activeCursor()).externalSessionId)
                    }
                    val historicalStorage = PostgresAgentStorage(ctx.database, historical)
                    assertTrue(historicalStorage.at(historicalStorage.latestIndex()).any { it is StableContinuationInvalid })
                    // The dual-node fixture has no SQL pool; give the SQL service a read-only pool
                    // against the same isolated schema without provisioning a cluster-wide role.
                    val creds = PostgresCredentials(fixture.pgUser, fixture.pgPassword)
                    PostgresDatabase.open(ctx.database.config, creds, readOnlyCredentials = creds).use { sqlDb ->
                        val sql = PostgresBackendAgentSqlService(sqlDb, sqlDb.ioDispatcher)
                        sql.expectFresh(source, "work later reverted", retainsResponses = true)
                        val full = api.global.forkAgent(source)
                        assertEquals(3, setOf(source, historical, full).size)
                        sql.expectFresh(historical, "continue historical fork", retainsResponses = false)
                        sql.expectFresh(full, "continue full fork", retainsResponses = true)

                        val epoch = storage.cacheNonce()
                        api.agent.revertHistory(source, acpBoundary, epoch)
                        idle(source)
                        assertTrue(storage.cacheNonce() > epoch)
                        assertEquals(acpBoundary - 1, storage.latestIndex())
                        sql.expectFresh(source, "continue reverted source", retainsResponses = false)
                    }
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
                assertNull(storage.activeCursor(result.commitIndex))
            }
        }
    }

    test("offline ACP source settles an orphaned tool and switches without inference on either provider") {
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
                // Persist an orphaned ACP tool in a turn whose original bridge cannot be reached.
                val source = AgentCwd("offline-source", "/old")
                val runner = AgentRunnerSettings.Acp(AgentProviderConfig.Acp("offline-acp"))
                val repo = ctx.nodeA.services.sessionRepository
                val id = repo.create(source, runner.providerConfig)
                val storage = PostgresAgentStorage(ctx.database, id)
                val session = repo.open(id)
                session.runtime.modify { s ->
                    s.initialize(KodexAgentSettings(cwd = source, runner = runner))
                }
                repo.closeSession(id)
                assertFalse(ctx.nodeB.handle.environmentHub.environments.value.any { it.environmentId.value == source.environmentId })
                storage.commit(initialInput)
                storage.commit(listOf(
                    StableAssistantMessage(listOf(ContentItem.OutputText("offline source answer"))),
                    StableContinuation(ContinuationCursor.Acp("offline-acp", source, "offline-external"), storage.cacheNonce()),
                ))
                storage.commit(StableUserMessage(listOf(ContentItem.InputText("start the interrupted remote tool"))))
                val beforeResponses = storage.commit(UnstableSnapshot(listOf(PendingAcpToolCall(
                    toolCallId = "offline-tool", title = "Interrupted remote tool",
                ))))
                assertEquals("offline-tool", assertIs<PendingAcpToolCall>(
                    storage.getUnstableAtOrNull(beforeResponses).orEmpty().single(),
                ).toolCallId)
                val responses = ctx.switch(id, AgentProviderConfig.Responses(provider, OpenAiModelId("test-model")))
                val failed = storage.acpHistory().single { (it.commit as? StableAcpToolCall)?.toolCallId == "offline-tool" }
                assertEquals("failed", assertIs<StableAcpToolCall>(failed.commit).status)
                assertTrue(failed.index > beforeResponses)
                assertTrue(storage.getUnstableAtOrNull(responses.commitIndex).orEmpty().isEmpty())
                storage.assertSwitchIndex(failed.index, responses, expectCheckpoint = false)
                assertEquals(0, summaries.get())
                assertNull(storage.activeCursor(responses.commitIndex))
                ctx.nodeA.turnStore.subscribeTurnState(id).first { it == null }

                storage.commit(listOf(initialInput), Clock.System.now())
                val beforeAcp = storage.commit(listOf(StableAssistantMessage(
                    listOf(ContentItem.OutputText("retain this Responses answer")),
                )), Clock.System.now())
                val acp = ctx.switch(id, AgentProviderConfig.Acp("controlled-acp"))
                storage.assertSwitchIndex(beforeAcp, acp, expectCheckpoint = false)
                assertEquals("retain this Responses answer", assertIs<StableAssistantMessage>(storage.at(beforeAcp).single()).text)
                assertNull(storage.activeCursor(acp.commitIndex))
                assertEquals(0, summaries.get(), "The ACP target must not call the old Responses provider")
                peer.expectNoRequest()
            }
        }
    }

    test("a parked await survives an invalid target; a valid switch settles it and disarms its deadline without inference") {
        val peer = ControlledAcpPeer()
        val responsesCalls = AtomicInteger()
        withTimeout(45.seconds) {
            withDualCloudBackend(stack(), acpPeer = peer, clientB = {
                mockOpenAiClient {
                    listModels { OpenAiResult.Success(ModelsResponse(emptyList())) }
                    createResponse {
                        responsesCalls.incrementAndGet()
                        error("An execution switch must not sample Responses")
                    }
                }
            }) { ctx ->
                ctx.registerAcpProfile()
                val id = createInitializedUnopenedRootAgent(ctx)
                val storage = PostgresAgentStorage(ctx.database, id)
                val now = Clock.System.now()
                val arguments = AwaitEventArguments(listOf(AwaitEventInput.Timeout(120_000)), name = "Park before switching")
                val pending = PendingAwait(
                    "parked-switch", arguments = arguments, timeoutAt = arguments.timeoutAt(now), armedForAgentId = id,
                )
                storage.commit(initialInput)
                val parked = storage.commit(UnstableSnapshot(listOf(pending)), now)
                val deadline = assertNotNull(ctx.database.transaction { queryAgentAwaitDeadline(id) })
                assertEquals(parked, deadline.snapshotCommitIndex)
                assertEquals(pending.callId, deadline.callId)
                val frontier = storage.currentFrontier()

                withTestBearerBusiness("http://127.0.0.1:${ctx.nodeA.handle.boundPort}", ctx.operatorToken) { api ->
                    val invalid = api.agent.reconfigureAgentExecution(id, ReconfigureAgentExecutionRequest(
                        targetCwd = onlineCwd, targetProviderConfig = AgentProviderConfig.Acp("unknown-acp"),
                    ))
                    assertEquals(ReconfigureAgentExecutionRejection.AcpClientUnavailable,
                        assertIs<ReconfigureAgentExecutionResult.Rejected>(invalid).reason)
                }
                assertEquals(frontier, storage.currentFrontier())
                assertEquals(listOf(pending), storage.getUnstableAtOrNull(parked))
                assertEquals(deadline, ctx.database.transaction { queryAgentAwaitDeadline(id) })

                val switched = ctx.switch(id, AgentProviderConfig.Acp("controlled-acp"))
                ctx.nodeB.services.runtime.getRunningTurnFlow(id).first { !it }
                val settled = storage.acpHistory().single { it.commit is StableAwait }
                val cleared = assertIs<StableAwait>(settled.commit)
                assertEquals(pending.callId, cleared.callId)
                assertIs<StableAwaitEventResult.Failure>(cleared.result)
                assertTrue(settled.index > parked)
                storage.assertSwitchIndex(settled.index, switched, expectCheckpoint = false)
                assertTrue(storage.getUnstableAtOrNull(switched.commitIndex).orEmpty().isEmpty())
                assertNull(ctx.database.transaction { queryAgentAwaitDeadline(id) })
                ctx.nodeB.services.sessionRepository.pendingAwaitDeadlines.first { id !in it }
                assertEquals(0, responsesCalls.get())
                peer.expectNoRequest()
            }
        }
    }

    test("an active ACP tool settles before a queued switch can commit") {
        val peer = ControlledAcpPeer()
        withTimeout(45.seconds) {
            withDualCloudBackend(stack(), acpPeer = peer) { ctx ->
                val id = ctx.createAcpRoot()
                ctx.registerAcpProfile("tool-target")
                val storage = PostgresAgentStorage(ctx.database, id)
                val origin = "http://127.0.0.1:${ctx.nodeA.handle.boundPort}"
                withTestBearerBusiness(origin, ctx.operatorToken) { api ->
                    api.agent.submit(id, listOf(ContentItem.InputText("Run the fixture tool")))
                    val prompt = peer.nextPrompt("Run the fixture tool")
                    peer.update(prompt, buildJsonObject {
                        put("sessionUpdate", "tool_call")
                        put("toolCallId", "held-tool")
                        put("title", "Held tool")
                        put("status", "in_progress")
                    })
                    while (storage.getUnstableAtOrNull(storage.latestIndex()).orEmpty().none {
                            it is PendingAcpToolCall && it.toolCallId == "held-tool"
                        }) delay(20)
                    val frontier = storage.currentFrontier()
                    val current = storage.getSettingsAt(frontier.latestIndex)
                    val target = AgentProviderConfig.Acp("tool-target")
                    val command = TurnControl.ReconfigureExecution(
                        UUID.randomUUID().toString(), frontier.epoch,
                        ExecutionConfigurationIntent.Target(current.cwd, ExecutionRunnerTarget.Acp(target.clientConfigId)),
                    )
                    assertEquals(ControlAdmission.Accepted, api.agent.submitControl(id, command))
                    assertNull(api.agent.getControlResult(id, command.commandId))
                    assertEquals(frontier, storage.currentFrontier())

                    peer.update(prompt, buildJsonObject {
                        put("sessionUpdate", "tool_call_update")
                        put("toolCallId", "held-tool")
                        put("status", "completed")
                    })
                    peer.message(prompt, "tool completed")
                    peer.finish(prompt)
                    var result = api.agent.getControlResult(id, command.commandId)
                    while (result == null) {
                        delay(20)
                        result = api.agent.getControlResult(id, command.commandId)
                    }
                    val applied = assertIs<ControlResult.Applied>(result)
                    api.agent.getRunningTurnFlow(id).first { !it }
                    val tool = storage.acpHistory().single { (it.commit as? StableAcpToolCall)?.toolCallId == "held-tool" }
                    assertEquals("completed", assertIs<StableAcpToolCall>(tool.commit).status)
                    assertTrue(tool.index < applied.commitIndex)
                    assertEquals(target, storage.getSettingsAt(applied.commitIndex).runner.providerConfig)
                    assertTrue(storage.getUnstableAtOrNull(applied.commitIndex).orEmpty().isEmpty())
                    peer.expectNoRequest()
                }
            }
        }
    }

    test("unanswered asks survive ACP to Responses to ACP switches and keep their delivery mode") {
        val peer = ControlledAcpPeer()
        withTimeout(50.seconds) {
            withDualCloudBackend(stack(), acpPeer = peer) { ctx ->
                ctx.registerAcpProfile("ask-target")
                val id = ctx.createAcpRoot()
                val storage = PostgresAgentStorage(ctx.database, id)
                val cwd = storage.getSettingsAt(0).cwd
                val responses = AgentProviderConfig.Responses(
                    checkNotNull(ctx.nodeB.services.providerStore.defaultLlmProviderId()), OpenAiModelId("test-model"),
                )
                withTestBearerBusiness("http://127.0.0.1:${ctx.nodeB.handle.boundPort}", ctx.operatorToken) { api ->
                    api.agent.keepAgentAlive(id)
                    fun question(id: String) = RequestUserInputArgs(listOf(RequestUserInputQuestion(id, "Fixture", "Choose a value")))
                    val steer = api.agent.createAskUser(id, question("steer"), AskUserDeliveryMode.SteerTurn)
                    val sync = api.agent.createAskUser(id, question("sync"), AskUserDeliveryMode.SynchronousCli)
                    val syncWait = async { api.agent.awaitAskUserAnswer(id, sync.askId) }

                    for (target in listOf(responses, AgentProviderConfig.Acp("ask-target"))) {
                        val switched = ctx.switch(id, target, cwd)
                        api.agent.getRunningTurnFlow(id).first { !it }
                        assertEquals(setOf(steer, sync), storage.getAskUsersAt(switched.commitIndex).toSet())
                        assertFalse(syncWait.isCompleted)
                        peer.expectNoRequest()
                    }

                    val syncAnswer = RequestUserInputResponse(mapOf("sync" to RequestUserInputAnswer(listOf("green"))))
                    api.agent.submitAskUserAnswer(id, sync.askId, syncAnswer)
                    assertEquals(syncAnswer, syncWait.await())
                    peer.expectNoRequest()
                    assertEquals(sync.askId, storage.acpHistory().mapNotNull { it.commit as? StableAskUserEvent }.single().askId)

                    val steerAnswer = RequestUserInputResponse(mapOf("steer" to RequestUserInputAnswer(listOf("blue"))))
                    api.agent.submitAskUserAnswer(id, steer.askId, steerAnswer)
                    val prompt = withTimeout(8.seconds) { peer.requests.receive() }
                    prompt.historyOnboardingSql(id, "[User answered ask #${steer.askId.value}]\n- steer: blue")
                    peer.message(prompt, "received blue")
                    peer.finish(prompt)
                    api.agent.getRunningTurnFlow(id).first { !it }
                    val event = storage.acpHistory().mapNotNull { it.commit as? StableAskUserEvent }.single { it.askId == steer.askId }
                    assertEquals(steer.askId, event.askId)
                    assertEquals(steerAnswer, event.response)
                    val answered = storage.getAskUsersAt(storage.latestIndex()).associateBy { it.askId }
                    assertEquals(syncAnswer, answered.getValue(sync.askId).answer?.response)
                    assertEquals(steerAnswer, answered.getValue(steer.askId).answer?.response)
                }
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
                        val cursor = (storage.activeCursor(index) as? ContinuationCursor.Acp)?.externalSessionId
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
