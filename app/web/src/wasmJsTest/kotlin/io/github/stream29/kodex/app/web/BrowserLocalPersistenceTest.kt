@file:OptIn(kotlin.js.ExperimentalWasmJsInterop::class)

package io.github.stream29.kodex.app.web

import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.agentschedule.contract.ManagedScheduleEntry
import io.github.stream29.kodex.agentschedule.contract.ScheduleRecord
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCommit
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCwd
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentProviderConfig
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentProviderSelection
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.KodexAgentSettings
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.SessionLifecycle
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.SessionLifecycleKind
import io.github.stream29.kodex.agentstorage.contract.TimelineHead
import io.github.stream29.kodex.agentturn.contract.TurnState
import io.github.stream29.kodex.app.agent.contract.AgentHistoryActionState
import io.github.stream29.kodex.app.agent.contract.AgentLifecycleState
import io.github.stream29.kodex.app.agent.contract.AgentSettingsViewModel
import io.github.stream29.kodex.app.agent.contract.AgentTerminalRegistry
import io.github.stream29.kodex.app.agent.contract.AgentViewModel
import io.github.stream29.kodex.app.agent.contract.ComposerDependencies
import io.github.stream29.kodex.app.agent.contract.ComposerFailureReporter
import io.github.stream29.kodex.app.agent.contract.ComposerOwnerId
import io.github.stream29.kodex.app.agent.contract.ComposerSubmitPort
import io.github.stream29.kodex.app.agent.contract.ComposerViewModel
import io.github.stream29.kodex.app.agent.contract.HistoryIndexViewModel
import io.github.stream29.kodex.app.agent.contract.RequestUserInputViewModel
import io.github.stream29.kodex.app.application.contract.AgentPageActionTarget
import io.github.stream29.kodex.app.application.contract.ApplicationNavigationState
import io.github.stream29.kodex.app.application.contract.ApplicationPopupState
import io.github.stream29.kodex.app.application.contract.ApplicationTabSelection
import io.github.stream29.kodex.app.application.contract.ApplicationViewModel
import io.github.stream29.kodex.app.application.contract.ChildNavigationOrigin
import io.github.stream29.kodex.app.application.contract.DocumentPreviewMode
import io.github.stream29.kodex.app.application.contract.EnvironmentFileTarget
import io.github.stream29.kodex.app.application.contract.EnvironmentFilesRootKey
import io.github.stream29.kodex.app.application.contract.EnvironmentFilesState
import io.github.stream29.kodex.app.application.contract.EnvironmentFilesViewModel
import io.github.stream29.kodex.app.application.contract.EnvironmentInlineImage
import io.github.stream29.kodex.app.application.contract.EnvironmentPreviewState
import io.github.stream29.kodex.app.application.contract.EnvironmentPreviewViewModel
import io.github.stream29.kodex.app.application.contract.EnvironmentReviewPatch
import io.github.stream29.kodex.app.application.contract.FileIdentity
import io.github.stream29.kodex.app.application.contract.FrontendToastHost
import io.github.stream29.kodex.app.application.contract.FrontendToastSeverity
import io.github.stream29.kodex.app.application.contract.MaxPersistedEnvironmentFileExpandedPaths
import io.github.stream29.kodex.app.application.contract.SettingsPopupTarget
import io.github.stream29.kodex.app.application.contract.SidebarLocalSeed
import io.github.stream29.kodex.app.application.contract.SidebarSettingsViewModel
import io.github.stream29.kodex.app.application.contract.SidebarWidthRequests
import io.github.stream29.kodex.app.application.contract.SubagentsSidebarManualFolds
import io.github.stream29.kodex.app.application.contract.SubagentsSidebarState
import io.github.stream29.kodex.app.application.contract.SubagentsSidebarViewModel
import io.github.stream29.kodex.app.application.contract.WorkingDirectoryTarget
import io.github.stream29.kodex.app.application.contract.normalizeEnvironmentFilesRootKey
import io.github.stream29.kodex.app.history.contract.AgentHistoryViewModel
import io.github.stream29.kodex.app.pathpicker.contract.DirectoryPickerBrowser
import io.github.stream29.kodex.app.pathpicker.contract.DirectoryPickerDependencies
import io.github.stream29.kodex.app.pathpicker.contract.DirectoryPickerEffect
import io.github.stream29.kodex.app.pathpicker.contract.DirectoryPickerLoadState
import io.github.stream29.kodex.app.pathpicker.contract.RecentDirectoriesRegistry
import io.github.stream29.kodex.app.pathpicker.contract.createRecentDirectoriesRegistry
import io.github.stream29.kodex.app.pathpicker.createDirectoryPickerViewModel
import io.github.stream29.kodex.app.runtimeconfiguration.RuntimeConfigurationViewModel
import io.github.stream29.kodex.app.schedules.SchedulesCatalogPort
import io.github.stream29.kodex.app.schedules.SchedulesCatalogViewModel
import io.github.stream29.kodex.app.schedules.createSchedulesCatalogViewModel
import io.github.stream29.kodex.app.session.contract.AgentParentAnchor
import io.github.stream29.kodex.app.session.contract.AgentTabViewModel
import io.github.stream29.kodex.app.session.contract.DraftProviderSelection
import io.github.stream29.kodex.app.session.contract.NewSessionDraftSettings
import io.github.stream29.kodex.app.session.contract.NewSessionLocalOverrides
import io.github.stream29.kodex.app.session.contract.NewSessionViewModel
import io.github.stream29.kodex.app.session.contract.PersistedSessionLifecycleState
import io.github.stream29.kodex.app.sessioncatalog.contract.AgentSummary
import io.github.stream29.kodex.app.sessioncatalog.contract.AgentSummaryStore
import io.github.stream29.kodex.app.sessioncatalog.contract.CatalogReadQuery
import io.github.stream29.kodex.app.sessioncatalog.contract.CatalogReadResult
import io.github.stream29.kodex.app.sessioncatalog.contract.EnvExpansion
import io.github.stream29.kodex.app.sessioncatalog.contract.Expansion
import io.github.stream29.kodex.app.sessioncatalog.contract.Key
import io.github.stream29.kodex.app.sessioncatalog.contract.Page
import io.github.stream29.kodex.app.sessioncatalog.contract.SessionGroupActions
import io.github.stream29.kodex.app.sessioncatalog.contract.SessionGroupFocus
import io.github.stream29.kodex.app.sessioncatalog.contract.SessionGroupKey
import io.github.stream29.kodex.app.sessioncatalog.contract.SessionGroupReads
import io.github.stream29.kodex.app.sessioncatalog.contract.SessionGroupsViewModel
import io.github.stream29.kodex.app.sessioncatalog.contract.TaskEnvironmentKey
import io.github.stream29.kodex.app.sessioncatalog.contract.TaskSessionStatus
import io.github.stream29.kodex.app.sessioncatalog.contract.TasksCatalogViewModel
import io.github.stream29.kodex.app.sessioncatalog.contract.UnifiedSessionEntry
import io.github.stream29.kodex.app.sessioncatalog.contract.UnifiedSessionGroupPage
import io.github.stream29.kodex.app.sessioncatalog.contract.UnifiedSessionGroupPartition
import io.github.stream29.kodex.app.sessioncatalog.contract.UnifiedSessionGroupSummary
import io.github.stream29.kodex.app.sessioncatalog.contract.UnifiedTasksQuery
import io.github.stream29.kodex.app.sessioncatalog.contract.UnifiedTasksSnapshot
import io.github.stream29.kodex.app.sessioncatalog.contract.createAgentSummaryStore
import io.github.stream29.kodex.app.sessioncatalog.contract.createSessionGroupsViewModel
import io.github.stream29.kodex.app.sessioncatalog.contract.createTasksCatalogViewModel
import io.github.stream29.kodex.app.settings.contract.SettingsPage
import io.github.stream29.kodex.cli.agent.createComposerDraft
import io.github.stream29.kodex.cli.agent.createComposerViewModel
import io.github.stream29.kodex.cli.settings.MinimumSidebarWidthColumns
import io.github.stream29.kodex.cli.settings.SidebarSettings
import io.github.stream29.kodex.cli.settings.ToolWindowId
import io.github.stream29.kodex.cli.settings.ToolWindowSide
import io.github.stream29.kodex.env.protocol.EnvironmentDescriptor
import io.github.stream29.kodex.openai.ModelInfo
import io.github.stream29.kodex.openai.OpenAiModelId
import io.github.stream29.kodex.openai.ReasoningEffort
import io.github.stream29.kodex.openai.ServiceTier
import io.github.stream29.kodex.rpc.models.AgentStateSnapshot
import io.github.stream29.kodex.rpc.models.DirectoryQueryFailure
import io.github.stream29.kodex.rpc.models.DirectoryValidationResult
import io.github.stream29.kodex.rpc.models.EnvironmentDirectoryPage
import io.github.stream29.kodex.rpc.models.EnvironmentEntriesResult
import io.github.stream29.kodex.rpc.models.OpenAiOAuthTarget
import io.github.stream29.kodex.rpc.models.TurnControlAccepted
import io.github.stream29.kodex.utils.localstorage.ClientLocalStore
import io.github.stream29.kodex.utils.localstorage.ClientLocalStoreDurability
import io.github.stream29.kodex.utils.localstorage.LocalStorageCapacityException
import io.github.stream29.kodex.utils.localstorage.LocalStorageIOException
import io.github.stream29.kodex.utils.localstorage.LocalStorageScope
import io.github.stream29.kodex.utils.localstorage.inMemoryClientLocalStore
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.browser.window
import org.w3c.dom.events.Event
import kotlin.math.roundToInt
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Instant

private const val BackendIdA: String = "550e8400-e29b-41d4-a716-44665544000a"
private const val BackendIdB: String = "550e8400-e29b-41d4-a716-44665544000b"

