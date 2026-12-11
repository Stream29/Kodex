package io.github.stream29.kodex.app.cloudbackend

import de.infix.testBalloon.framework.core.TestCompartment
import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.acp.backend.AcpLlmProvider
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
import io.github.stream29.kodex.agentturn.contract.TurnError
import io.github.stream29.kodex.agentturn.contract.TurnState
import io.github.stream29.kodex.agentturn.contract.ExecutionConfigurationIntent
import io.github.stream29.kodex.agentturn.contract.ExecutionRunnerTarget
import io.github.stream29.kodex.agentturn.contract.ResumeReason
import io.github.stream29.kodex.agentturn.contract.TurnControl
import io.github.stream29.kodex.agentturn.contract.TurnStore
import io.github.stream29.kodex.rpc.contract.http.BusinessRequests
import io.github.stream29.kodex.backend.http.CliStreamFrame
import io.github.stream29.kodex.rpc.contract.http.StatelessAgentBusiness
import io.github.stream29.kodex.rpc.models.TurnControlRequests
import io.github.stream29.kodex.tool.awaitevent.AwaitEventArguments
import io.github.stream29.kodex.tool.requestuserinput.RequestUserInputAnswer
import io.github.stream29.kodex.tool.requestuserinput.RequestUserInputArgs
import io.github.stream29.kodex.tool.requestuserinput.RequestUserInputQuestion
import io.github.stream29.kodex.tool.requestuserinput.RequestUserInputResponse
import io.ktor.client.HttpClient
import io.ktor.client.engine.cio.CIO
import kotlinx.coroutines.async
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.add
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.int
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import java.util.concurrent.atomic.AtomicInteger
import java.util.UUID
import kotlin.test.assertEquals
import kotlin.test.assertContains
import kotlin.test.assertFalse
import kotlin.test.assertFails
import kotlin.test.assertIs
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Clock
import kotlin.time.Duration.Companion.seconds

private val onlineCwd = AgentCwd(TurnControlDaemonId.value, "/provider-switch")
private val initialInput = StableUserMessage(listOf(ContentItem.InputText("durable input")))

private suspend fun TurnStore.awaitSwitchIdle(id: AgentId) = subscribeTurnState(id).first { it == TurnState.NotActive }

private fun switchTarget(cwd: AgentCwd, target: AgentProviderConfig) = ExecutionConfigurationIntent.Target(cwd, when (target) {
    is AgentProviderConfig.Acp -> ExecutionRunnerTarget.Acp(target.clientConfigId, target.configOverrides)
    is AgentProviderConfig.Responses -> ExecutionRunnerTarget.Responses(
        model = target.model, providerId = target.providerId,
    )
})

private suspend fun TurnStore.awaitQueueDrain(id: AgentId) {
    // The command can be queued before a worker acquires a lease. Read queue first, then wait
    // for release: the runner must acquire and bind the lease before dequeueing a command.
    subscribeControls(id).first { it.commands.isEmpty() }
    awaitSwitchIdle(id)
}

private suspend fun StatelessAgentBusiness.expectSwitchError(
    turns: TurnStore, id: AgentId, request: TurnControlRequests.SwitchLlm,
): TurnError = coroutineScope {
    val ready = CompletableDeferred<Unit>()
    val probe = TurnError("ready-${request.commandId}", "resume", "FIXTURE_READY", "Subscription readiness probe")
    val error = async {
        observeTurnErrors(id).first {
            if (it == probe) ready.complete(Unit)
            it.commandId == request.commandId
        }
    }
    val handshake = launch {
        while (!ready.isCompleted) {
            turns.publishTurnError(id, probe)
            delay(25)
        }
    }
    try {
        ready.await()
        assertEquals(request.commandId, switchLlm(id, request).commandId)
        error.await()
    } finally {
        handshake.cancelAndJoin()
        error.cancelAndJoin()
    }
}

