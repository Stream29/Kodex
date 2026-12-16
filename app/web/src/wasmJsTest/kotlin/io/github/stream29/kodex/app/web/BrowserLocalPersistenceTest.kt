package io.github.stream29.kodex.app.web

import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCommit
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCompletionOutcome
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.KodexAgentSettings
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
import io.github.stream29.kodex.app.agent.contract.ComposerSubmissionState
import io.github.stream29.kodex.app.agent.contract.ComposerSubmitPort
import io.github.stream29.kodex.app.agent.contract.ComposerViewModel
import io.github.stream29.kodex.app.agent.contract.ExecutionSettingsEditor
import io.github.stream29.kodex.app.agent.contract.HistoryIndexViewModel
import io.github.stream29.kodex.app.agent.contract.RequestUserInputViewModel
import io.github.stream29.kodex.app.application.contract.AgentPageActionTarget
import io.github.stream29.kodex.app.application.contract.ApplicationNavigationState
import io.github.stream29.kodex.app.application.contract.ApplicationPopupState
import io.github.stream29.kodex.app.application.contract.ApplicationTab
import io.github.stream29.kodex.app.application.contract.ApplicationTabSelection
import io.github.stream29.kodex.app.application.contract.ApplicationViewModel
import io.github.stream29.kodex.app.history.contract.AgentHistoryViewModel
import io.github.stream29.kodex.app.runtimeconfiguration.RuntimeConfigurationViewModel
import io.github.stream29.kodex.app.session.contract.AgentParentAnchor
import io.github.stream29.kodex.app.session.contract.AgentTabRole
import io.github.stream29.kodex.app.session.contract.AgentTabViewModel
import io.github.stream29.kodex.app.session.contract.NewSessionDraftSettings
import io.github.stream29.kodex.app.session.contract.NewSessionViewModel
import io.github.stream29.kodex.app.session.contract.PersistedSessionLifecycleState
import io.github.stream29.kodex.app.settings.contract.SettingsPage
import io.github.stream29.kodex.cli.agent.createComposerDraft
import io.github.stream29.kodex.cli.agent.createComposerViewModel
import io.github.stream29.kodex.openai.ModelInfo
import io.github.stream29.kodex.openai.OpenAiModelId
import io.github.stream29.kodex.openai.ReasoningEffort
import io.github.stream29.kodex.openai.RequestUserInputMode
import io.github.stream29.kodex.openai.ServiceTier
import io.github.stream29.kodex.rpc.models.AgentStateSnapshot
import io.github.stream29.kodex.rpc.models.OpenAiOAuthTarget
import io.github.stream29.kodex.rpc.models.TurnControlAccepted
import io.github.stream29.kodex.utils.localstorage.ClientLocalStore
import io.github.stream29.kodex.utils.localstorage.ClientLocalStoreDurability
import io.github.stream29.kodex.utils.localstorage.LocalStorageIOException
import io.github.stream29.kodex.utils.localstorage.LocalStorageScope
import io.github.stream29.kodex.utils.localstorage.inMemoryClientLocalStore
import kotlinx.browser.window
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import org.w3c.dom.events.Event
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

private val deviceScope = LocalStorageScope.Device