val browserLocalPersistenceTest by testSuite {
    test("isolates drafts, tabs, and NewSession overrides per backend_instance_id while sharing Device UI preferences") {
        withRealClockScope { scope ->
            RecordingClientLocalStore(inMemoryClientLocalStore(), defaultDurability = ClientLocalStoreDurability.Persistent).use { store ->
                // Session on Backend A
                val appA = FakeApplicationViewModel(scope)
                val sidebarsA = FakeSidebarSettingsViewModel()
                val ctrlA = BrowserLocalPersistenceController(
                    scope = scope,
                    viewModel = appA,
                    store = store,
                    backendInstanceId = BackendIdA,
                    sidebarSettings = sidebarsA,
                    draftDebounceMs = 20L,
                    tabsDebounceMs = 20L,
                    preferenceDebounceMs = 20L,
                )
                ctrlA.start()
                delay(40)

                appA.newSession.composer.update("draft-for-backend-A")
                appA.openAgentTab(AgentId(11))
                appA.fakeNewSession.emitOverrides(
                    NewSessionLocalOverrides(
                        explicitLocation = AgentCwd("env-a", "/repo/a"),
                        providerOverride = AgentProviderConfig.Gemini("gem-a", OpenAiModelId("gemini-2.5-pro")),
                    ),
                )
                sidebarsA.toggle(ToolWindowId.Sessions)
                sidebarsA.resizeRequestedWidth(ToolWindowSide.Left, 36.5)
                appA.fakePreview.setMode(DocumentPreviewMode.Raw)
                delay(80)
                ctrlA.closeAndJoin()

                // Session on Backend B sees ZERO Backend A business state, but DOES inherit Device sidebars & preview mode!
                val appB = FakeApplicationViewModel(scope)
                val sidebarsB = FakeSidebarSettingsViewModel()
                sidebarsB.initializeViewport(120)
                val ctrlB = BrowserLocalPersistenceController(
                    scope = scope,
                    viewModel = appB,
                    store = store,
                    backendInstanceId = BackendIdB,
                    sidebarSettings = sidebarsB,
                    draftDebounceMs = 20L,
                    tabsDebounceMs = 20L,
                    preferenceDebounceMs = 20L,
                )
                ctrlB.start()
                delay(60)

                assertEquals("", appB.newSession.composer.state.value.text)
                assertTrue(appB.navigation.value.tabs.isEmpty())
                assertNull(appB.fakeNewSession.restoredOverrides)
                assertEquals(ToolWindowId.Sessions, sidebarsB.state.value.activeLeft)
                assertEquals(36.5, sidebarsB.requestedWidths.value.left)
                assertEquals(DocumentPreviewMode.Raw, appB.fakePreview.defaultDocumentMode.value)

                appB.newSession.composer.update("draft-for-backend-B")
                appB.openAgentTab(AgentId(22))
                delay(80)
                ctrlB.closeAndJoin()

                // Re-entering Backend A restores Backend A's isolated state verbatim!
                val appA2 = FakeApplicationViewModel(scope)
                val sidebarsA2 = FakeSidebarSettingsViewModel()
                val ctrlA2 = BrowserLocalPersistenceController(
                    scope = scope,
                    viewModel = appA2,
                    store = store,
                    backendInstanceId = BackendIdA,
                    sidebarSettings = sidebarsA2,
                    draftDebounceMs = 20L,
                    tabsDebounceMs = 20L,
                    preferenceDebounceMs = 20L,
                )
                ctrlA2.start()
                delay(60)

                assertEquals("draft-for-backend-A", appA2.newSession.composer.state.value.text)
                assertEquals(listOf(AgentId(11)), appA2.navigation.value.tabs.map { it.agentId })
                assertEquals(
                    NewSessionLocalOverrides(
                        explicitLocation = AgentCwd("env-a", "/repo/a"),
                        providerOverride = AgentProviderConfig.Gemini("gem-a", OpenAiModelId("gemini-2.5-pro")),
                    ),
                    appA2.fakeNewSession.restoredOverrides,
                )
                assertEquals(ToolWindowId.Sessions, sidebarsA2.state.value.activeLeft)
                assertEquals(DocumentPreviewMode.Raw, appA2.fakePreview.defaultDocumentMode.value)
                ctrlA2.closeAndJoin()
            }
        }
    }

    test("missing or invalid backend_instance_id fails closed without falling back to Device scope") {
        withRealClockScope { scope ->
            for (invalidId in listOf(null, "", "   ", "bad/id", "../escape")) {
                RecordingClientLocalStore(inMemoryClientLocalStore(), defaultDurability = ClientLocalStoreDurability.Persistent).use { store ->
                    val app = FakeApplicationViewModel(scope)
                    val sidebars = FakeSidebarSettingsViewModel()
                    val ctrl = BrowserLocalPersistenceController(
                        scope = scope,
                        viewModel = app,
                        store = store,
                        backendInstanceId = invalidId,
                        sidebarSettings = sidebars,
                        draftDebounceMs = 20L,
                        tabsDebounceMs = 20L,
                        preferenceDebounceMs = 20L,
                    )
                    ctrl.start()
                    delay(40)

                    app.newSession.composer.update("must-not-write-to-device")
                    app.openAgentTab(AgentId(7))
                    app.fakeNewSession.emitOverrides(
                        NewSessionLocalOverrides(explicitLocation = AgentCwd("env-1", "/tmp")),
                    )
                    sidebars.toggle(ToolWindowId.Files)
                    delay(80)

                    // Zero Backend business data leaked into Device scope!
                    assertTrue(store.getNamespace(LocalStorageScope.Device, DraftsStorageNamespace).isEmpty())
                    assertTrue(store.getNamespace(LocalStorageScope.Device, TabsStorageNamespace).isEmpty())
                    assertTrue(store.getNamespace(LocalStorageScope.Device, NewSessionOverrideStorageNamespace).isEmpty())

                    // Device UI preference still persists cleanly.
                    assertNotNull(store.get(LocalStorageScope.Device, SidebarsStorageNamespace, SidebarsStorageKey))

                    // Reload barrier fails closed instead of faking confirmation.
                    val receipt = ctrl.flushPendingWithReceipt(forceVerify = true)
                    assertFalse(receipt.confirmed)
                    assertEquals("backend-instance-id-invalid", receipt.reason)
                    ctrl.closeAndJoin()
                }
            }
        }
    }

    test("migrates legacy Device drafts and tabs once to Backend(b), and never deletes old keys on write failure") {
        withRealClockScope { scope ->
            // Case 1: Write failure during migration rolls back partial writes and preserves ALL legacy Device keys.
            RecordingClientLocalStore(inMemoryClientLocalStore(), defaultDurability = ClientLocalStoreDurability.Persistent).use { store ->
                store.put(LocalStorageScope.Device, DraftsStorageNamespace, NewSessionDraftKey, encodeDraftEnvelope("legacy-draft", 100L))
                store.put(LocalStorageScope.Device, DraftsStorageNamespace, agentDraftStorageKey(AgentId(5)), encodeDraftEnvelope("legacy-agent-5", 200L))
                store.put(LocalStorageScope.Device, TabsStorageNamespace, OpenTabsStorageKey, encodeTabsSnapshot(PersistedTabsSnapshot(listOf(AgentId(5)), AgentId(5))))

                var putCount = 0
                store.onPut = { targetScope, namespace, _, _ ->
                    if (targetScope is LocalStorageScope.Backend && namespace == DraftsStorageNamespace) {
                        putCount++
                        if (putCount == 2) throw LocalStorageIOException("Simulated write failure on 2nd draft")
                    }
                }

                val backendA = LocalStorageScope.Backend(BackendIdA)
                migrateLegacyDeviceBusinessData(store, backendA)

                // Drafts failed on 2nd entry -> rolled back target AND preserved BOTH legacy Device drafts!
                assertEquals(2, store.getNamespace(LocalStorageScope.Device, DraftsStorageNamespace).size)
                assertTrue(store.getNamespace(backendA, DraftsStorageNamespace).isEmpty())
                // Tabs succeeded -> migrated & deleted from Device.
                assertTrue(store.getNamespace(LocalStorageScope.Device, TabsStorageNamespace).isEmpty())
                assertNotNull(store.get(backendA, TabsStorageNamespace, OpenTabsStorageKey))

                // Case 2: Once storage recovers, controller startup completes migration and restores legacy drafts & tabs.
                store.onPut = null
                val app = FakeApplicationViewModel(scope)
                val ctrl = BrowserLocalPersistenceController(
                    scope = scope,
                    viewModel = app,
                    store = store,
                    backendInstanceId = BackendIdA,
                    draftDebounceMs = 20L,
                    tabsDebounceMs = 20L,
                )
                ctrl.start()
                delay(60)

                assertTrue(store.getNamespace(LocalStorageScope.Device, DraftsStorageNamespace).isEmpty())
                assertEquals("legacy-draft", app.newSession.composer.state.value.text)
                assertEquals(listOf(AgentId(5)), app.navigation.value.tabs.map { it.agentId })
                assertEquals("legacy-agent-5", app.navigation.value.selectedTab?.agent?.value?.composer?.state?.value?.text)
                ctrl.closeAndJoin()
            }
        }
    }

    test("active sign-out checks unsent drafts, stops controller, clears Backend(b) and preserves Device; passive 401 retains Backend(b)") {
        withRealClockScope { scope ->
            RecordingClientLocalStore(inMemoryClientLocalStore(), defaultDurability = ClientLocalStoreDurability.Persistent).use { store ->
                val backendA = LocalStorageScope.Backend(BackendIdA)
                val app = FakeApplicationViewModel(scope)
                val sidebars = FakeSidebarSettingsViewModel()
                val ctrl = BrowserLocalPersistenceController(
                    scope = scope,
                    viewModel = app,
                    store = store,
                    backendInstanceId = BackendIdA,
                    sidebarSettings = sidebars,
                    draftDebounceMs = 20L,
                    tabsDebounceMs = 20L,
                    preferenceDebounceMs = 20L,
                )
                val barrier = BrowserLocalPersistenceBarrier(store, ctrl, backendA)
                barrier.start()
                delay(40)

                assertFalse(barrier.hasUnsentDrafts())
                app.newSession.composer.update("unsent work")
                app.openAgentTab(AgentId(9))
                app.fakeNewSession.emitOverrides(
                    NewSessionLocalOverrides(explicitLocation = AgentCwd("env-1", "/work")),
                )
                sidebars.toggle(ToolWindowId.Files)
                app.fakePreview.setMode(DocumentPreviewMode.Raw)
                delay(80)

                assertTrue(barrier.hasUnsentDrafts())

                // Simulate passive 401 expiry: close controller without clearing Backend(b), then re-sign-in.
                ctrl.closeAndJoin()
                assertNotNull(store.get(backendA, DraftsStorageNamespace, NewSessionDraftKey))
                assertNotNull(store.get(backendA, TabsStorageNamespace, OpenTabsStorageKey))
                assertNotNull(store.get(backendA, NewSessionOverrideStorageNamespace, NewSessionOverrideStorageKey))

                val appAfterRelogin = FakeApplicationViewModel(scope)
                val sidebarsAfterRelogin = FakeSidebarSettingsViewModel()
                val ctrlAfterRelogin = BrowserLocalPersistenceController(
                    scope = scope,
                    viewModel = appAfterRelogin,
                    store = store,
                    backendInstanceId = BackendIdA,
                    sidebarSettings = sidebarsAfterRelogin,
                    draftDebounceMs = 20L,
                    tabsDebounceMs = 20L,
                    preferenceDebounceMs = 20L,
                )
                val barrierAfterRelogin = BrowserLocalPersistenceBarrier(store, ctrlAfterRelogin, backendA)
                barrierAfterRelogin.start()
                delay(60)
                assertEquals("unsent work", appAfterRelogin.newSession.composer.state.value.text)
                assertEquals(listOf(AgentId(9)), appAfterRelogin.navigation.value.tabs.map { it.agentId })
                assertTrue(barrierAfterRelogin.hasUnsentDrafts())

                // Now simulate active confirmed Sign out: stops controller, clears Backend(b), keeps Device UI prefs!
                barrierAfterRelogin.stopControllerAndClearBackendData()
                for (ns in BackendBusinessNamespaces) {
                    assertTrue(store.getNamespace(backendA, ns).isEmpty(), "Expected Backend(b) namespace '$ns' to be cleared")
                }
                assertNotNull(store.get(LocalStorageScope.Device, SidebarsStorageNamespace, SidebarsStorageKey))
                assertNotNull(store.get(LocalStorageScope.Device, PreviewModeStorageNamespace, PreviewModeStorageKey))
                barrierAfterRelogin.closeAndAwait()
            }
        }
    }

    test("Settings Clear local browser data clears both Device and Backend(b) namespaces without touching cloud state") {
        withRealClockScope { scope ->
            RecordingClientLocalStore(inMemoryClientLocalStore(), defaultDurability = ClientLocalStoreDurability.Persistent).use { store ->
                val backendA = LocalStorageScope.Backend(BackendIdA)
                val app = FakeApplicationViewModel(scope)
                val sidebars = FakeSidebarSettingsViewModel()
                val ctrl = BrowserLocalPersistenceController(
                    scope = scope,
                    viewModel = app,
                    store = store,
                    backendInstanceId = BackendIdA,
                    sidebarSettings = sidebars,
                    draftDebounceMs = 20L,
                    tabsDebounceMs = 20L,
                    preferenceDebounceMs = 20L,
                )
                val barrier = BrowserLocalPersistenceBarrier(store, ctrl, backendA)
                barrier.start()
                delay(40)

                app.newSession.composer.update("draft-to-wipe")
                app.openAgentTab(AgentId(3))
                app.fakeNewSession.emitOverrides(NewSessionLocalOverrides(explicitLocation = AgentCwd("env-1", "/tmp")))
                sidebars.toggle(ToolWindowId.Tasks)
                app.fakePreview.setMode(DocumentPreviewMode.Raw)
                delay(80)

                barrier.clearAllLocalBrowserData()
                for (ns in BackendBusinessNamespaces) {
                    assertTrue(store.getNamespace(backendA, ns).isEmpty(), "Expected Backend namespace '$ns' cleared")
                }
                for (ns in DevicePreferenceNamespaces) {
                    assertTrue(store.getNamespace(LocalStorageScope.Device, ns).isEmpty(), "Expected Device namespace '$ns' cleared")
                }
                barrier.closeAndAwait()
            }
        }
    }

    test("draft capacity full, >64 KiB payload, and :memory: fallback never evict older drafts and emit one-time warning toasts") {
        withRealClockScope { scope ->
            // Case 1: Capacity exceeded -> NEVER deletes existing draft, retains edit in memory, no persistent receipt, 1 warning toast.
            RecordingClientLocalStore(inMemoryClientLocalStore(), defaultDurability = ClientLocalStoreDurability.Persistent).use { store ->
                val backendA = LocalStorageScope.Backend(BackendIdA)
                store.put(backendA, DraftsStorageNamespace, agentDraftStorageKey(AgentId(99)), encodeDraftEnvelope("precious-older-draft", 1L))
                store.onPut = { targetScope, namespace, key, _ ->
                    if (targetScope == backendA && namespace == DraftsStorageNamespace && key == NewSessionDraftKey) {
                        throw LocalStorageCapacityException()
                    }
                }

                val app = FakeApplicationViewModel(scope)
                val ctrl = BrowserLocalPersistenceController(
                    scope = scope,
                    viewModel = app,
                    store = store,
                    backendInstanceId = BackendIdA,
                    draftDebounceMs = 20L,
                    tabsDebounceMs = 20L,
                )
                ctrl.start()
                delay(40)

                app.newSession.composer.update("new edit when full")
                delay(60)
                app.newSession.composer.update("second edit when still full")
                delay(60)

                // Existing older draft MUST still exist intact!
                assertEquals(
                    "precious-older-draft",
                    decodeDraftEnvelope(assertNotNull(store.get(backendA, DraftsStorageNamespace, agentDraftStorageKey(AgentId(99))))).text,
                )
                assertEquals("second edit when still full", app.newSession.composer.state.value.text)
                assertFalse(ctrl.flushPendingWithReceipt(forceVerify = false).confirmed)
                val capacityToasts = app.toastHost.toasts.value.filter {
                    it.severity == FrontendToastSeverity.Warning && it.message.contains("full", ignoreCase = true)
                }
                assertEquals(1, capacityToasts.size)
                ctrl.closeAndJoin()
            }

            // Case 2: >64 KiB draft + :memory: fallback -> one-time warning toast each, no forged Persistent receipt.
            RecordingClientLocalStore(inMemoryClientLocalStore(), defaultDurability = ClientLocalStoreDurability.InMemory).use { store ->
                val app = FakeApplicationViewModel(scope)
                val ctrl = BrowserLocalPersistenceController(
                    scope = scope,
                    viewModel = app,
                    store = store,
                    backendInstanceId = BackendIdA,
                    draftDebounceMs = 20L,
                    tabsDebounceMs = 20L,
                )
                ctrl.start()
                delay(40)

                // :memory: fallback detected once on startup.
                val memoryToasts = app.toastHost.toasts.value.filter {
                    it.severity == FrontendToastSeverity.Warning && it.message.contains("memory", ignoreCase = true)
                }
                assertEquals(1, memoryToasts.size)

                val oversized = "x".repeat(66_000)
                app.newSession.composer.update(oversized)
                delay(60)
                assertEquals(oversized, app.newSession.composer.state.value.text)
                assertNull(store.get(LocalStorageScope.Backend(BackendIdA), DraftsStorageNamespace, NewSessionDraftKey))
                assertFalse(ctrl.flushPendingWithReceipt(forceVerify = true).confirmed)
                val sizeToasts = app.toastHost.toasts.value.filter {
                    it.severity == FrontendToastSeverity.Warning && it.message.contains("64 KiB")
                }
                assertEquals(1, sizeToasts.size)
                ctrl.closeAndJoin()
            }
        }
    }

    test("future snapshot versions (v = 99) decode as UnsupportedVersion and are preserved untouched on disk") {
        withRealClockScope { scope ->
            RecordingClientLocalStore(inMemoryClientLocalStore(), defaultDurability = ClientLocalStoreDurability.Persistent).use { store ->
                val backendA = LocalStorageScope.Backend(BackendIdA)
                val futureTabs = """{"v":99,"tabs":[1,2],"selected":1,"extra":"future"}"""
                val futureSidebars = """{"v":99,"activeLeft":"Sessions","futureField":true}"""
                val futurePreview = """{"v":99,"mode":"Raw"}"""
                val futureNewSession = """{"v":99,"explicitLocation":{"environmentId":"env-1","path":"/future"}}"""

                assertIs<VersionedSnapshotDecodeResult.UnsupportedVersion>(decodeTabsSnapshot(futureTabs))
                assertIs<VersionedSnapshotDecodeResult.UnsupportedVersion>(decodeSidebarsSnapshot(futureSidebars))
                assertIs<VersionedSnapshotDecodeResult.UnsupportedVersion>(decodeDocumentPreviewModeSnapshot(futurePreview))
                assertIs<VersionedSnapshotDecodeResult.UnsupportedVersion>(decodeNewSessionOverridesSnapshot(futureNewSession))
                assertIs<VersionedSnapshotDecodeResult.Corrupted>(decodeTabsSnapshot("{not-json"))
                assertIs<VersionedSnapshotDecodeResult.Corrupted>(decodeTabsSnapshot("""{"v":1,"tabs":"bad"}"""))

                store.put(backendA, TabsStorageNamespace, OpenTabsStorageKey, futureTabs)
                store.put(LocalStorageScope.Device, SidebarsStorageNamespace, SidebarsStorageKey, futureSidebars)
                store.put(LocalStorageScope.Device, PreviewModeStorageNamespace, PreviewModeStorageKey, futurePreview)
                store.put(backendA, NewSessionOverrideStorageNamespace, NewSessionOverrideStorageKey, futureNewSession)

                val app = FakeApplicationViewModel(scope)
                val sidebars = FakeSidebarSettingsViewModel()
                val ctrl = BrowserLocalPersistenceController(
                    scope = scope,
                    viewModel = app,
                    store = store,
                    backendInstanceId = BackendIdA,
                    sidebarSettings = sidebars,
                    draftDebounceMs = 20L,
                    tabsDebounceMs = 20L,
                    preferenceDebounceMs = 20L,
                )
                ctrl.start()
                sidebars.initializeViewport(120)
                delay(80)

                // Force verify flush must also NEVER overwrite future-version records!
                val receipt = ctrl.flushPendingWithReceipt(forceVerify = true)
                assertTrue(receipt.confirmed)
                assertTrue(app.navigation.value.tabs.isEmpty())
                assertNull(sidebars.state.value.activeLeft)
                assertEquals(DocumentPreviewMode.Render, app.fakePreview.defaultDocumentMode.value)
                assertNull(app.fakeNewSession.restoredOverrides)

                // Exact raw bytes remain untouched on disk!
                assertEquals(futureTabs, store.get(backendA, TabsStorageNamespace, OpenTabsStorageKey))
                assertEquals(futureSidebars, store.get(LocalStorageScope.Device, SidebarsStorageNamespace, SidebarsStorageKey))
                assertEquals(futurePreview, store.get(LocalStorageScope.Device, PreviewModeStorageNamespace, PreviewModeStorageKey))
                assertEquals(futureNewSession, store.get(backendA, NewSessionOverrideStorageNamespace, NewSessionOverrideStorageKey))
                ctrl.closeAndJoin()
            }
        }
    }

    test("BrowserLocalPersistenceBarrier waits only for drafts and tabs, never blocked by non-core preference writes") {
        withRealClockScope { scope ->
            RecordingClientLocalStore(inMemoryClientLocalStore(), defaultDurability = ClientLocalStoreDurability.Persistent).use { store ->
                val blockSidebarsWrite = CompletableDeferred<Unit>()
                val sidebarsWriteStarted = CompletableDeferred<Unit>()
                store.onPut = { targetScope, namespace, _, _ ->
                    if (targetScope == LocalStorageScope.Device && namespace == SidebarsStorageNamespace) {
                        sidebarsWriteStarted.complete(Unit)
                        blockSidebarsWrite.await()
                    }
                }

                val app = FakeApplicationViewModel(scope)
                val sidebars = FakeSidebarSettingsViewModel()
                val ctrl = BrowserLocalPersistenceController(
                    scope = scope,
                    viewModel = app,
                    store = store,
                    backendInstanceId = BackendIdA,
                    sidebarSettings = sidebars,
                    draftDebounceMs = 20L,
                    tabsDebounceMs = 20L,
                    preferenceDebounceMs = 10L,
                )
                val barrier = BrowserLocalPersistenceBarrier(store, ctrl)
                barrier.start()
                delay(40)

                // Persist core draft & tab first.
                app.newSession.composer.update("core draft")
                app.openAgentTab(AgentId(42))
                delay(60)

                // Trigger a stalled non-blocking sidebar preference write.
                sidebars.toggle(ToolWindowId.Sessions)
                sidebarsWriteStarted.await()

                // Reload barrier MUST succeed immediately without waiting on the blocked ui.sidebars write!
                val receipt = barrier.flushWithReceipt(forceVerify = true)
                assertTrue(receipt.confirmed, "Barrier must not block on non-core preference writes, got: ${receipt.reason}")

                blockSidebarsWrite.complete(Unit)
                barrier.closeAndAwait()
            }
        }
    }

    test("NewSession override codec round-trips Responses, Gemini, ACP, and preloadLocalSidebarSeed reads Device layout") {
        withRealClockScope { scope ->
            val samples = listOf(
                NewSessionLocalOverrides(
                    explicitLocation = AgentCwd("env-1", "/repo"),
                    providerOverride = AgentProviderSelection.Responses(
                        providerId = "openai-main",
                        model = OpenAiModelId("gpt-5.4"),
                        reasoningEffort = ReasoningEffort.High,
                        serviceTier = ServiceTier.Flex,
                    ),
                ),
                NewSessionLocalOverrides(
                    explicitLocation = null,
                    providerOverride = AgentProviderConfig.Gemini("gem-1", OpenAiModelId("gemini-2.5-pro")),
                ),
                NewSessionLocalOverrides(
                    explicitLocation = AgentCwd("env-2", "/work"),
                    providerOverride = AgentProviderConfig.Acp("acp-1", mapOf("mode" to "plan")),
                ),
            )
            for (sample in samples) {
                val encoded = encodeNewSessionOverridesSnapshot(sample)
                val decoded = assertIs<VersionedSnapshotDecodeResult.Valid<NewSessionLocalOverrides>>(
                    decodeNewSessionOverridesSnapshot(encoded),
                )
                assertEquals(sample, decoded.value)
            }

            // Preload sidebar seed from Device scope before workspace startup, plus coordinated pagehide flush.
            RecordingClientLocalStore(inMemoryClientLocalStore(), defaultDurability = ClientLocalStoreDurability.Persistent).use { store ->
                val expectedSeed = SidebarLocalSeed(
                    activeLeft = ToolWindowId.Files,
                    activeRight = ToolWindowId.Preview,
                    leftColumns = 33.0,
                    rightColumns = 44.5,
                )
                store.put(LocalStorageScope.Device, SidebarsStorageNamespace, SidebarsStorageKey, encodeSidebarsSnapshot(expectedSeed))
                assertEquals(expectedSeed, preloadLocalSidebarSeed(store))

                val app = FakeApplicationViewModel(scope)
                val ctrl = BrowserLocalPersistenceController(
                    scope = scope,
                    viewModel = app,
                    store = store,
                    backendInstanceId = BackendIdA,
                    draftDebounceMs = 60_000L,
                    tabsDebounceMs = 60_000L,
                    registerPageFlush = ::registerBrowserPageFlush,
                )
                ctrl.start()
                delay(40)

                // Draft sits in a 60s debounce; browser pagehide must flush it immediately.
                app.newSession.composer.update("urgent draft before pagehide")
                delay(20)
                window.dispatchEvent(Event("pagehide"))
                delay(50)
                val stored = store.get(LocalStorageScope.Backend(BackendIdA), DraftsStorageNamespace, NewSessionDraftKey)
                assertEquals("urgent draft before pagehide", decodeDraftEnvelope(assertNotNull(stored)).text)
                ctrl.closeAndJoin()
            }
        }
    }

    test("C3 persists four independent catalog fold keys under Backend(b), preloads first CatalogReadQuery.View with zero duplicate RPC, guards late restore, and resets transient filters") {
        withRealClockScope { scope ->
            RecordingClientLocalStore(inMemoryClientLocalStore(), defaultDurability = ClientLocalStoreDurability.Persistent).use { store ->
                val backendA = LocalStorageScope.Backend(BackendIdA)
                val reads1 = FakeBrowserSessionGroupReads()
                val actions1 = FakeBrowserSessionGroupActions(createAgentSummaryStore())
                val sessionsVm1 = createSessionGroupsViewModel(scope, reads1, actions1)
                val tasksVm1 = createTasksCatalogViewModel(scope, reads1, actions1)
                val schedulesChanges = MutableSharedFlow<Long>(replay = 1).apply { tryEmit(1L) }
                val schedulesPort = SchedulesCatalogPort(
                    changes = schedulesChanges,
                    list = { sampleBrowserSchedules() },
                    update = { _, _ -> },
                    delete = { _ -> },
                )
                val schedulesVm1 = createSchedulesCatalogViewModel(scope, schedulesPort, actions1)
                val subagentsVm1 = FakeSubagentsSidebarViewModel()

                val app1 = FakeApplicationViewModel(
                    scope = scope,
                    sessionCatalog = sessionsVm1,
                    tasksCatalog = tasksVm1,
                    schedulesCatalog = schedulesVm1,
                    subagentsSidebar = subagentsVm1,
                )
                val ctrl1 = BrowserLocalPersistenceController(
                    scope = scope,
                    viewModel = app1,
                    store = store,
                    backendInstanceId = BackendIdA,
                    draftDebounceMs = 20L,
                    tabsDebounceMs = 20L,
                    preferenceDebounceMs = 15L,
                )
                ctrl1.start()
                delay(40)

                val schedulesCollector = scope.launch { schedulesVm1.state.collect {} }
                schedulesVm1.state.first { !it.loading }

                // Toggle transient flags (must NEVER be persisted) alongside manual folds.
                val groupKeyB = SessionGroupKey("env-b", "/work/b")
                val taskKey = TaskEnvironmentKey(TaskSessionStatus.Running, "env-a")
                val subagentKey = TaskEnvironmentKey(TaskSessionStatus.Idle, "env-b")
                sessionsVm1.setShowArchived(true)
                sessionsVm1.setShowScheduled(true)
                sessionsVm1.showMore(SessionGroupKey("env-a", "/work/a"))
                sessionsVm1.toggleEnvironment("env-a", focus = null)
                sessionsVm1.toggleGroup(groupKeyB, focus = null)
                tasksVm1.setShowArchived(true)
                tasksVm1.setShowScheduled(true)
                tasksVm1.toggleEnvironment(taskKey)
                schedulesVm1.toggleSession(AgentId(10))
                subagentsVm1.setIncludeCompleted(false)
                subagentsVm1.toggleEnvironment(subagentKey)
                delay(80)

                // Verify four independent keys exist under Backend(A) / workspace.catalog-folds.
                val rawSessions = assertNotNull(store.get(backendA, CatalogFoldsStorageNamespace, SessionCatalogFoldsStorageKey))
                val rawTasks = assertNotNull(store.get(backendA, CatalogFoldsStorageNamespace, TasksCatalogFoldsStorageKey))
                val rawSchedules = assertNotNull(store.get(backendA, CatalogFoldsStorageNamespace, SchedulesCatalogFoldsStorageKey))
                val rawSubagents = assertNotNull(store.get(backendA, CatalogFoldsStorageNamespace, SubagentsCatalogFoldsStorageKey))
                assertFalse(rawSessions.contains("showArchived"))
                assertFalse(rawSessions.contains("showScheduled"))
                assertFalse(rawSessions.contains("pageLimits"))
                assertFalse(rawTasks.contains("showArchived"))
                assertFalse(rawTasks.contains("idleLimit"))
                assertFalse(rawSubagents.contains("includeCompleted"))

                // Mutating tasks must NEVER overwrite sessions, schedules, or subagents keys.
                val taskKey2 = TaskEnvironmentKey(TaskSessionStatus.Error, "env-b")
                tasksVm1.toggleEnvironment(taskKey2)
                delay(60)
                assertEquals(rawSessions, store.get(backendA, CatalogFoldsStorageNamespace, SessionCatalogFoldsStorageKey))
                assertEquals(rawSchedules, store.get(backendA, CatalogFoldsStorageNamespace, SchedulesCatalogFoldsStorageKey))
                assertEquals(rawSubagents, store.get(backendA, CatalogFoldsStorageNamespace, SubagentsCatalogFoldsStorageKey))

                schedulesCollector.cancel()
                ctrl1.closeAndJoin()
                sessionsVm1.close()
                tasksVm1.close()
                schedulesVm1.close()

                // Reload on Backend A via preloadLocalWorkspaceSeed -> first CatalogReadQuery.View sends 1 RPC!
                val seed = preloadLocalWorkspaceSeed(store, backendA)
                val reads2 = FakeBrowserSessionGroupReads()
                val actions2 = FakeBrowserSessionGroupActions(createAgentSummaryStore())
                val sessionsVm2 = createSessionGroupsViewModel(scope, reads2, actions2, initialFolds = seed.sessionCatalogFolds)
                val tasksVm2 = createTasksCatalogViewModel(scope, reads2, actions2, initialFolds = seed.tasksCatalogFolds)
                val schedulesVm2 = createSchedulesCatalogViewModel(scope, schedulesPort, actions2, initialFolds = seed.schedulesCatalogFolds)
                val subagentsVm2 = FakeSubagentsSidebarViewModel(initialFolds = seed.subagentsFolds)

                val observeJob = scope.launch {
                    sessionsVm2.observeGroups(MutableStateFlow<SessionGroupFocus?>(null)) { error("Unexpected: $it") }
                }
                sessionsVm2.state.first { it.groups != null }
                delay(50)

                assertEquals(1, reads2.viewQueries.size, "Preloaded folds must produce exactly 1 initial CatalogReadQuery.View RPC")
                assertEquals(
                    listOf(EnvExpansion("env-a", true)),
                    reads2.viewQueries.single().manualEnvironmentExpansion,
                )
                assertEquals(
                    listOf(Expansion(groupKeyB, true)),
                    reads2.viewQueries.single().manualExpansion,
                )
                // Transient switches always reset to default after reload.
                assertFalse(sessionsVm2.state.value.showArchived)
                assertFalse(sessionsVm2.state.value.showScheduled)
                assertTrue(sessionsVm2.state.value.pageLimits.isEmpty())
                assertFalse(tasksVm2.state.value.showArchived)
                assertFalse(tasksVm2.state.value.showScheduled)
                assertFalse(tasksVm2.state.value.isEnvironmentExpanded(taskKey))
                assertFalse(tasksVm2.state.value.isEnvironmentExpanded(taskKey2))
                assertEquals(setOf(subagentKey), subagentsVm2.collapsedEnvironments)
                assertTrue(subagentsVm2.includeCompletedValue)

                val schedulesLoaded2 = schedulesVm2.state.first { !it.loading }
                val scheduleSessions2 = schedulesLoaded2.groups.flatMap { it.directories }.flatMap { it.sessions }.associateBy { it.rootAgentId }
                assertFalse(assertNotNull(scheduleSessions2[AgentId(10)]).expanded)
                assertTrue(assertNotNull(scheduleSessions2[AgentId(20)]).expanded)

                // Verify late async restore with onlyIfUntouched does NOT clobber user's prior interaction.
                val readsLate = FakeBrowserSessionGroupReads()
                val sessionsLate = createSessionGroupsViewModel(scope, readsLate, actions2)
                sessionsLate.toggleEnvironment("env-a", focus = null) // user sets env-a = true first
                sessionsLate.toggleEnvironment("env-a", focus = null) // user flips env-a = false
                assertEquals(mapOf("env-a" to false), sessionsLate.state.value.manualEnvironmentExpansion)
                val appLate = FakeApplicationViewModel(scope = scope, sessionCatalog = sessionsLate)
                val ctrlLate = BrowserLocalPersistenceController(
                    scope = scope,
                    viewModel = appLate,
                    store = store,
                    backendInstanceId = BackendIdA,
                    preferenceDebounceMs = 500L,
                )
                ctrlLate.start()
                delay(60)
                // Stored value had env-a = true, but user already interacted -> stays false!
                assertEquals(mapOf("env-a" to false), sessionsLate.state.value.manualEnvironmentExpansion)

                ctrlLate.closeAndJoin()
                observeJob.cancel()
                sessionsLate.close()
                sessionsVm2.close()
                tasksVm2.close()
                schedulesVm2.close()
            }
        }
    }

    test("C3 persists recent confirmed directories (bounded 10 per env) and bounded env file folds (max 64) under Backend(b) without reopening preview or edit drafts") {
        withRealClockScope { scope ->
            RecordingClientLocalStore(inMemoryClientLocalStore(), defaultDurability = ClientLocalStoreDurability.Persistent).use { store ->
                val backendA = LocalStorageScope.Backend(BackendIdA)
                val recent1 = createRecentDirectoriesRegistry()
                val files1 = FakeEnvironmentFilesViewModel()
                val app1 = FakeApplicationViewModel(
                    scope = scope,
                    recentDirectories = recent1,
                    environmentFiles = files1,
                )
                val ctrl1 = BrowserLocalPersistenceController(
                    scope = scope,
                    viewModel = app1,
                    store = store,
                    backendInstanceId = BackendIdA,
                    preferenceDebounceMs = 15L,
                )
                ctrl1.start()
                delay(40)

                // Directory picker: uncommitted navigation & failed validation must NOT write to storage.
                val validPaths = (1..12).associate { idx -> "/req/$idx" to "/canon/p-$idx" }
                val picker = createDirectoryPickerViewModel(
                    initialDirectory = "/req/1",
                    dependencies = object : DirectoryPickerDependencies {
                        override val browser: DirectoryPickerBrowser = FakeBrowserDirectoryPickerBrowser(validPaths)
                    },
                    ownerScope = scope,
                    environmentId = "env-1",
                    recentDirectories = recent1,
                )
                picker.navigateTo("/missing/invalid")
                picker.confirm()
                picker.state.first { it.loadState is DirectoryPickerLoadState.Failed }
                delay(60)
                assertTrue(store.getNamespace(backendA, RecentDirsStorageNamespace).isEmpty())

                // Confirm 12 dirs on env-1 (bounded to 10) and 1 dir on env-2.
                for (idx in 1..12) {
                    picker.navigateTo("/req/$idx")
                    picker.confirm()
                    assertIs<DirectoryPickerEffect.DirectorySelected>(picker.effects.first())
                }
                recent1.recordConfirmed("env-2", "/remote/workspace")

                // Environment file tree: emit 70 expanded dirs for normalized ("env-1", "/repo/") -> bounded to 64.
                val rootNormalized = assertNotNull(normalizeEnvironmentFilesRootKey("env-1", "/repo/"))
                files1.emitTouched(
                    rootNormalized,
                    (1..70).map { "/repo/dir-$it" },
                )
                delay(80)

                val storedRecentEnv1 = assertNotNull(store.get(backendA, RecentDirsStorageNamespace, recentDirsStorageKey("env-1")))
                val decodedRecentEnv1 = assertIs<VersionedSnapshotDecodeResult.Valid<PersistedRecentDirsEntry>>(
                    decodeRecentDirsSnapshot(storedRecentEnv1),
                )
                assertEquals((12 downTo 3).map { "/canon/p-$it" }, decodedRecentEnv1.value.directories)

                val storedFileFolds = assertNotNull(store.get(backendA, EnvFileFoldsStorageNamespace, envFileFoldsStorageKey(rootNormalized)))
                val decodedFileFolds = assertIs<VersionedSnapshotDecodeResult.Valid<PersistedEnvFileFoldsEntry>>(
                    decodeEnvFileFoldsSnapshot(storedFileFolds),
                )
                assertEquals(MaxPersistedEnvironmentFileExpandedPaths, decodedFileFolds.value.expanded.size)
                assertEquals((1..64).map { "/repo/dir-$it" }, decodedFileFolds.value.expanded)

                picker.close()
                ctrl1.closeAndJoin()

                // Reload on Backend A restores recent dirs & bounded file folds, and never opens preview file.
                val recent2 = createRecentDirectoriesRegistry()
                val files2 = FakeEnvironmentFilesViewModel()
                val app2 = FakeApplicationViewModel(
                    scope = scope,
                    recentDirectories = recent2,
                    environmentFiles = files2,
                )
                val ctrl2 = BrowserLocalPersistenceController(
                    scope = scope,
                    viewModel = app2,
                    store = store,
                    backendInstanceId = BackendIdA,
                    preferenceDebounceMs = 15L,
                )
                ctrl2.start()
                delay(60)

                assertEquals((12 downTo 3).map { "/canon/p-$it" }, recent2.recentFor("env-1"))
                assertEquals(listOf("/remote/workspace"), recent2.recentFor("env-2"))
                assertEquals((1..64).map { "/repo/dir-$it" }, files2.restoredByRoot[rootNormalized])
                assertEquals(EnvironmentPreviewState.Empty, app2.fakePreview.state.value)
                assertEquals(0, app2.fakePreview.openFileCalls)

                // Collapsing all expanded dirs in root deletes the env-file-folds key cleanly.
                files2.emitTouched(rootNormalized, emptyList())
                delay(60)
                assertNull(store.get(backendA, EnvFileFoldsStorageNamespace, envFileFoldsStorageKey(rootNormalized)))

                ctrl2.closeAndJoin()
            }
        }
    }

    test("C3 namespaces clear on active sign-out and Settings clear, retain on passive 401, preserve v=99 untouched, fail closed without backendId, and never block reload barrier") {
        withRealClockScope { scope ->
            // Part 1: Active sign-out, passive 401, and invalid backendId fail-closed.
            RecordingClientLocalStore(inMemoryClientLocalStore(), defaultDurability = ClientLocalStoreDurability.Persistent).use { store ->
                val backendA = LocalStorageScope.Backend(BackendIdA)
                val recent = createRecentDirectoriesRegistry()
                val files = FakeEnvironmentFilesViewModel()
                val subagents = FakeSubagentsSidebarViewModel()
                val sidebars = FakeSidebarSettingsViewModel()
                val app = FakeApplicationViewModel(
                    scope = scope,
                    subagentsSidebar = subagents,
                    recentDirectories = recent,
                    environmentFiles = files,
                )
                val ctrl = BrowserLocalPersistenceController(
                    scope = scope,
                    viewModel = app,
                    store = store,
                    backendInstanceId = BackendIdA,
                    sidebarSettings = sidebars,
                    preferenceDebounceMs = 15L,
                )
                val barrier = BrowserLocalPersistenceBarrier(store, ctrl, backendA)
                barrier.start()
                delay(40)

                subagents.toggleEnvironment(TaskEnvironmentKey(TaskSessionStatus.Running, "env-1"))
                recent.recordConfirmed("env-1", "/repo/main")
                val rootKey = EnvironmentFilesRootKey("env-1", "/repo/main")
                files.emitTouched(rootKey, listOf("/repo/main/src"))
                sidebars.toggle(ToolWindowId.Files)
                delay(80)

                assertFalse(store.getNamespace(backendA, CatalogFoldsStorageNamespace).isEmpty())
                assertFalse(store.getNamespace(backendA, RecentDirsStorageNamespace).isEmpty())
                assertFalse(store.getNamespace(backendA, EnvFileFoldsStorageNamespace).isEmpty())

                // Active sign-out clears ALL Backend(b) namespaces (including all three C3 namespaces) while keeping Device UI prefs.
                barrier.stopControllerAndClearBackendData()
                assertTrue(store.getNamespace(backendA, CatalogFoldsStorageNamespace).isEmpty())
                assertTrue(store.getNamespace(backendA, RecentDirsStorageNamespace).isEmpty())
                assertTrue(store.getNamespace(backendA, EnvFileFoldsStorageNamespace).isEmpty())
                assertNotNull(store.get(LocalStorageScope.Device, SidebarsStorageNamespace, SidebarsStorageKey))
                barrier.closeAndAwait()
            }

            // Missing/invalid backendInstanceId fails closed without writing C3 namespaces to Device.
            RecordingClientLocalStore(inMemoryClientLocalStore(), defaultDurability = ClientLocalStoreDurability.Persistent).use { store ->
                val rootKey = EnvironmentFilesRootKey("env-1", "/repo/main")
                val recentInvalid = createRecentDirectoriesRegistry()
                val filesInvalid = FakeEnvironmentFilesViewModel()
                val subagentsInvalid = FakeSubagentsSidebarViewModel()
                val appInvalid = FakeApplicationViewModel(
                    scope = scope,
                    subagentsSidebar = subagentsInvalid,
                    recentDirectories = recentInvalid,
                    environmentFiles = filesInvalid,
                )
                val ctrlInvalid = BrowserLocalPersistenceController(
                    scope = scope,
                    viewModel = appInvalid,
                    store = store,
                    backendInstanceId = "bad/backend",
                    preferenceDebounceMs = 15L,
                )
                ctrlInvalid.start()
                delay(40)
                subagentsInvalid.toggleEnvironment(TaskEnvironmentKey(TaskSessionStatus.Idle, "env-1"))
                recentInvalid.recordConfirmed("env-1", "/must-not-write")
                filesInvalid.emitTouched(rootKey, listOf("/repo/main/src"))
                delay(60)
                assertTrue(store.getNamespace(LocalStorageScope.Device, CatalogFoldsStorageNamespace).isEmpty())
                assertTrue(store.getNamespace(LocalStorageScope.Device, RecentDirsStorageNamespace).isEmpty())
                assertTrue(store.getNamespace(LocalStorageScope.Device, EnvFileFoldsStorageNamespace).isEmpty())
                ctrlInvalid.closeAndJoin()
            }

            // Part 2: v = 99 snapshots in all C3 namespaces stay untouched, and stalled C3 writes NEVER block reload barrier.
            RecordingClientLocalStore(inMemoryClientLocalStore(), defaultDurability = ClientLocalStoreDurability.Persistent).use { store ->
                val backendA = LocalStorageScope.Backend(BackendIdA)
                val rootKey = EnvironmentFilesRootKey("env-1", "/repo")
                val futureSessions = """{"v":99,"environments":[],"groups":[],"future":true}"""
                val futureTasks = """{"v":99,"environments":[]}"""
                val futureSchedules = """{"v":99,"collapsedSessions":[1]}"""
                val futureSubagents = """{"v":99,"collapsedEnvironments":[]}"""
                val futureRecent = """{"v":99,"environmentId":"env-1","directories":["/future"]}"""
                val futureFileFolds = """{"v":99,"environmentId":"env-1","rootDirectory":"/repo","expanded":["/repo/a"]}"""

                assertIs<VersionedSnapshotDecodeResult.UnsupportedVersion>(decodeSessionCatalogFoldsSnapshot(futureSessions))
                assertIs<VersionedSnapshotDecodeResult.UnsupportedVersion>(decodeTasksCatalogFoldsSnapshot(futureTasks))
                assertIs<VersionedSnapshotDecodeResult.UnsupportedVersion>(decodeSchedulesCatalogFoldsSnapshot(futureSchedules))
                assertIs<VersionedSnapshotDecodeResult.UnsupportedVersion>(decodeSubagentsFoldsSnapshot(futureSubagents))
                assertIs<VersionedSnapshotDecodeResult.UnsupportedVersion>(decodeRecentDirsSnapshot(futureRecent))
                assertIs<VersionedSnapshotDecodeResult.UnsupportedVersion>(decodeEnvFileFoldsSnapshot(futureFileFolds))
                assertIs<VersionedSnapshotDecodeResult.Corrupted>(decodeSessionCatalogFoldsSnapshot("{bad"))
                assertIs<VersionedSnapshotDecodeResult.Corrupted>(decodeEnvFileFoldsSnapshot("""{"v":1,"environmentId":"env-1","rootDirectory":"/repo","expanded":["/outside"]}"""))

                store.put(backendA, CatalogFoldsStorageNamespace, SessionCatalogFoldsStorageKey, futureSessions)
                store.put(backendA, CatalogFoldsStorageNamespace, TasksCatalogFoldsStorageKey, futureTasks)
                store.put(backendA, CatalogFoldsStorageNamespace, SchedulesCatalogFoldsStorageKey, futureSchedules)
                store.put(backendA, CatalogFoldsStorageNamespace, SubagentsCatalogFoldsStorageKey, futureSubagents)
                store.put(backendA, RecentDirsStorageNamespace, recentDirsStorageKey("env-1"), futureRecent)
                store.put(backendA, EnvFileFoldsStorageNamespace, envFileFoldsStorageKey(rootKey), futureFileFolds)

                val preloaded = preloadLocalWorkspaceSeed(store, backendA)
                assertNull(preloaded.sessionCatalogFolds)
                assertNull(preloaded.tasksCatalogFolds)
                assertNull(preloaded.schedulesCatalogFolds)
                assertNull(preloaded.subagentsFolds)
                assertNull(preloaded.recentDirectories)
                assertNull(preloaded.environmentFileFolds)

                val recent = createRecentDirectoriesRegistry()
                val files = FakeEnvironmentFilesViewModel()
                val subagents = FakeSubagentsSidebarViewModel()
                val app = FakeApplicationViewModel(
                    scope = scope,
                    subagentsSidebar = subagents,
                    recentDirectories = recent,
                    environmentFiles = files,
                )
                val ctrl = BrowserLocalPersistenceController(
                    scope = scope,
                    viewModel = app,
                    store = store,
                    backendInstanceId = BackendIdA,
                    draftDebounceMs = 20L,
                    tabsDebounceMs = 20L,
                    preferenceDebounceMs = 10L,
                )
                val barrier = BrowserLocalPersistenceBarrier(store, ctrl, backendA)
                barrier.start()
                delay(60)

                assertTrue(barrier.flushWithReceipt(forceVerify = true).confirmed)
                assertEquals(futureSessions, store.get(backendA, CatalogFoldsStorageNamespace, SessionCatalogFoldsStorageKey))
                assertEquals(futureTasks, store.get(backendA, CatalogFoldsStorageNamespace, TasksCatalogFoldsStorageKey))
                assertEquals(futureSchedules, store.get(backendA, CatalogFoldsStorageNamespace, SchedulesCatalogFoldsStorageKey))
                assertEquals(futureSubagents, store.get(backendA, CatalogFoldsStorageNamespace, SubagentsCatalogFoldsStorageKey))
                assertEquals(futureRecent, store.get(backendA, RecentDirsStorageNamespace, recentDirsStorageKey("env-1")))
                assertEquals(futureFileFolds, store.get(backendA, EnvFileFoldsStorageNamespace, envFileFoldsStorageKey(rootKey)))

                // Stall a C3 write (workspace.recent-dirs on env-2) and confirm reload barrier is completely unblocked!
                val blockC3Write = CompletableDeferred<Unit>()
                val c3WriteStarted = CompletableDeferred<Unit>()
                store.onPut = { targetScope, namespace, _, _ ->
                    if (targetScope == backendA && namespace == RecentDirsStorageNamespace) {
                        c3WriteStarted.complete(Unit)
                        blockC3Write.await()
                    }
                }
                app.newSession.composer.update("core draft")
                app.openAgentTab(AgentId(77))
                delay(80)

                try {
                    recent.recordConfirmed("env-2", "/blocked/write")
                    c3WriteStarted.await()

                    val receipt = barrier.flushWithReceipt(forceVerify = true)
                    assertTrue(receipt.confirmed, "Reload barrier must never block on C3 writes, got: ${receipt.reason}")
                } finally {
                    blockC3Write.complete(Unit)
                }
                barrier.closeAndAwait()
            }
        }
    }
}

