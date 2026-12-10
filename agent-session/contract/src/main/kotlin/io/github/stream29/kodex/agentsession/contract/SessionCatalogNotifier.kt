package io.github.stream29.kodex.agentsession.contract

import kotlinx.coroutines.flow.Flow

/** Cross-instance catalog invalidation; storage remains the catalog authority. */
public interface SessionCatalogNotifier {
    /** Called after a catalog-affecting transaction commits. */
    public suspend fun publishChange()

    /**
     * Emits once after subscribing, then on invalidation and after reconnect. Consumers use each
     * signal to reread the catalog, so lost pub/sub messages do not permanently stale the view.
     */
    public fun subscribeChanges(): Flow<Unit>

    public companion object {
        public const val Channel: String = "kodex:catalog:changes"
    }
}
