package io.github.stream29.kodex.frontend.component.session.contract

/**
 * Local tab lifetime, independent of backend execution.
 *
 * A handle can temporarily lose its borrowed local child while RPC observations
 * recover. Observe [AgentTabViewModel.agent] separately; publication
 * of these two flows is not a single atomic state. Keep last-known name/settings
 * available during recovery, but do not admit commands using those cached values.
 */
public sealed interface PersistedSessionLifecycleState {
    /** Render loading/recovery without invoking commands on an absent old Agent. */
    public data object Loading : PersistedSessionLifecycleState
    /** Render the current non-null Agent when available. */
    public data object Open : PersistedSessionLifecycleState

    /**
     * Render this failure rather than an empty successful Session. Missing/failed
     * views do not silently create a backend Session or replay failed commands.
     * @throws IllegalArgumentException if detail is blank.
     */
    public data class Failed(
        public val detail: String,
        /** Whether the user can explicitly start a new open attempt. */
        public val retryable: Boolean = false,
        /** True only for an authoritative AgentNotFound or SessionNotFound response. */
        public val notFound: Boolean = false,
    ) : PersistedSessionLifecycleState {
        init {
            require(detail.isNotBlank()) {
                "A persisted Session lifecycle failure detail must not be blank."
            }
        }
    }

    /** Terminal local closure; do not render/reuse an Agent or reactivate this handle. */
    public data object Closed : PersistedSessionLifecycleState
}