private suspend fun withRealClockScope(block: suspend (CoroutineScope) -> Unit) {
    withContext(Dispatchers.Default) {
        val job = SupervisorJob()
        val scope = CoroutineScope(coroutineContext + job)
        try {
            block(scope)
        } finally {
            scope.cancel()
            job.join()
        }
    }
}

private class RecordingClientLocalStore(
    private val delegate: ClientLocalStore,
    private val defaultDurability: ClientLocalStoreDurability = ClientLocalStoreDurability.Persistent,
) : ClientLocalStore {
    var onPut: (suspend (LocalStorageScope, String, String, String) -> Unit)? = null

    override suspend fun get(scope: LocalStorageScope, namespace: String, key: String): String? =
        delegate.get(scope, namespace, key)

    override suspend fun getNamespace(scope: LocalStorageScope, namespace: String): Map<String, String> =
        delegate.getNamespace(scope, namespace)

    override suspend fun put(scope: LocalStorageScope, namespace: String, key: String, value: String) {
        putWithDurability(scope, namespace, key, value)
    }

    override suspend fun putWithDurability(
        scope: LocalStorageScope,
        namespace: String,
        key: String,
        value: String,
    ): ClientLocalStoreDurability {
        onPut?.invoke(scope, namespace, key, value)
        delegate.putWithDurability(scope, namespace, key, value)
        return defaultDurability
    }

    override suspend fun delete(scope: LocalStorageScope, namespace: String, key: String) {
        deleteWithDurability(scope, namespace, key)
    }

    override suspend fun deleteWithDurability(
        scope: LocalStorageScope,
        namespace: String,
        key: String,
    ): ClientLocalStoreDurability {
        delegate.deleteWithDurability(scope, namespace, key)
        return defaultDurability
    }

    override suspend fun probeDurability(
        scope: LocalStorageScope,
        namespace: String,
        key: String,
    ): ClientLocalStoreDurability {
        delegate.probeDurability(scope, namespace, key)
        return defaultDurability
    }

    override fun close() = delegate.close()
}

