@file:OptIn(kotlin.js.ExperimentalWasmJsInterop::class)

package io.github.stream29.kodex.app.web

import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.rememberCoroutineScope
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.app.agent.contract.ComposerLifecycle
import io.github.stream29.kodex.app.agent.contract.ComposerState
import io.github.stream29.kodex.app.agent.contract.ComposerSubmissionState
import io.github.stream29.kodex.app.agent.contract.ComposerViewModel
import io.github.stream29.kodex.app.application.contract.ApplicationNavigationState
import io.github.stream29.kodex.app.application.contract.ApplicationTabSelection
import io.github.stream29.kodex.app.application.contract.ApplicationViewModel
import io.github.stream29.kodex.app.session.contract.AgentTabViewModel
import io.github.stream29.kodex.utils.localstorage.ClientLocalStore
import io.github.stream29.kodex.utils.localstorage.LocalStorageCapacityException
import io.github.stream29.kodex.utils.localstorage.LocalStorageIOException
import io.github.stream29.kodex.utils.localstorage.LocalStorageScope
import io.github.stream29.kodex.utils.localstorage.LocalStorageValidationException
import kotlinx.browser.document
import kotlinx.browser.window
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.add
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import org.w3c.dom.events.Event
import kotlin.time.Clock

internal const val DraftsStorageNamespace: String = "composer.drafts"
internal const val NewSessionDraftKey: String = "new-session"
internal const val TabsStorageNamespace: String = "workspace.tabs"
internal const val OpenTabsStorageKey: String = "open"
internal const val DefaultDraftDebounceMs: Long = 400L
internal const val DefaultTabsDebounceMs: Long = 250L
internal const val MaxPersistedOpenTabs: Int = 32

private const val TabsSnapshotVersion: Int = 1
private const val MaxDraftPayloadBytes: Int = 65_536
private const val MaxDraftNamespaceKeys: Int = 256
private const val MaxDraftNamespaceBytes: Int = 524_288

internal fun agentDraftStorageKey(agentId: AgentId): String = "agent:${agentId.value}"

internal data class SavedDraft(
    val text: String,
    val timestampMs: Long?,
)

internal data class PersistedTabsSnapshot(
    val tabs: List<AgentId>,
    val selected: AgentId?,
)

private sealed interface DecodedTabsSnapshot {
    data class Valid(val snapshot: PersistedTabsSnapshot) : DecodedTabsSnapshot
    data object Corrupted : DecodedTabsSnapshot
}

private sealed interface TabsReadResult {
    data object Missing : TabsReadResult
    data object IoFailure : TabsReadResult
    data class Value(val raw: String) : TabsReadResult
}

private data class DraftEvictionCandidate(
    val key: String,
    val timestampMs: Long?,
    val byteSize: Int,
)

private class PendingDraftWrite(
    val composer: ComposerViewModel,
    val generation: Long,
    val cancelDebounce: () -> Unit,
    val flush: suspend () -> Unit,
)

private class PendingTabsWrite(
    val generation: Long,
    val cancelDebounce: () -> Unit,
    val flush: suspend () -> Unit,
)

internal fun encodeDraftEnvelope(text: String, timestampMs: Long): String = buildJsonObject {
    put("t", timestampMs)
    put("text", text)
}.toString()

internal fun decodeDraftEnvelope(raw: String): SavedDraft {
    val parsed = try {
        Json.parseToJsonElement(raw)
    } catch (_: Exception) {
        return SavedDraft(text = raw, timestampMs = null)
    }
    val obj = parsed as? JsonObject ?: return SavedDraft(text = raw, timestampMs = null)
    val textPrimitive = obj["text"] as? JsonPrimitive
    if (textPrimitive == null || !textPrimitive.isString) {
        return SavedDraft(text = raw, timestampMs = null)
    }
    val timestampElement = obj["t"]
    val timestampMs = when (timestampElement) {
        null, JsonNull -> null
        is JsonPrimitive -> {
            if (timestampElement.isString) return SavedDraft(text = raw, timestampMs = null)
            timestampElement.longOrNull ?: return SavedDraft(text = raw, timestampMs = null)
        }
        else -> return SavedDraft(text = raw, timestampMs = null)
    }
    return SavedDraft(text = textPrimitive.content, timestampMs = timestampMs)
}