internal val browserLocalPersistenceTest by testSuite {
    test("NewSession and multiple Agent drafts debounce to storage, restore on remount, and decode legacy plain text") {
        withPersistenceTestScope { scope ->
            inMemoryClientLocalStore().use { store ->
                var clock = 1_000L
                val firstApp = FakeApplicationViewModel(scope)
                val firstController = BrowserLocalPersistenceController(
                    scope = scope,
                    viewModel = firstApp,
                    store = store,
                    nowMs = { clock },
                )
                firstController.start()
                delay(20)

                val tab1 = firstApp.openAgent(AgentId(1)) as StubAgentTabViewModel
                val tab2 = firstApp.openAgent(AgentId(2), initialAgent = false) as StubAgentTabViewModel
                delay(20)

                // Late-bound AgentViewModel should attach once tab.agent emits a non-null instance.
                val agent2 = firstApp.attachAgent(tab2)
                delay(20)

                val agent1 = assertNotNull(tab1.agent.value)
                firstApp.newSession.composer.update("draft for new session")
                agent1.composer.update("draft for agent 1")
                agent2.composer.update("draft for agent 2")

                // Must not flush before the 400ms debounce window elapses.
                delay(200)
                assertNull(store.get(deviceScope, DraftsStorageNamespace, NewSessionDraftKey))
                assertNull(store.get(deviceScope, DraftsStorageNamespace, agentDraftStorageKey(AgentId(1))))
                assertNull(store.get(deviceScope, DraftsStorageNamespace, agentDraftStorageKey(AgentId(2))))

                clock = 1_500L
                delay(250)

                val rawNewSession = assertNotNull(store.get(deviceScope, DraftsStorageNamespace, NewSessionDraftKey))
                val newSessionJson = Json.parseToJsonElement(rawNewSession).jsonObject
                assertEquals(1_500L, newSessionJson.getValue("t").jsonPrimitive.long)
                assertEquals("draft for new session", newSessionJson.getValue("text").jsonPrimitive.content)
                assertEquals(
                    "draft for agent 1",
                    decodeDraftEnvelope(
                        assertNotNull(store.get(deviceScope, DraftsStorageNamespace, agentDraftStorageKey(AgentId(1)))),
                    ).text,
                )
                assertEquals(
                    "draft for agent 2",
                    decodeDraftEnvelope(
                        assertNotNull(store.get(deviceScope, DraftsStorageNamespace, agentDraftStorageKey(AgentId(2)))),
                    ).text,
                )

                firstController.close()
                firstApp.close()

                // Seed legacy plain-text drafts (including non-envelope brace text) to verify backward compatibility.
                store.put(deviceScope, DraftsStorageNamespace, agentDraftStorageKey(AgentId(3)), "legacy plain draft")
                store.put(deviceScope, DraftsStorageNamespace, agentDraftStorageKey(AgentId(4)), "{not-json legacy")

                val remountedApp = FakeApplicationViewModel(scope)
                val remountedController = BrowserLocalPersistenceController(
                    scope = scope,
                    viewModel = remountedApp,
                    store = store,
                    nowMs = { 2_000L },
                )
                remountedController.start()
                delay(40)

                assertEquals("draft for new session", remountedApp.newSession.composer.state.value.text)
                assertEquals(listOf(AgentId(1), AgentId(2)), remountedApp.navigation.value.builtInTabs.map { it.agentId })
                val firstTab = remountedApp.navigation.value.builtInTabs[0]
                assertNull(firstTab.agent.value)
                val restoredAgent2 = assertNotNull(remountedApp.navigation.value.builtInTabs[1].agent.value)
                assertEquals("draft for agent 2", restoredAgent2.composer.state.value.text)
                assertTrue(remountedApp.selectTab(firstTab))
                delay(20)
                assertEquals("draft for agent 1", assertNotNull(firstTab.agent.value).composer.state.value.text)

                val legacyTab3 = remountedApp.openAgent(AgentId(3))
                val legacyTab4 = remountedApp.openAgent(AgentId(4))
                delay(20)
                assertEquals("legacy plain draft", assertNotNull(legacyTab3.agent.value).composer.state.value.text)
                assertEquals("{not-json legacy", assertNotNull(legacyTab4.agent.value).composer.state.value.text)

                remountedController.close()
                remountedApp.close()
            }
        }
    }

    test("async draft restore never overwrites user input entered before storage read completes") {
        withPersistenceTestScope { scope ->
            inMemoryClientLocalStore().use { backing ->
                backing.put(deviceScope, DraftsStorageNamespace, NewSessionDraftKey, encodeDraftEnvelope("stale new session", 10L))
                backing.put(deviceScope, DraftsStorageNamespace, agentDraftStorageKey(AgentId(7)), encodeDraftEnvelope("stale agent 7", 10L))
                backing.put(deviceScope, DraftsStorageNamespace, agentDraftStorageKey(AgentId(8)), encodeDraftEnvelope("stale agent 8", 10L))

                val getEntered = mutableMapOf<String, CompletableDeferred<Unit>>()
                val getGates = mapOf(
                    NewSessionDraftKey to CompletableDeferred<Unit>(),
                    agentDraftStorageKey(AgentId(7)) to CompletableDeferred<Unit>(),
                    agentDraftStorageKey(AgentId(8)) to CompletableDeferred<Unit>(),
                )
                getGates.keys.forEach { key -> getEntered[key] = CompletableDeferred() }

                val store = InterceptingClientLocalStore(backing).apply {
                    onGet = { _, namespace, key ->
                        if (namespace == DraftsStorageNamespace && key in getGates) {
                            getEntered.getValue(key).complete(Unit)
                            getGates.getValue(key).await()
                        }
                    }
                }

                val app = FakeApplicationViewModel(scope)
                val tab7 = app.openAgent(AgentId(7))
                val tab8 = app.openAgent(AgentId(8))
                val agent7 = assertNotNull(tab7.agent.value)
                val agent8 = assertNotNull(tab8.agent.value)

                val controller = BrowserLocalPersistenceController(
                    scope = scope,
                    viewModel = app,
                    store = store,
                    nowMs = { 500L },
                )
                controller.start()

                getEntered.values.forEach { it.await() }

                // Initial empty composers must not delete persisted drafts while restore is still pending.
                delay(500)
                assertNotNull(backing.get(deviceScope, DraftsStorageNamespace, NewSessionDraftKey))
                assertNotNull(backing.get(deviceScope, DraftsStorageNamespace, agentDraftStorageKey(AgentId(7))))
                assertNotNull(backing.get(deviceScope, DraftsStorageNamespace, agentDraftStorageKey(AgentId(8))))

                // User edits before async restore completes.
                app.newSession.composer.update("user typed first")
                agent7.composer.update("agent 7 typed first")
                val rev8 = agent8.composer.update("temporary")
                assertTrue(agent8.composer.clear(rev8))

                getGates.values.forEach { it.complete(Unit) }
                delay(50)

                assertEquals("user typed first", app.newSession.composer.state.value.text)
                assertEquals("agent 7 typed first", agent7.composer.state.value.text)
                assertEquals("", agent8.composer.state.value.text)

                // Agent 8 was explicitly cleared before restore completed, so the stale draft must be deleted.
                assertNull(backing.get(deviceScope, DraftsStorageNamespace, agentDraftStorageKey(AgentId(8))))

                // New user drafts must persist after debounce.
                delay(450)
                assertEquals(
                    "user typed first",
                    decodeDraftEnvelope(assertNotNull(backing.get(deviceScope, DraftsStorageNamespace, NewSessionDraftKey))).text,
                )
                assertEquals(
                    "agent 7 typed first",
                    decodeDraftEnvelope(assertNotNull(backing.get(deviceScope, DraftsStorageNamespace, agentDraftStorageKey(AgentId(7))))).text,
                )

                controller.close()
                app.close()
            }
        }
    }

    test("successful submit and explicit clear immediately delete stored drafts while failed submit keeps draft") {
        withPersistenceTestScope { scope ->
            inMemoryClientLocalStore().use { store ->
                var failSubmit = true
                val app = FakeApplicationViewModel(
                    scope = scope,
                    submitPort = ComposerSubmitPort { _, request ->
                        if (failSubmit) throw IllegalStateException("Simulated submit rejection")
                        TurnControlAccepted(request.commandId)
                    },
                )
                val controller = BrowserLocalPersistenceController(
                    scope = scope,
                    viewModel = app,
                    store = store,
                    nowMs = { 1_000L },
                )
                controller.start()
                delay(20)

                val tab5 = app.openAgent(AgentId(5))
                val agent5 = assertNotNull(tab5.agent.value)
                delay(20)

                val newSessionRev = app.newSession.composer.update("new session draft")
                val agentRev = agent5.composer.update("agent 5 message")
                delay(450)

                assertNotNull(store.get(deviceScope, DraftsStorageNamespace, NewSessionDraftKey))
                assertNotNull(store.get(deviceScope, DraftsStorageNamespace, agentDraftStorageKey(AgentId(5))))

                // Failed submit retains draft text and must keep stored draft.
                agent5.composer.submit(agentRev)
                delay(20)
                assertIs<ComposerSubmissionState.Failed>(agent5.composer.state.value.submission)
                assertEquals("agent 5 message", agent5.composer.state.value.text)
                assertNotNull(store.get(deviceScope, DraftsStorageNamespace, agentDraftStorageKey(AgentId(5))))

                // Successful submit clears text and immediately deletes stored draft without waiting for debounce.
                failSubmit = false
                val retryRev = agent5.composer.state.value.revision
                agent5.composer.submit(retryRev)
                delay(20)
                assertEquals("", agent5.composer.state.value.text)
                assertNull(store.get(deviceScope, DraftsStorageNamespace, agentDraftStorageKey(AgentId(5))))

                // Explicit clear immediately deletes NewSession draft.
                assertTrue(app.newSession.composer.clear(newSessionRev))
                delay(20)
                assertEquals("", app.newSession.composer.state.value.text)
                assertNull(store.get(deviceScope, DraftsStorageNamespace, NewSessionDraftKey))

                // Whitespace-only edit after saving also immediately deletes the stored draft.
                agent5.composer.update("transient draft")
                delay(450)
                assertNotNull(store.get(deviceScope, DraftsStorageNamespace, agentDraftStorageKey(AgentId(5))))
                agent5.composer.update("   \n\t ")
                delay(20)
                assertNull(store.get(deviceScope, DraftsStorageNamespace, agentDraftStorageKey(AgentId(5))))

                controller.close()
                app.close()

                // Remount must not refill submitted or cleared drafts.
                val reloadedApp = FakeApplicationViewModel(scope)
                val reloadedController = BrowserLocalPersistenceController(scope, reloadedApp, store)
                reloadedController.start()
                delay(40)
                assertEquals("", reloadedApp.newSession.composer.state.value.text)
                val reloadedTab5 = reloadedApp.navigation.value.builtInTabs.firstOrNull { it.agentId == AgentId(5) }
                    ?: reloadedApp.openAgent(AgentId(5))
                delay(20)
                assertEquals("", assertNotNull(reloadedTab5.agent.value).composer.state.value.text)

                reloadedController.close()
                reloadedApp.close()
            }
        }
    }

    test("oversized draft exceeding 64 KiB UTF-8 is skipped safely without crashing") {
        withPersistenceTestScope { scope ->
            inMemoryClientLocalStore().use { store ->
                val warnings = mutableListOf<String>()
                val app = FakeApplicationViewModel(scope)
                val controller = BrowserLocalPersistenceController(
                    scope = scope,
                    viewModel = app,
                    store = store,
                    nowMs = { 1_000L },
                    logWarning = warnings::add,
                )
                controller.start()
                delay(20)

                // 33,000 two-byte UTF-8 characters = 66,000 UTF-8 bytes (> 65,536 bytes).
                app.newSession.composer.update("é".repeat(33_000))
                delay(450)
                assertNull(store.get(deviceScope, DraftsStorageNamespace, NewSessionDraftKey))
                assertTrue(warnings.any { "exceeds 65536 bytes" in it })

                // ASCII text whose envelope exceeds 65,536 bytes.
                val previousWarnings = warnings.size
                app.newSession.composer.update("a".repeat(65_600))
                delay(450)
                assertNull(store.get(deviceScope, DraftsStorageNamespace, NewSessionDraftKey))
                assertTrue(warnings.size > previousWarnings)

                // Subsequent normal draft still persists cleanly.
                app.newSession.composer.update("normal sized draft")
                delay(450)
                assertEquals(
                    "normal sized draft",
                    decodeDraftEnvelope(assertNotNull(store.get(deviceScope, DraftsStorageNamespace, NewSessionDraftKey))).text,
                )

                controller.close()
                app.close()
            }
        }
    }

    test("exceeding 256 draft keys evicts missing-timestamp and oldest timestamped entries before retrying") {
        withPersistenceTestScope { scope ->
            inMemoryClientLocalStore().use { store ->
                // Fill all 256 keys: 1 legacy entry without timestamp + 255 timestamped entries.
                store.put(deviceScope, DraftsStorageNamespace, "agent:legacy", "legacy without timestamp")
                for (id in 1001..1255) {
                    store.put(
                        deviceScope,
                        DraftsStorageNamespace,
                        agentDraftStorageKey(AgentId(id)),
                        encodeDraftEnvelope("draft-$id", id.toLong()),
                    )
                }
                assertEquals(256, store.getNamespace(deviceScope, DraftsStorageNamespace).size)

                val app = FakeApplicationViewModel(scope)
                val controller = BrowserLocalPersistenceController(
                    scope = scope,
                    viewModel = app,
                    store = store,
                    nowMs = { 5_000L },
                )
                controller.start()
                delay(20)

                // First new write must evict the missing-timestamp entry first.
                app.newSession.composer.update("new session after 256")
                delay(450)

                val afterFirst = store.getNamespace(deviceScope, DraftsStorageNamespace)
                assertEquals(256, afterFirst.size)
                assertNull(afterFirst["agent:legacy"])
                assertEquals("new session after 256", decodeDraftEnvelope(assertNotNull(afterFirst[NewSessionDraftKey])).text)
                assertNotNull(afterFirst[agentDraftStorageKey(AgentId(1001))])

                // Second new write must evict the oldest timestamped entry (agent:1001).
                val tab999 = app.openAgent(AgentId(999))
                delay(20)
                assertNotNull(tab999.agent.value).composer.update("agent 999 draft")
                delay(450)

                val afterSecond = store.getNamespace(deviceScope, DraftsStorageNamespace)
                assertEquals(256, afterSecond.size)
                assertNull(afterSecond[agentDraftStorageKey(AgentId(1001))])
                assertNotNull(afterSecond[agentDraftStorageKey(AgentId(1002))])
                assertEquals(
                    "agent 999 draft",
                    decodeDraftEnvelope(assertNotNull(afterSecond[agentDraftStorageKey(AgentId(999))])).text,
                )

                controller.close()
                app.close()
            }
        }
    }

    test("exceeding 512 KiB namespace budget evicts enough oldest drafts to persist the new draft") {
        withPersistenceTestScope { scope ->
            inMemoryClientLocalStore().use { store ->
                // Seed 10 entries of ~52,000 bytes each (~520,000 bytes total, just under 524,288 bytes).
                val chunk = "x".repeat(51_970)
                for (id in 1..10) {
                    store.put(
                        deviceScope,
                        DraftsStorageNamespace,
                        agentDraftStorageKey(AgentId(id)),
                        encodeDraftEnvelope(chunk, id * 100L),
                    )
                }

                val app = FakeApplicationViewModel(scope)
                val controller = BrowserLocalPersistenceController(
                    scope = scope,
                    viewModel = app,
                    store = store,
                    nowMs = { 9_000L },
                )
                controller.start()
                delay(20)

                // A ~60,000-byte draft fits under 64 KiB individually, but requires evicting the 2 oldest entries.
                val largeDraft = "y".repeat(60_000)
                app.newSession.composer.update(largeDraft)
                delay(450)

                val remaining = store.getNamespace(deviceScope, DraftsStorageNamespace)
                assertEquals(largeDraft, decodeDraftEnvelope(assertNotNull(remaining[NewSessionDraftKey])).text)
                assertNull(remaining[agentDraftStorageKey(AgentId(1))])
                assertNull(remaining[agentDraftStorageKey(AgentId(2))])
                for (id in 3..10) {
                    assertNotNull(remaining[agentDraftStorageKey(AgentId(id))], "Expected newer draft agent:$id to survive")
                }

                controller.close()
                app.close()
            }
        }
    }

    test("pagehide and visibility flush persist pending drafts and tabs immediately and unregister listeners on close") {
        withPersistenceTestScope { scope ->
            inMemoryClientLocalStore().use { backing ->
                val store = InterceptingClientLocalStore(backing)
                var triggerFlush: (() -> Unit)? = null
                var listenerRemoved = false

                val app = FakeApplicationViewModel(scope)
                val controller = BrowserLocalPersistenceController(
                    scope = scope,
                    viewModel = app,
                    store = store,
                    nowMs = { 2_000L },
                    registerPageFlush = { callback ->
                        triggerFlush = callback
                        AutoCloseable { listenerRemoved = true }
                    },
                )
                controller.start()
                delay(20)

                app.openAgent(AgentId(12))
                app.newSession.composer.update("unsaved before hide")
                delay(50)

                // Neither draft (400ms) nor tabs (250ms) debounce has elapsed yet.
                assertNull(backing.get(deviceScope, DraftsStorageNamespace, NewSessionDraftKey))
                assertNull(backing.get(deviceScope, TabsStorageNamespace, OpenTabsStorageKey))

                // Simulate visibilitychange + pagehide firing back-to-back.
                val flush = assertNotNull(triggerFlush)
                flush()
                flush()
                delay(20)

                assertEquals(
                    "unsaved before hide",
                    decodeDraftEnvelope(assertNotNull(backing.get(deviceScope, DraftsStorageNamespace, NewSessionDraftKey))).text,
                )
                assertEquals(
                    """{"v":1,"tabs":[12],"selected":12}""",
                    backing.get(deviceScope, TabsStorageNamespace, OpenTabsStorageKey),
                )
                assertEquals(1, store.draftPutCount)
                assertEquals(1, store.tabsPutCount)

                // Closing unregisters listeners without deleting persisted state.
                assertFalse(listenerRemoved)
                controller.close()
                assertTrue(listenerRemoved)
                assertNotNull(backing.get(deviceScope, DraftsStorageNamespace, NewSessionDraftKey))
                assertNotNull(backing.get(deviceScope, TabsStorageNamespace, OpenTabsStorageKey))
                app.close()
            }

            // Also verify real browser DOM pagehide listener registration and disposal.
            inMemoryClientLocalStore().use { domStore ->
                val domApp = FakeApplicationViewModel(scope)
                val domController = BrowserLocalPersistenceController(
                    scope = scope,
                    viewModel = domApp,
                    store = domStore,
                    nowMs = { 3_000L },
                    registerPageFlush = ::registerBrowserPageFlush,
                )
                domController.start()
                delay(20)

                domApp.newSession.composer.update("flushed by browser pagehide")
                delay(50)
                assertNull(domStore.get(deviceScope, DraftsStorageNamespace, NewSessionDraftKey))

                window.dispatchEvent(Event("pagehide"))
                delay(20)
                assertEquals(
                    "flushed by browser pagehide",
                    decodeDraftEnvelope(assertNotNull(domStore.get(deviceScope, DraftsStorageNamespace, NewSessionDraftKey))).text,
                )

                domController.close()
                domApp.newSession.composer.update("after close should not flush")
                window.dispatchEvent(Event("pagehide"))
                delay(50)
                assertEquals(
                    "flushed by browser pagehide",
                    decodeDraftEnvelope(assertNotNull(domStore.get(deviceScope, DraftsStorageNamespace, NewSessionDraftKey))).text,
                )
                domApp.close()
            }
        }
    }

    test("LocalStorageIOException degrades silently across all read, write, delete, and tab operations") {
        withPersistenceTestScope { scope ->
            inMemoryClientLocalStore().use { backing ->
                val warnings = mutableListOf<String>()
                val failingStore = InterceptingClientLocalStore(backing).apply {
                    onGet = { _, _, _ -> throw LocalStorageIOException("OPFS read failed") }
                    onGetNamespace = { _, _ -> throw LocalStorageIOException("OPFS list failed") }
                    onPut = { _, _, _, _ -> throw LocalStorageIOException("OPFS write failed") }
                    onDelete = { _, _, _ -> throw LocalStorageIOException("OPFS delete failed") }
                }

                val app = FakeApplicationViewModel(scope)
                val controller = BrowserLocalPersistenceController(
                    scope = scope,
                    viewModel = app,
                    store = failingStore,
                    logWarning = warnings::add,
                )
                controller.start()
                delay(20)

                val tab = app.openAgent(AgentId(1))
                val agent = assertNotNull(tab.agent.value)
                val rev = agent.composer.update("still works offline")
                app.newSession.composer.update("new session still works")
                delay(450)

                controller.flushPending()
                agent.composer.submit(rev)
                app.newSession.composer.clear(app.newSession.composer.state.value.revision)
                app.closeTab(tab)
                delay(300)

                assertEquals("", agent.composer.state.value.text)
                assertEquals("", app.newSession.composer.state.value.text)
                assertTrue(app.navigation.value.tabs.isEmpty())
                assertTrue(warnings.isNotEmpty())

                controller.close()
                app.close()
            }
        }
    }

    test("cold-start tab restore preserves order and selection without letting initial empty navigation overwrite stored snapshot") {
        withPersistenceTestScope { scope ->
            inMemoryClientLocalStore().use { backing ->
                val initialPayload = """{"v":1,"tabs":[10,20,30],"selected":20}"""
                backing.put(deviceScope, TabsStorageNamespace, OpenTabsStorageKey, initialPayload)

                val tabsGetEntered = CompletableDeferred<Unit>()
                val tabsGetGate = CompletableDeferred<Unit>()
                val store = InterceptingClientLocalStore(backing).apply {
                    onGet = { _, namespace, key ->
                        if (namespace == TabsStorageNamespace && key == OpenTabsStorageKey) {
                            tabsGetEntered.complete(Unit)
                            tabsGetGate.await()
                        }
                    }
                }

                val app = FakeApplicationViewModel(scope)
                val controller = BrowserLocalPersistenceController(scope, app, store)
                controller.start()

                tabsGetEntered.await()
                // Wait well past tabs debounce and trigger flush while restore is still suspended.
                delay(500)
                controller.flushPending()
                delay(50)

                assertEquals(0, store.tabsPutCount)
                assertEquals(initialPayload, backing.get(deviceScope, TabsStorageNamespace, OpenTabsStorageKey))

                tabsGetGate.complete(Unit)
                delay(50)

                assertEquals(1, app.restoreCalls)
                assertEquals(listOf(AgentId(10), AgentId(20), AgentId(30)), app.navigation.value.builtInTabs.map { it.agentId })
                assertEquals(AgentId(20), app.navigation.value.selectedTab?.agentId)
                assertEquals(listOf(AgentId(20)), app.navigation.value.builtInTabs.filter { it.agent.value != null }.map { it.agentId })

                // Restoring the exact saved snapshot must not trigger a redundant write-back.
                delay(350)
                assertEquals(0, store.tabsPutCount)

                controller.close()
                app.close()
            }

            // If user navigates before cold-start read finishes, restore must not override user navigation.
            inMemoryClientLocalStore().use { backing ->
                backing.put(deviceScope, TabsStorageNamespace, OpenTabsStorageKey, """{"v":1,"tabs":[10,20],"selected":10}""")
                val tabsGetEntered = CompletableDeferred<Unit>()
                val tabsGetGate = CompletableDeferred<Unit>()
                val store = InterceptingClientLocalStore(backing).apply {
                    onGet = { _, namespace, key ->
                        if (namespace == TabsStorageNamespace && key == OpenTabsStorageKey) {
                            tabsGetEntered.complete(Unit)
                            tabsGetGate.await()
                        }
                    }
                }

                val app = FakeApplicationViewModel(scope)
                val controller = BrowserLocalPersistenceController(scope, app, store)
                controller.start()

                tabsGetEntered.await()
                app.openAgent(AgentId(99))
                tabsGetGate.complete(Unit)
                delay(350)

                assertEquals(listOf(AgentId(99)), app.navigation.value.builtInTabs.map { it.agentId })
                assertEquals(AgentId(99), app.navigation.value.selectedTab?.agentId)
                assertEquals(
                    """{"v":1,"tabs":[99],"selected":99}""",
                    backing.get(deviceScope, TabsStorageNamespace, OpenTabsStorageKey),
                )

                controller.close()
                app.close()
            }

            // Persisted tabs with selected == null restore open tabs and return selection to NewSession.
            inMemoryClientLocalStore().use { store ->
                store.put(deviceScope, TabsStorageNamespace, OpenTabsStorageKey, """{"v":1,"tabs":[10,20],"selected":null}""")
                val app = FakeApplicationViewModel(scope)
                val controller = BrowserLocalPersistenceController(scope, app, store)
                controller.start()
                delay(50)

                assertEquals(listOf(AgentId(10), AgentId(20)), app.navigation.value.builtInTabs.map { it.agentId })
                assertEquals(ApplicationTabSelection.NewSession, app.navigation.value.selection)
                assertTrue(app.navigation.value.builtInTabs.all { it.agent.value == null })

                controller.close()
                app.close()
            }
        }
    }

    test("cold-start persistence tracks dormant tabs, subsequent removals and corrupted tab JSON") {
        withPersistenceTestScope { scope ->
            inMemoryClientLocalStore().use { backing ->
                val ids = (1..32).map { AgentId(it) }
                val selected = AgentId(20)
                val key = agentDraftStorageKey(ids.first())
                backing.put(deviceScope, TabsStorageNamespace, OpenTabsStorageKey, encodeTabsSnapshot(PersistedTabsSnapshot(ids, selected)))
                backing.put(deviceScope, DraftsStorageNamespace, key, "unopened draft")
                val draftReads = mutableListOf<String>()
                val store = InterceptingClientLocalStore(backing).apply {
                    durabilityProvider = { ClientLocalStoreDurability.Persistent }
                    onGet = { _, namespace, draftKey -> if (namespace == DraftsStorageNamespace) draftReads += draftKey }
                }
                val app = FakeApplicationViewModel(scope)
                val controller = BrowserLocalPersistenceController(scope, app, store)
                controller.start()
                delay(50)

                val tabs = app.navigation.value.builtInTabs
                assertEquals(ids, tabs.map { it.agentId })
                assertEquals(listOf(selected), tabs.filter { it.agent.value != null }.map { it.agentId })
                assertEquals(setOf(NewSessionDraftKey, agentDraftStorageKey(selected)), draftReads.toSet())
                assertTrue(controller.flushPendingWithReceipt(forceVerify = true).confirmed)

                assertTrue(app.closeTab(tabs.first()))
                delay(300)
                assertNull(tabs.first().agent.value)
                assertEquals("unopened draft", backing.get(deviceScope, DraftsStorageNamespace, key))
                assertEquals(
                    encodeTabsSnapshot(PersistedTabsSnapshot(ids.drop(1), selected)),
                    store.get(deviceScope, TabsStorageNamespace, OpenTabsStorageKey),
                )

                controller.close()
                app.close()
            }

            for (corrupted in listOf("{not-json", """{"v":99,"tabs":[1]}""", """{"v":1,"tabs":[-1]}""", """{"v":1,"tabs":["1"]}""")) {
                inMemoryClientLocalStore().use { store ->
                    store.put(deviceScope, TabsStorageNamespace, OpenTabsStorageKey, corrupted)
                    val warnings = mutableListOf<String>()
                    val app = FakeApplicationViewModel(scope)
                    val controller = BrowserLocalPersistenceController(
                        scope = scope,
                        viewModel = app,
                        store = store,
                        logWarning = warnings::add,
                    )
                    controller.start()
                    delay(50)

                    assertTrue(app.navigation.value.tabs.isEmpty(), "Expected empty tabs for corrupted payload: $corrupted")
                    assertTrue(warnings.isNotEmpty(), "Expected diagnostic warning for corrupted payload: $corrupted")
                    assertEquals(
                        """{"v":1,"tabs":[],"selected":null}""",
                        store.get(deviceScope, TabsStorageNamespace, OpenTabsStorageKey),
                    )

                    controller.close()
                    app.close()
                }
            }
        }
    }

    test("tab open, select, close, and 32-tab bounding debounce to storage and round-trip across reload") {
        withPersistenceTestScope { scope ->
            inMemoryClientLocalStore().use { store ->
                val app1 = FakeApplicationViewModel(scope)
                val controller1 = BrowserLocalPersistenceController(scope, app1, store)
                controller1.start()
                delay(20)

                val tab1 = app1.openAgent(AgentId(1))
                val tab2 = app1.openAgent(AgentId(2))
                app1.openAgent(AgentId(3))
                assertTrue(app1.selectTab(tab1))
                assertTrue(app1.closeTab(tab2))

                // Not written before 250ms debounce.
                delay(100)
                assertNull(store.get(deviceScope, TabsStorageNamespace, OpenTabsStorageKey))

                delay(200)
                assertEquals(
                    """{"v":1,"tabs":[1,3],"selected":1}""",
                    store.get(deviceScope, TabsStorageNamespace, OpenTabsStorageKey),
                )

                controller1.close()
                app1.close()

                // Reload into a fresh ApplicationViewModel.
                val app2 = FakeApplicationViewModel(scope)
                val controller2 = BrowserLocalPersistenceController(scope, app2, store)
                controller2.start()
                delay(50)

                assertEquals(listOf(AgentId(1), AgentId(3)), app2.navigation.value.builtInTabs.map { it.agentId })
                assertEquals(AgentId(1), app2.navigation.value.selectedTab?.agentId)

                // Open > 32 tabs and select an early tab; persistence must bound to 32 while keeping selection.
                val tab0 = app2.openAgent(AgentId(0))
                for (id in 4..36) {
                    app2.openAgent(AgentId(id))
                }
                assertTrue(app2.selectTab(tab0))
                delay(300)

                val persistedJson = Json.parseToJsonElement(
                    assertNotNull(store.get(deviceScope, TabsStorageNamespace, OpenTabsStorageKey)),
                ).jsonObject
                val persistedTabs = persistedJson.getValue("tabs").jsonArray.map { it.jsonPrimitive.int }
                assertEquals(1, persistedJson.getValue("v").jsonPrimitive.int)
                assertEquals(MaxPersistedOpenTabs, persistedTabs.size)
                assertEquals(persistedTabs.distinct(), persistedTabs)
                assertEquals(0, persistedJson.getValue("selected").jsonPrimitive.int)
                assertTrue(0 in persistedTabs)
                assertEquals(0, persistedTabs.first())
                assertEquals(36, persistedTabs.last())

                controller2.close()
                app2.close()
            }
        }
    }

    test("closeAndJoin and BrowserLocalPersistenceBarrier unregister page listeners, await in-flight I/O, and close store idempotently") {
        withPersistenceTestScope { scope ->
            inMemoryClientLocalStore().use { backing ->
                val events = mutableListOf<String>()
                val putEntered = CompletableDeferred<Unit>()
                val putGate = CompletableDeferred<Unit>()
                var triggerFlush: (() -> Unit)? = null

                val store = InterceptingClientLocalStore(backing).apply {
                    onPut = { _, namespace, _, _ ->
                        if (namespace == DraftsStorageNamespace) {
                            putEntered.complete(Unit)
                            withContext(NonCancellable) {
                                try {
                                    putGate.await()
                                } finally {
                                    events += "in-flight-finished"
                                }
                            }
                        }
                    }
                    onClose = { events += "store-closed" }
                }

                val app = FakeApplicationViewModel(scope)
                val controller = BrowserLocalPersistenceController(
                    scope = scope,
                    viewModel = app,
                    store = store,
                    nowMs = { 4_000L },
                    registerPageFlush = { callback ->
                        triggerFlush = callback
                        AutoCloseable { events += "listeners-removed" }
                    },
                )
                val barrier = BrowserLocalPersistenceBarrier(store, controller)
                barrier.start()
                delay(20)

                app.newSession.composer.update("in-flight before shutdown barrier")
                delay(20)
                assertNotNull(triggerFlush).invoke()
                putEntered.await()

                val shutdownJob = scope.launch {
                    barrier.closeAndAwait()
                    events += "barrier-done"
                }
                delay(20)

                assertEquals(listOf("listeners-removed"), events)
                assertFalse(shutdownJob.isCompleted)
                assertEquals(0, store.closeCount)

                putGate.complete(Unit)
                shutdownJob.join()

                assertEquals(
                    listOf("listeners-removed", "in-flight-finished", "store-closed", "barrier-done"),
                    events,
                )
                assertEquals(1, store.closeCount)

                // Subsequent close calls must be safe idempotent no-ops.
                barrier.closeAndAwait()
                barrier.closeSync()
                assertEquals(1, store.closeCount)
                app.close()
            }
        }
    }

    test("mixed InMemory->OPFS switch intercepts Reload until Retry save, and pagehide forces real durability probe") {
        withPersistenceTestScope { scope ->
            inMemoryClientLocalStore().use { backing ->
                var currentDurability = ClientLocalStoreDurability.InMemory
                var probeCount = 0
                val store = InterceptingClientLocalStore(backing).apply {
                    durabilityProvider = { currentDurability }
                    onProbe = { _, _, _ -> probeCount++ }
                }
                val app = FakeApplicationViewModel(scope)
                val controller = BrowserLocalPersistenceController(
                    scope = scope,
                    viewModel = app,
                    store = store,
                    draftDebounceMs = 20L,
                    tabsDebounceMs = 20L,
                )
                controller.start()
                delay(20)

                val tabA = app.openAgent(AgentId(101))
                val tabB = app.openAgent(AgentId(102))
                delay(20)
                val agentA = assertNotNull(tabA.agent.value)
                val agentB = assertNotNull(tabB.agent.value)

                // Draft A writes under :memory: leader (receipt must NOT advance to Persistent).
                agentA.composer.update("draft A written in memory")
                delay(60)

                // Leader switches to OPFS; draft B and tabs persist with Persistent receipts, A is untouched.
                currentDurability = ClientLocalStoreDurability.Persistent
                agentB.composer.update("draft B written in OPFS")
                app.selectTab(tabA)
                delay(60)

                // Direct Reload (forceVerify = false) WITHOUT editing A MUST intercept because A lacks a Persistent receipt!
                val beforeRetry = controller.flushPendingWithReceipt(forceVerify = false)
                assertFalse(beforeRetry.confirmed, "Mixed :memory:->OPFS switch must intercept Reload when draft A has no Persistent receipt.")
                assertTrue(beforeRetry.reason.contains("agent:101"), "Unexpected reason: ${beforeRetry.reason}")

                // Clicking Retry save (forceVerify = true) actively re-writes unconfirmed A to OPFS and confirms!
                val afterRetry = controller.flushPendingWithReceipt(forceVerify = true)
                assertTrue(afterRetry.confirmed, "Retry save should persist A to OPFS and confirm: $afterRetry")

                // pagehide invalidates session durability; Retry save MUST execute a real durability query (never zero-query fast path).
                controller.onPageHide()
                val probesBefore = probeCount
                currentDurability = ClientLocalStoreDurability.Unknown
                val afterPageHideUnknown = controller.flushPendingWithReceipt(forceVerify = true)
                assertFalse(afterPageHideUnknown.confirmed, "Unknown durability after pagehide must not confirm.")
                assertTrue(probeCount > probesBefore, "Retry save after pagehide must execute a real probe query.")

                val probesBeforeOpfs = probeCount
                currentDurability = ClientLocalStoreDurability.Persistent
                val afterPageHidePersistent = controller.flushPendingWithReceipt(forceVerify = true)
                assertTrue(afterPageHidePersistent.confirmed, "Retry save with Persistent OPFS after pagehide should confirm.")
                assertTrue(probeCount > probesBeforeOpfs, "Retry save must re-probe session durability after pagehide.")

                controller.close()
                app.close()
            }
        }
    }

    test("blank delete failure stays retryable, tab replacement invalidates old receipt, quota eviction revokes receipt, and unregistered controller reports unconfirmed") {
        withPersistenceTestScope { scope ->
            // 1. Unregistered controller (controller == null) MUST report unconfirmed.
            inMemoryClientLocalStore().use { backing ->
                val barrier = BrowserLocalPersistenceBarrier(backing, controller = null)
                val result = barrier.flushWithReceipt(forceVerify = false)
                assertFalse(result.confirmed)
                assertEquals("persistence-unregistered", result.reason)
            }

            // 2. Blank draft delete failure stays retryable in pendingDrafts; same key replaced tab instance invalidates old receipt.
            inMemoryClientLocalStore().use { backing ->
                var failDeletes = true
                val store = InterceptingClientLocalStore(backing).apply {
                    durabilityProvider = { ClientLocalStoreDurability.Persistent }
                    onDelete = { _, namespace, _ ->
                        if (namespace == DraftsStorageNamespace && failDeletes) {
                            throw LocalStorageIOException("Simulated blank draft delete failure")
                        }
                    }
                }
                val app = FakeApplicationViewModel(scope)
                val controller = BrowserLocalPersistenceController(
                    scope = scope,
                    viewModel = app,
                    store = store,
                    draftDebounceMs = 20L,
                    tabsDebounceMs = 20L,
                )
                controller.start()
                delay(20)

                val tab7 = app.openAgent(AgentId(7)) as StubAgentTabViewModel
                delay(20)
                val composer1 = assertNotNull(tab7.agent.value).composer
                val rev1 = composer1.update("initial text")
                delay(60)
                assertTrue(controller.flushPendingWithReceipt(forceVerify = false).confirmed)

                // Clearing to blank while delete fails must NOT falsely confirm.
                assertTrue(composer1.clear(rev1))
                delay(30)
                assertFalse(
                    controller.flushPendingWithReceipt(forceVerify = false).confirmed,
                    "Failed blank-draft delete must stay retryable and block Reload.",
                )

                // Once delete succeeds, flushPendingWithReceipt retries pending delete and confirms.
                failDeletes = false
                assertTrue(controller.flushPendingWithReceipt(forceVerify = false).confirmed)
                assertNull(backing.get(deviceScope, DraftsStorageNamespace, agentDraftStorageKey(AgentId(7))))

                // Replace composer instance on the SAME key (AgentId(7)): old receipt must NOT satisfy new composer!
                composer1.update("persisted on instance 1")
                delay(60)
                assertTrue(controller.flushPendingWithReceipt(forceVerify = false).confirmed)
                val agent2 = app.attachAgent(tab7)
                delay(30)
                // Restore filled agent2.composer, then user edits before write completes under failing store:
                store.durabilityProvider = { ClientLocalStoreDurability.InMemory }
                agent2.composer.update("persisted on instance 1") // same text, new instance + revision!
                delay(60)
                assertFalse(
                    controller.flushPendingWithReceipt(forceVerify = false).confirmed,
                    "Receipt bound to previous composer instance must never confirm replacement instance on same key.",
                )

                controller.close()
                app.close()
            }

            // 3. Quota eviction of active draft A by draft B revokes A's earlier Persistent receipt.
            inMemoryClientLocalStore().use { backing ->
                val store = InterceptingClientLocalStore(backing).apply {
                    durabilityProvider = { ClientLocalStoreDurability.Persistent }
                }
                val chunk = "z".repeat(51_970)
                for (id in 2..10) {
                    backing.put(deviceScope, DraftsStorageNamespace, agentDraftStorageKey(AgentId(id)), encodeDraftEnvelope(chunk, id * 1000L))
                }
                var clock = 500L // oldest timestamp so A gets evicted first!
                val app = FakeApplicationViewModel(scope)
                val controller = BrowserLocalPersistenceController(
                    scope = scope,
                    viewModel = app,
                    store = store,
                    nowMs = { clock },
                    draftDebounceMs = 20L,
                    tabsDebounceMs = 20L,
                )
                controller.start()
                delay(20)

                val tabA = app.openAgent(AgentId(1))
                delay(20)
                assertNotNull(tabA.agent.value).composer.update(chunk)
                delay(60)
                assertTrue(controller.flushPendingWithReceipt(forceVerify = false).confirmed)

                // Now write a 60 KiB draft in NewSession that exceeds 512 KiB budget and evicts active draft A (agent:1)!
                clock = 99_000L
                app.newSession.composer.update("w".repeat(60_000))
                delay(60)
                assertNull(backing.get(deviceScope, DraftsStorageNamespace, agentDraftStorageKey(AgentId(1))))
                assertFalse(
                    controller.flushPendingWithReceipt(forceVerify = false).confirmed,
                    "Quota eviction of active draft A must revoke A's Persistent receipt.",
                )

                controller.close()
                app.close()
            }

            // 4. cancelDebounce never cancels in-flight I/O, and closeAndJoin waits for flush before store.close().
            inMemoryClientLocalStore().use { backing ->
                val putStarted = CompletableDeferred<Unit>()
                val putGate = CompletableDeferred<Unit>()
                var putCompleted = false
                val events = mutableListOf<String>()
                val store = InterceptingClientLocalStore(backing).apply {
                    durabilityProvider = { ClientLocalStoreDurability.Persistent }
                    onPut = { _, namespace, _, _ ->
                        if (namespace == DraftsStorageNamespace) {
                            putStarted.complete(Unit)
                            putGate.await()
                            putCompleted = true
                            events += "put-completed"
                        }
                    }
                    onClose = { events += "store-closed" }
                }
                val app = FakeApplicationViewModel(scope)
                val controller = BrowserLocalPersistenceController(
                    scope = scope,
                    viewModel = app,
                    store = store,
                    draftDebounceMs = 15L,
                    tabsDebounceMs = 15L,
                )
                val barrier = BrowserLocalPersistenceBarrier(store, controller)
                barrier.start()
                delay(20)

                app.newSession.composer.update("in-flight write must survive cancelDebounce")
                putStarted.await()
                // Launching flushPendingWithReceipt calls cancelDebounce() while put is ALREADY in flight: must NOT cancel put!
                val flushDeferred = barrier.launchFlushForRecovery(forceVerify = false)
                assertNotNull(flushDeferred)
                delay(30)
                assertFalse(putCompleted)
                putGate.complete(Unit)
                val outcome = flushDeferred.await()
                assertTrue(putCompleted, "cancelDebounce must never cancel an in-flight write.")
                assertTrue(outcome.confirmed)

                barrier.closeAndAwait()
                assertEquals(listOf("put-completed", "store-closed"), events)
                app.close()
            }
        }
    }
}