private class FakeSidebarSettingsViewModel : SidebarSettingsViewModel {
    private val mutableState = MutableStateFlow(SidebarSettings())
    override val state: StateFlow<SidebarSettings> = mutableState.asStateFlow()
    private val mutableWidths = MutableStateFlow(SidebarWidthRequests(0.0, 0.0))
    override val requestedWidths: StateFlow<SidebarWidthRequests> = mutableWidths.asStateFlow()
    private val mutableLocalPersistence = MutableStateFlow<SidebarLocalSeed?>(null)
    override val localPersistenceState: StateFlow<SidebarLocalSeed?> = mutableLocalPersistence.asStateFlow()

    private var leftInit = false
    private var rightInit = false
    private var hasPersistedLeft = false
    private var hasPersistedRight = false
    private var selectionsTouched = false
    private var widthsTouched = false

    private fun publish() {
        mutableLocalPersistence.value = SidebarLocalSeed(
            activeLeft = mutableState.value.activeLeft,
            activeRight = mutableState.value.activeRight,
            leftColumns = mutableWidths.value.left.takeIf { hasPersistedLeft },
            rightColumns = mutableWidths.value.right.takeIf { hasPersistedRight },
        )
    }

    override fun resizeRequestedWidth(side: ToolWindowSide, columns: Double) {
        widthsTouched = true
        val clamped = columns.coerceAtLeast(MinimumSidebarWidthColumns.toDouble())
        when (side) {
            ToolWindowSide.Left -> {
                leftInit = true
                hasPersistedLeft = true
                mutableWidths.update { it.copy(left = clamped) }
                mutableState.update { it.copy(leftWidth = clamped.roundToInt().coerceAtLeast(MinimumSidebarWidthColumns)) }
            }
            ToolWindowSide.Right -> {
                rightInit = true
                hasPersistedRight = true
                mutableWidths.update { it.copy(right = clamped) }
                mutableState.update { it.copy(rightWidth = clamped.roundToInt().coerceAtLeast(MinimumSidebarWidthColumns)) }
            }
        }
        publish()
    }