internal fun boundPersistedTabs(
    tabs: List<AgentId>,
    selected: AgentId?,
    maxTabs: Int = MaxPersistedOpenTabs,
): PersistedTabsSnapshot {
    val distinct = tabs.distinct()
    val validSelected = selected?.takeIf { it in distinct }
    if (distinct.size <= maxTabs) {
        return PersistedTabsSnapshot(distinct, validSelected)
    }
    val tail = distinct.takeLast(maxTabs)
    val bounded = if (validSelected == null || validSelected in tail) {
        tail
    } else {
        listOf(validSelected) + distinct.takeLast(maxTabs - 1)
    }
    return PersistedTabsSnapshot(bounded, validSelected)
}

internal fun encodeTabsSnapshot(snapshot: PersistedTabsSnapshot): String {
    val bounded = boundPersistedTabs(snapshot.tabs, snapshot.selected)
    return buildJsonObject {
        put("v", TabsSnapshotVersion)
        putJsonArray("tabs") {
            bounded.tabs.forEach { add(it.value) }
        }
        put("selected", bounded.selected?.value)
    }.toString()
}

private fun decodeTabsSnapshot(raw: String): DecodedTabsSnapshot {
    val parsed = try {
        Json.parseToJsonElement(raw)
    } catch (_: Exception) {
        return DecodedTabsSnapshot.Corrupted
    }
    val obj = parsed as? JsonObject ?: return DecodedTabsSnapshot.Corrupted
    val version = (obj["v"] as? JsonPrimitive)?.takeIf { !it.isString }?.intOrNull
    if (version != TabsSnapshotVersion) return DecodedTabsSnapshot.Corrupted
    val tabsArray = obj["tabs"] as? JsonArray ?: return DecodedTabsSnapshot.Corrupted
    val tabs = mutableListOf<AgentId>()
    for (element in tabsArray) {
        val id = (element as? JsonPrimitive)?.takeIf { !it.isString }?.intOrNull
            ?: return DecodedTabsSnapshot.Corrupted
        if (id < 0) return DecodedTabsSnapshot.Corrupted
        tabs += AgentId(id)
    }
    val selectedElement = obj["selected"]
    val selected = when (selectedElement) {
        null, JsonNull -> null
        is JsonPrimitive -> {
            if (selectedElement.isString) return DecodedTabsSnapshot.Corrupted
            val id = selectedElement.intOrNull ?: return DecodedTabsSnapshot.Corrupted
            if (id < 0) return DecodedTabsSnapshot.Corrupted
            AgentId(id)
        }
        else -> return DecodedTabsSnapshot.Corrupted
    }
    return DecodedTabsSnapshot.Valid(boundPersistedTabs(tabs, selected))
}

internal class BrowserLocalPersistenceBarrier(
    val store: ClientLocalStore,
    val controller: BrowserLocalPersistenceController?,
) {
    private var storeClosed = false
    private var asyncCloseActive = false

    fun start() {
        controller?.start()
    }

    fun beginAsyncClose() {
        asyncCloseActive = true
        controller?.close()
    }

    suspend fun closeAndAwait() {
        asyncCloseActive = true
        withContext(NonCancellable) {
            try {
                controller?.closeAndJoin()
            } finally {
                closeStoreOnce()
            }
        }
    }

    fun closeSync() {
        controller?.close()
        if (!asyncCloseActive) {
            closeStoreOnce()
        }
    }

    private fun closeStoreOnce() {
        if (storeClosed) return
        storeClosed = true
        store.close()
    }
}

@Composable
internal fun BindBrowserLocalPersistence(
    viewModel: ApplicationViewModel,
    store: ClientLocalStore,
) {
    val compositionScope = rememberCoroutineScope()
    DisposableEffect(viewModel, store) {
        val controller = BrowserLocalPersistenceController(
            scope = compositionScope,
            viewModel = viewModel,
            store = store,
            registerPageFlush = ::registerBrowserPageFlush,
        )
        controller.start()
        onDispose {
            controller.close()
        }
    }
}

