package io.github.stream29.kodex.cli.settings

import io.github.stream29.kodex.rpc.models.BackendSettings
import kotlinx.coroutines.flow.StateFlow

/** The backend projection of the last observed durable settings revision. */
public interface BackendSettingsStore {
    public val settings: StateFlow<BackendSettings>

    /** A pure merge may run up to three times against newer revisions. Keep external effects outside it. */
    public suspend fun update(transform: (BackendSettings) -> BackendSettings): BackendSettings

    /** Reject stale values or revisions; do not retry a caller's concrete proposal. */
    public suspend fun compareAndSet(
        expect: BackendSettings,
        update: BackendSettings,
        validate: (BackendSettings, BackendSettings) -> Unit = { _, _ -> },
    ): Boolean
}