    override fun initializeViewport(columns: Int) {
        if (leftInit && rightInit) return
        val quarter = (columns / 4).toDouble()
        val left = if (leftInit) mutableWidths.value.left else quarter
        val right = if (rightInit) mutableWidths.value.right else quarter
        leftInit = true
        rightInit = true
        mutableWidths.value = SidebarWidthRequests(left, right)
        mutableState.update {
            it.copy(
                leftWidth = left.roundToInt().coerceAtLeast(MinimumSidebarWidthColumns),
                rightWidth = right.roundToInt().coerceAtLeast(MinimumSidebarWidthColumns),
            )
        }
    }

    override fun restoreLocalState(seed: SidebarLocalSeed, onlyIfUntouched: Boolean) {
        if (!onlyIfUntouched || !selectionsTouched) {
            mutableState.update { it.copy(activeLeft = seed.activeLeft, activeRight = seed.activeRight) }
        }
        if (!onlyIfUntouched || !widthsTouched) {
            val minW = MinimumSidebarWidthColumns.toDouble()
            seed.leftColumns?.coerceAtLeast(minW)?.let { left ->
                leftInit = true
                hasPersistedLeft = true
                mutableWidths.update { it.copy(left = left) }
                mutableState.update { it.copy(leftWidth = left.roundToInt().coerceAtLeast(MinimumSidebarWidthColumns)) }
            }
            seed.rightColumns?.coerceAtLeast(minW)?.let { right ->
                rightInit = true
                hasPersistedRight = true
                mutableWidths.update { it.copy(right = right) }
                mutableState.update { it.copy(rightWidth = right.roundToInt().coerceAtLeast(MinimumSidebarWidthColumns)) }
            }
        }
    }

