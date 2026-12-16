package io.github.stream29.kodex.cli.rpc

import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentProviderConfig
import de.infix.testBalloon.framework.core.TestCompartment
import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.agentcontext.contract.AgentContextSourceSettings
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCommitType
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentRunnerSettings
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.IndexedAgentCommit
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.KodexAgentSettings
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.LlmRequestMeta
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.SessionLifecycle
import io.github.stream29.kodex.agentstorage.contract.RevertClock
import io.github.stream29.kodex.agentstorage.contract.TimelineHead
import io.github.stream29.kodex.agentturn.contract.ControlsSnapshot
import io.github.stream29.kodex.agentturn.contract.TurnState
import io.github.stream29.kodex.app.agent.contract.AgentCoreSyncState
import io.github.stream29.kodex.app.agent.contract.AgentTerminalsLoadState
import io.github.stream29.kodex.app.agent.contract.ResponseTpsSample
import io.github.stream29.kodex.app.application.contract.ApplicationTabSelection
import io.github.stream29.kodex.app.application.contract.SubagentsSidebarState
import io.github.stream29.kodex.app.application.contract.TerminalSessionsRetry
import io.github.stream29.kodex.app.session.contract.PersistedSessionLifecycleState
import io.github.stream29.kodex.app.sessioncatalog.contract.*
import io.github.stream29.kodex.app.settings.contract.SettingsAccountUsageState
import io.github.stream29.kodex.app.settings.contract.SettingsAuthenticationState
import io.github.stream29.kodex.backend.http.BusinessCallException
import io.github.stream29.kodex.backend.http.BusinessCallFailure
import io.github.stream29.kodex.backend.http.BusinessEffect
import io.github.stream29.kodex.backend.http.BusinessError
import io.github.stream29.kodex.backend.http.BusinessErrorCode
import io.github.stream29.kodex.cli.app.httpFrontendServices
import io.github.stream29.kodex.cli.app.FrontendApplicationServices
import io.github.stream29.kodex.app.session.contract.PersistedSessionViewModelRegistry
import io.github.stream29.kodex.cli.app.withFrontendApplication
import io.github.stream29.kodex.cli.settings.KodexNewSessionSettings
import io.github.stream29.kodex.cli.settings.SessionTitleSettings
import io.github.stream29.kodex.env.protocol.EnvironmentCapabilities
import io.github.stream29.kodex.env.protocol.EnvironmentDescriptor
import io.github.stream29.kodex.env.protocol.EnvironmentId
import io.github.stream29.kodex.env.protocol.EnvironmentStatus
import io.github.stream29.kodex.env.protocol.OsPlatform
import io.github.stream29.kodex.openai.OpenAiModelId
import io.github.stream29.kodex.rpc.client.http.BusinessHttpClient
import io.github.stream29.kodex.rpc.contract.http.AgentBusinessRoutes as A
import io.github.stream29.kodex.rpc.contract.http.BusinessHttpRoute
import io.github.stream29.kodex.rpc.contract.http.BusinessParameters
import io.github.stream29.kodex.rpc.contract.http.BusinessRequests
import io.github.stream29.kodex.rpc.contract.http.GlobalBusinessRoutes as G
import io.github.stream29.kodex.rpc.contract.http.StatelessAgentRoutes as S
import io.github.stream29.kodex.rpc.models.AgentStateSnapshot
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCwd
import io.github.stream29.kodex.rpc.models.AttemptRef
import io.github.stream29.kodex.rpc.models.BackendSettings
import io.github.stream29.kodex.rpc.models.CliFrontendSettings
import io.github.stream29.kodex.rpc.models.TerminalLifecycle
import io.github.stream29.kodex.rpc.models.EnvironmentTerminalSummary
import io.github.stream29.kodex.rpc.models.OAuthAttemptState
import io.github.stream29.kodex.rpc.models.SubagentsSnapshot
import io.github.stream29.kodex.rpc.models.TurnControlAccepted
import io.github.stream29.kodex.rpc.models.TurnControlRequests
import io.github.stream29.kodex.tool.spawnterminal.EnvironmentTerminalRef
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.getAndUpdate
import kotlinx.coroutines.flow.takeWhile
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeout
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertContains
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNotSame
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant

