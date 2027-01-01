@file:OptIn(kotlin.js.ExperimentalWasmJsInterop::class)

package io.github.stream29.kodex.app.web

import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCwd
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.FixedLegacyResponses
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.LlmConfig
import io.github.stream29.kodex.app.settings.contract.resolveLegacyResponses
import io.github.stream29.kodex.app.settings.contract.responsesProviderFor
import io.github.stream29.kodex.frontend.component.composer.viewmodel.contract.ComposerLifecycle
import io.github.stream29.kodex.frontend.component.composer.viewmodel.contract.ComposerState
import io.github.stream29.kodex.frontend.component.composer.viewmodel.contract.ComposerSubmissionState
import io.github.stream29.kodex.frontend.component.composer.viewmodel.contract.ComposerViewModel
import io.github.stream29.kodex.frontend.component.application.viewmodel.contract.ApplicationNavigationOrigin
import io.github.stream29.kodex.frontend.component.application.viewmodel.contract.ApplicationNavigationState
import io.github.stream29.kodex.frontend.component.application.viewmodel.contract.ApplicationViewModel
import io.github.stream29.kodex.frontend.component.application.viewmodel.contract.DocumentPreviewMode
import io.github.stream29.kodex.frontend.component.application.viewmodel.contract.EnvironmentFilesRootKey
import io.github.stream29.kodex.frontend.component.application.viewmodel.contract.EnvironmentFilesViewModel
import io.github.stream29.kodex.frontend.component.application.viewmodel.contract.EnvironmentPreviewViewModel
import io.github.stream29.kodex.frontend.component.application.viewmodel.contract.FrontendToastHost
import io.github.stream29.kodex.frontend.component.application.viewmodel.contract.FrontendToastSeverity
import io.github.stream29.kodex.frontend.component.application.viewmodel.contract.MaxPersistedEnvironmentFileExpandedPaths
import io.github.stream29.kodex.frontend.component.application.viewmodel.contract.SidebarLocalSeed
import io.github.stream29.kodex.frontend.component.application.viewmodel.contract.SidebarSettingsViewModel
import io.github.stream29.kodex.frontend.component.application.viewmodel.contract.normalizeEnvironmentFileExpandedPath
import io.github.stream29.kodex.frontend.component.application.viewmodel.contract.normalizeEnvironmentFilesRootKey
import io.github.stream29.kodex.app.pathpicker.contract.DefaultMaxRecentDirectoriesPerEnvironment
import io.github.stream29.kodex.app.pathpicker.contract.RecentDirectoriesRegistry
import io.github.stream29.kodex.app.pathpicker.contract.boundRecentDirectories
import io.github.stream29.kodex.app.pathpicker.contract.isValidRecentDirectoryPath
import io.github.stream29.kodex.app.schedules.SchedulesCatalogManualFolds
import io.github.stream29.kodex.frontend.component.session.contract.AgentTabViewModel
import io.github.stream29.kodex.frontend.component.application.viewmodel.contract.DraftLocationOverride
import io.github.stream29.kodex.frontend.component.application.viewmodel.contract.DraftProviderOverride
import io.github.stream29.kodex.frontend.component.application.viewmodel.contract.NewSessionLocalOverrides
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
import io.github.stream29.kodex.utils.localstorage.ClientLocalStoreSnapshot
import io.github.stream29.kodex.utils.localstorage.ConditionalClientLocalStore
import io.github.stream29.kodex.utils.localstorage.LocalStorageCapacityException
import io.github.stream29.kodex.utils.localstorage.LocalStorageIOException
import io.github.stream29.kodex.utils.localstorage.LocalStorageScope
import io.github.stream29.kodex.utils.localstorage.LocalStorageValidationException
import kotlinx.browser.document
import kotlinx.browser.window
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.mapNotNull
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.add
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import org.kotlincrypto.hash.sha2.SHA256
import org.w3c.dom.events.Event
import kotlin.js.JsAny
import kotlin.js.Promise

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
private const val NewSessionOverrideSnapshotVersion: Int = 3
private const val LegacyV2NewSessionOverrideSnapshotVersion: Int = 2
private const val LegacyNewSessionOverrideSnapshotVersion: Int = 1
private const val PendingReselectionOverrideType: String = "pending_reselection"
private const val PathOnlyLocationOverrideKind: String = "path_only"
private const val EnvironmentLocationOverrideKind: String = "environment"
private val NewSessionOverrideV3Keys: Set<String> = setOf("v", "locationOverride", "providerOverride")
private val NewSessionOverrideV2Keys: Set<String> = setOf("v", "explicitLocation", "providerOverride")
private val LocationOverridePathOnlyKeys: Set<String> = setOf("kind", "cwd")
private val LocationOverrideEnvironmentKeys: Set<String> = setOf("kind", "environmentId", "path")
private const val CatalogFoldsSnapshotVersion: Int = 1
private const val RecentDirsSnapshotVersion: Int = 1
private const val EnvFileFoldsSnapshotVersion: Int = 1
private const val MaxDraftPayloadBytes: Int = 65_536

private const val NoticeDraftCapacityExceededKey: String = "local-persistence:draft-capacity-exceeded"
private const val NoticeDraftTooLargeKey: String = "local-persistence:draft-too-large"
private const val NoticeInMemoryFallbackKey: String = "local-persistence:in-memory-fallback"
private const val NoticeDraftReadKey: String = "local-persistence:draft-read"
private const val NoticeTabsReadKey: String = "local-persistence:tabs-read"
private const val LeaderSwitchRetryDelayMs: Long = 150L

/** Matches `LocalStorageValidation.kt`'s `backendKeyPattern`. */
internal val BackendInstanceIdPattern: Regex = Regex("[a-zA-Z0-9._-]{1,128}")

/** Account data removed on sign-out, never from an unowned legacy namespace. */
internal val BackendBusinessNamespaces: Set<String> = linkedSetOf(
    DraftsStorageNamespace,
    TabsStorageNamespace,
    NewSessionOverrideStorageNamespace,
    CatalogFoldsStorageNamespace,
    RecentDirsStorageNamespace,
    EnvFileFoldsStorageNamespace,
)

/** Preferences share the account partition but survive sign-out until explicitly cleared. */
private val AccountPreferenceNamespaces: Set<String> = linkedSetOf(
    SidebarsStorageNamespace,
    PreviewModeStorageNamespace,
)

private val PersistenceJson: Json = Json {
    encodeDefaults = true
    ignoreUnknownKeys = false
}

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

internal data class PersistedTabsSnapshot(
    val tabs: List<AgentId>,
    val selected: AgentId?,
)

internal enum class BrowserSaveIntent { Normal, Verify, RetrySave }

