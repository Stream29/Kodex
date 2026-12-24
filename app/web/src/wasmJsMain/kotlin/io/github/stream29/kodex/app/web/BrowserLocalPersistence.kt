@file:OptIn(kotlin.js.ExperimentalWasmJsInterop::class)

package io.github.stream29.kodex.app.web

import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCwd
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentProviderSelection
import io.github.stream29.kodex.app.agent.contract.ComposerLifecycle
import io.github.stream29.kodex.app.agent.contract.ComposerState
import io.github.stream29.kodex.app.agent.contract.ComposerSubmissionState
import io.github.stream29.kodex.app.agent.contract.ComposerViewModel
import io.github.stream29.kodex.app.application.contract.ApplicationNavigationState
import io.github.stream29.kodex.app.application.contract.ApplicationViewModel
import io.github.stream29.kodex.app.application.contract.DocumentPreviewMode
import io.github.stream29.kodex.app.application.contract.EnvironmentFilesRootKey
import io.github.stream29.kodex.app.application.contract.EnvironmentFilesViewModel
import io.github.stream29.kodex.app.application.contract.EnvironmentPreviewViewModel
import io.github.stream29.kodex.app.application.contract.FrontendToastHost
import io.github.stream29.kodex.app.application.contract.FrontendToastSeverity
import io.github.stream29.kodex.app.application.contract.MaxPersistedEnvironmentFileExpandedPaths
import io.github.stream29.kodex.app.application.contract.SidebarLocalSeed
import io.github.stream29.kodex.app.application.contract.SidebarSettingsViewModel
import io.github.stream29.kodex.app.application.contract.SubagentsSidebarManualFolds
import io.github.stream29.kodex.app.application.contract.normalizeEnvironmentFileExpandedPath
import io.github.stream29.kodex.app.application.contract.normalizeEnvironmentFilesRootKey
import io.github.stream29.kodex.app.pathpicker.contract.DefaultMaxRecentDirectoriesPerEnvironment
import io.github.stream29.kodex.app.pathpicker.contract.RecentDirectoriesRegistry
import io.github.stream29.kodex.app.pathpicker.contract.boundRecentDirectories
import io.github.stream29.kodex.app.pathpicker.contract.isValidRecentDirectoryPath
import io.github.stream29.kodex.app.schedules.SchedulesCatalogManualFolds
import io.github.stream29.kodex.app.session.contract.AgentTabViewModel
import io.github.stream29.kodex.app.session.contract.NewSessionLocalOverrides
import io.github.stream29.kodex.app.sessioncatalog.contract.SessionCatalogManualFolds
import io.github.stream29.kodex.app.sessioncatalog.contract.SessionGroupKey
import io.github.stream29.kodex.app.sessioncatalog.contract.TaskEnvironmentKey
import io.github.stream29.kodex.app.sessioncatalog.contract.TaskSessionStatus
import io.github.stream29.kodex.app.sessioncatalog.contract.TasksCatalogManualFolds
import io.github.stream29.kodex.app.sessioncatalog.contract.isValid
import io.github.stream29.kodex.cli.app.WorkspaceLocalSeed
import io.github.stream29.kodex.cli.settings.ToolWindowId
import io.github.stream29.kodex.cli.settings.ToolWindowSide
import io.github.stream29.kodex.utils.localstorage.ClientLocalStore
import io.github.stream29.kodex.utils.localstorage.ClientLocalStoreDurability
import io.github.stream29.kodex.utils.localstorage.ClientLocalStoreSnapshot
import io.github.stream29.kodex.utils.localstorage.ConditionalClientLocalStore
import io.github.stream29.kodex.utils.localstorage.LocalStorageCapacityException
import io.github.stream29.kodex.utils.localstorage.LocalStorageIOException
import io.github.stream29.kodex.utils.localstorage.LocalStorageScope
import io.github.stream29.kodex.utils.localstorage.LocalStorageValidationException
import kotlinx.browser.document
import kotlinx.browser.window
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.StateFlow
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
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import org.kotlincrypto.hash.sha2.SHA256
import org.w3c.dom.events.Event
import kotlin.js.JsAny
import kotlin.js.Promise
import kotlin.time.Clock

internal const val DraftsStorageNamespace: String = "composer.drafts"
internal const val NewSessionDraftKey: String = "new-session"
internal const val TabsStorageNamespace: String = "workspace.tabs"
internal const val OpenTabsStorageKey: String = "open"
internal const val NewSessionOverrideStorageNamespace: String = "workspace.new-session"
internal const val NewSessionOverrideStorageKey: String = "override"
internal const val CatalogFoldsStorageNamespace: String = "workspace.catalog-folds"
internal const val SessionCatalogFoldsStorageKey: String = "sessions"
internal const val TasksCatalogFoldsStorageKey: String = "tasks"
internal const val SchedulesCatalogFoldsStorageKey: String = "schedules"
internal const val SubagentsCatalogFoldsStorageKey: String = "subagents"
internal const val RecentDirsStorageNamespace: String = "workspace.recent-dirs"
internal const val EnvFileFoldsStorageNamespace: String = "workspace.env-file-folds"

internal const val SidebarsStorageNamespace: String = "ui.sidebars"
internal const val SidebarsStorageKey: String = "layout"
internal const val PreviewModeStorageNamespace: String = "ui.preview-mode"
internal const val PreviewModeStorageKey: String = "default"

internal const val DefaultDraftDebounceMs: Long = 400L
internal const val DefaultTabsDebounceMs: Long = 250L
internal const val DefaultPreferenceDebounceMs: Long = 200L
internal const val MaxPersistedOpenTabs: Int = 32

private const val TabsSnapshotVersion: Int = 1
private const val SidebarsSnapshotVersion: Int = 1
private const val PreviewModeSnapshotVersion: Int = 1
private const val NewSessionOverrideSnapshotVersion: Int = 1
private const val CatalogFoldsSnapshotVersion: Int = 1
private const val RecentDirsSnapshotVersion: Int = 1
private const val EnvFileFoldsSnapshotVersion: Int = 1
private const val MaxDraftPayloadBytes: Int = 65_536

private const val NoticeDraftCapacityExceededKey: String = "local-persistence:draft-capacity-exceeded"
private const val NoticeDraftTooLargeKey: String = "local-persistence:draft-too-large"
private const val NoticeInMemoryFallbackKey: String = "local-persistence:in-memory-fallback"
private const val LeaderSwitchRetryDelayMs: Long = 150L

/** Matches `LocalStorageValidation.kt`'s `backendKeyPattern`. */
internal val BackendInstanceIdPattern: Regex = Regex("[a-zA-Z0-9._-]{1,128}")

/**
 * Single source of truth for all `LocalStorageScope.Backend(backendInstanceId)` business namespaces.
 * Active sign-out and the Settings clear action target these namespaces for the current valid backend only.
 */
internal val BackendBusinessNamespaces: Set<String> = linkedSetOf(
    DraftsStorageNamespace,
    TabsStorageNamespace,
    NewSessionOverrideStorageNamespace,
    CatalogFoldsStorageNamespace,
    RecentDirsStorageNamespace,
    EnvFileFoldsStorageNamespace,
)

/** Non-sensitive Device-scoped UI preference namespaces preserved across active sign-out. */
internal val DevicePreferenceNamespaces: Set<String> = linkedSetOf(
    SidebarsStorageNamespace,
    PreviewModeStorageNamespace,
)

/** Legacy namespaces previously stored under `LocalStorageScope.Device` before Backend(b) scoping. */
internal val LegacyDeviceBusinessNamespaces: Set<String> = linkedSetOf(
    DraftsStorageNamespace,
    TabsStorageNamespace,
)

private val PersistenceJson: Json = Json {
    encodeDefaults = true
    ignoreUnknownKeys = false
}

internal fun validBackendStorageScope(backendInstanceId: String?): LocalStorageScope.Backend? =
    backendInstanceId
        ?.takeIf { BackendInstanceIdPattern.matches(it) }
        ?.let { LocalStorageScope.Backend(it) }

internal fun agentDraftStorageKey(agentId: AgentId): String = "agent:${agentId.value}"

private fun persistenceKeyHash(input: String): String =
    SHA256().digest(input.encodeToByteArray()).toHexString()

internal fun recentDirsStorageKey(environmentId: String): String =
    "env:${persistenceKeyHash(environmentId.trim())}"

internal fun envFileFoldsStorageKey(root: EnvironmentFilesRootKey): String =
    "root:${persistenceKeyHash("${root.environmentId}\u0000${root.rootDirectory}")}"

internal data class PersistedRecentDirsEntry(
    val environmentId: String,
    val directories: List<String>,
)

internal data class PersistedEnvFileFoldsEntry(
    val root: EnvironmentFilesRootKey,
    val expanded: List<String>,
)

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

/** Forward-compatible decode outcome for versioned JSON envelopes (`v = 1`). */
internal sealed interface VersionedSnapshotDecodeResult<out T> {
    data class Valid<T>(val value: T) : VersionedSnapshotDecodeResult<T>
    data class UnsupportedVersion(val version: Int) : VersionedSnapshotDecodeResult<Nothing>
    data object Corrupted : VersionedSnapshotDecodeResult<Nothing>
}

/**
 * Unwraps a decoded versioned snapshot while preserving the existing per-record warnings.
 *
 * @return the decoded value for [VersionedSnapshotDecodeResult.Valid], or `null` when this read
 *   has no recoverable value because the stored version is unsupported or the record is corrupted.
 */
private fun <T> versionedSnapshotValueOrNull(
    decoded: VersionedSnapshotDecodeResult<T>,
    diagnosticLabel: String,
    logWarning: (String) -> Unit,
): T? = when (decoded) {
    is VersionedSnapshotDecodeResult.Valid -> decoded.value
    is VersionedSnapshotDecodeResult.UnsupportedVersion -> {
        logWarning(
            "Skipping persisted $diagnosticLabel with unsupported future version ${decoded.version}; preserving stored record.",
        )
        null
    }
    VersionedSnapshotDecodeResult.Corrupted -> {
        logWarning("Ignoring corrupted persisted $diagnosticLabel.")
        null
    }
}

internal fun <T> decodeVersionedJsonSnapshot(
    raw: String,
    currentVersion: Int,
    decodeBody: (JsonObject) -> T?,
): VersionedSnapshotDecodeResult<T> {
    val parsed = try {
        Json.parseToJsonElement(raw)
    } catch (_: Exception) {
        return VersionedSnapshotDecodeResult.Corrupted
    }
    val obj = parsed as? JsonObject ?: return VersionedSnapshotDecodeResult.Corrupted
    val versionPrimitive = obj["v"] as? JsonPrimitive ?: return VersionedSnapshotDecodeResult.Corrupted
    if (versionPrimitive.isString) return VersionedSnapshotDecodeResult.Corrupted
    val version = versionPrimitive.intOrNull ?: return VersionedSnapshotDecodeResult.Corrupted
    if (version > currentVersion) {
        return VersionedSnapshotDecodeResult.UnsupportedVersion(version)
    }
    if (version != currentVersion) {
        return VersionedSnapshotDecodeResult.Corrupted
    }
    val decoded = try {
        decodeBody(obj)
    } catch (_: Exception) {
        null
    } ?: return VersionedSnapshotDecodeResult.Corrupted
    return VersionedSnapshotDecodeResult.Valid(decoded)
}