private suspend fun withPersistenceTestScope(block: suspend (CoroutineScope) -> Unit) {
    val parentContext = currentCoroutineContext()
    val childJob = SupervisorJob(parentContext[Job])
    val scope = CoroutineScope(parentContext + childJob)
    try {
        block(scope)
    } finally {
        childJob.cancelAndJoin()
    }
}

internal class InterceptingClientLocalStore(
    private val delegate: ClientLocalStore,
) : ClientLocalStore {
    var onGet: (suspend (LocalStorageScope, String, String) -> Unit)? = null
    var onGetNamespace: (suspend (LocalStorageScope, String) -> Unit)? = null
    var onPut: (suspend (LocalStorageScope, String, String, String) -> Unit)? = null
    var onDelete: (suspend (LocalStorageScope, String, String) -> Unit)? = null
    var onProbe: (suspend (LocalStorageScope, String, String) -> Unit)? = null
    var onClose: (() -> Unit)? = null
    var durabilityProvider: (() -> ClientLocalStoreDurability)? = null
    var draftPutCount: Int = 0
    var tabsPutCount: Int = 0
    var closeCount: Int = 0

    override suspend fun get(scope: LocalStorageScope, namespace: String, key: String): String? {
        onGet?.invoke(scope, namespace, key)
        return delegate.get(scope, namespace, key)
    }

    override suspend fun getNamespace(scope: LocalStorageScope, namespace: String): Map<String, String> {
        onGetNamespace?.invoke(scope, namespace)
        return delegate.getNamespace(scope, namespace)
    }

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
        if (namespace == DraftsStorageNamespace) draftPutCount++
        if (namespace == TabsStorageNamespace) tabsPutCount++
        val delegated = delegate.putWithDurability(scope, namespace, key, value)
        return durabilityProvider?.invoke() ?: delegated
    }

    override suspend fun delete(scope: LocalStorageScope, namespace: String, key: String) {
        deleteWithDurability(scope, namespace, key)
    }

    override suspend fun deleteWithDurability(
        scope: LocalStorageScope,
        namespace: String,
        key: String,
    ): ClientLocalStoreDurability {
        onDelete?.invoke(scope, namespace, key)
        val delegated = delegate.deleteWithDurability(scope, namespace, key)
        return durabilityProvider?.invoke() ?: delegated
    }

    override suspend fun probeDurability(
        scope: LocalStorageScope,
        namespace: String,
        key: String,
    ): ClientLocalStoreDurability {
        onProbe?.invoke(scope, namespace, key)
        val delegated = delegate.probeDurability(scope, namespace, key)
        return durabilityProvider?.invoke() ?: delegated
    }

    override fun close() {
        closeCount++
        onClose?.invoke()
        delegate.close()
    }
}

