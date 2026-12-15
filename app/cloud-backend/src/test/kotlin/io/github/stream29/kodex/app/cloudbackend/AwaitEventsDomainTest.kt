package io.github.stream29.kodex.app.cloudbackend

import de.infix.testBalloon.framework.core.TestCompartment
import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.agentstorage.cleanmodels.*
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AskUserDeliveryMode
import io.github.stream29.kodex.agentstorage.postgres.eventrouter.*
import io.github.stream29.kodex.app.cloudbackend.cli.core.*
import io.github.stream29.kodex.app.cloudbackend.cli.streaming.*
import io.github.stream29.kodex.backend.http.CliInvocation
import io.github.stream29.kodex.backend.http.CliResumeCursor
import io.github.stream29.kodex.backend.http.CliStreamFrame
import io.github.stream29.kodex.rpc.contract.http.BusinessRequests
import io.github.stream29.kodex.tool.requestuserinput.*
import io.ktor.client.HttpClient
import io.ktor.client.engine.cio.CIO
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.toList
import kotlinx.serialization.json.*
import kotlin.test.*
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

private suspend fun CliResult.Stream.framesList() = withTimeout(5.seconds) { frames.toList() }
private suspend fun CliResult.Stream.cursor() = assertIs<CliResumeCursor.EventAwait>(
    assertIs<CliStreamFrame.Reconnect>(framesList().single()).cursor,
)
private suspend fun CliResult.Stream.stdoutJson(): JsonObject {
    val output = framesList()
    assertEquals(2, output.size, output.toString())
    assertEquals(CliStreamFrame.Exit(0), output.last())
    return Json.parseToJsonElement(assertIs<CliStreamFrame.Stdout>(output.first()).text).jsonObject
}