private class TrackedComposerRecord(
    val key: String,
    val composer: ComposerViewModel,
    var restoring: Boolean = true,
    var observed: String? = null,
)

private fun String.draftProjection(): String = if (isBlank()) "" else this

private open class PendingWrite {
    var debounce: Job? = null
    var attempting = false
    var retryOnly = false
}

private class PendingDraftWrite(val tracked: TrackedComposerRecord, val text: String) : PendingWrite()
private class PendingTabsWrite(val observer: Any, val snapshot: PersistedTabsSnapshot) : PendingWrite()

private data class LiveDraft(
    val composer: ComposerViewModel,
    val revision: Long,
    val text: String,
    val tracked: TrackedComposerRecord?,
    val restoring: Boolean,
) {
    val required: Boolean get() = revision != 0L || text.isNotEmpty()
}

private data class LiveWorkspace(
    val drafts: Map<String, LiveDraft>,
    val navigation: PersistedTabsSnapshot,
    val requireTabs: Boolean,
    val observer: Any,
    val epoch: Long,
)

// While clear waits for the I/O locks, the first collection of a sampled projection
// belongs to the old batch too. A different projection ends that opportunity.
private class ClearSample(
    val drafts: MutableMap<String, LiveDraft>,
    var navigation: PersistedTabsSnapshot?,
    val slots: MutableSet<PendingWrite>,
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

internal fun decodeTabsSnapshot(raw: String): VersionedSnapshotDecodeResult<PersistedTabsSnapshot> =
    decodeVersionedJsonSnapshot(raw, TabsSnapshotVersion) { obj ->
        val tabsArray = obj["tabs"] as? JsonArray ?: return@decodeVersionedJsonSnapshot null
        val tabs = mutableListOf<AgentId>()
        for (element in tabsArray) {
            val id = (element as? JsonPrimitive)?.takeIf { !it.isString }?.intOrNull
                ?: return@decodeVersionedJsonSnapshot null
            if (id < 0) return@decodeVersionedJsonSnapshot null
            tabs += AgentId(id)
        }
        val selectedElement = obj["selected"]
        val selected = when (selectedElement) {
            null, JsonNull -> null
            is JsonPrimitive -> {
                if (selectedElement.isString) return@decodeVersionedJsonSnapshot null
                val id = selectedElement.intOrNull ?: return@decodeVersionedJsonSnapshot null
                if (id < 0) return@decodeVersionedJsonSnapshot null
                AgentId(id)
            }
            else -> return@decodeVersionedJsonSnapshot null
        }
        boundPersistedTabs(tabs, selected)
    }

internal fun encodeSidebarsSnapshot(seed: SidebarLocalSeed): String = buildJsonObject {
    put("v", SidebarsSnapshotVersion)
    put("activeLeft", seed.activeLeft?.name)
    put("activeRight", seed.activeRight?.name)
    put("leftColumns", seed.leftColumns)
    put("rightColumns", seed.rightColumns)
}.toString()

internal fun decodeSidebarsSnapshot(raw: String): VersionedSnapshotDecodeResult<SidebarLocalSeed> =
    decodeVersionedJsonSnapshot(raw, SidebarsSnapshotVersion) { obj ->
        fun parseToolWindow(key: String, expectedSide: ToolWindowSide): Pair<Boolean, ToolWindowId?> {
            val element = obj[key]
            if (element == null || element is JsonNull) return true to null
            val primitive = element as? JsonPrimitive ?: return false to null
            if (!primitive.isString) return false to null
            val parsed = ToolWindowId.entries.firstOrNull { it.name == primitive.content }
                ?: return false to null
            if (parsed.side != expectedSide) return false to null
            return true to parsed
        }

        fun parseColumns(key: String): Pair<Boolean, Double?> {
            val element = obj[key]
            if (element == null || element is JsonNull) return true to null
            val primitive = element as? JsonPrimitive ?: return false to null
            if (primitive.isString) return false to null
            val value = primitive.doubleOrNull ?: return false to null
            if (!value.isFinite() || value < 0.0) return false to null
            return true to value
        }

        val (leftOk, activeLeft) = parseToolWindow("activeLeft", ToolWindowSide.Left)
        val (rightOk, activeRight) = parseToolWindow("activeRight", ToolWindowSide.Right)
        val (leftColOk, leftColumns) = parseColumns("leftColumns")
        val (rightColOk, rightColumns) = parseColumns("rightColumns")
        if (!leftOk || !rightOk || !leftColOk || !rightColOk) return@decodeVersionedJsonSnapshot null
        SidebarLocalSeed(
            activeLeft = activeLeft,
            activeRight = activeRight,
            leftColumns = leftColumns,
            rightColumns = rightColumns,
        )
    }

internal fun encodeDocumentPreviewModeSnapshot(mode: DocumentPreviewMode): String = buildJsonObject {
    put("v", PreviewModeSnapshotVersion)
    put("mode", mode.name)
}.toString()

internal fun decodeDocumentPreviewModeSnapshot(raw: String): VersionedSnapshotDecodeResult<DocumentPreviewMode> =
    decodeVersionedJsonSnapshot(raw, PreviewModeSnapshotVersion) { obj ->
        val primitive = obj["mode"] as? JsonPrimitive ?: return@decodeVersionedJsonSnapshot null
        if (!primitive.isString) return@decodeVersionedJsonSnapshot null
        DocumentPreviewMode.entries.firstOrNull { it.name == primitive.content }
    }

internal fun encodeNewSessionOverridesSnapshot(overrides: NewSessionLocalOverrides): String = buildJsonObject {
    put("v", NewSessionOverrideSnapshotVersion)
    overrides.explicitLocation?.let { location ->
        put("explicitLocation", PersistenceJson.encodeToJsonElement(AgentCwd.serializer(), location))
    }
    overrides.providerOverride?.let { provider ->
        put("providerOverride", PersistenceJson.encodeToJsonElement(AgentProviderSelection.serializer(), provider))
    }
}.toString()

internal fun decodeNewSessionOverridesSnapshot(raw: String): VersionedSnapshotDecodeResult<NewSessionLocalOverrides> =
    decodeVersionedJsonSnapshot(raw, NewSessionOverrideSnapshotVersion) { obj ->
        val explicitLocation = when (val element = obj["explicitLocation"]) {
            null, JsonNull -> null
            else -> PersistenceJson.decodeFromJsonElement(AgentCwd.serializer(), element)
        }
        val providerOverride = when (val element = obj["providerOverride"]) {
            null, JsonNull -> null
            else -> PersistenceJson.decodeFromJsonElement(AgentProviderSelection.serializer(), element)
        }
        NewSessionLocalOverrides(
            explicitLocation = explicitLocation,
            providerOverride = providerOverride,
        )
    }

internal fun encodeSessionCatalogFoldsSnapshot(folds: SessionCatalogManualFolds): String = buildJsonObject {
    put("v", CatalogFoldsSnapshotVersion)
    putJsonArray("environments") {
        for ((envId, expanded) in folds.manualEnvironmentExpansion) {
            if (envId.isBlank()) continue
            add(buildJsonObject {
                put("environmentId", envId)
                put("expanded", expanded)
            })
        }
    }
    putJsonArray("groups") {
        for ((key, expanded) in folds.manualExpansion) {
            if (!key.isValid()) continue
            add(buildJsonObject {
                put("environmentId", key.environmentId)
                if (key.cwd == null) put("cwd", JsonNull) else put("cwd", key.cwd)
                put("expanded", expanded)
            })
        }
    }
}.toString()

internal fun decodeSessionCatalogFoldsSnapshot(raw: String): VersionedSnapshotDecodeResult<SessionCatalogManualFolds> =
    decodeVersionedJsonSnapshot(raw, CatalogFoldsSnapshotVersion) { obj ->
        val envArray = obj["environments"] as? JsonArray ?: return@decodeVersionedJsonSnapshot null
        val groupsArray = obj["groups"] as? JsonArray ?: return@decodeVersionedJsonSnapshot null
        val environments = linkedMapOf<String, Boolean>()
        for (element in envArray) {
            val item = element as? JsonObject ?: return@decodeVersionedJsonSnapshot null
            val envId = (item["environmentId"] as? JsonPrimitive)?.takeIf { it.isString }?.content
                ?.takeIf(String::isNotBlank) ?: return@decodeVersionedJsonSnapshot null
            val expanded = (item["expanded"] as? JsonPrimitive)?.takeIf { !it.isString }?.booleanOrNull
                ?: return@decodeVersionedJsonSnapshot null
            environments[envId] = expanded
        }
        val groups = linkedMapOf<SessionGroupKey, Boolean>()
        for (element in groupsArray) {
            val item = element as? JsonObject ?: return@decodeVersionedJsonSnapshot null
            val envId = (item["environmentId"] as? JsonPrimitive)?.takeIf { it.isString }?.content
                ?: return@decodeVersionedJsonSnapshot null
            val cwdElement = item["cwd"]
            val cwd = when (cwdElement) {
                null, JsonNull -> null
                is JsonPrimitive -> {
                    if (!cwdElement.isString) return@decodeVersionedJsonSnapshot null
                    cwdElement.content
                }
                else -> return@decodeVersionedJsonSnapshot null
            }
            val expanded = (item["expanded"] as? JsonPrimitive)?.takeIf { !it.isString }?.booleanOrNull
                ?: return@decodeVersionedJsonSnapshot null
            val key = SessionGroupKey(envId, cwd)
            if (!key.isValid()) return@decodeVersionedJsonSnapshot null
            groups[key] = expanded
        }
        SessionCatalogManualFolds(
            manualEnvironmentExpansion = environments,
            manualExpansion = groups,
        )
    }

internal fun encodeTasksCatalogFoldsSnapshot(folds: TasksCatalogManualFolds): String = buildJsonObject {
    put("v", CatalogFoldsSnapshotVersion)
    putJsonArray("environments") {
        for ((key, expanded) in folds.manualEnvironmentExpansion) {
            add(buildJsonObject {
                put("status", key.status.name)
                put("environmentId", key.environmentId)
                put("expanded", expanded)
            })
        }
    }
}.toString()

internal fun decodeTasksCatalogFoldsSnapshot(raw: String): VersionedSnapshotDecodeResult<TasksCatalogManualFolds> =
    decodeVersionedJsonSnapshot(raw, CatalogFoldsSnapshotVersion) { obj ->
        val envArray = obj["environments"] as? JsonArray ?: return@decodeVersionedJsonSnapshot null
        val environments = linkedMapOf<TaskEnvironmentKey, Boolean>()
        for (element in envArray) {
            val item = element as? JsonObject ?: return@decodeVersionedJsonSnapshot null
            val statusName = (item["status"] as? JsonPrimitive)?.takeIf { it.isString }?.content
                ?: return@decodeVersionedJsonSnapshot null
            if (statusName == "AwaitingEvent") continue
            val status = TaskSessionStatus.entries.firstOrNull { it.name == statusName }
                ?: return@decodeVersionedJsonSnapshot null
            val envId = (item["environmentId"] as? JsonPrimitive)?.takeIf { it.isString }?.content
                ?: return@decodeVersionedJsonSnapshot null
            val expanded = (item["expanded"] as? JsonPrimitive)?.takeIf { !it.isString }?.booleanOrNull
                ?: return@decodeVersionedJsonSnapshot null
            environments[TaskEnvironmentKey(status, envId)] = expanded
        }
        TasksCatalogManualFolds(manualEnvironmentExpansion = environments)
    }

internal fun encodeSchedulesCatalogFoldsSnapshot(folds: SchedulesCatalogManualFolds): String = buildJsonObject {
    put("v", CatalogFoldsSnapshotVersion)
    putJsonArray("collapsedSessions") {
        for (id in folds.collapsedSessions) {
            if (id.value >= 0) add(id.value)
        }
    }
}.toString()

internal fun decodeSchedulesCatalogFoldsSnapshot(raw: String): VersionedSnapshotDecodeResult<SchedulesCatalogManualFolds> =
    decodeVersionedJsonSnapshot(raw, CatalogFoldsSnapshotVersion) { obj ->
        val sessionsArray = obj["collapsedSessions"] as? JsonArray ?: return@decodeVersionedJsonSnapshot null
        val collapsed = linkedSetOf<AgentId>()
        for (element in sessionsArray) {
            val id = (element as? JsonPrimitive)?.takeIf { !it.isString }?.intOrNull
                ?: return@decodeVersionedJsonSnapshot null
            if (id < 0) return@decodeVersionedJsonSnapshot null
            collapsed += AgentId(id)
        }
        SchedulesCatalogManualFolds(collapsedSessions = collapsed)
    }

internal fun encodeSubagentsFoldsSnapshot(folds: SubagentsSidebarManualFolds): String = buildJsonObject {
    put("v", CatalogFoldsSnapshotVersion)
    putJsonArray("collapsedEnvironments") {
        for (key in folds.collapsedEnvironments) {
            add(buildJsonObject {
                put("status", key.status.name)
                put("environmentId", key.environmentId)
            })
        }
    }
}.toString()

internal fun decodeSubagentsFoldsSnapshot(raw: String): VersionedSnapshotDecodeResult<SubagentsSidebarManualFolds> =
    decodeVersionedJsonSnapshot(raw, CatalogFoldsSnapshotVersion) { obj ->
        val envArray = obj["collapsedEnvironments"] as? JsonArray ?: return@decodeVersionedJsonSnapshot null
        val collapsed = linkedSetOf<TaskEnvironmentKey>()
        for (element in envArray) {
            val item = element as? JsonObject ?: return@decodeVersionedJsonSnapshot null
            val statusName = (item["status"] as? JsonPrimitive)?.takeIf { it.isString }?.content
                ?: return@decodeVersionedJsonSnapshot null
            if (statusName == "AwaitingEvent") continue
            val status = TaskSessionStatus.entries.firstOrNull { it.name == statusName }
                ?: return@decodeVersionedJsonSnapshot null
            val envId = (item["environmentId"] as? JsonPrimitive)?.takeIf { it.isString }?.content
                ?: return@decodeVersionedJsonSnapshot null
            collapsed += TaskEnvironmentKey(status, envId)
        }
        SubagentsSidebarManualFolds(collapsedEnvironments = collapsed)
    }

private class CatalogFoldsPersistenceSpec<T>(
    val storageKey: String,
    val diagnosticLabel: String,
    val decode: (String) -> VersionedSnapshotDecodeResult<T>,
    val encode: (T) -> String,
    val isEmpty: (T) -> Boolean,
)

private val SessionCatalogFoldsSpec = CatalogFoldsPersistenceSpec(
    storageKey = SessionCatalogFoldsStorageKey,
    diagnosticLabel = "session catalog folds",
    decode = ::decodeSessionCatalogFoldsSnapshot,
    encode = ::encodeSessionCatalogFoldsSnapshot,
    isEmpty = SessionCatalogManualFolds::isEmpty,
)

private val TasksCatalogFoldsSpec = CatalogFoldsPersistenceSpec(
    storageKey = TasksCatalogFoldsStorageKey,
    diagnosticLabel = "tasks catalog folds",
    decode = ::decodeTasksCatalogFoldsSnapshot,
    encode = ::encodeTasksCatalogFoldsSnapshot,
    isEmpty = TasksCatalogManualFolds::isEmpty,
)

private val SchedulesCatalogFoldsSpec = CatalogFoldsPersistenceSpec(
    storageKey = SchedulesCatalogFoldsStorageKey,
    diagnosticLabel = "schedules catalog folds",
    decode = ::decodeSchedulesCatalogFoldsSnapshot,
    encode = ::encodeSchedulesCatalogFoldsSnapshot,
    isEmpty = SchedulesCatalogManualFolds::isEmpty,
)

private val SubagentsCatalogFoldsSpec = CatalogFoldsPersistenceSpec(
    storageKey = SubagentsCatalogFoldsStorageKey,
    diagnosticLabel = "subagents folds",
    decode = ::decodeSubagentsFoldsSnapshot,
    encode = ::encodeSubagentsFoldsSnapshot,
    isEmpty = SubagentsSidebarManualFolds::isEmpty,
)

private fun <T> decodeNonEmptyCatalogFolds(
    raw: String,
    spec: CatalogFoldsPersistenceSpec<T>,
    logWarning: (String) -> Unit,
): T? = versionedSnapshotValueOrNull(
    decoded = spec.decode(raw),
    diagnosticLabel = spec.diagnosticLabel,
    logWarning = logWarning,
)?.takeUnless(spec.isEmpty)

internal fun encodeRecentDirsSnapshot(
    environmentId: String,
    directories: List<String>,
): String {
    return buildJsonObject {
        put("v", RecentDirsSnapshotVersion)
        put("environmentId", environmentId.trim())
        putJsonArray("directories") {
            directories.forEach { add(it) }
        }
    }.toString()
}

internal fun decodeRecentDirsSnapshot(raw: String): VersionedSnapshotDecodeResult<PersistedRecentDirsEntry> =
    decodeVersionedJsonSnapshot(raw, RecentDirsSnapshotVersion) { obj ->
        val envId = (obj["environmentId"] as? JsonPrimitive)?.takeIf { it.isString }?.content
            ?.trim()?.takeIf(String::isNotEmpty) ?: return@decodeVersionedJsonSnapshot null
        val dirsArray = obj["directories"] as? JsonArray ?: return@decodeVersionedJsonSnapshot null
        val dirs = mutableListOf<String>()
        for (element in dirsArray) {
            val path = (element as? JsonPrimitive)?.takeIf { it.isString }?.content
                ?: return@decodeVersionedJsonSnapshot null
            if (!isValidRecentDirectoryPath(path)) return@decodeVersionedJsonSnapshot null
            dirs += path
        }
        PersistedRecentDirsEntry(
            environmentId = envId,
            directories = boundRecentDirectories(dirs, DefaultMaxRecentDirectoriesPerEnvironment),
        )
    }

internal fun encodeEnvFileFoldsSnapshot(
    root: EnvironmentFilesRootKey,
    expanded: List<String>,
): String = buildJsonObject {
    put("v", EnvFileFoldsSnapshotVersion)
    put("environmentId", root.environmentId)
    put("rootDirectory", root.rootDirectory)
    putJsonArray("expanded") {
        expanded.forEach { add(it) }
    }
}.toString()

internal fun decodeEnvFileFoldsSnapshot(raw: String): VersionedSnapshotDecodeResult<PersistedEnvFileFoldsEntry> =
    decodeVersionedJsonSnapshot(raw, EnvFileFoldsSnapshotVersion) { obj ->
        val envId = (obj["environmentId"] as? JsonPrimitive)?.takeIf { it.isString }?.content
            ?: return@decodeVersionedJsonSnapshot null
        val rootDir = (obj["rootDirectory"] as? JsonPrimitive)?.takeIf { it.isString }?.content
            ?: return@decodeVersionedJsonSnapshot null
        val normalizedRoot = normalizeEnvironmentFilesRootKey(envId, rootDir)
            ?: return@decodeVersionedJsonSnapshot null
        val expandedArray = obj["expanded"] as? JsonArray ?: return@decodeVersionedJsonSnapshot null
        val expanded = mutableListOf<String>()
        for (element in expandedArray) {
            val path = (element as? JsonPrimitive)?.takeIf { it.isString }?.content
                ?: return@decodeVersionedJsonSnapshot null
            val normalizedPath = normalizeEnvironmentFileExpandedPath(normalizedRoot, path)
                ?: return@decodeVersionedJsonSnapshot null
            expanded += normalizedPath
        }
        PersistedEnvFileFoldsEntry(
            root = normalizedRoot,
            expanded = expanded.distinct().take(MaxPersistedEnvironmentFileExpandedPaths),
        )
    }

internal suspend fun preloadLocalWorkspaceSeed(
    store: ClientLocalStore,
    backendScope: LocalStorageScope.Backend,
    logWarning: (String) -> Unit = ::logBrowserPersistenceWarning,
): WorkspaceLocalSeed {
    suspend fun readNamespaceSafe(namespace: String): Map<String, String> = try {
        store.getNamespace(backendScope, namespace)
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (failure: Throwable) {
        currentCoroutineContext().ensureActive()
        logWarning("Could not preload local '$namespace' entries: ${failure.diagnosticSummary()}")
        emptyMap()
    }

    val foldsEntries = readNamespaceSafe(CatalogFoldsStorageNamespace)
    val sessionFolds = foldsEntries[SessionCatalogFoldsSpec.storageKey]?.let {
        decodeNonEmptyCatalogFolds(it, SessionCatalogFoldsSpec, logWarning)
    }
    val tasksFolds = foldsEntries[TasksCatalogFoldsSpec.storageKey]?.let {
        decodeNonEmptyCatalogFolds(it, TasksCatalogFoldsSpec, logWarning)
    }
    val schedulesFolds = foldsEntries[SchedulesCatalogFoldsSpec.storageKey]?.let {
        decodeNonEmptyCatalogFolds(it, SchedulesCatalogFoldsSpec, logWarning)
    }
    val subagentsFolds = foldsEntries[SubagentsCatalogFoldsSpec.storageKey]?.let {
        decodeNonEmptyCatalogFolds(it, SubagentsCatalogFoldsSpec, logWarning)
    }

    val recentDirsMap = decodeRecentDirsNamespace(readNamespaceSafe(RecentDirsStorageNamespace), logWarning)
    val envFileFoldsMap = decodeEnvFileFoldsNamespace(readNamespaceSafe(EnvFileFoldsStorageNamespace), logWarning)
    return WorkspaceLocalSeed(
        sessionCatalogFolds = sessionFolds,
        tasksCatalogFolds = tasksFolds,
        schedulesCatalogFolds = schedulesFolds,
        subagentsFolds = subagentsFolds,
        recentDirectories = recentDirsMap.takeIf { it.isNotEmpty() },
        environmentFileFolds = envFileFoldsMap.takeIf { it.isNotEmpty() },
    )
}

private fun decodeRecentDirsNamespace(
    entries: Map<String, String>,
    logWarning: (String) -> Unit,
): Map<String, List<String>> = buildMap {
    for ((key, raw) in entries) {
        val entry = versionedSnapshotValueOrNull(
            decoded = decodeRecentDirsSnapshot(raw),
            diagnosticLabel = "recent directories entry '$key'",
            logWarning = logWarning,
        )
        if (entry != null && recentDirsStorageKey(entry.environmentId) == key && entry.directories.isNotEmpty()) {
            put(entry.environmentId, entry.directories)
        }
    }
}

private fun decodeEnvFileFoldsNamespace(
    entries: Map<String, String>,
    logWarning: (String) -> Unit,
): Map<EnvironmentFilesRootKey, List<String>> = buildMap {
    for ((key, raw) in entries) {
        val entry = versionedSnapshotValueOrNull(
            decoded = decodeEnvFileFoldsSnapshot(raw),
            diagnosticLabel = "file-tree folds entry '$key'",
            logWarning = logWarning,
        )
        if (entry != null && envFileFoldsStorageKey(entry.root) == key && entry.expanded.isNotEmpty()) {
            put(entry.root, entry.expanded)
        }
    }
}

internal suspend fun preloadLocalSidebarSeed(
    store: ClientLocalStore,
    logWarning: (String) -> Unit = ::logBrowserPersistenceWarning,
): SidebarLocalSeed? {
    val raw = try {
        store.get(LocalStorageScope.Device, SidebarsStorageNamespace, SidebarsStorageKey)
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (failure: Throwable) {
        currentCoroutineContext().ensureActive()
        logWarning("Could not preload local sidebar layout: ${failure.diagnosticSummary()}")
        return null
    } ?: return null
    return versionedSnapshotValueOrNull(
        decoded = decodeSidebarsSnapshot(raw),
        diagnosticLabel = "sidebar layout",
        logWarning = logWarning,
    )
}

internal suspend fun clearAllBrowserLocalStorage(
    store: ClientLocalStore,
    backendScope: LocalStorageScope.Backend?,
): ClientLocalStoreDurability = store.clearNamespaces(
    buildMap {
        put(LocalStorageScope.Device, DevicePreferenceNamespaces + LegacyDeviceBusinessNamespaces)
        if (backendScope != null) put(backendScope, BackendBusinessNamespaces)
    },
)

/**
 * Reusable asynchronous non-blocking local persistence channel for UI preferences and workspace
 * continuity state (C2 P0 states and C3 P1 states). Writes through this channel NEVER participate
 * in [BrowserLocalPersistenceBarrier]'s SW reload/recovery flush barrier.
 */
internal class NonBlockingLocalPersistenceChannel(
    private val scope: CoroutineScope,
    private val store: ClientLocalStore,
    private val onDurability: (ClientLocalStoreDurability) -> Unit = {},
    private val logWarning: (String) -> Unit = ::logBrowserPersistenceWarning,
) {
    private class PendingEntry(
        val storageScope: LocalStorageScope,
        val namespace: String,
        val key: String,
        val encode: () -> String?,
        val job: Job,
    )

    private val ioMutex = Mutex()
    private val pendingEntries = mutableMapOf<String, PendingEntry>()
    private var closed = false

    suspend fun read(
        storageScope: LocalStorageScope?,
        namespace: String,
        key: String,
    ): String? {
        if (closed || storageScope == null) return null
        return try {
            store.get(storageScope, namespace, key)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: LocalStorageValidationException) {
            logWarning("Skipping non-blocking local read '$namespace/$key': ${failure.diagnosticSummary()}")
            null
        } catch (failure: LocalStorageIOException) {
            logWarning("Non-blocking local read unavailable for '$namespace/$key': ${failure.diagnosticSummary()}")
            null
        } catch (failure: Throwable) {
            currentCoroutineContext().ensureActive()
            logWarning("Unexpected non-blocking local read failure for '$namespace/$key': ${failure.diagnosticSummary()}")
            null
        }
    }

    suspend fun readNamespace(
        storageScope: LocalStorageScope?,
        namespace: String,
    ): Map<String, String> {
        if (closed || storageScope == null) return emptyMap()
        return try {
            store.getNamespace(storageScope, namespace)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: LocalStorageValidationException) {
            logWarning("Skipping non-blocking local namespace read '$namespace': ${failure.diagnosticSummary()}")
            emptyMap()
        } catch (failure: LocalStorageIOException) {
            logWarning("Non-blocking local namespace read unavailable for '$namespace': ${failure.diagnosticSummary()}")
            emptyMap()
        } catch (failure: Throwable) {
            currentCoroutineContext().ensureActive()
            logWarning("Unexpected non-blocking local namespace read failure for '$namespace': ${failure.diagnosticSummary()}")
            emptyMap()
        }
    }

    fun scheduleWrite(
        channelKey: String,
        storageScope: LocalStorageScope?,
        namespace: String,
        key: String,
        debounceMs: Long,
        encode: () -> String?,
    ) {
        if (closed || storageScope == null) return
        pendingEntries.remove(channelKey)?.job?.cancel()
        lateinit var entry: PendingEntry
        val writeJob = scope.launch(start = CoroutineStart.LAZY) {
            if (debounceMs > 0L) delay(debounceMs)
            writeNow(channelKey, entry, fromFlush = false)
        }
        entry = PendingEntry(storageScope, namespace, key, encode, writeJob)
        pendingEntries[channelKey] = entry
        writeJob.invokeOnCompletion {
            if (pendingEntries[channelKey] === entry) {
                pendingEntries.remove(channelKey)
            }
        }
        writeJob.start()
    }

    private suspend fun writeNow(channelKey: String, entry: PendingEntry, fromFlush: Boolean) {
        ioMutex.withLock {
            if (closed || pendingEntries[channelKey] !== entry) return
            pendingEntries.remove(channelKey)
            if (fromFlush) entry.job.cancel()
            val storageScope = entry.storageScope
            val namespace = entry.namespace
            val key = entry.key
            try {
                val payload = entry.encode()
                val durability = if (namespace == RecentDirsStorageNamespace) {
                    if (storageScope !is LocalStorageScope.Backend ||
                        !BackendInstanceIdPattern.matches(storageScope.backendKey)
                    ) {
                        logWarning("Skipping '$namespace/$key': invalid backend scope.")
                        return
                    }
                    writeVersionedLocked(entry, payload, ::decodeRecentDirsSnapshot) ?: return
                } else if (storageScope == LocalStorageScope.Device &&
                    namespace == PreviewModeStorageNamespace && key == PreviewModeStorageKey
                ) {
                    writeVersionedLocked(entry, payload, ::decodeDocumentPreviewModeSnapshot) ?: return
                } else if (payload == null) {
                    store.deleteWithDurability(storageScope, namespace, key)
                } else {
                    store.putWithDurability(storageScope, namespace, key, payload)
                }
                onDurability(durability)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: LocalStorageCapacityException) {
                logWarning("Non-blocking local write exceeded capacity for '$namespace/$key': ${failure.diagnosticSummary()}")
            } catch (failure: LocalStorageValidationException) {
                logWarning("Skipping non-blocking local write '$namespace/$key': ${failure.diagnosticSummary()}")
            } catch (failure: LocalStorageIOException) {
                logWarning("Non-blocking local write unavailable for '$namespace/$key': ${failure.diagnosticSummary()}")
            } catch (failure: Throwable) {
                currentCoroutineContext().ensureActive()
                logWarning("Unexpected non-blocking local write failure for '$namespace/$key': ${failure.diagnosticSummary()}")
            }
        }
    }

    private suspend fun writeVersionedLocked(
        entry: PendingEntry,
        payload: String?,
        decode: (String) -> VersionedSnapshotDecodeResult<*>,
    ): ClientLocalStoreDurability? {
        val storageScope = entry.storageScope
        val namespace = entry.namespace
        val key = entry.key
        val conditional = store as? ConditionalClientLocalStore
        if (conditional == null) {
            logWarning("Skipping '$namespace/$key': conditional writes unavailable.")
            return null
        }
        val expected = store.get(storageScope, namespace, key)
        currentCoroutineContext().ensureActive()
        if (closed) return null
        if (expected != null) {
            // The worker's UTF-8 decoder can strip one BOM. Rebinding a remaining BOM is ambiguous.
            if (expected.startsWith('\uFEFF')) {
                logWarning("Skipping '$namespace/$key': ambiguous leading BOM.")
                return null
            }
            val decoded = decode(expected)
            if (decoded is VersionedSnapshotDecodeResult.UnsupportedVersion) {
                logWarning("Preserving '$namespace/$key': unsupported version ${decoded.version}.")
                return null
            }
        }
        currentCoroutineContext().ensureActive()
        if (closed) return null
        val durability = conditional.compareAndSetWithDurability(
            storageScope, namespace, key, expected, payload,
        )
        if (durability == null) logWarning("Skipping '$namespace/$key': stored value changed.")
        return durability
    }

    /** Drains pending debounced non-blocking writes on page visibility/unload (never called by reload barrier). */
    suspend fun flushPendingNow() {
        if (closed) return
        for ((channelKey, entry) in pendingEntries.toList()) {
            writeNow(channelKey, entry, fromFlush = true)
        }
    }

    fun cancelPending() {
        val entries = pendingEntries.values.toList()
        pendingEntries.clear()
        entries.forEach { it.job.cancel() }
    }

    suspend fun <R> withIoExclusive(block: suspend () -> R): R {
        val entries = pendingEntries.toList()
        return ioMutex.withLock {
            for ((channelKey, entry) in entries) {
                if (pendingEntries[channelKey] === entry) {
                    pendingEntries.remove(channelKey)
                    entry.job.cancel()
                }
            }
            block()
        }
    }

    fun close() {
        closed = true
        cancelPending()
    }
}

internal class BrowserLocalPersistenceBarrier(
    val store: ClientLocalStore,
    val controller: BrowserLocalPersistenceController?,
    val backendScope: LocalStorageScope.Backend? = controller?.backendScope,
) {
    private var storeClosed = false

    fun start() {
        controller?.start()
    }

    fun launchFlushForRecovery(current: () -> Boolean): Deferred<BrowserPersistenceFlushResult>? =
        controller?.launchFlushPendingWithReceipt(current)

    suspend fun drainForExit() {
        if (!storeClosed) controller?.drainForExit()
    }

    suspend fun hasUnsentDrafts(): Boolean {
        if (storeClosed) return false
        return controller?.hasUnsentDrafts() ?: false
    }

    /**
     * Stops the persistence controller write loop and waits for any in-flight controller work to
     * finish, then clears all `Backend(b)` business namespaces while preserving `Device` UI preferences.
     */
    suspend fun stopControllerAndClearBackendData() {
        withContext(NonCancellable) {
            controller?.closeAndJoin()
            if (!storeClosed && backendScope != null) {
                when (store.clearNamespaces(mapOf(backendScope to BackendBusinessNamespaces))) {
                    ClientLocalStoreDurability.Persistent -> Unit
                    ClientLocalStoreDurability.InMemory -> logBrowserPersistenceWarning(
                        "Sign-out cleared only the current in-memory backend copy. Persistent records may remain.",
                    )
                    ClientLocalStoreDurability.Unknown -> logBrowserPersistenceWarning(
                        "Sign-out could not confirm that backend records were cleared from persistent storage.",
                    )
                }
            }
        }
    }

    /**
     * Targets Device preferences and legacy Device records, plus current-backend records when
     * the backend scope is valid. Does not change cloud state.
     */
    suspend fun clearAllLocalBrowserData(): ClientLocalStoreDurability {
        check(!storeClosed) { "Local browser storage is closed." }
        val activeController = controller
        return if (activeController != null) {
            activeController.clearAllLocalBrowserData()
        } else {
            clearAllBrowserLocalStorage(store, backendScope)
        }
    }

    suspend fun closeAndAwait() {
        withContext(NonCancellable) {
            var closeFailure: Throwable? = null
            try {
                controller?.closeAndJoin()
            } catch (failure: Throwable) {
                closeFailure = failure
                throw failure
            } finally {
                try {
                    closeStoreOnce()
                } catch (storeFailure: Throwable) {
                    val existing = closeFailure
                    if (existing != null) {
                        if (existing !== storeFailure) {
                            existing.addSuppressed(storeFailure)
                        }
                    } else {
                        throw storeFailure
                    }
                }
            }
        }
    }

    private suspend fun closeStoreOnce() {
        storeClosed = true
        store.closeAsync()
    }
}

internal class BrowserLocalPersistenceController(
    scope: CoroutineScope,
    private val viewModel: ApplicationViewModel,
    private val store: ClientLocalStore,
    backendInstanceId: String? = null,
    private val sidebarSettings: SidebarSettingsViewModel? = null,
    private val preloadedSidebarSeed: SidebarLocalSeed? = null,
    private val preloadedWorkspaceSeed: WorkspaceLocalSeed? = null,
    private val toastHost: FrontendToastHost? = viewModel.toastHost,
    private val nowMs: () -> Long = { Clock.System.now().toEpochMilliseconds() },
    private val draftDebounceMs: Long = DefaultDraftDebounceMs,
    private val tabsDebounceMs: Long = DefaultTabsDebounceMs,
    private val preferenceDebounceMs: Long = DefaultPreferenceDebounceMs,
    private val registerPageFlush: ((() -> Unit) -> AutoCloseable)? = null,
    private val registerBeforePageHideFlush: (((() -> Promise<JsAny?>)) -> AutoCloseable)? = null,
    private val registerPageHide: ((() -> Unit) -> AutoCloseable)? = null,
    private val logWarning: (String) -> Unit = ::logBrowserPersistenceWarning,
) : AutoCloseable {
    internal val backendScope: LocalStorageScope.Backend? = validBackendStorageScope(backendInstanceId)

    private val exceptionHandler = CoroutineExceptionHandler { _, throwable ->
        if (throwable !is CancellationException) {
            logWarning("Browser local persistence error: ${throwable.diagnosticSummary()}")
        }
    }
    // Detach from composition Job so teardown flush runs before observers cancel;
    // withWorkspace owns cancellation and join via barrier.closeAndAwait().
    private val controllerJob = SupervisorJob()
    private val controllerScope = CoroutineScope(scope.coroutineContext.minusKey(Job) + controllerJob + exceptionHandler)
    private val draftIoMutex = Mutex()
    private val tabsIoMutex = Mutex()
    private val flushMutex = Mutex()
    private val migrationReady = CompletableDeferred<Unit>()
    private val emittedWarningNotices = mutableSetOf<String>()

    /** Reusable non-blocking channel exposed for P0 preferences and future C3 continuity state. */
    internal val nonBlockingChannel: NonBlockingLocalPersistenceChannel = NonBlockingLocalPersistenceChannel(
        scope = controllerScope,
        store = store,
        onDurability = ::observeDurability,
        logWarning = logWarning,
    )

    private val pendingDrafts = mutableMapOf<String, PendingDraftWrite>()
    private val trackedComposers = mutableMapOf<String, TrackedComposerRecord>()
    private var pendingTabsFlush: PendingTabsWrite? = null
    private var tabsDirtiedOrNonEmpty = false
    private var tabsRestoreCompleted = false
    private var tabsObserver: Any? = null
    private var observedTabs: PersistedTabsSnapshot? = null
    private var sampling: ClearSample? = null
    private val clearedDrafts = mutableMapOf<String, LiveDraft>()
    private var clearedTabs: PersistedTabsSnapshot? = null
    private var drainFailed = false
    private val lastScheduledRecentDirs = mutableMapOf<String, List<String>>()
    private var lastScheduledEnvFileFolds: Map<EnvironmentFilesRootKey, List<String>> = emptyMap()
    private var sessionDurabilityInvalidatedByPageHide = false
    private var pageHideEpoch: Long = 0L
    private var pageHideFlushActive: Boolean = false
    /** @property restoreWindow `null` while inside the clear critical section. */
    private var restoreWindow: Any? = Any()
    private var pageFlushRegistration: AutoCloseable? = null
    private var beforePageHideFlushRegistration: AutoCloseable? = null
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
        val effectiveBeforePageHideRegistrar = registerBeforePageHideFlush
            ?: if (registerPageFlush == ::registerBrowserPageFlush) ::registerBrowserSqliteBeforePageHideFlush else null
        beforePageHideFlushRegistration = try {
            effectiveBeforePageHideRegistrar?.invoke(::schedulePageHideFlushPromise)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Throwable) {
            logWarning("Failed to register SQLite pagehide flush coordinator: ${failure.diagnosticSummary()}")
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

        // Probe initial store durability once so :memory: fallback surfaces a clear one-time notice immediately.
        controllerScope.launch {
            val durability = try {
                store.probeDurability(LocalStorageScope.Device, SidebarsStorageNamespace, SidebarsStorageKey)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Throwable) {
                ClientLocalStoreDurability.Unknown
            }
            if (!closed) observeDurability(durability)
        }

        // Device-scoped P0 UI preferences (non-blocking; never enter BrowserLocalPersistenceBarrier).
        if (sidebarSettings != null) {
            controllerScope.launch {
                restoreAndObserveSidebars(sidebarSettings)
            }
        }
        val previewViewModel = viewModel.environmentPreview
        if (previewViewModel != null) {
            controllerScope.launch {
                restoreAndObserveDocumentPreviewMode(previewViewModel)
            }
        }

        // Backend(b)-scoped business persistence (fail-closed when backendScope is absent/invalid).
        val activeBackendScope = backendScope
        if (activeBackendScope == null) {
            logWarning(
                "Client local backend persistence disabled (missing or invalid backend_instance_id); fail-closed without falling back to Device scope.",
            )
            migrationReady.complete(Unit)
            tabsRestoreCompleted = true
            return
        }

        controllerScope.launch {
            try {
                migrateLegacyDeviceBusinessData(activeBackendScope)
            } finally {
                migrationReady.complete(Unit)
            }
        }
        controllerScope.launch {
            migrationReady.await()
            if (!closed) observeComposer(activeBackendScope, NewSessionDraftKey, viewModel.newSession.composer)
        }
        controllerScope.launch {
            migrationReady.await()
            if (!closed) observeTabComposers(activeBackendScope)
        }
        val initialNavigation = viewModel.navigation.value
        controllerScope.launch {
            migrationReady.await()
            if (closed) return@launch
            val initialPersisted = restoreOpenTabs(activeBackendScope, initialNavigation)
            tabsRestoreCompleted = true
            observeNavigationForTabsPersistence(initialPersisted)
        }
        controllerScope.launch {
            migrationReady.await()
            if (!closed) restoreAndObserveNewSessionOverrides(activeBackendScope)
        }
        viewModel.sessionCatalog?.let { catalog ->
            startCatalogFoldsObserver(
                activeBackendScope = activeBackendScope,
                spec = SessionCatalogFoldsSpec,
                manualFolds = catalog.localFoldsPersistence,
            ) { catalog.restoreManualFolds(it, onlyIfUntouched = true) }
        }
        viewModel.tasksCatalog?.let { catalog ->
            startCatalogFoldsObserver(
                activeBackendScope = activeBackendScope,
                spec = TasksCatalogFoldsSpec,
                manualFolds = catalog.localFoldsPersistence,
            ) { catalog.restoreManualFolds(it, onlyIfUntouched = true) }
        }
        viewModel.schedulesCatalog?.let { catalog ->
            startCatalogFoldsObserver(
                activeBackendScope = activeBackendScope,
                spec = SchedulesCatalogFoldsSpec,
                manualFolds = catalog.localFoldsPersistence,
            ) { catalog.restoreManualFolds(it, onlyIfUntouched = true) }
        }
        viewModel.subagentsSidebar?.let { sidebar ->
            startCatalogFoldsObserver(
                activeBackendScope = activeBackendScope,
                spec = SubagentsCatalogFoldsSpec,
                manualFolds = sidebar.localFoldsPersistence,
            ) { sidebar.restoreManualFolds(it, onlyIfUntouched = true) }
        }
        viewModel.recentDirectories?.let { registry ->
            controllerScope.launch {
                migrationReady.await()
                if (!closed) restoreAndObserveRecentDirectories(activeBackendScope, registry)
            }
        }
        viewModel.environmentFiles?.let { files ->
            controllerScope.launch {
                migrationReady.await()
                if (!closed) restoreAndObserveEnvironmentFileFolds(activeBackendScope, files)
            }
        }
    }

    internal fun onPageHide() {
        if (closed) return
        pageHideEpoch++
        sessionDurabilityInvalidatedByPageHide = true
    }

    internal suspend fun hasUnsentDrafts(): Boolean {
        val liveComposers = collectLiveActiveComposers()
        for ((_, composer) in liveComposers) {
            val state = composer.state.value
            if (state.lifecycle == ComposerLifecycle.Open && state.text.isNotBlank()) return true
        }
        val activeBackendScope = backendScope ?: return false
        val persistedEntries = try {
            store.getNamespace(activeBackendScope, DraftsStorageNamespace)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Throwable) {
            currentCoroutineContext().ensureActive()
            logWarning("Could not inspect stored drafts before sign-out: ${failure.diagnosticSummary()}")
            return false
        }
        return persistedEntries.values.any { raw ->
            decodeDraftEnvelope(raw).text.isNotBlank()
        }
    }

    private suspend fun migrateLegacyDeviceBusinessData(backend: LocalStorageScope.Backend) {
        for (namespace in LegacyDeviceBusinessNamespaces) {
            currentCoroutineContext().ensureActive()
            val durability = try {
                store.moveDeviceNamespaceIfBackendEmpty(backend, namespace)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Throwable) {
                currentCoroutineContext().ensureActive()
                logWarning("Could not confirm legacy '$namespace' migration: ${failure.diagnosticSummary()}")
                continue
            }
            currentCoroutineContext().ensureActive()
            try {
                if (!closed) observeDurability(durability)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Throwable) {
                currentCoroutineContext().ensureActive()
                logWarning("Failed to report storage durability for '$namespace': ${failure.diagnosticSummary()}")
            }
        }
    }

    internal suspend fun clearAllLocalBrowserData(): ClientLocalStoreDurability {
        return flushMutex.withLock {
            val sample = ClearSample(
                sampleDrafts().toMutableMap(), currentNavigationSnapshot(),
                mutableSetOf<PendingWrite>().apply {
                    addAll(pendingDrafts.values)
                    pendingTabsFlush?.let { add(it) }
                },
            )
            sampling = sample
            try {
                draftIoMutex.withLock {
                    tabsIoMutex.withLock {
                        // Align both manual-snapshot baselines right before withIoExclusive samples pending
                        // writes (before awaiting ioMutex). Keep this suspension-free and do not schedule here.
                        reconcileRecentDirectories(
                            touchedByEnv = viewModel.recentDirectories?.localPersistenceState?.value.orEmpty(),
                            onChanged = { _, _ -> },
                        )
                        lastScheduledEnvFileFolds =
                            viewModel.environmentFiles?.localExpandedPersistence?.value.orEmpty()
                        nonBlockingChannel.withIoExclusive {
                            sampling = null
                            for (slot in sample.slots) {
                                if (slot is PendingDraftWrite && pendingDrafts[slot.tracked.key] === slot) {
                                    pendingDrafts.remove(slot.tracked.key)
                                    slot.debounce?.cancel()
                                } else if (pendingTabsFlush === slot) {
                                    pendingTabsFlush = null
                                    slot.debounce?.cancel()
                                }
                            }
                            clearedDrafts.clear()
                            for ((key, draft) in sample.drafts) {
                                val tracked = trackedComposers[key]
                                if (tracked == null || tracked.composer !== draft.composer ||
                                    tracked.observed != draft.text.draftProjection()
                                ) clearedDrafts[key] = draft
                            }
                            clearedTabs = sample.navigation?.takeUnless { it == observedTabs }
                            if (sample.navigation?.tabs?.isNotEmpty() == true) tabsDirtiedOrNonEmpty = true
                            restoreWindow = null
                            try {
                                clearAllBrowserLocalStorage(store, backendScope)
                            } finally {
                                restoreWindow = Any()
                            }
                        }
                    }
                }
            } finally {
                sampling = null
            }
        }
    }

    internal suspend fun flushPending() {
        if (closed) return
        drainForExit()
        if (!closed) nonBlockingChannel.flushPendingNow()
    }

    internal suspend fun drainForExit() {
        if (!closed && started && backendScope != null && migrationReady.isCompleted) {
            flushMutex.withLock { drainLocked() }
        }
    }

    private suspend fun drainLocked() {
        drainFailed = false
        val drafts = pendingDrafts.values.filterNot { it.attempting }.map { it to it.retryOnly }
        val tabs = pendingTabsFlush?.takeUnless { it.attempting }
        val retryTabs = tabs?.retryOnly == true
        for ((draft, retry) in drafts) commitDraftIfCurrent(draft, retry)
        if (tabs != null && tabsRestoreCompleted) commitTabsIfCurrent(tabs, retryTabs)
        draftIoMutex.withLock { Unit }
        tabsIoMutex.withLock { Unit }
    }

    internal fun launchFlushPendingWithReceipt(current: () -> Boolean): Deferred<BrowserPersistenceFlushResult> =
        controllerScope.async {
            val scope = backendScope ?: return@async BrowserPersistenceFlushResult(false, "backend-instance-id-invalid")
            if (!migrationReady.isCompleted) return@async BrowserPersistenceFlushResult(false, "migrating")
            val epoch = pageHideEpoch
            flushMutex.withLock {
                fun valid() = current() && started && !closed && pageHideEpoch == epoch && !pageHideFlushActive
                if (!valid()) return@withLock BrowserPersistenceFlushResult(false, "inactive")
                drainLocked()
                val live = captureWorkspace()
                if (!valid() || live == null) return@withLock BrowserPersistenceFlushResult(false, "workspace-not-ready")
                val confirmed = verifySnapshot(scope, live) { valid() && captureWorkspace() == live }
                BrowserPersistenceFlushResult(confirmed, if (confirmed) "confirmed" else "snapshot-unconfirmed")
            }
        }

    private fun observeDurability(durability: ClientLocalStoreDurability) {
        if (durability == ClientLocalStoreDurability.InMemory) {
            notifyWarningOnce(
                noticeKey = NoticeInMemoryFallbackKey,
                message = "Browser persistent storage is unavailable; local drafts and tabs are stored in memory only and will not survive a page reload.",
            )
        }
    }

    private fun notifyWarningOnce(noticeKey: String, message: String) {
        if (closed || !emittedWarningNotices.add(noticeKey)) return
        toastHost?.show(message, FrontendToastSeverity.Warning, key = noticeKey)
    }

    private suspend fun restoreAndObserveSidebars(sidebar: SidebarSettingsViewModel) {
        if (preloadedSidebarSeed == null) {
            val raw = nonBlockingChannel.read(LocalStorageScope.Device, SidebarsStorageNamespace, SidebarsStorageKey)
            if (raw != null && !closed) {
                versionedSnapshotValueOrNull(
                    decoded = decodeSidebarsSnapshot(raw),
                    diagnosticLabel = "sidebar layout",
                    logWarning = logWarning,
                )?.let { seed -> sidebar.restoreLocalState(seed, onlyIfUntouched = true) }
            }
        }
        sidebar.localPersistenceState.collect { seed ->
            if (seed == null || closed) return@collect
            nonBlockingChannel.scheduleWrite(
                channelKey = "device:$SidebarsStorageNamespace/$SidebarsStorageKey",
                storageScope = LocalStorageScope.Device,
                namespace = SidebarsStorageNamespace,
                key = SidebarsStorageKey,
                debounceMs = preferenceDebounceMs,
            ) {
                encodeSidebarsSnapshot(seed)
            }
        }
    }

    private suspend fun restoreAndObserveDocumentPreviewMode(
        preview: EnvironmentPreviewViewModel,
    ) {
        val raw = nonBlockingChannel.read(LocalStorageScope.Device, PreviewModeStorageNamespace, PreviewModeStorageKey)
        if (raw != null && !closed) {
            versionedSnapshotValueOrNull(
                decoded = decodeDocumentPreviewModeSnapshot(raw),
                diagnosticLabel = "document preview mode",
                logWarning = logWarning,
            )?.let { mode -> preview.restoreDefaultDocumentMode(mode, onlyIfUntouched = true) }
        }
        preview.localDocumentModePersistence.collect { mode ->
            if (mode == null || closed) return@collect
            nonBlockingChannel.scheduleWrite(
                channelKey = "device:$PreviewModeStorageNamespace/$PreviewModeStorageKey",
                storageScope = LocalStorageScope.Device,
                namespace = PreviewModeStorageNamespace,
                key = PreviewModeStorageKey,
                debounceMs = preferenceDebounceMs,
            ) {
                encodeDocumentPreviewModeSnapshot(mode)
            }
        }
    }

    private suspend fun restoreAndObserveNewSessionOverrides(activeBackendScope: LocalStorageScope.Backend) {
        val raw = nonBlockingChannel.read(
            activeBackendScope,
            NewSessionOverrideStorageNamespace,
            NewSessionOverrideStorageKey,
        )
        if (raw != null && !closed) {
            val overrides = versionedSnapshotValueOrNull(
                decoded = decodeNewSessionOverridesSnapshot(raw),
                diagnosticLabel = "new-session overrides",
                logWarning = logWarning,
            )
            if (overrides != null && !overrides.isEmpty) {
                viewModel.newSession.restoreLocalOverrides(overrides, onlyIfUntouched = true)
            }
        }
        viewModel.newSession.localOverrides.collect { overrides ->
            if (overrides == null || closed) return@collect
            nonBlockingChannel.scheduleWrite(
                channelKey = "backend:$NewSessionOverrideStorageNamespace/$NewSessionOverrideStorageKey",
                storageScope = activeBackendScope,
                namespace = NewSessionOverrideStorageNamespace,
                key = NewSessionOverrideStorageKey,
                debounceMs = preferenceDebounceMs,
            ) {
                if (overrides.isEmpty) null else encodeNewSessionOverridesSnapshot(overrides)
            }
        }
    }

    private fun <T> startCatalogFoldsObserver(
        activeBackendScope: LocalStorageScope.Backend,
        spec: CatalogFoldsPersistenceSpec<T>,
        manualFolds: StateFlow<T?>,
        restoreManualFolds: (T) -> Unit,
    ) {
        controllerScope.launch {
            migrationReady.await()
            if (closed) return@launch
            if (preloadedWorkspaceSeed == null) {
                val raw = nonBlockingChannel.read(
                    activeBackendScope,
                    CatalogFoldsStorageNamespace,
                    spec.storageKey,
                )
                if (raw != null && !closed) {
                    decodeNonEmptyCatalogFolds(raw, spec, logWarning)?.let(restoreManualFolds)
                }
            }
            manualFolds.collect { folds ->
                if (folds == null || closed) return@collect
                nonBlockingChannel.scheduleWrite(
                    channelKey = "backend:$CatalogFoldsStorageNamespace/${spec.storageKey}",
                    storageScope = activeBackendScope,
                    namespace = CatalogFoldsStorageNamespace,
                    key = spec.storageKey,
                    debounceMs = preferenceDebounceMs,
                ) {
                    if (spec.isEmpty(folds)) null else spec.encode(folds)
                }
            }
        }
    }

    private fun reconcileRecentDirectories(
        touchedByEnv: Map<String, List<String>>,
        onChanged: (normalizedEnvId: String, bounded: List<String>) -> Unit,
    ) {
        for ((envId, dirs) in touchedByEnv) {
            val normalizedEnvId = envId.trim()
            if (normalizedEnvId.isEmpty()) continue
            val bounded = boundRecentDirectories(dirs, DefaultMaxRecentDirectoriesPerEnvironment)
            if (lastScheduledRecentDirs[normalizedEnvId] == bounded) continue
            lastScheduledRecentDirs[normalizedEnvId] = bounded
            onChanged(normalizedEnvId, bounded)
        }
    }

    private suspend fun restoreAndObserveRecentDirectories(
        activeBackendScope: LocalStorageScope.Backend,
        registry: RecentDirectoriesRegistry,
    ) {
        if (preloadedWorkspaceSeed == null) {
            val rawEntries = nonBlockingChannel.readNamespace(activeBackendScope, RecentDirsStorageNamespace)
            if (rawEntries.isNotEmpty() && !closed) {
                val restored = decodeRecentDirsNamespace(rawEntries, logWarning)
                if (restored.isNotEmpty()) {
                    registry.restoreAll(restored, onlyIfUntouched = true)
                }
            }
        }
        registry.localPersistenceState.collect { touchedByEnv ->
            if (touchedByEnv == null || closed) return@collect
            reconcileRecentDirectories(
                touchedByEnv = touchedByEnv,
                onChanged = { normalizedEnvId, bounded ->
                    val storageKey = recentDirsStorageKey(normalizedEnvId)
                    nonBlockingChannel.scheduleWrite(
                        channelKey = "backend:$RecentDirsStorageNamespace/$storageKey",
                        storageScope = activeBackendScope,
                        namespace = RecentDirsStorageNamespace,
                        key = storageKey,
                        debounceMs = preferenceDebounceMs,
                    ) {
                        if (bounded.isEmpty()) null else encodeRecentDirsSnapshot(normalizedEnvId, bounded)
                    }
                },
            )
        }
    }

    private suspend fun restoreAndObserveEnvironmentFileFolds(
        activeBackendScope: LocalStorageScope.Backend,
        files: EnvironmentFilesViewModel,
    ) {
        if (preloadedWorkspaceSeed == null) {
            val rawEntries = nonBlockingChannel.readNamespace(activeBackendScope, EnvFileFoldsStorageNamespace)
            if (rawEntries.isNotEmpty() && !closed) {
                val restored = decodeEnvFileFoldsNamespace(rawEntries, logWarning)
                if (restored.isNotEmpty()) {
                    files.restoreExpandedDirectories(restored, onlyIfUntouched = true)
                }
            }
        }
        files.localExpandedPersistence.collect { touchedByRoot ->
            if (touchedByRoot == null || closed) return@collect
            val previous = lastScheduledEnvFileFolds
            lastScheduledEnvFileFolds = touchedByRoot
            for ((root, expanded) in touchedByRoot) {
                if (previous[root] == expanded) continue
                val storageKey = envFileFoldsStorageKey(root)
                nonBlockingChannel.scheduleWrite(
                    channelKey = "backend:$EnvFileFoldsStorageNamespace/$storageKey",
                    storageScope = activeBackendScope,
                    namespace = EnvFileFoldsStorageNamespace,
                    key = storageKey,
                    debounceMs = preferenceDebounceMs,
                ) {
                    if (expanded.isEmpty()) null else encodeEnvFileFoldsSnapshot(root, expanded)
                }
            }
        }
    }

    private fun collectLiveActiveComposers(): List<Pair<String, ComposerViewModel>> {
        val out = mutableListOf<Pair<String, ComposerViewModel>>()
        out += NewSessionDraftKey to viewModel.newSession.composer
        for (tab in viewModel.navigation.value.tabs) {
            val agent = tab.agent.value ?: continue
            out += agentDraftStorageKey(tab.agentId) to agent.composer
        }
        return out
    }

    private fun sampleDrafts(): Map<String, LiveDraft> = collectLiveActiveComposers().associate { (key, composer) ->
        val state = composer.state.value
        val tracked = trackedComposers[key]?.takeIf { it.composer === composer }
        key to LiveDraft(composer, state.revision, state.text, tracked, tracked?.restoring == true)
    }

    private fun captureWorkspace(): LiveWorkspace? {
        if (closed || drainFailed || pendingDrafts.isNotEmpty() || pendingTabsFlush != null ||
            !tabsRestoreCompleted || pageHideFlushActive
        ) return null
        val observer = tabsObserver ?: return null
        val navigation = currentNavigationSnapshot()
        if (navigation != observedTabs) return null
        val drafts = sampleDrafts()
        for (draft in drafts.values) {
            val tracked = draft.tracked ?: return null
            if (draft.composer.state.value.lifecycle != ComposerLifecycle.Open) return null
            if (draft.restoring) {
                if (draft.required) return null
            } else if (tracked.observed != draft.text.draftProjection()) return null
        }
        return LiveWorkspace(drafts, navigation, tabsDirtiedOrNonEmpty || navigation.tabs.isNotEmpty(), observer, pageHideEpoch)
    }

    private suspend fun verifySnapshot(
        scope: LocalStorageScope.Backend,
        live: LiveWorkspace,
        current: () -> Boolean,
    ): Boolean {
        val drafts = live.drafts.filterValues { it.required }
        val addresses = buildMap {
            if (drafts.isNotEmpty()) put(DraftsStorageNamespace, drafts.keys)
            if (live.requireTabs) put(TabsStorageNamespace, setOf(OpenTabsStorageKey))
        }
        val count = addresses.values.sumOf { it.size }
        if (count == 0 && !sessionDurabilityInvalidatedByPageHide) return current()
        repeat(2) { attempt ->
            currentCoroutineContext().ensureActive()
            if (!current()) return false
            val snapshot = try {
                when (count) {
                    0 -> ClientLocalStoreSnapshot(
                        emptyMap(), store.probeDurability(scope, DraftsStorageNamespace, NewSessionDraftKey),
                    )
                    1 -> {
                        val (name, keys) = addresses.entries.single()
                        val key = keys.single()
                        val read = store.getWithDurability(scope, name, key)
                        ClientLocalStoreSnapshot(mapOf(name to mapOf(key to read.value)), read.durability)
                    }
                    else -> store.getSnapshotWithDurability(scope, addresses)
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Throwable) {
                currentCoroutineContext().ensureActive()
                if (attempt == 0 && failure is LocalStorageIOException &&
                    failure !is LocalStorageIOException.InvalidResult && current()
                ) {
                    delay(LeaderSwitchRetryDelayMs)
                    return@repeat
                }
                logWarning("Workspace verification unavailable: ${failure.diagnosticSummary()}")
                return false
            }
            currentCoroutineContext().ensureActive()
            if (!current() || snapshot.values.mapValues { it.value.keys } != addresses) return false
            observeDurability(snapshot.durability)
            when (snapshot.durability) {
                ClientLocalStoreDurability.Unknown -> return false
                ClientLocalStoreDurability.InMemory -> if (drafts.isNotEmpty()) return false
                ClientLocalStoreDurability.Persistent -> sessionDurabilityInvalidatedByPageHide = false
            }
            for ((key, draft) in drafts) {
                val raw = snapshot.values.getValue(DraftsStorageNamespace).getValue(key)
                if (draft.text.isBlank()) {
                    if (raw != null) return false
                } else if (raw == null || decodeDraftEnvelope(raw).text != draft.text) return false
            }
            if (live.requireTabs) {
                val raw = snapshot.values.getValue(TabsStorageNamespace).getValue(OpenTabsStorageKey) ?: return false
                val decoded = decodeTabsSnapshot(raw)
                if (decoded !is VersionedSnapshotDecodeResult.Valid || decoded.value != live.navigation) return false
            }
            return current()
        }
        return false
    }

    override fun close() {
        if (closed) return
        closed = true
        releasePageFlush()
        nonBlockingChannel.close()
        pendingDrafts.values.forEach { it.debounce?.cancel() }
        pendingDrafts.clear()
        trackedComposers.clear()
        clearedDrafts.clear()
        pendingTabsFlush?.debounce?.cancel()
        pendingTabsFlush = null
        tabsObserver = null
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
        val beforeHideReg = beforePageHideFlushRegistration
        beforePageHideFlushRegistration = null
        if (beforeHideReg != null) {
            try {
                beforeHideReg.close()
            } catch (failure: Throwable) {
                if (failure is CancellationException) throw failure
                logWarning("Failed to remove SQLite pagehide flush coordinator: ${failure.diagnosticSummary()}")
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
        controllerScope.launch(start = CoroutineStart.UNDISPATCHED) {
            flushPending()
        }
    }

    private fun schedulePageHideFlushPromise(): Promise<JsAny?> {
        if (closed) {
            return createVoidBrowserPromise { done -> done() }
        }
        return createVoidBrowserPromise { done ->
            pageHideFlushActive = true
            val flushJob = controllerScope.launch(start = CoroutineStart.UNDISPATCHED) {
                try {
                    flushPending()
                } finally {
                    pageHideFlushActive = false
                }
            }
            flushJob.invokeOnCompletion { done() }
        }
    }

    private suspend fun observeTabComposers(activeBackendScope: LocalStorageScope.Backend) {
        val activeTabJobs = mutableMapOf<AgentId, Pair<AgentTabViewModel, Job>>()
        try {
            viewModel.navigation.collect { nav ->
                val currentTabs = nav.tabs.associateBy { it.agentId }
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
                            observeTabAgentComposer(activeBackendScope, key, tab)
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

    private suspend fun observeTabAgentComposer(
        activeBackendScope: LocalStorageScope.Backend,
        key: String,
        tab: AgentTabViewModel,
    ) {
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
                        observeComposer(activeBackendScope, key, nextComposer)
                    }
                }
            }
        } finally {
            composerJob?.cancel()
        }
    }

    private fun isLive(tracked: TrackedComposerRecord): Boolean =
        !closed && trackedComposers[tracked.key] === tracked &&
            tracked.composer.state.value.lifecycle == ComposerLifecycle.Open &&
            collectLiveActiveComposers().any { (key, composer) -> key == tracked.key && composer === tracked.composer }

    // Called under the corresponding I/O lock. A triggered timer can wait here, but
    // cannot take a retry earned by a concurrent drain. Only an independent drain can.
    private suspend fun submit(
        slot: PendingWrite,
        retry: Boolean,
        current: () -> Boolean,
        consume: () -> Unit,
        write: suspend () -> ClientLocalStoreDurability,
    ) {
        if (!current() || slot.retryOnly != retry) return
        currentCoroutineContext().ensureActive()
        slot.debounce?.cancel()
        slot.debounce = null
        slot.attempting = true
        val epoch = pageHideEpoch
        val fresh = !pageHideFlushActive
        var retain = false
        try {
            val durability = write()
            if (durability == ClientLocalStoreDurability.Unknown) drainFailed = true
            if (!current()) return
            if (durability == ClientLocalStoreDurability.Persistent && fresh && epoch == pageHideEpoch && !pageHideFlushActive) {
                sessionDurabilityInvalidatedByPageHide = false
            }
            observeDurability(durability)
        } catch (cancelled: CancellationException) {
            drainFailed = true
            throw cancelled
        } catch (failure: Throwable) {
            drainFailed = true
            retain = failure is LocalStorageCapacityException ||
                (failure is LocalStorageIOException && failure.definitelyNotDispatched)
            currentCoroutineContext().ensureActive()
            if (current()) {
                logWarning("Workspace persistence failed: ${failure.diagnosticSummary()}")
                if (slot is PendingDraftWrite && failure is LocalStorageCapacityException) {
                    notifyWarningOnce(
                        NoticeDraftCapacityExceededKey,
                        "Local draft storage is full. Your edit remains in memory. Older drafts were not deleted.",
                    )
                }
            }
        } finally {
            slot.attempting = false
            if (retain) slot.retryOnly = true else consume()
        }
    }

    private suspend fun commitDraftIfCurrent(draft: PendingDraftWrite, retry: Boolean = false) {
        draftIoMutex.withLock {
            val scope = backendScope ?: return
            val key = draft.tracked.key
            fun current() = pendingDrafts[key] === draft && isLive(draft.tracked)
            if (!current()) return
            // A first immediate delete must still remove sent X while the collector
            // is blocked and hasn't processed Y. Never extend that privilege to retries.
            if ((retry || draft.text.isNotEmpty()) &&
                draft.tracked.composer.state.value.text.draftProjection() != draft.text
            ) return
            submit(draft, retry, ::current, { if (pendingDrafts[key] === draft) pendingDrafts.remove(key) }) {
                if (draft.text.isEmpty()) {
                    store.deleteWithDurability(scope, DraftsStorageNamespace, key)
                } else {
                    val payload = encodeDraftEnvelope(draft.text, nowMs())
                    if (payload.encodeToByteArray().size > MaxDraftPayloadBytes) {
                        notifyWarningOnce(
                            NoticeDraftTooLargeKey,
                            "This draft exceeds the 64 KiB local storage limit. Shorten it to save locally.",
                        )
                        throw LocalStorageValidationException("Encoded draft exceeds the local value limit.")
                    }
                    store.putWithDurability(scope, DraftsStorageNamespace, key, payload)
                }
            }
        }
    }

    private suspend fun observeComposer(
        activeBackendScope: LocalStorageScope.Backend,
        key: String,
        composer: ComposerViewModel,
    ) {
        val tracked = TrackedComposerRecord(key, composer)
        trackedComposers[key] = tracked
        pendingDrafts.remove(key)?.debounce?.cancel()
        try {
            tracked.observed = restoreDraftIfUntouched(activeBackendScope, tracked)
            tracked.restoring = false
            composer.state.collect { state ->
                if (closed || trackedComposers[key] !== tracked || state.lifecycle != ComposerLifecycle.Open) return@collect
                val text = state.text.draftProjection()
                val old = sampling?.drafts?.remove(key)
                val cleared = clearedDrafts.remove(key)?.takeIf { it.composer === composer }
                val previous = cleared?.text?.draftProjection() ?: tracked.observed
                tracked.observed = text
                if (previous == text || (previous == null && state.revision == 0L && state.text.isEmpty())) return@collect
                val draft = PendingDraftWrite(tracked, text)
                if (old != null && old.composer === composer && old.text.draftProjection() == text) {
                    sampling?.slots?.add(draft)
                }
                pendingDrafts.put(key, draft)?.debounce?.cancel()
                if (text.isEmpty()) {
                    commitDraftIfCurrent(draft)
                } else {
                    schedule(draft, draftDebounceMs) { commitDraftIfCurrent(draft) }
                }
            }
        } finally {
            if (trackedComposers[key] === tracked) {
                trackedComposers.remove(key)
                if (clearedDrafts[key]?.composer === composer) clearedDrafts.remove(key)
                pendingDrafts.remove(key)?.debounce?.cancel()
            }
        }
    }

    private fun schedule(slot: PendingWrite, delayMs: Long, commit: suspend () -> Unit) {
        val timer = controllerScope.launch(start = CoroutineStart.LAZY) {
            delay(delayMs)
            slot.debounce = null
            commit()
        }
        slot.debounce = timer
        timer.start()
    }

    private suspend fun readForRestore(scope: LocalStorageScope.Backend, namespace: String, key: String): String? =
        try {
            val result = store.getWithDurability(scope, namespace, key)
            if (!closed) observeDurability(result.durability)
            result.value
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Throwable) {
            currentCoroutineContext().ensureActive()
            logWarning("Local restore unavailable for '$namespace/$key': ${failure.diagnosticSummary()}")
            null
        }

    private suspend fun restoreDraftIfUntouched(scope: LocalStorageScope.Backend, tracked: TrackedComposerRecord): String? {
        val composer = tracked.composer
        val window = restoreWindow ?: return null
        if (!composer.state.value.canRestoreDraft()) return null
        val raw = readForRestore(scope, DraftsStorageNamespace, tracked.key) ?: return null
        currentCoroutineContext().ensureActive()
        if (window !== restoreWindow || !isLive(tracked) || !composer.state.value.canRestoreDraft()) return null
        val text = decodeDraftEnvelope(raw).text
        if (text.isBlank()) return null
        return try {
            composer.update(text, text.length)
            clearedDrafts.remove(tracked.key)
            sampling?.drafts?.remove(tracked.key)
            text
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Throwable) {
            currentCoroutineContext().ensureActive()
            logWarning("Failed to restore composer draft '${tracked.key}': ${failure.diagnosticSummary()}")
            null
        }
    }

    private suspend fun restoreOpenTabs(
        scope: LocalStorageScope.Backend,
        expected: ApplicationNavigationState,
    ): PersistedTabsSnapshot? {
        if (expected.tabs.isNotEmpty()) {
            tabsDirtiedOrNonEmpty = true
            return null
        }
        val initial = expected.toPersistedTabsSnapshot()
        val window = restoreWindow ?: return initial
        val raw = readForRestore(scope, TabsStorageNamespace, OpenTabsStorageKey) ?: return initial
        currentCoroutineContext().ensureActive()
        return tabsIoMutex.withLock {
            if (closed || window !== restoreWindow) return@withLock initial
            when (val decoded = decodeTabsSnapshot(raw)) {
                is VersionedSnapshotDecodeResult.UnsupportedVersion -> {
                    logWarning("Preserving unsupported workspace tabs version ${decoded.version}.")
                    initial
                }
                VersionedSnapshotDecodeResult.Corrupted -> {
                    val repaired = currentNavigationSnapshot()
                    try {
                        val medium = store.putWithDurability(scope, TabsStorageNamespace, OpenTabsStorageKey, encodeTabsSnapshot(repaired))
                        if (!closed) observeDurability(medium)
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (failure: Throwable) {
                        currentCoroutineContext().ensureActive()
                        logWarning("Workspace tabs repair failed: ${failure.diagnosticSummary()}")
                    }
                    repaired
                }
                is VersionedSnapshotDecodeResult.Valid -> {
                    val snapshot = decoded.value
                    if (snapshot.tabs.isNotEmpty() && viewModel.navigation.value === expected) {
                        viewModel.restoreTabs(expected, snapshot.tabs, snapshot.selected)
                        tabsDirtiedOrNonEmpty = true
                        clearedTabs = null
                        sampling?.navigation = null
                        snapshot
                    } else initial
                }
            }
        }
    }

    private suspend fun commitTabsIfCurrent(tabs: PendingTabsWrite, retry: Boolean = false) {
        tabsIoMutex.withLock {
            val scope = backendScope ?: return
            fun current() = !closed && tabsObserver === tabs.observer && pendingTabsFlush === tabs
            if (!current() || currentNavigationSnapshot() != tabs.snapshot) return
            submit(tabs, retry, ::current, { if (pendingTabsFlush === tabs) pendingTabsFlush = null }) {
                store.putWithDurability(scope, TabsStorageNamespace, OpenTabsStorageKey, encodeTabsSnapshot(tabs.snapshot))
            }
        }
    }

    private suspend fun observeNavigationForTabsPersistence(initialPersisted: PersistedTabsSnapshot?) {
        val observer = Any()
        tabsObserver = observer
        observedTabs = initialPersisted
        try {
            viewModel.navigation.collect { navigation ->
                if (closed || tabsObserver !== observer) return@collect
                val snapshot = navigation.toPersistedTabsSnapshot()
                val old = sampling?.navigation
                sampling?.navigation = null
                val previous = clearedTabs ?: observedTabs
                clearedTabs = null
                observedTabs = snapshot
                if (snapshot.tabs.isNotEmpty()) tabsDirtiedOrNonEmpty = true
                if (snapshot == previous) return@collect
                tabsDirtiedOrNonEmpty = true
                pendingTabsFlush?.debounce?.cancel()
                val tabs = PendingTabsWrite(observer, snapshot)
                if (old == snapshot) sampling?.slots?.add(tabs)
                pendingTabsFlush = tabs
                schedule(tabs, tabsDebounceMs) { commitTabsIfCurrent(tabs) }
            }
        } finally {
            if (tabsObserver === observer) {
                tabsObserver = null
                pendingTabsFlush?.debounce?.cancel()
                pendingTabsFlush = null
            }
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
        tabs = tabs.map { it.agentId },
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

internal fun registerBrowserSqliteBeforePageHideFlush(onFlushAsync: () -> Promise<JsAny?>): AutoCloseable {
    val token = addBrowserSqliteBeforePageHideFlush(onFlushAsync)
    return AutoCloseable {
        removeBrowserSqliteBeforePageHideFlush(token)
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

@JsFun("""(handler) => {
    let handlers = globalThis.__kodexLocalSqliteBeforePageHideFlush;
    if (!(handlers instanceof Set)) {
        handlers = new Set(Array.isArray(handlers) ? handlers : []);
        globalThis.__kodexLocalSqliteBeforePageHideFlush = handlers;
    }
    const fn = () => Promise.resolve(handler());
    handlers.add(fn);
    return fn;
}""")
private external fun addBrowserSqliteBeforePageHideFlush(handler: () -> Promise<JsAny?>): JsAny

@JsFun("""(token) => {
    const handlers = globalThis.__kodexLocalSqliteBeforePageHideFlush;
    if (handlers instanceof Set) handlers.delete(token);
}""")
private external fun removeBrowserSqliteBeforePageHideFlush(token: JsAny)

@JsFun("(executor) => new Promise((resolve) => { executor(() => resolve(null)); })")
private external fun createVoidBrowserPromise(executor: (() -> Unit) -> Unit): Promise<JsAny?>

@JsFun("(message) => { if (typeof console !== 'undefined' && typeof console.warn === 'function') console.warn(message); }")
internal external fun logBrowserPersistenceWarning(message: String)
