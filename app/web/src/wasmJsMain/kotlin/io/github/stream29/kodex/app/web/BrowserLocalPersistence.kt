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
import io.github.stream29.kodex.utils.localstorage.ClientLocalStoreDurability
import io.github.stream29.kodex.utils.localstorage.LocalStorageCapacityException
import io.github.stream29.kodex.utils.localstorage.LocalStorageIOException
import io.github.stream29.kodex.utils.localstorage.LocalStorageScope
import io.github.stream29.kodex.utils.localstorage.LocalStorageValidationException
import kotlinx.browser.document
import kotlinx.browser.window
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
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

internal data class BrowserPersistenceFlushResult(
    val confirmed: Boolean,
    val reason: String,
)

private data class PersistedDraftReceipt(
    val composer: ComposerViewModel,
    val key: String,
    val revision: Long,
    val text: String,
    val durability: ClientLocalStoreDurability,
)

private data class PersistedTabsReceipt(
    val snapshot: PersistedTabsSnapshot,
    val durability: ClientLocalStoreDurability,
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
    val revision: Long,
    val text: String,
    val isDelete: Boolean,
    val cancelDebounce: () -> Unit,
    val flush: suspend (forceRetry: Boolean) -> Unit,
)

private class PendingTabsWrite(
    val generation: Long,
    val snapshot: PersistedTabsSnapshot,
    val cancelDebounce: () -> Unit,
    val flush: suspend (forceRetry: Boolean) -> Unit,
)

