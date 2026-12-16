package io.github.stream29.kodex.cli.rpc

import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCwd
import de.infix.testBalloon.framework.core.TestCompartment
import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.agentstorage.contract.AgentHistoryQuery
import io.github.stream29.kodex.agentstorage.contract.AgentHistoryResult
import io.github.stream29.kodex.agentstorage.contract.Span
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentRunnerSettings
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableUserMessage
import io.github.stream29.kodex.agentturn.contract.TurnState
import io.github.stream29.kodex.app.agent.contract.RequestUserInputState
import io.github.stream29.kodex.app.session.contract.AgentTabViewModel
import io.github.stream29.kodex.app.settings.contract.SessionSettingsDataState
import io.github.stream29.kodex.openai.ContentItem
import io.github.stream29.kodex.openai.OpenAiModelId
import io.github.stream29.kodex.openai.RequestUserInputMode
import io.github.stream29.kodex.rpc.models.ReconfigureAgentExecutionRequest
import io.github.stream29.kodex.rpc.models.ReconfigureAgentExecutionResult
import io.github.stream29.kodex.rpc.models.SessionSpawnRequest
import io.github.stream29.kodex.rpc.models.SessionSpawnResult
import io.github.stream29.kodex.rpc.models.SessionSpawnSource
import io.github.stream29.kodex.rpc.models.SubagentSpawnRequest
import io.github.stream29.kodex.rpc.models.SubagentSpawnResult
import io.github.stream29.kodex.tool.requestuserinput.RequestUserInputArgs
import io.github.stream29.kodex.tool.requestuserinput.RequestUserInputQuestion
import io.github.stream29.kodex.utils.kotlinxiocoroutines.SystemCoroutineFileSystem
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.filterIsInstance
import kotlinx.coroutines.flow.first
import kotlinx.io.files.Path
import kotlinx.rpc.RpcCall
import kotlinx.rpc.RpcClient
import kotlin.test.*