    override suspend fun toggle(id: ToolWindowId) {
        selectionsTouched = true
        mutableState.update { current ->
            when (id.side) {
                ToolWindowSide.Left -> current.copy(activeLeft = id.toggle(current.activeLeft))
                ToolWindowSide.Right -> current.copy(activeRight = id.toggle(current.activeRight))
            }
        }
        publish()
    }

    override suspend fun collapse(side: ToolWindowSide) {
        selectionsTouched = true
        mutableState.update { current ->
            when (side) {
                ToolWindowSide.Left -> current.copy(activeLeft = null)
                ToolWindowSide.Right -> current.copy(activeRight = null)
            }
        }
        publish()
    }

    override suspend fun resizeLeft(columns: Int) = resizeRequestedWidth(ToolWindowSide.Left, columns.toDouble())
    override suspend fun resizeRight(columns: Int) = resizeRequestedWidth(ToolWindowSide.Right, columns.toDouble())
}

private class FakeEnvironmentPreviewViewModel : EnvironmentPreviewViewModel {
    override val state: StateFlow<EnvironmentPreviewState> = MutableStateFlow(EnvironmentPreviewState.Empty)
    override val activationRequests: StateFlow<Long> = MutableStateFlow(0L)
    override val pendingReplacement: StateFlow<Boolean> = MutableStateFlow(false)
    private val mutableDefaultMode = MutableStateFlow(DocumentPreviewMode.Render)
    override val defaultDocumentMode: StateFlow<DocumentPreviewMode> = mutableDefaultMode.asStateFlow()
    private val mutablePersistence = MutableStateFlow<DocumentPreviewMode?>(null)
    override val localDocumentModePersistence: StateFlow<DocumentPreviewMode?> = mutablePersistence.asStateFlow()
    private var touched = false