internal class FakeApplicationViewModel(
    private val scope: CoroutineScope,
    private val submitPort: ComposerSubmitPort = ComposerSubmitPort { _, request ->
        TurnControlAccepted(request.commandId)
    },
) : ApplicationViewModel {
    private val mutableNavigation = MutableStateFlow(
        ApplicationNavigationState(
            tabs = emptyList(),
            selection = ApplicationTabSelection.NewSession,
        ),
    )
    var restoreCalls = 0
        private set
    override val navigation: StateFlow<ApplicationNavigationState> = mutableNavigation.asStateFlow()
    override val newSession: NewSessionViewModel = StubNewSessionViewModel(
        createComposerDraft(ComposerOwnerId("new-session"), scope),
    )
    override val popup: StateFlow<ApplicationPopupState> = MutableStateFlow(ApplicationPopupState.Closed)

    override suspend fun openSession(rootAgentId: AgentId): AgentTabViewModel =
        error("Unused in persistence test")

    override suspend fun restoreTabs(expected: ApplicationNavigationState, agentIds: List<AgentId>, selected: AgentId?) {
        restoreCalls++
        if (navigation.value !== expected) return
        val tabs = agentIds.map { id ->
            ApplicationTab.BuiltInAgent(StubAgentTabViewModel(id, if (id == selected) createAgent(id) else null))
        }
        mutableNavigation.value = expected.copy(
            tabs = tabs,
            selection = selected?.let { ApplicationTabSelection.SelectedTab(agentIds.indexOf(it)) }
                ?: ApplicationTabSelection.NewSession,
        )
    }

    override suspend fun openAgent(agentId: AgentId): AgentTabViewModel =
        openAgent(agentId, initialAgent = true)

    fun openAgent(agentId: AgentId, initialAgent: Boolean): AgentTabViewModel {
        val current = mutableNavigation.value
        val existingIndex = current.builtInTabs.indexOfFirst { it.agentId == agentId }
        if (existingIndex >= 0) {
            val existing = current.builtInTabs[existingIndex]
            mutableNavigation.value = current.copy(selection = ApplicationTabSelection.SelectedTab(existingIndex))
            return existing
        }
        val tab = StubAgentTabViewModel(
            agentId = agentId,
            initialAgent = if (initialAgent) createAgent(agentId) else null,
        )
        mutableNavigation.value = current.copy(
            tabs = current.tabs + ApplicationTab.BuiltInAgent(tab),
            selection = ApplicationTabSelection.SelectedTab(current.tabs.size),
        )
        return tab
    }

    fun attachAgent(tab: StubAgentTabViewModel): AgentViewModel {
        val created = createAgent(tab.agentId)
        tab.mutableAgent.value = created
        return created
    }

    private fun createAgent(agentId: AgentId): AgentViewModel {
        val dependencies = object : ComposerDependencies {
            override val submit: ComposerSubmitPort = submitPort
            override val failures: ComposerFailureReporter = ComposerFailureReporter { _, _ -> }
        }
        return StubAgentViewModel(
            createComposerViewModel(ComposerOwnerId("agent:${agentId.value}"), dependencies, scope),
        )
    }

    override suspend fun enterChild(
        source: AgentPageActionTarget,
        index: Int,
        generation: Long,
        revision: Long,
        childAgentId: AgentId,
    ) = Unit

    override suspend fun returnToParent(source: AgentPageActionTarget, anchor: AgentParentAnchor) = Unit

    override suspend fun selectTab(target: AgentTabViewModel): Boolean {
        val current = mutableNavigation.value
        val index = current.builtInTabs.indexOfFirst { it === target }
        if (index < 0) return false
        if (target.agent.value == null) attachAgent(target as StubAgentTabViewModel)
        mutableNavigation.value = current.copy(selection = ApplicationTabSelection.SelectedTab(index))
        return true
    }

    override suspend fun openNewSession(environmentId: String?, cwd: String?) {
        mutableNavigation.value = mutableNavigation.value.copy(selection = ApplicationTabSelection.NewSession)
    }

    override suspend fun closeTab(target: AgentTabViewModel): Boolean {
        val current = mutableNavigation.value
        val index = current.builtInTabs.indexOfFirst { it === target }
        if (index < 0) return false
        val remaining = current.tabs.filterIndexed { i, _ -> i != index }
        val nextSelection = when (val previous = current.selection) {
            ApplicationTabSelection.NewSession -> ApplicationTabSelection.NewSession
            is ApplicationTabSelection.SelectedTab -> when {
                remaining.isEmpty() -> ApplicationTabSelection.NewSession
                previous.index == index -> ApplicationTabSelection.SelectedTab(minOf(index, remaining.lastIndex))
                previous.index > index -> ApplicationTabSelection.SelectedTab(previous.index - 1)
                else -> previous
            }
        }
        mutableNavigation.value = current.copy(tabs = remaining, selection = nextSelection)
        target.close()
        return true
    }

    override suspend fun archiveSession(target: AgentTabViewModel, closeTab: Boolean): Boolean = false
    override suspend fun unarchiveSession(target: AgentTabViewModel): Boolean = false
    override suspend fun completeAgent(target: AgentTabViewModel, outcome: AgentCompletionOutcome): Boolean = false
    override suspend fun reopenAgent(target: AgentTabViewModel): Boolean = false
    override suspend fun submitNewSession(expectedRevision: Long): ApplicationTab? = null
    override suspend fun openSettingsPopup(
        target: AgentTabViewModel?,
        initialPage: SettingsPage,
    ): ApplicationPopupState.Settings = error("Unused in persistence test")

    override suspend fun openRenameSessionPopup(target: AgentTabViewModel): ApplicationPopupState.RenameSession =
        error("Unused in persistence test")

    override fun canDeleteOpenRoot(rootAgentId: AgentId): Boolean = true
    override suspend fun openDeleteSessionPopup(rootAgentId: AgentId): ApplicationPopupState.DeleteSession? = null
    override suspend fun openDeleteSessionPopup(target: AgentTabViewModel): ApplicationPopupState.DeleteSession? = null
    override suspend fun openLoginPopup(
        returnTo: ApplicationPopupState.Settings,
        target: OpenAiOAuthTarget,
    ): ApplicationPopupState.Login = error("Unused in persistence test")

    override suspend fun openWorkingDirectoryPopup(
        target: ExecutionSettingsEditor,
    ): ApplicationPopupState.WorkingDirectory = error("Unused in persistence test")

    override fun dismissPopup(expected: ApplicationPopupState.Open): Boolean = false
    override suspend fun shutdown() = close()
    override fun close() {
        newSession.close()
        mutableNavigation.value.builtInTabs.forEach { it.close() }
    }
}