val agentPageBindingTest by testSuite(compartment = { TestCompartment.RealTime }) {
    test("same Session children retain isolated settings, ask IDs, draft receipts and Stop") {
        var respondImmediately = false
        frontend(response = { if (respondImmediately) answer() else awaitCancellation() }) {
            SystemCoroutineFileSystem.createDirectories(home)
            val spawned = services.global.spawnSession(SessionSpawnRequest(
                cwd = AgentCwd("test-daemon", home.toString()),
                requestUserInputMode = RequestUserInputMode.AskUser,
            ))
            val root = assertIs<SessionSpawnResult.Created>(spawned, spawned.toString())
            val rootView = application.openSession(root.rootAgentId)
            val owner = CoroutineScope(coroutineContext + Job(coroutineContext[Job]))
            suspend fun child(task: String): AgentTabViewModel {
                val result = assertIs<SubagentSpawnResult.Created>(services.runtime.spawnSubagent(SubagentSpawnRequest(
                    SessionSpawnSource(root.rootAgentId, root.invocationId), task, task,
                )))
                return application.openAgent(result.agentId)
            }
            val aTab = child("fixture A")
            val bTab = child("fixture B")
            val aid = aTab.agentId
            val bid = bTab.agentId
            val a = assertIs<RpcAgentViewModel>(aTab.agent.value)
            val b = assertIs<RpcAgentViewModel>(bTab.agent.value)
            val rootAgent = assertNotNull(rootView.agent.value)
            assertTrue(application.selectTab(aTab))
            val settings = RpcSessionSettingsSource(a, owner, {
                application.navigation.value.selectedTab === aTab && aTab.agent.value === a
            }, canRenameSession = false)
            try {
                a.turnState.first { it is TurnState.Active }
                b.turnState.first { it is TurnState.Active }
                a.cancel()
                a.turnState.first { it == TurnState.NotActive }
                assertIs<TurnState.Active>(b.turnState.value)
                val oldSettings = assertIs<SessionSettingsDataState.Available>(settings.state.value).snapshot
                assertFalse(oldSettings.canRenameSession)
                assertFalse(settings.tryRenameSession(oldSettings.revision, "must not rename"))
                val cwdAPath = Path(home, "a")
                val cwdBPath = Path(home, "b")
                SystemCoroutineFileSystem.createDirectories(cwdAPath)
                SystemCoroutineFileSystem.createDirectories(cwdBPath)
                val cwdA = SystemCoroutineFileSystem.resolve(cwdAPath).toString()
                val cwdB = SystemCoroutineFileSystem.resolve(cwdBPath).toString()
                val oldRunner = assertIs<AgentRunnerSettings.Responses>(oldSettings.settings.runner)
                respondImmediately = true
                try {
                    assertIs<ReconfigureAgentExecutionResult.Updated>(
                        settings.tryReconfigureExecution(
                            oldSettings.revision,
                            ReconfigureAgentExecutionRequest(
                                targetCwd = AgentCwd(oldSettings.settings.cwd.environmentId, cwdA),
                                targetProviderConfig = oldRunner.providerConfig.copy(model = OpenAiModelId("child-a")),
                            ),
                        ),
                    )
                } finally {
                    respondImmediately = false
                }
                a.settings.first { it.cwd.path == cwdA }
                val aRunner = assertIs<AgentRunnerSettings.Responses>(a.settings.value.runner)
                val bRunner = assertIs<AgentRunnerSettings.Responses>(b.settings.value.runner)
                assertEquals(OpenAiModelId("child-a"), aRunner.providerConfig.model)
                assertNotEquals(aRunner.providerConfig.model, bRunner.providerConfig.model)
                assertEquals(SystemCoroutineFileSystem.resolve(home).toString(), rootAgent.settings.value.cwd.path)
                b.composer.update("keep B")
                rootAgent.composer.update("keep root")

                val ask = RequestUserInputArgs(listOf(RequestUserInputQuestion("q", "Fixture", "Answer?")))
                val askA = services.runtime.createAskUser(aid, ask)
                val askB = services.runtime.createAskUser(bid, ask)
                assertEquals(askA.askId, askB.askId)
                val pending = a.requestUserInput.state.filterIsInstance<RequestUserInputState.Pending>().first()
                assertTrue(a.requestUserInput.updateFreeForm(pending.askId, "q", "Only A"))
                val edited = assertIs<RequestUserInputState.Pending>(a.requestUserInput.state.value)
                a.requestUserInput.submit(edited.askId, edited.revision)
                a.binding.publishedCore.first { it?.core?.ask?.entries?.singleOrNull()?.answer != null }
                a.requestUserInput.state.first { it == RequestUserInputState.Idle }
                val pendingB = b.requestUserInput.state.filterIsInstance<RequestUserInputState.Pending>().first()
                assertNull(checkNotNull(b.binding.publishedCore.value?.core?.ask).entries.single().answer)
                assertTrue(b.requestUserInput.updateFreeForm(pendingB.askId, "q", "Only B"))
                val editedB = assertIs<RequestUserInputState.Pending>(b.requestUserInput.state.value)
                b.requestUserInput.submit(editedB.askId, editedB.revision)
                b.requestUserInput.state.first { it == RequestUserInputState.Idle }
                a.cancel()
                a.turnState.first { it == TurnState.NotActive }
                b.cancel()
                b.turnState.first { it == TurnState.NotActive }
                respondImmediately = true
                try {
                    b.updateWorkingDirectory(cwdB)
                } finally {
                    respondImmediately = false
                }
                b.settings.first { it.cwd.path == cwdB }
                assertEquals(cwdA, a.settings.value.cwd.path)
                val oldA = a.composer.update("send to A")
                assertNotEquals(a.composer.state.value.ownerId, b.composer.state.value.ownerId)
                assertNotEquals(rootAgent.composer.state.value.ownerId, a.composer.state.value.ownerId)
                val sent = async(start = CoroutineStart.UNDISPATCHED) { a.composer.submit(oldA) }
                assertTrue(application.selectTab(bTab))
                sent.await()
                assertEquals("", a.composer.state.value.text)
                a.head.first { position ->
                    val query = AgentHistoryQuery.IndexPage(position, Span(0, position.headIndex), null)
                    assertIs<AgentHistoryResult.IndexPage>(a.binding.projection.read(query)).commits
                        .any { (it.commit as? StableUserMessage)?.content == listOf(ContentItem.InputText("send to A")) }
                }
                assertEquals("keep B", b.composer.state.value.text)
                assertEquals("keep root", rootAgent.composer.state.value.text)
                val bHead = b.binding.head.value
                val query = AgentHistoryQuery.IndexPage(bHead, Span(0, bHead.headIndex), null)
                assertTrue(assertIs<AgentHistoryResult.IndexPage>(b.binding.projection.read(query)).commits
                    .none { (it.commit as? StableUserMessage)?.content == listOf(ContentItem.InputText("send to A")) })
                val snapshot = settings.state.value as? SessionSettingsDataState.Available
                if (snapshot != null) {
                    assertIs<ReconfigureAgentExecutionResult.Rejected>(
                        settings.tryReconfigureExecution(
                            snapshot.snapshot.revision,
                            ReconfigureAgentExecutionRequest(
                                targetCwd = AgentCwd(snapshot.snapshot.settings.cwd.environmentId, cwdB),
                                targetProviderConfig = snapshot.snapshot.settings.runner.providerConfig,
                            ),
                        ),
                    )
                }
                assertEquals(cwdA, a.settings.value.cwd.path)
                services.runtime.cancelRunningTurn(aid)
                a.turnState.first { it == TurnState.NotActive }
                val before = a.binding.head.value
                val other = b.binding.head.value
                a.revertHistory(before.headIndex - 1, before.revertClock.value)
                assertTrue(a.binding.head.first { it.revertClock != before.revertClock }.headIndex < before.headIndex)
                assertEquals(other, b.binding.head.value)
                services.runtime.completeAgent(aid)
                a.binding.submit(listOf(ContentItem.InputText("Follow-up after completion.")))
                a.turnState.first { it is TurnState.Active }
                services.runtime.cancelRunningTurn(aid)
                a.turnState.first { it == TurnState.NotActive }
            } finally {
                settings.close()
                application.closeTab(bTab)
                application.closeTab(aTab)
                owner.coroutineContext[Job]?.cancelAndJoin()
            }
        }
    }

    test("all manual session rename paths route through renameSession rather than compareAndSetSettings") {
        val renameCalls = mutableListOf<String>()
        var casCalls = 0
        frontend(decorate = { delegate ->
            object : RpcClient by delegate {
                override suspend fun <T> call(call: RpcCall): T {
                    when (call.callableName) {
                        "renameSession" -> renameCalls += call.callableName
                        "compareAndSetSettings" -> casCalls += 1
                    }
                    return delegate.call(call)
                }
            }
        }) {
            SystemCoroutineFileSystem.createDirectories(home)
            val rootId = services.global.spawnFixtureSession(home.toString())
            val session = views.open(rootId)
            val agent = assertIs<RpcAgentViewModel>(session.agent.value)
            val owner = CoroutineScope(coroutineContext + Job(coroutineContext[Job]))
            val source = RpcSessionSettingsSource(agent, owner, { true }, canRenameSession = true, sessionNameFlow = session.name)
            val catalog = io.github.stream29.kodex.cli.app.rpcApplicationSessionCatalog(
                reads = RpcCatalogReads(owner, services.global, global.environments),
                openEntry = { id, name, environment, lifecycle, hasError ->
                    views.openImmediate(id, name, environment, lifecycle, hasError)
                },
                renameEntry = services.agent::renameSession,
            )
            try {
                session.rename("Renamed via Session")
                session.name.first { it == "Renamed via Session" }

                val snap = source.state.filterIsInstance<SessionSettingsDataState.Available>()
                    .first { it.snapshot.sessionName == "Renamed via Session" }.snapshot
                assertTrue(source.tryRenameSession(snap.revision, "Renamed via Settings"))
                session.name.first { it == "Renamed via Settings" }

                catalog.rename(rootId, "Renamed via Catalog")
                session.name.first { it == "Renamed via Catalog" }

                assertEquals(3, renameCalls.size)
                assertEquals(0, casCalls)
            } finally {
                source.close()
                views.release(session)
                owner.coroutineContext[Job]?.cancelAndJoin()
            }
        }
    }
}