val httpSessionOpenBootstrapTest by testSuite(compartment = { TestCompartment.RealTime }) {
    test("Subagents uses the selected Agent and refreshes on catalog frames only while visible") {
        val http = GatedSessionHttp()
        withFrontendApplication(httpFrontendServices(http), workingDirectory = "/workspace") { app ->
            val root = app.viewModel
            val sidebar = assertNotNull(root.subagentsSidebar)
            sidebar.setVisible(true)
            assertEquals(SubagentsSidebarState.Draft, sidebar.state.value)
            assertEquals(emptyList(), http.subagentReads.value)
            root.openSession(SessionAId)
            withTimeout(5.seconds) {
                sidebar.state.first { it is SubagentsSidebarState.Ready }
                assertEquals(listOf(SessionAId), http.subagentReads.value)
                http.catalogNonce.value++
                http.subagentReads.first { it.size == 2 }
                sidebar.setVisible(false)
                http.catalogNonce.value++
                assertEquals(SubagentsSidebarState.Closed, sidebar.state.value)
                assertEquals(listOf(SessionAId, SessionAId), http.subagentReads.value)
            }
        }
    }
    test("an open tab keeps its Agent, History and Composer while a background core generation resynchronizes") {
        val http = GatedSessionHttp()
        withFrontendApplication(httpFrontendServices(http), workingDirectory = "/workspace") { app ->
            val root = app.viewModel
            val catalog = assertNotNull(root.sessionCatalog)
            val key = SessionGroupKey(environmentId = "local", cwd = "/workspace")
            val observer = launch { catalog.observeGroups(MutableStateFlow(null)) { throw it } }
            try {
                val entry = withTimeout(5.seconds) {
                    catalog.state.first { it.pages[key]?.entries?.isNotEmpty() == true }
                        .pages.getValue(key).entries.single()
                }
                catalog.open(entry.rootAgentId)
                val tab = assertNotNull(root.navigation.value.selectedSession)
                val agent = withTimeout(5.seconds) { tab.rootAgent.first { it != null }!! }
                val history = agent.history
                val composer = agent.composer
                val revision = composer.update("draft", 5)
                val openStream = http.currentHeadStream
                withTimeout(5.seconds) { openStream.entered.await() }
                val resyncRead = http.gate(S.stateAt.id)
                http.disconnectHeadStream()
                withTimeout(5.seconds) { agent.coreSync.first { it == AgentCoreSyncState.Reconnecting } }
                root.openNewSession()
                withTimeout(5.seconds) { resyncRead.entered.await() }

                composer.submit(revision)
                composer.update("still editing", 13)
                assertEquals(PersistedSessionLifecycleState.Open, tab.lifecycle.value)
                assertSame(agent, tab.rootAgent.value)
                assertSame(history, agent.history)
                assertEquals("still editing", composer.state.value.text)
                assertEquals(0, http.count(S.submit.id))

                resyncRead.release.complete(Unit)
                withTimeout(5.seconds) { agent.coreSync.first { it == AgentCoreSyncState.Ready } }
                assertEquals(ApplicationTabSelection.NewSession, root.navigation.value.selection)
                assertSame(agent, tab.rootAgent.value)
                assertSame(history, agent.history)
                assertSame(composer, agent.composer)
                assertEquals("still editing", composer.state.value.text)
                assertEquals(0, http.count("A66"))
                assertEquals(0, http.count(S.submit.id))
                assertTrue(root.closeTab(tab))
            } finally {
                observer.cancel()
            }
        }
    }

    test("selects loading tab before first HTTP reply, overlaps core reads, enforces dependencies, and isolates slow/failed auxiliaries") {
        val archivedAt = Instant.fromEpochMilliseconds(1_700_000_000_000L)
        val http = GatedSessionHttp(
            sessionLifecycle = SessionLifecycle.Archived(archivedAt),
            hasError = true,
        )
        http.appendMetadata(LlmRequestMeta.Response(64_000, 2_000_000_000, 40))
        val headGate = http.gate(S.headChanges.id)
        val turnGate = http.gate(S.turnState.id)
        val controlsGate = http.gate(S.controlsSnapshot.id)
        val stateAtGate = http.gate(S.stateAt.id)
        val terminalGate = http.gate("G71")
        val tokenGate = http.gate("A10:token")
        val sampleGate = http.gate("A10:sample")
        val askGate = http.gate("A10:ask")
        val settingsGate = http.gate("A10:settings")

        withFrontendApplication(httpFrontendServices(http), workingDirectory = "/workspace") { app ->
            val root = app.viewModel
            val catalog = assertNotNull(root.sessionCatalog)
            catalog.setShowArchived(true)
            val key = SessionGroupKey(environmentId = "local", cwd = "/workspace")
            val observer = launch { catalog.observeGroups(MutableStateFlow(null)) { throw it } }
            var terminalsObserver: kotlinx.coroutines.Job? = null
            try {
                val entry = withTimeout(5.seconds) {
                    catalog.state.first { it.pages[key]?.entries?.isNotEmpty() == true }
                        .pages.getValue(key).entries.single()
                }
                val target = entry.rootAgentId

                // Click immediately selects a Loading tab before any HTTP call responds.
                catalog.open(target)
                val tab = assertNotNull(root.navigation.value.selectedSession)
                assertEquals(SessionAId, tab.rootAgentId)
                assertEquals(PersistedSessionLifecycleState.Loading, tab.lifecycle.value)
                assertEquals(SessionLifecycle.Archived(archivedAt), tab.sessionLifecycle.value)
                assertTrue(tab.hasError.value)
                assertNull(tab.rootAgent.value)
                assertEquals("Alpha Session", tab.name.value)

                // Opening overlaps the independent core subscriptions without writing completion.
                withTimeout(5.seconds) {
                    headGate.entered.await()
                    turnGate.entered.await()
                    controlsGate.entered.await()
                }
                // Re-clicking while loading reuses the exact same tab and does not issue a second A66.
                catalog.open(target)
                assertSame(tab, root.navigation.value.selectedSession)
                assertEquals(1, root.navigation.value.tabs.size)

                // History-dependent reads must wait until Head emits.
                assertTrue(http.enteredRoutes.none { it.startsWith("A10:") || it == S.stateAt.id })

                // Release Head; stateAt, A10(ask), and A10(settings) overlap immediately!
                headGate.release.complete(Unit)
                withTimeout(5.seconds) {
                    stateAtGate.entered.await()
                    askGate.entered.await()
                    settingsGate.entered.await()
                }

                // Core readiness does not depend on the auxiliary reads or a write.
                turnGate.release.complete(Unit)
                controlsGate.release.complete(Unit)
                stateAtGate.release.complete(Unit)
                askGate.release.complete(Unit)
                settingsGate.release.complete(Unit)
                val agent = withTimeout(5.seconds) { tab.rootAgent.first { it != null }!! }
                withTimeout(5.seconds) { tab.lifecycle.first { it == PersistedSessionLifecycleState.Open } }

                // Core is ready while auxiliaries are still stalled: terminals stay Loading (never empty!), token is null.
                assertEquals(0, http.count("G71"))
                terminalsObserver = launch { agent.terminals.loadState.collect {} }
                assertEquals(AgentTerminalsLoadState.Loading, agent.terminals.loadState.value)
                assertNull(agent.tokenCount.value)
                withTimeout(5.seconds) {
                    terminalGate.entered.await()
                    tokenGate.entered.await()
                    sampleGate.entered.await()
                }
                assertNull(agent.latestResponseTpsSample.value)
                assertEquals(0, http.count("A66"))
                assertEquals(0, http.count("A35"))
                assertEquals(1, http.count("A10:ask"))
                assertEquals(1, http.count("A10:settings"))

                // Failing auxiliary reads must not invalidate or fail the tab.
                http.failRoute("G71", IllegalStateException("terminals backend offline"))
                http.failRoute("A10:token", IllegalStateException("token meta unavailable"))
                http.failRoute("A10:sample", IllegalStateException("response sample unavailable"))
                terminalGate.release.complete(Unit)
                tokenGate.release.complete(Unit)
                sampleGate.release.complete(Unit)
                val failedTerminals = withTimeout(5.seconds) {
                    agent.terminals.loadState.first { it is AgentTerminalsLoadState.Failed }
                }
                assertIs<AgentTerminalsLoadState.Failed>(failedTerminals)
                assertTrue("terminals backend offline" in failedTerminals.detail)
                delay(40)
                assertEquals(PersistedSessionLifecycleState.Open, tab.lifecycle.value)
                assertSame(agent, tab.rootAgent.value)
                assertNull(agent.tokenCount.value)
                assertNull(agent.latestResponseTpsSample.value)
                assertEquals(AgentCoreSyncState.Ready, agent.coreSync.value)
                http.clearFailure("G71")
                assertIs<TerminalSessionsRetry>(agent.terminals.loadState).retry(failedTerminals)
                withTimeout(5.seconds) { agent.terminals.loadState.first { it == AgentTerminalsLoadState.Loaded } }
                assertEquals(0, http.count("G64"))
                assertEquals(2, http.count("G71"))
                http.clearFailure("A10:token")
                http.clearFailure("A10:sample")
                val binding = assertIs<RpcAgentViewModel>(agent).binding
                val epoch = binding.recoveryEpoch.value
                http.disconnectHeadStream()
                withTimeout(5.seconds) {
                    binding.recoveryEpoch.first { it > epoch }
                    assertEquals(ResponseTpsSample(40, 2_000_000_000), agent.latestResponseTpsSample.first { it != null })
                }
                assertSame(agent, tab.rootAgent.value)
            } finally {
                terminalsObserver?.cancel()
                observer.cancel()
            }
        }
    }

    test("response samples are scoped to each Agent and follow visible history, not compaction") {
        val http = GatedSessionHttp(includeSecondSession = true)
        http.appendMetadata(LlmRequestMeta.Response(64_000, 2_000_000_000, 40))
        val firstSample = ResponseTpsSample(40, 2_000_000_000)
        val zeroSample = ResponseTpsSample(0, 1_000_000_000)
        val otherSample = ResponseTpsSample(7, 1_000_000_000)
        withFrontendApplication(httpFrontendServices(http), workingDirectory = "/workspace") { app ->
            val root = app.viewModel
            val catalog = assertNotNull(root.sessionCatalog)
            val key = SessionGroupKey(environmentId = "local", cwd = "/workspace")
            val observer = launch { catalog.observeGroups(MutableStateFlow(null)) { throw it } }
            try {
                withTimeout(5.seconds) {
                    val entries = catalog.state.first { it.pages[key]?.entries?.size == 2 }.pages.getValue(key).entries
                    catalog.open(entries.single { it.rootAgentId == SessionAId }.rootAgentId)
                    val left = assertNotNull(root.navigation.value.selectedSession).rootAgent.first { it != null }!!
                    left.latestResponseTpsSample.first { it == firstSample }

                    http.appendMetadata(LlmRequestMeta.Compaction(24_000))
                    left.tokenCount.first { it == 24_000L }
                    assertEquals(firstSample, left.latestResponseTpsSample.value)

                    http.appendMetadata(LlmRequestMeta.Response(25_000, 1_000_000_000, 0))
                    left.latestResponseTpsSample.first { it == zeroSample }
                    catalog.open(entries.single { it.rootAgentId == SessionBId }.rootAgentId)
                    val right = assertNotNull(root.navigation.value.selectedSession).rootAgent.first { it != null }!!
                    right.latestResponseTpsSample.first { it == otherSample }
                    assertEquals(zeroSample, left.latestResponseTpsSample.value)

                    http.revertTo(3)
                    left.latestResponseTpsSample.first { it == firstSample }
                    left.tokenCount.first { it == 24_000L }
                    http.revertTo(1)
                    left.tokenCount.first { it == 9_999L }
                    left.latestResponseTpsSample.first { it == null }
                    assertEquals(otherSample, right.latestResponseTpsSample.value)
                }
            } finally {
                observer.cancel()
            }
        }
    }

    test("switching away while loading does not steal focus; closing cancels in-flight reads/streams and reopening creates a clean binding") {
        val http = GatedSessionHttp(
            sessionLifecycle = SessionLifecycle.Archived(Instant.fromEpochMilliseconds(1_700_000_000_000L)),
        )
        val firstHead = http.gate(S.headChanges.id)
        withFrontendApplication(httpFrontendServices(http), workingDirectory = "/workspace") { app ->
            val root = app.viewModel
            val catalog = assertNotNull(root.sessionCatalog)
            catalog.setShowArchived(true)
            val key = SessionGroupKey(environmentId = "local", cwd = "/workspace")
            val observer = launch { catalog.observeGroups(MutableStateFlow(null)) { throw it } }
            try {
                val entry = withTimeout(5.seconds) {
                    catalog.state.first { it.pages[key]?.entries?.isNotEmpty() == true }
                        .pages.getValue(key).entries.single()
                }
                val target = entry.rootAgentId

                // Switch away to New Session before the first read completes.
                catalog.open(target)
                val firstTab = assertNotNull(root.navigation.value.selectedSession)
                withTimeout(5.seconds) { firstHead.entered.await() }
                root.openNewSession()
                assertEquals(ApplicationTabSelection.NewSession, root.navigation.value.selection)

                // Complete load: firstTab becomes Ready in background, MUST NOT steal focus!
                firstHead.release.complete(Unit)
                withTimeout(5.seconds) { firstTab.lifecycle.first { it == PersistedSessionLifecycleState.Open } }
                assertEquals(ApplicationTabSelection.NewSession, root.navigation.value.selection)
                assertTrue(http.activeStreams > 0)

                // Close tab: all streams must be released cleanly.
                assertTrue(root.closeTab(firstTab))
                assertEquals(PersistedSessionLifecycleState.Closed, firstTab.lifecycle.value)
                withTimeout(5.seconds) {
                    while (http.activeStreams > 0) delay(10)
                }

                // Now test closing while STILL loading, then reopening cleanly without stale overwrite.
                http.clearGate("A66")
                val secondStateAt = http.gate(S.stateAt.id)
                catalog.open(target)
                val loadingTab = assertNotNull(root.navigation.value.selectedSession)
                assertNotSame(firstTab, loadingTab)
                withTimeout(5.seconds) { secondStateAt.entered.await() }
                assertTrue(root.closeTab(loadingTab))
                assertEquals(PersistedSessionLifecycleState.Closed, loadingTab.lifecycle.value)
                withTimeout(5.seconds) {
                    while (http.activeStreams > 0) delay(10)
                }

                // Clear gate and reopen: fresh handle opens cleanly.
                http.clearGate(S.stateAt.id)
                secondStateAt.release.complete(Unit)
                catalog.open(target)
                val reopened = assertNotNull(root.navigation.value.selectedSession)
                assertNotSame(loadingTab, reopened)
                withTimeout(5.seconds) { reopened.lifecycle.first { it == PersistedSessionLifecycleState.Open } }
                assertNotNull(reopened.rootAgent.value)
                assertTrue(root.closeTab(reopened))
                withTimeout(5.seconds) {
                    while (http.activeStreams > 0) delay(10)
                }
            } finally {
                observer.cancel()
            }
        }
    }

    test("an Open catalog row recovers on the original tab without issuing A66") {
        val http = GatedSessionHttp()
        http.failNextHead = BusinessCallException(BusinessCallFailure.Transient, S.headChanges.id)
        withFrontendApplication(httpFrontendServices(http), workingDirectory = "/workspace") { app ->
            val root = app.viewModel
            val catalog = assertNotNull(root.sessionCatalog)
            val key = SessionGroupKey(environmentId = "local", cwd = "/workspace")
            val observer = launch { catalog.observeGroups(MutableStateFlow(null)) { throw it } }
            try {
                val entry = withTimeout(5.seconds) {
                    catalog.state.first { it.pages[key]?.entries?.isNotEmpty() == true }
                        .pages.getValue(key).entries.single()
                }
                catalog.open(entry.rootAgentId)
                val tab = assertNotNull(root.navigation.value.selectedSession)
                withTimeout(5.seconds) { tab.lifecycle.first { it == PersistedSessionLifecycleState.Open } }
                assertSame(tab, root.navigation.value.selectedSession)
                assertEquals(2, http.count(S.headChanges.id))
                assertEquals(0, http.count("A66"))
                assertTrue(app.toasts.value.isEmpty())
            } finally {
                observer.cancel()
            }
        }
    }

    test("archived root tabs open read-only and direct open exposes null sessionLifecycle until first metadata read") {
        val archivedAt = Instant.fromEpochMilliseconds(1_700_000_000_000L)
        run {
            val http = GatedSessionHttp(sessionLifecycle = SessionLifecycle.Archived(archivedAt))
            http.failRoute("A66", BusinessCallException(BusinessCallFailure.Unconfirmed, S.reopenAgent.id))
            lateinit var registry: PersistedSessionViewModelRegistry
            val services = httpFrontendServices(http)
            val captured = FrontendApplicationServices { context ->
                services.open(context).also { registry = it.sessions }
            }
            withFrontendApplication(captured, workingDirectory = "/workspace") { app ->
                val root = app.viewModel
                val catalog = assertNotNull(root.sessionCatalog)
                catalog.setShowArchived(true)
                val key = SessionGroupKey(environmentId = "local", cwd = "/workspace")
                val observer = launch { catalog.observeGroups(MutableStateFlow(null)) { throw it } }
                try {
                    val entry = withTimeout(5.seconds) {
                        catalog.state.first { it.pages[key]?.entries?.isNotEmpty() == true }
                            .pages.getValue(key).entries.single()
                    }
                    catalog.open(entry.rootAgentId)
                    val tab = assertNotNull(root.navigation.value.selectedSession)
                    withTimeout(5.seconds) { tab.lifecycle.first { it == PersistedSessionLifecycleState.Open } }
                    val ready = assertNotNull(tab.rootAgent.value)
                    assertEquals(SessionLifecycle.Archived(archivedAt), tab.sessionLifecycle.value)
                    assertNull(tab.completionStatus.value)
                    assertEquals(0, http.count("A66"))
                    assertFailsWith<BusinessCallException> { registry.reopenAgent(tab.agentId) }
                    assertEquals(1, http.count("A66"))
                    http.failRoute("A66", BusinessCallException(BusinessCallFailure.Reported(
                        BusinessError(BusinessErrorCode.FORBIDDEN, "reopen-rejected", BusinessEffect.NotApplied),
                    ), S.reopenAgent.id))
                    assertFailsWith<BusinessCallException> { registry.reopenAgent(tab.agentId) }
                    assertEquals(2, http.count("A66"))
                    assertSame(ready, tab.rootAgent.value)
                    assertEquals(PersistedSessionLifecycleState.Open, tab.lifecycle.value)
                    assertSame(tab, root.navigation.value.selectedSession)
                } finally {
                    observer.cancel()
                }
            }
        }

        // Direct openSession before first metadata read exposes null sessionLifecycle, then populates Scheduled.
        run {
            val http = GatedSessionHttp(sessionLifecycle = SessionLifecycle.Scheduled)
            val metadataGate = http.gate(G.listSubagents.id)
            withFrontendApplication(httpFrontendServices(http), workingDirectory = "/workspace") { app ->
                val tab = app.viewModel.openSession(SessionAId)
                withTimeout(5.seconds) { metadataGate.entered.await() }
                assertNull(tab.sessionLifecycle.value)
                assertNull(tab.completionStatus.value)
                metadataGate.release.complete(Unit)
                withTimeout(5.seconds) {
                    tab.sessionLifecycle.first { it == SessionLifecycle.Scheduled }
                }
                assertNull(tab.completionStatus.value)
            }
        }

        // A bounded metadata read reports that the target no longer exists.
        run {
            val http = GatedSessionHttp()
            http.failRoute(
                G.listSubagents.id,
                BusinessCallException(
                    BusinessCallFailure.Reported(
                        BusinessError(BusinessErrorCode.AGENT_NOT_FOUND, "req-1", BusinessEffect.NotApplied),
                    ),
                ),
            )
            withFrontendApplication(httpFrontendServices(http), workingDirectory = "/workspace") { app ->
                val root = app.viewModel
                val catalog = assertNotNull(root.sessionCatalog)
                catalog.setShowArchived(true)
                val key = SessionGroupKey(environmentId = "local", cwd = "/workspace")
                val observer = launch { catalog.observeGroups(MutableStateFlow(null)) { throw it } }
                try {
                    val entry = withTimeout(5.seconds) {
                        catalog.state.first { it.pages[key]?.entries?.isNotEmpty() == true }
                            .pages.getValue(key).entries.single()
                    }
                    catalog.open(entry.rootAgentId)
                    val tab = assertNotNull(root.navigation.value.selectedSession)
                    val failed = withTimeout(5.seconds) {
                        tab.lifecycle.first { it is PersistedSessionLifecycleState.Failed }
                    }
                    assertIs<PersistedSessionLifecycleState.Failed>(failed)
                    assertContains(failed.detail, "Session #${tab.agentId.value} no longer exists.")
                    assertContains(failed.detail, "requestId=req-1")
                    assertEquals(false, failed.retryable)
                    assertNull(tab.rootAgent.value)
                    assertEquals(0, http.count("A66"))
                    assertEquals(0, http.activeStreams)
                } finally {
                    observer.cancel()
                }
            }
        }

        // Case 3: Permission denied (FORBIDDEN) on A50 (headChanges)
        run {
            val http = GatedSessionHttp()
            http.failRoute(
                S.headChanges.id,
                BusinessCallException(
                    BusinessCallFailure.Reported(
                        BusinessError(BusinessErrorCode.FORBIDDEN, "req-2", BusinessEffect.NotApplied),
                    ),
                ),
            )
            withFrontendApplication(httpFrontendServices(http), workingDirectory = "/workspace") { app ->
                val root = app.viewModel
                val catalog = assertNotNull(root.sessionCatalog)
                catalog.setShowArchived(true)
                val key = SessionGroupKey(environmentId = "local", cwd = "/workspace")
                val observer = launch { catalog.observeGroups(MutableStateFlow(null)) { throw it } }
                try {
                    val entry = withTimeout(5.seconds) {
                        catalog.state.first { it.pages[key]?.entries?.isNotEmpty() == true }
                            .pages.getValue(key).entries.single()
                    }
                    catalog.open(entry.rootAgentId)
                    val tab = assertNotNull(root.navigation.value.selectedSession)
                    val failed = withTimeout(5.seconds) {
                        tab.lifecycle.first { it is PersistedSessionLifecycleState.Failed }
                    }
                    assertIs<PersistedSessionLifecycleState.Failed>(failed)
                    assertTrue("HTTP 403 FORBIDDEN" in failed.detail)
                    assertTrue("requestId=req-2" in failed.detail)
                    assertNull(tab.rootAgent.value)
                    assertEquals(0, http.activeStreams)
                } finally {
                    observer.cancel()
                }
            }
        }
    }

    test("cacheNonce mismatch during initial metadata read waits for updated nonce and retries cleanly") {
        val http = GatedSessionHttp()
        http.mismatchFirstSettingsRead = true
        withFrontendApplication(httpFrontendServices(http), workingDirectory = "/workspace") { app ->
            val root = app.viewModel
            val catalog = assertNotNull(root.sessionCatalog)
            val key = SessionGroupKey(environmentId = "local", cwd = "/workspace")
            val observer = launch { catalog.observeGroups(MutableStateFlow(null)) { throw it } }
            try {
                val entry = withTimeout(5.seconds) {
                    catalog.state.first { it.pages[key]?.entries?.isNotEmpty() == true }
                        .pages.getValue(key).entries.single()
                }
                catalog.open(entry.rootAgentId)
                val tab = assertNotNull(root.navigation.value.selectedSession)
                withTimeout(5.seconds) { http.mismatchTriggered.await() }
                assertEquals(PersistedSessionLifecycleState.Loading, tab.lifecycle.value)
                // Advance revert clock over SSE -> BuiltInSessionCore retries with new clock and succeeds.
                http.updateNonce(200L)
                withTimeout(5.seconds) { tab.lifecycle.first { it == PersistedSessionLifecycleState.Open } }
                val agent = assertNotNull(tab.rootAgent.value)
                assertEquals("Alpha Session", tab.name.value)
                assertEquals(200L, agent.history.historyItems.value.generation.let { http.nonceFlow.value })
                assertTrue(http.count("A10:settings") >= 2)
            } finally {
                observer.cancel()
            }
        }
    }
}