private suspend fun DualCloudContext.switch(
    id: AgentId,
    target: AgentProviderConfig,
    cwd: AgentCwd = onlineCwd,
): Int {
    val storage = PostgresAgentStorage.open(database, id)
    val request = TurnControlRequests.SwitchLlm(
        UUID.randomUUID().toString(), storage.currentHead().revertClock, switchTarget(cwd, target),
    )
    withTestBearerBusiness("http://127.0.0.1:${nodeA.handle.boundPort}", operatorToken) { api ->
        assertEquals(request.commandId, api.turns.switchLlm(id, request).commandId)
    }
    nodeA.turnStore.awaitQueueDrain(id)
    val index = storage.latestIndex()
    val settings = storage.getSettingsAt(index)
    assertEquals(target, settings.runner.providerConfig)
    assertEquals(cwd, settings.cwd)
    return index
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
    index: Int,
    expectCheckpoint: Boolean,
): CompactionCheckpoint? {
    assertEquals(before + 1, index)
    assertEquals(index, latestIndex())
    val commits = at(index)
    val checkpoint = commits.filterIsInstance<CompactionCheckpoint>().singleOrNull()
    assertEquals(expectCheckpoint, checkpoint != null)
    val settings = commits.filterIsInstance<KodexAgentSettings>().single()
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
                    ctx.nodeA.turnStore.awaitSwitchIdle(id)

                    var before = storage.latestIndex()
                    val reuse = ctx.switch(id, AgentProviderConfig.Acp("controlled-acp", mapOf("fixture-option" to "ready")), cwd)
                    storage.assertSwitchIndex(before, reuse, expectCheckpoint = false)
                    assertEquals(original.sessionId, assertIs<ContinuationCursor.Acp>(storage.activeCursor(reuse)).externalSessionId)
                    peer.expectNoRequest()

                    before = storage.latestIndex()
                    val replay = ctx.switch(id, AgentProviderConfig.Acp("other-client"), cwd)
                    storage.assertSwitchIndex(before, replay, expectCheckpoint = false)
                    assertNull(storage.activeCursor(replay))
                    peer.expectNoRequest()
                    http.submitToA15(ctx, id, "after lossless switch")
                    val seeded = peer.requests.receive()
                    seeded.historyOnboardingSql(id, "after lossless switch")
                    assertNotEquals(original.sessionId, seeded.sessionId)
                    peer.message(seeded, "replayed")
                    peer.finish(seeded)
                    ctx.nodeA.turnStore.awaitSwitchIdle(id)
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
                    suspend fun idle(id: AgentId) = ctx.nodeB.turnStore.awaitSwitchIdle(id)
                    suspend fun submit(id: AgentId, text: String) = api.turns.submit(
                        id, TurnControlRequests.Submit(UUID.randomUUID().toString(), listOf(ContentItem.InputText(text))),
                    )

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
                    assertEquals(
                        listOf(StableContinuationInvalid("fork")),
                        historicalStorage.at(acpBoundary - 1).filterIsInstance<StableContinuationInvalid>(),
                    )
                    // The dual-node fixture has no SQL pool; give the SQL service a read-only pool
                    // against the same isolated schema without provisioning a cluster-wide role.
                    val creds = PostgresCredentials(fixture.pgUser, fixture.pgPassword)
                    PostgresDatabase.open(ctx.database.config, creds, readOnlyCredentials = creds).use { sqlDb ->
                        val sql = PostgresBackendAgentSqlService(sqlDb, sqlDb.ioDispatcher)
                        sql.expectFresh(source, "work later reverted", retainsResponses = true)
                        val fullBoundary = storage.latestIndex()
                        val full = HttpClient(CIO).use { http ->
                            val cli = TestCloudCliCommands(http, "http://127.0.0.1:${ctx.nodeB.handle.boundPort}", ctx.operatorToken)
                            val receipt = cli.run("agent", "fork", "--agent", source.value.toString()).operationResult()
                            AgentId(receipt.getValue("root_agent_id").jsonPrimitive.int)
                        }
                        assertEquals(3, setOf(source, historical, full).size)
                        assertEquals(
                            listOf(StableContinuationInvalid("fork")),
                            PostgresAgentStorage(ctx.database, full).at(fullBoundary).filterIsInstance<StableContinuationInvalid>(),
                        )
                        sql.expectFresh(historical, "continue historical fork", retainsResponses = false)
                        sql.expectFresh(full, "continue full fork", retainsResponses = true)

                        val epoch = storage.currentHead().revertClock
                        api.turns.revertTo(source, TurnControlRequests.RevertTo(UUID.randomUUID().toString(), epoch, acpBoundary))
                        ctx.nodeB.turnStore.awaitQueueDrain(source)
                        assertTrue(storage.cacheNonce() > epoch.value)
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
                storage.seedCommits(initialInput.copy(content = initialInput.content + ContentItem.InputImage(
                    imageUrl = "data:image/png;base64,AA==",
                )))
                val before = storage.seedCommits(StableAcpToolCall(
                    toolCallId = "old-tool", title = "Old tool", status = "completed",
                ))
                val result = ctx.switch(id, AgentProviderConfig.Acp("repair-target"))
                storage.assertSwitchIndex(before, result, expectCheckpoint = false)
                assertIs<StableAcpToolCall>(storage.at(before).single())
                assertEquals(2, assertIs<StableUserMessage>(storage.at(before - 1).single()).content.size)
                assertNull(storage.activeCursor(result))
            }
        }
    }

    test("an offline ACP source can be cleared and switched without inference on either provider") {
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
                storage.initialize(KodexAgentSettings(cwd = source, runner = runner))
                assertFalse(ctx.nodeB.handle.environmentHub.environments.value.any { it.environmentId.value == source.environmentId })
                storage.seedCommits(initialInput)
                storage.seedCommits(
                    StableAssistantMessage(listOf(ContentItem.OutputText("offline source answer"))),
                    StableContinuation(ContinuationCursor.Acp("offline-acp", source, "offline-external"), storage.cacheNonce()),
                )
                storage.seedCommits(StableUserMessage(listOf(ContentItem.InputText("start the interrupted remote tool"))))
                val beforeResponses = storage.seedCommits(UnstableSnapshot(listOf(PendingAcpToolCall(
                    toolCallId = "offline-tool", title = "Interrupted remote tool",
                ))))
                assertEquals("offline-tool", assertIs<PendingAcpToolCall>(
                    storage.getUnstableAtOrNull(beforeResponses).orEmpty().single(),
                ).toolCallId)
                withTestBearerBusiness("http://127.0.0.1:${ctx.nodeA.handle.boundPort}", ctx.operatorToken) { api ->
                    api.turns.clearPending(id, TurnControlRequests.AtEpoch(UUID.randomUUID().toString(), storage.currentHead().revertClock))
                    ctx.nodeA.turnStore.awaitQueueDrain(id)
                }
                val responses = ctx.switch(id, AgentProviderConfig.Responses(provider, OpenAiModelId("test-model")))
                val failed = storage.acpHistory().single { (it.commit as? StableAcpToolCall)?.toolCallId == "offline-tool" }
                assertEquals("failed", assertIs<StableAcpToolCall>(failed.commit).status)
                assertTrue(failed.index > beforeResponses)
                assertTrue(storage.getUnstableAtOrNull(responses).orEmpty().isEmpty())
                storage.assertSwitchIndex(failed.index, responses, expectCheckpoint = false)
                assertEquals(0, summaries.get())
                assertNull(storage.activeCursor(responses))

                storage.seedCommits(initialInput)
                val beforeAcp = storage.seedCommits(StableAssistantMessage(
                    listOf(ContentItem.OutputText("retain this Responses answer")),
                ))
                val acp = ctx.switch(id, AgentProviderConfig.Acp("controlled-acp"))
                storage.assertSwitchIndex(beforeAcp, acp, expectCheckpoint = false)
                assertEquals("retain this Responses answer", assertIs<StableAssistantMessage>(storage.at(beforeAcp).single()).text)
                assertNull(storage.activeCursor(acp))
                assertEquals(0, summaries.get(), "The ACP target must not call the old Responses provider")
                peer.expectNoRequest()
            }
        }
    }

    test("switchLlm rejects a parked await until ClearPending disarms its outbox deadline") {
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
                val arguments = AwaitEventArguments(message = "Park before switching", timeoutSeconds = 120)
                val pending = PendingAwait(
                    "parked-switch", arguments = arguments, timeoutAt = arguments.timeoutAt(now), armedForAgentId = id,
                )
                storage.seedCommits(initialInput)
                val frontier = storage.currentMainTrackFrontier()
                val parked = storage.commitIfAt(
                    frontier.revertClock, frontier.turnClock, frontier.mainTrackIndex,
                    listOf(UnstableSnapshot(listOf(pending))), now,
                )
                val head = storage.currentHead()
                fun hasTimeout() = ctx.database.jdbcDataSource.connection.use { c ->
                    c.prepareStatement("select 1 from pg_wakeup_outbox where agent_id = ? and command_id = ?").use { statement ->
                        statement.setInt(1, id.value)
                        statement.setString(2, "await-timeout:${head.revertClock.value}:${pending.callId}")
                        statement.executeQuery().use { it.next() }
                    }
                }
                assertTrue(hasTimeout())

                withTestBearerBusiness("http://127.0.0.1:${ctx.nodeA.handle.boundPort}", ctx.operatorToken) { api ->
                    val request = TurnControlRequests.SwitchLlm(
                        UUID.randomUUID().toString(), head.revertClock,
                        switchTarget(onlineCwd, AgentProviderConfig.Acp("controlled-acp")),
                    )
                    val failure = api.turns.expectSwitchError(ctx.nodeA.turnStore, id, request)
                    ctx.nodeA.turnStore.awaitQueueDrain(id)
                    assertEquals("PendingTools", failure.code)
                    assertEquals(head, storage.currentHead())
                    assertEquals(listOf(pending), storage.getUnstableAtOrNull(parked))
                    assertTrue(hasTimeout())

                    api.turns.clearPending(id, TurnControlRequests.AtEpoch(UUID.randomUUID().toString(), head.revertClock))
                    ctx.nodeA.turnStore.awaitQueueDrain(id)
                }

                val switched = ctx.switch(id, AgentProviderConfig.Acp("controlled-acp"))
                val settled = storage.acpHistory().single { it.commit is StableAwait }
                val cleared = assertIs<StableAwait>(settled.commit)
                assertEquals(pending.callId, cleared.callId)
                assertIs<StableAwaitEventResult.Failure>(cleared.result)
                assertTrue(settled.index > parked)
                storage.assertSwitchIndex(settled.index, switched, expectCheckpoint = false)
                assertTrue(storage.getUnstableAtOrNull(switched).orEmpty().isEmpty())
                assertFalse(hasTimeout())
                assertEquals(0, responsesCalls.get())
                peer.expectNoRequest()
            }
        }
    }

    test("a leading ACP binding switch cancels active tools and automatically resumes under the new binding") {
        val peer = ControlledAcpPeer()
        withTimeout(45.seconds) {
            withDualCloudBackend(stack(), acpPeer = peer) { ctx ->
                val id = ctx.createAcpRoot()
                ctx.registerAcpProfile("tool-target")
                val storage = PostgresAgentStorage(ctx.database, id)
                val origin = "http://127.0.0.1:${ctx.nodeA.handle.boundPort}"
                withTestBearerBusiness(origin, ctx.operatorToken) { api ->
                    api.turns.submit(id, TurnControlRequests.Submit(
                        UUID.randomUUID().toString(), listOf(ContentItem.InputText("Run the fixture tool")),
                    ))
                    val prompt = peer.nextPrompt("Run the fixture tool")
                    val lease = assertIs<TurnState.Active>(ctx.nodeB.turnStore.getTurnState(id)).leaseId
                    peer.update(prompt, buildJsonObject {
                        put("sessionUpdate", "tool_call")
                        put("toolCallId", "held-tool")
                        put("title", "Held tool")
                        put("status", "in_progress")
                    })
                    while (storage.getUnstableAtOrNull(storage.latestIndex()).orEmpty().none {
                            it is PendingAcpToolCall && it.toolCallId == "held-tool"
                        }) delay(20)
                    val frontier = storage.currentMainTrackFrontier()
                    val current = storage.getSettingsAt(frontier.mainTrackIndex)
                    val target = AgentProviderConfig.Acp("tool-target")
                    val command = TurnControlRequests.SwitchLlm(
                        UUID.randomUUID().toString(), frontier.revertClock,
                        ExecutionConfigurationIntent.Target(current.cwd, ExecutionRunnerTarget.Acp(target.clientConfigId)),
                    )
                    assertEquals(command.commandId, api.turns.switchLlm(id, command).commandId)
                    val queued = assertIs<TurnControl.ReconfigureExecution>(
                        ctx.nodeA.turnStore.listControlsWithVersion(id).commands.single(),
                    )
                    assertEquals(command.commandId, queued.commandId)
                    assertEquals(frontier, storage.currentMainTrackFrontier())

                    val cancel = withTimeout(8.seconds) { peer.requests.receive() }
                    assertEquals("session/cancel", cancel.method)
                    assertEquals(prompt.bridgeId, cancel.bridgeId)
                    assertEquals(prompt.sessionId, cancel.sessionId)
                    assertEquals(frontier, storage.currentMainTrackFrontier())
                    assertEquals(lease, assertIs<TurnState.Active>(ctx.nodeB.turnStore.getTurnState(id)).leaseId)
                    peer.expectNoRequest()
                    peer.finish(prompt, "cancelled")

                    val resumed = withTimeout(8.seconds) { peer.requests.receive() }
                    resumed.historyOnboardingSql(id, AcpLlmProvider.continuationPrompt(ResumeReason.ExecutionReconfigured))
                    assertNotEquals(prompt.bridgeId, resumed.bridgeId)
                    assertNotEquals(prompt.sessionId, resumed.sessionId)
                    val applied = storage.latestIndex()
                    val history = storage.acpHistory()
                    val tool = history.single { (it.commit as? StableAcpToolCall)?.toolCallId == "held-tool" }
                    assertEquals("failed", assertIs<StableAcpToolCall>(tool.commit).status)
                    val switched = history.first {
                        (it.commit as? KodexAgentSettings)?.runner?.providerConfig == target
                    }
                    assertTrue(tool.index < switched.index)
                    assertEquals(target, storage.getSettingsAt(applied).runner.providerConfig)
                    assertTrue(storage.getUnstableAtOrNull(applied).orEmpty().isEmpty())
                    assertEquals(lease, assertIs<TurnState.Active>(ctx.nodeB.turnStore.getTurnState(id)).leaseId)
                    assertEquals(listOf("Run the fixture tool"), history.mapNotNull { it.commit as? StableUserMessage }
                        .flatMap { it.content }.filterIsInstance<ContentItem.InputText>().map { it.text })
                    assertTrue(history.none { it.commit is StableTurnAborted })

                    peer.message(resumed, "continued under the new binding")
                    peer.finish(resumed)
                    ctx.nodeA.turnStore.awaitQueueDrain(id)
                    assertEquals(resumed.sessionId, assertIs<ContinuationCursor.Acp>(storage.activeCursor()).externalSessionId)
                    ctx.switch(id, current.runner.providerConfig, current.cwd)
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
                    fun question(id: String) = RequestUserInputArgs(listOf(RequestUserInputQuestion(id, "Fixture", "Choose a value")))
                    val agent = ctx.nodeB.services.agent
                    val steer = agent.createAskUser(id, BusinessRequests.CreateAsk(question("steer"), AskUserDeliveryMode.SteerTurn))
                    val sync = agent.createAskUser(id, BusinessRequests.CreateAsk(question("sync"), AskUserDeliveryMode.SynchronousCli))
                    val syncWait = async {
                        HttpClient(CIO).use { http ->
                            val cli = TestCloudCliCommands(http, "http://127.0.0.1:${ctx.nodeB.handle.boundPort}", ctx.operatorToken)
                            val frames = cli.run("ask", "wait", "--agent", id.value.toString(), "--ask", sync.askId.value.toString())
                                .successfulFrames()
                            val stdout = assertIs<CliStreamFrame.Stdout>(frames.single())
                            Json.decodeFromString(RequestUserInputResponse.serializer(), stdout.text)
                        }
                    }

                    for (target in listOf(responses, AgentProviderConfig.Acp("ask-target"))) {
                        val switched = ctx.switch(id, target, cwd)
                        assertEquals(setOf(steer, sync), storage.getAskUsersAt(switched).toSet())
                        assertFalse(syncWait.isCompleted)
                        peer.expectNoRequest()
                    }

                    val syncAnswer = RequestUserInputResponse(mapOf("sync" to RequestUserInputAnswer(listOf("green"))))
                    api.turns.submitAskUserAnswer(id, sync.askId, TurnControlRequests.SubmitAskUserAnswer(UUID.randomUUID().toString(), syncAnswer))
                    assertEquals(syncAnswer, syncWait.await())
                    peer.expectNoRequest()
                    assertTrue(storage.acpHistory().none { it.commit is StableAskUserEvent })
                    assertTrue(ctx.nodeB.turnStore.listControlsWithVersion(id).commands.isEmpty())
                    assertEquals(TurnState.NotActive, ctx.nodeB.turnStore.getTurnState(id))
                    val answeredSync = storage.getAskUsersAt(storage.latestIndex()).single { it.askId == sync.askId }
                    assertEquals(AskUserDeliveryMode.SynchronousCli, answeredSync.deliveryMode)
                    assertEquals(syncAnswer, answeredSync.answer?.response)

                    val steerAnswer = RequestUserInputResponse(mapOf("steer" to RequestUserInputAnswer(listOf("blue"))))
                    api.turns.submitAskUserAnswer(id, steer.askId, TurnControlRequests.SubmitAskUserAnswer(UUID.randomUUID().toString(), steerAnswer))
                    val prompt = peer.nextPrompt("[User answered ask #${steer.askId.value}]\n- steer: blue")
                    peer.message(prompt, "received blue")
                    peer.finish(prompt)
                    ctx.nodeB.turnStore.awaitSwitchIdle(id)
                    val event = storage.acpHistory().mapNotNull { it.commit as? StableAskUserEvent }.single()
                    assertEquals(steer.askId, event.askId)
                    assertEquals(steerAnswer, event.response)
                    val answered = storage.getAskUsersAt(storage.latestIndex()).associateBy { it.askId }
                    assertEquals(syncAnswer, answered.getValue(sync.askId).answer?.response)
                    assertEquals(steerAnswer, answered.getValue(steer.askId).answer?.response)
                    assertEquals(AskUserDeliveryMode.SteerTurn, answered.getValue(steer.askId).deliveryMode)
                }
            }
        }
    }

    test("an unreadable checkpoint publishes a live replay error for both Patch and Target") {
        withTimeout(45.seconds) {
            withDualCloudBackend(stack(), acpPeer = ControlledAcpPeer()) { ctx ->
                val provider = checkNotNull(ctx.nodeA.services.providerStore.defaultLlmProviderId())
                val original = AgentProviderConfig.Responses(provider, OpenAiModelId("test-model"))
                val id = createInitializedUnopenedRootAgent(ctx, runner = AgentRunnerSettings.Responses(original))
                val storage = PostgresAgentStorage(ctx.database, id)
                val settings = storage.getSettingsAt(0)
                storage.seedCommits(initialInput)
                val before = storage.seedCommits(StableContextCompaction(encryptedContent = ""))
                val epoch = storage.currentHead().revertClock
                withTestBearerBusiness("http://127.0.0.1:${ctx.nodeA.handle.boundPort}", ctx.operatorToken) { api ->
                    val patch = TurnControlRequests.SwitchLlm(
                        UUID.randomUUID().toString(), epoch, ExecutionConfigurationIntent.Patch.Model(OpenAiModelId("changed")),
                    )
                    val patchError = api.turns.expectSwitchError(ctx.nodeA.turnStore, id, patch)
                    val target = TurnControlRequests.SwitchLlm(
                        UUID.randomUUID().toString(), epoch,
                        switchTarget(settings.cwd, original.copy(model = OpenAiModelId("changed"))),
                    )
                    val targetError = api.turns.expectSwitchError(ctx.nodeA.turnStore, id, target)
                    for (error in listOf(patchError, targetError)) {
                        assertEquals("DIRECT_REPLAY:UnreadableNativeCheckpoint", error.code)
                        assertContains(error.message, "checkpoint")
                    }
                    assertEquals(patchError.message, targetError.message)
                }
                assertEquals(before, storage.latestIndex())
            }
        }
    }

    test("a resident ACP configuration patch settles during the prompt and idle observations preserve durable overrides") {
        val peer = ControlledAcpPeer(confirmConfigWrites = true)
        withTimeout(45.seconds) {
            withDualCloudBackend(stack(), acpPeer = peer) { ctx ->
                val id = ctx.createAcpRoot()
                val storage = PostgresAgentStorage(ctx.database, id)
                HttpClient(CIO).use { http ->
                    http.submitToA15(ctx, id, "hold this prompt")
                    val prompt = peer.nextPrompt("hold this prompt")
                    val lease = assertIs<TurnState.Active>(ctx.nodeB.turnStore.getTurnState(id)).leaseId
                    withTestBearerBusiness("http://127.0.0.1:${ctx.nodeB.handle.boundPort}", ctx.operatorToken) { api ->
                        val options = api.agent.setAcpConfigOption(id, "fixture-option", "live")
                        assertEquals("live", options.single().currentValue)
                        val runner = assertIs<AgentRunnerSettings.Acp>(storage.getSettingsAt(storage.latestIndex()).runner)
                        assertEquals("live", runner.providerConfig.configOverrides["fixture-option"])
                        assertEquals("live", runner.lastKnownConfigOptions.single().currentValue)
                        assertEquals(lease, assertIs<TurnState.Active>(ctx.nodeB.turnStore.getTurnState(id)).leaseId)
                        peer.message(prompt, "done")
                        peer.finish(prompt)
                        ctx.nodeB.turnStore.awaitSwitchIdle(id)
                        val idleHead = storage.currentHead()
                        peer.update(prompt, buildJsonObject {
                            put("sessionUpdate", "config_option_update")
                            put("configOptions", buildJsonArray {
                                add(buildJsonObject { put("id", "fixture-option"); put("currentValue", "idle-observed") })
                            })
                        })
                        val observed = withTimeout(8.seconds) {
                            api.turns.observeAcpConfigOptions(id).first { options ->
                                options.any { it.id == "fixture-option" && it.currentValue == "idle-observed" }
                            }
                        }
                        assertEquals("idle-observed", observed.single { it.id == "fixture-option" }.currentValue)
                        val durable = assertIs<AgentRunnerSettings.Acp>(storage.getSettingsAt(storage.latestIndex()).runner)
                        assertEquals("live", durable.providerConfig.configOverrides["fixture-option"])
                        assertEquals("live", durable.lastKnownConfigOptions.single { it.id == "fixture-option" }.currentValue)
                        assertEquals(idleHead, storage.currentHead())
                        peer.expectNoRequest()
                    }
                }
            }
        }
    }

    test("a busy ACP live write retains earlier overrides while a leading option switch cancels and automatically resumes") {
        val peer = ControlledAcpPeer(confirmConfigWrites = true, rejectConfigWriteOnce = "idle-only")
        withTimeout(45.seconds) {
            withDualCloudBackend(stack(), acpPeer = peer) { ctx ->
                val id = ctx.createAcpRoot()
                val storage = PostgresAgentStorage(ctx.database, id)
                HttpClient(CIO).use { http ->
                    http.submitToA15(ctx, id, "continue this work")
                    val prompt = peer.nextPrompt("continue this work")
                    val lease = assertIs<TurnState.Active>(ctx.nodeB.turnStore.getTurnState(id)).leaseId
                    withTestBearerBusiness("http://127.0.0.1:${ctx.nodeB.handle.boundPort}", ctx.operatorToken) { api ->
                        api.agent.setAcpConfigOption(id, "fixture-option", "first")
                        val confirmed = storage.currentHead()
                        val rejected = assertFails { api.agent.setAcpConfigOption(id, "idle-only", "second") }
                        assertContains(rejected.message.orEmpty(), "Prompt in progress")
                        assertEquals(confirmed, storage.currentHead())
                        val original = assertIs<AgentRunnerSettings.Acp>(storage.getSettingsAt(storage.latestIndex()).runner)
                        assertEquals(mapOf("fixture-option" to "first"), original.providerConfig.configOverrides)
                        val head = storage.currentHead()
                        val command = TurnControlRequests.SwitchLlm(
                            UUID.randomUUID().toString(), head.revertClock,
                            ExecutionConfigurationIntent.Patch.AcpOption("idle-only", "second"),
                        )
                        assertEquals(command.commandId, api.turns.switchLlm(id, command).commandId)
                        assertEquals(head, storage.currentHead())
                        val cancel = withTimeout(8.seconds) { peer.requests.receive() }
                        assertEquals("session/cancel", cancel.method)
                        assertEquals(prompt.bridgeId, cancel.bridgeId)
                        assertEquals(prompt.sessionId, cancel.sessionId)
                        assertEquals(head, storage.currentHead())
                        assertEquals(lease, assertIs<TurnState.Active>(ctx.nodeB.turnStore.getTurnState(id)).leaseId)
                        peer.expectNoRequest()
                        peer.finish(prompt, "cancelled")

                        val resumed = peer.nextPrompt(AcpLlmProvider.continuationPrompt(ResumeReason.ExecutionReconfigured))
                        assertEquals(prompt.bridgeId, resumed.bridgeId)
                        assertEquals(prompt.sessionId, resumed.sessionId)
                        assertEquals(lease, assertIs<TurnState.Active>(ctx.nodeB.turnStore.getTurnState(id)).leaseId)
                        val runner = assertIs<AgentRunnerSettings.Acp>(storage.getSettingsAt(storage.latestIndex()).runner)
                        assertEquals(mapOf("fixture-option" to "first", "idle-only" to "second"), runner.providerConfig.configOverrides)
                        assertTrue(storage.acpHistory().none { it.commit is StableTurnAborted })
                        peer.message(resumed, "continued with both options")
                        peer.finish(resumed)
                        ctx.nodeB.turnStore.awaitQueueDrain(id)
                    }
                    val beforeIdle = storage.latestIndex()
                    assertEquals(
                        mapOf("fixture-option" to "first", "idle-only" to "second"),
                        assertIs<AgentRunnerSettings.Acp>(storage.getSettingsAt(beforeIdle).runner).providerConfig.configOverrides,
                    )
                    val target = AgentProviderConfig.Acp("controlled-acp", mapOf("fixture-option" to "first", "idle-only" to "idle"))
                    val idle = ctx.switch(id, target, storage.getSettingsAt(beforeIdle).cwd)
                    storage.assertSwitchIndex(beforeIdle, idle, expectCheckpoint = false)
                    assertEquals(prompt.sessionId, assertIs<ContinuationCursor.Acp>(storage.activeCursor(idle)).externalSessionId)
                    peer.expectNoRequest()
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
                        ctx.nodeA.turnStore.awaitSwitchIdle(id)
                        val before = storage.latestIndex()
                        withTestBearerBusiness("http://127.0.0.1:${ctx.nodeA.handle.boundPort}", ctx.operatorToken) {
                            it.turns.compact(id, TurnControlRequests.AtEpoch(UUID.randomUUID().toString(), storage.currentHead().revertClock))
                        }
                        if (native) {
                            val slash = peer.nextPrompt("/compact")
                            assertEquals(prompt.bridgeId, slash.bridgeId)
                            assertEquals(prompt.sessionId, slash.sessionId)
                            peer.finish(slash)
                        } else {
                            peer.expectNoRequest()
                        }
                        ctx.nodeA.turnStore.awaitQueueDrain(id)
                        val index = storage.latestIndex()
                        assertTrue(index > before)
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
                            ctx.nodeA.turnStore.awaitSwitchIdle(id)
                        }
                    }
                }
            }
        }
    }
}
