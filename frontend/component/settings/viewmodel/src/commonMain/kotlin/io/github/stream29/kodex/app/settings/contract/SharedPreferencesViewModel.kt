package io.github.stream29.kodex.app.settings.contract

import io.github.oshai.kotlinlogging.KotlinLogging
import io.github.stream29.kodex.cli.settings.SettingsScope
import io.github.stream29.kodex.rpc.models.SharedSettingsPatch
import io.github.stream29.kodex.rpc.models.SharedSettingsSnapshot
import io.github.stream29.kodex.rpc.models.normalizeContextPath
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlin.concurrent.Volatile

private const val StaleSettingsMessage = "Settings changed. Review the latest values and try again."
private val SharedPreferencesLogger = KotlinLogging.logger {}

private inline fun SharedPreferencesLayer.validatedDirectoryCandidate(
    raw: String,
    reject: (String) -> Nothing,
): String? {
    if (raw.isBlank()) return null
    val path = try {
        normalizeContextPath(raw)
    } catch (_: IllegalArgumentException) {
        reject("Enter a valid directory path.")
    }
    if (path in directories) reject("This directory is already listed.")
    return path
}

public actual fun SharedPreferencesLayer.directoryError(raw: String): String? {
    validatedDirectoryCandidate(raw) { return it }
    return null
}

public actual val SharedPreferencesViewModel.activeFailureBannerScope: StateFlow<SettingsScope?>?
    get() = (this as? DefaultSharedPreferencesViewModel)?.activeFailureBannerScope

public actual fun createSharedPreferencesViewModel(
    dependencies: SharedPreferencesDependencies,
    ownerScope: CoroutineScope,
): SharedPreferencesViewModel = DefaultSharedPreferencesViewModel(dependencies, ownerScope)

private class CachedProjection(
    val input: SharedPreferenceProjectionInput,
    val pages: Map<SettingsScope, SharedPreferencesPage>,
)

