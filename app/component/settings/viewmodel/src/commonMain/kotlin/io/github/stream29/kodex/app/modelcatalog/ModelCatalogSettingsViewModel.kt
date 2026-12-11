package io.github.stream29.kodex.app.modelcatalog

import io.github.stream29.kodex.mcp.contract.formatMcpDiagnostic
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

public actual fun createModelCatalogSettingsViewModel(
    dependencies: ModelCatalogSettingsDependencies,
    ownerScope: CoroutineScope,
): ModelCatalogSettingsViewModel = DefaultModelCatalogSettingsViewModel(dependencies, ownerScope)

private class DefaultModelCatalogSettingsViewModel(
    private val dependencies: ModelCatalogSettingsDependencies,
    ownerScope: CoroutineScope,
) : ModelCatalogSettingsViewModel {
    private val owner = Job(ownerScope.coroutineContext[Job])
    private val scope = CoroutineScope(ownerScope.coroutineContext + owner)
    private val mutable = MutableStateFlow(ModelCatalogSettingsState())
    override val state: StateFlow<ModelCatalogSettingsState> = mutable.asStateFlow()
    private val active: Boolean get() = owner.isActive && !mutable.value.closed

    init {
        owner.invokeOnCompletion { close() }
        if (!owner.isActive) close()
    }

    override fun loadStatus() {
        if (!active || mutable.value.loadingStatus || mutable.value.refreshing) return
        mutable.value = mutable.value.copy(loadingStatus = true, statusLoadFailed = false, statusLoadDiagnostic = null)
        scope.launch {
            try {
                val loaded = dependencies.getStatus()
                if (!active) return@launch
                mutable.value = mutable.value.copy(
                    status = loaded,
                    statusLoadFailed = false,
                    statusLoadDiagnostic = null,
                )
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Throwable) {
                if (!active) return@launch
                mutable.value = mutable.value.copy(
                    statusLoadFailed = mutable.value.status == null,
                    statusLoadDiagnostic = formatMcpDiagnostic(failure),
                )
            } finally {
                if (active) mutable.value = mutable.value.copy(loadingStatus = false)
            }
        }
    }

    override fun refresh() {
        if (!active || mutable.value.refreshing || mutable.value.loadingStatus) return
        mutable.value = mutable.value.copy(
            refreshing = true,
            lastRefreshOutcome = null,
            retryAfterAt = null,
            statusLoadFailed = false,
            statusLoadDiagnostic = null,
        )
        scope.launch {
            try {
                val result = dependencies.refresh()
                if (!active) return@launch
                mutable.value = mutable.value.copy(
                    status = result.status,
                    loadingStatus = false,
                    statusLoadFailed = false,
                    refreshing = false,
                    lastRefreshOutcome = result.outcome,
                    retryAfterAt = result.retryAfterAt,
                )
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Throwable) {
                if (!active) return@launch
                // Never auto-replay POST on disconnect; reconcile read-only status instead.
                var reconcileDiagnostic: String? = null
                val reconciled = try {
                    dependencies.getStatus()
                } catch (reconcileCancelled: CancellationException) {
                    throw reconcileCancelled
                } catch (reconcileFailure: Throwable) {
                    reconcileDiagnostic = formatMcpDiagnostic(reconcileFailure)
                    null
                }
                if (!active) return@launch
                mutable.value = mutable.value.copy(
                    status = reconciled ?: mutable.value.status,
                    statusLoadDiagnostic = reconcileDiagnostic,
                )
                dependencies.reportFailure(failure)
            } finally {
                if (active) mutable.value = mutable.value.copy(refreshing = false)
            }
        }
    }

    override fun close() {
        if (mutable.value.closed) return
        mutable.value = mutable.value.copy(closed = true)
        owner.cancel()
    }
}