private class TrackedComposerRecord(
    val key: String,
    val composer: ComposerViewModel,
    var restoring: Boolean = true,
    var restoredFromStorage: Boolean = false,
    var dirtiedSinceAttach: Boolean = false,
    var forceWriteCurrent: (suspend () -> Unit)? = null,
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

    fun launchFlushForRecovery(forceVerify: Boolean): Deferred<BrowserPersistenceFlushResult>? =
        controller?.launchFlushPendingWithReceipt(forceVerify)

    suspend fun flushWithReceipt(forceVerify: Boolean = false): BrowserPersistenceFlushResult {
        val activeController = controller
            ?: return BrowserPersistenceFlushResult(confirmed = false, reason = "persistence-unregistered")
        if (storeClosed) {
            return BrowserPersistenceFlushResult(confirmed = false, reason = "store-closed")
        }
        return activeController.flushPendingWithReceipt(forceVerify)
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
    private val registerPageHide: ((() -> Unit) -> AutoCloseable)? = null,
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
    private val flushMutex = Mutex()
    private val pendingDrafts = mutableMapOf<String, PendingDraftWrite>()
    private val trackedComposers = mutableMapOf<String, TrackedComposerRecord>()
    private val persistentDraftReceipts = mutableMapOf<String, PersistedDraftReceipt>()
    private var pendingTabsFlush: PendingTabsWrite? = null
    private var persistentTabsReceipt: PersistedTabsReceipt? = null
    private var tabsDirtiedOrNonEmpty: Boolean = false
    private var tabsRestoreCompleted = false
    private var tabsForceWriteCurrent: (suspend () -> Unit)? = null
    private var sessionDurabilityInvalidatedByPageHide = false
    private var pageFlushRegistration: AutoCloseable? = null
    private var pageHideRegistration: AutoCloseable? = null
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
        val effectivePageHideRegistrar = registerPageHide
            ?: if (registerPageFlush == ::registerBrowserPageFlush) ::registerBrowserPageHide else null
        pageHideRegistration = try {
            effectivePageHideRegistrar?.invoke(::onPageHide)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Throwable) {
            logWarning("Failed to register browser pagehide durability listener: ${failure.diagnosticSummary()}")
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

    internal fun onPageHide() {
        if (closed) return
        sessionDurabilityInvalidatedByPageHide = true
    }

    internal suspend fun flushPending() {
        if (closed) return
        val draftsToFlush = pendingDrafts.values.toList()
        draftsToFlush.forEach { it.cancelDebounce() }
        for (draft in draftsToFlush) {
            if (closed) return
            draft.flush(false)
        }
        val tabsFlush = pendingTabsFlush
        if (tabsRestoreCompleted && tabsFlush != null) {
            tabsFlush.cancelDebounce()
            tabsFlush.flush(false)
        }
    }

    internal fun launchFlushPendingWithReceipt(forceVerify: Boolean = false): Deferred<BrowserPersistenceFlushResult> =
        controllerScope.async {
            flushPendingWithReceipt(forceVerify)
        }

    internal suspend fun flushPendingWithReceipt(forceVerify: Boolean = false): BrowserPersistenceFlushResult {
        if (closed || !started) {
            return BrowserPersistenceFlushResult(confirmed = false, reason = "controller-closed")
        }
        return flushMutex.withLock {
            if (closed || !started) {
                return@withLock BrowserPersistenceFlushResult(confirmed = false, reason = "controller-closed")
            }
            // Wait for any in-flight draft/tabs I/O and drain pending debounced writes & failed deletes.
            val draftsToFlush = pendingDrafts.values.toList()
            draftsToFlush.forEach { it.cancelDebounce() }
            for (draft in draftsToFlush) {
                if (closed) return@withLock BrowserPersistenceFlushResult(confirmed = false, reason = "controller-closed")
                draft.flush(forceVerify)
            }
            val tabsFlush = pendingTabsFlush
            if (tabsRestoreCompleted && tabsFlush != null) {
                tabsFlush.cancelDebounce()
                tabsFlush.flush(forceVerify)
            }

            // Serialize behind any concurrent in-flight I/O launched before flushPendingWithReceipt entered.
            draftIoMutex.withLock { Unit }
            tabsIoMutex.withLock { Unit }

            if (closed) {
                return@withLock BrowserPersistenceFlushResult(confirmed = false, reason = "controller-closed")
            }
            if (!tabsRestoreCompleted) {
                return@withLock BrowserPersistenceFlushResult(confirmed = false, reason = "tabs-restoring")
            }

            var performedRealPersistentOp = false

            if (forceVerify) {
                // Retry any active composer whose latest (composer, key, revision, text) lacks a Persistent receipt.
                val liveComposers = collectLiveActiveComposers()
                for ((key, composer) in liveComposers) {
                    if (closed) return@withLock BrowserPersistenceFlushResult(confirmed = false, reason = "controller-closed")
                    val tracked = trackedComposers[key]
                    if (tracked == null || tracked.composer !== composer) {
                        return@withLock BrowserPersistenceFlushResult(confirmed = false, reason = "composer-unobserved")
                    }
                    if (tracked.restoring) {
                        return@withLock BrowserPersistenceFlushResult(confirmed = false, reason = "draft-restoring")
                    }
                    if (!isComposerConfirmedPersistent(tracked)) {
                        tracked.forceWriteCurrent?.invoke()
                        if (isComposerConfirmedPersistent(tracked)) {
                            performedRealPersistentOp = true
                        }
                    }
                }
                if (!isTabsConfirmedPersistent()) {
                    tabsForceWriteCurrent?.invoke()
                    if (isTabsConfirmedPersistent()) {
                        performedRealPersistentOp = true
                    }
                }
            }

            // Re-probe real session durability when pagehide invalidated session state or forceVerify performed zero writes.
            if (sessionDurabilityInvalidatedByPageHide || (forceVerify && !performedRealPersistentOp)) {
                val probeDurability = draftIoMutex.withLock {
                    if (closed) {
                        ClientLocalStoreDurability.Unknown
                    } else {
                        probeDurabilityLocked()
                    }
                }
                if (probeDurability != ClientLocalStoreDurability.Persistent) {
                    return@withLock BrowserPersistenceFlushResult(
                        confirmed = false,
                        reason = if (sessionDurabilityInvalidatedByPageHide) "pagehide-durability-unverified" else "durability-not-persistent",
                    )
                }
                sessionDurabilityInvalidatedByPageHide = false
            }

            verifyAllLiveStateConfirmedLocked()
        }
    }

    private fun collectLiveActiveComposers(): List<Pair<String, ComposerViewModel>> {
        val out = mutableListOf<Pair<String, ComposerViewModel>>()
        out += NewSessionDraftKey to viewModel.newSession.composer
        for (tab in viewModel.navigation.value.builtInTabs) {
            val agent = tab.agent.value ?: continue
            out += agentDraftStorageKey(tab.agentId) to agent.composer
        }
        return out
    }

    private fun isComposerConfirmedPersistent(tracked: TrackedComposerRecord): Boolean {
        if (tracked.restoring) return false
        val state = tracked.composer.state.value
        if (state.lifecycle != ComposerLifecycle.Open) return true
        if (tracked.key in pendingDrafts) return false
        val receipt = persistentDraftReceipts[tracked.key]
        if (receipt != null &&
            receipt.composer === tracked.composer &&
            receipt.key == tracked.key &&
            receipt.revision == state.revision &&
            receipt.text == state.text &&
            receipt.durability == ClientLocalStoreDurability.Persistent
        ) {
            return true
        }
        // An untouched initial empty composer (never restored, never dirtied, rev 0, empty text) has nothing to persist.
        if (!tracked.dirtiedSinceAttach &&
            !tracked.restoredFromStorage &&
            state.revision == 0L &&
            state.text.isEmpty()
        ) {
            return true
        }
        return false
    }

    private fun isTabsConfirmedPersistent(): Boolean {
        if (!tabsRestoreCompleted) return false
        if (pendingTabsFlush != null) return false
        val liveSnapshot = currentNavigationSnapshot()
        val receipt = persistentTabsReceipt
        if (receipt != null &&
            receipt.snapshot == liveSnapshot &&
            receipt.durability == ClientLocalStoreDurability.Persistent
        ) {
            return true
        }
        if (!tabsDirtiedOrNonEmpty && liveSnapshot.tabs.isEmpty() && liveSnapshot.selected == null) {
            return true
        }
        return false
    }

    private fun verifyAllLiveStateConfirmedLocked(): BrowserPersistenceFlushResult {
        if (closed) return BrowserPersistenceFlushResult(confirmed = false, reason = "controller-closed")
        if (!tabsRestoreCompleted) return BrowserPersistenceFlushResult(confirmed = false, reason = "tabs-restoring")
        if (sessionDurabilityInvalidatedByPageHide) {
            return BrowserPersistenceFlushResult(confirmed = false, reason = "pagehide-durability-unverified")
        }
        // Check tabs loading state (any built-in tab whose agent has not attached yet cannot be confirmed).
        for (tab in viewModel.navigation.value.builtInTabs) {
            if (tab.agent.value == null) {
                return BrowserPersistenceFlushResult(confirmed = false, reason = "tab-agent-loading")
            }
        }
        for ((key, composer) in collectLiveActiveComposers()) {
            val tracked = trackedComposers[key]
            if (tracked == null || tracked.composer !== composer) {
                return BrowserPersistenceFlushResult(confirmed = false, reason = "composer-unobserved")
            }
            if (tracked.restoring) {
                return BrowserPersistenceFlushResult(confirmed = false, reason = "draft-restoring")
            }
            if (!isComposerConfirmedPersistent(tracked)) {
                return BrowserPersistenceFlushResult(confirmed = false, reason = "unconfirmed-draft:$key")
            }
        }
        if (!isTabsConfirmedPersistent()) {
            return BrowserPersistenceFlushResult(confirmed = false, reason = "unconfirmed-tabs")
        }
        return BrowserPersistenceFlushResult(confirmed = true, reason = "confirmed")
    }

    override fun close() {
        if (closed) return
        closed = true
        releasePageFlush()
        pendingDrafts.clear()
        trackedComposers.clear()
        persistentDraftReceipts.clear()
        pendingTabsFlush = null
        persistentTabsReceipt = null
        tabsForceWriteCurrent = null
        controllerJob.cancel()
    }

    internal suspend fun closeAndJoin() {
        close()
        controllerJob.join()
    }

    private fun releasePageFlush() {
        val registration = pageFlushRegistration
        pageFlushRegistration = null
        if (registration != null) {
            try {
                registration.close()
            } catch (failure: Throwable) {
                if (failure is CancellationException) throw failure
                logWarning("Failed to remove browser page flush listeners: ${failure.diagnosticSummary()}")
            }
        }
        val hideReg = pageHideRegistration
        pageHideRegistration = null
        if (hideReg != null) {
            try {
                hideReg.close()
            } catch (failure: Throwable) {
                if (failure is CancellationException) throw failure
                logWarning("Failed to remove browser pagehide durability listener: ${failure.diagnosticSummary()}")
            }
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
        val tracked = TrackedComposerRecord(key = key, composer = composer, restoring = true)
        trackedComposers[key] = tracked
        var latestGeneration = 0L
        var lastAttemptedGeneration = 0L
        var observerActive = true
        var debounceTimerJob: Job? = null

        fun clearPendingIfMatches(generation: Long? = null) {
            val current = pendingDrafts[key]
            if (current != null && current.composer === composer && (generation == null || current.generation == generation)) {
                pendingDrafts.remove(key)
            }
        }

        suspend fun commitDraftIfCurrent(
            expectedGeneration: Long,
            revision: Long,
            text: String,
            isDelete: Boolean,
            forceRetry: Boolean,
        ) {
            draftIoMutex.withLock {
                if (closed || !observerActive || expectedGeneration != latestGeneration) {
                    return
                }
                if (!forceRetry && expectedGeneration <= lastAttemptedGeneration) {
                    return
                }
                val durability = if (isDelete) {
                    deleteDraftLocked(key)
                } else {
                    persistDraftLocked(key, text)
                }
                if (durability != null) {
                    lastAttemptedGeneration = expectedGeneration
                    if (durability == ClientLocalStoreDurability.Persistent) {
                        persistentDraftReceipts[key] = PersistedDraftReceipt(
                            composer = composer,
                            key = key,
                            revision = revision,
                            text = text,
                            durability = durability,
                        )
                        sessionDurabilityInvalidatedByPageHide = false
                        clearPendingIfMatches(expectedGeneration)
                    } else {
                        // Do NOT advance persistent receipt on InMemory/Unknown.
                        val existing = persistentDraftReceipts[key]
                        if (existing != null && existing.composer === composer) {
                            persistentDraftReceipts.remove(key)
                        }
                        if (!isDelete) {
                            // Clear non-failed pending write after normal attempt so back-to-back pagehide/visibility
                            // flushPending() won't double-write in memory mode; lack of persistentReceipt still blocks Reload.
                            clearPendingIfMatches(expectedGeneration)
                        } else {
                            clearPendingIfMatches(expectedGeneration)
                        }
                    }
                }
                // On I/O / capacity / validation failure (durability == null):
                // leave pendingDrafts[key] in place as retryable and revoke any stale persistent receipt!
                if (durability == null) {
                    val existing = persistentDraftReceipts[key]
                    if (existing != null && existing.composer === composer) {
                        persistentDraftReceipts.remove(key)
                    }
                }
            }
        }

        tracked.forceWriteCurrent = {
            val live = composer.state.value
            if (live.lifecycle == ComposerLifecycle.Open) {
                val generation = ++latestGeneration
                debounceTimerJob?.cancel()
                debounceTimerJob = null
                clearPendingIfMatches()
                commitDraftIfCurrent(
                    expectedGeneration = generation,
                    revision = live.revision,
                    text = live.text,
                    isDelete = live.text.isBlank(),
                    forceRetry = true,
                )
            }
        }

        try {
            val restoredText = restoreDraftIfUntouched(key, composer)
            tracked.restoring = false
            tracked.restoredFromStorage = restoredText != null
            var lastHandledText: String? = when {
                restoredText != null -> restoredText
                composer.state.value.revision == 0L && composer.state.value.text.isEmpty() -> ""
                else -> null
            }
            var lastHandledRevision: Long = composer.state.value.revision

            composer.state.collect { state ->
                if (state.lifecycle != ComposerLifecycle.Open) return@collect
                if (state.text == lastHandledText && state.revision == lastHandledRevision) return@collect
                // Ignore the immediate initial emission if untouched empty initial state.
                if (lastHandledText == "" && state.text.isEmpty() && state.revision == 0L) return@collect
                lastHandledText = state.text
                lastHandledRevision = state.revision
                tracked.dirtiedSinceAttach = true

                val generation = ++latestGeneration
                debounceTimerJob?.cancel()
                debounceTimerJob = null
                clearPendingIfMatches()
                // New edit invalidates any prior receipt for this composer until newly persisted.
                val existingReceipt = persistentDraftReceipts[key]
                if (existingReceipt != null && existingReceipt.composer === composer) {
                    persistentDraftReceipts.remove(key)
                }

                val isDelete = state.text.isBlank()
                val textToPersist = state.text
                val revisionToPersist = state.revision

                if (isDelete) {
                    pendingDrafts[key] = PendingDraftWrite(
                        composer = composer,
                        generation = generation,
                        revision = revisionToPersist,
                        text = textToPersist,
                        isDelete = true,
                        cancelDebounce = {},
                        flush = { forceRetry ->
                            commitDraftIfCurrent(generation, revisionToPersist, textToPersist, isDelete = true, forceRetry = forceRetry)
                        },
                    )
                    commitDraftIfCurrent(generation, revisionToPersist, textToPersist, isDelete = true, forceRetry = false)
                } else {
                    val timerJob = controllerScope.launch {
                        delay(draftDebounceMs)
                        // Launch I/O as a sibling child of controllerScope so cancelDebounce never cancels in-flight I/O.
                        controllerScope.launch {
                            commitDraftIfCurrent(generation, revisionToPersist, textToPersist, isDelete = false, forceRetry = false)
                        }
                    }
                    debounceTimerJob = timerJob
                    pendingDrafts[key] = PendingDraftWrite(
                        composer = composer,
                        generation = generation,
                        revision = revisionToPersist,
                        text = textToPersist,
                        isDelete = false,
                        cancelDebounce = { timerJob.cancel() },
                        flush = { forceRetry ->
                            commitDraftIfCurrent(generation, revisionToPersist, textToPersist, isDelete = false, forceRetry = forceRetry)
                        },
                    )
                }
            }
        } finally {
            observerActive = false
            debounceTimerJob?.cancel()
            clearPendingIfMatches()
            if (trackedComposers[key] === tracked) {
                trackedComposers.remove(key)
            }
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

    private suspend fun probeDurabilityLocked(): ClientLocalStoreDurability = try {
        store.probeDurability(LocalStorageScope.Device, DraftsStorageNamespace, NewSessionDraftKey)
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (failure: Throwable) {
        currentCoroutineContext().ensureActive()
        logWarning("Local storage durability probe failed: ${failure.diagnosticSummary()}")
        ClientLocalStoreDurability.Unknown
    }

    private suspend fun persistDraftLocked(key: String, text: String): ClientLocalStoreDurability? {
        val payload = encodeDraftEnvelope(text, nowMs())
        val payloadBytes = payload.encodeToByteArray().size
        if (payloadBytes > MaxDraftPayloadBytes) {
            logWarning(
                "Skipping local draft persistence for '$key': encoded payload ($payloadBytes bytes) exceeds $MaxDraftPayloadBytes bytes.",
            )
            return null
        }
        return try {
            store.putWithDurability(LocalStorageScope.Device, DraftsStorageNamespace, key, payload)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: LocalStorageCapacityException) {
            evictOldestDraftsAndRetryLocked(key, payload, payloadBytes)
        } catch (failure: LocalStorageValidationException) {
            logWarning("Skipping local draft persistence for '$key': ${failure.diagnosticSummary()}")
            null
        } catch (failure: LocalStorageIOException) {
            logWarning("Local draft persistence unavailable for '$key': ${failure.diagnosticSummary()}")
            null
        } catch (failure: Throwable) {
            currentCoroutineContext().ensureActive()
            logWarning("Unexpected local draft persistence failure for '$key': ${failure.diagnosticSummary()}")
            null
        }
    }

    private suspend fun evictOldestDraftsAndRetryLocked(
        key: String,
        payload: String,
        payloadBytes: Int,
    ): ClientLocalStoreDurability? {
        return try {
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
                return null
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
                store.deleteWithDurability(LocalStorageScope.Device, DraftsStorageNamespace, evictedKey)
                // Quota eviction MUST revoke the evicted key's prior Persistent receipt!
                persistentDraftReceipts.remove(evictedKey)
            }
            store.putWithDurability(LocalStorageScope.Device, DraftsStorageNamespace, key, payload)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Throwable) {
            currentCoroutineContext().ensureActive()
            logWarning("Local draft persistence degraded after capacity eviction for '$key': ${failure.diagnosticSummary()}")
            null
        }
    }

    private suspend fun deleteDraftLocked(key: String): ClientLocalStoreDurability? {
        return try {
            store.deleteWithDurability(LocalStorageScope.Device, DraftsStorageNamespace, key)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: LocalStorageValidationException) {
            logWarning("Skipping local draft deletion for '$key': ${failure.diagnosticSummary()}")
            null
        } catch (failure: LocalStorageIOException) {
            logWarning("Local draft deletion unavailable for '$key': ${failure.diagnosticSummary()}")
            null
        } catch (failure: Throwable) {
            currentCoroutineContext().ensureActive()
            logWarning("Unexpected local draft deletion failure for '$key': ${failure.diagnosticSummary()}")
            null
        }
    }

    private suspend fun runTabsPersistence() {
        val initialPersisted = restoreOpenTabs()
        tabsRestoreCompleted = true
        observeNavigationForTabsPersistence(initialPersisted)
    }

    private suspend fun restoreOpenTabs(): PersistedTabsSnapshot? {
        if (viewModel.navigation.value.tabs.isNotEmpty()) {
            tabsDirtiedOrNonEmpty = true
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
                        if (!closed) {
                            val durability = persistTabsLocked(repaired)
                            if (durability == ClientLocalStoreDurability.Persistent) {
                                persistentTabsReceipt = PersistedTabsReceipt(repaired, durability)
                            }
                        }
                    }
                    repaired
                }
                is DecodedTabsSnapshot.Valid -> {
                    val snapshot = decoded.snapshot
                    if (snapshot.tabs.isEmpty()) {
                        snapshot
                    } else {
                        tabsDirtiedOrNonEmpty = true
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
        var lastAttemptedGeneration = 0L
        var observerActive = true
        var debounceTimerJob: Job? = null

        suspend fun commitTabsIfCurrent(
            expectedGeneration: Long,
            snapshot: PersistedTabsSnapshot,
            forceRetry: Boolean,
        ) {
            tabsIoMutex.withLock {
                if (closed || !observerActive || expectedGeneration != latestGeneration) {
                    return
                }
                if (!forceRetry && expectedGeneration <= lastAttemptedGeneration) {
                    return
                }
                val durability = persistTabsLocked(snapshot)
                if (durability != null) {
                    lastAttemptedGeneration = expectedGeneration
                    if (durability == ClientLocalStoreDurability.Persistent) {
                        persistentTabsReceipt = PersistedTabsReceipt(snapshot, durability)
                        sessionDurabilityInvalidatedByPageHide = false
                    } else {
                        persistentTabsReceipt = null
                    }
                    if (pendingTabsFlush?.generation == expectedGeneration) {
                        pendingTabsFlush = null
                    }
                } else {
                    persistentTabsReceipt = null
                }
            }
        }

        tabsForceWriteCurrent = {
            val liveSnapshot = currentNavigationSnapshot()
            val generation = ++latestGeneration
            debounceTimerJob?.cancel()
            debounceTimerJob = null
            pendingTabsFlush = null
            commitTabsIfCurrent(generation, liveSnapshot, forceRetry = true)
        }

        try {
            viewModel.navigation
                .map { it.toPersistedTabsSnapshot() }
                .distinctUntilChanged()
                .collect { snapshot ->
                    if (snapshot == lastHandledSnapshot) return@collect
                    lastHandledSnapshot = snapshot
                    tabsDirtiedOrNonEmpty = true
                    persistentTabsReceipt = null
                    val generation = ++latestGeneration
                    debounceTimerJob?.cancel()
                    val timerJob = controllerScope.launch {
                        delay(tabsDebounceMs)
                        // Launch I/O as a sibling child of controllerScope so cancelDebounce never cancels in-flight I/O.
                        controllerScope.launch {
                            commitTabsIfCurrent(generation, snapshot, forceRetry = false)
                        }
                    }
                    debounceTimerJob = timerJob
                    pendingTabsFlush = PendingTabsWrite(
                        generation = generation,
                        snapshot = snapshot,
                        cancelDebounce = { timerJob.cancel() },
                        flush = { forceRetry -> commitTabsIfCurrent(generation, snapshot, forceRetry) },
                    )
                }
        } finally {
            observerActive = false
            debounceTimerJob?.cancel()
            pendingTabsFlush = null
            tabsForceWriteCurrent = null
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

    private suspend fun persistTabsLocked(snapshot: PersistedTabsSnapshot): ClientLocalStoreDurability? {
        val payload = encodeTabsSnapshot(snapshot)
        return try {
            store.putWithDurability(LocalStorageScope.Device, TabsStorageNamespace, OpenTabsStorageKey, payload)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: LocalStorageCapacityException) {
            logWarning("Workspace tabs persistence exceeded local storage capacity: ${failure.diagnosticSummary()}")
            null
        } catch (failure: LocalStorageValidationException) {
            logWarning("Skipping workspace tabs persistence: ${failure.diagnosticSummary()}")
            null
        } catch (failure: LocalStorageIOException) {
            logWarning("Workspace tabs persistence unavailable: ${failure.diagnosticSummary()}")
            null
        } catch (failure: Throwable) {
            currentCoroutineContext().ensureActive()
            logWarning("Unexpected workspace tabs persistence failure: ${failure.diagnosticSummary()}")
            null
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

internal fun registerBrowserPageHide(onPageHide: () -> Unit): AutoCloseable {
    val listener: (Event) -> Unit = {
        onPageHide()
    }
    window.addEventListener("pagehide", listener)
    return AutoCloseable {
        window.removeEventListener("pagehide", listener)
    }
}

@JsFun("() => typeof document !== 'undefined' && (document.visibilityState === 'hidden' || Boolean(document.hidden))")
private external fun isBrowserDocumentHidden(): Boolean

@JsFun("(message) => { if (typeof console !== 'undefined' && typeof console.warn === 'function') console.warn(message); }")
private external fun logBrowserPersistenceWarning(message: String)