    override fun restoreDefaultDocumentMode(mode: DocumentPreviewMode, onlyIfUntouched: Boolean) {
        if (onlyIfUntouched && touched) return
        mutableDefaultMode.value = mode
    }

    override fun setMode(mode: DocumentPreviewMode) {
        touched = true
        mutableDefaultMode.value = mode
        mutablePersistence.value = mode
    }

    var openFileCalls: Int = 0
        private set

    override fun openFile(environmentId: String, environmentName: String?, rootDirectory: String, path: String) {
        openFileCalls++
    }
    override suspend fun readInlineImage(target: EnvironmentFileTarget, ifVersion: String?): EnvironmentInlineImage? = null
    override fun openReview(
        sourceAgentId: AgentId,
        sourceTitle: String,
        environmentName: String?,
        turnLabel: String,
        patches: List<EnvironmentReviewPatch>,
    ) = Unit
    override fun selectReviewPatch(index: Int) = Unit
    override fun toggleExpanded() = Unit
    override fun openHtmlLocally() = Unit
    override fun retryFile() = Unit
    override fun beginEdit() = Unit
    override fun updateDraft(identity: FileIdentity, text: String) = Unit
    override fun saveText(identity: FileIdentity, text: String) = Unit
    override fun exitEdit() = Unit
    override fun resolveReplacement(discard: Boolean) = Unit
    override fun reconcileSave() = Unit
    override fun reloadDiskVersion() = Unit
}

private class FakeNewSessionViewModel(
    override val composer: ComposerViewModel,
) : NewSessionViewModel {
    private val mutableLocalOverrides = MutableStateFlow<NewSessionLocalOverrides?>(null)
    override val localOverrides: StateFlow<NewSessionLocalOverrides?> = mutableLocalOverrides.asStateFlow()
    var restoredOverrides: NewSessionLocalOverrides? = null
        private set

    fun emitOverrides(overrides: NewSessionLocalOverrides) {
        mutableLocalOverrides.value = overrides
    }

    override fun restoreLocalOverrides(overrides: NewSessionLocalOverrides, onlyIfUntouched: Boolean) {
        if (onlyIfUntouched && mutableLocalOverrides.value != null) return
        restoredOverrides = overrides
    }

    override val models: StateFlow<List<ModelInfo>> = MutableStateFlow(emptyList())
    override val settings: StateFlow<NewSessionDraftSettings> = MutableStateFlow(
        NewSessionDraftSettings(cwd = null, providerSelection = DraftProviderSelection.Unselected),
    )
    override val runtimeConfiguration: RuntimeConfigurationViewModel get() = error("Unused in test")
    override val submissionBlock: StateFlow<String?> = MutableStateFlow(null)
    override suspend fun updateModel(model: OpenAiModelId) = Unit
    override suspend fun updateWorkingDirectory(workingDirectory: String) = Unit
    override suspend fun updateReasoningEffort(reasoningEffort: ReasoningEffort) = Unit
    override suspend fun updateServiceTier(serviceTier: ServiceTier) = Unit
    override suspend fun updateModelConfiguration(
        model: OpenAiModelId,
        reasoningEffort: ReasoningEffort,
        serviceTier: ServiceTier,
    ) = Unit
    override suspend fun submit(expectedRevision: Long): AgentTabViewModel? = null
    override fun close() = composer.close()
}

private class FakeApplicationViewModel(
    private val scope: CoroutineScope,
    override val sessionCatalog: SessionGroupsViewModel? = null,
    override val tasksCatalog: TasksCatalogViewModel? = null,
    override val schedulesCatalog: SchedulesCatalogViewModel? = null,
    override val subagentsSidebar: SubagentsSidebarViewModel? = null,
    override val recentDirectories: RecentDirectoriesRegistry? = null,
    override val environmentFiles: EnvironmentFilesViewModel? = null,
) : ApplicationViewModel {
    private val mutableNavigation = MutableStateFlow(
        ApplicationNavigationState(emptyList(), ApplicationTabSelection.NewSession),
    )
    val fakeNewSession: FakeNewSessionViewModel = FakeNewSessionViewModel(
        createComposerDraft(ComposerOwnerId("new-session"), scope),
    )
    val fakePreview: FakeEnvironmentPreviewViewModel = FakeEnvironmentPreviewViewModel()
    override val toastHost: FrontendToastHost = FrontendToastHost(scope)
    override val environmentPreview: EnvironmentPreviewViewModel = fakePreview
    override val summaries: StateFlow<Map<AgentId, AgentSummary>> = MutableStateFlow(emptyMap())
    override val navigation: StateFlow<ApplicationNavigationState> = mutableNavigation.asStateFlow()
    override val newSession: NewSessionViewModel = fakeNewSession
    override val popup: StateFlow<ApplicationPopupState> = MutableStateFlow(ApplicationPopupState.Closed)

    fun openAgentTab(agentId: AgentId): FakeAgentTabViewModel {
        val existing = mutableNavigation.value.tabs.indexOfFirst { it.agentId == agentId }
        if (existing >= 0) {
            mutableNavigation.update { it.copy(selection = ApplicationTabSelection.SelectedTab(existing)) }
            return mutableNavigation.value.tabs[existing] as FakeAgentTabViewModel
        }
        val tab = FakeAgentTabViewModel(agentId, createAgent(agentId))
        mutableNavigation.update {
            it.copy(tabs = it.tabs + tab, selection = ApplicationTabSelection.SelectedTab(it.tabs.size))
        }
        return tab
    }

    private fun createAgent(agentId: AgentId): AgentViewModel {
        val deps = object : ComposerDependencies {
            override val submit = ComposerSubmitPort { _, request -> TurnControlAccepted(request.commandId) }
            override val failures = ComposerFailureReporter { _, _ -> }
        }
        return FakeAgentViewModel(createComposerViewModel(ComposerOwnerId("agent:${agentId.value}"), deps, scope))
    }

    override fun subscribeSummaries(observer: (Map<AgentId, AgentSummary>) -> Unit): AutoCloseable = AutoCloseable {}
    override suspend fun openSession(rootAgentId: AgentId): AgentTabViewModel = openAgentTab(rootAgentId)

    override suspend fun restoreTabs(
        expected: ApplicationNavigationState,
        agentIds: List<AgentId>,
        selected: AgentId?,
    ) {
        if (navigation.value !== expected) return
        val tabs = agentIds.map { id -> FakeAgentTabViewModel(id, if (id == selected) createAgent(id) else null) }
        val selectedIndex = selected?.let { sel -> tabs.indexOfFirst { it.agentId == sel } }?.takeIf { it >= 0 }
        mutableNavigation.value = ApplicationNavigationState(
            tabs = tabs,
            selection = selectedIndex?.let { ApplicationTabSelection.SelectedTab(it) } ?: ApplicationTabSelection.NewSession,
        )
    }

    override suspend fun enterChild(source: AgentPageActionTarget, childAgentId: AgentId, origin: ChildNavigationOrigin) = Unit
    override suspend fun returnToParent(source: AgentPageActionTarget, anchor: AgentParentAnchor?) = Unit
    override suspend fun selectTab(target: AgentTabViewModel): Boolean = false
    override suspend fun openNewSession(environmentId: String?, cwd: String?) {
        mutableNavigation.update { it.copy(selection = ApplicationTabSelection.NewSession) }
    }
    override suspend fun closeTab(target: AgentTabViewModel): Boolean = false
    override suspend fun archiveSession(target: AgentTabViewModel, closeTab: Boolean): Boolean = false
    override suspend fun unarchiveSession(target: AgentTabViewModel): Boolean = false
    override suspend fun resumeAgent(target: AgentTabViewModel): Boolean = false
    override suspend fun submitNewSession(expectedRevision: Long): AgentTabViewModel? = null
    override suspend fun openSettings(target: SettingsPopupTarget, initialPage: SettingsPage): ApplicationPopupState.Settings? = null
    override suspend fun openWorkingDirectory(target: WorkingDirectoryTarget): ApplicationPopupState.WorkingDirectory? = null
    override suspend fun openRename(rootAgentId: AgentId, ownerTab: AgentTabViewModel?): ApplicationPopupState.RenameSession = error("Unused")
    override fun canDeleteOpenRoot(rootAgentId: AgentId): Boolean = false
    override suspend fun openDelete(rootAgentId: AgentId, ownerTab: AgentTabViewModel?): ApplicationPopupState.DeleteSession? = null
    override suspend fun openLogin(returnTo: ApplicationPopupState.Settings, target: OpenAiOAuthTarget): ApplicationPopupState.Login = error("Unused")
    override fun dismissPopup(expected: ApplicationPopupState.Open): Boolean = false
    override suspend fun shutdown() = close()
    override fun close() {
        fakeNewSession.close()
        mutableNavigation.value.tabs.forEach { it.close() }
    }
}

private class FakeAgentTabViewModel(
    override val agentId: AgentId,
    initialAgent: AgentViewModel?,
) : AgentTabViewModel {
    private val mutableAgent = MutableStateFlow(initialAgent)
    override val agent: StateFlow<AgentViewModel?> = mutableAgent.asStateFlow()
    override val lifecycle: StateFlow<PersistedSessionLifecycleState> = MutableStateFlow(PersistedSessionLifecycleState.Open)
    override var activated: Boolean = initialAgent != null
        private set

    override fun activate() {
        activated = true
    }

    override fun close() {
        mutableAgent.value?.close()
    }

    override suspend fun shutdown() = close()
}

private object FakeAgentSettings : AgentSettingsViewModel {
    override val models: StateFlow<List<ModelInfo>> = MutableStateFlow(emptyList())
    override val settings: StateFlow<KodexAgentSettings> get() = error("Unused in test")
    override suspend fun updateModel(model: OpenAiModelId) = Unit
    override suspend fun updateWorkingDirectory(workingDirectory: String) = Unit
    override suspend fun updateReasoningEffort(reasoningEffort: ReasoningEffort) = Unit
    override suspend fun updateServiceTier(serviceTier: ServiceTier) = Unit
    override suspend fun updateModelConfiguration(
        model: OpenAiModelId,
        reasoningEffort: ReasoningEffort,
        serviceTier: ServiceTier,
    ) = Unit
}