private class DefaultSharedPreferencesViewModel(
    private val dependencies: SharedPreferencesDependencies,
    private val ownerScope: CoroutineScope,
) : SharedPreferencesViewModel {
    private val hostFeedback: SharedPreferencesHostFeedback? = dependencies as? SharedPreferencesHostFeedback
    val activeFailureBannerScope: StateFlow<SettingsScope?>?
        get() = hostFeedback?.activeFailureBannerScope
    private val owner = Job(ownerScope.coroutineContext[Job])
    private val scope = CoroutineScope(ownerScope.coroutineContext + owner)
    @Volatile
    private var cachedProjection: CachedProjection? = null
    private val mutable = MutableStateFlow(project(SharedPreferencesState(), dependencies.snapshots.value))
    override val state: StateFlow<SharedPreferencesState> = mutable.asStateFlow()

    init {
        owner.invokeOnCompletion {
            mutable.value = SharedPreferencesState(closed = true)
            cachedProjection = null
        }
        scope.launch {
            combine(dependencies.snapshots, dependencies.providerCatalogs, dependencies.environments,
                dependencies.acpClients) { snapshot, _, _, _ -> snapshot }
                .collect { snapshot -> mutable.update { project(it, snapshot) } }
        }
    }

    private fun project(
        state: SharedPreferencesState,
        snapshot: SharedSettingsSnapshot,
    ): SharedPreferencesState {
        if (state.closed) return state
        val input = dependencies.projectionInput(state, snapshot)
        val cached = cachedProjection
        val matched = cached?.takeIf { it.input == input }
        val pages = matched?.pages ?: input.buildPages()
        val sameReference = pages === state.pages
        val samePages = sameReference || pages == state.pages
        val resolvedPages = if (samePages) state.pages else pages
        if (matched == null || matched.pages !== resolvedPages) {
            cachedProjection = CachedProjection(input, resolvedPages)
            if (!owner.isActive) cachedProjection = null
        }
        return if (samePages) state else state.copy(pages = resolvedPages)
    }

    private fun currentLivePage(
        current: SharedPreferencesState,
        page: SharedPreferencesPage,
    ): SharedPreferencesPage? {
        val livePage = current.pages[page.layer.scope]
        if (livePage == page) return livePage
        report(StaleSettingsMessage)
        return null
    }

    override fun select(page: SharedPreferencesPage, fieldKey: String, optionKey: String) {
        val field = page.sections.values.firstNotNullOfOrNull { fields -> fields.find { it.key == fieldKey } } ?: return
        if (field.selectedKey == optionKey) return
        val option = field.options.find { it.key == optionKey } ?: return
        if (!option.enabled) return
        val current = state.value
        if (current.closed || current.saving || !owner.isActive) return
        val livePage = currentLivePage(current, page) ?: return
        val patch = livePage.selectPatch(fieldKey, optionKey) ?: return
        submit(livePage, livePage.layer.copy(patch = patch))
    }

    override fun resetOverrides(page: SharedPreferencesPage) {
        if (page.layer.scope == SettingsScope.User) {
            submit(page, page.layer.copy(patch = SharedSettingsPatch(), rejected = emptyList()))
        }
    }

    override fun editDirectory(scope: SettingsScope, draft: String?) {
        mutable.update { current ->
            if (current.closed || current.saving) current else current.copy(
                drafts = if (draft == null) current.drafts - scope else current.drafts + (scope to draft),
            )
        }
    }

    override fun addDirectory(page: SharedPreferencesPage) {
        val layer = page.layer
        val current = state.value
        if (current.closed || current.saving || !owner.isActive) return
        val raw = current.drafts[layer.scope] ?: return
        if (raw.isBlank()) return
        if (currentLivePage(current, page) == null) return
        val path = layer.validatedDirectoryCandidate(raw) { return } ?: return
        submit(page, layer.copy(directories = layer.directories + path), expectedDraft = raw)
    }

    override fun removeDirectory(page: SharedPreferencesPage, path: String) {
        submit(page, page.layer.copy(directories = page.layer.directories - path))
    }

    override fun acceptDirectory(page: SharedPreferencesPage, path: String, accepted: Boolean) {
        if (page.layer.scope != SettingsScope.User || path !in page.inheritedDirectories) return
        val rejected = page.layer.rejected
        if (accepted == (path !in rejected)) return
        submit(page, page.layer.copy(rejected = if (accepted) rejected - path else rejected + path))
    }

    private fun report(message: String) {
        mutable.update { if (it.closed) it else it.copy(error = message) }
    }

    override fun refresh() = submit(null, null)

    private fun submit(
        page: SharedPreferencesPage?,
        change: SharedPreferencesLayer?,
        expectedDraft: String? = null,
    ) {
        val current = state.value
        if (current.closed || current.saving || !owner.isActive) return
        if (page != null) {
            if (page.layer == change) return
            if (expectedDraft != null && current.drafts[page.layer.scope] != expectedDraft) return
            if (currentLivePage(current, page) == null) return
        }
        val feedback = hostFeedback?.capture(this, change?.scope)
        if (!mutable.compareAndSet(current, current.copy(saving = true, error = null))) return
        feedback?.accepted()
        if (change == null) {
            launchRefresh()
        } else {
            launchWrite(change, clearDraft = expectedDraft != null, feedback = feedback)
        }
    }

    private fun launchRefresh() {
        scope.launch {
            try {
                val latest = dependencies.read()
                ensureActive()
                mutable.update { state ->
                    if (state.closed) state else project(state, latest).copy(error = null)
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                ensureActive()
                report(failure.settingsDiagnostic("Could not refresh shared settings"))
            } finally {
                mutable.update { if (it.closed) it else it.copy(saving = false) }
            }
        }
    }

    private fun launchWrite(
        change: SharedPreferencesLayer,
        clearDraft: Boolean,
        feedback: SharedPreferencesOperationFeedback?,
    ) {
        ownerScope.launch {
            try {
                val receipt = try {
                    dependencies.compareAndSet(change)
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (failure: Exception) {
                    ensureActive()
                    reportWriteFailure(feedback, "Could not confirm the change", failure)
                    return@launch
                }
                ensureActive()
                if (receipt != null) {
                    try {
                        mutable.update { state ->
                            if (state.closed) state else project(state, receipt).copy(
                                drafts = if (clearDraft) state.drafts - change.scope else state.drafts,
                                error = null,
                            )
                        }
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (projectionFailure: Exception) {
                        if (clearDraft) {
                            mutable.update { state ->
                                if (state.closed) state else state.copy(drafts = state.drafts - change.scope)
                            }
                        }
                        reportWriteFailure(
                            feedback,
                            "Could not update shared settings display",
                            IllegalStateException(
                                "Saved shared settings, but the display could not be updated",
                                projectionFailure,
                            ),
                        )
                    }
                } else {
                    val latest = try {
                        dependencies.read()
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (readFailure: Exception) {
                        ensureActive()
                        reportWriteFailure(
                            feedback,
                            "Could not reload shared settings after conflict",
                            IllegalStateException(
                                "Settings changed before this edit was saved, and the latest values could not be reloaded",
                                readFailure,
                            ),
                        )
                        return@launch
                    }
                    ensureActive()
                    try {
                        mutable.update { state ->
                            if (state.closed) state else project(state, latest).copy(error = null)
                        }
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (projectionFailure: Exception) {
                        reportWriteFailure(
                            feedback,
                            "Could not update shared settings display",
                            IllegalStateException(
                                "Settings changed before this edit was saved, and the display could not be updated",
                                projectionFailure,
                            ),
                        )
                        return@launch
                    }
                    val conflictOperation = when (change.scope) {
                        SettingsScope.User -> "Personal shared settings changed"
                        SettingsScope.Tenant -> "Tenant shared settings changed"
                    }
                    reportWriteFailure(feedback, conflictOperation, null)
                }
            } finally {
                mutable.update { if (it.closed) it else it.copy(saving = false) }
            }
        }
    }

    private fun reportWriteFailure(
        feedback: SharedPreferencesOperationFeedback?,
        operation: String,
        error: Throwable?,
    ) {
        if (feedback != null) {
            feedback.failed(operation, error)
            return
        }
        val message = error?.settingsDiagnostic(operation) ?: StaleSettingsMessage
        var reportedInline = false
        mutable.update { current ->
            if (current.closed) {
                reportedInline = false
                current
            } else {
                reportedInline = true
                current.copy(error = message)
            }
        }
        if (!reportedInline) {
            if (error != null) SharedPreferencesLogger.error(error) { message }
            else SharedPreferencesLogger.warn { "$operation. Review the latest values and try again." }
        }
    }

    override fun close() {
        mutable.value = SharedPreferencesState(closed = true)
        owner.cancel()
        cachedProjection = null
    }
}