val eventAwaitDomainTest by testSuite(compartment = { TestCompartment.RealTime }) {
    val stack = testFixture { ManagedTwoPieceStack.fromEnvironment() }
    val admin = testFixture { openCloudPostgresAdminPool() } closeWith { closeAsync() }

    test("PG handoff permits repeated lost-frame recovery but does not renew or overwrite a new claimant") {
        withDualCloudBackend(stack(), adminPool = admin()) { ctx ->
            val agent = createInitializedUnopenedRootAgent(ctx)
            val other = createInitializedUnopenedRootAgent(ctx)
            val turns = ctx.nodeA.turnStore
            val policy = WaitAttachmentPolicy(reconnectGrace = 3.seconds)
            val store = EventAwaitAttachmentStore(ctx.database, policy)
            fun engine(cut: Boolean): CliEngine {
                val draining = CompletableDeferred<Unit>().apply { if (cut) complete(Unit) }
                val waits = CliEventWaits(store, turns, draining, null, policy.heartbeatLease, null, { false })
                return CliEngine(CliHandlers().apply { registerCliEventAwaitCommand(waits) })
            }
            val first = engine(true)
            val next = engine(false)
            val id = "agent:${agent.value}:stopped:1"
            val args = listOf("event", "await", "--event", id, "--timeout", "60")
            val terminal = AgentCliHostKey(agent, "terminal", TurnControlDaemonId, terminalId = FakeCliCoreBackend.SampleTerminalRef)
            val terminalCursor = assertIs<CliResult.Stream>(first.execute(agentContext(terminal, args))).cursor()
            val terminalRow = checkNotNull(store.readWaitRecord(AwaitId(terminalCursor.awaitId)))
            assertEquals(EventWaitMode.External, terminalRow.mode)
            assertEquals("agent:${agent.value}:terminal:${FakeCliCoreBackend.SampleTerminalRef.value}", terminalRow.principal)
            suspend fun resume(cursor: CliResumeCursor.EventAwait) = assertIs<CliResult.Stream>(
                next.execute(operatorContext(CliInvocation.Resume(cursor))),
            )
            suspend fun reject(stream: CliResult.Stream, code: String) {
                assertEquals(listOf<CliStreamFrame?>(CliStreamFrame.Stderr("$code\n"), CliStreamFrame.Exit(1)), stream.framesList())
            }
            reject(resume(terminalCursor), "FORBIDDEN")
            reject(resume(CliResumeCursor.EventAwait(Long.MAX_VALUE, 0)), "CURSOR_EXPIRED")
            for ((event, code) in listOf(
                "bad" to "INVALID_EVENT_ID", "await:1:timeout" to "FORBIDDEN",
                "agent:2147483647:stopped:1" to "NOT_FOUND", "agent:${agent.value}:stopped:9" to "UNISSUED_GENERATION",
                id to "INVALID_EVENT_ID",
            )) reject(assertIs<CliResult.Stream>(first.execute(operatorContext(args + listOf("--event", event)))), code)
            assertEquals(2, assertIs<CliResult.Text>(first.execute(operatorContext(listOf("event", "await", "--timeout", "1")))).exitCode)
            val segment = assertIs<CliResult.Stream>(first.execute(operatorContext(args + listOf("--event", "agent:${other.value}:stopped:1"))))
            val cursor = segment.cursor()
            val key = AwaitId(cursor.awaitId)
            val before = checkNotNull(store.readWaitRecord(key))
            assertEquals(1L, cursor.attachVersion)
            assertFalse(before.attachClaimed)
            repeat(2) {
                assertEquals(cursor, resume(cursor.copy(attachVersion = 0)).cursor())
                assertEquals(before, store.readWaitRecord(key))
            }
            val claimed = resume(cursor)
            val attached = checkNotNull(store.readWaitRecord(key))
            assertEquals(before.attachSeq + 1, attached.attachSeq)
            reject(resume(cursor), "BUSY")
            checkNotNull(segment.onDisconnect)(false)
            assertEquals(attached, store.readWaitRecord(key))
            checkNotNull(claimed.onDisconnect)(false)
            val reclaimed = resume(cursor)
            val current = checkNotNull(store.readWaitRecord(key))
            assertEquals(attached.attachSeq + 1, current.attachSeq)
            assertFalse(store.disconnectAttachment(key, io.github.stream29.kodex.agentturn.contract.AcpWaitTicket(
                attached.attachVersion, attached.attachSeq, checkNotNull(attached.attachHandle),
            )))
            assertEquals(current, store.readWaitRecord(key))
            checkNotNull(reclaimed.onDisconnect)(false)
        }
    }

    test("cross-session Ask creator and observers retain their owner, target and epoch through handoff and rollback") {
        withDualCloudBackend(stack(), adminPool = admin()) { ctx ->
            val agent = createInitializedUnopenedRootAgent(ctx)
            val other = createInitializedUnopenedRootAgent(ctx)
            val service = ctx.nodeA.services.agent
            val policy = WaitAttachmentPolicy(reconnectGrace = 2.seconds)
            val store = EventAwaitAttachmentStore(ctx.database, policy)
            val backend = object : CliCoreBackend by FakeCliCoreBackend() {
                override suspend fun readAskUserAtCurrentEpoch(agentId: AgentId, askId: AskId) =
                    service.readAskUserAtCurrentEpoch(agentId, askId)
            }
            fun engine(short: Boolean): CliEngine {
                val waits = CliEventWaits(store, ctx.nodeA.turnStore, CompletableDeferred(), null, policy.heartbeatLease,
                    null, { false }, if (short) 60.milliseconds else 10.seconds)
                return CliEngine(CliHandlers().apply {
                    registerCliEventAwaitCommand(waits)
                    registerCliAskWaitCommands(backend, service, waits)
                })
            }
            val first = engine(true)
            val second = engine(false)
            val caller = AgentCliHostKey(other, "ask-source", TurnControlDaemonId, terminalId = FakeCliCoreBackend.SampleTerminalRef)
            val identity = agentContext(caller, emptyList()).identity
            suspend fun stream(vararg args: String) = assertIs<CliResult.Stream>(first.execute(agentContext(caller, args.toList())))
            suspend fun resume(cursor: CliResumeCursor.EventAwait) = assertIs<CliResult.Stream>(
                second.execute(CliContext(identity, CliInvocation.Resume(cursor))),
            )
            val questions = """{"questions":[{"id":"q","header":"H","question":"Continue?"}]}"""
            suspend fun create() = stream("ask", "create", "--agent", "${agent.value}", "--wait", "--json", questions)
            val creator = create().cursor()
            val row = checkNotNull(store.readWaitRecord(AwaitId(creator.awaitId)))
            assertEquals(EventWaitMode.AskCreator, row.mode)
            assertEquals(agent, row.agentId)
            assertEquals("agent:${other.value}:terminal:${FakeCliCoreBackend.SampleTerminalRef.value}", row.principal)
            val ask = checkNotNull(row.askId)
            val epoch = checkNotNull(row.epoch)
            assertEquals(AskUserDeliveryMode.SynchronousCli, service.readAskUserAtEpoch(agent, ask, epoch)?.deliveryMode)
            assertNull(service.readAskUserAtCurrentEpoch(other, ask))
            val target = DynamicEventId.Resolved(agent, epoch, ask).encode()
            suspend fun observe() = stream("ask", "wait", "--agent", "${agent.value}", "${ask.value}")
            val observer = observe().cursor()
            checkNotNull(observe().onDisconnect)(false)
            val targetIdentity = agentContext(caller.copy(agentId = agent), emptyList()).identity
            for (cursor in listOf(creator, observer)) {
                val foreign = assertIs<CliResult.Stream>(second.execute(CliContext(targetIdentity, CliInvocation.Resume(cursor))))
                assertEquals(CliStreamFrame.Stderr("FORBIDDEN\n"), foreign.framesList().first())
            }
            val raw = stream("event", "await", "--event", "agent:${other.value}:stopped:1", "--event", target).cursor()
            val pending = listOf(creator, observer, raw).map { resume(it) }
            val results = pending.map { async { it.stdoutJson() } }
            delay(100)
            assertTrue(checkNotNull(service.readAskUserAtEpoch(agent, ask, epoch)).isPending)
            val answer = RequestUserInputResponse(mapOf("q" to RequestUserInputAnswer(listOf("yes"))))
            ctx.nodeB.services.agent.submitAskUserAnswer(agent, ask, BusinessRequests.SubmitAnswer(epoch, answer))
            val expected = CliJson.encodeToJsonElement(RequestUserInputResponse.serializer(), answer)
            assertEquals(expected, results[0].await())
            assertEquals(expected, results[1].await())
            assertEquals(JsonPrimitive(target), results[2].await()["event_id"])
            assertEquals(expected, resume(observer).stdoutJson())
            assertEquals(expected, assertIs<CliResult.Stream>(first.execute(operatorContext(
                listOf("ask", "wait", "--agent", "${agent.value}", "--ask", "${ask.value}"),
            ))).stdoutJson())
            assertNull(service.readAskUserAtCurrentEpoch(agent, AskId(ask.value + 1)))
            assertEquals(JsonPrimitive("occurred"), resume(raw).stdoutJson()["type"])
            val abandoned = create().cursor()
            val old = checkNotNull(store.readWaitRecord(AwaitId(abandoned.awaitId)))
            val abandonedId = checkNotNull(old.askId)
            assertTrue(checkNotNull(service.readAskUserAtEpoch(agent, abandonedId, epoch)).isPending)
            val restarted = EventAwaitAttachmentStore(ctx.database, policy)
            withTimeout(6.seconds) {
                while (checkNotNull(service.readAskUserAtEpoch(agent, abandonedId, epoch)).isPending) {
                    restarted.sweepAttachmentsAndRetention(ctx.nodeB.turnStore)
                    delay(100)
                }
            }
            assertEquals(CliStreamFrame.Stderr("ASK_ALREADY_CANCELLED\n"), resume(abandoned).framesList().first())

            // A newly issued ask may reuse its local ID; neither an old cursor nor an old
            // cleanup receipt can move to the new epoch.
            val oldCursor = create().cursor()
            val oldRow = checkNotNull(store.readWaitRecord(AwaitId(oldCursor.awaitId)))
            val storage = io.github.stream29.kodex.agentstorage.postgres.PostgresAgentStorage(ctx.database, agent)
            val frontier = storage.currentMainTrackFrontier()
            storage.revertTo(frontier.revertClock, frontier.turnClock, 0)
            val newCursor = create().cursor()
            val newRow = checkNotNull(store.readWaitRecord(AwaitId(newCursor.awaitId)))
            assertNotEquals(oldRow.epoch, newRow.epoch)
            assertEquals(ask, newRow.askId)
            assertEquals(expected, resume(creator).stdoutJson())
            assertEquals(CliStreamFrame.Stderr("ASK_ALREADY_CANCELLED\n"), resume(oldCursor).framesList().first())
            assertTrue(checkNotNull(service.readAskUserAtCurrentEpoch(agent, ask)).first.isPending)
            checkNotNull(resume(newCursor).onDisconnect)(false)
            val stale = stream("event", "await", "--event", "agent:${agent.value}:ask:${epoch.value}:999:resolved")
            assertEquals(CliStreamFrame.Stderr("STALE_GENERATION\n"), stale.framesList().first())
        }
    }

    test("only a matching live ACP attachment opens a managed wait; synchronous Ask never preempts its prompt") {
        val peer = ControlledAcpPeer()
        withDualCloudBackend(stack(), adminPool = admin(), acpPeer = peer) { ctx ->
            val agent = ctx.createAcpRoot()
            HttpClient(CIO).use { it.submitToA15(ctx, agent, "waiting") }
            val request = peer.nextPrompt("waiting")
            try {
                val node = ctx.nodeB
                val scope = checkNotNull(node.turnStore.inspectCurrentAcpPromptScope(agent)).first
                val host = AgentCliHostKey(agent, scope.invocationId, TurnControlDaemonId, peer.generation)
                val store = EventAwaitAttachmentStore(ctx.database)
                val waits = CliEventWaits(store, node.turnStore, CompletableDeferred(), null, 30.seconds, node.bridges,
                    { true }, 100.milliseconds)
                val engine = CliEngine(CliHandlers().apply {
                    registerCliEventAwaitCommand(waits)
                    registerCliAskWaitCommands(FakeCliCoreBackend(), node.services.agent, waits)
                })
                val args = listOf("event", "await", "--timeout", "60")
                val stale = assertIs<CliResult.Stream>(engine.execute(agentContext(host.copy(invocationId = "stale"), args)))
                assertEquals(CliStreamFrame.Stderr("FORBIDDEN\n"), stale.framesList().first())
                assertEquals(2, assertIs<CliResult.Text>(engine.execute(agentContext(host, args.take(2)))).exitCode)
                val cursor = assertIs<CliResult.Stream>(engine.execute(agentContext(host, args))).cursor()
                val row = checkNotNull(store.readWaitRecord(AwaitId(cursor.awaitId)))
                assertEquals(EventWaitMode.Acp, row.mode)
                assertNull(row.attachHandle)
                assertFalse(row.awaitId in node.turnStore.inspectControlsAndAcpScope(agent, scope).liveAwaitIds)
                val askStream = assertIs<CliResult.Stream>(engine.execute(agentContext(host, listOf(
                    "ask", "create", "--wait", "--json", """{"questions":[{"id":"q","header":"H","question":"Q?"}]}""",
                ))))
                val askCursor = askStream.cursor()
                val askRow = checkNotNull(store.readWaitRecord(AwaitId(askCursor.awaitId)))
                assertEquals(EventWaitMode.AskCreator, askRow.mode)
                val answer = RequestUserInputResponse(mapOf("q" to RequestUserInputAnswer(listOf("ok"))))
                node.services.agent.submitAskUserAnswer(agent, checkNotNull(askRow.askId), BusinessRequests.SubmitAnswer(scope.epoch, answer))
                val resumed = CliContext(agentContext(host, args).identity, CliInvocation.Resume(askCursor))
                assertEquals(CliJson.encodeToJsonElement(RequestUserInputResponse.serializer(), answer),
                    assertIs<CliResult.Stream>(engine.execute(resumed)).stdoutJson())
                assertNull(withTimeoutOrNull(300) { peer.requests.receive() })
            } finally {
                peer.finish(request)
            }
        }
    }
}
