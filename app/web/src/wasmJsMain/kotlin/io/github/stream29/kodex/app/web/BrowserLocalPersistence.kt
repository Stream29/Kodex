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
import io.github.stream29.kodex.utils.localstorage.ClientLocalStoreReadResult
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
 * All namespaces listed here are automatically cleared on active sign-out and Settings
 * "Clear local browser data".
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

private sealed interface TabsReadResult {
    data object Missing : TabsReadResult
    data object IoFailure : TabsReadResult
    data class Value(val raw: String, val durability: ClientLocalStoreDurability) : TabsReadResult
}

private data class RestoredDraft(
    val text: String,
    val revision: Long,
    val durability: ClientLocalStoreDurability,
    val receiptValid: Boolean,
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
): T? = when (val decoded = spec.decode(raw)) {
    is VersionedSnapshotDecodeResult.Valid -> decoded.value.takeUnless(spec.isEmpty)
    is VersionedSnapshotDecodeResult.UnsupportedVersion -> {
        logWarning(
            "Skipping persisted ${spec.diagnosticLabel} with unsupported future version ${decoded.version}; preserving stored record.",
        )
        null
    }
    VersionedSnapshotDecodeResult.Corrupted -> {
        logWarning("Ignoring corrupted persisted ${spec.diagnosticLabel}.")
        null
    }
}