private class StubNewSessionViewModel(
    override val composer: ComposerViewModel,
) : NewSessionViewModel {
    override val models: StateFlow<List<ModelInfo>> = MutableStateFlow(emptyList())
    override val settings: StateFlow<NewSessionDraftSettings> get() = error("Unused in persistence test")
    override val runtimeConfiguration: RuntimeConfigurationViewModel get() = error("Unused in persistence test")
    override val submissionBlock: StateFlow<String?> = MutableStateFlow(null)

    override suspend fun updateModel(model: OpenAiModelId) = Unit
    override suspend fun updateWorkingDirectory(workingDirectory: String) = Unit
    override suspend fun updateReasoningEffort(reasoningEffort: ReasoningEffort) = Unit
    override suspend fun updateServiceTier(serviceTier: ServiceTier) = Unit
    override suspend fun updateRequestUserInputMode(mode: RequestUserInputMode) = Unit
    override suspend fun updateModelConfiguration(
        model: OpenAiModelId,
        reasoningEffort: ReasoningEffort,
        serviceTier: ServiceTier,
    ) = Unit

    override suspend fun submit(expectedRevision: Long): AgentTabViewModel? = null
    override fun close() = composer.close()
}

internal class StubAgentTabViewModel(
    override val agentId: AgentId,
    initialAgent: AgentViewModel?,
) : AgentTabViewModel, AgentSettingsViewModel by StubAgentSettings {
    override val role: StateFlow<AgentTabRole> = MutableStateFlow(AgentTabRole.Root)
    override val running: StateFlow<Boolean> = MutableStateFlow(false)
    override suspend fun rename(name: String) = Unit
    override suspend fun shutdown() = close()
    override val name: StateFlow<String> = MutableStateFlow("Agent #${agentId.value}")
    val mutableAgent: MutableStateFlow<AgentViewModel?> = MutableStateFlow(initialAgent)
    override val agent: StateFlow<AgentViewModel?> = mutableAgent.asStateFlow()
    override val lifecycle: StateFlow<PersistedSessionLifecycleState> =
        MutableStateFlow(PersistedSessionLifecycleState.Open)

    override fun close() {
        mutableAgent.value?.close()
    }
}