internal class BrowserLocalPersistenceController(
    scope: CoroutineScope,
    private val viewModel: ApplicationViewModel,
    private val store: ClientLocalStore,
    private val nowMs: () -> Long = { Clock.System.now().toEpochMilliseconds() },
    private val draftDebounceMs: Long = DefaultDraftDebounceMs,
    private val tabsDebounceMs: Long = DefaultTabsDebounceMs,
    private val registerPageFlush: ((() -> Unit) -> AutoCloseable)? = null,
    private val logWarning: (String) -> Unit = ::logBrowserPersistenceWarning,
) : AutoCloseable {
    private val exceptionHandler = CoroutineExceptionHandler { _, throwable ->
        if (throwable !is CancellationException) {
            logWarning("Browser local persistence error: ${throwable.diagnosticSummary()}")
        }
    }
    private val controllerJob = SupervisorJob(scope.coroutineContext[Job])
    private val controllerScope = CoroutineScope(scope.coroutineContext + controllerJob + exceptionHandler)
    private val draftIoMutex = Mutex()
    private val tabsIoMutex = Mutex()
    private val pendingDrafts = mutableMapOf<String, PendingDraftWrite>()
    private var pendingTabsFlush: PendingTabsWrite? = null
    private var tabsRestoreCompleted = false
    private var pageFlushRegistration: AutoCloseable? = null
    private var started = false
    private var closed = false

    fun start() {
        if (started || closed) return
        started = true
        pageFlushRegistration = try {
            registerPageFlush?.invoke(::schedulePageFlush)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Throwable) {
            logWarning("Failed to register browser page flush listeners: ${failure.diagnosticSummary()}")
            null
        }
        controllerJob.invokeOnCompletion { releasePageFlush() }
        controllerScope.launch {
            observeComposer(NewSessionDraftKey, viewModel.newSession.composer)
        }
        controllerScope.launch {
            observeTabComposers()
        }
        controllerScope.launch {
            runTabsPersistence()
        }
    }

    internal suspend fun flushPending() {
        if (closed) return
        val draftsToFlush = pendingDrafts.values.toList()
        draftsToFlush.forEach { it.cancelDebounce() }
        for (draft in draftsToFlush) {
            if (closed) return
            draft.flush()
        }
        val tabsFlush = pendingTabsFlush
        if (tabsRestoreCompleted && tabsFlush != null) {
            tabsFlush.cancelDebounce()
            tabsFlush.flush()
        }
    }

    override fun close() {
        if (closed) return
        closed = true
        releasePageFlush()
        pendingDrafts.clear()
        pendingTabsFlush = null
        controllerJob.cancel()
    }

    internal suspend fun closeAndJoin() {
        close()
        controllerJob.join()
    }

    private fun releasePageFlush() {
        val registration = pageFlushRegistration ?: return
        pageFlushRegistration = null
        try {
            registration.close()
        } catch (failure: Throwable) {
            if (failure is CancellationException) throw failure
            logWarning("Failed to remove browser page flush listeners: ${failure.diagnosticSummary()}")
        }
    }

    private fun schedulePageFlush() {
        if (closed) return
        controllerScope.launch {
            flushPending()
        }
    }

    private suspend fun observeTabComposers() {
        val activeTabJobs = mutableMapOf<AgentId, Pair<AgentTabViewModel, Job>>()
        try {
            viewModel.navigation.collect { nav ->
                val currentTabs = nav.builtInTabs.associateBy { it.agentId }
                val removedIds = activeTabJobs.entries
                    .filter { (agentId, tracked) -> currentTabs[agentId] !== tracked.first }
                    .map { it.key }
                for (agentId in removedIds) {
                    activeTabJobs.remove(agentId)?.second?.cancel()
                }
                for ((agentId, tab) in currentTabs) {
                    if (agentId !in activeTabJobs) {
                        val key = agentDraftStorageKey(agentId)
                        val job = controllerScope.launch {
                            observeTabAgentComposer(key, tab)
                        }
                        activeTabJobs[agentId] = tab to job
                    }
                }
            }
        } finally {
            activeTabJobs.values.forEach { (_, job) -> job.cancel() }
            activeTabJobs.clear()
        }
    }

    private suspend fun observeTabAgentComposer(key: String, tab: AgentTabViewModel) {
        var currentComposer: ComposerViewModel? = null
        var composerJob: Job? = null
        try {
            tab.agent.collect { agent ->
                val nextComposer = agent?.composer
                if (nextComposer === currentComposer) return@collect
                composerJob?.cancel()
                composerJob = null
                currentComposer = nextComposer
                if (nextComposer != null) {
                    composerJob = controllerScope.launch {
                        observeComposer(key, nextComposer)
                    }
                }
            }
        } finally {
            composerJob?.cancel()
        }
    }

    private suspend fun observeComposer(key: String, composer: ComposerViewModel) {
        val restoredText = restoreDraftIfUntouched(key, composer)
        var lastHandledText: String? = when {
            restoredText != null -> restoredText
            composer.state.value.revision == 0L && composer.state.value.text.isEmpty() -> ""
            else -> null
        }
        var latestGeneration = 0L
        var lastFlushedGeneration = 0L
        var observerActive = true
        var debounceJob: Job? = null

        fun clearPendingIfMatches(generation: Long? = null) {
            val current = pendingDrafts[key]
            if (current != null && current.composer === composer && (generation == null || current.generation == generation)) {
                pendingDrafts.remove(key)
            }
        }

        suspend fun commitDraftIfCurrent(expectedGeneration: Long, text: String) {
            draftIoMutex.withLock {
                if (closed || !observerActive || expectedGeneration != latestGeneration || expectedGeneration <= lastFlushedGeneration) {
                    return
                }
                persistDraftLocked(key, text)
                lastFlushedGeneration = expectedGeneration
                clearPendingIfMatches(expectedGeneration)
            }
        }

        try {
            composer.state.collect { state ->
                if (state.lifecycle != ComposerLifecycle.Open) return@collect
                if (state.text == lastHandledText) return@collect
                lastHandledText = state.text

                val generation = ++latestGeneration
                debounceJob?.cancel()
                debounceJob = null
                clearPendingIfMatches()

                if (state.text.isBlank()) {
                    draftIoMutex.withLock {
                        if (!closed && observerActive && generation == latestGeneration) {
                            deleteDraftLocked(key)
                            lastFlushedGeneration = generation
                        }
                    }
                } else {
                    val textToPersist = state.text
                    val job = controllerScope.launch {
                        delay(draftDebounceMs)
                        commitDraftIfCurrent(generation, textToPersist)
                    }
                    debounceJob = job
                    pendingDrafts[key] = PendingDraftWrite(
                        composer = composer,
                        generation = generation,
                        cancelDebounce = { job.cancel() },
                        flush = { commitDraftIfCurrent(generation, textToPersist) },
                    )
                }
            }
        } finally {
            observerActive = false
            debounceJob?.cancel()
            clearPendingIfMatches()
        }
    }

    private suspend fun restoreDraftIfUntouched(key: String, composer: ComposerViewModel): String? {
        if (!composer.state.value.canRestoreDraft()) return null
        val raw = readDraftRaw(key) ?: return null
        val saved = decodeDraftEnvelope(raw)
        if (saved.text.isBlank()) return null
        if (!composer.state.value.canRestoreDraft()) return null
        return try {
            composer.update(saved.text, saved.text.length)
            saved.text
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Throwable) {
            currentCoroutineContext().ensureActive()
            logWarning("Failed to restore composer draft '$key': ${failure.diagnosticSummary()}")
            null
        }
    }

    private suspend fun readDraftRaw(key: String): String? = try {
        store.get(LocalStorageScope.Device, DraftsStorageNamespace, key)
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (failure: LocalStorageValidationException) {
        logWarning("Skipping local draft restore for '$key': ${failure.diagnosticSummary()}")
        null
    } catch (failure: LocalStorageIOException) {
        logWarning("Local draft restore unavailable for '$key': ${failure.diagnosticSummary()}")
        null
    } catch (failure: Throwable) {
        currentCoroutineContext().ensureActive()
        logWarning("Unexpected local draft restore failure for '$key': ${failure.diagnosticSummary()}")
        null
    }

    private suspend fun persistDraftLocked(key: String, text: String) {
        val payload = encodeDraftEnvelope(text, nowMs())
        val payloadBytes = payload.encodeToByteArray().size
        if (payloadBytes > MaxDraftPayloadBytes) {
            logWarning(
                "Skipping local draft persistence for '$key': encoded payload ($payloadBytes bytes) exceeds $MaxDraftPayloadBytes bytes.",
            )
            return
        }
        try {
            store.put(LocalStorageScope.Device, DraftsStorageNamespace, key, payload)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: LocalStorageCapacityException) {
            evictOldestDraftsAndRetryLocked(key, payload, payloadBytes)
        } catch (failure: LocalStorageValidationException) {
            logWarning("Skipping local draft persistence for '$key': ${failure.diagnosticSummary()}")
        } catch (failure: LocalStorageIOException) {
            logWarning("Local draft persistence unavailable for '$key': ${failure.diagnosticSummary()}")
        } catch (failure: Throwable) {
            currentCoroutineContext().ensureActive()
            logWarning("Unexpected local draft persistence failure for '$key': ${failure.diagnosticSummary()}")
        }
    }

    private suspend fun evictOldestDraftsAndRetryLocked(key: String, payload: String, payloadBytes: Int) {
        try {
            val entries = store.getNamespace(LocalStorageScope.Device, DraftsStorageNamespace)
            val candidates = entries
                .asSequence()
                .filter { (entryKey, _) -> entryKey != key }
                .map { (entryKey, rawValue) ->
                    DraftEvictionCandidate(
                        key = entryKey,
                        timestampMs = decodeDraftEnvelope(rawValue).timestampMs,
                        byteSize = rawValue.encodeToByteArray().size,
                    )
                }
                .sortedWith(
                    compareBy<DraftEvictionCandidate>(
                        { it.timestampMs != null },
                        { it.timestampMs ?: Long.MIN_VALUE },
                        { it.key },
                    ),
                )
                .toList()

            if (candidates.isEmpty()) {
                logWarning("Local draft namespace capacity exceeded for '$key' with no older drafts to evict.")
                return
            }

            var remainingKeys = candidates.size
            var remainingBytes = candidates.sumOf { it.byteSize }
            val keysToEvict = mutableListOf<String>()
            for (candidate in candidates) {
                keysToEvict += candidate.key
                remainingKeys--
                remainingBytes -= candidate.byteSize
                if (remainingKeys + 1 <= MaxDraftNamespaceKeys && remainingBytes + payloadBytes <= MaxDraftNamespaceBytes) {
                    break
                }
            }

            for (evictedKey in keysToEvict) {
                store.delete(LocalStorageScope.Device, DraftsStorageNamespace, evictedKey)
            }
            store.put(LocalStorageScope.Device, DraftsStorageNamespace, key, payload)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Throwable) {
            currentCoroutineContext().ensureActive()
            logWarning("Local draft persistence degraded after capacity eviction for '$key': ${failure.diagnosticSummary()}")
        }
    }

    private suspend fun deleteDraftLocked(key: String) {
        try {
            store.delete(LocalStorageScope.Device, DraftsStorageNamespace, key)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: LocalStorageValidationException) {
            logWarning("Skipping local draft deletion for '$key': ${failure.diagnosticSummary()}")
        } catch (failure: LocalStorageIOException) {
            logWarning("Local draft deletion unavailable for '$key': ${failure.diagnosticSummary()}")
        } catch (failure: Throwable) {
            currentCoroutineContext().ensureActive()
            logWarning("Unexpected local draft deletion failure for '$key': ${failure.diagnosticSummary()}")
        }
    }

    private suspend fun runTabsPersistence() {
        val initialPersisted = restoreOpenTabs()
        tabsRestoreCompleted = true
        observeNavigationForTabsPersistence(initialPersisted)
    }

    private suspend fun restoreOpenTabs(): PersistedTabsSnapshot? {
        if (viewModel.navigation.value.tabs.isNotEmpty()) {
            return null
        }
        return when (val read = readTabsRaw()) {
            TabsReadResult.IoFailure -> currentNavigationSnapshot()
            TabsReadResult.Missing -> currentNavigationSnapshot()
            is TabsReadResult.Value -> when (val decoded = decodeTabsSnapshot(read.raw)) {
                DecodedTabsSnapshot.Corrupted -> {
                    logWarning("Ignoring corrupted persisted workspace tabs snapshot and repairing storage.")
                    val repaired = currentNavigationSnapshot()
                    tabsIoMutex.withLock {
                        if (!closed) persistTabsLocked(repaired)
                    }
                    repaired
                }
                is DecodedTabsSnapshot.Valid -> {
                    val snapshot = decoded.snapshot
                    if (snapshot.tabs.isEmpty()) {
                        snapshot
                    } else {
                        applyRestoredTabs(snapshot)
                        snapshot
                    }
                }
            }
        }
    }

    private suspend fun applyRestoredTabs(snapshot: PersistedTabsSnapshot) {
        if (viewModel.navigation.value.tabs.isNotEmpty()) return
        val expectedTabs = mutableListOf<AgentId>()
        var expectedSelection = viewModel.navigation.value.selection

        for (agentId in snapshot.tabs) {
            val before = viewModel.navigation.value
            if (before.builtInTabs.map { it.agentId } != expectedTabs || before.selection != expectedSelection) {
                return
            }
            try {
                viewModel.openAgent(agentId)
                expectedTabs += agentId
                expectedSelection = viewModel.navigation.value.selection
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Throwable) {
                currentCoroutineContext().ensureActive()
                logWarning("Skipping unavailable persisted tab Agent #${agentId.value}: ${failure.diagnosticSummary()}")
            }
        }

        val afterOpen = viewModel.navigation.value
        if (afterOpen.builtInTabs.map { it.agentId } != expectedTabs || afterOpen.selection != expectedSelection) {
            return
        }

        val targetId = snapshot.selected
        if (targetId != null) {
            val target = afterOpen.builtInTabs.firstOrNull { it.agentId == targetId }
            if (target != null && afterOpen.selectedTab !== target) {
                try {
                    viewModel.selectTab(target)
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (failure: Throwable) {
                    currentCoroutineContext().ensureActive()
                    logWarning("Failed to select restored tab Agent #${targetId.value}: ${failure.diagnosticSummary()}")
                }
            }
        } else if (expectedTabs.isNotEmpty() && afterOpen.selection != ApplicationTabSelection.NewSession) {
            try {
                viewModel.openNewSession()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Throwable) {
                currentCoroutineContext().ensureActive()
                logWarning("Failed to restore New Session selection: ${failure.diagnosticSummary()}")
            }
        }
    }

    private suspend fun observeNavigationForTabsPersistence(initialPersisted: PersistedTabsSnapshot?) {
        var lastHandledSnapshot: PersistedTabsSnapshot? = initialPersisted
        var latestGeneration = 0L
        var lastFlushedGeneration = 0L
        var observerActive = true
        var debounceJob: Job? = null

        suspend fun commitTabsIfCurrent(expectedGeneration: Long, snapshot: PersistedTabsSnapshot) {
            tabsIoMutex.withLock {
                if (closed || !observerActive || expectedGeneration != latestGeneration || expectedGeneration <= lastFlushedGeneration) {
                    return
                }
                persistTabsLocked(snapshot)
                lastFlushedGeneration = expectedGeneration
                if (pendingTabsFlush?.generation == expectedGeneration) {
                    pendingTabsFlush = null
                }
            }
        }

        try {
            viewModel.navigation
                .map { it.toPersistedTabsSnapshot() }
                .distinctUntilChanged()
                .collect { snapshot ->
                    if (snapshot == lastHandledSnapshot) return@collect
                    lastHandledSnapshot = snapshot
                    val generation = ++latestGeneration
                    debounceJob?.cancel()
                    val job = controllerScope.launch {
                        delay(tabsDebounceMs)
                        commitTabsIfCurrent(generation, snapshot)
                    }
                    debounceJob = job
                    pendingTabsFlush = PendingTabsWrite(
                        generation = generation,
                        cancelDebounce = { job.cancel() },
                        flush = { commitTabsIfCurrent(generation, snapshot) },
                    )
                }
        } finally {
            observerActive = false
            debounceJob?.cancel()
            pendingTabsFlush = null
        }
    }

    private suspend fun readTabsRaw(): TabsReadResult = try {
        val raw = store.get(LocalStorageScope.Device, TabsStorageNamespace, OpenTabsStorageKey)
        if (raw == null) TabsReadResult.Missing else TabsReadResult.Value(raw)
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (failure: LocalStorageValidationException) {
        logWarning("Skipping persisted workspace tabs restore: ${failure.diagnosticSummary()}")
        TabsReadResult.IoFailure
    } catch (failure: LocalStorageIOException) {
        logWarning("Persisted workspace tabs restore unavailable: ${failure.diagnosticSummary()}")
        TabsReadResult.IoFailure
    } catch (failure: Throwable) {
        currentCoroutineContext().ensureActive()
        logWarning("Unexpected persisted workspace tabs restore failure: ${failure.diagnosticSummary()}")
        TabsReadResult.IoFailure
    }

    private suspend fun persistTabsLocked(snapshot: PersistedTabsSnapshot) {
        val payload = encodeTabsSnapshot(snapshot)
        try {
            store.put(LocalStorageScope.Device, TabsStorageNamespace, OpenTabsStorageKey, payload)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: LocalStorageCapacityException) {
            logWarning("Workspace tabs persistence exceeded local storage capacity: ${failure.diagnosticSummary()}")
        } catch (failure: LocalStorageValidationException) {
            logWarning("Skipping workspace tabs persistence: ${failure.diagnosticSummary()}")
        } catch (failure: LocalStorageIOException) {
            logWarning("Workspace tabs persistence unavailable: ${failure.diagnosticSummary()}")
        } catch (failure: Throwable) {
            currentCoroutineContext().ensureActive()
            logWarning("Unexpected workspace tabs persistence failure: ${failure.diagnosticSummary()}")
        }
    }

    private fun currentNavigationSnapshot(): PersistedTabsSnapshot =
        viewModel.navigation.value.toPersistedTabsSnapshot()
}

private fun ComposerState.canRestoreDraft(): Boolean =
    lifecycle == ComposerLifecycle.Open &&
        revision == 0L &&
        text.isEmpty() &&
        submission is ComposerSubmissionState.Editing

private fun ApplicationNavigationState.toPersistedTabsSnapshot(): PersistedTabsSnapshot =
    boundPersistedTabs(
        tabs = builtInTabs.map { it.agentId },
        selected = selectedTab?.agentId,
    )

private fun Throwable.diagnosticSummary(): String {
    val name = this::class.simpleName ?: "Throwable"
    val detail = message?.takeIf(String::isNotBlank)
    return if (detail == null) name else "$name: $detail"
}

internal fun registerBrowserPageFlush(onFlush: () -> Unit): AutoCloseable {
    val visibilityListener: (Event) -> Unit = {
        if (isBrowserDocumentHidden()) onFlush()
    }
    val pageHideListener: (Event) -> Unit = {
        onFlush()
    }
    document.addEventListener("visibilitychange", visibilityListener)
    window.addEventListener("pagehide", pageHideListener)
    return AutoCloseable {
        document.removeEventListener("visibilitychange", visibilityListener)
        window.removeEventListener("pagehide", pageHideListener)
    }
}

@JsFun("() => typeof document !== 'undefined' && (document.visibilityState === 'hidden' || Boolean(document.hidden))")
private external fun isBrowserDocumentHidden(): Boolean

@JsFun("(message) => { if (typeof console !== 'undefined' && typeof console.warn === 'function') console.warn(message); }")
private external fun logBrowserPersistenceWarning(message: String)