private val SessionAId = AgentId(77)
private val SessionBId = AgentId(78)

private class Gate {
    val entered = CompletableDeferred<Unit>()
    val release = CompletableDeferred<Unit>()
}

private class GatedSessionHttp(
    private val includeSecondSession: Boolean = false,
    private val sessionLifecycle: SessionLifecycle = SessionLifecycle.Active,
    private val hasError: Boolean = false,
) : BusinessHttpClient {
    private val env = EnvironmentDescriptor(
        EnvironmentId("local"), "local", OsPlatform.Linux, "local",
        EnvironmentCapabilities(), EnvironmentStatus.Online,
    )
    private val ts = Instant.fromEpochMilliseconds(1_700_000_000_000L)
    private val settingsCommit = IndexedAgentCommit(
        0,
        KodexAgentSettings(
            cwd = AgentCwd("local", "/workspace"),
            runner = AgentRunnerSettings.Responses(AgentProviderConfig.Responses(providerId = "test-provider", model = OpenAiModelId("gpt-6.2-sol"))),
        ),
        ts,
    )
    private val tokenCommit = IndexedAgentCommit(1, LlmRequestMeta.Usage(totalTokens = 9_999L), ts)
    private val timeline = MutableStateFlow(listOf(settingsCommit, tokenCommit))
    private val secondTimeline = listOf(
        settingsCommit,
        IndexedAgentCommit(1, LlmRequestMeta.Response(10_000, 1_000_000_000, 7), ts),
    )
    private val tail = MutableStateFlow(1)
    private val terminalSummary = EnvironmentTerminalSummary(
        ref = EnvironmentTerminalRef("AAAAAAAAAAAAAAAAAAAAAA"),
        environmentId = "local",
        environmentName = "local",
        agentId = SessionAId,
        name = "watch",
        command = "echo hi",
        cwd = "/workspace",
        lifecycle = TerminalLifecycle.Running,
        createdAt = ts,
    )

    private val gates = mutableMapOf<String, Gate>()
    private val failures = mutableMapOf<String, Throwable>()
    private val enteredRoutesState = MutableStateFlow<List<String>>(emptyList())
    val enteredRoutes: List<String> get() = enteredRoutesState.value
    var failNextHead: Throwable? = null
    val nonceFlow = MutableStateFlow(100L)
    val headFlow = MutableStateFlow(TimelineHead(RevertClock(100L), 1))
    val catalogNonce = MutableStateFlow(1L)
    val subagentReads = MutableStateFlow<List<AgentId>>(emptyList())
    var mismatchFirstSettingsRead = false
    val mismatchTriggered = CompletableDeferred<Unit>()
    private val activeStreamsState = MutableStateFlow(0)
    val activeStreams: Int get() = activeStreamsState.value
    private val headStream = MutableStateFlow(Gate())
    private val headEpoch = MutableStateFlow(0)
    val currentHeadStream: Gate get() = headStream.value

    fun updateNonce(nonce: Long) {
        nonceFlow.value = nonce
        headFlow.value = TimelineHead(RevertClock(nonce), tail.value)
    }

    fun appendMetadata(meta: LlmRequestMeta) {
        timeline.update { it + IndexedAgentCommit(it.size, meta, ts) }
        tail.value = timeline.value.lastIndex
        headFlow.value = TimelineHead(RevertClock(nonceFlow.value), tail.value)
    }

    fun revertTo(index: Int) {
        timeline.update { it.take(index + 1) }
        tail.value = index
        val next = nonceFlow.value + 1
        nonceFlow.value = next
        headFlow.value = TimelineHead(RevertClock(next), index)
    }

    fun disconnectHeadStream() {
        val old = headStream.getAndUpdate { Gate() }
        headEpoch.update { it + 1 }
        old.release.complete(Unit)
    }

    fun gate(key: String): Gate = Gate().also { gates[key] = it }
    fun clearGate(key: String) { gates.remove(key) }
    fun failRoute(key: String, error: Throwable) { failures[key] = error }
    fun clearFailure(key: String) { failures.remove(key) }
    fun count(key: String): Int = enteredRoutes.count { it == key }

    private fun routeKey(route: BusinessHttpRoute<*, *, *>, body: Any?): String = when (route) {
        A.getLastCommitsIn -> {
            val types = (body as BusinessRequests.HistoryPage).types
            when {
                types == AgentCommitType.AskUserTypes -> "A10:ask"
                types == AgentCommitType.SettingsTypes -> "A10:settings"
                AgentCommitType.LlmRequestMetaUsage in types -> "A10:token"
                types == setOf(AgentCommitType.LlmRequestMetaResponse) -> "A10:sample"
                else -> "A10:other"
            }
        }
        else -> route.id
    }

    @Suppress("UNCHECKED_CAST")
    override suspend fun <P, B, R> unary(
        route: BusinessHttpRoute<P, B, R>,
        parameters: P,
        body: B,
        mayRetry: () -> Boolean,
    ): R {
        val key = routeKey(route, body)
        if (key in setOf("A66", S.stateAt.id, S.submit.id, "A35", "G64", "A10:ask", "A10:settings", "A10:token", "A10:sample")) {
            enteredRoutesState.update { it + key }
        }
        gates[key]?.let { gate ->
            gate.entered.complete(Unit)
            gate.release.await()
        }
        failures[key]?.let { throw it }

        if (key == "A10:settings" && mismatchFirstSettingsRead && (body as BusinessRequests.HistoryPage).cacheNonce == 100L) {
            mismatchTriggered.complete(Unit)
            throw BusinessCallException(
                BusinessCallFailure.Reported(
                    BusinessError(BusinessErrorCode.CACHE_NONCE_MISMATCH, "req-nonce", BusinessEffect.NotApplied),
                ),
            )
        }

        val result: Any = when (route.id) {
            G.listAcpClientConfigs.id -> emptyList<Nothing>()
            G.listSessionGroupHeads.id -> listOf(
                UnifiedSessionGroupSummary(
                    environmentId = "local",
                    cwd = "/workspace",
                    partitions = mapOf(
                        sessionLifecycle.kind to UnifiedSessionGroupPartition(
                            hasRunning = false,
                            hasError = hasError,
                            latestUpdatedAt = ts,
                        ),
                    ),
                ),
            )
            G.listUnifiedSessionsInGroup.id -> UnifiedSessionGroupPage(
                entries = UnifiedSessionEntry(
                    rootAgentId = SessionAId,
                    name = "Alpha Session",
                    cwd = "/workspace",
                    createdAt = ts,
                    updatedAt = ts,
                    lifecycle = sessionLifecycle,
                    running = false,
                    hasPendingAsk = false,
                    awaitingEvent = false,
                    hasError = hasError,
                    environmentOnline = true,
                    environmentId = "local",
                ).let { entry ->
                    if (includeSecondSession) listOf(entry, entry.copy(rootAgentId = SessionBId, name = "Beta Session"))
                    else listOf(entry)
                },
                hiddenCount = 0,
                environmentId = "local",
            )
            S.reopenAgent.id -> io.github.stream29.kodex.rpc.models.AgentReopenReceipt(
                (parameters as BusinessParameters.Agent).agentId, true,
            )
            G.listSubagents.id -> {
                val id = (parameters as BusinessParameters.Agent).agentId
                if (!(body as io.github.stream29.kodex.rpc.models.SubagentsQuery).metadataOnly) {
                    subagentReads.update { it + id }
                    SubagentsSnapshot(emptyList(), null, selectedSessionLifecycle = sessionLifecycle)
                } else {
                    val settings = settingsCommit.commit as KodexAgentSettings
                    SubagentsSnapshot(
                        children = emptyList(),
                        parent = null,
                        selected = io.github.stream29.kodex.rpc.models.SubagentSummary(
                            agentId = id,
                            parentAgentId = null,
                            rootAgentId = id,
                            name = if (id == SessionAId) "Alpha Session" else "Beta Session",
                            cwd = settings.cwd,
                            providerConfig = settings.runner.providerConfig,
                            running = false,
                            hasPendingAsk = false,
                            awaitingEvent = false,
                            updatedAt = null,
                            online = true,
                            hasError = hasError,
                        ),
                        selectedSessionLifecycle = sessionLifecycle,
                    )
                }
            }
            G.listEnvironmentTerminals.id -> error("The frontend must bootstrap terminals with G71 only")
            S.submit.id -> TurnControlAccepted((body as TurnControlRequests.Submit).commandId)
            S.stateAt.id -> AgentStateSnapshot.AssistantFinal
            A.getWorkspace.id -> AgentCwd("local", "/workspace")
            A.getSessionName.id -> BusinessRequests.SessionName(
                when ((parameters as BusinessParameters.Agent).agentId) {
                    SessionAId -> "Alpha Session"
                    SessionBId -> "Beta Session"
                    else -> null
                },
            )
            A.countCommitsIn.id -> 0
            A.getFirstCommitsIn.id -> emptyList<IndexedAgentCommit>()
            A.getLastCommitsIn.id -> {
                val req = body as BusinessRequests.HistoryPage
                val commits = if ((parameters as BusinessParameters.Agent).agentId == SessionAId) timeline.value else secondTimeline
                commits
                    .filter { it.index in req.fromInclusive..req.toInclusive && it.commit.commitType in req.types }
                    .takeLast(req.limit)
            }
            else -> error("Unexpected route ${route.id}")
        }
        return result as R
    }

    @Suppress("UNCHECKED_CAST")
    override fun <P, B, R> snapshots(route: BusinessHttpRoute<P, B, R>, parameters: P, body: B): Flow<R> = flow {
        val isAgentStream = route in setOf<BusinessHttpRoute<*, *, *>>(
            S.headChanges, S.turnState, S.controlsSnapshot, G.listEnvironmentTerminalsFlow,
        )
        if (isAgentStream) activeStreamsState.update { it + 1 }
        try {
            if (route.id in setOf(S.headChanges.id, S.turnState.id, S.controlsSnapshot.id, G.listEnvironmentTerminalsFlow.id)) {
                enteredRoutesState.update { it + route.id }
                if (route == S.headChanges) failNextHead?.let { failure ->
                    failNextHead = null
                    throw failure
                }
                gates[route.id]?.let { gate ->
                    gate.entered.complete(Unit)
                    gate.release.await()
                }
                failures[route.id]?.let { throw it }
            }
            when (route) {
                G.getFrontendSettingsFlow -> emit(CliFrontendSettings() as R)
                G.getSettingsFlow -> emit(BackendSettings(
                    contextSources = AgentContextSourceSettings(),
                    newSession = KodexNewSessionSettings(),
                    sessionTitle = SessionTitleSettings(),
                    mcpServers = emptyMap(),
                ) as R)
                G.getProvidersFlow, G.getProviderCatalogsFlow, G.getMcpServersFlow -> emit(emptyList<Nothing>() as R)
                G.getEnvironmentsFlow -> emit(listOf(env) as R)
                G.unifiedSessionCatalogNonce -> catalogNonce.collect { emit(it as R) }
                S.headChanges -> {
                    val agentId = (parameters as BusinessParameters.Agent).agentId
                    if (agentId == SessionAId) {
                        val current = currentHeadStream
                        val epoch = headEpoch.value
                        current.entered.complete(Unit)
                        combine(headFlow, headEpoch) { head, cur -> head to cur }
                            .takeWhile { (_, cur) -> cur == epoch }
                            .collect { (head, _) -> emit(head as R) }
                        throw BusinessCallException(BusinessCallFailure.Transient)
                    } else {
                        emit(TimelineHead(RevertClock(100L), 1) as R)
                    }
                }
                S.turnState -> emit(TurnState.NotActive as R)
                S.controlsSnapshot -> emit(ControlsSnapshot(0L, emptyList()) as R)
                G.turnErrors -> awaitCancellation()
                G.listEnvironmentTerminalsFlow -> emit(listOf(terminalSummary) as R)
                else -> Unit
            }
            awaitCancellation()
        } finally {
            if (isAgentStream) activeStreamsState.update { it - 1 }
        }
    }

    override fun oauthAttemptStates(ref: AttemptRef): Flow<OAuthAttemptState> = emptyFlow()
    override suspend fun followText(start: BusinessParameters.Output, isCurrent: () -> Boolean, apply: (UInt, String) -> Unit) =
        awaitCancellation()
}
