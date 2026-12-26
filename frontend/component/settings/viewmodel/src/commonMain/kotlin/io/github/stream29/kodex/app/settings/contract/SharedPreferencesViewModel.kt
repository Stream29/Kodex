package io.github.stream29.kodex.app.settings.contract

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
    ownerScope: CoroutineScope,
) : SharedPreferencesViewModel {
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
        if (page.layer.scope == SettingsScope.User) submit(page, page.layer.copy(patch = SharedSettingsPatch()))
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
        if (!mutable.compareAndSet(current, current.copy(saving = true, error = null))) return
        scope.launch {
            try {
                val receipt = change?.let { dependencies.compareAndSet(it) }
                val conflict = change != null && receipt == null
                val latest = receipt ?: dependencies.read()
                ensureActive()
                mutable.update { state ->
                    if (state.closed) state else project(state, latest).copy(
                        drafts = if (change != null && expectedDraft != null && receipt != null) {
                            state.drafts - change.scope
                        } else state.drafts,
                        error = if (conflict) StaleSettingsMessage else null,
                    )
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                val operation = if (change == null) "Could not refresh shared settings" else "Could not confirm the change"
                report(failure.settingsDiagnostic(operation))
            } finally {
                mutable.update { it.copy(saving = false) }
            }
        }
    }

    override fun close() {
        mutable.value = SharedPreferencesState(closed = true)
        owner.cancel()
        cachedProjection = null
    }
}