private object StubAgentSettings : AgentSettingsViewModel {
    override val models: StateFlow<List<ModelInfo>> = MutableStateFlow(emptyList())
    override val settings: StateFlow<KodexAgentSettings> get() = error("Unused in persistence test")
    override suspend fun updateModel(model: OpenAiModelId) = Unit
    override suspend fun updateWorkingDirectory(workingDirectory: String) = Unit
    override suspend fun updateReasoningEffort(reasoningEffort: ReasoningEffort) = Unit
    override suspend fun updateServiceTier(serviceTier: ServiceTier) = Unit
    override suspend fun updateRequestUserInputMode(mode: RequestUserInputMode) = Unit
    override suspend fun updateModelConfiguration(
        model: OpenAiModelId,
        reasoningEffort: ReasoningEffort,
        serviceTier: ServiceTier,
    ) = Unit
}

private class StubAgentViewModel(
    override val composer: ComposerViewModel,
) : AgentViewModel, AgentSettingsViewModel by StubAgentSettings {
    override val history: AgentHistoryViewModel get() = error("Unused in persistence test")
    override val historyIndex: HistoryIndexViewModel get() = error("Unused in persistence test")
    override val runtimeConfiguration: RuntimeConfigurationViewModel get() = error("Unused in persistence test")
    override val requestUserInput: RequestUserInputViewModel get() = error("Unused in persistence test")
    override val terminals: AgentTerminalRegistry get() = error("Unused in persistence test")
    override val state: StateFlow<AgentStateSnapshot> get() = error("Unused in persistence test")
    override val turnState: StateFlow<TurnState> get() = error("Unused in persistence test")
    override val head: StateFlow<TimelineHead> get() = error("Unused in persistence test")
    override val tokenCount: StateFlow<Long?> = MutableStateFlow(null)
    override val pendingSteer: StateFlow<List<AgentCommit.Steerable>> = MutableStateFlow(emptyList())
    override val historyAction: StateFlow<AgentHistoryActionState> = MutableStateFlow(AgentHistoryActionState.None)
    override val lifecycle: StateFlow<AgentLifecycleState> = MutableStateFlow(AgentLifecycleState.Open)

    override fun resume() = Unit
    override fun cancel() = Unit
    override fun clearPending() = Unit
    override fun forceCompact() = Unit
    override fun requestHistoryRevert(untilExclusive: Int, expectedGeneration: Long): Long = 0L
    override suspend fun forkHistory(untilExclusive: Int, expectedGeneration: Long): AgentId =
        error("Unused in persistence test")

    override suspend fun revertHistory(untilExclusive: Int, expectedGeneration: Long) = Unit
    override fun dismissHistoryRevert(requestId: Long) = Unit
    override fun confirmHistoryRevert(requestId: Long) = Unit
    override fun close() = composer.close()
}