private class FakeAgentViewModel(
    override val composer: ComposerViewModel,
) : AgentViewModel, AgentSettingsViewModel by FakeAgentSettings {
    override val history: AgentHistoryViewModel get() = error("Unused in test")
    override val historyIndex: HistoryIndexViewModel get() = error("Unused in test")
    override val runtimeConfiguration: RuntimeConfigurationViewModel get() = error("Unused in test")
    override val requestUserInput: RequestUserInputViewModel get() = error("Unused in test")
    override val terminals: AgentTerminalRegistry get() = error("Unused in test")
    override val state: StateFlow<AgentStateSnapshot> get() = error("Unused in test")
    override val turnState: StateFlow<TurnState> get() = error("Unused in test")
    override val head: StateFlow<TimelineHead> get() = error("Unused in test")
    override val tokenCount: StateFlow<Long?> = MutableStateFlow(null)
    override val pendingSteer: StateFlow<List<AgentCommit.Steerable>> = MutableStateFlow(emptyList())
    override val historyAction: StateFlow<AgentHistoryActionState> = MutableStateFlow(AgentHistoryActionState.None)
    override val lifecycle: StateFlow<AgentLifecycleState> = MutableStateFlow(AgentLifecycleState.Open)
    override fun resume() = Unit
    override fun cancel() = Unit
    override fun forceCompact(resume: Boolean) = Unit
    override fun requestHistoryRevert(untilExclusive: Long, expectedGeneration: Long): Long = 0L
    override suspend fun forkHistory(untilExclusive: Long, expectedGeneration: Long): AgentId = error("Unused in test")
    override suspend fun revertHistory(untilExclusive: Long, expectedGeneration: Long, resume: Boolean) = Unit
    override fun dismissHistoryRevert(requestId: Long) = Unit
    override fun confirmHistoryRevert(requestId: Long, resume: Boolean) = Unit
    override fun close() = composer.close()
}

private class FakeSubagentsSidebarViewModel(
    initialFolds: SubagentsSidebarManualFolds? = null,
) : SubagentsSidebarViewModel {
    override val state: StateFlow<SubagentsSidebarState> = MutableStateFlow(SubagentsSidebarState.Closed)
    override val environments: Flow<List<EnvironmentDescriptor>> = emptyFlow()
    private val mutableIncludeCompleted = MutableStateFlow(true)
    override val includeCompleted: Flow<Boolean> = mutableIncludeCompleted
    val includeCompletedValue: Boolean get() = mutableIncludeCompleted.value
    var collapsedEnvironments: Set<TaskEnvironmentKey> = initialFolds?.collapsedEnvironments.orEmpty()
        private set
    private var touched = false
    private val mutablePersistence = MutableStateFlow<SubagentsSidebarManualFolds?>(null)
    override val localFoldsPersistence: StateFlow<SubagentsSidebarManualFolds?> = mutablePersistence.asStateFlow()

    override fun setVisible(visible: Boolean) = Unit
    override fun retry() = Unit
    override fun setIncludeCompleted(enabled: Boolean) {
        mutableIncludeCompleted.value = enabled
    }
    override fun showMoreIdle() = Unit
    override fun showLessIdle() = Unit
    override fun toggleEnvironment(key: TaskEnvironmentKey) {
        touched = true
        collapsedEnvironments = if (key in collapsedEnvironments) collapsedEnvironments - key else collapsedEnvironments + key
        mutablePersistence.value = SubagentsSidebarManualFolds(collapsedEnvironments)
    }
    override fun restoreManualFolds(folds: SubagentsSidebarManualFolds, onlyIfUntouched: Boolean) {
        if (onlyIfUntouched && touched) return
        collapsedEnvironments = folds.collapsedEnvironments
    }
    override suspend fun activate(from: SubagentsSidebarState.Ready, target: AgentId): Boolean = false
    override suspend fun resume(from: SubagentsSidebarState.Ready, target: AgentId) = Unit
}

private class FakeEnvironmentFilesViewModel : EnvironmentFilesViewModel {
    override val state: StateFlow<EnvironmentFilesState> = MutableStateFlow(EnvironmentFilesState())
    private val touchedRoots = linkedSetOf<EnvironmentFilesRootKey>()
    private val persisted = linkedMapOf<EnvironmentFilesRootKey, List<String>>()
    val restoredByRoot: MutableMap<EnvironmentFilesRootKey, List<String>> = linkedMapOf()
    private val mutablePersistence = MutableStateFlow<Map<EnvironmentFilesRootKey, List<String>>?>(null)
    override val localExpandedPersistence: StateFlow<Map<EnvironmentFilesRootKey, List<String>>?> =
        mutablePersistence.asStateFlow()

    fun emitTouched(root: EnvironmentFilesRootKey, expanded: List<String>) {
        touchedRoots += root
        persisted[root] = expanded
        mutablePersistence.value = touchedRoots.associateWith { persisted[it].orEmpty() }
    }

    override fun toggleDirectory(path: String) = Unit
    override fun refreshDirectory(path: String) = Unit
    override fun restoreExpandedDirectories(
        byRoot: Map<EnvironmentFilesRootKey, List<String>>,
        onlyIfUntouched: Boolean,
    ) {
        for ((root, paths) in byRoot) {
            if (onlyIfUntouched && root in touchedRoots) continue
            restoredByRoot[root] = paths
        }
    }
}

private class FakeBrowserSessionGroupReads : SessionGroupReads {
    private val nonces = MutableSharedFlow<Long>(replay = 1).apply { tryEmit(1L) }
    val viewQueries = mutableListOf<CatalogReadQuery.View>()
    private val entries: List<UnifiedSessionEntry> = listOf(
        UnifiedSessionEntry(
            rootAgentId = AgentId(1),
            name = "A",
            cwd = "/work/a",
            environmentId = "env-a",
            lifecycle = SessionLifecycle.Active,
            running = false,
            hasPendingAsk = false,
            awaitingEvent = false,
            hasError = false,
            environmentOnline = true,
            createdAt = Instant.parse("2026-12-20T10:00:00Z"),
            updatedAt = Instant.parse("2026-12-20T10:00:00Z"),
        ),
        UnifiedSessionEntry(
            rootAgentId = AgentId(2),
            name = "B",
            cwd = "/work/b",
            environmentId = "env-b",
            lifecycle = SessionLifecycle.Active,
            running = false,
            hasPendingAsk = false,
            awaitingEvent = false,
            hasError = false,
            environmentOnline = true,
            createdAt = Instant.parse("2026-12-20T09:00:00Z"),
            updatedAt = Instant.parse("2026-12-20T09:00:00Z"),
        ),
    )
    override val environments: StateFlow<List<EnvironmentDescriptor>> =
        MutableStateFlow<List<EnvironmentDescriptor>>(emptyList()).asStateFlow()
    override fun unifiedSessionCatalogNonce(): SharedFlow<Long> = nonces.asSharedFlow()

    override suspend fun readCatalog(query: CatalogReadQuery): CatalogReadResult {
        if (query is CatalogReadQuery.View) viewQueries += query
        return when (query) {
            is CatalogReadQuery.View -> {
                val groups = entries.groupBy { Key(it.environmentId, it.cwd) }.map { (key, rows) ->
                    UnifiedSessionGroupSummary(
                        environmentId = key.environmentId,
                        cwd = key.cwd,
                        partitions = mapOf(
                            SessionLifecycleKind.Active to UnifiedSessionGroupPartition(
                                hasRunning = false,
                                hasError = false,
                                latestUpdatedAt = rows.mapNotNull { it.updatedAt }.maxOrNull(),
                            ),
                        ),
                    )
                }
                val limits = query.expandedLimits(groups)
                val pages = limits.map { (key, limit) ->
                    Page(
                        key,
                        UnifiedSessionGroupPage(
                            key.environmentId,
                            entries.filter { it.environmentId == key.environmentId && it.cwd == key.cwd }.take(limit),
                            hiddenCount = 0,
                        ),
                    )
                }
                CatalogReadResult.View(groups, pages)
            }
            CatalogReadQuery.GroupsOnly -> CatalogReadResult.GroupsOnly(emptyList())
            is CatalogReadQuery.GroupPage -> CatalogReadResult.GroupPage(
                UnifiedSessionGroupPage(query.query.environmentId, emptyList(), hiddenCount = 0),
            )
        }
    }

    override suspend fun listTaskSessions(query: UnifiedTasksQuery): UnifiedTasksSnapshot =
        UnifiedTasksSnapshot(entries = entries, hiddenIdleCount = 0)
}

private class FakeBrowserSessionGroupActions(
    override val store: AgentSummaryStore,
) : SessionGroupActions {
    override suspend fun setArchived(rootAgentId: AgentId, archived: Boolean) = Unit
    override suspend fun requestNewSession(environmentId: String?, cwd: String?) = Unit
    override suspend fun open(rootAgentId: AgentId) = Unit
    override suspend fun rename(rootAgentId: AgentId) = Unit
    override suspend fun requestDelete(rootAgentId: AgentId) = Unit
}

private class FakeBrowserDirectoryPickerBrowser(
    private val validCanonical: Map<String, String>,
) : DirectoryPickerBrowser {
    override suspend fun validate(directory: String): DirectoryValidationResult {
        val canonical = validCanonical[directory]
            ?: return DirectoryValidationResult.Failure(DirectoryQueryFailure.NotDirectory)
        return DirectoryValidationResult.Directory(canonical)
    }

    override suspend fun load(directory: String): EnvironmentEntriesResult {
        val canonical = validCanonical[directory]
            ?: return DirectoryValidationResult.Failure(DirectoryQueryFailure.NotDirectory)
        return EnvironmentDirectoryPage(canonical, null, emptyList(), truncated = false, totalCount = 0)
    }
}

private fun sampleBrowserSchedules(): List<ManagedScheduleEntry> {
    val now = Instant.parse("2026-12-20T12:00:00Z")
    return listOf(
        ManagedScheduleEntry(
            record = ScheduleRecord(
                scheduleId = 1L,
                agentId = AgentId(10),
                triggerAt = now,
                description = "Check A",
                message = "Run A",
                createdAt = now,
            ),
            rootAgentId = AgentId(10),
            sessionName = "Session 10",
            cwd = "/repo/a",
            environmentId = "env-1",
            environmentOnline = true,
            createdAt = now,
            updatedAt = now,
        ),
        ManagedScheduleEntry(
            record = ScheduleRecord(
                scheduleId = 2L,
                agentId = AgentId(20),
                triggerAt = now,
                description = "Check B",
                message = "Run B",
                createdAt = now,
            ),
            rootAgentId = AgentId(20),
            sessionName = "Session 20",
            cwd = "/repo/b",
            environmentId = "env-1",
            environmentOnline = true,
            createdAt = now,
            updatedAt = now,
        ),
    )
}