internal data class BrowserPersistenceFlushResult(
    val confirmed: Boolean,
    val reason: String,
    val snapshotToken: Long? = null,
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

private enum class DraftPhase { Reading, Applying, Ready }

private class TrackedComposerRecord(
    val key: String,
    val composer: ComposerViewModel,
    val tab: AgentTabViewModel?,
    var phase: DraftPhase = DraftPhase.Reading,
)

// Persistent is evidence for an intentional clear only. Reload still needs a fresh shared snapshot.
private enum class Evidence { None, Persistent, Discardable, Protected, RescueUnknown }

private open class Content(var touched: Boolean) {
    var needsWrite = touched
    var evidence = Evidence.None
    val cleared get() = evidence == Evidence.Discardable || evidence == Evidence.Protected || evidence == Evidence.RescueUnknown
    val required get() = touched && evidence != Evidence.Discardable
}

private class DraftContent(
    val composer: ComposerViewModel,
    val tab: AgentTabViewModel?,
    val text: String,
    var revision: Long,
    touched: Boolean,
) : Content(touched)

private sealed interface TabsWriteBasis {
    data object Command : TabsWriteBasis
    class Exact(val raw: String, val persistentWrite: Boolean) : TabsWriteBasis
    data object None : TabsWriteBasis
}

// Automatic removals share the condition, never the receipt for a different projection.
private class TabsSegment(var basis: TabsWriteBasis)

private class TabsContent(
    val snapshot: PersistedTabsSnapshot,
    touched: Boolean,
    val segment: TabsSegment,
) : Content(touched) {
    var removal: ApplicationNavigationOrigin.InitialNotFound? = null

    fun afterRemoval(next: PersistedTabsSnapshot): TabsContent {
        if (snapshot == next) return this
        return TabsContent(next, touched = true, segment = segment).also { successor ->
            successor.evidence = when (evidence) {
                Evidence.None, Evidence.Persistent -> Evidence.None
                Evidence.Protected -> if (next.tabs.isEmpty()) Evidence.Discardable else Evidence.Protected
                Evidence.Discardable, Evidence.RescueUnknown -> evidence
            }
            if (successor.cleared) successor.needsWrite = false
        }
    }
}

private abstract class PendingWrite {
    abstract val content: Content
    var debounce: Job? = null
    var attempting = false
    var retryOnly = false
}

private class PendingDraftWrite(val tracked: TrackedComposerRecord, override val content: DraftContent) : PendingWrite() {
    val revision = content.revision
    val firstDelete get() = content.text.isBlank() && !retryOnly
}
private class PendingTabsWrite(
    override val content: TabsContent,
    val rescue: (() -> Boolean)? = null,
) : PendingWrite() {
    val encoded by lazy { encodeTabsSnapshot(content.snapshot) }
    val exact get() = if (rescue == null) content.segment.basis as? TabsWriteBasis.Exact else null

    fun written(medium: ClientLocalStoreDurability) {
        content.segment.basis = TabsWriteBasis.Exact(encoded, medium == ClientLocalStoreDurability.Persistent)
    }
}

private data class LiveDraft(
    val content: DraftContent,
    val revision: Long,
    val tracked: TrackedComposerRecord?,
    val restoring: Boolean,
)

private data class LiveWorkspace(
    val drafts: Map<String, LiveDraft>,
    val navigation: TabsContent,
)

private class WritesBeforeClear(val drafts: Set<DraftContent>, val tabs: TabsSegment?)

private class ClearSample<T : Content>(val content: T, val slot: PendingWrite?) {
    private var saved = content.evidence == Evidence.Persistent

    fun revoke(current: T? = null) {
        if (content.evidence == Evidence.Persistent || current?.evidence == Evidence.Persistent) saved = true
        content.needsWrite = false
        current?.needsWrite = false
    }

    fun cleared(empty: Boolean, current: T? = null): Evidence = when {
        empty -> Evidence.Discardable
        current?.evidence == Evidence.RescueUnknown -> Evidence.RescueUnknown
        saved || content.evidence == Evidence.Discardable -> Evidence.Discardable
        content.evidence == Evidence.RescueUnknown -> Evidence.RescueUnknown
        else -> Evidence.Protected
    }
}

internal fun encodeDraftEnvelope(text: String): String = buildJsonObject {
    put("text", text)
}.toString()

internal fun decodeDraftEnvelope(raw: String): String {
    val parsed = try {
        Json.parseToJsonElement(raw)
    } catch (_: Exception) {
        return raw
    }
    val obj = parsed as? JsonObject ?: return raw
    val text = obj["text"] as? JsonPrimitive ?: return raw
    if (!text.isString) return raw
    // Retain the legacy envelope discriminator: malformed envelopes are literal drafts.
    when (val timestamp = obj["t"]) {
        null, JsonNull -> Unit
        is JsonPrimitive -> if (timestamp.isString || timestamp.longOrNull == null) return raw
        else -> return raw
    }
    return text.content
}

internal fun boundPersistedTabs(
    tabs: List<AgentId>,
    selected: AgentId?,
    maxTabs: Int = MaxPersistedOpenTabs,
): PersistedTabsSnapshot {
    val distinct = tabs.distinct()
    val validSelected = selected?.takeIf { it in distinct }
    return persistedTabsFromTail(distinct.takeLast(maxTabs), validSelected)
}

private fun persistedTabsFromTail(tail: List<AgentId>, selected: AgentId?): PersistedTabsSnapshot {
    val bounded = if (selected == null || selected in tail) {
        tail
    } else {
        listOf(selected) + tail.takeLast(tail.size - 1)
    }
    return PersistedTabsSnapshot(bounded, selected)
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

private fun encodeProviderOverride(override: DraftProviderOverride): JsonObject = when (override) {
    DraftProviderOverride.PendingReselection -> buildJsonObject {
        put("type", PendingReselectionOverrideType)
    }
    is DraftProviderOverride.Selected -> {
        val encoded = PersistenceJson.encodeToJsonElement(LlmConfig.serializer(), override.configuration).jsonObject
        when (override.configuration) {
            is LlmConfig.Codex -> if (encoded["tier"] == JsonNull) JsonObject(encoded - "tier") else encoded
            is LlmConfig.Gemini -> if (encoded["thinkingLevel"] == JsonNull) JsonObject(encoded - "thinkingLevel") else encoded
            is LlmConfig.DeepSeek, is LlmConfig.Acp -> encoded
        }
    }
}

private fun encodeLocationOverride(override: DraftLocationOverride): JsonObject = when (override) {
    is DraftLocationOverride.PathOnly -> buildJsonObject {
        put("kind", PathOnlyLocationOverrideKind)
        put("cwd", PersistenceJson.encodeToJsonElement(AgentCwd.serializer(), override.cwd))
    }
    is DraftLocationOverride.Environment -> buildJsonObject {
        put("kind", EnvironmentLocationOverrideKind)
        put("environmentId", override.environmentId)
        override.path?.let { put("path", it) }
    }
}

private fun decodeLocationOverrideV3(element: JsonElement): Pair<Boolean, DraftLocationOverride?> {
    if (element is JsonNull) return true to null
    val obj = element as? JsonObject ?: return false to null
    val kind = (obj["kind"] as? JsonPrimitive)?.takeIf { it.isString }?.content ?: return false to null
    return try {
        when (kind) {
            PathOnlyLocationOverrideKind -> {
                if (obj.keys != LocationOverridePathOnlyKeys) return false to null
                val cwd = PersistenceJson.decodeFromJsonElement(AgentCwd.serializer(), obj.getValue("cwd"))
                true to DraftLocationOverride.PathOnly(cwd)
            }
            EnvironmentLocationOverrideKind -> {
                if (!LocationOverrideEnvironmentKeys.containsAll(obj.keys) || "environmentId" !in obj) {
                    return false to null
                }
                val envPrimitive = obj["environmentId"] as? JsonPrimitive ?: return false to null
                if (!envPrimitive.isString) return false to null
                val path = when (val pathElement = obj["path"]) {
                    null, JsonNull -> null
                    is JsonPrimitive -> {
                        if (!pathElement.isString) return false to null
                        pathElement.content
                    }
                    else -> return false to null
                }
                true to DraftLocationOverride.Environment(envPrimitive.content, path)
            }
            else -> false to null
        }
    } catch (_: Exception) {
        false to null
    }
}

private fun decodeProviderOverrideElement(element: JsonElement?): Pair<Boolean, DraftProviderOverride?> = when (element) {
    null, JsonNull -> true to null
    is JsonObject -> {
        val type = element["type"]
        if (type is JsonPrimitive && type.isString && type.content == PendingReselectionOverrideType) {
            if (element.keys != setOf("type")) false to null
            else true to DraftProviderOverride.PendingReselection
        } else {
            true to DraftProviderOverride.Selected(
                PersistenceJson.decodeFromJsonElement(LlmConfig.serializer(), element),
            )
        }
    }
    else -> false to null
}

internal fun encodeNewSessionOverridesSnapshot(overrides: NewSessionLocalOverrides): String = buildJsonObject {
    put("v", NewSessionOverrideSnapshotVersion)
    overrides.locationOverride?.let { location ->
        put("locationOverride", encodeLocationOverride(location))
    }
    overrides.providerOverride?.let { provider ->
        put("providerOverride", encodeProviderOverride(provider))
    }
}.toString()

internal fun decodeNewSessionOverridesSnapshot(
    raw: String,
    resolveLegacyResponses: (FixedLegacyResponses) -> LlmConfig.Responses? = { null },
): VersionedSnapshotDecodeResult<NewSessionLocalOverrides> {
    val parsed = try {
        Json.parseToJsonElement(raw)
    } catch (_: Exception) {
        return VersionedSnapshotDecodeResult.Corrupted
    }
    val obj = parsed as? JsonObject ?: return VersionedSnapshotDecodeResult.Corrupted
    val versionPrimitive = obj["v"] as? JsonPrimitive ?: return VersionedSnapshotDecodeResult.Corrupted
    if (versionPrimitive.isString) return VersionedSnapshotDecodeResult.Corrupted
    val version = versionPrimitive.intOrNull ?: return VersionedSnapshotDecodeResult.Corrupted
    return when {
        version > NewSessionOverrideSnapshotVersion -> VersionedSnapshotDecodeResult.UnsupportedVersion(version)
        version == NewSessionOverrideSnapshotVersion -> decodeNewSessionOverridesV3(obj)
        version == LegacyV2NewSessionOverrideSnapshotVersion -> decodeNewSessionOverridesV2(obj)
        version == LegacyNewSessionOverrideSnapshotVersion -> decodeNewSessionOverridesV1(obj, resolveLegacyResponses)
        else -> VersionedSnapshotDecodeResult.Corrupted
    }
}

private fun decodeNewSessionOverridesV3(
    obj: JsonObject,
): VersionedSnapshotDecodeResult<NewSessionLocalOverrides> = try {
    if (!NewSessionOverrideV3Keys.containsAll(obj.keys)) {
        VersionedSnapshotDecodeResult.Corrupted
    } else {
        val locationResult = obj["locationOverride"]?.let(::decodeLocationOverrideV3) ?: (true to null)
        val providerResult = decodeProviderOverrideElement(obj["providerOverride"])
        if (!locationResult.first || !providerResult.first) {
            VersionedSnapshotDecodeResult.Corrupted
        } else {
            VersionedSnapshotDecodeResult.Valid(
                NewSessionLocalOverrides(
                    locationOverride = locationResult.second,
                    providerOverride = providerResult.second,
                ),
            )
        }
    }
} catch (_: Exception) {
    VersionedSnapshotDecodeResult.Corrupted
}

private fun decodeNewSessionOverridesV2(
    obj: JsonObject,
): VersionedSnapshotDecodeResult<NewSessionLocalOverrides> = try {
    if (!NewSessionOverrideV2Keys.containsAll(obj.keys)) {
        VersionedSnapshotDecodeResult.Corrupted
    } else {
        val explicitLocation = when (val element = obj["explicitLocation"]) {
            null, JsonNull -> null
            else -> PersistenceJson.decodeFromJsonElement(AgentCwd.serializer(), element)
                .let { DraftLocationOverride.Environment(it.environmentId, it.path) }
        }
        val providerResult = decodeProviderOverrideElement(obj["providerOverride"])
        if (!providerResult.first) {
            VersionedSnapshotDecodeResult.Corrupted
        } else {
            VersionedSnapshotDecodeResult.Valid(
                NewSessionLocalOverrides(
                    locationOverride = explicitLocation,
                    providerOverride = providerResult.second,
                ),
            )
        }
    }
} catch (_: Exception) {
    VersionedSnapshotDecodeResult.Corrupted
}

private fun decodeNewSessionOverridesV1(
    obj: JsonObject,
    resolveLegacyResponses: (FixedLegacyResponses) -> LlmConfig.Responses?,
): VersionedSnapshotDecodeResult<NewSessionLocalOverrides> {
    val explicitLocation = try {
        when (val element = obj["explicitLocation"]) {
            null, JsonNull -> null
            else -> PersistenceJson.decodeFromJsonElement(AgentCwd.serializer(), element)
                .let { DraftLocationOverride.Environment(it.environmentId, it.path) }
        }
    } catch (_: Exception) {
        return VersionedSnapshotDecodeResult.Corrupted
    }
    val providerOverride = when (val element = obj["providerOverride"]) {
        null, JsonNull -> null
        else -> decodeLegacyProviderOverrideV1(element, resolveLegacyResponses)
            ?: DraftProviderOverride.PendingReselection
    }
    return VersionedSnapshotDecodeResult.Valid(
        NewSessionLocalOverrides(
            locationOverride = explicitLocation,
            providerOverride = providerOverride,
        ),
    )
}

private fun decodeLegacyProviderOverrideV1(
    element: JsonElement,
    resolveLegacyResponses: (FixedLegacyResponses) -> LlmConfig.Responses?,
): DraftProviderOverride.Selected? {
    val obj = element as? JsonObject ?: return null
    val type = (obj["type"] as? JsonPrimitive)?.takeIf { it.isString }?.content ?: return null
    val fields = JsonObject(obj - "type")
    return try {
        when (type) {
            "responses" -> {
                val normalized = if (fields["serviceTier"] == JsonPrimitive("default")) {
                    JsonObject(fields - "serviceTier")
                } else {
                    fields
                }
                val legacy = PersistenceJson.decodeFromJsonElement(FixedLegacyResponses.serializer(), normalized)
                resolveLegacyResponses(legacy)?.let(DraftProviderOverride::Selected)
            }
            "gemini_interactions" -> {
                if ("thinkingLevel" in fields) return null
                val normalized = if ("reasoningEffort" in fields) {
                    JsonObject(fields - "reasoningEffort" + ("thinkingLevel" to fields.getValue("reasoningEffort")))
                } else {
                    fields
                }
                DraftProviderOverride.Selected(
                    PersistenceJson.decodeFromJsonElement(LlmConfig.Gemini.serializer(), normalized),
                )
            }
            "acp" -> {
                if ("overrides" in fields) return null
                val normalized = if ("configOverrides" in fields) {
                    JsonObject(fields - "configOverrides" + ("overrides" to fields.getValue("configOverrides")))
                } else {
                    JsonObject(fields + ("overrides" to JsonObject(emptyMap())))
                }
                DraftProviderOverride.Selected(
                    PersistenceJson.decodeFromJsonElement(LlmConfig.Acp.serializer(), normalized),
                )
            }
            else -> null
        }
    } catch (_: Exception) {
        null
    }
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
    suspend fun readNamespaceSafe(namespace: String): Map<String, String>? = try {
        store.getNamespace(backendScope, namespace)
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (failure: Throwable) {
        currentCoroutineContext().ensureActive()
        logWarning("Could not preload local '$namespace' entries: ${failure.diagnosticSummary()}")
        null
    }

    val foldsEntries = readNamespaceSafe(CatalogFoldsStorageNamespace).orEmpty()
    val sessionFolds = foldsEntries[SessionCatalogFoldsSpec.storageKey]?.let {
        decodeNonEmptyCatalogFolds(it, SessionCatalogFoldsSpec, logWarning)
    }
    val tasksFolds = foldsEntries[TasksCatalogFoldsSpec.storageKey]?.let {
        decodeNonEmptyCatalogFolds(it, TasksCatalogFoldsSpec, logWarning)
    }
    val schedulesFolds = foldsEntries[SchedulesCatalogFoldsSpec.storageKey]?.let {
        decodeNonEmptyCatalogFolds(it, SchedulesCatalogFoldsSpec, logWarning)
    }

    val recentDirsMap = readNamespaceSafe(RecentDirsStorageNamespace)?.let {
        decodeRecentDirsNamespace(it, logWarning)
    }
    val envFileFoldsMap = decodeEnvFileFoldsNamespace(
        readNamespaceSafe(EnvFileFoldsStorageNamespace).orEmpty(),
        logWarning,
    )
    return WorkspaceLocalSeed(
        sessionCatalogFolds = sessionFolds,
        tasksCatalogFolds = tasksFolds,
        schedulesCatalogFolds = schedulesFolds,
        recentDirectories = recentDirsMap,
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
    backendScope: LocalStorageScope.Backend,
    logWarning: (String) -> Unit = ::logBrowserPersistenceWarning,
): SidebarLocalSeed? {
    val raw = try {
        store.get(backendScope, SidebarsStorageNamespace, SidebarsStorageKey)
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
    backendScope: LocalStorageScope.Backend,
): ClientLocalStoreDurability = store.clearNamespaces(
    mapOf(backendScope to (AccountPreferenceNamespaces + BackendBusinessNamespaces)),
)

// The caller owns the I/O lock and the attempt. Only a null *after* beforeMutation is a CAS miss.
private suspend inline fun <T> ClientLocalStore.writeVersionedLocked(
    scope: LocalStorageScope,
    namespace: String,
    key: String,
    decode: (String) -> VersionedSnapshotDecodeResult<T>,
    logWarning: (String) -> Unit,
    current: () -> Boolean,
    beforeMutation: () -> Unit = {},
    payload: (T?, ClientLocalStoreDurability) -> String?,
): ClientLocalStoreDurability? {
    val conditional = this as? ConditionalClientLocalStore
    val read = conditional?.readForComparison(scope, namespace, key)
    currentCoroutineContext().ensureActive()
    if (!current()) return null
    if (conditional == null || read == null) {
        logWarning("Skipping '$namespace/$key': exact comparison unavailable.")
        return null
    }
    val expected = read.value
    // Only the decoder skips a single BOM. The atomic comparison always includes it.
    val decoded = when {
        expected == null -> null
        !expected.startsWith('\uFEFF') -> decode(expected)
        namespace == PreviewModeStorageNamespace || namespace == RecentDirsStorageNamespace ||
            expected.startsWith("\uFEFF\uFEFF") -> {
            logWarning("Skipping '$namespace/$key': ambiguous leading BOM.")
            return null
        }
        else -> decode(expected.substring(1)).also {
            if (it !is VersionedSnapshotDecodeResult.Valid) {
                logWarning("Skipping '$namespace/$key': no supported snapshot after leading BOM.")
                return null
            }
        }
    }
    if (decoded is VersionedSnapshotDecodeResult.UnsupportedVersion) {
        logWarning("Preserving '$namespace/$key': unsupported version ${decoded.version}.")
        return null
    }
    val stored = if (decoded is VersionedSnapshotDecodeResult.Valid) decoded.value else null
    val value = payload(stored, read.durability)
    currentCoroutineContext().ensureActive()
    if (!current()) return null
    beforeMutation()
    val durability = conditional.compareAndSetWithDurability(scope, namespace, key, expected, value)
    if (durability == null) logWarning("Skipping '$namespace/$key': stored value changed.")
    return durability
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
        val namespace: String,
        val key: String,
        val write: suspend () -> ClientLocalStoreDurability?,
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
    ): Map<String, String>? {
        if (closed || storageScope == null) return null
        return try {
            store.getNamespace(storageScope, namespace)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: LocalStorageValidationException) {
            logWarning("Skipping non-blocking local namespace read '$namespace': ${failure.diagnosticSummary()}")
            null
        } catch (failure: LocalStorageIOException) {
            logWarning("Non-blocking local namespace read unavailable for '$namespace': ${failure.diagnosticSummary()}")
            null
        } catch (failure: Throwable) {
            currentCoroutineContext().ensureActive()
            logWarning("Unexpected non-blocking local namespace read failure for '$namespace': ${failure.diagnosticSummary()}")
            null
        }
    }

    fun <T> scheduleWrite(
        channelKey: String,
        storageScope: LocalStorageScope?,
        namespace: String,
        key: String,
        debounceMs: Long,
        decode: (String) -> VersionedSnapshotDecodeResult<T>,
        encode: (T?) -> String?,
    ) {
        if (closed || storageScope == null) return
        pendingEntries.remove(channelKey)?.job?.cancel()
        lateinit var entry: PendingEntry
        val writeJob = scope.launch(start = CoroutineStart.LAZY) {
            if (debounceMs > 0L) delay(debounceMs)
            writeNow(channelKey, entry, fromFlush = false)
        }
        val write: suspend () -> ClientLocalStoreDurability? = {
            store.writeVersionedLocked(
                storageScope, namespace, key, decode, logWarning, current = { !closed },
            ) { stored, _ -> encode(stored) }
        }
        entry = PendingEntry(namespace, key, write, writeJob)
        pendingEntries[channelKey] = entry
        writeJob.invokeOnCompletion {
            if (pendingEntries[channelKey] === entry) pendingEntries.remove(channelKey)
        }
        writeJob.start()
    }

    fun scheduleRecentDirectoriesWrite(
        channelKey: String,
        storageScope: LocalStorageScope?,
        normalizedEnvironmentId: String,
        boundedDirectories: List<String>,
        mergeStoredHistory: Boolean,
        debounceMs: Long,
    ) {
        val targetScope = storageScope ?: return
        val namespace = RecentDirsStorageNamespace
        val key = recentDirsStorageKey(normalizedEnvironmentId)
        if (targetScope !is LocalStorageScope.Backend || !BackendInstanceIdPattern.matches(targetScope.backendKey)) {
            logWarning("Skipping '$namespace/$key': invalid backend scope.")
            return
        }
        scheduleWrite(channelKey, targetScope, namespace, key, debounceMs, ::decodeRecentDirsSnapshot) { storedEntry ->
            if (boundedDirectories.isEmpty()) return@scheduleWrite null
            val directories = if (
                mergeStoredHistory &&
                boundedDirectories.size < DefaultMaxRecentDirectoriesPerEnvironment &&
                storedEntry != null &&
                storedEntry.environmentId == normalizedEnvironmentId &&
                recentDirsStorageKey(storedEntry.environmentId) == key
            ) {
                boundRecentDirectories(
                    boundedDirectories + storedEntry.directories,
                    DefaultMaxRecentDirectoriesPerEnvironment,
                )
            } else boundedDirectories
            encodeRecentDirsSnapshot(normalizedEnvironmentId, directories)
        }
    }

    private suspend fun writeNow(channelKey: String, entry: PendingEntry, fromFlush: Boolean) {
        ioMutex.withLock {
            currentCoroutineContext().ensureActive()
            if (closed || pendingEntries[channelKey] !== entry) return
            pendingEntries.remove(channelKey)
            if (fromFlush) entry.job.cancel()
            val namespace = entry.namespace
            val key = entry.key
            try {
                val durability = entry.write()
                currentCoroutineContext().ensureActive()
                if (!closed && durability != null) onDurability(durability)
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

internal data class AutoReloadPersistenceBlock(
    val reason: String,
    val retrySaveRequired: Boolean = false,
)

internal class BrowserLocalPersistenceBarrier(
    val store: ClientLocalStore,
    val controller: BrowserLocalPersistenceController?,
    private val backendScope: LocalStorageScope.Backend,
) {
    private var storeClosed = false

    fun start() {
        controller?.start()
    }

    fun launchFlushForRecovery(
        intent: BrowserSaveIntent,
        current: () -> Boolean,
    ): Deferred<BrowserPersistenceFlushResult>? = controller?.launchFlushPendingWithReceipt(intent, current)

    fun inspectAutoReloadBlock(): AutoReloadPersistenceBlock? {
        if (storeClosed) return AutoReloadPersistenceBlock("persistence-closed")
        val activeController = controller ?: return AutoReloadPersistenceBlock("persistence-unregistered")
        return activeController.inspectAutoReloadBlock()
    }

    fun matchesConfirmedSnapshot(token: Long): Boolean {
        if (storeClosed) return false
        return controller?.matchesConfirmedSnapshot(token) == true
    }

    suspend fun drainForExit() {
        if (!storeClosed) controller?.drainPending(sampleCurrentDrafts = false)
    }

    suspend fun hasUnsentDrafts(): Boolean {
        if (storeClosed) return false
        return controller?.hasUnsentDrafts() ?: false
    }

    /**
     * Stops the persistence controller write loop and waits for any in-flight controller work to
     * finish, then clears the active account’s business data while preserving its UI preferences.
     */
    suspend fun stopControllerAndClearBackendData() {
        withContext(NonCancellable) {
            controller?.closeAndJoin()
            if (!storeClosed) {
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

    /** Clears only this account’s partition; does not change cloud state. */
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
    private val backendScope: LocalStorageScope.Backend,
    private val sidebarSettings: SidebarSettingsViewModel? = null,
    private val preloadedSidebarSeed: SidebarLocalSeed? = null,
    private val preloadedWorkspaceSeed: WorkspaceLocalSeed? = null,
    private val toastHost: FrontendToastHost? = viewModel.toastHost,
    private val draftDebounceMs: Long = DefaultDraftDebounceMs,
    private val tabsDebounceMs: Long = DefaultTabsDebounceMs,
    private val preferenceDebounceMs: Long = DefaultPreferenceDebounceMs,
    private val registerPageFlush: ((() -> Unit) -> AutoCloseable)? = null,
    private val registerBeforePageHideFlush: (((() -> Promise<JsAny?>)) -> AutoCloseable)? = null,
    private val registerPageHide: ((() -> Unit) -> AutoCloseable)? = null,
    private val logWarning: (String) -> Unit = ::logBrowserPersistenceWarning,
) : AutoCloseable {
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
    private var tabsRestoreCompleted = false
    private var tabsRestoreJob: Job? = null

    /** Empty, corrupt and untouched snapshots all finish here. */
    suspend fun awaitTabsRestored(): Boolean {
        tabsRestoreJob?.join()
        return !closed && tabsRestoreCompleted
    }

    private var navigationJob: Job? = null
    private var tabIndex: Pair<List<AgentTabViewModel>, Map<AgentId, AgentTabViewModel>>? = null
    private val canPersistTabs: Boolean
        get() = !closed && tabsRestoreCompleted && navigationJob?.isActive == true
    private val draftContents = mutableMapOf<String, DraftContent>()
    private var tabsContent: TabsContent? = null
    private var drainFailed = false
    private val lastScheduledRecentDirs = mutableMapOf<String, List<String>>()
    private var lastScheduledEnvFileFolds: Map<EnvironmentFilesRootKey, List<String>> = emptyMap()
    private var sessionDurabilityInvalidatedByPageHide = false
    private var pageHideEpoch: Long = 0L
    private var pageHideFlushCount = 0
    private val pageHideFlushActive get() = pageHideFlushCount > 0
    /** @property restoreWindow `null` while inside the clear critical section. */
    private var restoreWindow: Any? = Any()
    private var pageFlushRegistration: AutoCloseable? = null
    private var beforePageHideFlushRegistration: AutoCloseable? = null
    private var pageHideRegistration: AutoCloseable? = null
    private data class ConfirmedWorkspaceSnapshot(
        val token: Long,
        val live: LiveWorkspace,
        val pageHideEpoch: Long,
    )

    private var confirmedSnapshotSeq: Long = 0L
    private var lastConfirmedSnapshot: ConfirmedWorkspaceSnapshot? = null
    private var started = false
    private var closed = false

    fun start() {
        if (started || closed) return
        started = true
        val defaultPageFlush = registerPageFlush == ::registerBrowserPageFlush
        val effectiveBeforePageHideRegistrar = registerBeforePageHideFlush
            ?: if (defaultPageFlush) ::registerBrowserSqliteBeforePageHideFlush else null
        beforePageHideFlushRegistration = try {
            effectiveBeforePageHideRegistrar?.invoke(::schedulePageHideFlushPromise)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Throwable) {
            logWarning("Failed to register SQLite pagehide flush coordinator: ${failure.diagnosticSummary()}")
            null
        }
        pageFlushRegistration = try {
            if (defaultPageFlush && registerBeforePageHideFlush == null && beforePageHideFlushRegistration != null) {
                registerBrowserPageListeners(::schedulePageFlush, ::beginBrowserPageHide)
            } else {
                registerPageFlush?.invoke(::schedulePageFlush)
            }
        } catch (cancelled: CancellationException) {
            releasePageFlush()
            throw cancelled
        } catch (failure: Throwable) {
            logWarning("Failed to register browser page flush listeners: ${failure.diagnosticSummary()}")
            null
        }
        val effectivePageHideRegistrar = registerPageHide ?: if (defaultPageFlush) ::registerBrowserPageHide else null
        pageHideRegistration = try {
            effectivePageHideRegistrar?.invoke(::onPageHide)
        } catch (cancelled: CancellationException) {
            releasePageFlush()
            throw cancelled
        } catch (failure: Throwable) {
            logWarning("Failed to register browser pagehide durability listener: ${failure.diagnosticSummary()}")
            null
        }
        controllerJob.invokeOnCompletion { releasePageFlush() }

        // Unpartitioned drafts and tabs have no provable owner. Never adopt them on first sign-in.
        val activeBackendScope = backendScope
        // Probe initial store durability once so :memory: fallback surfaces a clear one-time notice immediately.
        controllerScope.launch {
            val durability = try {
                store.probeDurability(activeBackendScope, SidebarsStorageNamespace, SidebarsStorageKey)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Throwable) {
                ClientLocalStoreDurability.Unknown
            }
            if (!closed) observeDurability(durability)
        }

        // Account-scoped UI preferences use the non-blocking channel.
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

        val initialNavigation = viewModel.navigation.value
        val initialTabs = alignTabs(initialNavigation)
        controllerScope.launch {
            if (!closed) observeComposer(activeBackendScope, NewSessionDraftKey, viewModel.newSession.composer)
        }
        navigationJob = controllerScope.launch {
            if (!closed) observeNavigation(activeBackendScope)
        }
        tabsRestoreJob = controllerScope.launch {
            if (closed) return@launch
            restoreOpenTabs(activeBackendScope, initialNavigation, initialTabs)
            currentCoroutineContext().ensureActive()
            if (closed) return@launch
            tabsRestoreCompleted = true
            // Changes observed during restore need not be emitted again.
            alignTabs()
        }
        controllerScope.launch {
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
        viewModel.recentDirectories?.let { registry ->
            controllerScope.launch {
                if (!closed) restoreAndObserveRecentDirectories(activeBackendScope, registry)
            }
        }
        viewModel.environmentFiles?.let { files ->
            controllerScope.launch {
                if (!closed) restoreAndObserveEnvironmentFileFolds(activeBackendScope, files)
            }
        }
    }

    internal fun onPageHide() {
        if (closed) return
        pageHideEpoch++
        lastConfirmedSnapshot = null
        sessionDurabilityInvalidatedByPageHide = true
    }

    internal suspend fun hasUnsentDrafts(): Boolean {
        fun hasLiveDraft() = sampleDrafts().values.any { it.content.text.isNotBlank() }
        if (hasLiveDraft()) return true
        val storedDraft = try {
            store.getNamespace(backendScope, DraftsStorageNamespace).values.any { raw ->
                decodeDraftEnvelope(raw).isNotBlank()
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Throwable) {
            currentCoroutineContext().ensureActive()
            logWarning("Could not inspect stored drafts before sign-out: ${failure.diagnosticSummary()}")
            false
        }
        // Editors keep accepting input while the namespace read is suspended, even if it fails.
        return hasLiveDraft() || storedDraft
    }

    internal suspend fun clearAllLocalBrowserData(): ClientLocalStoreDurability {
        return flushMutex.withLock {
            val drafts = sampleDrafts().mapValues { (key, draft) -> ClearSample(draft.content, pendingDrafts[key]) }
            val tabs = ClearSample(alignTabs(), pendingTabsFlush)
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
                        restoreWindow = null
                        lastConfirmedSnapshot = null
                        try {
                            val written = revokeBeforeClear(drafts, tabs)
                            val medium = clearAllBrowserLocalStorage(store, backendScope)
                            currentCoroutineContext().ensureActive()
                            if (!closed && medium == ClientLocalStoreDurability.Persistent) {
                                finishClear(drafts, tabs, written)
                            }
                            medium
                        } finally {
                            restoreWindow = Any()
                        }
                    }
                }
            }
        }
    }

    private fun revokeBeforeClear(
        drafts: Map<String, ClearSample<DraftContent>>,
        tabs: ClearSample<TabsContent>,
    ): WritesBeforeClear {
        for ((key, sample) in drafts) {
            sample.revoke()
            val pending = pendingDrafts[key] ?: continue
            if (pending === sample.slot || pending.content === sample.content) removeDraftSlot(key)
        }
        val sampled = tabs.content.segment
        sampled.basis = TabsWriteBasis.None
        if (pendingTabsFlush?.content?.segment === sampled) removeTabsSlot()
        // Align only after revocation. A first delete may have held back a later edit.
        sampleDrafts()
        val navigation = alignTabs()
        // Only a known completed save can need replacing. Never replay a lost write receipt.
        val written = draftContents.values.filterTo(mutableSetOf()) { it.evidence == Evidence.Persistent }
        val segment = navigation.segment
        tabs.revoke(navigation.takeIf { segment === sampled })
        val writtenTabs = segment.takeIf {
            it !== sampled && (it.basis as? TabsWriteBasis.Exact)?.persistentWrite == true
        }
        if (navigation.evidence == Evidence.Persistent) navigation.evidence = Evidence.None
        for (content in written) content.evidence = Evidence.None
        return WritesBeforeClear(written, writtenTabs)
    }

    private fun finishClear(
        drafts: Map<String, ClearSample<DraftContent>>,
        tabs: ClearSample<TabsContent>,
        written: WritesBeforeClear,
    ) {
        // A delayed first observation can have installed another slot for the sampled content.
        for ((key, sample) in drafts) {
            if (pendingDrafts[key]?.content === sample.content) removeDraftSlot(key)
        }
        for ((key, live) in sampleDrafts()) {
            val content = live.content
            val sample = drafts[key]
            if (sample != null && content === sample.content) {
                content.evidence = sample.cleared(content.text.isBlank())
                content.needsWrite = false
            } else if (content in written.drafts && content.required && pendingDrafts[key]?.content !== content) {
                // A newer save may have completed while clear waited, then been deleted by this batch.
                content.needsWrite = true
                scheduleDraft(key, content)
            }
        }
        val navigation = alignTabs()
        if (navigation.segment === tabs.content.segment) {
            navigation.evidence = tabs.cleared(navigation.snapshot.tabs.isEmpty(), navigation)
            navigation.needsWrite = false
        } else if (navigation.segment === written.tabs) {
            // The batch deleted a newer save. Its automatic successor may already have a slot.
            navigation.segment.basis = TabsWriteBasis.Command
            navigation.needsWrite = true
            alignTabs()
        }
    }

    internal suspend fun flushPending() {
        if (closed) return
        drainPending(sampleCurrentDrafts = true)
        if (!closed) nonBlockingChannel.flushPendingNow()
    }

    internal suspend fun drainPending(sampleCurrentDrafts: Boolean) {
        if (!closed && started) {
            flushMutex.withLock {
                currentCoroutineContext().ensureActive()
                if (closed) return@withLock
                if (sampleCurrentDrafts) tryObserveDrafts { sampleDrafts() }
                if (!closed) drainLocked()
            }
        }
    }

    private suspend fun drainLocked() {
        drainFailed = false
        val firstDeletes = pendingDrafts.values.filter { it.firstDelete }
        val drafts = pendingDrafts.values.filterNot { it.attempting }.map { it to it.retryOnly }
        val tabs = pendingTabsFlush?.takeUnless { it.attempting }
        val retryTabs = tabs?.retryOnly == true
        for ((draft, retry) in drafts) commitDraftIfCurrent(draft, retry)
        if (tabs != null && tabsRestoreCompleted) commitTabsIfCurrent(tabs, retryTabs)
        draftIoMutex.withLock { Unit }
        // Completing the first delete can unblock a newer draft after the initial snapshot.
        // Drain only its fresh successor, never a retained failed attempt or a replacement owner.
        for (deleted in firstDeletes) {
            val next = pendingDrafts[deleted.tracked.key] ?: continue
            if (next !== deleted && next.tracked === deleted.tracked && !next.attempting && !next.retryOnly) {
                commitDraftIfCurrent(next)
            }
        }
        tabsIoMutex.withLock { Unit }
    }

    internal fun launchFlushPendingWithReceipt(
        intent: BrowserSaveIntent,
        current: () -> Boolean,
    ): Deferred<BrowserPersistenceFlushResult> {
        val window = restoreWindow
        return controllerScope.async {
            val scope = backendScope
            val epoch = pageHideEpoch
            flushMutex.withLock {
                fun valid() = current() && started && !closed && pageHideEpoch == epoch && !pageHideFlushActive
                if (!valid()) return@withLock BrowserPersistenceFlushResult(false, "inactive")
                if (intent == BrowserSaveIntent.RetrySave && (window == null || window !== restoreWindow)) {
                    return@withLock BrowserPersistenceFlushResult(false, "clear-window-changed")
                }
                val owners = sampleDrafts().filterValues { it.content.required }
                val navigation = alignTabs()
                drainLocked()
                if (intent == BrowserSaveIntent.RetrySave && valid()) {
                    retryProtected(scope, owners, navigation, ::valid)
                }
                val live = captureWorkspace()
                if (!valid() || live == null) return@withLock BrowserPersistenceFlushResult(false, "workspace-not-ready")
                for ((key, draft) in live.drafts) {
                    if (draft.content.evidence == Evidence.Protected) {
                        return@withLock BrowserPersistenceFlushResult(false, "unconfirmed-draft:$key")
                    }
                }
                if (live.navigation.evidence == Evidence.Protected) {
                    return@withLock BrowserPersistenceFlushResult(false, "unconfirmed-tabs")
                }
                for ((key, before) in owners) {
                    val after = live.drafts[key]?.content
                    if (after == null || after.composer !== before.content.composer || after.tab !== before.content.tab) {
                        return@withLock BrowserPersistenceFlushResult(false, "unconfirmed-draft:$key")
                    }
                }
                val confirmed = verifySnapshot(scope, live) { valid() && captureWorkspace() == live }
                val token = if (confirmed) {
                    (++confirmedSnapshotSeq).also { nextToken ->
                        lastConfirmedSnapshot = ConfirmedWorkspaceSnapshot(nextToken, live, epoch)
                    }
                } else {
                    null
                }
                BrowserPersistenceFlushResult(
                    confirmed = confirmed,
                    reason = if (confirmed) "confirmed" else "snapshot-unconfirmed",
                    snapshotToken = token,
                )
            }
        }
    }

    /**
     * Pure, side-effect-free synchronous inspection of local persistence blockers for auto-reload.
     * Distinguishes prior background save failures (`drainFailed`, `retryOnly` slots, `Protected`,
     * and `RescueUnknown`) via `retrySaveRequired = true` ahead of transient debounce waits so the
     * host can enter `Retry save` immediately instead of stalling on an opaque update banner.
     * Never schedules writes, never mutates maps, and never returns draft text or identifiers.
     */
    internal fun inspectAutoReloadBlock(): AutoReloadPersistenceBlock? {
        if (closed || !started) return AutoReloadPersistenceBlock("persistence-inactive")
        if (pageHideFlushActive) return AutoReloadPersistenceBlock("persistence-pagehide-flush")
        if (restoreWindow == null) return AutoReloadPersistenceBlock("persistence-clear-active")
        if (!tabsRestoreCompleted || navigationJob?.isActive != true) {
            return AutoReloadPersistenceBlock("tabs-restoring")
        }

        if (drainFailed) {
            return AutoReloadPersistenceBlock("persistence-drain-failed", retrySaveRequired = true)
        }
        if (pendingDrafts.values.any { it.retryOnly }) {
            return AutoReloadPersistenceBlock("draft-retry-save-required", retrySaveRequired = true)
        }
        if (pendingTabsFlush?.retryOnly == true) {
            return AutoReloadPersistenceBlock("tabs-retry-save-required", retrySaveRequired = true)
        }

        val navigation = viewModel.navigation.value
        val expectedSnapshot = navigation.toPersistedTabsSnapshot()
        val currentTabs = tabsContent
        if (currentTabs != null &&
            (currentTabs.evidence == Evidence.Protected || currentTabs.evidence == Evidence.RescueUnknown)
        ) {
            return AutoReloadPersistenceBlock("tabs-unconfirmed", retrySaveRequired = true)
        }

        var firstTransientDraftBlock: AutoReloadPersistenceBlock? = null
        fun inspectComposer(
            key: String,
            composer: ComposerViewModel,
            tab: AgentTabViewModel?,
        ): AutoReloadPersistenceBlock? {
            val state = composer.state.value
            if (state.lifecycle != ComposerLifecycle.Open) return null
            val tracked = trackedComposers[key]
            if (tracked == null || tracked.composer !== composer || tracked.tab !== tab || tracked.phase != DraftPhase.Ready) {
                return AutoReloadPersistenceBlock("draft-restoring")
            }
            val content = draftContents[key]
            if (content == null || content.composer !== composer || content.tab !== tab ||
                content.text != state.text || content.revision != state.revision
            ) {
                return AutoReloadPersistenceBlock("draft-unaligned")
            }
            if (content.evidence == Evidence.Protected || content.evidence == Evidence.RescueUnknown) {
                return AutoReloadPersistenceBlock("draft-unconfirmed", retrySaveRequired = true)
            }
            if (content.required && (content.needsWrite || content.evidence != Evidence.Persistent)) {
                return AutoReloadPersistenceBlock("draft-unpersisted")
            }
            return null
        }

        inspectComposer(NewSessionDraftKey, viewModel.newSession.composer, null)?.let { block ->
            if (block.retrySaveRequired) return block
            if (firstTransientDraftBlock == null) firstTransientDraftBlock = block
        }
        for (tab in navigation.tabs) {
            val composer = tab.agent.value?.composer ?: continue
            inspectComposer(agentDraftStorageKey(tab.agentId), composer, tab)?.let { block ->
                if (block.retrySaveRequired) return block
                if (firstTransientDraftBlock == null) firstTransientDraftBlock = block
            }
        }

        if (pendingDrafts.isNotEmpty()) return AutoReloadPersistenceBlock("draft-flush-pending")
        if (pendingTabsFlush != null) return AutoReloadPersistenceBlock("tabs-flush-pending")
        if (currentTabs == null || currentTabs.snapshot != expectedSnapshot) {
            return AutoReloadPersistenceBlock("tabs-unaligned")
        }
        if (currentTabs.required && currentTabs.needsWrite) {
            return AutoReloadPersistenceBlock("tabs-write-pending")
        }
        return firstTransientDraftBlock
    }

    /**
     * Pure, side-effect-free full-snapshot equality check against the exact [LiveWorkspace]
     * confirmed by [launchFlushPendingWithReceipt] (preserving explicit-clear, empty-draft, and
     * tabs-only exemptions).
     */
    internal fun matchesConfirmedSnapshot(token: Long): Boolean {
        if (closed || !started || drainFailed || pageHideFlushActive || restoreWindow == null) return false
        if (!tabsRestoreCompleted || navigationJob?.isActive != true) return false
        if (pendingDrafts.isNotEmpty() || pendingTabsFlush != null) return false
        val confirmed = lastConfirmedSnapshot ?: return false
        if (confirmed.token != token || confirmed.pageHideEpoch != pageHideEpoch) return false

        val navigation = viewModel.navigation.value
        val expectedNav = confirmed.live.navigation
        if (tabsContent !== expectedNav) return false
        if (expectedNav.snapshot != navigation.toPersistedTabsSnapshot()) return false
        if (expectedNav.evidence == Evidence.Protected || expectedNav.evidence == Evidence.RescueUnknown) return false
        if (expectedNav.required && expectedNav.needsWrite) return false

        val expectedDrafts = confirmed.live.drafts
        var observedOpenCount = 0
        fun matchesDraft(key: String, composer: ComposerViewModel, tab: AgentTabViewModel?): Boolean {
            val state = composer.state.value
            if (state.lifecycle != ComposerLifecycle.Open) return true
            observedOpenCount++
            val expected = expectedDrafts[key] ?: return false
            val tracked = trackedComposers[key]
            val content = draftContents[key]
            if (tracked == null || tracked !== expected.tracked || tracked.phase != DraftPhase.Ready) return false
            if (content == null || content !== expected.content) return false
            if (content.composer !== composer || content.tab !== tab) return false
            if (content.text != state.text || content.revision != state.revision || expected.revision != state.revision) {
                return false
            }
            if (content.evidence == Evidence.Protected || content.evidence == Evidence.RescueUnknown) return false
            if (content.required && (content.needsWrite || content.evidence != Evidence.Persistent)) return false
            return true
        }

        if (!matchesDraft(NewSessionDraftKey, viewModel.newSession.composer, null)) return false
        for (tab in navigation.tabs) {
            val composer = tab.agent.value?.composer ?: continue
            if (!matchesDraft(agentDraftStorageKey(tab.agentId), composer, tab)) return false
        }
        return observedOpenCount == expectedDrafts.size
    }

    // These attempts are never installed as automatically drainable slots. A failed rescue
    // leaves protection in place, including when the storage outcome is unknown.
    private suspend fun retryProtected(
        scope: LocalStorageScope.Backend,
        owners: Map<String, LiveDraft>,
        navigation: TabsContent,
        valid: () -> Boolean,
    ) {
        for ((key, live) in owners) {
            val tracked = live.tracked ?: continue
            val content = live.content
            if (live.restoring || content.evidence != Evidence.Protected) continue
            draftIoMutex.withLock {
                fun current() = valid() && isLive(tracked) && pendingDrafts[key] == null &&
                    alignDraft(key, tracked.composer, tracked.tab) === content && content.revision == live.revision
                val attempt = PendingDraftWrite(tracked, content)
                submit(attempt, false, ::current, {}, { medium ->
                    if (medium == ClientLocalStoreDurability.Persistent) content.evidence = Evidence.Persistent
                }) { beginMutation ->
                    beginMutation()
                    writeDraft(scope, key, content.text)
                }
            }
        }
        if (navigation.evidence != Evidence.Protected || !canPersistTabs) return
        commitTabsIfCurrent(PendingTabsWrite(navigation, rescue = valid))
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
            val raw = nonBlockingChannel.read(backendScope, SidebarsStorageNamespace, SidebarsStorageKey)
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
                channelKey = "backend:$SidebarsStorageNamespace/$SidebarsStorageKey",
                storageScope = backendScope,
                namespace = SidebarsStorageNamespace,
                key = SidebarsStorageKey,
                debounceMs = preferenceDebounceMs,
                decode = ::decodeSidebarsSnapshot,
            ) {
                encodeSidebarsSnapshot(seed)
            }
        }
    }

    private suspend fun restoreAndObserveDocumentPreviewMode(
        preview: EnvironmentPreviewViewModel,
    ) {
        val raw = nonBlockingChannel.read(backendScope, PreviewModeStorageNamespace, PreviewModeStorageKey)
        if (raw != null && !closed) {
            versionedSnapshotValueOrNull(
                decoded = decodeDocumentPreviewModeSnapshot(raw),
                diagnosticLabel = "document preview mode",
                logWarning = logWarning,
            )?.let { mode -> preview.restoreDefaultDocumentMode(mode, onlyIfUntouched = true) }
        }
        preview.localDocumentModePersistence.collect { mode ->
            if (closed) return@collect
            nonBlockingChannel.scheduleWrite(
                channelKey = "backend:$PreviewModeStorageNamespace/$PreviewModeStorageKey",
                storageScope = backendScope,
                namespace = PreviewModeStorageNamespace,
                key = PreviewModeStorageKey,
                debounceMs = preferenceDebounceMs,
                decode = ::decodeDocumentPreviewModeSnapshot,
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
            val catalog = viewModel.newSession.providerCatalog.value
            val overrides = versionedSnapshotValueOrNull(
                decoded = decodeNewSessionOverridesSnapshot(raw) { legacy ->
                    catalog.responsesProviderFor(legacy.providerId)?.resolveLegacyResponses(legacy)
                },
                diagnosticLabel = "new-session overrides",
                logWarning = logWarning,
            )
            if (overrides != null && !overrides.isEmpty) {
                if (overrides.providerOverride == DraftProviderOverride.PendingReselection) {
                    logWarning(
                        "New-session provider override is awaiting reselection; preserving workspace location without falling back to defaults.",
                    )
                }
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
                decode = { decodeNewSessionOverridesSnapshot(it) },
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
                    decode = spec.decode,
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
        val recentDirectoriesUnknown = preloadedWorkspaceSeed?.recentDirectories == null
        if (recentDirectoriesUnknown) {
            if (!replenishRecentDirectories(activeBackendScope, registry)) {
                registry.localPersistenceState
                    .filterNotNull()
                    .mapNotNull {
                        if (replenishRecentDirectories(activeBackendScope, registry)) Unit else null
                    }
                    .first()
            }
        }
        registry.localPersistenceState.collect { touchedByEnv ->
            if (touchedByEnv == null || closed) return@collect
            reconcileRecentDirectories(
                touchedByEnv = touchedByEnv,
                onChanged = { normalizedEnvId, bounded ->
                    val storageKey = recentDirsStorageKey(normalizedEnvId)
                    nonBlockingChannel.scheduleRecentDirectoriesWrite(
                        channelKey = "backend:$RecentDirsStorageNamespace/$storageKey",
                        storageScope = activeBackendScope,
                        normalizedEnvironmentId = normalizedEnvId,
                        boundedDirectories = bounded,
                        mergeStoredHistory = recentDirectoriesUnknown,
                        debounceMs = preferenceDebounceMs,
                    )
                },
            )
        }
    }

    private suspend fun replenishRecentDirectories(
        activeBackendScope: LocalStorageScope.Backend,
        registry: RecentDirectoriesRegistry,
    ): Boolean {
        while (true) {
            currentCoroutineContext().ensureActive()
            if (closed) return false
            var window = restoreWindow
            if (window == null) {
                flushMutex.withLock { }
                currentCoroutineContext().ensureActive()
                if (closed) return false
                window = restoreWindow ?: continue
            }
            val rawEntries = nonBlockingChannel.readNamespace(activeBackendScope, RecentDirsStorageNamespace)
            currentCoroutineContext().ensureActive()
            if (closed) return false
            val currentWindow = restoreWindow
            if (currentWindow == null || currentWindow !== window) continue
            if (rawEntries == null) return false
            val restored = decodeRecentDirsNamespace(rawEntries, logWarning)
            registry.restoreAll(restored, onlyIfUntouched = true)
            return true
        }
    }

    private suspend fun restoreAndObserveEnvironmentFileFolds(
        activeBackendScope: LocalStorageScope.Backend,
        files: EnvironmentFilesViewModel,
    ) {
        if (preloadedWorkspaceSeed == null) {
            val rawEntries = nonBlockingChannel
                .readNamespace(activeBackendScope, EnvFileFoldsStorageNamespace)
                .orEmpty()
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
                    decode = ::decodeEnvFileFoldsSnapshot,
                ) {
                    if (expanded.isEmpty()) null else encodeEnvFileFoldsSnapshot(root, expanded)
                }
            }
        }
    }

    private fun removeDraftSlot(key: String) {
        pendingDrafts.remove(key)?.let { if (!it.attempting) it.debounce?.cancel() }
    }

    private fun removeTabsSlot() {
        pendingTabsFlush?.let { if (!it.attempting) it.debounce?.cancel() }
        pendingTabsFlush = null
    }

    private fun retireDraft(key: String) {
        trackedComposers.remove(key)
        draftContents.remove(key)
        removeDraftSlot(key)
    }

    private fun sampleDrafts(): Map<String, LiveDraft> {
        if (closed) return emptyMap()
        val live = mutableMapOf<String, LiveDraft>()
        fun sample(key: String, composer: ComposerViewModel, tab: AgentTabViewModel?) {
            if (composer.state.value.lifecycle != ComposerLifecycle.Open) return
            val content = alignDraft(key, composer, tab)
            val tracked = trackedComposers[key]
            live[key] = LiveDraft(content, content.revision, tracked, tracked != null && tracked.phase != DraftPhase.Ready)
        }
        sample(NewSessionDraftKey, viewModel.newSession.composer, null)
        for (tab in viewModel.navigation.value.tabs) {
            val composer = tab.agent.value?.composer ?: continue
            sample(agentDraftStorageKey(tab.agentId), composer, tab)
        }
        for (key in draftContents.keys - live.keys) retireDraft(key)
        return live
    }

    private fun alignDraft(key: String, composer: ComposerViewModel, tab: AgentTabViewModel?): DraftContent {
        val state = composer.state.value
        var previous = draftContents[key]
        if (previous != null && (previous.composer !== composer || previous.tab !== tab)) {
            retireDraft(key)
            previous = null
        }
        val content = if (previous == null || previous.text != state.text) {
            val touched = previous != null || state.revision != 0L || state.text.isNotEmpty()
            DraftContent(composer, tab, state.text, state.revision, touched).also { next ->
                // Repeated blank projections are one delete, except when leaving a cleared baseline.
                if (previous != null && previous.touched && !previous.cleared &&
                    previous.text.isBlank() && state.text.isBlank()
                ) next.needsWrite = previous.needsWrite
                draftContents[key] = next
            }
        } else {
            if (previous.revision != state.revision) {
                previous.revision = state.revision
                // Even a conflated edit back to empty needs verification, not another automatic write.
                previous.touched = true
                if (!previous.cleared) previous.evidence = Evidence.None
            }
            previous
        }
        scheduleDraft(key, content)
        return content
    }

    private fun scheduleDraft(key: String, content: DraftContent) {
        val tracked = trackedComposers[key] ?: return
        if (tracked.phase == DraftPhase.Applying || content.cleared || !content.needsWrite) return
        val old = pendingDrafts[key]
        if (old?.firstDelete == true) return
        content.needsWrite = false
        if (old?.content === content) return
        removeDraftSlot(key)
        val slot = PendingDraftWrite(tracked, content)
        pendingDrafts[key] = slot
        schedule(slot, if (slot.firstDelete) 0L else draftDebounceMs) { commitDraftIfCurrent(slot) }
    }

    private fun alignTabs(navigation: ApplicationNavigationState = viewModel.navigation.value): TabsContent {
        val previous = tabsContent
        fun baseline(snapshot: PersistedTabsSnapshot, restored: Boolean): TabsContent {
            if (previous != null && previous.snapshot == snapshot) return previous
            val basis = if (restored) TabsWriteBasis.None else TabsWriteBasis.Command
            return TabsContent(snapshot, previous != null || snapshot.tabs.isNotEmpty(), TabsSegment(basis)).also {
                if (restored) it.needsWrite = false
            }
        }

        val snapshot = navigation.toPersistedTabsSnapshot()
        val removal = navigation.origin as? ApplicationNavigationOrigin.InitialNotFound
        val content = if (removal == null) {
            baseline(snapshot, navigation.origin == ApplicationNavigationOrigin.Restore)
        } else {
            // StateFlow may have skipped the command or restore and any number of removals.
            val start = if (previous != null && previous.removal === removal) previous else
                baseline(boundPersistedTabs(removal.agentIds, removal.selected), removal.fromRestore)
            start.afterRemoval(snapshot)
        }
        content.removal = removal
        tabsContent = content
        val writable = content.segment.basis != TabsWriteBasis.None && !content.cleared
        if (pendingTabsFlush != null && (pendingTabsFlush?.content !== content || !writable)) removeTabsSlot()
        if (canPersistTabs && content.needsWrite && writable) {
            content.needsWrite = false
            if (pendingTabsFlush == null) {
                val slot = PendingTabsWrite(content)
                pendingTabsFlush = slot
                schedule(slot, tabsDebounceMs) { commitTabsIfCurrent(slot) }
            }
        }
        return content
    }

    private fun captureWorkspace(): LiveWorkspace? {
        if (closed) return null
        val drafts = sampleDrafts()
        val navigation = alignTabs()
        if (drainFailed || pendingDrafts.isNotEmpty() || pendingTabsFlush != null ||
            !canPersistTabs || pageHideFlushActive ||
            drafts.size != 1 + viewModel.navigation.value.tabs.count { it.agent.value != null }
        ) return null
        for (draft in drafts.values) {
            if (draft.tracked == null ||
                (draft.restoring && (draft.content.touched || draft.revision != 0L))
            ) return null
        }
        return LiveWorkspace(drafts, navigation)
    }

    private suspend fun verifySnapshot(
        scope: LocalStorageScope.Backend,
        live: LiveWorkspace,
        current: () -> Boolean,
    ): Boolean {
        val drafts = live.drafts.filterValues { it.content.required }
        val addresses = buildMap {
            if (drafts.isNotEmpty()) put(DraftsStorageNamespace, drafts.keys)
            if (live.navigation.required) put(TabsStorageNamespace, setOf(OpenTabsStorageKey))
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
                if (draft.content.text.isBlank()) {
                    if (raw != null) return false
                } else if (raw == null || decodeDraftEnvelope(raw) != draft.content.text) return false
            }
            if (live.navigation.required) {
                val raw = snapshot.values.getValue(TabsStorageNamespace).getValue(OpenTabsStorageKey) ?: return false
                val decoded = decodeTabsSnapshot(raw)
                if (decoded !is VersionedSnapshotDecodeResult.Valid || decoded.value != live.navigation.snapshot) return false
            }
            if (!current()) return false
            if (snapshot.durability == ClientLocalStoreDurability.Persistent) {
                for (draft in drafts.values) draft.content.evidence = Evidence.Persistent
                if (live.navigation.required) live.navigation.evidence = Evidence.Persistent
            } else if (live.navigation.evidence == Evidence.RescueUnknown) {
                live.navigation.evidence = Evidence.None
            }
            return true
        }
        return false
    }

    override fun close() {
        if (closed) return
        closed = true
        lastConfirmedSnapshot = null
        releasePageFlush()
        nonBlockingChannel.close()
        pendingDrafts.values.forEach { it.debounce?.cancel() }
        pendingDrafts.clear()
        trackedComposers.clear()
        draftContents.clear()
        tabsContent = null
        pendingTabsFlush?.debounce?.cancel()
        pendingTabsFlush = null
        navigationJob = null
        tabIndex = null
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
            pageHideFlushCount++
            val flushJob = try {
                controllerScope.launch(start = CoroutineStart.UNDISPATCHED) { flushPending() }
            } catch (failure: Throwable) {
                pageHideFlushCount--
                throw failure
            }
            flushJob.invokeOnCompletion {
                pageHideFlushCount--
                done()
            }
        }
    }

    // Published lists are never mutated. A callback may see a replacement before the collector.
    private fun tabsById(open: List<AgentTabViewModel>): Map<AgentId, AgentTabViewModel> {
        val cached = tabIndex
        if (cached != null && cached.first === open) return cached.second
        val index = open.associateBy { it.agentId }
        tabIndex = open to index
        return index
    }

    private suspend fun tryObserveDrafts(action: () -> Unit): Boolean =
        try {
            action()
            true
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Throwable) {
            currentCoroutineContext().ensureActive()
            logWarning("Failed to observe workspace drafts: ${failure.diagnosticSummary()}")
            false
        }

    private suspend fun observeNavigation(activeBackendScope: LocalStorageScope.Backend) {
        val activeTabJobs = mutableMapOf<AgentId, Pair<AgentTabViewModel, Job>>()
        var reconciled: List<AgentTabViewModel>? = null
        try {
            viewModel.navigation.collect { nav ->
                if (closed) return@collect
                // Track intermediate changes even before restore permits writes.
                alignTabs(nav)
                if (nav.tabs === reconciled) return@collect
                reconciled = null
                val sampled = tryObserveDrafts { sampleDrafts() }
                // A failed sample must not prevent a later background binding from being observed.
                val attached = tryObserveDrafts {
                    val currentTabs = tabsById(nav.tabs)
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
                if (sampled && attached) reconciled = nav.tabs
            }
        } finally {
            navigationJob = null
            removeTabsSlot()
            tabIndex = null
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
                if (closed || tabsById(viewModel.navigation.value.tabs)[tab.agentId] !== tab) return@collect
                val nextComposer = agent?.composer
                if (nextComposer == null || nextComposer.state.value.lifecycle != ComposerLifecycle.Open) {
                    retireDraft(key)
                } else {
                    alignDraft(key, nextComposer, tab)
                }
                if (nextComposer === currentComposer) return@collect
                composerJob?.cancel()
                composerJob = null
                currentComposer = nextComposer
                if (nextComposer != null) {
                    composerJob = controllerScope.launch {
                        observeComposer(activeBackendScope, key, nextComposer, tab)
                    }
                }
            }
        } finally {
            composerJob?.cancel()
        }
    }

    private fun ownsComposer(composer: ComposerViewModel, tab: AgentTabViewModel?): Boolean =
        !closed && composer.state.value.lifecycle == ComposerLifecycle.Open &&
            if (tab == null) viewModel.newSession.composer === composer
            else tab.agent.value?.composer === composer && tabsById(viewModel.navigation.value.tabs)[tab.agentId] === tab

    private fun isLive(tracked: TrackedComposerRecord): Boolean =
        trackedComposers[tracked.key] === tracked && ownsComposer(tracked.composer, tracked.tab)

    // Called under the corresponding I/O lock. A triggered timer can wait here, but
    // cannot take a retry earned by a concurrent drain. Only an independent drain can.
    private suspend fun submit(
        slot: PendingWrite,
        retry: Boolean,
        current: () -> Boolean,
        consume: () -> Unit,
        received: (ClientLocalStoreDurability) -> Unit,
        write: suspend (beginMutation: () -> Unit) -> ClientLocalStoreDurability?,
    ) {
        if (!current() || slot.retryOnly != retry) return
        currentCoroutineContext().ensureActive()
        if (slot.debounce !== currentCoroutineContext()[Job]) slot.debounce?.cancel()
        slot.attempting = true
        val epoch = pageHideEpoch
        val fresh = !pageHideFlushActive
        val ordinaryTabs = (slot as? PendingTabsWrite)?.takeIf { it.rescue == null }
        var mutationStarted = false
        var settled = false
        var retain = false
        fun recordFailure(): Boolean {
            // Only a superseded comparison can be ignored, never a possible mutation.
            if (!mutationStarted && !current()) return false
            drainFailed = true
            return true
        }
        try {
            val durability = write { mutationStarted = true }
            if (durability == null) {
                // Only a command can compare again after a conflict, never an exact cleanup.
                retain = mutationStarted && ordinaryTabs?.exact == null
                if (recordFailure() && !retain) ordinaryTabs?.content?.segment?.basis = TabsWriteBasis.None
                settled = true
                currentCoroutineContext().ensureActive()
                return
            }
            if (ordinaryTabs != null && mutationStarted && durability != ClientLocalStoreDurability.Unknown) {
                // A successor waiting on this lock must compare against what we actually wrote.
                ordinaryTabs.written(durability)
                settled = true
            }
            currentCoroutineContext().ensureActive()
            if (durability == ClientLocalStoreDurability.Unknown) {
                drainFailed = true
                slot.markUncertainRescue()
            }
            if (!current()) {
                // Retiring a browser callback cannot give an already dispatched rescue a second write.
                if (mutationStarted && slot.content.evidence == Evidence.Protected) {
                    if (slot is PendingTabsWrite) drainFailed = true
                    slot.markUncertainRescue()
                }
                return
            }
            received(durability)
            if (slot is PendingTabsWrite && slot.rescue != null && mutationStarted && !slot.content.cleared) {
                slot.written(durability)
                settled = true
            }
            if (durability == ClientLocalStoreDurability.Persistent && fresh && epoch == pageHideEpoch && !pageHideFlushActive) {
                sessionDurabilityInvalidatedByPageHide = false
            }
            observeDurability(durability)
        } catch (cancelled: CancellationException) {
            recordFailure()
            if (!settled) {
                retain = !mutationStarted
                if (!retain) slot.markUncertainRescue()
            }
            throw cancelled
        } catch (failure: Throwable) {
            val relevant = recordFailure()
            retain = !settled && if (mutationStarted) {
                failure is LocalStorageCapacityException ||
                    (failure is LocalStorageIOException && failure.definitelyNotDispatched)
            } else {
                failure is LocalStorageIOException && failure !is LocalStorageIOException.InvalidResult
            }
            if (!settled && !retain) {
                if (mutationStarted && failure !is LocalStorageValidationException) slot.markUncertainRescue()
                else if (relevant) ordinaryTabs?.content?.segment?.basis = TabsWriteBasis.None
            }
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
            slot.debounce = null
            if (retain && current()) slot.retryOnly = true else consume()
            slot.attempting = false
        }
    }

    // A lost ordinary receipt must not acquire retry permission through a later clear either.
    private fun PendingWrite.markUncertainRescue() {
        val target = content
        if (target is DraftContent && target.text.isBlank()) return
        if (target is TabsContent) {
            target.segment.basis = TabsWriteBasis.None
            if (target.snapshot.tabs.isEmpty()) return
            // The rescue may have been dispatched before the last surviving tab disappeared.
            val live = tabsContent
            if (live != null && live.segment === target.segment) live.evidence = Evidence.RescueUnknown
        }
        if (target.evidence == Evidence.Protected || target.evidence == Evidence.None) {
            target.evidence = Evidence.RescueUnknown
        }
    }

    private suspend fun commitDraftIfCurrent(draft: PendingDraftWrite, retry: Boolean = false) {
        draftIoMutex.withLock {
            val scope = backendScope
            val key = draft.tracked.key
            val tracked = draft.tracked
            fun align() = alignDraft(key, tracked.composer, tracked.tab)
            fun current(): Boolean {
                if (pendingDrafts[key] !== draft || !isLive(tracked)) return false
                val live = align()
                return pendingDrafts[key] === draft && !draft.content.cleared &&
                    (draft.firstDelete || live === draft.content || (live.text.isBlank() && draft.content.text.isBlank()))
            }
            try {
                submit(draft, retry, ::current, { if (pendingDrafts[key] === draft) pendingDrafts.remove(key) }, { medium ->
                    if (medium == ClientLocalStoreDurability.Persistent && draftContents[key] === draft.content &&
                        draft.content.revision == draft.revision
                    ) {
                        draft.content.evidence = Evidence.Persistent
                    }
                }) { beginMutation ->
                    beginMutation()
                    writeDraft(scope, key, draft.content.text)
                }
            } finally {
                if (isLive(tracked)) align()
            }
        }
    }

    private suspend fun writeDraft(
        scope: LocalStorageScope.Backend,
        key: String,
        text: String,
    ): ClientLocalStoreDurability {
        if (text.isBlank()) return store.deleteWithDurability(scope, DraftsStorageNamespace, key)
        val payload = encodeDraftEnvelope(text)
        if (payload.encodeToByteArray().size > MaxDraftPayloadBytes) {
            notifyWarningOnce(
                NoticeDraftTooLargeKey,
                "This draft exceeds the 64 KiB local storage limit. Shorten it to save locally.",
            )
            throw LocalStorageValidationException("Encoded draft exceeds the local value limit.")
        }
        return store.putWithDurability(scope, DraftsStorageNamespace, key, payload)
    }

    private suspend fun observeComposer(
        activeBackendScope: LocalStorageScope.Backend,
        key: String,
        composer: ComposerViewModel,
        tab: AgentTabViewModel? = null,
    ) {
        if (!ownsComposer(composer, tab)) return
        alignDraft(key, composer, tab)
        val tracked = TrackedComposerRecord(key, composer, tab)
        trackedComposers[key] = tracked
        try {
            coroutineScope {
                launch(start = CoroutineStart.UNDISPATCHED) {
                    composer.state.collect {
                        if (trackedComposers[key] !== tracked) return@collect
                        if (isLive(tracked)) alignDraft(key, composer, tab) else retireDraft(key)
                    }
                }
                restoreDraftIfUntouched(activeBackendScope, tracked)
                currentCoroutineContext().ensureActive()
                if (isLive(tracked)) {
                    tracked.phase = DraftPhase.Ready
                    alignDraft(key, composer, tab)
                }
            }
        } finally {
            if (trackedComposers[key] === tracked) retireDraft(key)
        }
    }

    private fun schedule(slot: PendingWrite, delayMs: Long, commit: suspend () -> Unit) {
        val timer = controllerScope.launch(start = CoroutineStart.LAZY) {
            delay(delayMs)
            if (slot.debounce === currentCoroutineContext()[Job]) commit()
        }
        slot.debounce = timer
        timer.start()
    }

    private fun restoreFeedback(namespace: String, key: String, notify: () -> Unit) {
        try {
            notify()
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Throwable) {
            logWarning("Failed to show local restore notice for '$namespace/$key': ${failure.diagnosticSummary()}")
        }
    }

    private fun warnRestoreReadFailure(namespace: String, key: String, failure: Throwable) {
        val host = toastHost ?: return
        val draft = namespace == DraftsStorageNamespace
        val message = if (draft) {
            val target = if (key == NewSessionDraftKey) "New session" else "Agent ID ${key.removePrefix("agent:")}"
            "Could not read one or more local drafts. Latest failure: $target. " +
                "Even if the editor is blank, editing may overwrite a saved draft. " +
                "To try to recover it, copy unsaved work elsewhere, then reload before editing that draft."
        } else {
            "Could not read local tabs. Even if the tab list is empty, navigating may overwrite a saved list. " +
                "To try to recover it, copy unsaved work elsewhere, then reload before navigating."
        }
        val reason = if (failure is LocalStorageIOException.InvalidResult) "Invalid read result. " else ""
        host.updatePersistent(
            key = if (draft) NoticeDraftReadKey else NoticeTabsReadKey,
            message = "$message\n$namespace/$key: $reason${failure.browserDiagnostic()}",
            severity = FrontendToastSeverity.Warning,
        )
    }

    private suspend fun readForRestore(
        scope: LocalStorageScope.Backend, namespace: String, key: String,
        current: () -> Boolean,
    ): Result<Pair<ClientLocalStoreReadResult, ConditionalClientLocalStore?>>? {
        val context = currentCoroutineContext()
        fun failed(failure: Throwable): Result<Nothing> {
            if (failure is CancellationException) throw failure
            context.ensureActive()
            logWarning("Local restore unavailable for '$namespace/$key': ${failure.diagnosticSummary()}")
            return Result.failure(failure)
        }

        val conditional = if (namespace == TabsStorageNamespace) store as? ConditionalClientLocalStore else null
        // Preserve the ordinary display decoder for ambiguous text, but never use it to repair.
        val exact = try {
            conditional?.readForComparison(scope, namespace, key)
        } catch (failure: Throwable) {
            return failed(failure)
        }?.takeUnless { it.value?.startsWith('\uFEFF') == true }
        val result = exact ?: run {
            context.ensureActive()
            if (!current()) return null
            try {
                store.getWithDurability(scope, namespace, key)
            } catch (failure: Throwable) {
                return failed(failure)
            }
        }
        context.ensureActive()
        if (!current()) return null
        restoreFeedback(namespace, key) { observeDurability(result.durability) }
        return Result.success(result to conditional.takeIf { exact != null })
    }

    private suspend fun restoreIfUntouched(
        scope: LocalStorageScope.Backend,
        namespace: String,
        key: String,
        untouched: () -> Boolean,
        publish: suspend (String, ClientLocalStoreDurability, ConditionalClientLocalStore?) -> Unit,
    ) {
        if (!untouched()) return
        suspend fun read(window: Any) = readForRestore(scope, namespace, key) {
            untouched() && window === restoreWindow
        }
        val window = restoreWindow
        val initial = if (window != null) read(window) else null
        flushMutex.withLock {
            currentCoroutineContext().ensureActive()
            if (!untouched()) return
            val active = restoreWindow ?: return
            val result = if (window === active) initial else read(active)
            currentCoroutineContext().ensureActive()
            if (active !== restoreWindow || !untouched() || result == null) return
            val (read, conditional) = result.getOrElse { failure ->
                restoreFeedback(namespace, key) { warnRestoreReadFailure(namespace, key, failure) }
                return
            }
            val raw = read.value ?: return
            try {
                publish(raw, read.durability, conditional)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Throwable) {
                currentCoroutineContext().ensureActive()
                logWarning("Failed to restore '$namespace/$key': ${failure.diagnosticSummary()}")
            }
        }
    }

    private suspend fun restoreDraftIfUntouched(scope: LocalStorageScope.Backend, tracked: TrackedComposerRecord) {
        val composer = tracked.composer
        restoreIfUntouched(scope, DraftsStorageNamespace, tracked.key, {
            isLive(tracked) && composer.state.value.canRestoreDraft()
        }) { raw, medium, _ ->
            val text = decodeDraftEnvelope(raw)
            if (text.isBlank()) return@restoreIfUntouched
            // update can synchronously wake the collector before the restored baseline is recorded.
            tracked.phase = DraftPhase.Applying
            try {
                val revision = composer.update(text, text.length)
                if (isLive(tracked) && composer.state.value.text == text) {
                    val content = alignDraft(tracked.key, composer, tracked.tab)
                    if (revision == content.revision) {
                        content.needsWrite = false
                        if (medium == ClientLocalStoreDurability.Persistent) content.evidence = Evidence.Persistent
                    }
                }
            } finally {
                tracked.phase = DraftPhase.Reading
            }
        }
    }

    private suspend fun restoreOpenTabs(
        scope: LocalStorageScope.Backend,
        expected: ApplicationNavigationState,
        initial: TabsContent,
    ) {
        fun untouched() = !closed && backendScope === scope && expected.tabs.isEmpty() &&
            alignTabs() === initial && viewModel.navigation.value === expected
        restoreIfUntouched(scope, TabsStorageNamespace, OpenTabsStorageKey, ::untouched) { raw, medium, conditional ->
            val window = restoreWindow ?: return@restoreIfUntouched
            when (val decoded = decodeTabsSnapshot(raw)) {
                is VersionedSnapshotDecodeResult.UnsupportedVersion -> {
                    logWarning("Preserving unsupported workspace tabs version ${decoded.version}.")
                }
                VersionedSnapshotDecodeResult.Corrupted -> tabsIoMutex.withLock {
                    currentCoroutineContext().ensureActive()
                    if (conditional == null || !untouched() || initial.cleared || window !== restoreWindow) return@withLock
                    val result = conditional.compareAndSetWithDurability(
                        scope, TabsStorageNamespace, OpenTabsStorageKey, raw, encodeTabsSnapshot(initial.snapshot),
                    )
                    currentCoroutineContext().ensureActive()
                    if (untouched() && window === restoreWindow && result != null) {
                        observeDurability(result)
                        if (result == ClientLocalStoreDurability.Persistent) initial.evidence = Evidence.Persistent
                    }
                }
                is VersionedSnapshotDecodeResult.Valid -> {
                    val snapshot = decoded.value
                    if (snapshot.tabs.isEmpty()) return@restoreIfUntouched
                    viewModel.restoreTabs(expected, snapshot.tabs, snapshot.selected)
                    currentCoroutineContext().ensureActive()
                    if (closed || window !== restoreWindow) return@restoreIfUntouched
                    val navigation = viewModel.navigation.value
                    val actual = alignTabs(navigation)
                    val restored = when (val origin = navigation.origin) {
                        ApplicationNavigationOrigin.Command -> false
                        ApplicationNavigationOrigin.Restore -> actual.snapshot == snapshot
                        is ApplicationNavigationOrigin.InitialNotFound -> origin.fromRestore &&
                            boundPersistedTabs(origin.agentIds, origin.selected) == snapshot
                    }
                    if (!restored || actual.cleared) return@restoreIfUntouched
                    if (conditional != null) actual.segment.basis = TabsWriteBasis.Exact(raw, persistentWrite = false)
                    if (actual.snapshot == snapshot && medium == ClientLocalStoreDurability.Persistent) {
                        actual.evidence = Evidence.Persistent
                    }
                }
            }
        }
    }

    private suspend fun commitTabsIfCurrent(
        tabs: PendingTabsWrite,
        retry: Boolean = false,
    ) {
        tabsIoMutex.withLock {
            val scope = backendScope
            val navigation = tabs.content
            val rescue = tabs.rescue
            if (rescue == null && navigation.segment.basis == TabsWriteBasis.None) {
                if (pendingTabsFlush === tabs) removeTabsSlot()
                return
            }
            fun allowMemoryRescue() = rescue != null && sampleDrafts().values.none { it.content.required }
            fun current(): Boolean {
                if (!canPersistTabs || alignTabs() !== navigation) return false
                return if (rescue == null) pendingTabsFlush === tabs && !navigation.cleared &&
                    navigation.segment.basis != TabsWriteBasis.None
                else rescue() && pendingTabsFlush == null && navigation.evidence == Evidence.Protected
            }
            try {
                submit(tabs, retry, ::current, { if (pendingTabsFlush === tabs) pendingTabsFlush = null }, { medium ->
                    when (medium) {
                        ClientLocalStoreDurability.Persistent -> navigation.evidence = Evidence.Persistent
                        ClientLocalStoreDurability.InMemory -> if (allowMemoryRescue()) navigation.evidence = Evidence.None
                        ClientLocalStoreDurability.Unknown -> Unit
                    }
                }) { beginMutation ->
                    val exact = tabs.exact
                    if (exact != null) {
                        val conditional = store as? ConditionalClientLocalStore ?: return@submit null
                        val value = tabs.encoded
                        currentCoroutineContext().ensureActive()
                        if (!current()) return@submit null
                        beginMutation()
                        return@submit conditional.compareAndSetWithDurability(
                            scope, TabsStorageNamespace, OpenTabsStorageKey, exact.raw, value,
                        )
                    }
                    store.writeVersionedLocked(
                        scope, TabsStorageNamespace, OpenTabsStorageKey, ::decodeTabsSnapshot,
                        logWarning, ::current, beginMutation,
                    ) { stored, medium ->
                        if (rescue != null && stored == navigation.snapshot &&
                            (medium == ClientLocalStoreDurability.Persistent ||
                                (medium == ClientLocalStoreDurability.InMemory && allowMemoryRescue()))
                        ) return@submit medium
                        tabs.encoded
                    }
                }
            } finally {
                if (canPersistTabs) alignTabs()
            }
        }
    }
}

private fun ComposerState.canRestoreDraft(): Boolean =
    lifecycle == ComposerLifecycle.Open &&
        revision == 0L &&
        text.isEmpty() &&
        submission is ComposerSubmissionState.Editing

private fun ApplicationNavigationState.toPersistedTabsSnapshot(): PersistedTabsSnapshot =
    persistedTabsFromTail(
        tail = tabs.takeLast(MaxPersistedOpenTabs).map { it.agentId },
        selected = selectedTab?.agentId,
    )

private fun Throwable.diagnosticSummary(): String {
    val name = this::class.simpleName ?: "Throwable"
    val detail = message?.takeIf(String::isNotBlank)
    return if (detail == null) name else "$name: $detail"
}

internal fun registerBrowserPageFlush(onFlush: () -> Unit): AutoCloseable =
    registerBrowserPageListeners(onFlush) { onFlush() }

private fun registerBrowserPageListeners(onFlush: () -> Unit, pageHideListener: (Event) -> Unit): AutoCloseable {
    val visibilityListener: (Event) -> Unit = {
        if (isBrowserDocumentHidden()) onFlush()
    }
    document.addEventListener("visibilitychange", visibilityListener)
    try {
        window.addEventListener("pagehide", pageHideListener)
    } catch (failure: Throwable) {
        document.removeEventListener("visibilitychange", visibilityListener)
        throw failure
    }
    return AutoCloseable {
        document.removeEventListener("visibilitychange", visibilityListener)
        window.removeEventListener("pagehide", pageHideListener)
    }
}

internal fun registerBrowserSqliteBeforePageHideFlush(onFlushAsync: () -> Promise<JsAny?>): AutoCloseable {
    installBrowserPageHideCoordinator()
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

@JsFun("""() => {
    let handlers = globalThis.__kodexLocalSqliteBeforePageHideFlush;
    if (!(handlers instanceof Set)) {
        handlers = new Set(Array.isArray(handlers) ? handlers : []);
        globalThis.__kodexLocalSqliteBeforePageHideFlush = handlers;
    }
    if (handlers.begin) return;
    handlers.begin = (event) => {
        if (handlers.round?.event === event) return handlers.round;
        const start = performance.now();
        const hooks = [...handlers];
        if (!handlers.round) {
            addEventListener('pageshow', () => { handlers.round = null; }, { capture: true, once: true });
        }
        let finish;
        const done = new Promise(resolve => { finish = resolve; });
        // A hook can synchronously enter SQLite before returning its own Promise.
        const round = handlers.round = { event, start, done, hasHooks: hooks.length > 0 };
        const pending = hooks.map(hook => new Promise(resolve => resolve(hook())));
        Promise.allSettled(pending).then(() => finish());
        return round;
    };
}""")
private external fun installBrowserPageHideCoordinator()

@JsFun("(event) => { globalThis.__kodexLocalSqliteBeforePageHideFlush.begin(event); }")
private external fun beginBrowserPageHide(event: Event)

@JsFun("""(handler) => {
    const handlers = globalThis.__kodexLocalSqliteBeforePageHideFlush;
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
