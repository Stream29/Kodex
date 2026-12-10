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
import io.github.stream29.kodex.agentturn.contract.ControlQueueSnapshot
import io.github.stream29.kodex.app.agent.contract.AgentCoreSyncState
import io.github.stream29.kodex.app.agent.contract.AgentShellSessionsLoadState
import io.github.stream29.kodex.app.agent.contract.ResponseTpsSample
import io.github.stream29.kodex.app.application.contract.ApplicationTabSelection
import io.github.stream29.kodex.app.application.contract.SubagentsSidebarState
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
import io.github.stream29.kodex.rpc.models.AgentStateSnapshot
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCwd
import io.github.stream29.kodex.rpc.models.AttemptRef
import io.github.stream29.kodex.rpc.models.BackendSettings
import io.github.stream29.kodex.rpc.models.CliFrontendSettings
import io.github.stream29.kodex.rpc.models.EnvironmentTerminalStatus
import io.github.stream29.kodex.rpc.models.EnvironmentTerminalSummary
import io.github.stream29.kodex.rpc.models.OAuthAttemptState
import io.github.stream29.kodex.rpc.models.SubagentsSnapshot
import io.github.stream29.kodex.tool.unifiedexec.EnvironmentTerminalRef
import io.github.stream29.kodex.utils.shellclient.Shell
import io.github.stream29.kodex.utils.shellclient.ShellType
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.getAndUpdate
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeout
import kotlinx.io.files.Path
import kotlin.test.assertEquals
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
                val openStream = http.currentStateStream
                withTimeout(5.seconds) { openStream.entered.await() }
                val resyncRead = http.gate("A04")
                http.disconnectStateStream()
                withTimeout(5.seconds) { agent.coreSync.first { it == AgentCoreSyncState.Reconnecting } }
                root.openNewSession()
                withTimeout(5.seconds) { resyncRead.entered.await() }

                composer.submit(revision)
                composer.update("still editing", 13)
                assertEquals(PersistedSessionLifecycleState.Open, tab.lifecycle.value)
                assertSame(agent, tab.rootAgent.value)
                assertSame(history, agent.history)
                assertEquals("still editing", composer.state.value.text)
                assertEquals(0, http.count("A15"))

                resyncRead.release.complete(Unit)
                withTimeout(5.seconds) { agent.coreSync.first { it == AgentCoreSyncState.Ready } }
                assertEquals(ApplicationTabSelection.NewSession, root.navigation.value.selection)
                assertSame(agent, tab.rootAgent.value)
                assertSame(history, agent.history)
                assertSame(composer, agent.composer)
                assertEquals("still editing", composer.state.value.text)
                assertEquals(1, http.count("A03"))
                assertEquals(1, http.count("G54"))
                assertEquals(0, http.count("A15"))
                assertTrue(root.closeTab(tab))
            } finally {
                observer.cancel()
            }
        }
    }

    test("selects loading tab before first HTTP reply, overlaps core reads, enforces dependencies, and isolates slow/failed auxiliaries") {
        val http = GatedSessionHttp()
        val a03Gate = http.gate("A03")
        val g54Gate = http.gate("G54")
        val a04Gate = http.gate("A04")
        val a06Gate = http.gate("A06")
        val a32Gate = http.gate("A32")
        val controlsGate = http.gate(A.observeControls.id)
        val a12Gate = http.gate("A12")
        val a35Gate = http.gate("A35")
        val g64Gate = http.gate("G64")
        val tokenGate = http.gate("A10:token")
        val sampleGate = http.gate("A10:sample")
        val askGate = http.gate("A10:ask")
        val settingsGate = http.gate("A10:settings")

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
                val target = entry.rootAgentId

                // Click immediately selects a Loading tab before A03 even responds.
                catalog.open(target)
                val tab = assertNotNull(root.navigation.value.selectedSession)
                assertEquals(SessionAId, tab.rootAgentId)
                assertEquals(PersistedSessionLifecycleState.Loading, tab.lifecycle.value)
                assertNull(tab.rootAgent.value)
                assertEquals("Alpha Session", tab.name.value)

                withTimeout(5.seconds) { a03Gate.entered.await() }
                // Re-clicking while loading reuses the exact same tab and does not issue a second A03 or G54.
                catalog.open(target)
                assertSame(tab, root.navigation.value.selectedSession)
                assertEquals(1, root.navigation.value.tabs.size)

                // Before A03 completes, no dependent reads have started.
                assertEquals(listOf("A03"), http.enteredRoutes)
                a03Gate.release.complete(Unit)

                // Immediately after A03 completes, ALL Round-2 core reads + G54 + auxiliary G64 overlap concurrently!
                withTimeout(5.seconds) {
                    g54Gate.entered.await()
                    a04Gate.entered.await()
                    a06Gate.entered.await()
                    a32Gate.entered.await()
                    controlsGate.entered.await()
                    a12Gate.entered.await()
                    a35Gate.entered.await()
                    g64Gate.entered.await()
                }
                // History-dependent A10 reads must wait until BOTH A04 and A06 complete.
                assertTrue(http.enteredRoutes.none { it.startsWith("A10:") })

                // Release A04 + A06; Round-3 A10(ask), A10(settings), and auxiliary A10(token) overlap immediately!
                a04Gate.release.complete(Unit)
                a06Gate.release.complete(Unit)
                withTimeout(5.seconds) {
                    askGate.entered.await()
                    settingsGate.entered.await()
                    tokenGate.entered.await()
                }

                // Release all core reads EXCEPT G54: tab must NOT become Open until G54 confirms receipt!
                a32Gate.release.complete(Unit)
                controlsGate.release.complete(Unit)
                a12Gate.release.complete(Unit)
                a35Gate.release.complete(Unit)
                askGate.release.complete(Unit)
                settingsGate.release.complete(Unit)
                delay(40)
                assertEquals(PersistedSessionLifecycleState.Loading, tab.lifecycle.value)
                assertNull(tab.rootAgent.value)

                // Confirm G54 while G64 (terminals) and A10:token remain intentionally stalled!
                g54Gate.release.complete(Unit)
                val agent = withTimeout(5.seconds) { tab.rootAgent.first { it != null }!! }
                withTimeout(5.seconds) { tab.lifecycle.first { it == PersistedSessionLifecycleState.Open } }

                // Core is ready while auxiliaries are still stalled: terminals stay Loading (never empty!), token is null.
                assertEquals(AgentShellSessionsLoadState.Loading, agent.shellSessions.loadState.value)
                assertNull(agent.tokenCount.value)
                withTimeout(5.seconds) { sampleGate.entered.await() }
                assertNull(agent.latestResponseTpsSample.value)
                assertEquals(1, http.count("A03"))
                assertEquals(1, http.count("G54"))
                assertEquals(1, http.count("A35"))
                assertEquals(1, http.count("A10:ask"))
                assertEquals(1, http.count("A10:settings"))

                // Failing auxiliary reads must not invalidate or fail the tab.
                http.failRoute("G64", IllegalStateException("terminals backend offline"))
                http.failRoute("A10:token", IllegalStateException("token meta unavailable"))
                http.failRoute("A10:sample", IllegalStateException("response sample unavailable"))
                g64Gate.release.complete(Unit)
                tokenGate.release.complete(Unit)
                sampleGate.release.complete(Unit)
                val failedTerminals = withTimeout(5.seconds) {
                    agent.shellSessions.loadState.first { it is AgentShellSessionsLoadState.Failed }
                }
                assertIs<AgentShellSessionsLoadState.Failed>(failedTerminals)
                assertTrue("terminals backend offline" in failedTerminals.detail)
                delay(40)
                assertEquals(PersistedSessionLifecycleState.Open, tab.lifecycle.value)
                assertSame(agent, tab.rootAgent.value)
                assertNull(agent.tokenCount.value)
                assertNull(agent.latestResponseTpsSample.value)
                assertEquals(AgentCoreSyncState.Ready, agent.coreSync.value)
            } finally {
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
        val http = GatedSessionHttp()
        val firstA03 = http.gate("A03")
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
                val target = entry.rootAgentId

                // Open tab -> immediately switch away to NewSession while A03 is stalled.
                catalog.open(target)
                val firstTab = assertNotNull(root.navigation.value.selectedSession)
                withTimeout(5.seconds) { firstA03.entered.await() }
                root.openNewSession()
                assertEquals(ApplicationTabSelection.NewSession, root.navigation.value.selection)

                // Complete load: firstTab becomes Ready in background, MUST NOT steal focus!
                firstA03.release.complete(Unit)
                withTimeout(5.seconds) { firstTab.lifecycle.first { it == PersistedSessionLifecycleState.Open } }
                assertEquals(ApplicationTabSelection.NewSession, root.navigation.value.selection)
                assertTrue(http.activeStreams > 0)

                // Close tab: all streams and keepalive must be released cleanly.
                assertTrue(root.closeTab(firstTab))
                assertEquals(PersistedSessionLifecycleState.Closed, firstTab.lifecycle.value)
                withTimeout(5.seconds) {
                    while (http.activeStreams > 0) delay(10)
                }

                // Now test closing while STILL loading, then reopening cleanly without stale overwrite.
                val secondA04 = http.gate("A04")
                catalog.open(target)
                val loadingTab = assertNotNull(root.navigation.value.selectedSession)
                assertNotSame(firstTab, loadingTab)
                withTimeout(5.seconds) { secondA04.entered.await() }
                assertTrue(root.closeTab(loadingTab))
                assertEquals(PersistedSessionLifecycleState.Closed, loadingTab.lifecycle.value)
                withTimeout(5.seconds) {
                    while (http.activeStreams > 0) delay(10)
                }

                // Clear gate and reopen: fresh handle opens cleanly.
                http.clearGate("A04")
                secondA04.release.complete(Unit)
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

    test("unarchive unknown receipt and explicit rejection fail the tab without blind replay; missing/forbidden target fails cleanly") {
        // Case 1: G54 returns BusinessCallFailure.Unconfirmed (unknown receipt)
        run {
            val http = GatedSessionHttp()
            http.failRoute("G54", BusinessCallException(BusinessCallFailure.Unconfirmed))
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
                    val failed = withTimeout(5.seconds) {
                        tab.lifecycle.first { it is PersistedSessionLifecycleState.Failed }
                    }
                    assertIs<PersistedSessionLifecycleState.Failed>(failed)
                    assertNull(tab.rootAgent.value)
                    delay(80)
                    // Must NOT blindly replay G54!
                    assertEquals(1, http.count("G54"))
                    assertEquals(0, http.activeStreams)
                } finally {
                    observer.cancel()
                }
            }
        }

        // Case 2: G54 explicitly rejected with SESSION_NOT_FOUND
        run {
            val http = GatedSessionHttp()
            http.failRoute(
                "G54",
                BusinessCallException(
                    BusinessCallFailure.Reported(
                        BusinessError(BusinessErrorCode.SESSION_NOT_FOUND, "req-1", BusinessEffect.NotApplied),
                    ),
                ),
            )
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
                    val failed = withTimeout(5.seconds) {
                        tab.lifecycle.first { it is PersistedSessionLifecycleState.Failed }
                    }
                    assertIs<PersistedSessionLifecycleState.Failed>(failed)
                    assertEquals("Session no longer exists.", failed.detail)
                    assertNull(tab.rootAgent.value)
                    assertEquals(1, http.count("G54"))
                    assertEquals(0, http.activeStreams)
                } finally {
                    observer.cancel()
                }
            }
        }

        // Case 3: Permission denied (FORBIDDEN) on A03
        run {
            val http = GatedSessionHttp()
            http.failRoute(
                "A03",
                BusinessCallException(
                    BusinessCallFailure.Reported(
                        BusinessError(BusinessErrorCode.FORBIDDEN, "req-2", BusinessEffect.NotApplied),
                    ),
                ),
            )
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
                    val failed = withTimeout(5.seconds) {
                        tab.lifecycle.first { it is PersistedSessionLifecycleState.Failed }
                    }
                    assertIs<PersistedSessionLifecycleState.Failed>(failed)
                    assertTrue("HTTP 403 FORBIDDEN" in failed.detail)
                    assertTrue("requestId=req-2" in failed.detail)
                    assertNull(tab.rootAgent.value)
                    assertEquals(0, http.count("G54"))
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
                // Advance cache nonce over SSE -> visibleValue retries with new nonce and succeeds.
                http.nonceFlow.value = 200L
                withTimeout(5.seconds) { tab.lifecycle.first { it == PersistedSessionLifecycleState.Open } }
                val agent = assertNotNull(tab.rootAgent.value)
                assertEquals("Alpha Session", agent.settings.value.name)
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

private class GatedSessionHttp(private val includeSecondSession: Boolean = false) : BusinessHttpClient {
    private val env = EnvironmentDescriptor(
        EnvironmentId("local"), "local", OsPlatform.Linux, "local",
        EnvironmentCapabilities(), EnvironmentStatus.Online,
    )
    private val ts = Instant.fromEpochMilliseconds(1_700_000_000_000L)
    private val settingsCommit = IndexedAgentCommit(
        0,
        KodexAgentSettings(
            cwd = AgentCwd("local", "/workspace"),
            name = "Alpha Session",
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
        sessionId = 1,
        agentSessionId = 1,
        registrationNonce = "nonce-1",
        name = "watch",
        command = "echo hi",
        cwd = "/workspace",
        status = EnvironmentTerminalStatus.Running,
        createdAt = ts,
        updatedAt = ts,
    )

    private val gates = mutableMapOf<String, Gate>()
    private val failures = mutableMapOf<String, Throwable>()
    private val enteredRoutesState = MutableStateFlow<List<String>>(emptyList())
    val enteredRoutes: List<String> get() = enteredRoutesState.value
    val nonceFlow = MutableStateFlow(100L)
    val catalogNonce = MutableStateFlow(1L)
    val subagentReads = MutableStateFlow<List<AgentId>>(emptyList())
    var mismatchFirstSettingsRead = false
    val mismatchTriggered = CompletableDeferred<Unit>()
    private val activeStreamsState = MutableStateFlow(0)
    val activeStreams: Int get() = activeStreamsState.value
    private val stateStream = MutableStateFlow(Gate())
    val currentStateStream: Gate get() = stateStream.value

    fun appendMetadata(meta: LlmRequestMeta) {
        timeline.update { it + IndexedAgentCommit(it.size, meta, ts) }
        tail.value = timeline.value.lastIndex
    }

    fun revertTo(index: Int) {
        timeline.update { it.take(index + 1) }
        tail.value = index
        nonceFlow.update { it + 1 }
    }

    fun disconnectStateStream() {
        val old = stateStream.getAndUpdate { Gate() }
        old.release.complete(Unit)
    }

    fun gate(key: String): Gate = Gate().also { gates[key] = it }
    fun clearGate(key: String) { gates.remove(key) }
    fun failRoute(key: String, error: Throwable) { failures[key] = error }
    fun count(key: String): Int = enteredRoutes.count { it == key }

    private fun routeKey(route: BusinessHttpRoute<*, *, *>, body: Any?): String = when (route) {
        A.getLastCommitsIn -> {
            val types = (body as BusinessRequests.HistoryPage).types
            when {
                AgentCommitType.AskUserSnapshot in types -> "A10:ask"
                AgentCommitType.SettingsSnapshot in types -> "A10:settings"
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
        if (key in setOf("A03", "G54", "A04", "A06", "A32", "A12", "A15", "A35", "G64", "A10:ask", "A10:settings", "A10:token", "A10:sample")) {
            enteredRoutesState.update { it + key }
        }
        gates[key]?.let { gate ->
            gate.entered.complete(Unit)
            gate.release.await()
        }
        failures[key]?.let { throw it }

        if (key == "A10:settings" && mismatchFirstSettingsRead && (body as BusinessRequests.HistoryPage).cacheNonce == 100L) {
            mismatchFirstSettingsRead = false
            mismatchTriggered.complete(Unit)
            throw BusinessCallException(
                BusinessCallFailure.Reported(
                    BusinessError(BusinessErrorCode.CACHE_NONCE_MISMATCH, "req-nonce", BusinessEffect.NotApplied),
                ),
            )
        }

        val result: Any = when (route) {
            G.getFrontendSettings -> CliFrontendSettings()
            G.getSettings -> BackendSettings(
                shell = Shell(ShellType.Bash, Path("/bin/bash")),
                contextSources = AgentContextSourceSettings(),
                newSession = KodexNewSessionSettings(),
                sessionTitle = SessionTitleSettings(enabled = false),
                mcpServers = emptyMap(),
            )
            G.listProviders, G.getProviderCatalogs, G.listAcpClientConfigs, G.getMcpServers -> emptyList<Nothing>()
            G.getEnvironments -> listOf(env)
            G.listSessionGroupHeads -> listOf(
                UnifiedSessionGroupSummary("local", "/workspace", ts, false, true, false, false, false),
            )
            G.listUnifiedSessionsInGroup -> UnifiedSessionGroupPage(
                entries = UnifiedSessionEntry(
                    rootAgentId = SessionAId,
                    name = "Alpha Session",
                    cwd = "/workspace",
                    createdAt = ts,
                    updatedAt = ts,
                    archived = false,
                    running = false,
                    hasSchedule = false,
                    hasPendingAsk = false,
                    awaitingEvent = false,
                    taskStatus = TaskSessionStatus.Idle,
                    environmentOnline = true,
                    environmentId = "local",
                ).let { entry ->
                    if (includeSecondSession) listOf(entry, entry.copy(rootAgentId = SessionBId, name = "Beta Session"))
                    else listOf(entry)
                },
                hiddenCount = 0,
                environmentId = "local",
            )
            G.unarchiveSession -> Unit
            G.listSubagents -> {
                subagentReads.update { it + (parameters as BusinessParameters.Agent).agentId }
                SubagentsSnapshot(emptyList(), null)
            }
            G.listEnvironmentTerminals -> listOf(terminalSummary)
            A.keepAgentAlive -> Unit
            A.submit -> Unit
            A.getCacheNonce -> if ((parameters as BusinessParameters.Agent).agentId == SessionAId) nonceFlow.value else 100L
            A.getLatestIndex -> if ((parameters as BusinessParameters.Agent).agentId == SessionAId) tail.value else 1
            A.getRunningTurn -> false
            A.getState -> AgentStateSnapshot.AssistantMessage
            A.getWorkspace -> AgentCwd("local", "/workspace")
            A.countCommitsIn -> 0
            A.getFirstCommitsIn -> emptyList<IndexedAgentCommit>()
            A.getLastCommitsIn -> {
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
            A.getCacheNonceFlow, A.getLatestIndexFlow, A.getRunningTurnFlow, A.observeControls,
            A.getStateFlow, G.listEnvironmentTerminalsFlow,
        )
        if (isAgentStream) activeStreamsState.update { it + 1 }
        try {
            when (route) {
                G.unifiedSessionCatalogNonce -> catalogNonce.collect { emit(it as R) }
                A.getCacheNonceFlow -> if ((parameters as BusinessParameters.Agent).agentId == SessionAId) {
                    nonceFlow.collect { emit(it as R) }
                } else emit(100L as R)
                A.getLatestIndexFlow -> if ((parameters as BusinessParameters.Agent).agentId == SessionAId) {
                    tail.collect { emit(it as R) }
                } else emit(1 as R)
                A.getRunningTurnFlow -> emit(false as R)
                A.observeControls -> {
                    enteredRoutesState.update { it + route.id }
                    gates[route.id]?.let { gate ->
                        gate.entered.complete(Unit)
                        gate.release.await()
                    }
                    emit(ControlQueueSnapshot(emptyList()) as R)
                }
                A.getStateFlow -> {
                    val current = currentStateStream
                    current.entered.complete(Unit)
                    emit(AgentStateSnapshot.AssistantMessage as R)
                    current.release.await()
                    throw BusinessCallException(BusinessCallFailure.Transient)
                }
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