internal fun encodeRecentDirsSnapshot(
    environmentId: String,
    directories: List<String>,
): String {
    val bounded = boundRecentDirectories(directories, DefaultMaxRecentDirectoriesPerEnvironment)
    return buildJsonObject {
        put("v", RecentDirsSnapshotVersion)
        put("environmentId", environmentId.trim())
        putJsonArray("directories") {
            bounded.forEach { add(it) }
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
        when (val decoded = decodeRecentDirsSnapshot(raw)) {
            is VersionedSnapshotDecodeResult.Valid -> {
                val entry = decoded.value
                if (recentDirsStorageKey(entry.environmentId) == key && entry.directories.isNotEmpty()) {
                    put(entry.environmentId, entry.directories)
                }
            }
            is VersionedSnapshotDecodeResult.UnsupportedVersion -> {
                logWarning(
                    "Skipping persisted recent directories entry '$key' with unsupported future version ${decoded.version}; preserving stored record.",
                )
            }
            VersionedSnapshotDecodeResult.Corrupted -> {
                logWarning("Ignoring corrupted persisted recent directories entry '$key'.")
            }
        }
    }
}

private fun decodeEnvFileFoldsNamespace(
    entries: Map<String, String>,
    logWarning: (String) -> Unit,
): Map<EnvironmentFilesRootKey, List<String>> = buildMap {
    for ((key, raw) in entries) {
        when (val decoded = decodeEnvFileFoldsSnapshot(raw)) {
            is VersionedSnapshotDecodeResult.Valid -> {
                val entry = decoded.value
                if (envFileFoldsStorageKey(entry.root) == key && entry.expanded.isNotEmpty()) {
                    put(entry.root, entry.expanded)
                }
            }
            is VersionedSnapshotDecodeResult.UnsupportedVersion -> {
                logWarning(
                    "Skipping persisted file-tree folds entry '$key' with unsupported future version ${decoded.version}; preserving stored record.",
                )
            }
            VersionedSnapshotDecodeResult.Corrupted -> {
                logWarning("Ignoring corrupted persisted file-tree folds entry '$key'.")
            }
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
    return when (val decoded = decodeSidebarsSnapshot(raw)) {
        is VersionedSnapshotDecodeResult.Valid -> decoded.value
        is VersionedSnapshotDecodeResult.UnsupportedVersion -> {
            logWarning(
                "Skipping persisted sidebar layout with unsupported future version ${decoded.version}; preserving stored record.",
            )
            null
        }
        VersionedSnapshotDecodeResult.Corrupted -> {
            logWarning("Ignoring corrupted persisted sidebar layout.")
            null
        }
    }
}

internal suspend fun clearLocalStorageNamespaces(
    store: ClientLocalStore,
    scope: LocalStorageScope,
    namespaces: Iterable<String>,
) {
    for (namespace in namespaces) {
        val entries = store.getNamespace(scope, namespace)
        for (key in entries.keys) {
            store.delete(scope, namespace, key)
        }
    }
}

internal suspend fun clearBackendBusinessStorage(
    store: ClientLocalStore,
    backendScope: LocalStorageScope.Backend?,
    namespaces: Set<String> = BackendBusinessNamespaces,
) {
    if (backendScope == null) return
    clearLocalStorageNamespaces(store, backendScope, namespaces)
}

internal suspend fun clearAllBrowserLocalStorage(
    store: ClientLocalStore,
    backendScope: LocalStorageScope.Backend?,
    backendNamespaces: Set<String> = BackendBusinessNamespaces,
    deviceNamespaces: Set<String> = DevicePreferenceNamespaces,
) {
    clearLocalStorageNamespaces(store, LocalStorageScope.Device, deviceNamespaces + LegacyDeviceBusinessNamespaces)
    if (backendScope != null) {
        clearLocalStorageNamespaces(store, backendScope, backendNamespaces)
    }
}

/**
 * One-time migration of legacy `Device`-scoped `composer.drafts` and `workspace.tabs` into
 * `Backend(backendInstanceId)` using strict "read old -> write new -> verify written -> delete old".
 * If any write or verification fails, partially written target entries are rolled back and zero
 * legacy `Device` entries are deleted.
 */
internal suspend fun migrateLegacyDeviceBusinessData(
    store: ClientLocalStore,
    backendScope: LocalStorageScope.Backend,
    onDurability: (ClientLocalStoreDurability) -> Unit = {},
    logWarning: (String) -> Unit = ::logBrowserPersistenceWarning,
) {
    for (namespace in LegacyDeviceBusinessNamespaces) {
        val existingTarget = try {
            store.getNamespace(backendScope, namespace)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Throwable) {
            currentCoroutineContext().ensureActive()
            logWarning("Skipping legacy '$namespace' migration; target read failed: ${failure.diagnosticSummary()}")
            continue
        }
        if (existingTarget.isNotEmpty()) continue

        val legacyEntries = try {
            store.getNamespace(LocalStorageScope.Device, namespace)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Throwable) {
            currentCoroutineContext().ensureActive()
            logWarning("Skipping legacy '$namespace' migration; source read failed: ${failure.diagnosticSummary()}")
            continue
        }
        if (legacyEntries.isEmpty()) continue

        val writtenKeys = mutableListOf<String>()
        var writeFailed = false
        for ((key, value) in legacyEntries) {
            try {
                val durability = store.putWithDurability(backendScope, namespace, key, value)
                onDurability(durability)
                writtenKeys += key
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Throwable) {
                currentCoroutineContext().ensureActive()
                logWarning(
                    "Aborting legacy '$namespace' migration without deleting old entries; write failed for '$key': ${failure.diagnosticSummary()}",
                )
                writeFailed = true
                break
            }
        }
        if (writeFailed) {
            rollbackMigrationWrites(store, backendScope, namespace, writtenKeys, logWarning)
            continue
        }

        val verifiedTarget = try {
            store.getNamespace(backendScope, namespace)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Throwable) {
            currentCoroutineContext().ensureActive()
            logWarning(
                "Aborting legacy '$namespace' migration without deleting old entries; verification read failed: ${failure.diagnosticSummary()}",
            )
            rollbackMigrationWrites(store, backendScope, namespace, writtenKeys, logWarning)
            continue
        }

        val verified = legacyEntries.all { (key, value) -> verifiedTarget[key] == value }
        if (!verified) {
            logWarning("Aborting legacy '$namespace' migration without deleting old entries; target verification mismatch.")
            rollbackMigrationWrites(store, backendScope, namespace, writtenKeys, logWarning)
            continue
        }

        for (key in legacyEntries.keys) {
            try {
                store.delete(LocalStorageScope.Device, namespace, key)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Throwable) {
                currentCoroutineContext().ensureActive()
                logWarning("Migrated '$namespace/$key' to backend scope, but failed to delete legacy device entry: ${failure.diagnosticSummary()}")
            }
        }
    }
}

private suspend fun rollbackMigrationWrites(
    store: ClientLocalStore,
    backendScope: LocalStorageScope.Backend,
    namespace: String,
    writtenKeys: List<String>,
    logWarning: (String) -> Unit,
) {
    for (key in writtenKeys) {
        try {
            store.delete(backendScope, namespace, key)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Throwable) {
            currentCoroutineContext().ensureActive()
            logWarning("Failed to roll back partial migration write '$namespace/$key': ${failure.diagnosticSummary()}")
        }
    }
}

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
        val writeJob = scope.launch {
            if (debounceMs > 0L) delay(debounceMs)
            if (pendingEntries[channelKey] === entry) {
                pendingEntries.remove(channelKey)
            }
            writeNow(storageScope, namespace, key, encode())
        }
        entry = PendingEntry(storageScope, namespace, key, encode, writeJob)
        pendingEntries[channelKey] = entry
        writeJob.invokeOnCompletion {
            if (pendingEntries[channelKey] === entry) {
                pendingEntries.remove(channelKey)
            }
        }
    }

    suspend fun writeNow(
        storageScope: LocalStorageScope?,
        namespace: String,
        key: String,
        payload: String?,
    ) {
        ioMutex.withLock {
            if (closed || storageScope == null) return
            try {
                val durability = if (payload == null) {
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

    /** Drains pending debounced non-blocking writes on page visibility/unload (never called by reload barrier). */
    suspend fun flushPendingNow() {
        if (closed) return
        val entries = pendingEntries.values.toList()
        pendingEntries.clear()
        for (entry in entries) {
            entry.job.cancel()
            if (closed) return
            writeNow(entry.storageScope, entry.namespace, entry.key, entry.encode())
        }
    }

    fun cancelPending() {
        val entries = pendingEntries.values.toList()
        pendingEntries.clear()
        entries.forEach { it.job.cancel() }
    }

    suspend fun <R> withIoExclusive(block: suspend () -> R): R {
        cancelPending()
        return ioMutex.withLock { block() }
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
            if (!storeClosed) {
                clearBackendBusinessStorage(store, backendScope)
            }
        }
    }

    /** Clears both `Device` and `Backend(b)` local namespaces without affecting cloud state. */
    suspend fun clearAllLocalBrowserData() {
        check(!storeClosed) { "Local browser storage is closed." }
        val activeController = controller
        if (activeController != null) {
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
    private val persistentDraftReceipts = mutableMapOf<String, PersistedDraftReceipt>()
    private var pendingTabsFlush: PendingTabsWrite? = null
    private var persistentTabsReceipt: PersistedTabsReceipt? = null
    private var tabsDirtiedOrNonEmpty: Boolean = false
    private var tabsRestoreCompleted = false
    private var tabsForceWriteCurrent: (suspend () -> Unit)? = null
    private val lastScheduledRecentDirs = mutableMapOf<String, List<String>>()
    private val lastScheduledEnvFileFolds = mutableMapOf<EnvironmentFilesRootKey, List<String>>()
    private var sessionDurabilityInvalidatedByPageHide = false
    private var pageHideEpoch: Long = 0L
    private var pageHideFlushActive: Boolean = false
    private var clearEpoch: Long = 0L
    private var clearInFlight: Boolean = false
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
                migrateLegacyDeviceBusinessData(
                    store = store,
                    backendScope = activeBackendScope,
                    onDurability = ::observeDurability,
                    logWarning = logWarning,
                )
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
            observeNavigationForTabsPersistence(activeBackendScope, initialPersisted)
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
        val liveOpenKeys = mutableSetOf<String>()
        for ((key, composer) in liveComposers) {
            val state = composer.state.value
            if (state.lifecycle == ComposerLifecycle.Open) {
                liveOpenKeys += key
                if (state.text.isNotBlank()) return true
            }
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
        for ((key, raw) in persistedEntries) {
            if (key in liveOpenKeys) continue
            if (decodeDraftEnvelope(raw).text.isNotBlank()) return true
        }
        return false
    }

    internal suspend fun clearAllLocalBrowserData() {
        flushMutex.withLock {
            val draftsToCancel = pendingDrafts.values.toList()
            draftsToCancel.forEach { it.cancelDebounce() }
            pendingDrafts.clear()
            pendingTabsFlush?.cancelDebounce()
            pendingTabsFlush = null

            draftIoMutex.withLock {
                tabsIoMutex.withLock {
                    nonBlockingChannel.withIoExclusive {
                        clearInFlight = true
                        clearEpoch++
                        try {
                            persistentDraftReceipts.clear()
                            persistentTabsReceipt = null
                            lastScheduledRecentDirs.clear()
                            lastScheduledEnvFileFolds.clear()
                            clearAllBrowserLocalStorage(store, backendScope)
                        } finally {
                            clearEpoch++
                            clearInFlight = false
                        }
                    }
                }
            }
        }
    }

    internal suspend fun flushPending() {
        if (closed) return
        if (backendScope != null) {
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
        nonBlockingChannel.flushPendingNow()
    }

    internal fun launchFlushPendingWithReceipt(forceVerify: Boolean = false): Deferred<BrowserPersistenceFlushResult> =
        controllerScope.async {
            flushPendingWithReceipt(forceVerify)
        }

    internal suspend fun flushPendingWithReceipt(forceVerify: Boolean = false): BrowserPersistenceFlushResult {
        if (closed || !started) {
            return BrowserPersistenceFlushResult(confirmed = false, reason = "controller-closed")
        }
        val activeBackendScope = backendScope
            ?: return BrowserPersistenceFlushResult(confirmed = false, reason = "backend-instance-id-invalid")
        if (!migrationReady.isCompleted) {
            return BrowserPersistenceFlushResult(confirmed = false, reason = "migrating")
        }
        return flushMutex.withLock {
            if (closed || !started) {
                return@withLock BrowserPersistenceFlushResult(confirmed = false, reason = "controller-closed")
            }
            // Wait for any in-flight draft/tabs I/O and drain pending debounced writes & failed deletes.
            // Non-blocking preferences and NewSession overrides intentionally never enter this barrier.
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
                val liveComposers = collectLiveActiveComposers()
                for ((key, composer) in liveComposers) {
                    if (closed) return@withLock BrowserPersistenceFlushResult(confirmed = false, reason = "controller-closed")
                    val tracked = trackedComposers[key]
                    if (tracked == null || tracked.composer !== composer) {
                        return@withLock BrowserPersistenceFlushResult(confirmed = false, reason = "composer-unobserved")
                    }
                    if (tracked.restoring) {
                        if (isUntouchedRestoringComposer(tracked)) continue
                        return@withLock BrowserPersistenceFlushResult(confirmed = false, reason = "draft-restoring")
                    }
                    if (!isComposerConfirmedPersistent(tracked)) {
                        tracked.forceWriteCurrent?.invoke()
                        if (isComposerConfirmedPersistent(tracked) &&
                            persistentDraftReceipts[key]?.durability == ClientLocalStoreDurability.Persistent
                        ) {
                            performedRealPersistentOp = true
                        }
                    }
                }
                val allowInMemoryTabs = !hasAnyDraftRequiringPersistence(liveComposers)
                if (!isTabsConfirmedPersistent(allowInMemory = allowInMemoryTabs)) {
                    tabsForceWriteCurrent?.invoke()
                    if (isTabsConfirmedPersistent(allowInMemory = false)) {
                        performedRealPersistentOp = true
                    }
                }
            }

            val hasAnyDraft = hasAnyDraftRequiringPersistence(collectLiveActiveComposers())
            if (sessionDurabilityInvalidatedByPageHide || (forceVerify && !performedRealPersistentOp && hasAnyDraft)) {
                val (probeDurability, probeFresh) = draftIoMutex.withLock {
                    if (closed) {
                        ClientLocalStoreDurability.Unknown to false
                    } else {
                        val probeStartedEpoch = pageHideEpoch
                        val durability = probeDurabilityLocked(activeBackendScope)
                        val fresh = probeStartedEpoch == pageHideEpoch && !pageHideFlushActive
                        durability to fresh
                    }
                }
                observeDurability(probeDurability)
                if (probeDurability == ClientLocalStoreDurability.Persistent && probeFresh) {
                    sessionDurabilityInvalidatedByPageHide = false
                } else if (hasAnyDraft || probeDurability != ClientLocalStoreDurability.InMemory || !probeFresh) {
                    return@withLock BrowserPersistenceFlushResult(
                        confirmed = false,
                        reason = if (sessionDurabilityInvalidatedByPageHide) "pagehide-durability-unverified" else "durability-not-persistent",
                    )
                }
            }

            verifyAllLiveStateConfirmedLocked()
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
                when (val decoded = decodeSidebarsSnapshot(raw)) {
                    is VersionedSnapshotDecodeResult.Valid -> {
                        sidebar.restoreLocalState(decoded.value, onlyIfUntouched = true)
                    }
                    is VersionedSnapshotDecodeResult.UnsupportedVersion -> {
                        logWarning(
                            "Skipping persisted sidebar layout with unsupported future version ${decoded.version}; preserving stored record.",
                        )
                    }
                    VersionedSnapshotDecodeResult.Corrupted -> {
                        logWarning("Ignoring corrupted persisted sidebar layout.")
                    }
                }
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
            when (val decoded = decodeDocumentPreviewModeSnapshot(raw)) {
                is VersionedSnapshotDecodeResult.Valid -> {
                    preview.restoreDefaultDocumentMode(decoded.value, onlyIfUntouched = true)
                }
                is VersionedSnapshotDecodeResult.UnsupportedVersion -> {
                    logWarning(
                        "Skipping persisted document preview mode with unsupported future version ${decoded.version}; preserving stored record.",
                    )
                }
                VersionedSnapshotDecodeResult.Corrupted -> {
                    logWarning("Ignoring corrupted persisted document preview mode.")
                }
            }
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
            when (val decoded = decodeNewSessionOverridesSnapshot(raw)) {
                is VersionedSnapshotDecodeResult.Valid -> {
                    if (!decoded.value.isEmpty) {
                        viewModel.newSession.restoreLocalOverrides(decoded.value, onlyIfUntouched = true)
                    }
                }
                is VersionedSnapshotDecodeResult.UnsupportedVersion -> {
                    logWarning(
                        "Skipping persisted new-session overrides with unsupported future version ${decoded.version}; preserving stored record.",
                    )
                }
                VersionedSnapshotDecodeResult.Corrupted -> {
                    logWarning("Ignoring corrupted persisted new-session overrides.")
                }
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
            for ((envId, dirs) in touchedByEnv) {
                val normalizedEnvId = envId.trim()
                if (normalizedEnvId.isEmpty()) continue
                val bounded = boundRecentDirectories(dirs, DefaultMaxRecentDirectoriesPerEnvironment)
                if (lastScheduledRecentDirs[normalizedEnvId] == bounded) continue
                lastScheduledRecentDirs[normalizedEnvId] = bounded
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
            }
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
            for ((root, expanded) in touchedByRoot) {
                if (lastScheduledEnvFileFolds[root] == expanded) continue
                lastScheduledEnvFileFolds[root] = expanded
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

    private fun isUntouchedRestoringComposer(tracked: TrackedComposerRecord): Boolean {
        if (!tracked.restoring) return false
        val state = tracked.composer.state.value
        return !tracked.dirtiedSinceAttach && state.revision == 0L && state.text.isEmpty()
    }

    private fun composerRequiresPersistence(tracked: TrackedComposerRecord): Boolean {
        val state = tracked.composer.state.value
        if (state.lifecycle != ComposerLifecycle.Open) return false
        return tracked.dirtiedSinceAttach ||
            tracked.restoredFromStorage ||
            state.revision != 0L ||
            state.text.isNotEmpty() ||
            tracked.key in pendingDrafts
    }

    private fun hasAnyDraftRequiringPersistence(liveComposers: List<Pair<String, ComposerViewModel>>): Boolean =
        liveComposers.any { (key, _) -> trackedComposers[key]?.let(::composerRequiresPersistence) == true } ||
            pendingDrafts.isNotEmpty()

    private fun isComposerConfirmedPersistent(tracked: TrackedComposerRecord): Boolean {
        if (tracked.restoring) return isUntouchedRestoringComposer(tracked)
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
        return !composerRequiresPersistence(tracked)
    }

    private fun isTabsConfirmedPersistent(allowInMemory: Boolean): Boolean {
        if (!tabsRestoreCompleted) return false
        if (pendingTabsFlush != null) return false
        val liveSnapshot = currentNavigationSnapshot()
        val receipt = persistentTabsReceipt
        if (receipt != null && receipt.snapshot == liveSnapshot) {
            if (receipt.durability == ClientLocalStoreDurability.Persistent) return true
            if (allowInMemory && receipt.durability == ClientLocalStoreDurability.InMemory) return true
        }
        if (!tabsDirtiedOrNonEmpty && liveSnapshot.tabs.isEmpty() && liveSnapshot.selected == null) {
            return true
        }
        return false
    }

    private fun verifyAllLiveStateConfirmedLocked(): BrowserPersistenceFlushResult {
        if (closed) return BrowserPersistenceFlushResult(confirmed = false, reason = "controller-closed")
        if (backendScope == null) {
            return BrowserPersistenceFlushResult(confirmed = false, reason = "backend-instance-id-invalid")
        }
        if (!tabsRestoreCompleted) return BrowserPersistenceFlushResult(confirmed = false, reason = "tabs-restoring")
        val liveComposers = collectLiveActiveComposers()
        val hasAnyDraft = hasAnyDraftRequiringPersistence(liveComposers)
        if (sessionDurabilityInvalidatedByPageHide && hasAnyDraft) {
            return BrowserPersistenceFlushResult(confirmed = false, reason = "pagehide-durability-unverified")
        }
        for ((key, composer) in liveComposers) {
            val tracked = trackedComposers[key]
            if (tracked == null || tracked.composer !== composer) {
                return BrowserPersistenceFlushResult(confirmed = false, reason = "composer-unobserved")
            }
            if (tracked.restoring && !isUntouchedRestoringComposer(tracked)) {
                return BrowserPersistenceFlushResult(confirmed = false, reason = "draft-restoring")
            }
            if (!isComposerConfirmedPersistent(tracked)) {
                return BrowserPersistenceFlushResult(confirmed = false, reason = "unconfirmed-draft:$key")
            }
        }
        if (!isTabsConfirmedPersistent(allowInMemory = !hasAnyDraft)) {
            return BrowserPersistenceFlushResult(confirmed = false, reason = "unconfirmed-tabs")
        }
        return BrowserPersistenceFlushResult(confirmed = true, reason = "confirmed")
    }

    override fun close() {
        if (closed) return
        closed = true
        releasePageFlush()
        nonBlockingChannel.close()
        pendingDrafts.values.forEach { it.cancelDebounce() }
        pendingDrafts.clear()
        trackedComposers.clear()
        persistentDraftReceipts.clear()
        pendingTabsFlush?.cancelDebounce()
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

    private suspend fun observeComposer(
        activeBackendScope: LocalStorageScope.Backend,
        key: String,
        composer: ComposerViewModel,
    ) {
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
                val startedEpoch = pageHideEpoch
                val durability = if (isDelete) {
                    deleteDraftLocked(activeBackendScope, key, retryOnIoFailure = forceRetry)
                } else {
                    persistDraftLocked(activeBackendScope, key, text, retryOnIoFailure = forceRetry)
                }
                if (!observerActive || closed) return
                if (durability != null) {
                    observeDurability(durability)
                    lastAttemptedGeneration = expectedGeneration
                    if (durability == ClientLocalStoreDurability.Persistent) {
                        persistentDraftReceipts[key] = PersistedDraftReceipt(
                            composer = composer,
                            key = key,
                            revision = revision,
                            text = text,
                            durability = durability,
                        )
                        if (startedEpoch == pageHideEpoch && !pageHideFlushActive) {
                            sessionDurabilityInvalidatedByPageHide = false
                        }
                        clearPendingIfMatches(expectedGeneration)
                    } else {
                        val existing = persistentDraftReceipts[key]
                        if (existing != null && existing.composer === composer) {
                            persistentDraftReceipts.remove(key)
                        }
                        clearPendingIfMatches(expectedGeneration)
                    }
                } else {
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
            val restored = restoreDraftIfUntouched(activeBackendScope, key, composer)
            tracked.restoring = false
            tracked.restoredFromStorage = restored != null
            if (restored != null &&
                !closed &&
                observerActive &&
                restored.receiptValid &&
                restored.durability == ClientLocalStoreDurability.Persistent
            ) {
                persistentDraftReceipts[key] = PersistedDraftReceipt(
                    composer = composer,
                    key = key,
                    revision = restored.revision,
                    text = restored.text,
                    durability = restored.durability,
                )
            }
            var lastHandledText: String? = when {
                restored != null -> restored.text
                composer.state.value.revision == 0L && composer.state.value.text.isEmpty() -> ""
                else -> null
            }
            var lastHandledRevision: Long = restored?.revision ?: composer.state.value.revision

            composer.state.collect { state ->
                if (state.lifecycle != ComposerLifecycle.Open) return@collect
                if (state.text == lastHandledText && state.revision == lastHandledRevision) return@collect
                if (lastHandledText == "" && state.text.isEmpty() && state.revision == 0L) return@collect
                lastHandledText = state.text
                lastHandledRevision = state.revision
                tracked.dirtiedSinceAttach = true

                val generation = ++latestGeneration
                debounceTimerJob?.cancel()
                debounceTimerJob = null
                clearPendingIfMatches()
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
            if (persistentDraftReceipts[key]?.composer === composer) {
                persistentDraftReceipts.remove(key)
            }
        }
    }

    private suspend fun restoreDraftIfUntouched(
        activeBackendScope: LocalStorageScope.Backend,
        key: String,
        composer: ComposerViewModel,
    ): RestoredDraft? {
        if (!composer.state.value.canRestoreDraft()) return null
        val readClearEpoch = clearEpoch
        val startedDuringClear = clearInFlight
        val read = readDraftRaw(activeBackendScope, key) ?: return null
        currentCoroutineContext().ensureActive()
        val raw = read.value ?: return null
        val saved = decodeDraftEnvelope(raw)
        if (saved.text.isBlank()) return null
        if (!composer.state.value.canRestoreDraft()) return null
        return try {
            val restoredRevision = composer.update(saved.text, saved.text.length)
            RestoredDraft(
                text = saved.text,
                revision = restoredRevision,
                durability = read.durability,
                receiptValid = !startedDuringClear && !clearInFlight && readClearEpoch == clearEpoch,
            )
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Throwable) {
            currentCoroutineContext().ensureActive()
            logWarning("Failed to restore composer draft '$key': ${failure.diagnosticSummary()}")
            null
        }
    }

    private suspend fun readDraftRaw(
        activeBackendScope: LocalStorageScope.Backend,
        key: String,
    ): ClientLocalStoreReadResult? = try {
        val result = store.getWithDurability(activeBackendScope, DraftsStorageNamespace, key)
        if (!closed) observeDurability(result.durability)
        result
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

    private suspend fun probeDurabilityLocked(activeBackendScope: LocalStorageScope.Backend): ClientLocalStoreDurability {
        repeat(2) { attempt ->
            try {
                return store.probeDurability(activeBackendScope, DraftsStorageNamespace, NewSessionDraftKey)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: LocalStorageIOException) {
                if (attempt == 0 && !closed) {
                    delay(LeaderSwitchRetryDelayMs)
                } else {
                    logWarning("Local storage durability probe failed: ${failure.diagnosticSummary()}")
                    return ClientLocalStoreDurability.Unknown
                }
            } catch (failure: Throwable) {
                currentCoroutineContext().ensureActive()
                logWarning("Local storage durability probe failed: ${failure.diagnosticSummary()}")
                return ClientLocalStoreDurability.Unknown
            }
        }
        return ClientLocalStoreDurability.Unknown
    }

    private suspend fun persistDraftLocked(
        activeBackendScope: LocalStorageScope.Backend,
        key: String,
        text: String,
        retryOnIoFailure: Boolean = false,
    ): ClientLocalStoreDurability? {
        val payload = encodeDraftEnvelope(text, nowMs())
        val payloadBytes = payload.encodeToByteArray().size
        if (payloadBytes > MaxDraftPayloadBytes) {
            logWarning(
                "Skipping local draft persistence for '$key': encoded payload ($payloadBytes bytes) exceeds $MaxDraftPayloadBytes bytes.",
            )
            notifyWarningOnce(
                noticeKey = NoticeDraftTooLargeKey,
                message = "This draft exceeds the 64 KiB local storage limit. Your edit remains in memory, but cannot be saved locally until shortened.",
            )
            return null
        }
        val maxAttempts = if (retryOnIoFailure) 2 else 1
        repeat(maxAttempts) { attempt ->
            try {
                return store.putWithDurability(activeBackendScope, DraftsStorageNamespace, key, payload)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: LocalStorageCapacityException) {
                // Never silently evict other user-authored drafts when the namespace is full.
                logWarning(
                    "Local draft storage capacity exceeded for '$key'; keeping in-memory edit without evicting existing drafts.",
                )
                notifyWarningOnce(
                    noticeKey = NoticeDraftCapacityExceededKey,
                    message = "Local draft storage is full. Your current edit remains in memory, and older drafts were not deleted. Clear unused drafts or local browser data to resume saving.",
                )
                return null
            } catch (failure: LocalStorageValidationException) {
                logWarning("Skipping local draft persistence for '$key': ${failure.diagnosticSummary()}")
                if (failure.message?.contains("64 KiB", ignoreCase = true) == true) {
                    notifyWarningOnce(
                        noticeKey = NoticeDraftTooLargeKey,
                        message = "This draft exceeds the 64 KiB local storage limit. Your edit remains in memory, but cannot be saved locally until shortened.",
                    )
                }
                return null
            } catch (failure: LocalStorageIOException) {
                if (attempt == 0 && retryOnIoFailure && !closed) {
                    delay(LeaderSwitchRetryDelayMs)
                } else {
                    logWarning("Local draft persistence unavailable for '$key': ${failure.diagnosticSummary()}")
                    return null
                }
            } catch (failure: Throwable) {
                currentCoroutineContext().ensureActive()
                logWarning("Unexpected local draft persistence failure for '$key': ${failure.diagnosticSummary()}")
                return null
            }
        }
        return null
    }

    private suspend fun deleteDraftLocked(
        activeBackendScope: LocalStorageScope.Backend,
        key: String,
        retryOnIoFailure: Boolean = false,
    ): ClientLocalStoreDurability? {
        val maxAttempts = if (retryOnIoFailure) 2 else 1
        repeat(maxAttempts) { attempt ->
            try {
                return store.deleteWithDurability(activeBackendScope, DraftsStorageNamespace, key)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: LocalStorageValidationException) {
                logWarning("Skipping local draft deletion for '$key': ${failure.diagnosticSummary()}")
                return null
            } catch (failure: LocalStorageIOException) {
                if (attempt == 0 && retryOnIoFailure && !closed) {
                    delay(LeaderSwitchRetryDelayMs)
                } else {
                    logWarning("Local draft deletion unavailable for '$key': ${failure.diagnosticSummary()}")
                    return null
                }
            } catch (failure: Throwable) {
                currentCoroutineContext().ensureActive()
                logWarning("Unexpected local draft deletion failure for '$key': ${failure.diagnosticSummary()}")
                return null
            }
        }
        return null
    }

    private suspend fun restoreOpenTabs(
        activeBackendScope: LocalStorageScope.Backend,
        expected: ApplicationNavigationState,
    ): PersistedTabsSnapshot? {
        if (expected.tabs.isNotEmpty()) {
            tabsDirtiedOrNonEmpty = true
            return null
        }
        val readClearEpoch = clearEpoch
        val startedDuringClear = clearInFlight
        val read = readTabsRaw(activeBackendScope)
        currentCoroutineContext().ensureActive()
        return when (read) {
            TabsReadResult.IoFailure, TabsReadResult.Missing -> expected.toPersistedTabsSnapshot()
            is TabsReadResult.Value -> when (val decoded = decodeTabsSnapshot(read.raw)) {
                is VersionedSnapshotDecodeResult.UnsupportedVersion -> {
                    logWarning(
                        "Skipping persisted workspace tabs snapshot with unsupported future version ${decoded.version}; preserving stored record.",
                    )
                    expected.toPersistedTabsSnapshot()
                }
                VersionedSnapshotDecodeResult.Corrupted -> {
                    logWarning("Ignoring corrupted persisted workspace tabs snapshot and repairing storage.")
                    val repaired = currentNavigationSnapshot()
                    tabsIoMutex.withLock {
                        if (!closed) {
                            val durability = persistTabsLocked(activeBackendScope, repaired)
                            if (durability != null) {
                                observeDurability(durability)
                                if (durability == ClientLocalStoreDurability.Persistent ||
                                    durability == ClientLocalStoreDurability.InMemory
                                ) {
                                    persistentTabsReceipt = PersistedTabsReceipt(repaired, durability)
                                }
                            }
                        }
                    }
                    repaired
                }
                is VersionedSnapshotDecodeResult.Valid -> {
                    val snapshot = decoded.value
                    if (snapshot.tabs.isNotEmpty()) {
                        tabsDirtiedOrNonEmpty = true
                        viewModel.restoreTabs(expected, snapshot.tabs, snapshot.selected)
                    }
                    if (!closed &&
                        !startedDuringClear &&
                        !clearInFlight &&
                        readClearEpoch == clearEpoch &&
                        (read.durability == ClientLocalStoreDurability.Persistent ||
                            read.durability == ClientLocalStoreDurability.InMemory)
                    ) {
                        persistentTabsReceipt = PersistedTabsReceipt(snapshot, read.durability)
                    }
                    snapshot
                }
            }
        }
    }

    private suspend fun observeNavigationForTabsPersistence(
        activeBackendScope: LocalStorageScope.Backend,
        initialPersisted: PersistedTabsSnapshot?,
    ) {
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
                val startedEpoch = pageHideEpoch
                val durability = persistTabsLocked(activeBackendScope, snapshot, retryOnIoFailure = forceRetry)
                if (durability != null) {
                    observeDurability(durability)
                    lastAttemptedGeneration = expectedGeneration
                    if (durability == ClientLocalStoreDurability.Persistent) {
                        persistentTabsReceipt = PersistedTabsReceipt(snapshot, durability)
                        if (startedEpoch == pageHideEpoch && !pageHideFlushActive) {
                            sessionDurabilityInvalidatedByPageHide = false
                        }
                    } else if (durability == ClientLocalStoreDurability.InMemory) {
                        persistentTabsReceipt = PersistedTabsReceipt(snapshot, durability)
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

    private suspend fun readTabsRaw(activeBackendScope: LocalStorageScope.Backend): TabsReadResult = try {
        val result = store.getWithDurability(activeBackendScope, TabsStorageNamespace, OpenTabsStorageKey)
        if (!closed) observeDurability(result.durability)
        val raw = result.value
        if (raw == null) TabsReadResult.Missing else TabsReadResult.Value(raw, result.durability)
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

    private suspend fun persistTabsLocked(
        activeBackendScope: LocalStorageScope.Backend,
        snapshot: PersistedTabsSnapshot,
        retryOnIoFailure: Boolean = false,
    ): ClientLocalStoreDurability? {
        val payload = encodeTabsSnapshot(snapshot)
        val maxAttempts = if (retryOnIoFailure) 2 else 1
        repeat(maxAttempts) { attempt ->
            try {
                return store.putWithDurability(activeBackendScope, TabsStorageNamespace, OpenTabsStorageKey, payload)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: LocalStorageCapacityException) {
                logWarning("Workspace tabs persistence exceeded local storage capacity: ${failure.diagnosticSummary()}")
                return null
            } catch (failure: LocalStorageValidationException) {
                logWarning("Skipping workspace tabs persistence: ${failure.diagnosticSummary()}")
                return null
            } catch (failure: LocalStorageIOException) {
                if (attempt == 0 && retryOnIoFailure && !closed) {
                    delay(LeaderSwitchRetryDelayMs)
                } else {
                    logWarning("Workspace tabs persistence unavailable: ${failure.diagnosticSummary()}")
                    return null
                }
            } catch (failure: Throwable) {
                currentCoroutineContext().ensureActive()
                logWarning("Unexpected workspace tabs persistence failure: ${failure.diagnosticSummary()}")
                return null
            }
        }
        return null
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
